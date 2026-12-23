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
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.BlockHeight
import com.wallet.entity.domain.Deposit
import com.wallet.entity.domain.Token
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import wf.bitcoin.javabitcoindrpcclient.GenericRpcException

/** Actual Omni scanner and old Bitcoin-compatible RPC client, backed by read-only loopback replies. */
class OmniCheckpointReplayTest {
    @Test
    fun `a lagging node cannot move durable progress backwards and may catch up on the next run`() {
        Fixture(stored = 12, tip = 11, replay = 2).use { f ->
            assertThrows<BizException> { f.scan() }
            assertThat(f.saved).isEmpty()
            assertThat(f.requested).isEmpty()
            assertThat(f.stored).isEqualTo(12)

            f.tip = 13
            f.scan()
            assertThat(f.requested).containsExactly(12L, 13L)
            assertThat(f.saved).containsExactly(13L)
            assertThat(f.stored).isEqualTo(13)
        }
    }

    @Test
    fun `failed historical replay cannot lower a previously verified checkpoint`() {
        Fixture(stored = 12, tip = 13, replay = 3).use { f ->
            f.failedHeight = 12
            assertThrows<GenericRpcException> { f.scan() }
            assertThat(f.requested).containsExactly(11L, 12L)
            assertThat(f.saved).isEmpty()
            assertThat(f.stored).isEqualTo(12)

            f.failedHeight = null
            f.scan()
            assertThat(f.requested).containsExactly(11L, 12L, 11L, 12L, 13L)
            assertThat(f.saved).containsExactly(13L)
        }
    }

    @Test
    fun `young chain scan keeps configured replay without requesting negative block heights`() {
        Fixture(stored = 0, tip = 2, replay = 6).use { f ->
            f.scan()
            assertThat(f.requested).containsExactly(1L, 2L)
            assertThat(f.saved).containsExactly(1L, 2L)
            assertThat(f.stored).isEqualTo(2)
        }
    }

    @Test
    fun `wrong transaction or block evidence does not credit and matching reply recovers`() {
        Fixture(stored = 11, tip = 12, replay = 1).use { f ->
            for (bad in listOf(
                f.transaction().put("txid", "f1".repeat(32)),
                f.transaction().put("blockhash", "f2".repeat(32)),
                f.transaction().put("block", 13),
                f.transaction().put("confirmations", 0),
                f.transaction().apply { remove("valid") }
            )) {
                f.detail = bad
                assertThrows<BizException> { f.scan() }
            }
            assertThat(f.credits).isEmpty()
            assertThat(f.stored).isEqualTo(11)
            assertThat(f.saved).isEmpty()

            f.detail = f.transaction()
            f.scan()
            assertThat(f.credits).hasSize(1)
            assertThat(f.credits.single().amount).isEqualByComparingTo("1.25")
            assertThat(f.credits.single().hash).isEqualTo(f.txid)
            assertThat(f.saved).containsExactly(12L)
        }
    }

    @Test
    fun `an explicitly invalid but correctly identified confirmed Omni transaction creates no credit`() {
        Fixture(stored = 11, tip = 12, replay = 1).use { f ->
            f.detail = f.transaction().put("valid", false)
            f.scan()
            assertThat(f.credits).isEmpty()
            assertThat(f.saved).containsExactly(12L)
        }
    }

    private class Fixture(@Volatile var stored: Long, @Volatile var tip: Int, replay: Int) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        @Volatile var failedHeight: Long? = null
        val requested = CopyOnWriteArrayList<Long>()
        val saved = CopyOnWriteArrayList<Long>()
        private val cache = mock(CacheService::class.java) {
            when (it.getArgument<SysConfigKey>(0)) {
                SysConfigKey.OMNI_RPC_URL -> "http://127.0.0.1:${server.address.port}/"
                SysConfigKey.BTC_SCAN_BACK -> replay.toString()
                else -> error("Unexpected configuration call")
            }
        }
        private val rpc = RpcClient().apply { cacheService = cache }
        private val recipient = Address().apply { address = "watch-only fixture"; autoCollect = 0 }
        private val asset = Token().apply { tokenAddress = "31"; tokenSymbol = "FIX"; chainType = ChainType.BITCOIN }
        val txid = "aa".repeat(32)
        private val blockHash = "bb".repeat(32)
        val credits = CopyOnWriteArrayList<Deposit>()
        @Volatile var detail: ObjectNode? = null
        fun transaction() = mapper.createObjectNode().put("txid", txid).put("valid", true)
            .put("referenceaddress", recipient.address).put("propertyid", 31).put("type_int", 0)
            .put("block", 12).put("blockhash", blockHash).put("confirmations", 1).put("amount", "1.25")
        init {
            server.createContext("/") { ex ->
                ex.use {
                    val request = mapper.readTree(ex.requestBody.readAllBytes())
                    val response = mapper.createObjectNode().putNull("error")
                    response.set("id", request["id"])
                    when (request["method"].asString()) {
                        "getblockcount" -> response.put("result", tip)
                        "omni_listblocktransactions" -> {
                            val height = request["params"][0].longValue()
                            requested += height
                            if (height == failedHeight || height < 0) {
                                response.putNull("result")
                                response.putObject("error").put("code", -28).put("message", "Synthetic unavailable block")
                            } else response.putArray("result").apply { if (detail != null) add(txid) }
                        }
                        "getblockhash" -> {
                            check(request["params"][0].longValue() == 12L)
                            response.put("result", blockHash)
                        }
                        "omni_gettransaction" -> {
                            check(request["params"][0].asString() == txid)
                            response.set("result", detail ?: error("Missing fixture detail"))
                        }
                        else -> error("Fixture is read-only and has no other Omni method")
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    ex.responseHeaders.set("content-type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun scan() = SynServiceImpl().apply {
            rpcClient = rpc
            cacheService = cache
            walletAddressService = mock(AddressService::class.java) { listOf(recipient) }
            walletTokenService = mock(TokenService::class.java) { listOf(asset) }
            walletXService = WalletXServiceImpl()
            walletAddressTransactionService = mock(DepositService::class.java) {
                when (it.method.name) {
                    "getByHash" -> null
                    "insert" -> it.getArgument<Deposit>(0).also { row -> credits += row }
                    else -> error("Unexpected deposit call")
                }
            }
            walletBlockHeightService = mock(BlockHeightService::class.java) {
                when (it.method.name) {
                    "findByEntity" -> listOf(BlockHeight().apply { chainType = "OMNI"; height = stored })
                    "save" -> it.getArgument<BlockHeight>(0).also { row ->
                        stored = row.height
                        saved += row.height
                    }
                    else -> error("Unexpected checkpoint operation")
                }
            }
        }.synOMNI()

        override fun close() = server.stop(0)
    }
}
