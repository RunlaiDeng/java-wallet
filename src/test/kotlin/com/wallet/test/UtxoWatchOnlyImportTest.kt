package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.handler.service.impl.SynServiceImpl
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.WaitImportService
import com.wallet.entity.domain.WaitImport
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper

/** Actual queue consumer and Bitcoin RPC client; only synthetic watch-only responses on loopback. */
class UtxoWatchOnlyImportTest {
    @Test
    fun `explicit null watch only replies from the configured endpoints acknowledge their exact rows`() {
        val a = row(1L, ChainType.BITCOIN, "btc-watch-fixture")
        val b = row(2L, ChainType.DASH, "dash-watch-fixture")
        Fixture(a, b).use { f ->
            f.replies[a.address] = ""","result":null,"error":null"""
            f.replies[b.address] = ""","jsonrpc":"2.0","result":null"""
            f.run()
            assertThat(f.acknowledged).containsExactlyInAnyOrder(1L, 2L)
            assertThat(f.calls).containsExactlyInAnyOrder("/btc" to a.address, "/dash" to b.address)
        }
    }

    @Test
    fun `unknown or incomplete chain rows remain pending and do not affect valid imports`() {
        val valid = row(10L, ChainType.BITCOIN, "valid-watch-fixture")
        Fixture(
            row(11L, "unconfigured-future-chain", "unknown-chain"),
            row(12L, null, "missing-chain"),
            row(13L, ChainType.BITCOIN, ""),
            row(14L, ChainType.LITECOIN, "missing-rpc-configuration"),
            valid
        ).use { f ->
            f.run()
            assertThat(f.acknowledged).containsExactly(10L)
            assertThat(f.calls).containsExactly("/btc" to valid.address)
        }
    }

    @Test
    fun `ambiguous replies stay queued and a later exact acknowledgment only clears its own row`() {
        val missing = row(20L, ChainType.BITCOIN, "missing-result")
        val notNull = row(21L, ChainType.BITCOIN, "unexpected-result")
        val rpcError = row(22L, ChainType.DASH, "node-error")
        val wrongId = row(23L, ChainType.DASH, "wrong-id")
        val valid = row(24L, ChainType.DASH, "valid")
        Fixture(missing, notNull, rpcError, wrongId, valid).use { f ->
            f.replies[missing.address] = ""","error":null"""
            f.replies[notNull.address] = ""","result":false,"error":null"""
            f.replies[rpcError.address] = ""","result":null,"error":{"code":-4,"message":"import failed"}"""
            f.replies[wrongId.address] = """{"id":"not-our-id","result":null}"""
            f.run()
            assertThat(f.acknowledged).containsExactly(24L)
            assertThat(f.calls.map { it.second }).containsExactlyInAnyOrder(
                missing.address, notNull.address, rpcError.address, wrongId.address, valid.address
            )
            f.replies[missing.address] = ""","result":null,"error":null"""
            f.run()
            assertThat(f.acknowledged).containsExactly(24L, 20L)
            assertThat(f.calls.count { it.second == valid.address }).isEqualTo(1)
        }
    }

    private fun row(id: Long, chain: String?, address: String) = WaitImport().apply {
        this.id = id
        chainType = chain
        this.address = address
    }

    private class Fixture(vararg entries: WaitImport) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        val replies = ConcurrentHashMap<String, String>()
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        val acknowledged = CopyOnWriteArrayList<Long>()
        private val service = SynServiceImpl().apply {
            walletProperties = WalletProperties()
            rpcClient = RpcClient().apply {
                cacheService = mock(CacheService::class.java) {
                    check(it.method.name == "getSysConfig")
                    when (it.getArgument<SysConfigKey>(0)) {
                        SysConfigKey.OMNI_RPC_URL -> "http://127.0.0.1:${server.address.port}/btc"
                        SysConfigKey.DASH_RPC_URL -> "http://127.0.0.1:${server.address.port}/dash"
                        SysConfigKey.LTC_RPC_URL -> ""
                        else -> error("Unexpected configuration access")
                    }
                }
            }
            walletWaitImportService = mock(WaitImportService::class.java) {
                when (it.method.name) {
                    "findAll" -> entries.filterNot { row -> row.id in acknowledged }
                    "deleteById" -> { acknowledged += it.getArgument<Long>(0); null }
                    else -> error("Unexpected queue operation ${it.method.name}")
                }
            }
        }

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    check(request["method"].asString() == "importaddress")
                    val params = request["params"]
                    check(params.size() == 3 && params[1].asString() == "wallet" && !params[2].asBoolean())
                    val address = params[0].asString()
                    calls += exchange.requestURI.path to address
                    val preset = replies[address] ?: ""","result":null,"error":null"""
                    val json = if (preset.startsWith("{")) preset else """{"id":${request["id"]}$preset}"""
                    val bytes = json.toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun run() = service.synImportAddress()
        override fun close() = server.stop(0)
    }
}
