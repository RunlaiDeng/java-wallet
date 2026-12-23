package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.entity.domain.Deposit
import jakarta.persistence.EntityManagerFactory
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.SessionFactory
import org.hibernate.resource.jdbc.spi.StatementInspector
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.sql.Timestamp
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Real authenticated HTTP + database entrypoint. No RPC, wallet or delivery operation. */
@SpringBootTest(
    classes = [WebApiApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:admindeposits;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.wallet.test.AdminDepositHistoryStatementInspector",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.deposit-delivery.consumer-id=17"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminDepositHistoryHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var emf: EntityManagerFactory
    private val json = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val token = "synthetic-admin-deposit-history"
    private val baseId = 9_007_199_254_740_990L
    private val count = 640
    private val endpoint = "/admin/get_transaction_page"

    @BeforeEach
    fun setup() {
        for (table in listOf("deposit", "white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.execute("ALTER TABLE deposit ALTER COLUMN amount DECIMAL(64,18)")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'admin-deposit-fixture',?), (17,'fixture-reader','synthetic-history-reader')", token)
        jdbc.batchUpdate("INSERT INTO deposit(id,hash,address,chain_type,token_symbol,amount,created_at,is_upload) VALUES (?,?,?,?,?,?,?,0)",
            (1..count).map { i ->
                arrayOf<Any?>(baseId+i,
                    when (i) { count -> "needle%_Literal"; count-1 -> "needlexYLiteral"; else -> "history-$i" },
                    if (i==count) "<b>literal</b>" else "recipient-$i",
                    if (i%2==0) "CHAIN_ALPHA" else "CHAIN_BETA", if (i%3==0) "FIXTURE" else null,
                    if (i==count) BigDecimal("42.250000000000000001") else BigDecimal("1.25"),
                    Timestamp.valueOf(if (i==1) "2026-01-01 00:00:00" else "2026-02-01 00:00:00"))
            })
    }

    @Test
    fun `legacy array remains full size and shows historical database materialization risk`() {
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        stats.clear()
        AdminDepositHistoryStatementInspector.sql.clear()
        val response = read("/admin/get_transaction_list")
        assertThat(response["code"].asInt()).isEqualTo(200)
        assertThat(response["data"].size()).isEqualTo(count)
        assertThat(stats.getEntityStatistics(Deposit::class.java.name).loadCount).isEqualTo(count.toLong())
        assertThat(depositSelects()).isNotEmpty().allMatch { "fetch first" !in it && "limit" !in it }
    }

    @Test
    fun `bounded authenticated pages preserve precision and load only the requested historical rows`() {
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        stats.clear()
        AdminDepositHistoryStatementInspector.sql.clear()
        val response = request("$endpoint?page=0&size=25", token)
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
        val first = page(read(response))
        assertThat(first["total"].asLong()).isEqualTo(count.toLong())
        val firstRows = rows(first["rows"])
        assertThat(firstRows).hasSize(25)
        assertThat(firstRows[0]["id"].isString).isTrue()
        assertThat(firstRows[0]["id"].asString()).isEqualTo((baseId+count).toString())
        assertThat(firstRows[0]["amount"].asString()).isEqualTo("42.250000000000000001")
        assertThat(firstRows.map { it["id"].asString() }).containsExactlyElementsOf((count downTo count-24).map { (baseId+it).toString() })
        assertThat(stats.getEntityStatistics(Deposit::class.java.name).loadCount).isLessThanOrEqualTo(25)
        // Inspect the actual executed SQL, not merely the API response length.
        // Hibernate's read-only path may materialize no tracked entities.
        assertThat(depositSelects()).anyMatch { "fetch first" in it || "limit" in it }
        assertThat(depositSelects()).anyMatch { "count(" in it }
        val second = page(read("$endpoint?page=1&size=25"))
        assertThat(rows(second["rows"]).map { it["id"].asString() }).containsExactlyElementsOf((count-25 downTo count-49).map { (baseId+it).toString() })
        assertThat(page(read("$endpoint?page=25&size=25"))["rows"].size()).isEqualTo(15)
        val empty = page(read("$endpoint?page=26&size=25"))
        assertThat(empty["rows"].size()).isZero()
        assertThat(empty["total"].asLong()).isEqualTo(count.toLong())
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deposit WHERE is_upload=0", Long::class.java)).isEqualTo(count.toLong())
    }

    @Test
    fun `server search is literal over the whole history and sorting is deterministic on tied dates and fields`() {
        val literal = page(read("$endpoint?page=0&size=10&search=${encode("NEEDLE%_")}"))
        assertThat(literal["total"].asLong()).isEqualTo(1)
        assertThat(literal["rows"][0]["hash"].asString()).isEqualTo("needle%_Literal")
        val old = page(read("$endpoint?page=0&size=10&search=2026-01-01"))
        assertThat(old["total"].asLong()).isEqualTo(1)
        assertThat(old["rows"][0]["hash"].asString()).isEqualTo("history-1")
        val exact = page(read("$endpoint?page=0&size=10&search=${baseId+count}"))
        assertThat(exact["total"].asLong()).isEqualTo(1)
        val amount = page(read("$endpoint?page=0&size=10&search=42.250000000000000001"))
        assertThat(amount["total"].asLong()).isEqualTo(1)
        for (sort in listOf("createdAt", "chainType", "tokenSymbol")) {
            val ids = (0..2).flatMap { index ->
                rows(page(read("$endpoint?page=$index&size=10&sort=$sort&order=asc"))["rows"]).map { it["id"].asString() }
            }
            assertThat(ids).doesNotHaveDuplicates()
            if (sort=="createdAt") {
                assertThat(ids.first()).isEqualTo((baseId+1).toString())
                assertThat(ids.drop(1)).containsExactlyElementsOf((count downTo count-28).map { (baseId+it).toString() })
            }
            if (sort=="chainType") assertThat(ids).containsExactlyElementsOf((count downTo count-58 step 2).map { (baseId+it).toString() })
        }
    }

    @Test
    fun `invalid pages and fields fail before reading deposits and permissions remain exact`() {
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        stats.clear()
        for (query in listOf("page=-1&size=10", "page=0&size=0", "page=0&size=101", "page=2147483647&size=100",
            "page=0&size=10&sort=walletCode", "page=0&size=10&order=wrong", "page=0&size=10&search=${"x".repeat(129)}")) {
            assertThat(read("$endpoint?$query")["code"].asInt()).describedAs(query).isEqualTo(501)
        }
        assertThat(read(request("$endpoint?page=0&size=10", null))["code"].asInt()).isNotEqualTo(200)
        assertThat(request("$endpoint?page=0&size=10", "synthetic-history-reader").statusCode()).isEqualTo(403)
        jdbc.update("DELETE FROM white")
        assertThat(read("$endpoint?page=0&size=10")["code"].asInt()).isEqualTo(503)
        assertThat(stats.getEntityStatistics(Deposit::class.java.name).loadCount).isZero()
    }

    private fun depositSelects(): List<String> = AdminDepositHistoryStatementInspector.sql
        .map { it.lowercase() }.filter { "select" in it && "from deposit" in it }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
    private fun rows(node: JsonNode): List<JsonNode> = List(node.size()) { node[it] }
    private fun page(node: JsonNode): JsonNode = node.also { assertThat(it["code"].asInt()).isEqualTo(200) }["data"]
    private fun read(path: String): JsonNode = read(request(path, token))
    private fun read(response: HttpResponse<String>): JsonNode = json.readTree(response.body())
    private fun request(path: String, bearer: String?): HttpResponse<String> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
        if (bearer != null) req.header("access_token", bearer)
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString())
    }
}

/** Test-only Hibernate inspector: proves the database receives bounded SQL. */
class AdminDepositHistoryStatementInspector : StatementInspector {
    companion object { val sql = CopyOnWriteArrayList<String>() }
    override fun inspect(statement: String): String = statement.also { sql.add(it) }
}
