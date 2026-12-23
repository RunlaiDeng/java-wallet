package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.api.controller.BlockChainController
import com.wallet.biz.cache.CacheService
import com.wallet.biz.domain.po.GetTransactionPo
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.xservice.impl.BlockChainXServiceImpl
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import java.math.BigInteger
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper

/** Active chain API controller and wallet detail service; there are no write RPCs in this fixture. */
class EvmObservedFeeEntryTest {
    private val txHash = "0x" + "6f".repeat(32)
    private val blockHash = "0x" + "7a".repeat(32)

    @Test
    fun `detail reports used gas and effective price for a mined dynamic fee transaction`() {
        Fixture().use { f ->
            val expectedFee = BigInteger.valueOf(21_000L * 40).toBigDecimal().movePointLeft(18)
            assertThat(f.chainDetail().fee).isEqualByComparingTo(expectedFee)
            assertThat(f.walletDetail().fee).isEqualByComparingTo(expectedFee)
            assertThat(f.calls).containsExactly(
                "eth_getTransactionByHash", "eth_getTransactionReceipt",
                "eth_getTransactionByHash", "eth_getTransactionReceipt"
            )
        }
    }

    @Test
    fun `matched legacy receipt allows fixed gas price when no effective price is returned`() {
        Fixture(txType = "0x0", price = null).use { f ->
            val expectedFee = BigInteger.valueOf(21_000L * 100).toBigDecimal().movePointLeft(18)
            assertThat(f.chainDetail().fee).isEqualByComparingTo(expectedFee)
            assertThat(f.walletDetail().fee).isEqualByComparingTo(expectedFee)
        }
    }

    @Test
    fun `pending missing mismatched or incomplete observations do not invent a fee`() {
        val cases = listOf<() -> Fixture>(
            { Fixture(pending = true) }, { Fixture(noReceipt = true) },
            { Fixture(mismatchedTransaction = true) }, { Fixture(mismatchedBlock = true) },
            { Fixture(price = null) }, { Fixture(price = "invalid") },
            { Fixture(gasUsed = "0x10001") }, { Fixture(txType = "0x3") }
        )
        for (make in cases) make().use {
            assertThat(it.chainDetail().fee).isNull()
            assertThat(it.walletDetail().fee).isNull()
            if (it.pending) assertThat(it.calls).containsExactly("eth_getTransactionByHash", "eth_getTransactionByHash")
        }
    }

    @Test
    fun `a mined successful native transaction reports the exact top-level value`() {
        Fixture().use { f ->
            val oneWei = BigInteger.ONE.toBigDecimal().movePointLeft(18)
            for (detail in listOf(f.chainDetail(), f.walletDetail())) {
                assertThat(detail.pass).isTrue()
                assertThat(detail.value).isEqualByComparingTo(oneWei)
            }
        }
    }

    @Test
    fun `a reverted native transaction can have a fee but never reports success or executed value`() {
        Fixture(receiptStatus = "0x0").use { f ->
            val expectedFee = BigInteger.valueOf(21_000L * 40).toBigDecimal().movePointLeft(18)
            for (detail in listOf(f.chainDetail(), f.walletDetail())) {
                assertThat(detail.pass).isFalse()
                assertThat(detail.value).isNull()
                assertThat(detail.fee).isEqualByComparingTo(expectedFee)
            }
            assertThat(f.calls).containsExactly(
                "eth_getTransactionByHash", "eth_getTransactionReceipt",
                "eth_getTransactionByHash", "eth_getTransactionReceipt"
            )
        }
    }

    @Test
    fun `pending absent conflicting and unspecified execution evidence never displays a native value`() {
        for (make in listOf<() -> Fixture>(
            { Fixture(pending = true) }, { Fixture(noReceipt = true) },
            { Fixture(mismatchedTransaction = true) }, { Fixture(mismatchedBlock = true) },
            { Fixture(receiptStatus = null) }
        )) make().use { f ->
            for (detail in listOf(f.chainDetail(), f.walletDetail())) {
                assertThat(detail.pass).isFalse()
                assertThat(detail.value).isNull()
            }
        }
    }

    @Test
    fun `a legitimate zero value is not confused with an unavailable native value`() {
        Fixture(amount = "0x0").use { f ->
            for (detail in listOf(f.chainDetail(), f.walletDetail())) {
                assertThat(detail.pass).isTrue()
                assertThat(detail.value).isEqualByComparingTo("0")
            }
        }
    }

    private inner class Fixture(
        val pending: Boolean = false,
        txType: String = "0x2",
        gasUsed: String = "0x5208",
        price: String? = "0x28",
        noReceipt: Boolean = false,
        mismatchedTransaction: Boolean = false,
        mismatchedBlock: Boolean = false,
        receiptStatus: String? = "0x1",
        amount: String = "0x1"
    ) : AutoCloseable {
        private val mapper = JsonMapper()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = CopyOnWriteArrayList<String>()
        private val rpcClient = RpcClient().apply {
            cacheService = mock(CacheService::class.java) {
                check(it.method.name == "getSysConfig")
                "http://127.0.0.1:${server.address.port}/"
            }
        }
        private val controller = BlockChainController().apply {
            blockChainXService = BlockChainXServiceImpl().apply { rpcClient = this@Fixture.rpcClient }
        }

        init {
            val tx = mapper.createObjectNode().put("hash", txHash).put("type", txType)
                .put("from", "0x" + "12".repeat(20)).put("to", "0x" + "34".repeat(20))
                .put("gas", "0x10000").put("gasPrice", "0x64").put("value", amount).put("input", "0x")
            if (!pending) tx.put("blockHash", blockHash).put("blockNumber", "0x18")
            val receipt = mapper.createObjectNode()
                .put("transactionHash", if (mismatchedTransaction) "0x" + "56".repeat(32) else txHash)
                .put("blockHash", if (mismatchedBlock) "0x" + "67".repeat(32) else blockHash)
                .put("blockNumber", "0x18").put("gasUsed", gasUsed).put("type", txType)
            if (receiptStatus != null) receipt.put("status", receiptStatus)
            if (price != null) receipt.put("effectiveGasPrice", price)
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    check(request["params"][0].asString() == txHash)
                    val response = mapper.createObjectNode().put("jsonrpc", "2.0")
                    response.set("id", request["id"])
                    val method = request["method"].asString()
                    calls += method
                    when (method) {
                        "eth_getTransactionByHash" -> response.set("result", tx)
                        "eth_getTransactionReceipt" -> if (noReceipt) response.putNull("result") else response.set("result", receipt)
                        else -> error("The read-only fixture does not support $method")
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun chainDetail() = controller.getTransaction(ChainType.ETHEREUM, null, txHash, null, 100, null).data!!.single()

        fun walletDetail() = WalletXServiceImpl().apply { rpcClient = this@Fixture.rpcClient }
            .getTransaction(GetTransactionPo().apply {
                chain = ChainType.ETHEREUM
                hash = txHash
                type = 100
            }).single()

        override fun close() = server.stop(0)
    }
}
