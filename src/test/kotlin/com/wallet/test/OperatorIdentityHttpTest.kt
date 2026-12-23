package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.biz.utils.OperatorPasswords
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
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

/** Real operator HTTP/login on a synthetic case-insensitive database; no wallet keys or chain operations. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:operator_identity;MODE=MySQL;IGNORECASE=TRUE;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop", "wallet.scheduler.enabled=false",
        "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.deposit-delivery.consumer-id=17"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OperatorIdentityHttpTest {
    @Autowired private lateinit var jdbc: JdbcTemplate
    @LocalServerPort private var port = 0
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val json = JsonMapper.builder().build()
    private val verifier by lazy { OperatorPasswords.encode(PASSWORD) }

    @BeforeEach
    fun setup() {
        for (table in listOf("deposit","white","user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white (ip) VALUES ('127.0.0.1')")
        user(19, NAME, TOKEN)
        user(17, "FixtureReader", READER_TOKEN)
    }

    @Test
    fun `bearer identity is exact despite case-insensitive SQL matching`() {
        val folded = TOKEN.lowercase()
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user WHERE access_token = ?", Long::class.java, folded)).isEqualTo(1L)
        assertThat(profile(TOKEN)["data"]["id"].asLong()).isEqualTo(19L)
        assertThat(profile(folded)["code"].asInt()).isNotEqualTo(200)
        user(20,"FixtureOther",folded)
        assertThat(profile(TOKEN)["data"]["id"].asLong()).isEqualTo(19L)
        assertThat(profile(folded)["data"]["id"].asLong()).isEqualTo(20L)
        assertThat(profile("FiXtureToken-Alpha")["code"].asInt()).isNotEqualTo(200)
    }

    @Test
    fun `duplicate exact bearer value is not arbitrarily assigned to a wallet operator`() {
        user(20,"FixtureOther",TOKEN)
        assertThat(profile(TOKEN)["code"].asInt()).isNotEqualTo(200)
        assertThat(login(NAME, PASSWORD)["code"].asInt()).isNotEqualTo(200)
    }

    @Test
    fun `deposit reader uses exact bearer value and keeps the restricted role`() {
        assertThat(get("/wallet/v2/deposits", listOf(READER_TOKEN)).statusCode()).isEqualTo(200)
        assertThat(get("/wallet/v2/deposits", listOf(READER_TOKEN.lowercase())).statusCode()).isEqualTo(401)
        assertThat(get("/admin/get_user", listOf(READER_TOKEN)).statusCode()).isEqualTo(403)
        user(20,"FixtureOther",READER_TOKEN)
        assertThat(get("/wallet/v2/deposits", listOf(READER_TOKEN)).statusCode()).isEqualTo(401)
        assertThat(profile(READER_TOKEN)["code"].asInt()).isNotEqualTo(200)
    }

    @Test
    fun `login resolves exact names and refuses duplicate exact user names`() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user WHERE name = ?", Long::class.java, NAME.lowercase())).isEqualTo(1L)
        assertThat(login(NAME, PASSWORD)["data"].asString()).isEqualTo(TOKEN)
        assertThat(login(NAME.lowercase(), PASSWORD)["code"].asInt()).isNotEqualTo(200)
        user(20,NAME.lowercase(),"FixtureLowerToken")
        assertThat(login(NAME, PASSWORD)["data"].asString()).isEqualTo(TOKEN)
        assertThat(login(NAME.lowercase(), PASSWORD)["data"].asString()).isEqualTo("FixtureLowerToken")
        user(21,NAME,"FixtureDuplicateNameToken")
        assertThat(login(NAME, PASSWORD)["code"].asInt()).isNotEqualTo(200)
    }

    @Test
    fun `operator profile and login do not re-emit unnecessary secrets or permit caching`() {
        val result = get("/admin/get_user", listOf(TOKEN))
        val data = json.readTree(result.body())["data"]
        assertThat(data["id"].asLong()).isEqualTo(19L)
        assertThat(data["name"].asString()).isEqualTo(NAME)
        for (field in listOf("password","salt","accessToken")) assertThat(data.has(field)).describedAs(field).isFalse()
        assertThat(result.headers().firstValue("Cache-Control")).hasValue("no-store")
        val response = loginResponse(NAME, PASSWORD)
        assertThat(json.readTree(response.body())["data"].asString()).isEqualTo(TOKEN)
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store")
        assertThat(loginResponse(NAME, "wrong fixture password").headers().firstValue("Cache-Control")).hasValue("no-store")
    }

    @Test
    fun `multiple or comma-joined bearer headers cannot select an identity`() {
        val duplicate = get("/admin/get_user", listOf(TOKEN, READER_TOKEN))
        assertThat(json.readTree(duplicate.body())["code"].asInt()).isNotEqualTo(200)
        val ambiguous = "fixture-comma,fixture-other"
        user(20,"FixtureComma",ambiguous)
        assertThat(profile(ambiguous)["code"].asInt()).isNotEqualTo(200)
        assertThat(login("FixtureComma", PASSWORD)["code"].asInt()).isNotEqualTo(200)
    }

    @Test
    fun `one valid legacy login still upgrades its verifier and preserves identity`() {
        val salt = "fixtures"
        // Reference generated with the exact historical Commons Codec 1.16.0 API.
        val legacy = "fixtures\$olFhS0MgF/ausP6uw1uLD/"
        jdbc.update("UPDATE user SET password=?,salt=? WHERE id=19", legacy, salt)
        assertThat(login(NAME, PASSWORD)["data"].asString()).isEqualTo(TOKEN)
        val updated = jdbc.queryForObject("SELECT password FROM user WHERE id=19", String::class.java)!!
        assertThat(OperatorPasswords.isModern(updated)).isTrue()
        assertThat(OperatorPasswords.matches(PASSWORD, updated, null)).isTrue()
        assertThat(jdbc.queryForObject("SELECT salt FROM user WHERE id=19", String::class.java)).isNull()
        assertThat(profile(TOKEN)["data"]["id"].asLong()).isEqualTo(19L)
    }

    private fun user(id: Long, name: String, token: String) {
        jdbc.update("INSERT INTO user (id,name,password,salt,access_token) VALUES (?,?,?,?,?)",
            id,name,verifier,"synthetic-legacy-salt",token)
    }

    private fun profile(token: String): JsonNode = json.readTree(get("/admin/get_user",listOf(token)).body())
    private fun login(name: String, password: String): JsonNode = json.readTree(loginResponse(name,password).body())

    private fun loginResponse(name: String, password: String): HttpResponse<String> {
        val body = "name=${URLEncoder.encode(name,UTF_8)}&password=${URLEncoder.encode(password,UTF_8)}"
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/admin/login"))
            .timeout(Duration.ofSeconds(10)).header("Content-Type","application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return http.send(req,HttpResponse.BodyHandlers.ofString())
    }

    private fun get(path: String, tokens: List<String>): HttpResponse<String> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10))
        tokens.forEach { req.header("access_token",it) }
        return http.send(req.build(),HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        private const val NAME = "FixtureAdmin"
        private const val TOKEN = "FixtureToken-Alpha"
        private const val READER_TOKEN = "FixtureReader-Token"
        private const val PASSWORD = "synthetic test password"
    }
}
