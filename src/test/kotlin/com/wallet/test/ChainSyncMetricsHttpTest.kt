package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.handler.service.SynService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Exercise the real scheduler and authenticated Prometheus HTTP route without nodes or keys. */
@SpringBootTest(
    classes = [WebApiApplication::class, ChainSyncMetricsHttpTest.Fixtures::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:sync_metrics;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=true",
        "keystore.enabled=false",
        "wallet.operations.withdraw-enabled=false"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ChainSyncMetricsHttpTest {
    @LocalServerPort private var port: Int = 0
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    @Test
    fun `authenticated scrape distinguishes a failed sync from independent stage returns`() {
        jdbc.update("INSERT INTO user (name,access_token) VALUES (?,?)", "metrics-reader", TOKEN)
        assertThat(scrape(TOKEN).statusCode()).isEqualTo(403)
        jdbc.update("INSERT INTO white (ip) VALUES (?)", "127.0.0.1")
        val anonymous = scrape(null)
        assertThat(anonymous.statusCode()).isEqualTo(401)
        assertThat(anonymous.body()).isEmpty()
        val genericScrape = scrape(null, "/actuator/prometheus")
        assertThat(genericScrape.statusCode()).isEqualTo(200)
        assertThat(genericScrape.body()).doesNotContain("wallet_scheduler_sync_stage_seconds")

        val until = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        var scrape: HttpResponse<String>
        do {
            scrape = scrape(TOKEN)
            assertThat(scrape.statusCode()).isEqualTo(200)
            assertThat(scrape.headers().firstValue("cache-control")).hasValue("no-store")
            assertThat(scrape.headers().firstValue("content-type").orElse("")).startsWith("text/plain;version=0.0.4")
            if (sample(scrape.body(), "address_import", "returned", "count") != null) break
            Thread.sleep(25)
        } while (System.nanoTime() < until)
        val body = scrape.body()
        assertThat(sample(body, "ethereum", "error", "count")).isEqualTo(1.0)
        assertThat(sample(body, "ethereum", "error", "sum")).isGreaterThanOrEqualTo(0.0)
        assertThat(sample(body, "ethereum", "returned", "count")).isNull()
        assertThat(sample(body, "omni", "returned", "count")).isEqualTo(1.0)
        assertThat(sample(body, "tron", "returned", "count")).isEqualTo(1.0)
        assertThat(sample(body, "address_import", "returned", "count")).isEqualTo(1.0)
        assertThat(body).doesNotContain("fixture-stage-exception-text", TOKEN)

        val inventory = scrape(TOKEN, "/block_chain/v1/get_chain_capabilities")
        assertThat(inventory.statusCode()).isEqualTo(200)
        val payload = JsonMapper().readTree(inventory.body())
        assertThat(payload.path("code").asInt()).isEqualTo(200)
        assertThat(payload.path("data").path("schedulerStartupSwitchOn").asBoolean()).isTrue()
    }

    private fun scrape(token: String?, path: String = "/admin/monitoring/chain-sync"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(5))
        if (token != null) request.header("access_token", token)
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun sample(body: String, stage: String, outcome: String, field: String): Double? =
        body.lineSequence().firstOrNull {
            it.startsWith("wallet_scheduler_sync_stage_seconds_${field}{") &&
                it.contains("stage=\"$stage\"") && it.contains("outcome=\"$outcome\"")
        }?.substringAfter("} ")?.substringBefore(' ')?.toDouble()

    @TestConfiguration(proxyBeanMethods = false)
    class Fixtures {
        @Bean
        @Primary
        fun fixtureCache(): CacheService = mock(CacheService::class.java) {
            check(it.method.name == "getSysConfig")
            val key = it.getArgument<SysConfigKey>(0)
            when (key) {
                SysConfigKey.SCHEDULER_CHAIN_SYNC_ENABLED -> "true"
                SysConfigKey.SCHEDULER_CHAIN_SYNC_MS -> "600000"
                else -> key.defaultValue
            }
        }

        @Bean
        @Primary
        fun fixtureSync(): SynService = mock(SynService::class.java) {
            when (it.method.name) {
                "synETH" -> throw IllegalStateException("fixture-stage-exception-text")
                "synOMNI", "synTRX", "synImportAddress" -> null
                else -> error("Unexpected sync method ${it.method.name}")
            }
        }
    }

    companion object {
        private const val TOKEN = "synthetic-monitoring-fixture-token"
    }
}
