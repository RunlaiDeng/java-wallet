package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.biz.handler.service.SynService
import com.wallet.biz.service.DepositService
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

/** Exercises the actual authenticated loopback API on disposable SQL data, with no chain RPCs. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:deposit_delivery_test;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.deposit-delivery.consumer-id=17",
        "wallet.scheduler.enabled=false",
        "keystore.enabled=false",
        "wallet.operations.withdraw-enabled=false"
    ]
)
class DepositDeliveryHttpTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var jdbc: JdbcTemplate

    @Autowired
    private lateinit var synchronization: SynService

    @Autowired
    private lateinit var scannerDeposits: DepositService

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val mapper = JsonMapper.builder().build()

    @BeforeEach
    fun fixtures() {
        jdbc.update("DELETE FROM deposit")
        jdbc.update("DELETE FROM white")
        jdbc.update("DELETE FROM user")
        jdbc.update("INSERT INTO white (ip) VALUES (?)", "127.0.0.1")
        jdbc.update("INSERT INTO user (id, name, access_token) VALUES (?, ?, ?)", 17, "fixture-reader", "fixture-reader-token")
        jdbc.update("INSERT INTO user (id, name, access_token) VALUES (?, ?, ?)", 18, "fixture-other", "fixture-other-token")
        // Test IDs intentionally exceed JavaScript's exact integer range.
        jdbc.update("INSERT INTO deposit (id, hash, chain_type, address, amount, confirmations, is_upload) VALUES (?, ?, ?, ?, 42.25, 10, 0)",
            FIRST, "synthetic-hash", "ETHEREUM", "fixture-destination-a")
        jdbc.update("INSERT INTO deposit (id, hash, chain_type, address, amount, confirmations, is_upload) VALUES (?, ?, ?, ?, 3.50, 10, 0)",
            SECOND, "synthetic-hash", "ETHEREUM", "fixture-destination-b")
    }

    @Test
    fun `GET is non destructive oldest first and bounded without converting event IDs to numbers`() {
        val first = execute(request("${ENDPOINT}?limit=1"))
        val repeated = execute(request("${ENDPOINT}?limit=1"))
        assertThat(first.statusCode()).isEqualTo(200)
        assertThat(first.headers().firstValue("cache-control")).hasValue("no-store")
        assertThat(first.body()).isEqualTo(repeated.body())
        val event = mapper.readTree(first.body()).get(0)
        assertThat(event.get("id").isString).isTrue()
        assertThat(event.get("id").asString()).isEqualTo(FIRST.toString())
        assertThat(event.get("amount").asString().toBigDecimal()).isEqualByComparingTo("42.25")
        assertThat(execute(request("${ENDPOINT}?limit=251")).statusCode()).isEqualTo(400)
        assertThat(execute(request("${ENDPOINT}?limit=invalid")).statusCode()).isEqualTo(400)
        assertThat(pendingCount()).isEqualTo(2)
    }

    @Test
    fun `other operators cannot consume events and legacy poll and webhook are disabled`() {
        assertThat(execute(request(ENDPOINT, token = "bad-fixture-token")).statusCode()).isEqualTo(401)
        assertThat(execute(request(ENDPOINT, token = "fixture-other-token")).statusCode()).isEqualTo(403)
        assertThat(execute(request("${ENDPOINT}/${FIRST}/ack", post = true, token = "fixture-other-token")).statusCode()).isEqualTo(403)
        assertThat(execute(request("/wallet/v1/get_hot_address?chain=ETHEREUM&type=100")).statusCode()).isEqualTo(403)
        val legacy = execute(request("/wallet/v1/get_new_deposit", token = "fixture-other-token"))
        assertThat(mapper.readTree(legacy.body()).get("code").asInt()).isEqualTo(509)
        synchronization.synDeposit()
        assertThat(pendingCount()).isEqualTo(2)
    }

    @Test
    fun `acknowledging one deposit is idempotent and does not acknowledge its sibling hash`() {
        assertThat(execute(request("${ENDPOINT}/${FIRST}/ack", post = true)).statusCode()).isEqualTo(204)
        assertThat(execute(request("${ENDPOINT}/${FIRST}/ack", post = true)).statusCode()).isEqualTo(204)
        assertThat(execute(request("${ENDPOINT}/77/ack", post = true)).statusCode()).isEqualTo(404)
        assertThat(execute(request("${ENDPOINT}/ack", post = true)).statusCode()).isEqualTo(400)
        assertThat(execute(request("${ENDPOINT}/-1/ack", post = true)).statusCode()).isEqualTo(400)
        val remaining = mapper.readTree(execute(request(ENDPOINT)).body())
        assertThat(remaining.size()).isEqualTo(1)
        assertThat(remaining.get(0).get("id").asString()).isEqualTo(SECOND.toString())
        assertThat(jdbc.queryForObject("SELECT amount FROM deposit WHERE id=?", java.math.BigDecimal::class.java, FIRST))
            .isEqualByComparingTo("42.25")
    }

    @Test
    fun `refreshing scanner confirmations cannot reopen an acknowledged deposit`() {
        val scannerRecord = checkNotNull(scannerDeposits.getById(FIRST))
        assertThat(scannerRecord.isUpload).isEqualTo(0)
        assertThat(execute(request("${ENDPOINT}/${FIRST}/ack", post = true)).statusCode()).isEqualTo(204)
        scannerDeposits.refreshConfirmations(scannerRecord.id, 15)
        val reloaded = checkNotNull(scannerDeposits.getById(FIRST))
        assertThat(reloaded.confirmations).isEqualTo(15L)
        assertThat(reloaded.isUpload).isEqualTo(1)
        assertThat(pendingCount()).isEqualTo(1)
    }

    @Test
    fun `concurrent acknowledgements independently return idempotent success`() {
        val ack = request("${ENDPOINT}/${FIRST}/ack", post = true)
        val calls = List(6) { client.sendAsync(ack, HttpResponse.BodyHandlers.ofString()) }
        assertThat(calls.map { it.join().statusCode() }).containsOnly(204)
        assertThat(pendingCount()).isEqualTo(1)
    }

    private fun request(path: String, post: Boolean = false, token: String = "fixture-reader-token"): HttpRequest {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(20)).header("access_token", token)
        if (post) builder.POST(HttpRequest.BodyPublishers.noBody())
        return builder.build()
    }

    private fun execute(request: HttpRequest) = client.send(request, HttpResponse.BodyHandlers.ofString())
    private fun pendingCount() = jdbc.queryForObject("SELECT count(*) FROM deposit WHERE is_upload=0", Int::class.java)

    companion object {
        private const val ENDPOINT = "/wallet/v2/deposits"
        private const val FIRST = 9007199254740993L
        private const val SECOND = 9007199254740994L
    }
}
