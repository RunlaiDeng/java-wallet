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
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** The real queued importer using synthetic read/import RPC replies on a disposable loopback endpoint. */
class BitcoinDescriptorWatchOnlyTest {
    @Test
    fun `Bitcoin descriptor mode imports the matching public address and preserves legacy Dash routing`() {
        Fixture(includeDash = true).use { f ->
            f.run()
            assertThat(f.acknowledged).containsExactlyInAnyOrder(1L, 2L)
            assertThat(f.descriptorCalls).containsExactly("getwalletinfo", "getdescriptorinfo", "importdescriptors")
            assertThat(f.legacyCalls).containsExactly("/dash")
        }
    }

    @Test
    fun `a private-key-enabled wallet leaves the row pending without attempting import`() {
        Fixture().use { f ->
            f.wallet.put("private_keys_enabled", true)
            f.run()
            assertThat(f.acknowledged).isEmpty()
            assertThat(f.descriptorCalls).containsExactly("getwalletinfo")
            assertThat(f.legacyCalls).isEmpty()
        }
    }

    @Test
    fun `an unrelated returned descriptor leaves the row pending and never calls import`() {
        Fixture().use { f ->
            f.info.put("descriptor", "addr(another-public-address)#8euynd9j")
            f.run()
            assertThat(f.acknowledged).isEmpty()
            assertThat(f.descriptorCalls).containsExactly("getwalletinfo", "getdescriptorinfo")
            assertThat(f.legacyCalls).isEmpty()
        }
    }

    @Test
    fun `a per-item import failure holds the queue row and retry clears precisely that row`() {
        Fixture().use { f ->
            f.result.put("success", false)
            f.run()
            assertThat(f.acknowledged).isEmpty()
            assertThat(f.legacyCalls).isEmpty()
            f.result.put("success", true)
            f.run()
            assertThat(f.acknowledged).containsExactly(1L)
            assertThat(f.descriptorCalls).containsExactly(
                "getwalletinfo", "getdescriptorinfo", "importdescriptors",
                "getwalletinfo", "getdescriptorinfo", "importdescriptors"
            )
        }
    }

    private class Fixture(includeDash: Boolean = false) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        val wallet = mapper.createObjectNode().put("private_keys_enabled", false)
        val info = mapper.createObjectNode().put("descriptor", DESCRIPTOR).put("checksum", "8euynd9j")
            .put("hasprivatekeys", false).put("isrange", false)
        var result = mapper.createObjectNode().put("success", true)
        val descriptorCalls = CopyOnWriteArrayList<String>()
        val legacyCalls = CopyOnWriteArrayList<String>()
        val acknowledged = CopyOnWriteArrayList<Long>()
        private val rows = listOf(WaitImport().apply { id = 1L; chainType = ChainType.BITCOIN; address = ADDRESS }) +
            if (includeDash) listOf(WaitImport().apply { id = 2L; chainType = ChainType.DASH; address = "dash-legacy-fixture" })
            else emptyList()
        private val base = "http://127.0.0.1:${server.address.port}"
        private val service = SynServiceImpl().apply {
            walletProperties = WalletProperties(bitcoin = WalletProperties.BitcoinProps("$base/wallet/watchonly"))
            rpcClient = RpcClient().apply {
                cacheService = mock(CacheService::class.java) {
                    when (it.getArgument<SysConfigKey>(0)) {
                        SysConfigKey.OMNI_RPC_URL -> "$base/legacy-btc"
                        SysConfigKey.DASH_RPC_URL -> "$base/dash"
                        else -> error("Unexpected configured endpoint")
                    }
                }
            }
            walletWaitImportService = mock(WaitImportService::class.java) {
                when (it.method.name) {
                    "findAll" -> rows.filterNot { row -> row.id in acknowledged }
                    "deleteById" -> { acknowledged += it.getArgument<Long>(0); null }
                    else -> error("Unexpected queue operation")
                }
            }
        }

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    val method = request["method"].asString()
                    val params = request["params"]
                    val response = mapper.createObjectNode().putNull("error")
                    response.set("id", request["id"])
                    if (exchange.requestURI.path == "/wallet/watchonly") {
                        descriptorCalls += method
                        when (method) {
                            "getwalletinfo" -> {
                                check(params.size() == 0)
                                response.set("result", wallet)
                            }
                            "getdescriptorinfo" -> {
                                check(params.size() == 1 && params[0].asString() == "addr($ADDRESS)")
                                response.set("result", info)
                            }
                            "importdescriptors" -> {
                                check(params.size() == 1 && params[0].isArray && params[0].size() == 1)
                                val item = params[0][0]
                                check(item["desc"].asString() == DESCRIPTOR && item["timestamp"].asString() == "now")
                                check(!item["active"].asBoolean() && item["label"].asString() == "wallet")
                                response.putArray("result").add(result)
                            }
                            else -> error("Unexpected descriptor RPC")
                        }
                    } else {
                        legacyCalls += exchange.requestURI.path
                        check(method == "importaddress")
                        if (exchange.requestURI.path == "/legacy-btc") {
                            response.putNull("result")
                            response.putObject("error").put("code", -32601).put("message", "Method not found")
                        } else response.putNull("result")
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    exchange.responseHeaders.set("content-type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun run() = service.synImportAddress()
        override fun close() = server.stop(0)
    }

    companion object {
        // Public P2WPKH script with a fixed repeated hash from the isolated regtest fixture.
        private const val ADDRESS = "bcrt1q42424242424242424242424242424242rt8pnt"
        private const val DESCRIPTOR = "addr($ADDRESS)#8euynd9j"
    }
}
