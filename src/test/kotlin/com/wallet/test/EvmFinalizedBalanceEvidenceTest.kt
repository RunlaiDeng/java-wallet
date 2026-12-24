package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.EvmFinalizedBalanceEvidence
import java.math.BigInteger
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Actual research entry point and HTTP client, two disposable loopback RPC peers. */
class EvmFinalizedBalanceEvidenceTest {
    private val mapper = JsonMapper()
    private val now = Instant.parse("2026-12-24T19:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val genesis = "0x" + "11".repeat(32)
    private val block = "0x" + "22".repeat(32)
    private val next = "0x" + "33".repeat(32)
    private val account = "0x" + "44".repeat(20)
    private val contract = "0x" + "55".repeat(20)
    private val native = "0x10000000000000001"
    private val token = "0x" + "f".repeat(64)
    private val allow = setOf("eth_chainId", "eth_getBlockByNumber", "eth_getBalance", "eth_call")

    @Test
    fun usesLowerFinalizedBlockAndExactBalances() = pair { a, b ->
        b.finalizedHeight = 4097L
        val result = read(a, b)
        assertEquals(block, result.blockHash)
        assertEquals(BigInteger.valueOf(4096), result.height)
        assertEquals(now.minusSeconds(90), result.blockTime)
        assertEquals(BigInteger(native.substring(2), 16), result.nativeWei)
        assertEquals(BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE), result.tokenUnits)
        assertEquals(contract, result.tokenContract)
        assertEquals(account, result.account)
        val tag = mapper.readTree("""{"blockHash":"$block","requireCanonical":true}""")
        for (peer in listOf(a, b)) {
            assertEquals(listOf("eth_getBalance", "eth_call"), peer.stateReads().map { it["method"].asString() })
            for (request in peer.stateReads()) assertEquals(tag, request["params"][1])
            assertEquals(account, peer.stateReads()[0]["params"][0].asString())
            val call = peer.stateReads()[1]["params"][0]
            assertEquals(contract, call["to"].asString())
            assertEquals("0x70a08231" + "0".repeat(24) + account.substring(2), call["data"].asString())
            assertTrue(peer.requests.all { it["method"].asString() in allow })
            assertTrue(peer.requests.filter { it["method"].asString() == "eth_getBlockByNumber" }
                .all { it["params"][1].isBoolean && !it["params"][1].asBoolean() })
        }
    }

    @Test
    fun observesActualZeroWithoutAContractCall() = pair { a, b ->
        a.nativeReply = "0x0"
        b.nativeReply = "0x0"
        val result = read(a, b, includeToken = false)
        assertEquals(BigInteger.ZERO, result.nativeWei)
        assertEquals(null, result.tokenUnits)
        assertEquals(null, result.tokenContract)
        assertEquals(listOf("eth_getBalance"), a.stateReads().map { it["method"].asString() })
        assertEquals(listOf("eth_getBalance"), b.stateReads().map { it["method"].asString() })
    }

    @Test
    fun refusesWrongChainGenesisAndCanonicalBlock() {
        pair { a, b ->
            b.chainReply = "0x1"
            refused(a, b)
            assertTrue(a.stateReads().isEmpty() && b.stateReads().isEmpty())
        }
        pair { a, b ->
            b.genesisReply = next
            refused(a, b)
            assertTrue(a.stateReads().isEmpty() && b.stateReads().isEmpty())
        }
        pair { a, b ->
            b.canonicalHash = next
            refused(a, b)
            assertTrue(a.stateReads().isEmpty() && b.stateReads().isEmpty())
        }
    }

    @Test
    fun refusesStaleFutureAndBelowCheckpointBlocks() {
        for ((age, minimum) in listOf(181L to 4096L, -1L to 4096L, 90L to 4097L))
            pair { a, b ->
                a.age = age
                b.age = age
                assertThrows(BizException::class.java) { read(a, b, minimum = minimum) }
                assertTrue(a.stateReads().isEmpty() && b.stateReads().isEmpty())
            }
    }

    @Test
    fun doesNotConflateUnknownOrDisputedValuesWithZero() {
        pair { a, b -> b.nativeReply = "0x10000000000000002"; refused(a, b) }
        pair { a, b -> b.nativeReply = "0x00"; refused(a, b) }
        pair { a, b -> b.nativeReply = null; refused(a, b) }
        pair { a, b -> b.tokenReply = "0x"; refused(a, b) }
        pair { a, b -> b.tokenReply = "0x" + "0".repeat(64); refused(a, b) }
        pair { a, b ->
            b.rejectHashState = true
            refused(a, b)
            assertEquals(listOf("eth_getBalance"), b.stateReads().map { it["method"].asString() })
        }
    }

