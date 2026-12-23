package com.wallet.test

import com.wallet.WebApiApplication
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/** Only synthetic, non-resolving configuration strings; nodes and keys are disabled. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:config_redaction;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop", "wallet.scheduler.enabled=false",
        "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.deposit-delivery.consumer-id=17"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminConfigRedactionHttpTest {
    @Autowired private lateinit var jdbc: JdbcTemplate
    @LocalServerPort private var port = 0
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val json = JsonMapper.builder().build()

    @BeforeEach
    fun fixtures() {
        for (table in listOf("wallet_admin_audit_log", "wallet_rpc_config", "wallet_security_config", "white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white (ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user (id,name,access_token) VALUES (17,'fixture-reader','fixture-reader-token'),(19,'fixture-admin','fixture-admin-token')")
        jdbc.update("INSERT INTO wallet_rpc_config (chain,rpc_url,rpc_username,rpc_password,rpc_api_key) VALUES (?,?,?,?,?)",
            "RPC_FIXTURE", ORIGINAL, "fixture-display-user", "synthetic-password-value", "synthetic-api-key")
        jdbc.update("INSERT INTO wallet_admin_audit_log (action,target_key,after_value,operator) VALUES ('UPDATE_RPC_CONFIG','RPC_FIXTURE',?,'19')", ORIGINAL)
        jdbc.update("DELETE FROM config WHERE config_key IN ('ETH_RPC_URL','DEPOSIT_POST_NOTIFY_SALT','FIXTURE_UNKNOWN_CONFIG','ETH_SCAN_BACK')")
        jdbc.update("INSERT INTO config (config_key,config_value,description) VALUES ('ETH_RPC_URL',?,'fixture legacy RPC')", ORIGINAL)
        jdbc.update("INSERT INTO config (config_key,config_value) VALUES ('DEPOSIT_POST_NOTIFY_SALT','synthetic-salt-value'),('FIXTURE_UNKNOWN_CONFIG','opaque-fixture-value'),('ETH_SCAN_BACK','24')")
    }

    @Test
    fun `typed RPC metadata never displays any configured credential or endpoint component`() {
        val list = get("/admin/config/rpc").get("data")
        assertThat(list["RPC_FIXTURE"].asString()).isEqualTo(MASK)
        val detail = get("/admin/config/rpc/RPC_FIXTURE")["data"]
        for (field in listOf("rpcUrl", "rpcUsername", "rpcPassword", "rpcApiKey")) {
            assertThat(detail[field].asString()).describedAs(field).isEqualTo(MASK)
        }
        val absent = get("/admin/config/rpc/ABSENT_FIXTURE")["data"]
        for (field in listOf("rpcUrl","rpcUsername","rpcPassword","rpcApiKey")) {
            assertThat(absent[field].asString()).isEmpty()
        }
    }

    @Test
    fun `old RPC audit is hidden and new audit persists only a marker without changing config value`() {
        val old = get("/admin/config/audit-logs")["data"]
        assertThat(old[0]["value"].asString()).isEqualTo(MASK)
        val update = call("PUT", "/admin/config/rpc", mapOf("chain" to "RPC_FIXTURE", "rpcUrl" to REPLACEMENT))
        assertThat(update["code"].asInt()).isEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT rpc_url FROM wallet_rpc_config WHERE chain='RPC_FIXTURE'", String::class.java)).isEqualTo(REPLACEMENT)
        assertThat(jdbc.queryForObject("SELECT after_value FROM wallet_admin_audit_log ORDER BY id DESC LIMIT 1", String::class.java)).isEqualTo(MASK)
        assertThat(jdbc.queryForObject("SELECT after_value FROM wallet_admin_audit_log ORDER BY id ASC LIMIT 1", String::class.java)).isEqualTo(ORIGINAL)
        val newest = get("/admin/config/audit-logs")["data"]
        assertThat(List(newest.size()) { newest[it]["value"].asString() }).containsExactly(MASK, MASK)
        val marker = call("PUT", "/admin/config/rpc", mapOf("chain" to "RPC_FIXTURE","rpcUrl" to MASK))
        assertThat(marker["code"].asInt()).isNotEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT rpc_url FROM wallet_rpc_config WHERE chain='RPC_FIXTURE'", String::class.java)).isEqualTo(REPLACEMENT)
    }

    @Test
    fun `legacy configuration display hides known and unknown confidential values while showing public settings`() {
        for (key in listOf("ETH_RPC_URL","DEPOSIT_POST_NOTIFY_SALT","FIXTURE_UNKNOWN_CONFIG")) {
            assertThat(legacy(key)["configValue"].asString()).describedAs(key).isEqualTo(MASK)
        }
        assertThat(legacy("ETH_SCAN_BACK")["configValue"].asString()).isEqualTo("24")
    }

    @Test
    fun `legacy editor retains masked values on metadata save and cannot rename into readable fields`() {
        val id = jdbc.queryForObject("SELECT id FROM config WHERE config_key='ETH_RPC_URL'", Long::class.java).toString()
        val edit = call("POST","/admin/edit_config",mapOf("id" to id,"configKey" to "ETH_RPC_URL","configValue" to MASK,"description" to "fixture metadata edit"))
        assertThat(edit["code"].asInt()).isEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT config_value FROM config WHERE id=?",String::class.java,id)).isEqualTo(ORIGINAL)
        assertThat(jdbc.queryForObject("SELECT description FROM config WHERE id=?",String::class.java,id)).isEqualTo("fixture metadata edit")
        val rename = call("POST","/admin/edit_config",mapOf("id" to id,"configKey" to "ETH_SCAN_BACK","configValue" to MASK))
        assertThat(rename["code"].asInt()).isNotEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT config_key FROM config WHERE id=?",String::class.java,id)).isEqualTo("ETH_RPC_URL")
        val replacement = call("POST","/admin/edit_config",mapOf("id" to id,"configValue" to REPLACEMENT))
        assertThat(replacement["code"].asInt()).isEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT config_value FROM config WHERE id=?",String::class.java,id)).isEqualTo(REPLACEMENT)
        assertThat(legacy("ETH_RPC_URL")["configValue"].asString()).isEqualTo(MASK)
    }

    @Test
    fun `existing RPC update policy also blocks legacy runtime URL edits and deletion`() {
        jdbc.update("INSERT INTO wallet_security_config (allow_update_rpc_by_admin) VALUES (false)")
        val id = jdbc.queryForObject("SELECT id FROM config WHERE config_key='ETH_RPC_URL'", Long::class.java).toString()
        val typed = call("PUT", "/admin/config/rpc", mapOf("chain" to "RPC_FIXTURE","rpcUrl" to REPLACEMENT))
        val legacy = call("POST", "/admin/edit_config", mapOf("id" to id,"configValue" to REPLACEMENT))
        val deleted = call("POST", "/admin/del_config", mapOf("id" to id))
        assertThat(listOf(typed["code"].asInt(), legacy["code"].asInt(), deleted["code"].asInt()))
            .containsExactly(501, 501, 501)
        assertThat(jdbc.queryForObject("SELECT config_value FROM config WHERE id=?",String::class.java,id)).isEqualTo(ORIGINAL)
        val note = call("POST","/admin/edit_config",mapOf("id" to id,"configValue" to MASK,"description" to "fixture harmless metadata"))
        assertThat(note["code"].asInt()).isEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT config_value FROM config WHERE id=?",String::class.java,id)).isEqualTo(ORIGINAL)
    }

    @Test
    fun `config redaction does not make private reads or writes public`() {
        for (route in listOf("/admin/config/rpc","/admin/config/rpc/RPC_FIXTURE","/admin/config/audit-logs","/admin/get_sys_config_list")) {
            assertThat(request("GET", route).headers().firstValue("Cache-Control")).hasValue("no-store")
            assertThat(json.readTree(request("GET", route, token = null).body())["code"].asInt()).isNotEqualTo(200)
            val denied = request("GET", route, token = "fixture-reader-token")
            assertThat(denied.statusCode()).isEqualTo(403)
            assertThat(denied.body()).isEmpty()
        }
        val deniedPut = request("PUT","/admin/config/rpc",mapOf("chain" to "RPC_FIXTURE","rpcUrl" to REPLACEMENT),"fixture-reader-token")
        assertThat(deniedPut.statusCode()).isEqualTo(403)
        assertThat(jdbc.queryForObject("SELECT rpc_url FROM wallet_rpc_config WHERE chain='RPC_FIXTURE'",String::class.java)).isEqualTo(ORIGINAL)
    }

    private fun legacy(key: String): JsonNode {
        val items = get("/admin/get_sys_config_list")["data"]
        return (0 until items.size()).map { items[it] }.single { it["configKey"].asString() == key }
    }

    private fun get(route: String): JsonNode = call("GET", route).also { assertThat(it["code"].asInt()).isEqualTo(200) }

    private fun call(method: String, route: String, params: Map<String,String> = emptyMap()): JsonNode =
        json.readTree(request(method,route,params).body())

    private fun request(method: String, route: String, params: Map<String,String> = emptyMap(), token: String? = "fixture-admin-token"): HttpResponse<String> {
        val suffix = if (params.isEmpty()) "" else params.entries.joinToString("&", prefix="?") {
            "${it.key}=${URLEncoder.encode(it.value, StandardCharsets.UTF_8)}"
        }
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$route$suffix"))
            .timeout(Duration.ofSeconds(10)).method(method,HttpRequest.BodyPublishers.noBody())
        if (token != null) req.header("access_token",token)
        return http.send(req.build(),HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        private const val MASK = "****"
        private const val ORIGINAL = "https://fixture-userinfo:fixture-not-a-secret@rpc.invalid/fixture-opaque-path?key=fixture-query"
        private const val REPLACEMENT = "https://fixture-other.invalid/fixture-opaque-replacement"
    }
}
