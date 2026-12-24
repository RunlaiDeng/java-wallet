package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.WebApiApplication
import com.wallet.biz.config.WalletProperties
import org.assertj.core.api.Assertions.assertThat
import org.bitcoinj.core.Base58
import org.consenlabs.tokencore.wallet.address.SolanaAddressCreator
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Actual authenticated Spring HTTP and a closed loopback JSON-RPC fixture. No account keys or transfers. */
@SpringBootTest(
    classes = [WebApiApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:solanaobservation;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false", "wallet.deposit-delivery.consumer-id=17",
        "wallet.solana-observation.enabled=true", "wallet.solana-observation.cluster=LOCALNET"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SolanaNativeObservationHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var properties: WalletProperties
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val endpoint = "/block_chain/v1/get_solana_native_balance"
    private val token = "synthetic-solana-readonly-operator"
    private val reader = "synthetic-solana-restricted-reader"

    @BeforeEach
    fun setup() {
        for (table in listOf("white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-solana-operator',?), (17,'synthetic-solana-reader',?)",token,reader)
        calls.clear()
        redirects.set(0)
        answer = { request -> success(request) }
    }

    @Test
    fun `legacy Solana balance still fails explicitly rather than creating accounts`() {
        assertThat(body(request("/block_chain/v1/get_address_balance?chain=SOLANA&address=$ADDRESS"))["code"].asInt()).isEqualTo(502)
        val route = body(request("/block_chain/v1/get_chain_capabilities"))["data"]
        val sol = route["chains"].toList().single { it["chain"].asString()=="SOLANA" }
        for (field in listOf("addressCreationRoute","chainBalanceRoute","chainTransactionHashRoute","chainFeeRecommendationRoute","nativeWithdrawalRoute")) {
            assertThat(sol[field].asBoolean()).describedAs(field).isFalse()
        }
        assertThat(sol["nativeDepositScan"].asString()).isEqualTo("NONE")
        assertThat(sol["tokenDepositScan"].asString()).isEqualTo("NONE")
        assertThat(calls).isEmpty()
    }

    @Test
    fun `observes native unsigned values exactly with configured genesis and requested commitment`() {
        assertThat(SolanaAddressCreator.decodeAddress(ADDRESS)).isEqualTo(ADDRESS_BYTES)
        val response = request("$endpoint?address=$ADDRESS")
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("cache-control")).hasValue("no-store")
        val data = data(response)
        assertThat(data["chain"].asString()).isEqualTo("SOLANA")
        assertThat(data["cluster"].asString()).isEqualTo("LOCALNET")
        assertThat(data["address"].asString()).isEqualTo(ADDRESS)
        assertThat(data["genesisHash"].asString()).isEqualTo(GENESIS)
        assertThat(data["commitmentRequested"].asString()).isEqualTo("finalized")
        assertThat(data["source"].asString()).isEqualTo("CONFIGURED_NONPRODUCTION_RPC")
        assertThat(data["lamports"].isString).isTrue()
        assertThat(data["lamports"].asString()).isEqualTo("18446744073709551615")
        assertThat(data["sol"].asString()).isEqualTo("18446744073.709551615")
        assertThat(data["slot"].asString()).isEqualTo("9007199254740993")
        assertThat(calls.map { it["method"].asString() }).containsExactly("getGenesisHash","getBalance")
        assertThat(calls[0]["params"].size()).isZero()
        assertThat(calls[1]["params"][0].asString()).isEqualTo(ADDRESS)
        assertThat(calls[1]["params"][1]["commitment"].asString()).isEqualTo("finalized")
        assertThat(calls[1]["params"][1].size()).isEqualTo(1)
        assertThat(calls.map { it["id"].asString() }).doesNotHaveDuplicates()
        answer = { req -> success(req, "0", "0") }
        val zero = data(request("$endpoint?address=$ADDRESS"))
        assertThat(zero["lamports"].asString()).isEqualTo("0")
        assertThat(zero["sol"].asString()).isEqualTo("0.000000000")
        assertThat(zero["slot"].asString()).isEqualTo("0")
        answer = { req -> success(req, "1", "18446744073709551615") }
        val one=data(request("$endpoint?address=$ADDRESS"))
        assertThat(one["slot"].asString()).isEqualTo("18446744073709551615")
        assertThat(one["sol"].asString()).isEqualTo("0.000000001")
        assertNoWalletRows()
    }

    @Test
    fun `wrong identities and malformed unsigned upstream responses never become zero balance`() {
        val failures = listOf<(JsonNode)->Reply>(
            { q -> success(q, "-1") },
            { q -> success(q, "18446744073709551616") },
            { q -> success(q, "1.25") },
            { q -> success(q, "\"1\"") },
            { q -> success(q, "null") },
            { q -> success(q, "1", "-1") },
            { q -> success(q, "1", "18446744073709551616") },
            { q -> json(q, """{"context":{},"value":1}""") },
            { q -> json(q, """{"context":{"slot":1},"value":0,"value":1}""") },
            { q -> Reply(200, """{"jsonrpc":"2.0","id":"incorrect","result":{"context":{"slot":1},"value":0}}""") },
            { q -> Reply(200, """{"jsonrpc":"1.0","id":${mapper.writeValueAsString(q["id"])},"result":{"context":{"slot":1},"value":0}}""") },
            { q -> Reply(200, """{"jsonrpc":"2.0","id":${mapper.writeValueAsString(q["id"])},"error":{"code":-1,"message":"fixture-provider-private-body"},"result":null}""") },
            { q -> Reply(200, success(q).body + "{}") },
            { q -> Reply(200, "x".repeat(70_000)) },
            { q -> Reply(200, "x".repeat(70_000), chunked=true) },
            { q -> Reply(503, "fixture-provider-private-body") },
            { q -> Reply(302, "", "/redirect-target") }
        )
        for ((index, failure) in failures.withIndex()) {
            calls.clear()
            answer = { req -> if (req["method"].asString()=="getGenesisHash") success(req) else failure(req) }
            val response = body(request("$endpoint?address=$ADDRESS"))
            assertThat(response["code"].asInt()).describedAs("failure $index").isEqualTo(515)
            assertThat(response["data"].asString()).describedAs("provider failure $index has no numeric value").isEmpty()
            assertThat(response["msg"].asString()).doesNotContain("fixture-provider-private-body", "127.0.0.1")
            assertThat(calls.map { it["method"].asString() }).containsExactly("getGenesisHash","getBalance")
        }
        assertThat(redirects.get()).isZero()
        calls.clear()
        answer = { q -> json(q, mapper.writeValueAsString(OTHER_GENESIS)) }
        assertThat(body(request("$endpoint?address=$ADDRESS"))["code"].asInt()).isEqualTo(515)
        assertThat(calls.map { it["method"].asString() }).containsExactly("getGenesisHash")
        calls.clear()
        answer = { q -> Reply(200, """{"jsonrpc":"2.0","id":"wrong","result":${mapper.writeValueAsString(GENESIS)}}""") }
        assertThat(body(request("$endpoint?address=$ADDRESS"))["code"].asInt()).isEqualTo(515)
        assertThat(calls.map { it["method"].asString() }).containsExactly("getGenesisHash")
        assertNoWalletRows()
    }

    @Test
    fun `unresponsive provider fails explicitly within bounded HTTP deadline`() {
        answer = { req ->
            if (req["method"].asString()=="getBalance") Thread.sleep(4_500)
            success(req)
        }
        val started = System.nanoTime()
        val result = body(request("$endpoint?address=$ADDRESS"))
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertThat(result["code"].asInt()).isEqualTo(515)
        assertThat(result["data"].asString()).isEmpty()
        assertThat(elapsed).isLessThan(Duration.ofSeconds(7))
        assertThat(calls.map { it["method"].asString() }).containsExactly("getGenesisHash","getBalance")
        assertNoWalletRows()
    }

    @Test
    fun `authorization and invalid input reject before contacting any node`() {
        assertThat(body(request("$endpoint?address=$ADDRESS", null))["code"].asInt()).isNotEqualTo(200)
        assertThat(request("$endpoint?address=$ADDRESS", reader).statusCode()).isEqualTo(403)
        for (query in listOf("","address=","address=0OIl","address=1111","address=$ADDRESS&address=$ADDRESS",
            "address=$ADDRESS&tokenAddress=$OTHER_GENESIS","address=$ADDRESS&rpcUrl=${encode("http://127.0.0.1:1/")}",
            "address=$ADDRESS&commitment=processed","address=$ADDRESS&cluster=MAINNET")) {
            assertThat(body(request("$endpoint?$query"))["code"].asInt()).describedAs(query).isEqualTo(501)
        }
        jdbc.update("DELETE FROM white")
        assertThat(body(request("$endpoint?address=$ADDRESS"))["code"].asInt()).isEqualTo(503)
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun `inventory declares separate nonproduction read capability without node access`() {
        val response = data(request("/block_chain/v1/get_chain_capabilities"))
        assertThat(response["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        assertThat(response["withdrawalGlobalSwitchOn"].asBoolean()).isFalse()
        val sol = response["chains"].toList().single { it["chain"].asString()=="SOLANA" }
        assertThat(sol["solanaNativeBalanceObservation"].asString()).isEqualTo("NONPRODUCTION_CONFIGURED")
        assertThat(sol["chainBalanceRoute"].asBoolean()).isFalse()
        assertThat(sol["chainTransactionHashRoute"].asBoolean()).isFalse()
        assertThat(sol["nativeWithdrawalRoute"].asBoolean()).isFalse()
        assertThat(sol["addressCreationRoute"].asBoolean()).isFalse()
        assertThat(sol["watchOnlyImport"].asString()).isEqualTo("NONE")
        assertThat(sol["tokenWithdrawalRoute"].asString()).isEqualTo("NONE")
        assertThat(calls).isEmpty()
    }

    @Test
    fun `disabled or unsafe configuration cannot initiate public node calls`() {
        val original=properties.solanaObservation
        try {
            properties.solanaObservation=original.copy(enabled=false)
            assertMisconfigured("NONPRODUCTION_DISABLED")
            val reject=listOf(
                original.copy(cluster="MAINNET"),
                original.copy(cluster="DEVNET",rpcUrl="https://api.mainnet.solana.com/"),
                original.copy(cluster="TESTNET",rpcUrl="https://api.devnet.solana.com/"),
                original.copy(cluster="DEVNET",rpcUrl="https://api.devnet.solana.com:444/"),
                original.copy(cluster="DEVNET",rpcUrl="https://fixture.invalid/"),
                original.copy(rpcUrl="http://localhost:${node.address.port}/"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/other"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/?rpc=1"),
                original.copy(rpcUrl="http://fixture-user@127.0.0.1:${node.address.port}/"),
                original.copy(rpcUrl="http://@127.0.0.1:${node.address.port}/"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/some/../"),
                original.copy(expectedGenesisHash=""),
                original.copy(expectedGenesisHash="0OIl"),
                original.copy(expectedGenesisHash="5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d")
            )
            for (config in reject) {
                properties.solanaObservation=config
                assertMisconfigured("NONPRODUCTION_MISCONFIGURED")
            }
            // Inspecting a permitted public configuration does not perform DNS/network IO.
            for ((cluster,url) in listOf("DEVNET" to "https://api.devnet.solana.com/","TESTNET" to "https://api.testnet.solana.com/")) {
                properties.solanaObservation=original.copy(cluster=cluster,rpcUrl=url)
                val sol=data(request("/block_chain/v1/get_chain_capabilities"))["chains"].toList().single { it["chain"].asString()=="SOLANA" }
                assertThat(sol["solanaNativeBalanceObservation"].asString()).isEqualTo("NONPRODUCTION_CONFIGURED")
            }
            assertThat(calls).isEmpty()
            assertThat(redirects.get()).isZero()
        } finally { properties.solanaObservation=original }
    }

    private fun assertMisconfigured(expected:String) {
        val result=body(request("$endpoint?address=$ADDRESS"))
        assertThat(result["code"].asInt()).isEqualTo(509)
        assertThat(result["msg"].asString()).doesNotContain("127.0.0.1","fixture-user")
        val sol=data(request("/block_chain/v1/get_chain_capabilities"))["chains"].toList().single { it["chain"].asString()=="SOLANA" }
        assertThat(sol["solanaNativeBalanceObservation"].asString()).isEqualTo(expected)
        assertThat(calls).isEmpty()
    }

    private fun assertNoWalletRows() {
        for (table in listOf("address","deposit","withdraw")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM $table", Long::class.java)).isZero()
        }
    }
    private fun data(response:HttpResponse<String>):JsonNode = body(response).also { assertThat(it["code"].asInt()).isEqualTo(200) }["data"]
    private fun body(response:HttpResponse<String>)=mapper.readTree(response.body())
    private fun encode(v:String)=URLEncoder.encode(v,StandardCharsets.UTF_8)
    private fun request(path:String,bearer:String?=token):HttpResponse<String> {
        val req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(12))
        if (bearer!=null) req.header("access_token",bearer)
        return client.send(req.build(),HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        private val mapper = JsonMapper.builder().build()
        // Construct public 32-byte address/hash fixtures directly; never derive or import account keys.
        private val ADDRESS_BYTES = ByteArray(32) { (it+100).toByte() }
        private val ADDRESS = Base58.encode(ADDRESS_BYTES)
        private val GENESIS = Base58.encode(ByteArray(32) { (it+1).toByte() })
        private val OTHER_GENESIS = Base58.encode(ByteArray(32) { (it+50).toByte() })
        private val calls = CopyOnWriteArrayList<JsonNode>()
        private val redirects = AtomicInteger()
        private data class Reply(val code:Int,val body:String,val location:String?=null,val chunked:Boolean=false)
        @Volatile private var answer: (JsonNode)->Reply = { q -> success(q) }
        private fun json(req:JsonNode, result:String) = Reply(200, """{"jsonrpc":"2.0","id":${mapper.writeValueAsString(req["id"])},"result":$result}""")
        private fun success(req:JsonNode,lamports:String="18446744073709551615",slot:String="9007199254740993") =
            if(req["method"].asString()=="getGenesisHash") json(req,mapper.writeValueAsString(GENESIS))
            else json(req, """{"context":{"slot":$slot},"value":$lamports}""")
        private val node = HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/") { exchange ->
                exchange.use { ex ->
                    if (ex.requestURI.path=="/redirect-target") {
                        redirects.incrementAndGet()
                        ex.sendResponseHeaders(404,-1)
                        return@use
                    }
                    check(ex.requestMethod=="POST" && ex.requestURI.path=="/") { "Unexpected request or redirect" }
                    val req = mapper.readTree(ex.requestBody.readAllBytes())
                    check(req["method"].asString() in setOf("getGenesisHash","getBalance"))
                    calls.add(req)
                    val reply=answer(req)
                    val bytes=reply.body.toByteArray(StandardCharsets.UTF_8)
                    if(reply.location!=null) ex.responseHeaders.set("Location",reply.location)
                    ex.responseHeaders.set("Content-Type","application/json")
                    ex.sendResponseHeaders(reply.code,if(reply.chunked) 0 else bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            start()
        }
        @DynamicPropertySource @JvmStatic fun props(registry:DynamicPropertyRegistry) {
            registry.add("wallet.solana-observation.rpc-url") { "http://127.0.0.1:${node.address.port}/" }
            registry.add("wallet.solana-observation.expected-genesis-hash") { GENESIS }
        }
        @AfterAll @JvmStatic fun stopFixture() { node.stop(0) }
    }
}
