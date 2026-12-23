package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.Deposit
import com.wallet.entity.domain.Withdraw
import jakarta.persistence.EntityManagerFactory
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.SessionFactory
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

/** Ensure a real dashboard read returns exact aggregates, without loading historical entities. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:dashboard;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminDashboardHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var emf: EntityManagerFactory
    private val json = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    @BeforeEach
    fun setup() {
        for (table in listOf("address", "deposit", "withdraw", "white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white (ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user (id,name,access_token) VALUES (19,'fixture-dashboard','synthetic-dashboard-token')")
    }

    @Test
    fun `historical dashboard is an exact authenticated aggregate not an entity load`() {
        repeat(100) { jdbc.update("INSERT INTO address (chain_type) VALUES ('FIXTURE')") }
        repeat(120) { jdbc.update("INSERT INTO withdraw (chain_type) VALUES ('FIXTURE')") }
        repeat(600) { deposit("ETHEREUM", "2026-02-09 12:00:00") }
        repeat(150) { deposit("ethereum", "2026-02-09 12:00:00") }
        repeat(50) { deposit("ethereum", "2026-01-09 12:00:00") }
        repeat(2) { deposit("BITCOIN", "2025-12-09 12:00:00") }
        deposit(null, null)
        deposit("UNKNOWN", "2026-01-09 12:00:00")
        deposit("", "2026-02-09 12:00:00")
        deposit("ETHEREUM ", "2026-02-09 12:00:00")
        assertThat(get(null)["code"].asInt()).isNotEqualTo(200)
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        assertThat(stats.isStatisticsEnabled).isTrue()
        stats.clear()
        val d = dashboard()
        assertThat(d["totalAddress"].asLong()).isEqualTo(100L)
        assertThat(d["totalDeposit"].asLong()).isEqualTo(806L)
        assertThat(d["totalWithdraw"].asLong()).isEqualTo(120L)
        assertThat(d["totalTx"].asLong()).isEqualTo(926L)
        assertThat(chart(d["pieChart"])).containsExactlyInAnyOrderEntriesOf(
            mapOf("ETHEREUM" to 600L, "ethereum" to 200L, "BITCOIN" to 2L, "UNKNOWN" to 2L, "" to 1L, "ETHEREUM " to 1L)
        )
        assertThat(chart(d["areaChart"])).containsExactlyInAnyOrderEntriesOf(
            mapOf("2026-2" to 752L, "2026-1" to 51L, "2025-12" to 2L, "unknown" to 1L)
        )
        for (type in listOf(Address::class.java, Deposit::class.java, Withdraw::class.java)) {
            assertThat(stats.getEntityStatistics(type.name).loadCount).describedAs(type.simpleName).isZero()
        }
        // A deterministic chronological series keeps labels aligned and orders Dec before Jan.
        assertThat(List(d["areaChart"]["labels"].size()) { d["areaChart"]["labels"][it].asString() })
            .containsExactly("2025-12", "2026-1", "2026-2", "unknown")
    }

    @Test
    fun `empty history yields zero and empty charts`() {
        val d = dashboard()
        for (key in listOf("totalAddress", "totalDeposit", "totalWithdraw", "totalTx")) {
            assertThat(d[key].asLong()).isZero()
        }
        for (name in listOf("pieChart", "areaChart")) assertThat(chart(d[name])).isEmpty()
    }

    private fun deposit(chain: String?, date: String?) {
        jdbc.update("INSERT INTO deposit (chain_type,created_at) VALUES (?,CAST(? AS TIMESTAMP))", chain, date)
    }

    private fun chart(node: JsonNode): Map<String, Long> {
        val labels = node["labels"]
        val data = node["data"]
        assertThat(labels.size()).isEqualTo(data.size())
        return (0 until labels.size()).associate { labels[it].asString() to data[it].asLong() }.also {
            assertThat(it.size).isEqualTo(labels.size())
        }
    }

    private fun dashboard(): JsonNode = get("synthetic-dashboard-token").also {
        assertThat(it["code"].asInt()).isEqualTo(200)
    }["data"]

    private fun get(token: String?): JsonNode {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/admin/get_dashboard"))
            .timeout(Duration.ofSeconds(10))
        if (token != null) req.header("access_token", token)
        return json.readTree(http.send(req.build(), HttpResponse.BodyHandlers.ofString()).body())
    }
}
