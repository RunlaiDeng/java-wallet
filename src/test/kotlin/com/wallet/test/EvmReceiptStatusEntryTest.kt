package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.api.controller.WalletController
import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.handler.service.impl.SynServiceImpl
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.BlockHeightService
import com.wallet.biz.service.DepositService
import com.wallet.biz.service.TokenService
import com.wallet.biz.service.WithdrawService
import com.wallet.biz.service.WaitCollectService
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.BlockHeight
import com.wallet.entity.domain.Deposit
import com.wallet.entity.domain.WaitCollect
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper

/** Actual v1 controller and native Ethereum scanner, using only loopback read RPC. */
class EvmReceiptStatusEntryTest {
    private val txHash = "0x" + "1b".repeat(32)
    private val blockHash = "0x" + "2c".repeat(32)
    private val alternate = "0x" + "3d".repeat(32)
    private val recipient = "0x" + "4e".repeat(20)

    @Test
    fun `boolean API never reports unobserved receipt or unsupported chain as success`(): Unit = Fixture().use { f ->
        f.replies("0x1")
        assertThat(f.status(ChainType.ETHEREUM)).isTrue()
        f.replies("0x0")
        assertThat(f.status(ChainType.ETHEREUM)).isFalse()
        f.replies(null)
        assertThat(f.status(ChainType.ETHEREUM)).isFalse()
        f.replies("0x1", observedTx = alternate)
        assertThat(f.status(ChainType.ETHEREUM)).isFalse()
        f.replies("0x1", observedBlock = "missing")
        assertThat(f.status(ChainType.ETHEREUM)).isFalse()
        f.noReceipt = true
        assertThat(f.status(ChainType.ETHEREUM)).isFalse()
        val callsBefore = f.calls.size
        assertThat(f.status(ChainType.TRON)).isFalse()
        assertThat(f.status(ChainType.BITCOIN)).isFalse()
        assertThat(f.calls).hasSize(callsBefore)
    }

    @Test
    fun `uncertain native deposit receipt does not create credit or advance checkpoint and can recover`(): Unit = Fixture().use { f ->
        f.replies(null)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        assertThat(f.credits).isEmpty()
        assertThat(f.checkpoints).isEmpty()
        f.replies("0x1", observedBlock = alternate)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        assertThat(f.credits).isEmpty()
        assertThat(f.checkpoints).isEmpty()
        f.replies("0x1")
        f.scan()
        assertThat(f.credits).hasSize(1)
        assertThat(f.credits.single().hash).isEqualTo(txHash)
        assertThat(f.credits.single().amount).isEqualByComparingTo("1")
        assertThat(f.checkpoints).containsExactly(12L)
    }

    @Test
    fun `matched explicit revert still advances block without crediting a deposit`(): Unit = Fixture().use { f ->
        f.replies("0x0")
        f.scan()
        assertThat(f.credits).isEmpty()
        assertThat(f.checkpoints).containsExactly(12L)
    }

    @Test
    fun `unrelated block or transaction is not credited even if its own receipt reports success`(): Unit = Fixture().use { f ->
        f.blockReply(height = "0xd", headerHash = alternate)
        f.replies("0x1", observedBlock = alternate, observedNumber = "0xd")
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        assertThat(f.checkpoints).isEmpty()
        assertThat(f.credits).isEmpty()

        f.blockReply(childHash = alternate)
        f.replies("0x1", observedBlock = alternate)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        assertThat(f.checkpoints).isEmpty()
        assertThat(f.credits).isEmpty()

        f.blockReply()
        f.replies("0x1")
        f.scan()
        assertThat(f.credits).hasSize(1)
        assertThat(f.checkpoints).containsExactly(12L)
    }

    @Test
    fun `hash only or absent transactions are not confused with a confirmed empty block`(): Unit = Fixture().use { f ->
        f.blockReply(hashOnly = true)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        f.blockReply(missing = true)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        assertThat(f.checkpoints).isEmpty()

        f.blockReply(empty = true)
        f.scan()
        assertThat(f.credits).isEmpty()
        assertThat(f.checkpoints).containsExactly(12L)
        assertThat(f.calls).doesNotContain("eth_getTransactionReceipt")
    }

    @Test
    fun `a zero wei operation to a watched recipient creates neither deposit nor collection`() {
        Fixture(autoCollect = true).use { f ->
            f.blockReply(value = "0x0")
            f.replies("0x1")
            f.scan()
            assertThat(f.credits).isEmpty()
            assertThat(f.collections).isEmpty()
            assertThat(f.checkpoints).containsExactly(12L)
            assertThat(f.calls).doesNotContain("eth_getTransactionReceipt")
        }
        Fixture(autoCollect = true).use { f ->
            f.blockReply(value = "0x1")
            f.replies("0x1")
            f.scan()
            assertThat(f.credits.single().amount).isEqualByComparingTo("0.000000000000000001")
            assertThat(f.collections.single().address).isEqualTo(recipient)
            assertThat(f.checkpoints).containsExactly(12L)
            assertThat(f.calls).contains("eth_getTransactionReceipt")
        }
    }