    @Test
    fun refusesChangedEvidenceAfterReadingState() {
        pair { a, b ->
            b.replaceCanonicalAfterBalance = true
            refused(a, b)
            assertFalse(b.stateReads().isEmpty())
        }
        pair { a, b ->
            b.rollbackFinalized = true
            refused(a, b)
            assertFalse(b.stateReads().isEmpty())
        }
        pair { a, b ->
            b.switchChainAfterBalance = true
            refused(a, b)
            assertFalse(b.stateReads().isEmpty())
        }
    }

    @Test
    fun retainsOriginalHashWhenFinalizedAdvances() = pair { a, b ->
        b.advanceFinalized = true
        assertEquals(block, read(a, b).blockHash)
    }

    @Test
    fun rejectsDuplicateOriginsAndInvalidInputBeforeRequests() = pair { a, b ->
        assertThrows(BizException::class.java) { evidence(a.url, a.url + "other") }
        assertThrows(BizException::class.java) { evidence(a.url, b.url).read("invalid", contract) }
        assertThrows(BizException::class.java) { evidence(a.url, b.url).read(account, "invalid") }
        assertTrue(a.requests.isEmpty() && b.requests.isEmpty())
    }

    private fun pair(verify: (Peer, Peer) -> Unit) = Peer().use { a -> Peer().use { b -> verify(a, b) } }
    private fun refused(a: Peer, b: Peer) {
        assertThrows(BizException::class.java) { read(a, b) }
    }

    private fun read(a: Peer, b: Peer, includeToken: Boolean = true, minimum: Long = 4096L) =
        evidence(a.url, b.url, minimum).read(account, contract.takeIf { includeToken })

    private fun evidence(a: String, b: String, minimum: Long = 4096L) =
        EvmFinalizedBalanceEvidence(a, b, "11155111", genesis, BigInteger.valueOf(minimum), Duration.ofSeconds(180), clock)

    private inner class Peer : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url = "http://127.0.0.1:" + server.address.port + "/"
        val requests = CopyOnWriteArrayList<JsonNode>()
        private val finalizedReads = AtomicInteger()
        private val balanceReads = AtomicInteger()
        @Volatile var age = 90L
        @Volatile var finalizedHeight = 4096L
        @Volatile var chainReply = "0xaa36a7"
        @Volatile var genesisReply = genesis
        @Volatile var canonicalHash = block
        @Volatile var nativeReply: String? = native
        @Volatile var tokenReply = token
        @Volatile var rejectHashState = false
        @Volatile var replaceCanonicalAfterBalance = false
        @Volatile var rollbackFinalized = false
        @Volatile var advanceFinalized = false
        @Volatile var switchChainAfterBalance = false

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    requests.add(request)
                    val reply = mapper.createObjectNode().put("jsonrpc", "2.0")
                    reply.set("id", request["id"])
                    when (request["method"].asString()) {
                        "eth_chainId" -> reply.put("result", if (switchChainAfterBalance && balanceReads.get() > 0) "0x1" else chainReply)
                        "eth_getBlockByNumber" -> {
                            val header = when (request["params"][0].asString()) {
                                "0x0" -> header(0, genesisReply)
                                "0x1000" -> header(4096, if (replaceCanonicalAfterBalance && balanceReads.get() > 0) next else canonicalHash)
                                "finalized" -> {
                                    val second = finalizedReads.incrementAndGet() > 1
                                    val height = finalizedHeight + if (second && rollbackFinalized) -1L
                                        else if (second && advanceFinalized) 1L else 0L
                                    header(height, if (height == 4096L) block else next)
                                }
                                else -> null
                            }
                            if (header == null) reply.putNull("result") else reply.set("result", header)
                        }
                        "eth_getBalance" -> {
                            balanceReads.incrementAndGet()
                            if (rejectHashState) reply.putObject("error").put("code", -32602).put("message", "invalid params")
                            else reply.put("result", nativeReply)
                        }
                        "eth_call" -> reply.put("result", tokenReply)
                        else -> reply.putObject("error").put("code", -32601).put("message", "read only")
                    }
                    val bytes = mapper.writeValueAsBytes(reply)
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun stateReads() = requests.filter { it["method"].asString() in setOf("eth_call", "eth_getBalance") }

        private fun header(height: Long, hash: String) = mapper.createObjectNode()
            .put("number", "0x" + height.toString(16)).put("hash", hash)
            .put("timestamp", "0x" + (now.epochSecond - age + if (height == 4097L) 12 else 0).toString(16))

        override fun close() = server.stop(0)
    }
}
