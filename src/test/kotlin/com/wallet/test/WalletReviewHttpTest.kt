package com.wallet.test

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.wallet.WebApiApplication
import com.wallet.biz.config.WalletProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Real servlet, authentication and H2 paths with a closed, synthetic EIP-1898 node. */
@SpringBootTest(
    classes = [WebApiApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:walletreview;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false", "wallet.deposit-delivery.consumer-id=17",
        "wallet.evm-simulation.enabled=false", "wallet.evm-simulation.expected-chain-id=1"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WalletReviewHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var properties: WalletProperties
    private val mapper = JsonMapper.builder().build()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val operator = "synthetic-review-operator"
    private val reader = "synthetic-review-reader"
    private val addressPath = "/block_chain/v1/review_receive_address"
    private val reviewPath = "/block_chain/v1/review_evm_transaction"
    private val simulatePath = "/block_chain/v1/simulate_evm_transaction"
    private val xrp = """{"family":"XRP","network":"MAINNET","address":"X7CVZEg12VpRRQC7Q4haXEkEtncrsp3zAArbDLm7cg8Ntfr"}"""
    private val from = "0x" + "1".repeat(40)
    private val to = "0x" + "2".repeat(40)
    private val approve = "0x095ea7b3" + "0".repeat(24) + "3".repeat(40) + "f".repeat(64)
    private val base = mapOf("chainId" to "1", "expectedChainId" to "1", "from" to from, "to" to to)
    private val dynamic = base + mapOf(
        "valueWei" to "0", "data" to approve, "gasLimit" to "65000",
        "maxFeePerGasWei" to "30", "maxPriorityFeePerGasWei" to "3"
    )
    private val legacy = base + mapOf(
        "valueWei" to "9007199254740993", "data" to "0x", "gasLimit" to "21000", "gasPriceWei" to "7"
    )
    private val blockHash = "0x" + "ab".repeat(32)
    private val falseWord = "0x" + "0".repeat(64)
    private val calls = CopyOnWriteArrayList<JsonNode>()
    private val paths = CopyOnWriteArrayList<String>()
    private val forwarded = CopyOnWriteArrayList<String>()
    private lateinit var node: HttpServer
    private lateinit var original: WalletProperties.EvmSimulationProps
    @Volatile private var changeReply: (String, String) -> String = { _, body -> body }
    @Volatile private var redirect = false

    @BeforeEach
    fun start() {
        for (table in listOf("white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'review-operator',?), (17,'review-reader',?)",
            operator, reader)
        node = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        node.createContext("/") { exchange -> exchange.use { respond(it) } }
        node.start()
        original = properties.evmSimulation
        properties.evmSimulation = original.copy(enabled = true, rpcUrl = "http://127.0.0.1:${node.address.port}/rpc")
    }

    @AfterEach
    fun stop() {
        properties.evmSimulation = original
        node.stop(0)
        client.close()
        assertThat(forwarded).isEmpty()
        for (table in listOf("address", "deposit", "withdraw")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM $table", Long::class.java)).isZero()
        }
    }

    @Test
    fun `all review handlers require an allowlisted operator before any RPC`() {
        val bodies = mapOf(addressPath to xrp, reviewPath to json(dynamic), simulatePath to json(legacy))
        for ((path, body) in bodies) {
            assertThat(code(post(path, body, null))).isEqualTo(-100)
            val denied = post(path, body, reader)
            assertThat(denied.statusCode()).isEqualTo(403)
            assertThat(denied.body()).isEmpty()
        }
        jdbc.update("DELETE FROM white")
        for ((path, body) in bodies) assertThat(code(post(path, body))).isEqualTo(503)
        assertThat(paths).isEmpty()
    }

    @Test
    fun `offline reviews keep routing and integer facts intact even with a node configured`() {
        val recipient = success(post(addressPath, xrp))
        assertThat(recipient["destinationTag"].asString()).isEqualTo("0")
        assertThat(recipient["classicAddress"].asString()).isEqualTo("rhCbJaTnphB8wuYDT6ksStRPZ1oNEAw8A9")
        assertThat(recipient["address"].asString()).isEqualTo(mapper.readTree(xrp)["address"].asString())
        failure(post(addressPath, xrp.replace("MAINNET", "TEST_NETWORK")), 501)
        val btc = """{"family":"BITCOIN","network":"MAINNET","address":"BC1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KV8F3T4"}"""
        assertThat(success(post(addressPath, btc))["address"].asString())
            .isEqualTo("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
        val approval = success(post(reviewPath, json(dynamic)))
        assertThat(approval["kind"].asString()).isEqualTo("APPROVE")
        assertThat(approval["spender"].asString()).isEqualTo("0x" + "3".repeat(40))
        assertThat(approval["warnings"].asString().split(",")).contains("UNLIMITED_APPROVAL", "AMBIGUOUS_ASSET")
        assertThat(approval["amountOrTokenId"].asString())
            .isEqualTo("115792089237316195423570985008687907853269984665640564039457584007913129639935")
        assertThat(approval["maxExecutionFeeWei"].asString()).isEqualTo("1950000")
        assertThat(approval.has("execution")).isFalse()
        val native = success(post(reviewPath, json(legacy)))
        assertThat(native["maxTotalWei"].asString()).isEqualTo("9007199254887993")
        assertThat(native["recipient"].asString()).isEqualTo(to)
        assertThat(paths).isEmpty()
    }

    @Test
    fun `duplicate fields coercions oversized bodies and client overrides fail before network access`() {
        val body = json(legacy)
        val duplicate = """{"chainId":"2",""" + body.drop(1)
        for (bad in listOf(
            duplicate, "$body {}", "[$body]", "null", "",
            json(legacy + ("chainId" to 1)), json(legacy + ("data" to emptyList<String>())),
            json(legacy + ("gasPriceWei" to null)), json(legacy + ("rpcUrl" to properties.evmSimulation.rpcUrl)),
            json(legacy + ("expectedChainId" to "2")), json(dynamic + ("data" to "0x095ea7b3")),
            json(legacy + ("maxFeePerGasWei" to "1")), body + " ".repeat(72 * 1024)
        )) {
            failure(post(simulatePath, bad), 501)
        }
        failure(post(addressPath, xrp + " ".repeat(1024)), 501)
        failure(post(reviewPath, body + " ".repeat(72 * 1024), chunked = true), 501)
        failure(post("$simulatePath?chainId=1", body), 501)
        failure(post(simulatePath, json(legacy + mapOf("chainId" to "2", "expectedChainId" to "2"))), 501)
        failure(post(simulatePath, json(legacy + ("gasLimit" to "30000001"))), 501)
        assertThat(paths).isEmpty()
    }

    @Test
    fun `disabled or invalid configuration cannot activate a simulation`() {
        val enabled = properties.evmSimulation
        assertThat(original.enabled).isFalse()
        for (config in listOf(
            enabled.copy(enabled = false), enabled.copy(expectedChainId = "01"),
            enabled.copy(rpcUrl = ""), enabled.copy(rpcUrl = enabled.rpcUrl + "?override=1"),
            enabled.copy(rpcUrl = enabled.rpcUrl + "#fragment")
        )) {
            properties.evmSimulation = config
            failure(post(simulatePath, json(legacy)), 509)
        }
        success(post(reviewPath, json(legacy)))
        assertThat(paths).isEmpty()
    }

    @Test
    fun `EIP1559 simulation pins both reads and retains ABI false without claiming a payment`() {
        val data = success(post(simulatePath, json(dynamic)))
        assertThat(data["execution"].asString()).isEqualTo("RETURNED")
        assertThat(data["returnData"].asString()).isEqualTo(falseWord)
        assertThat(data["budget"].asString()).isEqualTo("SUFFICIENT")
        assertThat(data["balanceWei"].asString()).isEqualTo("9007199254740993")
        assertThat(data["blockNumber"].asString()).isEqualTo("9007199254740993")
        assertThat(data["blockHash"].asString()).isEqualTo(blockHash)
        assertThat(data["feeModel"].asString()).isEqualTo("EIP1559")
        assertPinnedCall(mapOf("from" to from, "to" to to, "gas" to "0xfde8", "value" to "0x0",
            "data" to approve, "maxFeePerGas" to "0x1e", "maxPriorityFeePerGas" to "0x3"))
    }

    @Test
    fun `legacy simulation reports insufficient budget and a structured revert without node messages`() {
        changeReply = { method, body ->
            if (method != "eth_call") body else body.replace(
                """"result":"$falseWord"""", """"error":{"code":3,"message":"synthetic-node-detail","data":"0xdeadbeef"}"""
            )
        }
        val response = post(simulatePath, json(legacy))
        val data = success(response)
        assertThat(response.body()).doesNotContain("synthetic-node-detail", "0xdeadbeef")
        assertThat(data["execution"].asString()).isEqualTo("REVERTED")
        assertThat(data["returnData"].asString()).isEqualTo("0x")
        assertThat(data["budget"].asString()).isEqualTo("INSUFFICIENT")
        assertThat(data["feeModel"].asString()).isEqualTo("LEGACY")
        assertPinnedCall(mapOf("from" to from, "to" to to, "gas" to "0x5208", "value" to "0x20000000000001",
            "data" to "0x", "gasPrice" to "0x7"))
    }

    @Test
    fun `mismatched node identity unpinned state and malformed replies fail without fallback`() {
        val plan = listOf("eth_chainId", "eth_getBlockByNumber", "eth_getBalance", "eth_call")
        fun refuse(step: Int, alter: (String) -> String) {
            calls.clear()
            changeReply = { method, body -> if (method == plan[step]) alter(body) else body }
            failure(post(simulatePath, json(legacy)), 515)
            assertThat(calls.map { it["method"].asString() }).containsExactlyElementsOf(plan.take(step + 1))
        }
        refuse(0) { it.replace("0x1", "0x2") }
        refuse(0) { it.replace(""""id":""", """"id":"mismatch","ignored":""") }
        refuse(0) { it.replace(""""result":""", """"result":"0x1","result":""") }
        refuse(1) { it.replace(blockHash, "0x" + "0".repeat(64)) }
        refuse(2) { it.replace("0x20000000000001", "0x01") }
        refuse(2) { it.replace(""""result":"0x20000000000001"""", """"error":{"code":3,"message":"synthetic-node-detail"}""") }
        refuse(3) { it.replace(falseWord, "0x1") }
        refuse(3) { it.replace(falseWord, "0x" + "ff".repeat(4097)) }
        refuse(3) { it.replace(""""result":"$falseWord"""", """"error":{"code":-32000,"message":"synthetic-node-detail"}""") }
        refuse(3) { it.replace(""""result":""", """"error":{"code":3,"message":"synthetic-node-detail"},"result":""") }
    }

    @Test
    fun `a node redirect is never followed`() {
        redirect = true
        failure(post(simulatePath, json(legacy)), 515)
        assertThat(paths).containsExactly("/rpc")
    }

    private fun assertPinnedCall(call: Map<String, String>) {
        assertThat(calls.map { it["method"].asString() })
            .containsExactly("eth_chainId", "eth_getBlockByNumber", "eth_getBalance", "eth_call")
        assertThat(calls.map { it["id"].asString() }.distinct()).hasSize(4)
        val ref = mapOf("blockHash" to blockHash, "requireCanonical" to true)
        val expected = listOf(emptyList<Any>(), listOf("latest", false), listOf(from, ref), listOf(call, ref))
        for ((index, request) in calls.withIndex()) {
            assertThat(request["jsonrpc"].asString()).isEqualTo("2.0")
            assertThat(request["params"] == mapper.readTree(json(expected[index]))).describedAs("RPC params $index").isTrue()
        }
    }

    private fun json(value: Any) = mapper.writeValueAsString(value)
    private fun post(path: String, body: String, token: String? = operator, chunked: Boolean = false): HttpResponse<String> {
        val publisher = if (chunked) HttpRequest.BodyPublishers.ofInputStream { body.byteInputStream() }
            else HttpRequest.BodyPublishers.ofString(body)
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json").POST(publisher)
        if (token != null) request.header("access_token", token)
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
    private fun code(response: HttpResponse<String>) = mapper.readTree(response.body())["code"].asInt()
    private fun success(response: HttpResponse<String>): JsonNode {
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("cache-control")).hasValue("no-store")
        assertThat(code(response)).isEqualTo(200)
        val data = mapper.readTree(response.body())["data"]
        assertThat(data.isObject && data.properties().all { it.value.isString }).isTrue()
        return data
    }
    private fun failure(response: HttpResponse<String>, expected: Int) {
        assertThat(response.headers().firstValue("cache-control")).hasValue("no-store")
        assertThat(response.body()).doesNotContain("synthetic-node-detail", operator, "/rpc", from, approve)
        assertThat(code(response)).isEqualTo(expected)
        assertThat(mapper.readTree(response.body())["data"].asString()).isEmpty()
    }

    private fun respond(ex: HttpExchange) {
        paths.add(ex.requestURI.toString())
        if (ex.requestMethod != "POST" || ex.requestURI.toString() != "/rpc") {
            ex.sendResponseHeaders(404, -1)
            return
        }
        for (key in listOf("access_token", "Authorization", "Cookie")) {
            if (ex.requestHeaders.containsKey(key)) forwarded.add(key)
        }
        if (redirect) {
            ex.responseHeaders.set("Location", "/elsewhere")
            ex.sendResponseHeaders(307, -1)
            return
        }
        val request = mapper.readTree(ex.requestBody.readAllBytes())
        calls.add(request)
        val method = request["method"].asString()
        val result = when (method) {
            "eth_chainId" -> json("0x1")
            "eth_getBlockByNumber" -> json(mapOf("number" to "0x20000000000001", "hash" to blockHash))
            "eth_getBalance" -> json("0x20000000000001")
            "eth_call" -> json(falseWord)
            else -> error("Unexpected RPC method")
        }
        val envelope = """{"jsonrpc":"2.0","id":${json(request["id"].asString())},"result":$result}"""
        val bytes = changeReply(method, envelope).toByteArray()
        ex.responseHeaders.set("Content-Type", "application/json")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.write(bytes)
    }
}
