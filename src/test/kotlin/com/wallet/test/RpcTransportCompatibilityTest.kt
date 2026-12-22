package com.wallet.test

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.wallet.biz.rpc.EthRpc
import io.eblock.eos4j.Rpc
import java.math.BigInteger
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.web3j.protocol.core.DefaultBlockParameterName

/** Run the actual wire clients against local read-only fixtures rather than live networks. */
class RpcTransportCompatibilityTest {
    @Test
    fun `web3j reads a balance greater than the JavaScript exact integer limit`() {
        fixture("/") { req ->
            val body = req.requestBody.bufferedReader().use { it.readText() }
            assertThat(req.requestMethod).isEqualTo("POST")
            assertThat(body).contains("eth_getBalance", "0x0000000000000000000000000000000000000001", "latest")
            val requestId = Regex(""""id"\s*:\s*(\d+)""").find(body)!!.groupValues[1]
            """{"jsonrpc":"2.0","id":${requestId},"result":"0x20000000000001"}"""
        }.use { test ->
            val rpc = EthRpc(test.url)
            try {
                val response = rpc.ethGetBalance("0x0000000000000000000000000000000000000001",
                    DefaultBlockParameterName.LATEST).send()
                assertThat(rpc.handleError(response).balance).isEqualTo(BigInteger("9007199254740993"))
            } finally {
                rpc.shutdown()
            }
        }
    }

    @Test
    fun `legacy EOS SDK metadata decodes through the upgraded Retrofit transport`() {
        val chainId = "11".repeat(32)
        fixture("/v1/chain/get_info") { req ->
            assertThat(req.requestURI.path).isEqualTo("/v1/chain/get_info")
            """{"chain_id":"${chainId}","head_block_num":42,"last_irreversible_block_num":40}"""
        }.use { test ->
            val response = Rpc(test.url).chainInfo
            assertThat(response.chainId).isEqualTo(chainId)
            assertThat(response.lastIrreversibleBlockNum).isEqualTo(40L)
        }
    }

    private fun fixture(path: String, reply: (HttpExchange) -> String): LocalFixture {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val failure = AtomicReference<Throwable>()
        server.createContext(path) { req ->
            req.use {
                try {
                    val contents = reply(req).toByteArray(Charsets.UTF_8)
                    req.responseHeaders.set("Content-Type", "application/json")
                    req.sendResponseHeaders(200, contents.size.toLong())
                    req.responseBody.write(contents)
                } catch (error: Throwable) {
                    failure.set(error)
                    req.sendResponseHeaders(500, -1)
                }
            }
        }
        server.start()
        return LocalFixture(server, failure)
    }

    private class LocalFixture(private val server: HttpServer, private val failure: AtomicReference<Throwable>) : AutoCloseable {
        val url: String get() = "http://127.0.0.1:${server.address.port}/"
        override fun close() {
            server.stop(0)
            failure.get()?.let { throw AssertionError("Local RPC fixture failed", it) }
        }
    }
}