    @Test
    fun `zero wei never waits for a receipt but a missing amount remains unknown`() {
        Fixture().use { f ->
            f.blockReply(value = null)
            f.noReceipt = true
            assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
            assertThat(f.checkpoints).isEmpty()
            assertThat(f.credits).isEmpty()

            f.blockReply(value = "0x0")
            f.scan()
            assertThat(f.checkpoints).containsExactly(12L)
            assertThat(f.credits).isEmpty()
            assertThat(f.calls).doesNotContain("eth_getTransactionReceipt")
        }
    }

    private inner class Fixture(autoCollect: Boolean = false) : AutoCloseable {
        private val mapper = JsonMapper()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val walletDestination = Address().apply { address = recipient; this.autoCollect = if (autoCollect) 1 else 0 }
        @Volatile var noReceipt = false
        @Volatile private var receipt = mapper.createObjectNode()
        @Volatile private var block = mapper.createObjectNode()
        val calls = CopyOnWriteArrayList<String>()
        val credits = CopyOnWriteArrayList<Deposit>()
        val collections = CopyOnWriteArrayList<WaitCollect>()
        val checkpoints = CopyOnWriteArrayList<Long>()
        private val cache = mock(CacheService::class.java) {
            val key = it.getArgument<SysConfigKey>(0)
            when (key) {
                SysConfigKey.ETH_RPC_URL -> "http://127.0.0.1:${server.address.port}/"
                SysConfigKey.ETH_SCAN_BACK -> "1"
                else -> error("Unexpected configuration access $key")
            }
        }
        private val rpc = RpcClient().apply { cacheService = cache }
        private val wallet = WalletXServiceImpl().apply {
            rpcClient = rpc
            walletAddressWithdrawService = mock(WithdrawService::class.java) {
                check(it.method.name == "findByWithdraw")
                emptyList<Any>()
            }
            walletWaitCollectService = mock(WaitCollectService::class.java) {
                check(it.method.name == "save")
                it.getArgument<WaitCollect>(0).also { row -> collections += row }
            }
            depositService = mock(DepositService::class.java) {
                when (it.method.name) {
                    "getByHash" -> null
                    "insert" -> it.getArgument<Deposit>(0).also { row -> credits += row }
                    else -> error("Unexpected deposit call")
                }
            }
        }

        init {
            blockReply()
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    val method = request["method"].asString()
                    calls += method
                    val response = mapper.createObjectNode().put("jsonrpc", "2.0")
                    response.set("id", request["id"])
                    when (method) {
                        "eth_blockNumber" -> response.put("result", "0xc")
                        "eth_getBlockByNumber" -> response.set("result", block)
                        "eth_getTransactionReceipt" -> if (noReceipt) response.putNull("result") else response.set("result", receipt)
                        else -> error("The fixture only serves read methods; unexpected $method")
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun blockReply(
            height: String = "0xc", headerHash: String = blockHash, childHash: String = headerHash,
            hashOnly: Boolean = false, missing: Boolean = false, empty: Boolean = false,
            value: String? = "0xde0b6b3a7640000"
        ) {
            val tx = mapper.createObjectNode().put("hash", txHash).put("blockHash", childHash)
                .put("blockNumber", height).put("from", "0x" + "5f".repeat(20)).put("to", recipient)
                .put("input", "0x")
            if (value != null) tx.put("value", value)
            block = mapper.createObjectNode().put("hash", headerHash).put("number", height).apply {
                if (!missing) {
                    val transactions = putArray("transactions")
                    if (hashOnly) transactions.add(txHash)
                    else if (!empty) transactions.add(tx)
                }
            }
        }

        fun replies(
            status: String?, observedTx: String = txHash, observedBlock: String = blockHash, observedNumber: String = "0xc"
        ) {
            noReceipt = false
            receipt = mapper.createObjectNode().put("transactionHash", observedTx)
                .put("blockHash", observedBlock).put("blockNumber", observedNumber).apply {
                    if (status != null) put("status", status)
                }
        }

        fun status(chain: String): Boolean? = WalletController().apply { walletXService = wallet }
            .checkTxStatus(txHash, chain).data

        fun scan() = SynServiceImpl().apply {
            cacheService = cache
            rpcClient = rpc
            walletXService = wallet
            walletTokenService = mock(TokenService::class.java) { emptyList<Any>() }
            walletAddressService = mock(AddressService::class.java) { listOf(walletDestination) }
            walletBlockHeightService = mock(BlockHeightService::class.java) {
                when (it.method.name) {
                    "findByEntity" -> listOf(BlockHeight().apply {
                        chainType = ChainType.ETHEREUM
                        height = checkpoints.lastOrNull() ?: 11
                    })
                    "save" -> it.getArgument<BlockHeight>(0).also { saved -> checkpoints += saved.height }
                    else -> error("Unexpected checkpoint call")
                }
            }
        }.synETH()

        override fun close() = server.stop(0)
    }
}
