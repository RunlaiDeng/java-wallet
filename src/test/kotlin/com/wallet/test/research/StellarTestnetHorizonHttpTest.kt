package com.wallet.test.research

import com.sun.net.httpserver.HttpServer
import com.wallet.WebApiApplication
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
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

@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "server.address=127.0.0.1",
        "spring.datasource.url=jdbc:h2:mem:stellarhorizonresearch;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false", "wallet.deposit-delivery.consumer-id=17"
    ]
)
@Import(StellarTestnetResearchController::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StellarTestnetHorizonHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var controller: StellarTestnetResearchController
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    @BeforeEach
    fun setup() {
        for (table in listOf("white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'test-only-stellar-operator',?), (17,'test-only-stellar-reader',?)",
            TOKEN, READER)
        calls.clear()
        responseFor = { path -> success(path) }
        controller.probe = null
    }

    @Test
    fun defaultDisabledAndLegacyRouteStillUnsupported() {
        assertThat(envelope(request("$ENDPOINT?address=$ADDRESS"))["code"].asInt()).isEqualTo(509)
        assertThat(envelope(request("/block_chain/v1/get_address_balance?chain=STELLAR&address=$ADDRESS"))["code"].asInt())
            .isEqualTo(502)
        val stellar = data(request("/block_chain/v1/get_chain_capabilities"))["chains"].toList()
            .single { it["chain"].asString() == "STELLAR" }
        for (key in listOf("chainBalanceRoute", "addressCreationRoute", "nativeWithdrawalRoute"))
            assertThat(stellar[key].asBoolean()).describedAs(key).isFalse()
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun exactNativeAmountAndTwoLedgerFieldsThroughRealHttp() {
        controller.probe = StellarTestnetHorizonProbe.loopback(node.address.port)
        val answer = request("$ENDPOINT?address=$ADDRESS")
        assertThat(answer.headers().firstValue("cache-control")).hasValue("no-store")
        val result = data(answer)
        assertThat(result["address"].asString()).isEqualTo(ADDRESS)
        assertThat(result["chain"].asString()).isEqualTo("STELLAR")
        assertThat(result["network"].asString()).isEqualTo("TESTNET")
        assertThat(result["symbol"].asString()).isEqualTo("XLM")
        assertThat(result["displayExponent"].asInt()).isEqualTo(7)
        assertThat(result["stroops"].isString).isTrue()
        assertThat(result["stroops"].asString()).isEqualTo("100000000000")
        assertThat(result["xlm"].asString()).isEqualTo("10000.0000000")
        assertThat(result["accountLastModifiedLedger"].asString()).isEqualTo("5731099")
        assertThat(result["horizonLatestLedger"].asString()).isEqualTo("6452943")
        assertThat(result["source"].asString()).isEqualTo("LOCAL_TEST_FIXTURE")
        assertClosedGetPaths("/", ACCOUNT_PATH)

        calls.clear()
        responseFor = { path -> if (path == ACCOUNT_PATH) success(path, "922337203685.4775807", emptyList())
            else success(path) }
        val edge = data(request("$ENDPOINT?address=$ADDRESS"))
        assertThat(edge["stroops"].asString()).isEqualTo(Long.MAX_VALUE.toString())
        assertThat(edge["horizonLatestLedger"].isNull).isTrue()
        assertClosedGetPaths("/", ACCOUNT_PATH)

        calls.clear()
        responseFor = { path -> if (path == ACCOUNT_PATH) success(path, "0.0000000") else success(path) }
        assertThat(data(request("$ENDPOINT?address=$ADDRESS"))["stroops"].asString()).isEqualTo("0")
        assertClosedGetPaths("/", ACCOUNT_PATH)
        assertNoWalletRows()
    }

    @Test
    fun authenticationAndCanonicalSingleInputAreCheckedBeforeUpstream() {
        controller.probe = StellarTestnetHorizonProbe.loopback(node.address.port)
        assertThat(envelope(request("$ENDPOINT?address=$ADDRESS", null))["code"].asInt()).isNotEqualTo(200)
        assertThat(request("$ENDPOINT?address=$ADDRESS", READER).statusCode()).isEqualTo(403)
        val post = request("$ENDPOINT?address=$ADDRESS", method = "POST")
        // Wallet may map the framework method error to its standard error envelope.
        if (post.statusCode() != 405) assertThat(envelope(post)["code"].asInt()).isNotEqualTo(200)
        assertThat(request("$ENDPOINT?address=$ADDRESS", method = "HEAD").body()).isEmpty()
        for (query in listOf("", "address=", "address=${ADDRESS.lowercase()}", "address=${ADDRESS.dropLast(1)}A",
            "address=$MUXED", "address=G%2F..%2F", "address=$ADDRESS&address=$ADDRESS",
            "address=$ADDRESS&asset=USD", "address=$ADDRESS&url=https%3A%2F%2Fexample.invalid",
            "address=$ADDRESS&network=mainnet")) {
            assertThat(envelope(request("$ENDPOINT?$query"))["code"].asInt()).describedAs(query).isEqualTo(501)
        }
        jdbc.update("DELETE FROM white")
        assertThat(envelope(request("$ENDPOINT?address=$ADDRESS"))["code"].asInt()).isEqualTo(503)
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun rejectsOtherNetworkBeforeAnyAccountRead() {
        controller.probe = StellarTestnetHorizonProbe.loopback(node.address.port)
        responseFor = { path -> if (path == "/")
            Reply("""{"network_passphrase":"Public Global Stellar Network ; September 2015"}""")
            else success(path) }
        unavailable()
        assertClosedGetPaths("/")
        assertNoWalletRows()
    }

    @Test
    fun unavailableOrAmbiguousResponseNeverBecomesZeroOrRedirects() {
        controller.probe = StellarTestnetHorizonProbe.loopback(node.address.port)
        val valid = success(ACCOUNT_PATH)
        val faults = listOf(
            valid.copy(body = valid.body.replace(ADDRESS, "wrong-account")),
            valid.copy(body = valid.body.replace("5731099", "0")),
            valid.copy(body = valid.body.replace("5731099", "4294967296")),
            valid.copy(body = valid.body.replace("5731099", "\"5731099\"")),
            valid.copy(body = valid.body.replace("5731099", "6452944")),
            valid.copy(body = valid.body.replace("\"native\"", "\"credit_alphanum4\"")),
            valid.copy(body = valid.body.replace("\"balances\":[", "\"balances\":[{\"asset_type\":\"native\",\"balance\":\"1.0000000\"},")),
            valid.copy(body = valid.body.replace("10000.0000000", "922337203685.4775808")),
            valid.copy(body = valid.body.replace("10000.0000000", "10000.00")),
            valid.copy(body = valid.body.replace("10000.0000000", "1e-7")),
            valid.copy(body = valid.body.replace("10000.0000000", "-1.0000000")),
            valid.copy(body = valid.body.replace("\"asset_type\":\"native\"", "\"asset_type\":\"native\",\"asset_code\":\"XLM\"")),
            valid.copy(body = valid.body.replace("\"balance\":\"10000.0000000\"", "\"balance\":\"1.0000000\",\"balance\":\"10000.0000000\"")),
            valid.copy(body = valid.body + "{}"),
            valid.copy(latest = listOf("6452943", "6452943")),
            valid.copy(latest = listOf("0")),
            valid.copy(latest = listOf("5731098")),
            Reply("upstream text", status = 404),
            Reply("upstream text", status = 503),
            Reply("", status = 302, location = "/redirect-target"),
            Reply("x".repeat(65_537), chunked = true)
        )
        for ((index, fault) in faults.withIndex()) {
            calls.clear()
            responseFor = { path -> if (path == ACCOUNT_PATH) fault else success(path) }
            unavailable(index)
            assertClosedGetPaths("/", ACCOUNT_PATH)
        }
        assertNoWalletRows()
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "WALLET_STELLAR_RESEARCH_LIVE", matches = "1")
    fun explicitReadOfPublishedSdfTestnetAccountThroughResearchHttp() {
        controller.probe = StellarTestnetHorizonProbe.official()
        val result = data(request("$ENDPOINT?address=$ADDRESS"))
        assertThat(result["source"].asString()).isEqualTo("SDF_TESTNET_HORIZON")
        assertThat(result["address"].asString()).isEqualTo(ADDRESS)
        assertThat(result["network"].asString()).isEqualTo("TESTNET")
        val stroops = result["stroops"].asString().toLong()
        assertThat(stroops).isPositive()
        assertThat(result["xlm"].asString()).isEqualTo(java.math.BigDecimal.valueOf(stroops, 7).toPlainString())
        println("Public Horizon TESTNET read: stroops=$stroops, xlm=${result["xlm"].asString()}, " +
            "accountLastModifiedLedger=${result["accountLastModifiedLedger"].asString()}, " +
            "horizonLatestLedger=${result["horizonLatestLedger"].asString()}")
        assertNoWalletRows()
        assertThat(calls).isEmpty()
    }

    private fun unavailable(index: Int = -1) {
        val result = envelope(request("$ENDPOINT?address=$ADDRESS"))
        assertThat(result["code"].asInt()).describedAs("upstream failure %s", index).isEqualTo(515)
        assertThat(result["data"].asString()).isEmpty()
        assertThat(result["msg"].asString()).doesNotContain("upstream text", "127.0.0.1")
    }

    private fun assertNoWalletRows() {
        for (table in listOf("address", "deposit", "withdraw"))
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM $table", Long::class.java)).isZero()
    }

    private fun assertClosedGetPaths(vararg paths: String) {
        assertThat(calls.map { it.path }).containsExactly(*paths)
        assertThat(calls.all { it.method == "GET" && !it.credentials && it.query == null }).isTrue()
    }

    private fun data(response: HttpResponse<String>): JsonNode = envelope(response).also {
        assertThat(it["code"].asInt()).isEqualTo(200)
    }["data"]

    private fun envelope(response: HttpResponse<String>) = mapper.readTree(response.body())

    private fun request(path: String, token: String? = TOKEN, method: String = "GET"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(30))
        request.method(method, HttpRequest.BodyPublishers.noBody())
        if (token != null) request.header("access_token", token)
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        // Public account from the SDF "List all Accounts" API documentation, not a user's address.
        private const val ADDRESS = "GDI73WJ4SX7LOG3XZDJC3KCK6ED6E5NBYK2JUBQSPBCNNWEG3ZN7T75U"
        private const val MUXED = "MBSMGCAV74TNLRFP7DQRE5FDR3LN2BKTASO2JQIDOKUVOW32O5UQSAAAAAAAAAAAAAO6M"
        private const val TOKEN = "synthetic-stellar-research-operator"
        private const val READER = "synthetic-stellar-research-reader"
        private const val ENDPOINT = "/block_chain/v1/test_only_stellar_native_balance"
        private const val ACCOUNT_PATH = "/accounts/$ADDRESS"
        private val mapper = JsonMapper.builder().build()
        private data class Call(val path: String, val method: String, val query: String?, val credentials: Boolean)
        private data class Reply(val body: String, val latest: List<String> = emptyList(), val status: Int = 200,
            val location: String? = null, val chunked: Boolean = false)
        private val calls = CopyOnWriteArrayList<Call>()
        @Volatile private var responseFor: (String) -> Reply = { path -> success(path) }

        private fun success(path: String, amount: String = "10000.0000000",
            heights: List<String> = listOf("6452943")): Reply = when (path) {
            "/" -> Reply("""{"network_passphrase":"${StellarTestnetHorizonProbe.NETWORK}","history_latest_ledger":6452942}""")
            ACCOUNT_PATH -> Reply(
                """{"id":"$ADDRESS","account_id":"$ADDRESS","last_modified_ledger":5731099,"balances":[{"asset_type":"credit_alphanum4","asset_code":"TEST","balance":"99.0000000"},{"asset_type":"native","balance":"$amount"}]}""",
                heights)
            else -> Reply("unrecognized fixture path", status = 404)
        }

        private val node = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use { ex ->
                    val path = ex.requestURI.path
                    calls.add(Call(path, ex.requestMethod, ex.requestURI.rawQuery,
                        listOf("access_token", "Authorization", "Cookie").any(ex.requestHeaders::containsKey)))
                    val reply = responseFor(path)
                    ex.responseHeaders.set("Content-Type", "application/hal+json")
                    reply.latest.forEach { ex.responseHeaders.add("Latest-Ledger", it) }
                    reply.location?.let { ex.responseHeaders.set("Location", it) }
                    val bytes = reply.body.toByteArray()
                    ex.sendResponseHeaders(reply.status, if (reply.chunked) 0 else bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            start()
        }
        @AfterAll @JvmStatic fun stopFixture() { node.stop(0) }
    }
}
