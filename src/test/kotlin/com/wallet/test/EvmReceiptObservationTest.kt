package com.wallet.test

import com.wallet.api.controller.WalletController
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.entity.domain.User
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.DailyOutboundBudget
import com.wallet.biz.outbound.EvmBlockAnchor
import com.wallet.biz.outbound.EvmReceiptReads
import com.wallet.biz.outbound.EvmReceiptRpc
import com.wallet.biz.outbound.EvmReceiptScope
import com.wallet.biz.outbound.EvmReceiptService
import com.wallet.biz.outbound.EvmReceiptVerifier
import com.wallet.biz.outbound.EvmSavedObservation
import com.wallet.biz.outbound.EvmSignedEnvelope
import com.wallet.biz.outbound.EvmSpendAuthority
import com.wallet.biz.rpc.RpcClient
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

private val chain = 11155111.toBigInteger()
private val tx = "0x" + "76".repeat(32)
private val firstBlock = "0x" + "54".repeat(32)
private val otherBlock = "0x" + "64".repeat(32)
private const val sender = "0x0000000000000000000000000000000000000001"
private const val recipient = "0x0000000000000000000000000000000000000002"
private val mapper = JsonMapper()
private val actor = EvmSpendAuthority.withdrawal(5, "receipt-fixture")
private val scope = EvmReceiptScope("fixture", chain, tx, sender, BigInteger.valueOf(7))

class EvmReceiptObservationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `canonical inclusion reports depth separately from reverted EVM execution`() {
        val rpc = ReceiptFixtureRpc(execution = "0x0")
        val result = EvmReceiptVerifier(rpc, 12).verify(scope, null)
        assertThat(result.response.observation).isEqualTo("DEPTH_REACHED")
        assertThat(result.response.confirmationCount).isEqualTo("12")
        assertThat(result.response.execution).isEqualTo("REVERTED")
        assertThat(result.newlyObserved).isEqualTo(EvmBlockAnchor(100.toBigInteger(), firstBlock, 0, false))
        assertThat(rpc.calls).containsExactly("chain", "tx", "receipt", "height", "block:100", "height", "block:100", "chain")

