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
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Real admin HTTP and database operations against a synthetic, scheduler-disabled wallet. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:admin_audit;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop", "wallet.scheduler.enabled=false",
        "keystore.enabled=false", "wallet.operations.withdraw-enabled=false"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminAuditHttpTest {
    @Autowired private lateinit var jdbc: JdbcTemplate
    @LocalServerPort private var port = 0
    private val json = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    @BeforeEach
    fun setup() {
        for (table in listOf("wallet_admin_audit_log", "wallet_scheduler_config", "white", "user")) {
            jdbc.update("DELETE FROM $table")
        }
        jdbc.update("INSERT INTO white (ip) VALUES (?)", "127.0.0.1")
        jdbc.update("INSERT INTO user (id,name,access_token) VALUES (19,?,?)", "fixture-audit", "synthetic-audit-token")
    }

    @Test
    fun `each persisted config edit appears exactly once and newest two hundred rows are returned`() {
        assertThat(update("DEFAULT", 1000)["code"].asInt()).isEqualTo(200)
        assertThat(update("DEFAULT", 2000)["code"].asInt()).isEqualTo(200)
        val logs = audit()
        assertThat(logs.size()).isEqualTo(2)
        assertThat(List(logs.size()) { logs[it]["value"].asString() }).containsExactly(
            "false,2000,false,1000,false,1000", "false,1000,false,1000,false,1000"
        )
        assertThat(List(logs.size()) { logs[it]["operator"].asString() }).containsOnly("19")
        assertThat(jdbc.queryForList("SELECT user_agent FROM wallet_admin_audit_log", String::class.java))
            .containsOnly("fixture-agent-" + "a".repeat(241))
        repeat(203) { i ->
            jdbc.update(
                "INSERT INTO wallet_admin_audit_log (action,target_key,after_value,operator,create_time) VALUES (?,?,?,?,TIMESTAMP '2020-01-01 00:00:00')",
                "FIXTURE", "DEFAULT", "row-$i", "fixture"
            )
        }
        val latest = audit()
        assertThat(List(latest.size()) { latest[it]["value"].asString() })
            .containsExactlyElementsOf((202 downTo 3).map { "row-$it" })
    }

    @Test
    fun `failed durable audit rolls back both new and existing config rows`() {
        jdbc.update("INSERT INTO wallet_scheduler_config (chain,deposit_scan_interval_ms) VALUES ('FAIL_EXISTING', 1000)")
        jdbc.execute("ALTER TABLE wallet_admin_audit_log ADD CONSTRAINT fixture_audit_failure CHECK (target_key NOT LIKE 'FAIL%')")
        try {
            assertThat(update("FAIL_EXISTING", 2000)["code"].asInt()).isNotEqualTo(200)
            assertThat(update("FAIL_NEW", 3000)["code"].asInt()).isNotEqualTo(200)
            assertThat(jdbc.queryForObject("SELECT deposit_scan_interval_ms FROM wallet_scheduler_config WHERE chain='FAIL_EXISTING'", Long::class.java))
                .isEqualTo(1000L)
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_scheduler_config WHERE chain='FAIL_NEW'", Long::class.java))
                .isZero()
            assertThat(audit().size()).isZero()
        } finally {
            jdbc.execute("ALTER TABLE wallet_admin_audit_log DROP CONSTRAINT fixture_audit_failure")
        }
    }

    private fun update(chain: String, interval: Long): JsonNode = call("PUT",
        "/admin/config/scheduler?chain=$chain&depositScanEnabled=false&depositScanIntervalMs=$interval&" +
            "sweepEnabled=false&sweepIntervalMs=1000&feeSupplyEnabled=false&feeSupplyIntervalMs=1000")

    private fun audit(): JsonNode = call("GET", "/admin/config/audit-logs").also {
        assertThat(it["code"].asInt()).isEqualTo(200)
    }["data"]

    private fun call(method: String, path: String): JsonNode {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(10)).header("access_token", "synthetic-audit-token")
            .header("User-Agent", "fixture-agent-" + "a".repeat(300))
            .method(method, HttpRequest.BodyPublishers.noBody()).build()
        return json.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body())
    }
}
