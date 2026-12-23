package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.handler.service.impl.SynServiceImpl
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.BlockHeightService
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.BlockHeight
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper
import wf.bitcoin.javabitcoindrpcclient.GenericRpcException

/** Actual scanner and pinned Bitcoin RPC client, using only read operations on loopback. */
class UtxoCheckpointReplayTest {
    @Test
    fun `a lagging node leaves the stored checkpoint untouched and catchup advances it`() {
        Fixture(stored = 12, tip = 11, replay = 2).use { f ->
            assertThrows<BizException> { f.scan() }
            assertThat(f.requested).isEmpty()
            assertThat(f.saved).isEmpty()

            f.tip = 13
            f.scan()
            assertThat(f.requested).containsExactly(12L, 13L)
            assertThat(f.saved).containsExactly(13L)
            assertThat(f.stored).isEqualTo(13)
        }
    }

    @Test
    fun `an interrupted historical replay never persists a lower fork height`() {
        Fixture(stored = 12, tip = 13, replay = 3, chain = ChainType.LITECOIN).use { f ->
            f.unavailable = 12L
            assertThrows<GenericRpcException> { f.scan() }
            assertThat(f.requested).containsExactly(11L, 12L)
            assertThat(f.saved).isEmpty()
            assertThat(f.stored).isEqualTo(12)

            f.unavailable = null
            f.scan()
            assertThat(f.requested).containsExactly(11L, 12L, 11L, 12L, 13L)
            assertThat(f.saved).containsExactly(13L)
        }
    }

    @Test
    fun `a new chain does not query negative heights or genesis when replay exceeds its tip`() {
        Fixture(stored = 0, tip = 2, replay = 6).use { f ->
            f.scan()
            assertThat(f.requested).containsExactly(1L, 2L)
            assertThat(f.saved).containsExactly(1L, 2L)
        }
    }

    @Test
    fun `a replay at an unchanged tip still inspects historical blocks without rewriting the cursor`() {
        Fixture(stored = 12, tip = 12, replay = 2).use { f ->
            f.scan()
            assertThat(f.requested).containsExactly(11L, 12L)
            assertThat(f.saved).isEmpty()
            assertThat(f.stored).isEqualTo(12)
        }
    }

    @Test
    fun `a scanner without tracked addresses advances only newly seen heights`() {
        Fixture(stored = 12, tip = 14, replay = 5, tracked = false).use { f ->
            f.scan()
            assertThat(f.requested).isEmpty()
            assertThat(f.saved).containsExactly(13L, 14L)
        }
    }

    private class Fixture(
        @Volatile var stored: Long,
        @Volatile var tip: Int,
        replay: Int,
        val chain: String = ChainType.BITCOIN,
        val tracked: Boolean = true
    ) : AutoCloseable {
        @Volatile var unavailable: Long? = null
        val saved = CopyOnWriteArrayList<Long>()
        val requested = CopyOnWriteArrayList<Long>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        private val cache = mock(CacheService::class.java) {
            when (it.getArgument<SysConfigKey>(0)) {
                SysConfigKey.BTC_SCAN_BACK -> replay.toString()
                SysConfigKey.OMNI_RPC_URL, SysConfigKey.LTC_RPC_URL -> "http://127.0.0.1:${server.address.port}/"
                else -> error("Unexpected fixture configuration")
            }
        }
        private val rpc = RpcClient().apply { cacheService = cache }

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    val response = mapper.createObjectNode().putNull("error")
                    response.set("id", request["id"])
                    when (request["method"].asString()) {
                        "getblockcount" -> response.put("result", tip)
                        "getblockhash" -> {
                            val height = request["params"][0].longValue()
                            requested += height
                            if (height == unavailable || height < 0) {
                                response.putNull("result")
                                response.putObject("error").put("code", -8).put("message", "Fixture block unavailable")
                            } else response.put("result", height.toString(16).padStart(64, '0'))
                        }
                        "getblock" -> {
                            val hash = request["params"][0].asString()
                            val height = hash.takeLast(8).toInt(16)
                            response.putObject("result").put("hash", hash).put("height", height)
                                .put("confirmations", tip - height + 1).putArray("tx")
                        }
                        else -> error("Unexpected non-block RPC")
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    exchange.responseHeaders.set("content-type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun scan() = SynServiceImpl().apply {
            cacheService = cache
            walletAddressService = mock(AddressService::class.java) {
                check(it.method.name == "findByType" && it.getArgument<String>(0) == chain)
                if (tracked) listOf(Address().apply { address = "synthetic-tracked-address" }) else emptyList<Address>()
            }
            walletBlockHeightService = mock(BlockHeightService::class.java) {
                when (it.method.name) {
                    "findByEntity" -> listOf(BlockHeight().apply { chainType = chain; height = stored })
                    "save" -> it.getArgument<BlockHeight>(0).also { row ->
                        stored = row.height
                        saved += row.height
                    }
                    else -> error("Unexpected checkpoint operation")
                }
            }
        }.synBTCOrFork(rpc.bitcoinStyleRpc(chain), chain)

        override fun close() = server.stop(0)
    }
}
