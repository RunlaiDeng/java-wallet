package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.handler.service.impl.SynServiceImpl
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.BlockHeightService
import com.wallet.biz.service.TokenService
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

/** Real Ethereum synchronization entrypoint with real JSON-RPC decoding and only loopback reads. */
class EvmCheckpointReplayTest {
    @Test
    fun `lagging Ethereum node cannot replace saved progress and can catch up later`() {
        Fixture(checkpoint = 100L, tip = 99L).use { f ->
            assertThrows<BizException> { f.scan() }
            assertThat(f.requested).isEmpty()
            assertThat(f.saved).isEmpty()
            assertThat(f.checkpoint).isEqualTo(100L)
            f.tip = 101L
            f.scan()
            assertThat(f.requested).containsExactlyElementsOf((96L..101L).toList())
            assertThat(f.saved).containsExactly(101L)
        }
    }

    @Test
    fun `a failure during legitimate backscan keeps the full checkpoint and resumes safely`() {
        Fixture(checkpoint = 100L, tip = 101L).use { f ->
            f.unavailableAt = 99L
            assertThrows<BizException> { f.scan() }
            assertThat(f.requested).containsExactly(96L, 97L, 98L, 99L)
            assertThat(f.saved).isEmpty()
            assertThat(f.checkpoint).isEqualTo(100L)
            f.unavailableAt = null
            f.scan()
            assertThat(f.requested).containsExactlyElementsOf((96L..99L).toList() + (96L..101L).toList())
            assertThat(f.saved).containsExactly(101L)
        }
    }

    @Test
    fun `young chain and unchanged empty address behavior cannot produce backward writes`() {
        Fixture(checkpoint = 0L, tip = 2L).use { f ->
            f.scan()
            assertThat(f.requested).containsExactly(1L, 2L)
            assertThat(f.saved).containsExactly(1L, 2L)
        }
        Fixture(checkpoint = 100L, tip = 101L, watchAddresses = false).use { f ->
            f.scan()
            assertThat(f.requested).isEmpty()
            assertThat(f.saved).containsExactly(101L)
            f.scan()
            assertThat(f.saved).containsExactly(101L)
        }
    }

    private class Fixture(
        @Volatile var checkpoint: Long,
        @Volatile var tip: Long,
        watchAddresses: Boolean = true
    ) : AutoCloseable {
        private val mapper = JsonMapper()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        @Volatile var unavailableAt: Long? = null
        val requested = CopyOnWriteArrayList<Long>()
        val saved = CopyOnWriteArrayList<Long>()
        private val cache = mock(CacheService::class.java) {
            when (val key = it.getArgument<SysConfigKey>(0)) {
                SysConfigKey.ETH_RPC_URL -> "http://127.0.0.1:${server.address.port}/"
                SysConfigKey.ETH_SCAN_BACK -> "6"
                else -> error("Unexpected configuration $key")
            }
        }
        private val scanner = SynServiceImpl().apply {
            rpcClient = RpcClient().also { it.cacheService = cache }
            cacheService = cache
            walletAddressService = mock(AddressService::class.java) {
                if (watchAddresses) listOf(Address().apply { address = "0x" + "12".repeat(20) }) else emptyList<Address>()
            }
            walletTokenService = mock(TokenService::class.java) { emptyList<Any>() }
            walletBlockHeightService = mock(BlockHeightService::class.java) {
                when (it.method.name) {
                    "findByEntity" -> listOf(BlockHeight().apply { chainType = ChainType.ETHEREUM; height = checkpoint })
                    "save" -> it.getArgument<BlockHeight>(0).also { row -> checkpoint = row.height; saved += row.height }
                    else -> error("Unexpected checkpoint operation")
                }
            }
        }
        init {
            server.createContext("/") { ex ->
                ex.use {
                    val request = mapper.readTree(ex.requestBody.readAllBytes())
                    val response = mapper.createObjectNode().put("jsonrpc", "2.0")
                    response.set("id", request["id"])
                    when (val method = request["method"].asString()) {
                        "eth_blockNumber" -> response.put("result", "0x${tip.toString(16)}")
                        "eth_getBlockByNumber" -> {
                            check(request["params"][1].asBoolean())
                            val raw = request["params"][0].asString()
                            val height = raw.removePrefix("0x").toLongOrNull(16)
                            if (height != null) requested += height
                            if (height == null || height < 0L || height == unavailableAt) {
                                response.putObject("error").put("code", -32000).put("message", "Synthetic unavailable block")
                            } else {
                                response.putObject("result").put("number", raw)
                                    .put("hash", "0x" + raw.drop(2).padStart(64, '0')).putArray("transactions")
                            }
                        }
                        else -> error("Loopback fixture only serves read-only height and block requests: $method")
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    ex.responseHeaders.set("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun scan() = scanner.synETH()
        override fun close() = server.stop(0)
    }
}