        val next = EvmReceiptVerifier(ReceiptFixtureRpc(head = "0x64"), 12).verify(scope, null)
        assertThat(next.response.observation).isEqualTo("INCLUDED")
        assertThat(next.response.confirmationCount).isEqualTo("1")
        assertThat(next.response.execution).isEqualTo("SUCCESS")
    }

    @Test
    fun `confirmation depth cannot exceed the late head sample`() {
        val shallow = EvmReceiptVerifier(ReceiptFixtureRpc(endHead = "0x68"), 12).verify(scope, null)
        assertThat(shallow.response.observation).isEqualTo("INCLUDED")
        assertThat(shallow.response.confirmationCount).isEqualTo("5")
        val advanced = EvmReceiptVerifier(ReceiptFixtureRpc(head = "0x68", endHead = "0x6f"), 12).verify(scope, null)
        assertThat(advanced.response.observation).isEqualTo("INCLUDED")
        assertThat(advanced.response.confirmationCount).isEqualTo("5")

        assertThrows<BizException> {
            EvmReceiptVerifier(ReceiptFixtureRpc(endHead = "0x63"), 12).verify(scope, null)
        }
        assertThrows<BizException> {
            EvmReceiptVerifier(ReceiptFixtureRpc(endHead = "0x063"), 12).verify(scope, null)
        }
    }

    @Test
    fun `late below-anchor head cannot turn a prior anchor into sticky reorg evidence`() {
        val old = EvmSavedObservation(EvmBlockAnchor(100.toBigInteger(), firstBlock, 0, true), false)
        val lagging = ReceiptFixtureRpc(canonicalHash = otherBlock, endHead = "0x63",
            noReceipt = true, noTransaction = true)
        assertThrows<BizException> { EvmReceiptVerifier(lagging, 12).verify(scope, old) }
        val replacement = ReceiptFixtureRpc(canonicalHash = otherBlock, endHead = "0x64",
            noReceipt = true, noTransaction = true)
        assertThat(EvmReceiptVerifier(replacement, 12).verify(scope, old).response.observation)
            .isEqualTo("REORG_DETECTED")
    }

    @Test
    fun `bad chain malformed values mismatched sender nonce hash index and block never give observations`() {
        val broken = listOf(
            ReceiptFixtureRpc(chainHex = "0x1"),
            ReceiptFixtureRpc(reportedHash = otherBlock),
            ReceiptFixtureRpc(nonce = "0x8"),
            ReceiptFixtureRpc(reportedSender = recipient),
            ReceiptFixtureRpc(v = "0x1b"),
            ReceiptFixtureRpc(head = "0x63"),
            ReceiptFixtureRpc(head = "0x0100"),
            ReceiptFixtureRpc(execution = "0x2"),
            ReceiptFixtureRpc(canonicalHash = otherBlock),
            ReceiptFixtureRpc(indexedHash = otherBlock),
            ReceiptFixtureRpc(endChainHex = "0x1")
        )
        for (fixture in broken) assertThrows<BizException> { EvmReceiptVerifier(fixture, 12).verify(scope, null) }
        assertThat(broken.first().calls).containsExactly("chain")
    }

    @Test
    fun `absent receipt is not payment and a missing historical block is not reorg evidence`() {
        val pending = ReceiptFixtureRpc(noReceipt = true, pending = true)
        val missing = ReceiptFixtureRpc(noReceipt = true, noTransaction = true)
        assertThat(EvmReceiptVerifier(pending, 12).verify(scope, null).response.observation).isEqualTo("PENDING")
        assertThat(EvmReceiptVerifier(missing, 12).verify(scope, null).response.observation).isEqualTo("NOT_SEEN")
        assertThrows<BizException> { EvmReceiptVerifier(ReceiptFixtureRpc(noReceipt = true), 12).verify(scope, null) }
        val old = EvmSavedObservation(EvmBlockAnchor(100.toBigInteger(), firstBlock, 0, true), false)
        assertThrows<BizException> { EvmReceiptVerifier(missing, 12).verify(scope, old) }
        assertThrows<BizException> { EvmReceiptVerifier(ReceiptFixtureRpc(missingBlock = true), 12).verify(scope, old) }
        assertThrows<BizException> {
            EvmReceiptVerifier(ReceiptFixtureRpc(canonicalHash = otherBlock, inconsistentReplacement = true), 12).verify(scope, old)
        }
    }

    @Test
    fun `sticky reorg survives separately verified workers without changing holds or allowing another nonce`() {
        DurableFixture(temp).use { db ->
            val limit = DailyOutboundBudget.Limit("native", BigInteger.ONE, BigInteger.TEN)
            val engine = db.engine()
            assertThrows<BizException> {
                engine.execute(actor, "eip155:$chain", sender, listOf("fixture"), limit, { scope.nonce },
                    { EvmSignedEnvelope.Validated("no fixture signature", tx) }, {}, { throw IOException("fixture lost reply") })
            }
            val state = listOf("wallet_outbound_intent", "wallet_outbound_reservation", "wallet_outbound_day_budget",
                "wallet_outbound_day_hold", "wallet_outbound_evm_lane")
            fun spendingRows() = state.map { table ->
                db.jdbc.queryForList("SELECT * FROM $table").map { row ->
                    row.mapValues { (_, v) -> if (v is ByteArray) v.toList() else v }
                }
            }
            val untouched = spendingRows()
            val observer = observationService(db.source)
            assertThrows<BizException> { observer.observe(EvmSpendAuthority.withdrawal(6, actor.key)) { error("must not reach RPC") } }
            if (db.mysql) {
                val barrier = Files.createDirectory(temp.resolve("receipt-workers"))
                val first = fork("anchor", barrier, "first")
                val second = fork("anchor", barrier, "second")
                // Each observer reaches the node fixture only after reading
                // the empty evidence table. Then both may race to insert.
                try {
                    val expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                    while (!Files.exists(barrier.resolve("first.ready")) || !Files.exists(barrier.resolve("second.ready"))) {
                        check(first.isAlive && second.isAlive && System.nanoTime() < expiry)
                        Thread.sleep(15)
                    }
                    Files.createFile(barrier.resolve("go"))
                    assertThat(read(first)).contains("OBSERVATION_DEPTH_REACHED")
                    assertThat(read(second)).contains("OBSERVATION_DEPTH_REACHED")
                } finally {
                    if (first.isAlive) first.destroyForcibly()
                    if (second.isAlive) second.destroyForcibly()
                }
                assertThat(read(fork("reorg"))).contains("OBSERVATION_REORG_DETECTED")
            } else {
                assertThat(observer.observe(actor) { ReceiptFixtureRpc() }.observation).isEqualTo("DEPTH_REACHED")
                assertThat(observationService(db.source).observe(actor) {
                    ReceiptFixtureRpc(canonicalHash = otherBlock, noReceipt = true, noTransaction = true)
                }.observation).isEqualTo("REORG_DETECTED")
            }
            val historical = observationService(db.source).observe(actor) { error("Sticky record must not reach RPC") }
            assertThat(historical.blockHash).isEqualTo(firstBlock)
            assertThat(historical.observation).isEqualTo("REORG_DETECTED")
            assertThat(historical.execution).isNull()
            assertThat(historical.confirmationCount).isNull()
            assertThat(spendingRows()).isEqualTo(untouched)
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM wallet_evm_receipt_observation WHERE reorged=1", Int::class.java)).isEqualTo(1)
            assertThrows<BizException> {
                engine.execute(EvmSpendAuthority.withdrawal(5, "new"), "eip155:$chain", sender, listOf("new"), limit,
                    { 800.toBigInteger() }, { error("Unknown intent must still suppress signing") }, {}, { error("No write") })
            }
        }
    }

    @Test
    fun `HTTP adapter sends only the fixed read RPCs rejects mismatched wire replies and hides details`() {
        val calls = mutableListOf<String>()
        val replyMode = AtomicReference("correct")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val node = mapper.readTree(exchange.requestBody.readAllBytes())
                val method = node["method"].asString()
                synchronized(calls) { calls.add(method) }
                val id = node["id"].asInt()
                val expected = when (method) {
                    "eth_chainId", "eth_blockNumber" -> "[]"
                    "eth_getTransactionByHash", "eth_getTransactionReceipt" -> """["$tx"]"""
                    "eth_getBlockByNumber" -> """["0x64",false]"""
                    else -> error("Unexpected RPC method")
                }
                check(node["params"] == mapper.readTree(expected))
                val body = when (replyMode.get()) {
                    "bad-id" -> """{"jsonrpc":"2.0","id":99,"result":"0x1"}"""
                    "duplicate" -> """{"jsonrpc":"2.0","id":$id,"result":null,"result":"0x1"}"""
                    "rpc-error" -> """{"jsonrpc":"2.0","id":$id,"error":{"message":"private provider detail"}}"""
                    else -> """{"jsonrpc":"2.0","id":$id,"result":null}"""
                }.toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.write(body)
            }
        }
        server.start()
        try {
            val client = EvmReceiptRpc("http://127.0.0.1:${server.address.port}/")
            assertThat(client.chainId().isNull).isTrue()
            assertThat(client.transaction(tx).isNull).isTrue()
            assertThat(client.receipt(tx).isNull).isTrue()
            assertThat(client.block(100.toBigInteger()).isNull).isTrue()
            assertThat(client.height().isNull).isTrue()
            synchronized(calls) {
                assertThat(calls).containsExactly("eth_chainId", "eth_getTransactionByHash", "eth_getTransactionReceipt",
                    "eth_getBlockByNumber", "eth_blockNumber")
            }
            for (error in listOf("bad-id", "duplicate", "rpc-error")) {
                replyMode.set(error)
                assertThat(assertThrows<BizException> { client.chainId() }.message).doesNotContain("private provider detail")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `controller joins the authenticated recorded withdrawal through the real loopback RPC adapter`() {
        DurableFixture(temp).use { db ->
            val recorded = db.engine().execute(actor, "eip155:$chain", sender, listOf("fixture"), null, { scope.nonce },
                { EvmSignedEnvelope.Validated("no fixture signature", tx) }, {}, {})
            assertThat(recorded.hash).isEqualTo(tx)
            val node = AtomicReference(ReceiptFixtureRpc())
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    val params = request["params"]
                    val samples = node.get()
                    val result = when (request["method"].asString()) {
                        "eth_chainId" -> samples.chainId()
                        "eth_getTransactionByHash" -> samples.transaction(params[0].asString())
                        "eth_getTransactionReceipt" -> samples.receipt(params[0].asString())
                        "eth_blockNumber" -> samples.height()
                        "eth_getBlockByNumber" -> samples.block(params[0].asString().drop(2).toBigInteger(16))
                        else -> error("Unexpected RPC")
                    }
                    val id = request["id"].asInt()
                    val body = """{"jsonrpc":"2.0","id":$id,"result":$result}""".toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                }
            }
            server.start()
            try {
                val rpc = RpcClient().apply {
                    cacheService = mock(CacheService::class.java) { "http://127.0.0.1:${server.address.port}/" }
                }
                val controller = WalletController().apply { evmReceipts = observationService(db.source, rpc) }
                val api = MockMvcBuilders.standaloneSetup(controller).build()
                val result = api.perform(post("/wallet/v1/observe_send_receipt")
                    .requestAttr("user", User().apply { id = 5L }).header("Idempotency-Key", actor.key)).andReturn().response
                assertThat(result.status).isEqualTo(200)
                assertThat(result.getHeader("Cache-Control")).isEqualTo("no-store")
                val data = mapper.readTree(result.contentAsString)["data"]
                assertThat(data["transactionHash"].asString()).isEqualTo(tx)
                assertThat(data["observation"].asString()).isEqualTo("DEPTH_REACHED")
                assertThat(data["confirmationCount"].asString()).isEqualTo("12")
                assertThat(node.get().calls).containsExactly(
                    "chain", "tx", "receipt", "height", "block:100", "height", "block:100", "chain")

                node.set(ReceiptFixtureRpc(endHead = "0x68"))
                val shallow = api.perform(post("/wallet/v1/observe_send_receipt")
                    .requestAttr("user", User().apply { id = 5L }).header("Idempotency-Key", actor.key)).andReturn().response
                val shallowData = mapper.readTree(shallow.contentAsString)["data"]
                assertThat(shallowData["observation"].asString()).isEqualTo("INCLUDED")
                assertThat(shallowData["confirmationCount"].asString()).isEqualTo("5")
                assertThat(db.engine().status(actor, "eip155:$chain")?.phase).isEqualTo("SUBMITTED")
                assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM wallet_evm_receipt_observation", Int::class.java))
                    .isEqualTo(1)
            } finally {
                server.stop(0)
            }
        }
    }

    private fun fork(action: String, barrier: Path? = null, slot: String? = null): Process {
        val classpath = checkNotNull(System.getProperty("wallet.fixture.test.classpath"))
        val command = mutableListOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classpath, EvmReceiptFixtureWorker::class.java.name, action)
        if (barrier != null) command.addAll(listOf(barrier.toString(), requireNotNull(slot)))
        return ProcessBuilder(command).redirectErrorStream(true).start()
    }

    private fun read(process: Process): List<String> {
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Receipt fixture worker did not complete")
        }
        val output = process.inputStream.bufferedReader().readLines()
        assertThat(process.exitValue()).withFailMessage(output.joinToString("\n")).isZero()
        return output
    }
}

