package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.entity.domain.Address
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
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.sql.Timestamp
import java.time.Duration

/** Real authenticated HTTP against synthetic stored records; no wallet, RPC or payment calls. */
@SpringBootTest(
    classes = [WebApiApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:adminaddrwithdraw;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.wallet.test.AdminDepositHistoryStatementInspector",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false", "wallet.deposit-delivery.consumer-id=17"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminAddressWithdrawHistoryHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var emf: EntityManagerFactory
    private val json = JsonMapper.builder().build()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val token = "synthetic-admin-addr-withdraw"
    private val base = 9_007_199_254_740_990L
    private val count = 480
    private val addresses = "/admin/get_addr_page"
    private val withdrawals = "/admin/get_withdraw_page"

    @BeforeEach
    fun setup() {
        for (table in listOf("address", "withdraw", "white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.execute("ALTER TABLE withdraw ALTER COLUMN amount DECIMAL(64,18)")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'admin-fixture',?), (17,'fixture-reader','synthetic-limited-reader')", token)
        jdbc.batchUpdate("INSERT INTO address(id,address,chain_type,wallet_code,auto_collect,memo,created_at) VALUES (?,?,?,?,?,?,?)",
            (1..count).map { i -> arrayOf<Any?>(base+i, when(i) { count -> "needle%_Literal"; count-1 -> "needlexYLiteral"; else -> "address-$i" },
                if (i%2==0) "CHAIN_ALPHA" else "CHAIN_BETA", if (i==count) "<b>reference</b>" else "reference-$i",
                i%2, "undisplayed-memo", date(i)) })
        jdbc.batchUpdate("INSERT INTO withdraw(id,hash,from_address,to_address,chain_type,token_symbol,amount,withdraw_type,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
            (1..count).map { i -> arrayOf<Any?>(base+i, when(i) { count -> "needle%_Literal"; count-1 -> "needlexYLiteral"; else -> "history-$i" },
                "sender-$i", if (i==count) "<b>literal</b>" else "recipient-$i", if(i%2==0) "CHAIN_ALPHA" else "CHAIN_BETA",
                "FIXTURE", when(i) { count -> BigDecimal("42.250000000000000001"); count-1 -> BigDecimal("2"); else -> BigDecimal("10") },
                100+(i%3)*100, date(i)) })
    }

    @Test
    fun `legacy complete arrays still materialize the full stored histories`() {
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        for ((table, clazz, endpoint) in listOf(Triple("address", Address::class.java, "/admin/get_addr_list"),
            Triple("withdraw", Withdraw::class.java, "/admin/get_withdraw_list"))) {
            stats.clear()
            AdminDepositHistoryStatementInspector.sql.clear()
            val response = read(endpoint)
            assertThat(response["code"].asInt()).isEqualTo(200)
            assertThat(response["data"].size()).isEqualTo(count)
            assertThat(stats.getEntityStatistics(clazz.name).loadCount).isEqualTo(count.toLong())
            assertThat(selects(table)).isNotEmpty().allMatch { "fetch first" !in it && "limit" !in it }
        }
    }

    @Test
    fun `new pages are database bounded with exact identifiers and amounts`() {
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        for ((table, clazz, endpoint) in listOf(Triple("address", Address::class.java, addresses), Triple("withdraw", Withdraw::class.java, withdrawals))) {
            stats.clear()
            AdminDepositHistoryStatementInspector.sql.clear()
            val response = request("$endpoint?page=0&size=25", token)
            assertThat(response.statusCode()).isEqualTo(200)
            assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
            val first = page(json.readTree(response.body()))
            assertThat(first["total"].asLong()).isEqualTo(count.toLong())
            val list = rows(first["rows"])
            assertThat(list).hasSize(25)
            assertThat(list[0]["id"].isString).isTrue()
            assertThat(list[0]["id"].asString()).isEqualTo((base+count).toString())
            if (table=="address") {
                assertThat(list[0]["walletCode"].asString()).isEqualTo("<b>reference</b>")
                assertThat(list[0]["autoCollect"].asInt()).isZero()
                assertThat(list[0].has("memo")).isFalse()
            } else {
                assertThat(list[0]["amount"].asString()).isEqualTo("42.250000000000000001")
                assertThat(list[0]["withdrawType"].asInt()).isEqualTo(100)
            }
            assertThat(stats.getEntityStatistics(clazz.name).loadCount).isLessThanOrEqualTo(25)
            assertThat(selects(table)).anyMatch { "fetch first" in it || "limit" in it }
            assertThat(selects(table)).anyMatch { "count(" in it }
            assertThat(ids(first)).containsExactlyElementsOf((count downTo count-24).map { (base+it).toString() })
            assertThat(ids(page(read("$endpoint?page=1&size=25")))).containsExactlyElementsOf((count-25 downTo count-49).map { (base+it).toString() })
            assertThat(page(read("$endpoint?page=19&size=25"))["rows"].size()).isEqualTo(5)
            val empty = page(read("$endpoint?page=20&size=25"))
            assertThat(empty["rows"].size()).isZero()
            assertThat(empty["total"].asLong()).isEqualTo(count.toLong())
        }
        assertUnchanged()
    }

    @Test
    fun `global literal search and sorting across tied rows are reliable`() {
        for (endpoint in listOf(addresses, withdrawals)) {
            val literal = page(read("$endpoint?size=10&search=${encode("NEEDLE%_")}"))
            assertThat(ids(literal)).containsExactly((base+count).toString())
            val date = page(read("$endpoint?size=10&search=2026-01-01"))
            assertThat(ids(date)).containsExactly((base+1).toString())
            val tie = (0..2).flatMap { p -> ids(page(read("$endpoint?page=$p&size=10&sort=createdAt&order=asc"))) }
            assertThat(tie).containsExactlyElementsOf(listOf((base+1).toString())+(count downTo count-28).map {(base+it).toString()})
            val exact = page(read("$endpoint?size=10&search=${base+count}"))
            assertThat(ids(exact)).containsExactly((base+count).toString())
        }
        assertThat(ids(page(read("$addresses?search=reference-339")))).containsExactly((base+339).toString())
        assertThat(page(read("$addresses?search=${encode("自动归集")}"))["total"].asLong()).isEqualTo(240L)
        assertThat(page(read("$addresses?search=${encode("不自动归集")}"))["total"].asLong()).isEqualTo(240L)
        assertThat(ids(page(read("$withdrawals?search=recipient-339")))).containsExactly((base+339).toString())
        assertThat(ids(page(read("$withdrawals?search=42.250000000000000001")))).containsExactly((base+count).toString())
        assertThat(ids(page(read("$withdrawals?size=3&sort=amount&order=asc")))).containsExactly((base+count-1).toString(),(base+count-2).toString(),(base+count-3).toString())
        assertThat(page(read("$withdrawals?search=${encode("归集")}"))["total"].asLong()).isEqualTo(160L)
        assertUnchanged()
    }

    @Test
    fun `validation and permissions protect both pages before data loading`() {
        val stats = emf.unwrap(SessionFactory::class.java).statistics
        stats.clear()
        for (endpoint in listOf(addresses, withdrawals)) {
            for (q in listOf("page=-1", "size=0", "size=101", "page=2147483647&size=100",
                "sort=updatedAt", "order=no", "search=${"x".repeat(129)}")) {
                assertThat(read("$endpoint?$q")["code"].asInt()).describedAs("$endpoint?$q").isEqualTo(501)
            }
            assertThat(json.readTree(request(endpoint,null).body())["code"].asInt()).isNotEqualTo(200)
            assertThat(request(endpoint,"synthetic-limited-reader").statusCode()).isEqualTo(403)
        }
        jdbc.update("DELETE FROM white")
        for (endpoint in listOf(addresses, withdrawals)) assertThat(read(endpoint)["code"].asInt()).isEqualTo(503)
        for (clazz in listOf(Address::class.java, Withdraw::class.java)) assertThat(stats.getEntityStatistics(clazz.name).loadCount).isZero()
        assertUnchanged()
    }

    private fun assertUnchanged() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM address WHERE auto_collect=0",Long::class.java)).isEqualTo(240L)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM address WHERE auto_collect=1",Long::class.java)).isEqualTo(240L)
        for (type in listOf(100,200,300))
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw WHERE withdraw_type=?",Long::class.java,type)).isEqualTo(160L)
    }
    private fun date(i:Int)=Timestamp.valueOf(if(i==1) "2026-01-01 00:00:00" else "2026-02-01 00:00:00")
    private fun selects(table:String)=AdminDepositHistoryStatementInspector.sql.map { it.lowercase() }
        .filter { "select" in it && "from $table " in it }
    private fun rows(node:JsonNode)=List(node.size()) { node[it] }
    private fun ids(node:JsonNode)=rows(node["rows"]).map { it["id"].asString() }
    private fun page(node:JsonNode)=node.also { assertThat(it["code"].asInt()).isEqualTo(200) }["data"]
    private fun encode(value:String)=URLEncoder.encode(value,StandardCharsets.UTF_8)
    private fun read(path:String)=json.readTree(request(path,token).body())
    private fun request(path:String,bearer:String?):HttpResponse<String> {
        val req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
        if(bearer!=null) req.header("access_token",bearer)
        return client.send(req.build(),HttpResponse.BodyHandlers.ofString())
    }
}
