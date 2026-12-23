package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.rpc.TrxApi
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.client.RestTemplate
import tools.jackson.databind.json.JsonMapper

/** Checks the real transport shape against loopback; fixture carries no signed or funded transaction. */
class TronBroadcastBoundaryTest {
    private val mapper = JsonMapper()
    private val id = "12".repeat(32)
    private val alternate = "34".repeat(32)

    @Test
    fun `accepts standard positive result and matching top level id`() {
        withReply("""{"result":true,"txid":"${id.uppercase()}"}""") { api, calls ->
            val answer = api.broadcastTransaction(mapper.createObjectNode().put("txID", id))
            assertThat(answer["txid"].asString().lowercase()).isEqualTo(id)
            assertThat(calls).containsExactly("/wallet/broadcasttransaction")
        }
    }

    @Test
    fun `missing rejected inconsistent and nested ids do not become acknowledgements`() {
        for (reply in listOf(
            """{"txid":"$id","code":"SERVER_BUSY"}""",
            """{"result":false,"txid":"$id"}""",
            """{"result":true,"txid":"$alternate"}""",
            """{"result":true,"transaction":{"txID":"$id"}}""",
            """{"result":"true","txid":"$id"}""",
            """{"result":true,"txid":"$id","code":"OTHER_ERROR"}"""
        )) withReply(reply) { api, calls ->
            assertThrows<BizException> { api.broadcastTransaction(mapper.createObjectNode().put("txID", id)) }
            assertThat(calls).containsExactly("/wallet/broadcasttransaction")
        }
    }

    @Test
    fun `rejects an absent attempted hash before contacting the node`() {
        withReply("""{"result":true,"txid":"$id"}""") { api, calls ->
            assertThrows<BizException> { api.broadcastTransaction(mapper.createObjectNode()) }
            assertThat(calls).isEmpty()
        }
    }

    private fun withReply(json: String, run: (TrxApi, List<String>) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            exchange.use {
                calls += exchange.requestURI.path
                exchange.requestBody.readAllBytes()
                val body = json.toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.write(body)
            }
        }
        server.start()
        try {
            run(TrxApi("http://127.0.0.1:${server.address.port}", RestTemplate()), calls)
        } finally {
            server.stop(0)
        }
    }
}
