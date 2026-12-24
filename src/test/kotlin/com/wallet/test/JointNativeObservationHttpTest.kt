package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.WebApiApplication
import com.wallet.biz.config.WalletProperties
import org.assertj.core.api.Assertions.assertThat
import org.bitcoinj.core.Base58
import org.consenlabs.tokencore.wallet.address.CosmosAddressCreator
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
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Both nonproduction observations in the SAME actual wallet process; two closed
 * loopback protocol fixtures, no keys or external network.
 */
@SpringBootTest(
    classes = [WebApiApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:jointnativeobservation;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false", "wallet.deposit-delivery.consumer-id=17",
        "wallet.solana-observation.enabled=true", "wallet.solana-observation.cluster=LOCALNET",
        "wallet.osmosis-observation.enabled=true", "wallet.osmosis-observation.expected-chain-id=osmo-test-5"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class JointNativeObservationHttpTest {
    @LocalServerPort private var port=0
    @Autowired private lateinit var jdbc:JdbcTemplate
    @Autowired private lateinit var properties:WalletProperties
    private val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val token="synthetic-joint-native-operator"
    private val reader="synthetic-joint-native-reader"
    private val solPath="/block_chain/v1/get_solana_native_balance"
    private val osmoPath="/block_chain/v1/get_osmosis_native_balance"
    private val solQuery="$solPath?address=$SOL_ADDRESS"
    private val osmoQuery="$osmoPath?address=$OSMO_ADDRESS"

    @BeforeEach
    fun setup() {
        for(table in listOf("white","user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-joint-operator',?), (17,'synthetic-joint-reader',?)",token,reader)
        clearCalls()
        reportedSolGenesis=SOL_GENESIS
        reportedOsmoNetwork="osmo-test-5"
    }

    @Test
    fun `both independent SDK public addresses yield protocol-correct balances in a single wallet instance`() {
        assertThat(CosmosAddressCreator("osmo").decodeAddress(OSMO_ADDRESS)).isEqualTo(HexFormat.of().parseHex("f691acc67767786cfbc6eb8cef41f6cb5234cffe"))
        assertThat(SolanaAddressCreator.decodeAddress(SOL_ADDRESS)).isEqualTo(SOL_ADDRESS_BYTES)
        val osmo=data(request(osmoQuery))
        assertThat(osmo["chainId"].asString()).isEqualTo("osmo-test-5")
        assertThat(osmo["amountBaseUnits"].asString()).isEqualTo("9007199254740993000001")
        assertThat(osmo["displayAmount"].asString()).isEqualTo("9007199254740993.000001")
        assertThat(osmo["heightStatus"].asString()).isEqualTo("UNAVAILABLE")
        assertThat(osmo["blockHeight"].isNull).isTrue()
        assertThat(osmoCalls.map { it.operation }).containsExactly(OSMO_NODE,OSMO_STAKING,OSMO_BANK)
        assertThat(solCalls).isEmpty()
        val sol=data(request(solQuery))
        assertThat(sol["cluster"].asString()).isEqualTo("LOCALNET")
        assertThat(sol["genesisHash"].asString()).isEqualTo(SOL_GENESIS)
        assertThat(sol["lamports"].asString()).isEqualTo("9007199254740993")
        assertThat(sol["sol"].asString()).isEqualTo("9007199.254740993")
        assertThat(sol["slot"].asString()).isEqualTo("7")
        assertThat(sol["commitmentRequested"].asString()).isEqualTo("finalized")
        assertThat(solCalls.map { it.operation }).containsExactly("getGenesisHash","getBalance")
        assertThat(osmoCalls.map { it.operation }).containsExactly(OSMO_NODE,OSMO_STAKING,OSMO_BANK)
        assertNoForwardedCredentials()
        assertNoWalletRows()
    }

    @Test
    fun `generic legacy chain routes remain unsupported and capability reads never contact nodes`() {
        assertThat(body(request("/block_chain/v1/get_address_balance?chain=SOLANA&address=$SOL_ADDRESS"))["code"].asInt()).isEqualTo(502)
        assertThat(body(request("/block_chain/v1/get_address_balance?chain=COSMOS&address=$OSMO_ADDRESS"))["code"].asInt()).isEqualTo(502)
        val snapshot=inventory()
        assertThat(snapshot["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        for(chain in listOf("SOLANA","COSMOS")) {
            val item=cap(snapshot,chain)
            for(field in listOf("chainBalanceRoute","chainTransactionHashRoute","chainFeeRecommendationRoute","addressCreationRoute","nativeWithdrawalRoute"))
                assertThat(item[field].asBoolean()).describedAs("$chain:$field").isFalse()
            assertThat(item["nativeDepositScan"].asString()).isEqualTo("NONE")
            assertThat(item["tokenDepositScan"].asString()).isEqualTo("NONE")
            assertThat(item["tokenWithdrawalRoute"].asString()).isEqualTo("NONE")
            assertThat(item["watchOnlyImport"].asString()).isEqualTo("NONE")
        }
        assertCapabilities("NONPRODUCTION_CONFIGURED","TESTNET_CONFIGURED_LOCAL_FIXTURE")
        assertNoCalls()
    }

    @Test
    fun `independent switches and invalid configuration never enable or block the other protocol`() {
        val originalSol=properties.solanaObservation
        val originalOsmo=properties.osmosisObservation
        try {
            properties.solanaObservation=originalSol.copy(enabled=false)
            assertCapabilities("NONPRODUCTION_DISABLED","TESTNET_CONFIGURED_LOCAL_FIXTURE")
            assertUnavailable(solQuery,509)
            assertNoCalls()
            data(request(osmoQuery))
            assertThat(solCalls).isEmpty()
            assertThat(osmoCalls.map { it.operation }).containsExactly(OSMO_NODE,OSMO_STAKING,OSMO_BANK)

            clearCalls()
            properties.solanaObservation=originalSol
            properties.osmosisObservation=originalOsmo.copy(enabled=false)
            assertCapabilities("NONPRODUCTION_CONFIGURED","TESTNET_DISABLED")
            assertUnavailable(osmoQuery,509)
            assertNoCalls()
            data(request(solQuery))
            assertThat(osmoCalls).isEmpty()
            assertThat(solCalls.map { it.operation }).containsExactly("getGenesisHash","getBalance")

            clearCalls()
            properties.solanaObservation=originalSol.copy(expectedGenesisHash="")
            properties.osmosisObservation=originalOsmo
            assertCapabilities("NONPRODUCTION_MISCONFIGURED","TESTNET_CONFIGURED_LOCAL_FIXTURE")
            assertUnavailable(solQuery,509)
            data(request(osmoQuery))
            assertThat(solCalls).isEmpty()
            assertThat(osmoCalls).hasSize(3)

            clearCalls()
            properties.solanaObservation=originalSol
            properties.osmosisObservation=originalOsmo.copy(expectedChainId="osmosis-1")
            assertCapabilities("NONPRODUCTION_CONFIGURED","TESTNET_MISCONFIGURED")
            assertUnavailable(osmoQuery,509)
            data(request(solQuery))
            assertThat(osmoCalls).isEmpty()
            assertThat(solCalls).hasSize(2)

            clearCalls()
            properties.solanaObservation=originalSol.copy(enabled=false)
            properties.osmosisObservation=originalOsmo.copy(enabled=false)
            assertCapabilities("NONPRODUCTION_DISABLED","TESTNET_DISABLED")
            assertUnavailable(solQuery,509)
            assertUnavailable(osmoQuery,509)
            assertNoCalls()
        } finally { properties.solanaObservation=originalSol;properties.osmosisObservation=originalOsmo }
        assertNoWalletRows()
    }

    @Test
    fun `wrong node identity affects only its own route and never triggers a fallback`() {
        reportedSolGenesis=OTHER_SOL_GENESIS
        assertUnavailable(solQuery,515)
        assertThat(solCalls.map { it.operation }).containsExactly("getGenesisHash")
        assertThat(osmoCalls).isEmpty()
        data(request(osmoQuery))
        assertThat(osmoCalls.map { it.operation }).containsExactly(OSMO_NODE,OSMO_STAKING,OSMO_BANK)
        clearCalls()
        reportedSolGenesis=SOL_GENESIS
        reportedOsmoNetwork="osmosis-1"
        assertUnavailable(osmoQuery,515)
        assertThat(osmoCalls.map { it.operation }).containsExactly(OSMO_NODE)
        assertThat(solCalls).isEmpty()
        data(request(solQuery))
        assertThat(solCalls.map { it.operation }).containsExactly("getGenesisHash","getBalance")
        assertNoForwardedCredentials()
        assertNoWalletRows()
    }

    @Test
    fun `joint transport accepts parallel reads without shared amount height or identity state`() {
        val sol=CompletableFuture.supplyAsync { data(request(solQuery)) }
        val osmo=CompletableFuture.supplyAsync { data(request(osmoQuery)) }
        val s=sol.get(15,TimeUnit.SECONDS)
        val o=osmo.get(15,TimeUnit.SECONDS)
        assertThat(s["lamports"].asString()).isEqualTo("9007199254740993")
        assertThat(s["slot"].asString()).isEqualTo("7")
        assertThat(o["amountBaseUnits"].asString()).isEqualTo("9007199254740993000001")
        assertThat(o["blockHeight"].isNull).isTrue()
        assertThat(solCalls.map { it.operation }).containsExactly("getGenesisHash","getBalance")
        assertThat(osmoCalls.map { it.operation }).containsExactly(OSMO_NODE,OSMO_STAKING,OSMO_BANK)
        assertNoForwardedCredentials()
        assertNoWalletRows()
    }

    @Test
    fun `cross-protocol addresses overrides and restricted operators cannot access either node`() {
        for (path in listOf(solQuery,osmoQuery)) {
            assertThat(body(request(path,null))["code"].asInt()).isNotEqualTo(200)
            assertThat(request(path,reader).statusCode()).isEqualTo(403)
        }
        for(path in listOf(
            "$solPath?address=$OSMO_ADDRESS", "$osmoPath?address=$SOL_ADDRESS",
            "$solQuery&lcdUrl=http%3A%2F%2F127.0.0.1%3A1",
            "$osmoQuery&rpcUrl=http%3A%2F%2F127.0.0.1%3A1",
            "$solQuery&chainId=osmo-test-5","$osmoQuery&cluster=LOCALNET",
            "$solQuery&denom=uosmo","$osmoQuery&tokenAddress=$SOL_ADDRESS",
            "$solQuery&address=$SOL_ADDRESS","$osmoQuery&address=$OSMO_ADDRESS"
        )) assertUnavailable(path,501)
        assertNoCalls()
        jdbc.update("DELETE FROM white")
        for(path in listOf(solQuery,osmoQuery)) assertThat(body(request(path))["code"].asInt()).isEqualTo(503)
        assertNoCalls()
        assertNoWalletRows()
    }

    private fun assertUnavailable(path:String,expected:Int) {
        val response=request(path)
        assertThat(response.headers().firstValue("cache-control")).hasValue("no-store")
        val json=body(response)
        assertThat(json["code"].asInt()).isEqualTo(expected)
        assertThat(json["data"].asString()).isEmpty()
    }

    private fun assertCapabilities(sol:String,osmo:String) {
        val snapshot=inventory()
        val s=cap(snapshot,"SOLANA");val o=cap(snapshot,"COSMOS");val btc=cap(snapshot,"BITCOIN")
        assertThat(snapshot["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        assertThat(snapshot["withdrawalGlobalSwitchOn"].asBoolean()).isFalse()
        assertThat(s["solanaNativeBalanceObservation"].asString()).isEqualTo(sol)
        assertThat(s["osmosisNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(o["osmosisNativeBalanceObservation"].asString()).isEqualTo(osmo)
        assertThat(o["solanaNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        for(field in listOf("solanaNativeBalanceObservation","osmosisNativeBalanceObservation"))
            assertThat(btc[field].asString()).isEqualTo("NOT_APPLICABLE")
        for(item in listOf(s,o)) {
            assertThat(item["chainBalanceRoute"].asBoolean()).isFalse()
            assertThat(item["addressCreationRoute"].asBoolean()).isFalse()
            assertThat(item["nativeWithdrawalRoute"].asBoolean()).isFalse()
            assertThat(item["nativeDepositScan"].asString()).isEqualTo("NONE")
        }
    }

    private fun inventory()=data(request("/block_chain/v1/get_chain_capabilities"))
    private fun cap(response:JsonNode,chain:String)=response["chains"].toList().single { it["chain"].asString()==chain }
    private fun clearCalls() { solCalls.clear(); osmoCalls.clear() }
    private fun assertNoCalls() { assertThat(solCalls).isEmpty(); assertThat(osmoCalls).isEmpty() }
    private fun assertNoForwardedCredentials() {
        assertThat((solCalls+osmoCalls).none { it.credentials }).isTrue()
    }
    private fun assertNoWalletRows() {
        for(table in listOf("address","deposit","withdraw"))
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM $table",Long::class.java)).isZero()
    }
    private fun body(response:HttpResponse<String>)=mapper.readTree(response.body())
    private fun data(response:HttpResponse<String>):JsonNode {
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("cache-control")).hasValue("no-store")
        return body(response).also { assertThat(it["code"].asInt()).isEqualTo(200) }["data"]
    }
    private fun request(path:String,bearer:String?=token):HttpResponse<String> {
        val request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
        if(bearer!=null) request.header("access_token",bearer)
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        private val mapper=JsonMapper.builder().build()
        private val SOL_ADDRESS_BYTES=ByteArray(32) {(100+it).toByte()}
        private val SOL_ADDRESS=Base58.encode(SOL_ADDRESS_BYTES)
        private val SOL_GENESIS=Base58.encode(ByteArray(32) {(1+it).toByte()})
        private val OTHER_SOL_GENESIS=Base58.encode(ByteArray(32) {(50+it).toByte()})
        private const val OSMO_ADDRESS="osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7h6xruh"
        private const val OSMO_NODE="/cosmos/base/tendermint/v1beta1/node_info"
        private const val OSMO_STAKING="/cosmos/staking/v1beta1/params"
        private const val OSMO_BANK="/cosmos/bank/v1beta1/balances/$OSMO_ADDRESS/by_denom"
        private data class Call(val operation:String,val credentials:Boolean)
        private val solCalls=CopyOnWriteArrayList<Call>()
        private val osmoCalls=CopyOnWriteArrayList<Call>()
        @Volatile private var reportedSolGenesis=SOL_GENESIS
        @Volatile private var reportedOsmoNetwork="osmo-test-5"
        private val solNode=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/") { exchange ->
                exchange.use { ex ->
                    check(ex.requestMethod=="POST" && ex.requestURI.toString()=="/")
                    val q=mapper.readTree(ex.requestBody.readAllBytes())
                    check(q["jsonrpc"].asString()=="2.0")
                    val method=q["method"].asString()
                    solCalls.add(Call(method,ex.requestHeaders.containsKey("access_token") || ex.requestHeaders.containsKey("Authorization")))
                    val response=when(method) {
                        "getGenesisHash" -> {
                            check(q["params"].size()==0)
                            mapper.writeValueAsString(reportedSolGenesis)
                        }
                        "getBalance" -> {
                            check(q["params"][0].asString()==SOL_ADDRESS && q["params"][1]["commitment"].asString()=="finalized")
                            """{"context":{"slot":7},"value":9007199254740993}"""
                        }
                        else -> error("Unexpected protocol method")
                    }
                    val bytes="""{"jsonrpc":"2.0","id":${mapper.writeValueAsString(q["id"])},"result":$response}""".toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.set("Content-Type","application/json")
                    ex.sendResponseHeaders(200,bytes.size.toLong()); ex.responseBody.write(bytes)
                }
            }
            start()
        }
        private val osmoNode=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/") { exchange ->
                exchange.use { ex ->
                    check(ex.requestMethod=="GET")
                    val path=ex.requestURI.path
                    osmoCalls.add(Call(path,ex.requestHeaders.containsKey("access_token") || ex.requestHeaders.containsKey("Authorization")))
                    val response=when(path) {
                        OSMO_NODE -> """{"default_node_info":{"network":"$reportedOsmoNetwork"}}"""
                        OSMO_STAKING -> """{"params":{"bond_denom":"uosmo"}}"""
                        OSMO_BANK -> {
                            check(ex.requestURI.rawQuery=="denom=uosmo")
                            """{"balance":{"denom":"uosmo","amount":"9007199254740993000001"}}"""
                        }
                        else -> error("Unexpected LCD route")
                    }
                    val bytes=response.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.set("Content-Type","application/json")
                    ex.sendResponseHeaders(200,bytes.size.toLong()); ex.responseBody.write(bytes)
                }
            }
            start()
        }
        @DynamicPropertySource @JvmStatic fun props(registry:DynamicPropertyRegistry) {
            registry.add("wallet.solana-observation.rpc-url") { "http://127.0.0.1:${solNode.address.port}/" }
            registry.add("wallet.solana-observation.expected-genesis-hash") { SOL_GENESIS }
            registry.add("wallet.osmosis-observation.lcd-url") { "http://127.0.0.1:${osmoNode.address.port}/" }
        }
        @AfterAll @JvmStatic fun stop() {solNode.stop(0);osmoNode.stop(0)}
    }
}
