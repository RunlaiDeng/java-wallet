package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.domain.dict.ErrorCode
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

    @Test
    fun `legacy adapter returns the attempted ID for a standard nodal acknowledgement`() {
        withReply("""{"result":true,"txid":"${id.uppercase()}"}""") { api, calls ->
            assertThat(id).isEqualTo(api.submitLegacy(attempt()))
            assertThat(calls).containsExactly("/wallet/broadcasttransaction")
        }
    }

    @Test
    fun `legacy adapter does not promote a rejected or mismatched response into a transaction ID`() {
        for (reply in listOf(
            """{"code":"SERVER_BUSY","txid":"$id"}""",
            """{"result":false,"txid":"$id"}""",
            """{"result":true,"txid":"$alternate"}""",
            """{"result":true,"transaction":{"txID":"$id"}}"""
        )) withReply(reply) { api, calls ->
            val failure = assertThrows<BizException> { api.submitLegacy(attempt()) }
            assertThat(failure.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            assertThat(failure.msg).contains(id, "reconcile")
            assertThat(calls).containsExactly("/wallet/broadcasttransaction")
        }
    }

    @Test
    fun `legacy transport failure preserves the original ID for review and does not retry`() {
        withReply("""{"message":"Unavailable"}""", 503) { api, calls ->
            val failure = assertThrows<BizException> { api.submitLegacy(attempt()) }
            assertThat(failure.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            assertThat(failure.msg).contains(id, "reconcile")
            assertThat(calls).containsExactly("/wallet/broadcasttransaction")
        }
    }

    @Test
    fun `legacy adapter rejects a missing original ID before any node call`() {
        withReply("""{"result":true,"txid":"$id"}""") { api, calls ->
            assertThrows<BizException> { api.submitLegacy(mapper.createObjectNode()) }
            assertThat(calls).isEmpty()
        }
    }

    private fun attempt() = mapper.createObjectNode().put("txID", id)

    private fun withReply(json: String, status: Int = 200, run: (TrxApi, List<String>) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            exchange.use {
                calls += exchange.requestURI.path
                exchange.requestBody.readAllBytes()
                val body = json.toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, body.size.toLong())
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
