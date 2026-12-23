package com.wallet.test

import com.wallet.WebApiApplication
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

/** Actual authenticated read-only history; never performs a chain or wallet operation. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:history;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.deposit-delivery.consumer-id=17"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TransactionHistoryHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var emf: EntityManagerFactory
    private val json = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val operator = "synthetic-history-operator"

    @BeforeEach
    fun setup() {
        for (table in listOf("deposit", "withdraw", "white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white (ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user (id,name,access_token) VALUES (18,'history-operator',?), (17,'history-reader','synthetic-history-reader')", operator)
        // The highest ID is deliberately older; the other four have exactly
        // the same timestamp. Neither insertion order nor time alone suffices.
        for (i in listOf(2, 5, 1, 4, 3)) {
            val time = if (i == 5) "2026-01-01 00:00:00" else "2026-02-01 00:00:00"
            jdbc.update("INSERT INTO deposit (id,hash,chain_type,address,created_at,is_upload,amount) VALUES (?,?,'HISTORY_FIXTURE','recipient',CAST(? AS TIMESTAMP),0,1.25)", i.toLong(), "deposit-$i", time)
            for (kind in listOf(100, 200, 300)) {
                jdbc.update("INSERT INTO withdraw (id,hash,chain_type,from_address,to_address,created_at,withdraw_type,amount) VALUES (?,?,'HISTORY_FIXTURE','sender','recipient',CAST(? AS TIMESTAMP),?,1.25)", kind.toLong() + i, "withdraw-$kind-$i", time, kind)
            }
        }
    }

    @Test
    fun `all four types are labeled and filtered according to the API contract`() {
        for ((type, prefix) in listOf(100 to "deposit", 200 to "withdraw-100", 300 to "withdraw-200", 400 to "withdraw-300")) {
            val data = page(type, 0, 10)
            assertThat(data["totalElements"].asLong()).isEqualTo(5)
            val content = rows(data["content"])
            assertThat(content.map { it["type"].asInt() }).containsOnly(type)
            assertThat(content.map { it["hash"].asString() }).containsExactlyInAnyOrder("$prefix-4", "$prefix-3", "$prefix-2", "$prefix-1", "$prefix-5")
            assertThat(content.map { it["chainType"].asString() }).containsOnly("HISTORY_FIXTURE")
            assertThat(content.map { it["to"].asString() }).containsOnly("recipient")
            assertThat(content.map { it["amount"].asDouble() }).containsOnly(1.25)
        }
    }

    @Test
    fun `stable pages with tied timestamps exhaust each category once`() {
        for ((type, prefix) in listOf(100 to "deposit", 200 to "withdraw-100", 300 to "withdraw-200", 400 to "withdraw-300")) {
            val hashes = (0..2).flatMap { index ->
                val data = page(type, index, 2)
                assertThat(data["totalElements"].asLong()).isEqualTo(5)
                assertThat(data["totalPages"].asInt()).isEqualTo(3)
                rows(data["content"]).map { it["hash"].asString() }
            }
            assertThat(hashes).containsExactly("$prefix-4", "$prefix-3", "$prefix-2", "$prefix-1", "$prefix-5")
            assertThat(page(type, 3, 2)["content"].size()).isZero()
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deposit WHERE is_upload=0", Long::class.java)).isEqualTo(5)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw", Long::class.java)).isEqualTo(15)
    }

    @Test
    fun `invalid pagination fails before loading transaction rows and never silently truncates`() {
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        stats.clear()
        for (type in listOf(100, 200, 300, 400)) {
            for ((index, size) in listOf(0 to 251, 0 to Int.MAX_VALUE, -1 to 10, 0 to 0, 0 to -1, Int.MAX_VALUE to 250)) {
                assertThat(get(type, index, size)["code"].asInt()).describedAs("type=$type page=$index size=$size").isEqualTo(501)
            }
        }
        for (entity in listOf(Deposit::class.java, Withdraw::class.java)) {
            assertThat(stats.getEntityStatistics(entity.name).loadCount).isZero()
        }
        assertThat(page(100, 0, 250)["content"].size()).isEqualTo(5)
        assertThat(page(100, 0, 1)["content"].size()).isEqualTo(1)
        assertThat(get(999, 0, 10)["code"].asInt()).isEqualTo(501)
    }

    @Test
    fun `auth and explicit deposit reader separation still hold`() {
        val anonymous = request(100, 0, 2, null)
        assertThat(json.readTree(anonymous.body())["code"].asInt()).isNotEqualTo(200)
        assertThat(request(100, 0, 2, "synthetic-history-reader").statusCode()).isEqualTo(403)
    }

    private fun rows(content: JsonNode): List<JsonNode> = List(content.size()) { index -> content[index] }

    private fun page(type: Int, index: Int, size: Int): JsonNode = get(type, index, size).also {
        assertThat(it["code"].asInt()).isEqualTo(200)
    }["data"]

    private fun get(type: Int, index: Int, size: Int): JsonNode = json.readTree(request(type, index, size, operator).body())

    private fun request(type: Int, index: Int, size: Int, token: String?): HttpResponse<String> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/wallet/v1/get_transaction?type=$type&page=$index&size=$size"))
            .timeout(Duration.ofSeconds(10))
        if (token != null) req.header("access_token", token)
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString())
    }
}