private fun observationService(source: DataSource, rpc: RpcClient = RpcClient()) = EvmReceiptService(source, WalletProperties().apply {
    operations.durableEvm = true
    operations.evmReceiptObservation = true
    tokencore.ethereumChainId = chain.toString()
}, rpc)

object EvmReceiptFixtureWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        val observer = observationService(mysqlFixtureSource())
        observer.verifySchema()
        val node = when (args.first()) {
            "anchor" -> ReceiptFixtureRpc()
            "reorg" -> ReceiptFixtureRpc(canonicalHash = otherBlock, noReceipt = true, noTransaction = true)
            else -> error("Unsupported fixture action")
        }
        val observed = observer.observe(actor) {
            if (args.size == 3) {
                val directory = Path.of(args[1])
                check(directory.fileName.toString() == "receipt-workers" && args[2] in setOf("first", "second"))
                Files.createFile(directory.resolve("${args[2]}.ready"))
                val expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while (!Files.exists(directory.resolve("go"))) {
                    check(System.nanoTime() < expiry) { "Receipt fixture barrier timed out" }
                    Thread.sleep(15)
                }
            }
            node
        }
        println("OBSERVATION_${observed.observation}")
    }
}

private class ReceiptFixtureRpc(
    private val chainHex: String = "0xaa36a7",
    private val endChainHex: String = chainHex,
    private val reportedHash: String = tx,
    private val nonce: String = "0x7",
    private val reportedSender: String = sender,
    private val execution: String = "0x1",
    private val head: String = "0x6f",
    private val endHead: String = head,
    private val canonicalHash: String = firstBlock,
    private val indexedHash: String = tx,
    private val v: String = "0x1546d71",
    private val noReceipt: Boolean = false,
    private val noTransaction: Boolean = false,
    private val missingBlock: Boolean = false,
    private val pending: Boolean = false,
    private val inconsistentReplacement: Boolean = false
) : EvmReceiptReads {
    val calls = mutableListOf<String>()
    private fun value(call: String, value: String): JsonNode = mapper.readTree(value).also { calls += call }

    override fun chainId() = value("chain", "\"${if ("chain" in calls) endChainHex else chainHex}\"")
    override fun height() = value("height", "\"${if ("height" in calls) endHead else head}\"")
    override fun transaction(hash: String): JsonNode {
        check(hash == tx)
        val coordinates = if (pending) """"blockNumber":null,"blockHash":null,"transactionIndex":null"""
            else """"blockNumber":"0x64","blockHash":"$firstBlock","transactionIndex":"0x0""""
        return value("tx", if (noTransaction) "null"
        else """{"hash":"$reportedHash","from":"$reportedSender","to":"$recipient","type":"0x0","v":"$v","nonce":"$nonce",$coordinates}""")
    }

    override fun receipt(hash: String): JsonNode {
        check(hash == tx)
        return value("receipt", if (noReceipt) "null" else
            """{"transactionHash":"$tx","from":"$sender","to":"$recipient","blockHash":"$firstBlock","blockNumber":"0x64","transactionIndex":"0x0","status":"$execution"}""")
    }

    override fun block(height: BigInteger): JsonNode {
        check(height == 100.toBigInteger())
        val observed = if (inconsistentReplacement && "block:100" in calls) firstBlock else canonicalHash
        return value("block:$height", if (missingBlock) "null"
        else """{"number":"0x64","hash":"$observed","transactions":["$indexedHash"]}""")
    }
}
