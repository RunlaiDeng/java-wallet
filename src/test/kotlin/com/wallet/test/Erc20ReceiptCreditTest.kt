package com.wallet.test

import com.sun.net.httpserver.HttpServer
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
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.BlockHeight
import com.wallet.entity.domain.Deposit
import com.wallet.entity.domain.Token
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.data.domain.PageImpl
import tools.jackson.databind.json.JsonMapper

/** Actual Ethereum scheduler + banked token scanner; deterministic public data on a read-only loopback fixture. */
class Erc20ReceiptCreditTest {
    private val txHash = "0x" + "11".repeat(32)
    private val blockHash = "0x" + "22".repeat(32)
    private val sender = "0x" + "33".repeat(20)
    private val recipient = "0x" + "44".repeat(20)
    private val contract = "0x" + "55".repeat(20)
    private val otherContract = "0x" + "66".repeat(20)
    private val transferEvent = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

    @Test
    fun `a revert or verified absence of an owned Transfer does not credit calldata`(): Unit {
        for ((status, eventContract) in listOf("0x0" to contract, "0x1" to null, "0x1" to otherContract)) {
            Fixture().use { f ->
                f.observed(status, eventContract = eventContract)
                f.scan()
                assertThat(f.credited).isEmpty()
                assertThat(f.checkpoints).containsExactly(12L)
                assertThat(f.calls).doesNotContain("eth_call")
            }
        }
    }

    @Test
    fun `a verified transfer credits actual received units and retry refreshes instead of reinserting`(): Unit = Fixture().use { f ->
        f.observed("0x1", amount = "5a")
        f.scan()
        f.scan()
        assertThat(f.credited).hasSize(1)
        assertThat(f.credited.single().amount).isEqualByComparingTo("90")
        assertThat(f.credited.single().tokenSymbol).isEqualTo("FIX")
        assertThat(f.refreshed).containsExactly(51L)
        assertThat(f.checkpoints).containsExactly(12L, 12L)
    }

    @Test
    fun `unverified receipt logs or decimals leave the height retryable and a correct reply recovers`(): Unit = Fixture().use { f ->
        f.observed(null)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        f.observed("0x1", logsReported = false)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        f.observed("0x1", amount = "invalid")
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        f.observed("0x1", duplicate = true)
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        f.observed("0x1")
        f.decimalsReply = "0x"
        assertThatExceptionOfType(BizException::class.java).isThrownBy { f.scan() }
        assertThat(f.credited).isEmpty()
        assertThat(f.checkpoints).isEmpty()
        f.decimalsReply = "0x" + "0".repeat(63) + "1"
        f.scan()
        assertThat(f.credited.single().amount).isEqualByComparingTo("9")
        assertThat(f.checkpoints).containsExactly(12L)
    }

    private inner class Fixture : AutoCloseable {
        private val mapper = JsonMapper()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = CopyOnWriteArrayList<String>()
        val credited = CopyOnWriteArrayList<Deposit>()
        val checkpoints = CopyOnWriteArrayList<Long>()
        val refreshed = CopyOnWriteArrayList<Long>()
        @Volatile var decimalsReply = "0x" + "0".repeat(64)
        @Volatile private var receipt = mapper.createObjectNode()
        private val cache = mock(CacheService::class.java) {
            when (it.getArgument<SysConfigKey>(0)) {
                SysConfigKey.ETH_RPC_URL -> "http://127.0.0.1:${server.address.port}/"
                SysConfigKey.ETH_SCAN_BACK -> "1"
                else -> error("Unexpected configuration request")
            }
        }
        private val rpc = RpcClient().apply { cacheService = cache }
        private val destination = Address().apply { address = recipient; autoCollect = 0 }
        private val asset = Token().apply { chainType = ChainType.ETHEREUM; tokenAddress = contract; tokenSymbol = "FIX" }
        private val wallet = WalletXServiceImpl().apply {
            rpcClient = rpc
            ethUtils = ETHUtils().apply { rpcClient = rpc }
            walletAddressWithdrawService = mock(WithdrawService::class.java) { emptyList<Any>() }
            depositService = mock(DepositService::class.java) {
                when (it.method.name) {
                    "getByHash" -> credited.firstOrNull()
                    "findByEntity" -> PageImpl(credited.toList())
                    "insert" -> it.getArgument<Deposit>(0).also { x -> x.id = 51L; credited += x }
                    "refreshConfirmations" -> { refreshed += it.getArgument<Long>(0); null }
                    else -> error("Unexpected persistence call")
                }
            }
        }
        init {
            val tx = mapper.createObjectNode().put("hash", txHash).put("blockHash", blockHash).put("blockNumber", "0xc")
                .put("from", sender).put("to", contract).put("value", "0x0")
                .put("input", "0xa9059cbb" + recipient.removePrefix("0x").padStart(64, '0') + "64".padStart(64, '0'))
            val block = mapper.createObjectNode().put("hash", blockHash).put("number", "0xc")
            block.putArray("transactions").add(tx)
            server.createContext("/") { exchange ->
                exchange.use {
                    val req = mapper.readTree(exchange.requestBody.readAllBytes())
                    val method = req["method"].asString()
                    calls += method
                    val result = mapper.createObjectNode().put("jsonrpc", "2.0")
                    result.set("id", req["id"])
                    when (method) {
                        "eth_blockNumber" -> result.put("result", "0xc")
                        "eth_getBlockByNumber" -> result.set("result", block)
                        "eth_getTransactionReceipt" -> result.set("result", receipt)
                        "eth_call" -> result.put("result", decimalsReply)
                        else -> error("Unexpected node method $method")
                    }
                    val body = mapper.writeValueAsBytes(result)
                    exchange.responseHeaders.set("content-type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                }
            }
            server.start()
        }
        fun observed(
            status: String?, eventContract: String? = contract, amount: String = "5a",
            logsReported: Boolean = true, duplicate: Boolean = false
        ) {
            receipt = mapper.createObjectNode().put("transactionHash", txHash)
                .put("blockHash", blockHash).put("blockNumber", "0xc").apply {
                    if (status != null) put("status", status)
                    if (logsReported) {
                        val events = putArray("logs")
                        if (eventContract != null) {
                            val e = mapper.createObjectNode().put("transactionHash", txHash)
                                .put("blockHash", blockHash).put("blockNumber", "0xc").put("logIndex", "0x0")
                                .put("address", eventContract).put("removed", false)
                                .put("data", "0x" + amount.padStart(64, '0'))
                            e.putArray("topics").add(transferEvent)
                                .add("0x" + sender.removePrefix("0x").padStart(64, '0'))
                                .add("0x" + recipient.removePrefix("0x").padStart(64, '0'))
                            events.add(e)
                            if (duplicate) events.add(e)
                        }
                    }
                }
        }

        // Artificially reread the same block to exercise the ordinary sequential replay path.
        fun scan() = SynServiceImpl().apply {
            cacheService = cache
            rpcClient = rpc
            walletXService = wallet
            walletTokenService = mock(TokenService::class.java) { listOf(asset) }
            walletAddressService = mock(AddressService::class.java) { listOf(destination) }
            walletBlockHeightService = mock(BlockHeightService::class.java) {
                when (it.method.name) {
                    "findByEntity" -> listOf(BlockHeight().apply { chainType = ChainType.ETHEREUM; height = 11 })
                    "save" -> it.getArgument<BlockHeight>(0).also { x -> checkpoints += x.height }
                    else -> error("Unexpected checkpoint operation")
                }
            }
        }.synETH()

        override fun close() = server.stop(0)
    }
}
