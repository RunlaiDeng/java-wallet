package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.api.scheduler.DynamicTaskScheduler
import com.wallet.biz.outbound.OutboundLedger
import com.wallet.biz.config.WalletProperties
import com.wallet.hsm.config.ScanKeyStoreConfig
import com.wallet.hsm.controller.HsmController
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.chain.ChainCapabilities
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** Local HTTP and persistence smoke test; no real signing keys, nodes or funds. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:wallet_test;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false",
        "keystore.enabled=false",
        "wallet.operations.withdraw-enabled=false"
    ]
)
class WebApiApplicationTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var walletProperties: WalletProperties
    private val mapper = JsonMapper()

    @BeforeEach
    fun resetCatalogAndOperators() {
        jdbc.update("DELETE FROM white")
        jdbc.update("DELETE FROM user")
        jdbc.update("DELETE FROM token")
    }

    private val client = HttpClient.newHttpClient()

    @Test
    fun `fresh wallet starts with health and API documentation`() {
        val health = get("/actuator/health")
        assertThat(health.statusCode()).isEqualTo(200)
        assertThat(health.body()).contains("\"status\":\"UP\"")
        val docs = get("/v3/api-docs")
        assertThat(docs.statusCode()).isEqualTo(200)
        assertThat(docs.body()).contains("\"/wallet/v1/send\"")
    }

    @Test
    fun `default startup never initializes signing keys or jobs`() {
        assertThat(context.getBeansOfType(ScanKeyStoreConfig::class.java)).isEmpty()
        assertThat(context.getBeansOfType(HsmController::class.java)).isEmpty()
        assertThat(context.getBeansOfType(DynamicTaskScheduler::class.java)).isEmpty()
        assertThat(context.getBeansOfType(OutboundLedger::class.java)).isEmpty()
    }

    @Test
    fun `protected wallet route fails closed without a configured account`() {
        val result = get("/wallet/v1/get_hot_address?chain=ETHEREUM&type=100")
        // Preserve the legacy response envelope instead of changing clients to HTTP 401 handling.
        assertThat(result.body()).contains("\"code\":").doesNotContain("\"code\":200")
    }

    @Test
    fun `empty catalog never disguises route inventory as production support`() {
        authenticateFixture()
        val response = get(CAPABILITIES, TOKEN)
        val inventory = data(response)
        assertThat(response.headers().firstValue("cache-control")).hasValue("no-store")
        assertThat(inventory["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        assertThat(inventory["schedulerStartupSwitchOn"].asBoolean()).isFalse()
        assertThat(inventory["withdrawalGlobalSwitchOn"].asBoolean()).isFalse()
        val btc = chain(inventory, "BITCOIN")
        assertThat(btc["nativeDepositScan"].asString()).isEqualTo("IMPLEMENTED_NOT_SCHEDULED")
        assertThat(btc["tokenDepositScan"].asString()).isEqualTo("OMNI_STAGE_DECLARED")
        assertThat(btc["watchOnlyImport"].asString()).isEqualTo("LEGACY_RPC_OR_OPT_IN_DESCRIPTOR")
        assertThat(btc["descriptorImportSelected"].asBoolean()).isFalse()
        assertThat(btc["catalogSymbols"].size()).isZero()
        assertThat(btc["solanaNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(btc["osmosisNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        val eth = chain(inventory, "ETHEREUM")
        assertThat(eth["nativeDepositScan"].asString()).isEqualTo("SCHEDULER_STAGE_DECLARED")
        assertThat(eth["tokenDepositScan"].asString()).isEqualTo("ERC20_STAGE_DECLARED")
        val ltc = chain(inventory, "LITECOIN")
        assertThat(ltc["addressCreationRoute"].asBoolean()).isTrue()
        assertThat(ltc["nativeDepositScan"].asString()).isEqualTo("IMPLEMENTED_NOT_SCHEDULED")
        assertThat(ltc["chainBalanceRoute"].asBoolean()).isFalse()
        val cosmos = chain(inventory, "COSMOS")
        assertThat(cosmos["osmosisNativeBalanceObservation"].asString()).isEqualTo("TESTNET_DISABLED")
        assertThat(cosmos["solanaNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(cosmos["chainBalanceRoute"].asBoolean()).isFalse()
        val disabledOsmo = get("/block_chain/v1/get_osmosis_native_balance?address=osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7h6xruh", TOKEN)
        assertThat(disabledOsmo.body()).contains("\"code\":509")
        assertThat(disabledOsmo.headers().firstValue("cache-control")).hasValue("no-store")
        val sol = chain(inventory, "SOLANA")
        assertThat(sol["addressCreationRoute"].asBoolean()).isFalse()
        assertThat(sol["solanaNativeBalanceObservation"].asString()).isEqualTo("NONPRODUCTION_DISABLED")
        assertThat(sol["osmosisNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(sol["chainBalanceRoute"].asBoolean()).isFalse()
        val disabled = get("/block_chain/v1/get_solana_native_balance?address=11111111111111111111111111111111", TOKEN)
        assertThat(disabled.body()).contains("\"code\":509")
        assertThat(disabled.headers().firstValue("cache-control")).hasValue("no-store")
        assertThat(sol["nativeWithdrawalRoute"].asBoolean()).isFalse()
        assertThat(sol["nativeDepositScan"].asString()).isEqualTo("NONE")
    }

    @Test
    fun `RC33 Stellar account creation does not enable any backend routes`() {
        val capabilities = ChainCapabilities.describe(ChainType.STELLAR)
        assertThat(capabilities[ChainCapabilities.Feature.STELLAR_ACCOUNT_CREATION])
            .isEqualTo(ChainCapabilities.Level.LOCAL_TESTED)
        assertThat(capabilities[ChainCapabilities.Feature.RPC_BROADCAST])
            .isEqualTo(ChainCapabilities.Level.NOT_IMPLEMENTED)
        authenticateFixture()
        jdbc.update("INSERT INTO token (chain_type,token_symbol) VALUES ('STELLAR','XLM_FIXTURE')")
        val previousWithdraw = walletProperties.operations.withdrawEnabled
        try {
            walletProperties.operations.withdrawEnabled = true
            val inventory = data(get(CAPABILITIES, TOKEN))
            assertThat(inventory["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
            assertThat(inventory["withdrawalGlobalSwitchOn"].asBoolean()).isTrue()
            val stellar = chain(inventory, "STELLAR")
            assertThat(stellar["catalogSymbols"].toList().map { it.asString() }).containsExactly("XLM_FIXTURE")
            for (field in listOf("addressCreationRoute", "chainBalanceRoute", "chainTransactionHashRoute",
                "chainFeeRecommendationRoute", "nativeWithdrawalRoute")) {
                assertThat(stellar[field].isBoolean).isTrue()
                assertThat(stellar[field].asBoolean()).isFalse()
            }
            for (field in listOf("tokenWithdrawalRoute", "nativeDepositScan", "tokenDepositScan", "watchOnlyImport"))
                assertThat(stellar[field].asString()).isEqualTo("NONE")
        } finally {
            walletProperties.operations.withdrawEnabled = previousWithdraw
        }
    }

    @Test
    fun `XRPL NetworkID support still never enables an XRP backend route`() {
        val capabilities = ChainCapabilities.describe(ChainType.XRP)
        assertThat(capabilities[ChainCapabilities.Feature.XRP_NETWORK_ID_PAYMENT])
            .isEqualTo(ChainCapabilities.Level.LOCAL_TESTED)
        assertThat(capabilities[ChainCapabilities.Feature.RPC_BROADCAST])
            .isEqualTo(ChainCapabilities.Level.NOT_IMPLEMENTED)

        authenticateFixture()
        jdbc.update("INSERT INTO token (chain_type,token_symbol) VALUES (?,?)", ChainType.XRP, "XRP_FIXTURE")
        val previousWithdraw = walletProperties.operations.withdrawEnabled
        try {
            walletProperties.operations.withdrawEnabled = true
            val inventory = data(get(CAPABILITIES, TOKEN))
            assertThat(inventory["withdrawalGlobalSwitchOn"].asBoolean()).isTrue()
            assertThat(inventory["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
            val xrp = chain(inventory, ChainType.XRP)
            assertThat(xrp["catalogSymbols"].toList().map { it.asString() }).containsExactly("XRP_FIXTURE")
            for (field in listOf("addressCreationRoute", "chainBalanceRoute", "chainTransactionHashRoute",
                "chainFeeRecommendationRoute", "nativeWithdrawalRoute")) {
                assertThat(xrp[field].isBoolean).isTrue()
                assertThat(xrp[field].asBoolean()).isFalse()
            }
            for (field in listOf("tokenWithdrawalRoute", "nativeDepositScan", "tokenDepositScan", "watchOnlyImport"))
                assertThat(xrp[field].asString()).isEqualTo("NONE")
        } finally {
            walletProperties.operations.withdrawEnabled = previousWithdraw
        }
    }

    @Test
    fun `BCH and BSV explicitly block legacy outbound while retaining public address capability`() {
        authenticateFixture()
        jdbc.update("INSERT INTO token (chain_type,token_symbol) VALUES ('BITCOINCASH','BCH_CATALOG_FIXTURE')")
        val inventory = data(get(CAPABILITIES, TOKEN))
        assertThat(inventory["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        assertThat(inventory["withdrawalGlobalSwitchOn"].asBoolean()).isFalse()
        val bch = chain(inventory, "BITCOINCASH")
        assertThat(bch["addressCreationRoute"].asBoolean()).isTrue()
        assertThat(bch["nativeWithdrawalRoute"].asBoolean()).isFalse()
        assertThat(bch["legacyForkOutboundSafety"].asString()).isEqualTo("LEGACY_NODE_SIGNING_BLOCKED")
        assertThat(bch["nativeDepositScan"].asString()).isEqualTo("IMPLEMENTED_NOT_SCHEDULED")
        assertThat(bch["watchOnlyImport"].asString()).isEqualTo("LEGACY_RPC")
        assertThat(bch["tokenWithdrawalRoute"].asString()).isEqualTo("NONE")
        assertThat(bch["catalogSymbols"].toList().map { it.asString() }).containsExactly("BCH_CATALOG_FIXTURE")
        assertThat(bch.path("bchNativePaymentAdapter").asString())
            .isEqualTo("LEGACY_NODE_SIGNING_DISABLED_TYPED_ADAPTER_NOT_INTEGRATED")
        val bsv = chain(inventory, "BITCOINSV")
        assertThat(bsv["addressCreationRoute"].asBoolean()).isTrue()
        assertThat(bsv["nativeWithdrawalRoute"].asBoolean()).isFalse()
        assertThat(bsv["nativeDepositScan"].asString()).isEqualTo("IMPLEMENTED_NOT_SCHEDULED")
        assertThat(bsv["watchOnlyImport"].asString()).isEqualTo("LEGACY_RPC")
        assertThat(bsv["legacyForkOutboundSafety"].asString()).isEqualTo("LEGACY_NODE_SIGNING_BLOCKED")
        for (other in listOf("BITCOIN", "LITECOIN", "DASH", "DOGECOIN")) {
            assertThat(chain(inventory, other)["nativeWithdrawalRoute"].asBoolean()).isTrue()
            assertThat(chain(inventory, other)["legacyForkOutboundSafety"].asString()).isEqualTo("NOT_APPLICABLE")
        }
        for (other in listOf("BITCOIN", "BITCOINSV", "SOLANA")) {
            assertThat(chain(inventory, other).path("bchNativePaymentAdapter").asString()).isEqualTo("NOT_APPLICABLE")
        }
    }

    @Test
    fun `registered token symbols stay paired with their chain without implying its backend routes exist`() {
        authenticateFixture()
        listOf("ETHEREUM" to "ETHX", "ETHEREUM" to "COMMON", "ETHEREUM" to "COMMON",
            "BITCOIN" to "BTCX", "SOLANA" to "SOLX", "UNREGISTERED_FIXTURE" to "COMMON",
            "" to "ORPHAN").forEach { (chain, symbol) ->
            jdbc.update("INSERT INTO token (chain_type,token_symbol) VALUES (?,?)", chain, symbol)
        }
        val inventory = data(get(CAPABILITIES, TOKEN))
        assertThat(chain(inventory, "ETHEREUM")["catalogSymbols"].toList().map { it.asString() })
            .containsExactly("COMMON", "ETHX")
        assertThat(chain(inventory, "BITCOIN")["catalogSymbols"].toList().map { it.asString() }).containsExactly("BTCX")
        assertThat(chain(inventory, "SOLANA")["catalogSymbols"].toList().map { it.asString() }).containsExactly("SOLX")
        assertThat(chain(inventory, "SOLANA")["chainTransactionHashRoute"].asBoolean()).isFalse()
        val unknown = chain(inventory, "UNREGISTERED_FIXTURE")
        assertThat(unknown["catalogSymbols"].toList().map { it.asString() }).containsExactly("COMMON")
        assertThat(unknown["addressCreationRoute"].asBoolean()).isFalse()
        assertThat(unknown["nativeWithdrawalRoute"].asBoolean()).isFalse()
        assertThat(unknown["tokenDepositScan"].asString()).isEqualTo("NONE")
        assertThat(inventory["chains"].toList().flatMap { it["catalogSymbols"].toList().map { symbol -> symbol.asString() } })
            .doesNotContain("ORPHAN")
        // Existing v1 callers retain the deliberately flat independent chain/symbol dimensions.
        val legacy = data(get("/block_chain/v1/get_support_token", TOKEN))
        assertThat(legacy["chain"].toList().map { it.asString() }).contains("SOLANA", "UNREGISTERED_FIXTURE")
        assertThat(legacy["symbol"].toList().map { it.asString() }).contains("ORPHAN", "COMMON")
    }

    @Test
    fun `explicit descriptor selection and global switches are not a live network check`() {
        authenticateFixture()
        val previousUrl = walletProperties.bitcoin.descriptorRpcUrl
        val previousWithdraw = walletProperties.operations.withdrawEnabled
        try {
            walletProperties.bitcoin.descriptorRpcUrl = "http://localhost:1/wallet/fixture-only"
            walletProperties.operations.withdrawEnabled = true
            val response = get(CAPABILITIES, TOKEN)
            val inventory = data(response)
            assertThat(inventory["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
            assertThat(inventory["withdrawalGlobalSwitchOn"].asBoolean()).isTrue()
            assertThat(chain(inventory, "BITCOIN")["descriptorImportSelected"].asBoolean()).isTrue()
            assertThat(chain(inventory, "LITECOIN")["descriptorImportSelected"].asBoolean()).isFalse()
            assertThat(chain(inventory, "BITCOINCASH")["bchNativePaymentAdapter"].asString())
                .isEqualTo("LEGACY_NODE_SIGNING_DISABLED_TYPED_ADAPTER_NOT_INTEGRATED")
            for (fork in listOf("BITCOINCASH", "BITCOINSV")) {
                assertThat(chain(inventory, fork)["nativeWithdrawalRoute"].asBoolean()).isFalse()
                assertThat(chain(inventory, fork)["legacyForkOutboundSafety"].asString()).isEqualTo("LEGACY_NODE_SIGNING_BLOCKED")
            }
            assertThat(response.body()).doesNotContain("localhost:1", "fixture-only")
        } finally {
            walletProperties.bitcoin.descriptorRpcUrl = previousUrl
            walletProperties.operations.withdrawEnabled = previousWithdraw
        }
    }

    @Test
    fun `chain capability inventory remains protected like existing wallet APIs`() {
        authenticateFixture()
        val response = get(CAPABILITIES)
        assertThat(response.body()).doesNotContain("NOT_PERFORMED", "catalogSymbols", "wallet-route-inventory")
    }

    private fun authenticateFixture() {
        jdbc.update("INSERT INTO white (ip) VALUES (?)", "127.0.0.1")
        jdbc.update("INSERT INTO user (name,access_token) VALUES (?,?)", "route-reader", TOKEN)
    }

    private fun data(response: HttpResponse<String>): JsonNode {
        assertThat(response.statusCode()).isEqualTo(200)
        val body = mapper.readTree(response.body())
        assertThat(body.path("code").asInt()).isEqualTo(200)
        assertThat(body.path("data").isObject).isTrue()
        return body["data"]
    }

    private fun chain(data: JsonNode, name: String): JsonNode =
        checkNotNull(data["chains"].singleOrNull { it["chain"].asString() == name })

    private fun get(path: String, token: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        if (token != null) builder.header("access_token", token)
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        private const val CAPABILITIES = "/block_chain/v1/get_chain_capabilities"
        private const val TOKEN = "fixture-capability-reader"
    }
}
