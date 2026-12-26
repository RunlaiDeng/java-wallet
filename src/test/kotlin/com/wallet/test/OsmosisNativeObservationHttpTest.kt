package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.WebApiApplication
import com.wallet.biz.config.WalletProperties
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.address.CosmosAddressCreator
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
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Real authenticated Spring HTTP and a local closed LCD fixture; no accounts or keys are created. */
@SpringBootTest(
    classes = [WebApiApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:osmosisobservation;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false", "wallet.deposit-delivery.consumer-id=17",
        "wallet.osmosis-observation.enabled=true", "wallet.osmosis-observation.expected-chain-id=osmo-test-5"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OsmosisNativeObservationHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var properties: WalletProperties
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val endpoint = "/block_chain/v1/get_osmosis_native_balance"
    private val token = "synthetic-osmosis-readonly-operator"
    private val reader = "synthetic-osmosis-restricted-reader"

    @BeforeEach
    fun setup() {
        for (table in listOf("white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-osmosis-operator',?), (17,'synthetic-osmosis-reader',?)",token,reader)
        calls.clear()
        redirects.set(0)
        reply = { path -> success(path) }
    }

    @Test
    fun `legacy Cosmos balance is explicitly unsupported without wallet routes`() {
        assertThat(body(request("/block_chain/v1/get_address_balance?chain=COSMOS&address=$ADDRESS"))["code"].asInt()).isEqualTo(502)
        val cosmos = catalog()
        for (field in listOf("addressCreationRoute","chainBalanceRoute","chainTransactionHashRoute","chainFeeRecommendationRoute","nativeWithdrawalRoute")) {
            assertThat(cosmos[field].asBoolean()).describedAs(field).isFalse()
        }
        assertThat(cosmos["nativeDepositScan"].asString()).isEqualTo("NONE")
        assertThat(cosmos["tokenDepositScan"].asString()).isEqualTo("NONE")
        assertThat(calls).isEmpty()
    }

    @Test
    fun `fixed chain denomination and canonical SDK addresses yield exact native balance`() {
        assertThat(CosmosAddressCreator("osmo").decodeAddress(ADDRESS)).isEqualTo(HexFormat.of().parseHex("f691acc67767786cfbc6eb8cef41f6cb5234cffe"))
        val response = request("$endpoint?address=$ADDRESS")
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("cache-control")).hasValue("no-store")
        val data = data(response)
        assertThat(data["chainId"].asString()).isEqualTo("osmo-test-5")
        assertThat(data["address"].asString()).isEqualTo(ADDRESS)
        assertThat(data["denom"].asString()).isEqualTo("uosmo")
        assertThat(data["symbol"].asString()).isEqualTo("OSMO")
        assertThat(data["displayExponent"].asInt()).isEqualTo(6)
        assertThat(data["source"].asString()).isEqualTo("LOCAL_TEST_FIXTURE")
        assertThat(data["amountBaseUnits"].isString).isTrue()
        assertThat(data["amountBaseUnits"].asString()).isEqualTo(MAX)
        assertThat(data["displayAmount"].asString()).isEqualTo("115792089237316195423570985008687907853269984665640564039457584007913129.639935")
        assertThat(data["blockHeight"].asString()).isEqualTo("9007199254740993")
        assertThat(data["heightStatus"].asString()).isEqualTo("NODE_REPORTED")
        assertCalls(NODE, STAKING, BANK)
        reply={ path -> success(path, "0", null) }
        val zero = data(request("$endpoint?address=$ADDRESS"))
        assertThat(zero["amountBaseUnits"].asString()).isEqualTo("0")
        assertThat(zero["displayAmount"].asString()).isEqualTo("0.000000")
        assertThat(zero["blockHeight"].isNull).isTrue()
        assertThat(zero["heightStatus"].asString()).isEqualTo("UNAVAILABLE")
        reply={ path -> success(path, "1", "9223372036854775807") }
        val one=data(request("$endpoint?address=$ADDRESS"))
        assertThat(one["displayAmount"].asString()).isEqualTo("0.000001")
        assertThat(one["blockHeight"].asString()).isEqualTo("9223372036854775807")
        assertNoWalletRows()
    }

    @Test
    fun `gateway metadata from the balance response supplies its exact height`() {
        val expected = "85186414"
        for (plain in listOf(emptyList(), listOf(expected))) {
            calls.clear()
            reply = { path -> if (path == BANK)
                success(path, "62199658350513", null).copy(heights = plain, gatewayHeights = listOf(expected))
                else success(path).copy(gatewayHeights = listOf("1")) }
            val observed = data(request("$endpoint?address=$ADDRESS"))
            assertThat(observed["displayAmount"].asString()).isEqualTo("62199658.350513")
            assertThat(observed["blockHeight"].isString).isTrue()
            assertThat(observed["blockHeight"].asString()).isEqualTo(expected)
            assertThat(observed["heightStatus"].asString()).isEqualTo("NODE_REPORTED")
            assertCalls(NODE, STAKING, BANK)
        }
        assertNoWalletRows()
    }

    @Test
    fun `gateway metadata cannot mask duplicate invalid or conflicting heights`() {
        val base = success(BANK, "0", null)
        val invalid = listOf(
            base.copy(gatewayHeights = listOf("0")),
            base.copy(gatewayHeights = listOf("1,2")),
            base.copy(gatewayHeights = listOf("1", "1")),
            base.copy(heights = listOf("1"), gatewayHeights = listOf("2")),
            base.copy(heights = listOf("1"), gatewayHeights = listOf("junk")),
            base.copy(heights = listOf("1", "1"), gatewayHeights = listOf("1"))
        )
        for ((i, response) in invalid.withIndex()) {
            calls.clear()
            reply = { path -> if (path == BANK) response else success(path) }
            assertUnobservable(i)
            assertCalls(NODE, STAKING, BANK)
        }
        assertNoWalletRows()
    }

    @Test
    fun `wrong chain ID or native staking denomination stops before any balance query`() {
        for (bad in listOf("""{"default_node_info":{"network":"osmosis-1"}}""",
            """{"default_node_info":{"network":"osmo-test-5","network":"osmosis-1"}}""",
            """{"default_node_info":{}}""")) {
            calls.clear()
            reply={ path -> if(path==NODE) Reply(200,bad) else success(path) }
            assertUnobservable()
            assertCalls(NODE)
        }
        calls.clear()
        reply={ path -> if(path==STAKING) Reply(200,"""{"params":{"bond_denom":"uatom"}}""") else success(path) }
        assertUnobservable()
        assertCalls(NODE,STAKING)
        assertNoWalletRows()
    }

    @Test
    fun `unavailable and malformed denomination amount or height never reports zero`() {
        val badAmounts=listOf("-1","01","+1","1.0","1e3"," 1","", BigInteger.ONE.shiftLeft(256).toString(),"9".repeat(100))
        val badResponses=badAmounts.map { Reply(200, """{"balance":{"denom":"uosmo","amount":"$it"}}""") } +
            listOf(
                Reply(200,"""{"balance":{"denom":"uosmo","amount":0}}"""),
                Reply(200,"""{"balance":{"denom":"ibc/fake","amount":"1"}}"""),
                Reply(200,"""{"balance":{"denom":"uosmo"}}"""),
                Reply(200,"""{"balance":null}"""),
                Reply(200,"""{"balance":{"denom":"uosmo","amount":"0","amount":"1"}}"""),
                Reply(200,"""{"code":5,"message":"fixture-upstream-error"}"""),
                Reply(200,"""{"balance":{"denom":"uosmo","amount":"0"}}{}"""),
                Reply(404,"fixture-upstream-error"),
                Reply(503,"fixture-upstream-error"),
                Reply(302,"",location="/redirect-target"),
                Reply(200,"x".repeat(70000)),
                Reply(200,"x".repeat(70000),chunked=true)
            ) + listOf("-1","0","01","junk","9223372036854775808","1,2").map { h -> success(BANK,"0",h) } +
            success(BANK,"0",null).copy(heights=listOf("1","2"))
        for ((i,bad) in badResponses.withIndex()) {
            calls.clear()
            reply={ path -> if(path==BANK) bad else success(path) }
            assertUnobservable(i)
            assertCalls(NODE, STAKING, BANK)
        }
        assertThat(redirects.get()).isZero()
        assertNoWalletRows()
    }

    @Test
    fun `operator and exact account input are checked before any node access`() {
        assertThat(body(request("$endpoint?address=$ADDRESS",null))["code"].asInt()).isNotEqualTo(200)
        assertThat(request("$endpoint?address=$ADDRESS",reader).statusCode()).isEqualTo(403)
        val invalid=listOf("", "address=", "address=osmo1invalid",
            "address=${ADDRESS.uppercase()}", "address=${ADDRESS.dropLast(1)}q",
            "address=cosmos176g6e3nhvauxe77xawxw7s0kedfrfnl7lp4n29",
            "address=osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7kqasyal7ahsy2x7y2hcswcmr34",
            "address=$ADDRESS&address=$ADDRESS","address=$ADDRESS&denom=uatom",
            "address=$ADDRESS&tokenAddress=uosmo","address=$ADDRESS&chainId=osmosis-1",
            "address=$ADDRESS&lcdUrl=${encode("http://127.0.0.1:1/")}")
        for(q in invalid) assertThat(body(request("$endpoint?$q"))["code"].asInt()).describedAs(q).isEqualTo(501)
        jdbc.update("DELETE FROM white")
        assertThat(body(request("$endpoint?address=$ADDRESS"))["code"].asInt()).isEqualTo(503)
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun `catalog exposes only fixed Osmosis nonproduction observation separate from generic Cosmos support`() {
        val cosmos=catalog()
        assertThat(cosmos["osmosisNativeBalanceObservation"].asString()).isEqualTo("TESTNET_CONFIGURED_LOCAL_FIXTURE")
        assertThat(cosmos["chainBalanceRoute"].asBoolean()).isFalse()
        assertThat(cosmos["addressCreationRoute"].asBoolean()).isFalse()
        assertThat(cosmos["nativeWithdrawalRoute"].asBoolean()).isFalse()
        assertThat(cosmos["tokenWithdrawalRoute"].asString()).isEqualTo("NONE")
        assertThat(cosmos["watchOnlyImport"].asString()).isEqualTo("NONE")
        assertThat(calls).isEmpty()
    }

    @Test
    fun `disabled unauthorized network configurations have no outbound requests`() {
        val original=properties.osmosisObservation
        try {
            properties.osmosisObservation=original.copy(enabled=false)
            assertConfigurationUnavailable("TESTNET_DISABLED")
            val rejects=listOf(
                original.copy(expectedChainId="osmosis-1"),
                original.copy(expectedChainId=""),
                original.copy(lcdUrl="https://lcd.osmosis.zone/"),
                original.copy(lcdUrl="https://rpc.testnet.osmosis.zone/"),
                original.copy(lcdUrl="https://lcd.testnet.osmosis.zone:444/"),
                original.copy(lcdUrl="https://fixture.invalid/"),
                original.copy(lcdUrl="http://localhost:${node.address.port}/"),
                original.copy(lcdUrl="http://127.0.0.1:${node.address.port}/?q=1"),
                original.copy(lcdUrl="http://127.0.0.1:${node.address.port}/other/../"),
                original.copy(lcdUrl="http://@127.0.0.1:${node.address.port}/"),
                original.copy(lcdUrl="http://fixture-user@127.0.0.1:${node.address.port}/")
            )
            for (config in rejects) {
                properties.osmosisObservation=config
                assertConfigurationUnavailable("TESTNET_MISCONFIGURED")
            }
            // Merely inspecting config does not contact the public testnet.
            properties.osmosisObservation=original.copy(lcdUrl="https://lcd.testnet.osmosis.zone/")
            assertThat(catalog()["osmosisNativeBalanceObservation"].asString()).isEqualTo("TESTNET_CONFIGURED_PUBLIC_LCD")
            assertThat(calls).isEmpty()
        } finally { properties.osmosisObservation=original }
    }

    @Test
    fun `slow local LCD is rejected rather than guessed or retried`() {
        reply={ path ->
            if(path==BANK) Thread.sleep(4_500)
            success(path)
        }
        val started=System.nanoTime()
        assertUnobservable()
        assertThat(Duration.ofNanos(System.nanoTime()-started)).isLessThan(Duration.ofSeconds(8))
        assertCalls(NODE, STAKING, BANK)
        assertNoWalletRows()
    }

    private fun assertConfigurationUnavailable(expected:String) {
        val result=body(request("$endpoint?address=$ADDRESS"))
        assertThat(result["code"].asInt()).isEqualTo(509)
        assertThat(result["msg"].asString()).doesNotContain("127.0.0.1","fixture-user")
        assertThat(catalog()["osmosisNativeBalanceObservation"].asString()).isEqualTo(expected)
        assertThat(calls).isEmpty()
    }

    private fun catalog():JsonNode {
        val data=data(request("/block_chain/v1/get_chain_capabilities"))
        assertThat(data["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        return data["chains"].toList().single { it["chain"].asString()=="COSMOS" }
    }
    private fun assertUnobservable(index:Int=-1) {
        val result=body(request("$endpoint?address=$ADDRESS"))
        assertThat(result["code"].asInt()).describedAs("bad response $index").isEqualTo(515)
        assertThat(result["data"].asString()).isEmpty()
        assertThat(result["msg"].asString()).doesNotContain("fixture-upstream-error","127.0.0.1")
    }
    private fun assertCalls(vararg expected:String) {
        assertThat(calls.map { it.path }).containsExactly(*expected)
        assertThat(calls.all { it.method=="GET" && !it.credentials }).isTrue()
        assertThat(calls.filter { it.path==BANK }.all { it.query=="denom=uosmo" }).isTrue()
        assertThat(calls.filter { it.path!=BANK }.all { it.query==null }).isTrue()
    }
    private fun assertNoWalletRows() {
        for (table in listOf("address","deposit","withdraw"))
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM $table",Long::class.java)).isZero()
    }
    private fun data(response:HttpResponse<String>):JsonNode=body(response).also { assertThat(it["code"].asInt()).isEqualTo(200) }["data"]
    private fun body(response:HttpResponse<String>)=mapper.readTree(response.body())
    private fun encode(v:String)=URLEncoder.encode(v,StandardCharsets.UTF_8)
    private fun request(path:String,bearer:String?=token):HttpResponse<String> {
        val req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
        if(bearer!=null) req.header("access_token",bearer)
        return client.send(req.build(),HttpResponse.BodyHandlers.ofString())
    }
    companion object {
        private val mapper=JsonMapper.builder().build()
        // SHA-256 of a public fixture label truncated to 20 bytes, not derived from any key.
        private const val ADDRESS="osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7h6xruh"
        private const val NODE="/cosmos/base/tendermint/v1beta1/node_info"
        private const val STAKING="/cosmos/staking/v1beta1/params"
        private const val BANK="/cosmos/bank/v1beta1/balances/$ADDRESS/by_denom"
        private val MAX=BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE).toString()
        private data class Call(val path:String,val method:String,val query:String?,val credentials:Boolean)
        private data class Reply(val code:Int,val body:String,val heights:List<String> = emptyList(),val location:String?=null,val chunked:Boolean=false, val gatewayHeights:List<String> = emptyList())
        private val calls=CopyOnWriteArrayList<Call>()
        private val redirects=AtomicInteger()
        @Volatile private var reply:(String)->Reply={ path -> success(path) }
        private fun success(path:String,amount:String=MAX,height:String?="9007199254740993")=when(path) {
            NODE -> Reply(200,"""{"default_node_info":{"network":"osmo-test-5"}}""")
            STAKING -> Reply(200,"""{"params":{"bond_denom":"uosmo"}}""")
            BANK -> Reply(200,"""{"balance":{"denom":"uosmo","amount":"$amount"}}""",listOfNotNull(height))
            else -> error("Unknown read-only fixture path")
        }
        private val node=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/") { exchange ->
                exchange.use { ex ->
                    val path=ex.requestURI.path
                    if(path=="/redirect-target") {
                        redirects.incrementAndGet()
                        ex.sendResponseHeaders(404,-1)
                        return@use
                    }
                    check(path in setOf(NODE,STAKING,BANK)) { "Unexpected non-read fixture path" }
                    calls.add(Call(path,ex.requestMethod,ex.requestURI.rawQuery,
                        ex.requestHeaders.containsKey("access_token") || ex.requestHeaders.containsKey("Authorization")))
                    val r=reply(path)
                    r.heights.forEach { ex.responseHeaders.add("x-cosmos-block-height",it) }
                    r.gatewayHeights.forEach { ex.responseHeaders.add("Grpc-Metadata-X-Cosmos-Block-Height",it) }
                    if(r.location!=null) ex.responseHeaders.set("Location",r.location)
                    ex.responseHeaders.set("Content-Type","application/json")
                    val bytes=r.body.toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(r.code,if(r.chunked) 0 else bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            start()
        }
        @DynamicPropertySource @JvmStatic fun props(registry:DynamicPropertyRegistry) {
            registry.add("wallet.osmosis-observation.lcd-url") { "http://127.0.0.1:${node.address.port}/" }
        }
        @AfterAll @JvmStatic fun stopFixture() { node.stop(0) }
    }
}
