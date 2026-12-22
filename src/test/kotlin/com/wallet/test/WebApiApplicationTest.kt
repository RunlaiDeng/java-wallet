package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.api.scheduler.DynamicTaskScheduler
import com.wallet.biz.outbound.OutboundLedger
import com.wallet.hsm.config.ScanKeyStoreConfig
import com.wallet.hsm.controller.HsmController
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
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

    private fun get(path: String): HttpResponse<String> =
        client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
}
