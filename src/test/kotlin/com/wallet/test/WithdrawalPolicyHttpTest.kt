package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.biz.domain.dict.ErrorCode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper

/** Exercises real authenticated v1 HTTP and DB policy writes, without wallet addresses, RPC or keys. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:withdraw_guard_test;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false",
        "keystore.enabled=false",
        "wallet.operations.withdraw-enabled=true",
        "wallet.operations.withdraw-policy-admin-user-ids=19"
    ]
)
class WithdrawalPolicyHttpTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var jdbc: JdbcTemplate

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = JsonMapper.builder().build()

    @BeforeEach
    fun fixtures() {
        for (table in listOf("wallet_withdraw_config", "wallet_chain_config", "wallet_admin_audit_log", "white", "user")) {
            jdbc.update("DELETE FROM $table")
        }
        jdbc.update("INSERT INTO white (ip) VALUES (?)", "127.0.0.1")
        jdbc.update("INSERT INTO user (id, name, access_token) VALUES (?, ?, ?)", 19, "fixture-admin", "fixture-cap-admin")
        jdbc.update("INSERT INTO user (id, name, access_token) VALUES (?, ?, ?)", 20, "fixture-operator", "fixture-cap-sender")
    }

    @Test
    fun `missing policy keeps legacy no-wallet rejection but explicit disabled chain blocks`() {
        assertThat(send("ETHEREUM")).isEqualTo(ErrorCode.SEND_ADDRESS_NOT_FOUND.code)
        jdbc.update("INSERT INTO wallet_chain_config (chain, enabled, withdraw_enabled) VALUES (?, ?, ?)", "ETHEREUM", true, false)
        assertBlocked(send("ETHEREUM"))
    }

    @Test
    fun `both unsafe fork withdrawals are blocked even when global and persisted policies allow them`() {
        val initial=jdbc.queryForObject("SELECT COUNT(*) FROM withdraw",Long::class.java)
        for(chain in listOf("BITCOINCASH","BITCOINSV")) {
            // No policy must not be an implicit opt-in.
            assertBlocked(send(chain))
            jdbc.update("INSERT INTO wallet_chain_config (chain, enabled, withdraw_enabled) VALUES (?, ?, ?)",chain,true,true)
            configure(chain=chain)
            assertBlocked(send(chain))
            assertBlocked(send(chain,token="FIXTURE"))
            assertBlocked(call("POST","/wallet/v1/send?chain=$chain&amount=1&to=fixture-destination"))
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw",Long::class.java)).isEqualTo(initial)
        // Other existing native routes still reach the safe no-wallet rejection.
        for(chain in listOf("BITCOIN","LITECOIN","DASH","DOGECOIN"))
            assertThat(send(chain)).isEqualTo(ErrorCode.SEND_ADDRESS_NOT_FOUND.code)
    }

    @Test
    fun `explicit disabled withdrawal policy hard blocks before wallet selection`() {
        configure(enabled = false)
        assertBlocked(send("ETHEREUM"))
    }

    @Test
    fun `manual review and strict native caps are fail closed with exact decimals`() {
        configure(review = true)
        assertBlocked(send("ETHEREUM"))
        assertThat(call("PUT", "$CONFIG?chain=ETHEREUM&withdrawEnabled=true&manualReviewEnabled=false&maxAutoWithdrawAmount=1.000000000000000001&dailyWithdrawLimit=0", admin = true))
            .isEqualTo(200)
        assertThat(send("ETHEREUM", "1.000000000000000001")).isEqualTo(ErrorCode.SEND_ADDRESS_NOT_FOUND.code)
        assertBlocked(send("ETHEREUM", "1.000000000000000002"))
        assertBlocked(send("ETHEREUM", "0.1", "FIXTURE"))
        assertBlocked(send("ETHEREUM", "0.1", data = "0x12"))
        assertThat(send("ETHEREUM", "0.1", data = "0x")).isEqualTo(ErrorCode.SEND_ADDRESS_NOT_FOUND.code)
    }

    @Test
    fun `positive daily cap blocks each legacy chain even for a smaller request`() {
        for (chain in listOf("ETHEREUM", "TRON", "BITCOIN", "BITCOINCASH", "BITCOINSV", "DASH", "LITECOIN", "DOGECOIN")) {
            configure(chain = chain, daily = "10")
            assertBlocked(send(chain, "1"))
        }
    }

    @Test
    fun `invalid policy persisted previously never becomes unlimited`() {
        configure(max = "invalid")
        assertBlocked(send("ETHEREUM"))
        jdbc.update("UPDATE wallet_withdraw_config SET max_auto_withdraw_amount=?, daily_withdraw_limit=? WHERE chain=?", "0", null, "ETHEREUM")
        assertBlocked(send("ETHEREUM"))
    }

    @Test
    fun `policy writes require configured authenticated admin and audit that actor`() {
        configure(review = true)
        val update = "$CONFIG?chain=ETHEREUM&withdrawEnabled=true&manualReviewEnabled=false&maxAutoWithdrawAmount=0&dailyWithdrawLimit=0"
        assertThat(call("PUT", update)).isEqualTo(ErrorCode.WITHDRAW_POLICY_ADMIN_REQUIRED.code)
        assertBlocked(send("ETHEREUM"))
        val chainUpdate = "/admin/config/chains?chain=BITCOIN&enabled=true&depositScanEnabled=true&withdrawEnabled=true&confirmations=6&startBlock=0&currentBlock=0&scanBatchSize=25&scanIntervalMs=2500"
        assertThat(call("PUT", chainUpdate)).isEqualTo(ErrorCode.WITHDRAW_POLICY_ADMIN_REQUIRED.code)
        assertThat(call("PUT", update.replace("dailyWithdrawLimit=0", "dailyWithdrawLimit=-1"), admin = true))
            .isEqualTo(ErrorCode.ERROR_PARAM.code)
        assertBlocked(send("ETHEREUM"))
        assertThat(call("PUT", update, admin = true)).isEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT operator FROM wallet_admin_audit_log WHERE action='UPDATE_WITHDRAW_CONFIG'", String::class.java))
            .isEqualTo("19")
    }

    @Test
    fun `receipt route is authenticated and default off without needing its optional schema`() {
        fun request(token: String?, key: String): HttpResponse<String> {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/wallet/v1/observe_send_receipt"))
                .timeout(Duration.ofSeconds(15)).header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.noBody())
            if (token != null) request.header("access_token", token)
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }
        val unauthorized = request(null, "fixture-key")
        assertThat(json.readTree(unauthorized.body())["code"].asInt()).isEqualTo(-100)
        val disabled = request("fixture-cap-sender", "fixture-key")
        assertThat(disabled.headers().firstValue("Cache-Control")).contains("no-store")
        assertThat(json.readTree(disabled.body())["msg"].asString()).contains("not enabled")
        val multiple = request("fixture-cap-sender", "first,second")
        assertThat(json.readTree(multiple.body())["msg"].asString()).contains("Exactly one")
    }

    private fun configure(
        chain: String = "ETHEREUM", max: String = "0", daily: String = "0",
        review: Boolean = false, enabled: Boolean = true
    ) {
        jdbc.update(
            "INSERT INTO wallet_withdraw_config (chain, withdraw_enabled, manual_review_enabled, max_auto_withdraw_amount, daily_withdraw_limit) VALUES (?, ?, ?, ?, ?)",
            chain, enabled, review, max, daily
        )
    }

    private fun send(chain: String, amount: String = "1", token: String? = null, data: String? = null): Int {
        // A nonexistent, synthetic from address cannot reach signing even if a policy permits it.
        val path = "/wallet/v1/send?chain=$chain&amount=$amount&from=fixture-missing&to=fixture-destination"
        return call("POST", path + (token?.let { "&symbol=$it" } ?: "") + (data?.let { "&data=$it" } ?: ""))
    }

    private fun assertBlocked(code: Int) {
        assertThat(code).isEqualTo(ErrorCode.WITHDRAW_POLICY_BLOCKED.code)
    }

    private fun call(method: String, path: String, admin: Boolean = false): Int {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(15))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .header("access_token", if (admin) "fixture-cap-admin" else "fixture-cap-sender")
            .header("X-Admin-User", "fixture-untrusted-display-name")
            .build()
        return json.readTree(client.send(request, HttpResponse.BodyHandlers.ofString()).body()).get("code").asInt()
    }

    companion object {
        private const val CONFIG = "/admin/config/withdraw"
    }
}
