package com.wallet.test

import com.wallet.WebApiApplication
import com.wallet.api.scheduler.DynamicTaskScheduler
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** An alias accepted by Spring Boolean binding is not a match for the scheduler's literal startup gate. */
@SpringBootTest(
    classes = [WebApiApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:wallet_scheduler_alias;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=on",
        "keystore.enabled=false",
        "wallet.operations.withdraw-enabled=false"
    ]
)
class SchedulerStartupInventoryHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var context: ApplicationContext
    @Autowired private lateinit var jdbc: JdbcTemplate

    @Test
    fun `inventory does not report a scheduler startup alias as enabled`() {
        // This checks the application bean boundary before making the real authenticated request.
        assertThat(context.getBeansOfType(DynamicTaskScheduler::class.java)).isEmpty()
        jdbc.update("INSERT INTO white (ip) VALUES (?)", "127.0.0.1")
        jdbc.update("INSERT INTO user (name,access_token) VALUES (?,?)", "scheduler-fixture", "fixture-scheduler-reader")

        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/block_chain/v1/get_chain_capabilities"))
            .timeout(Duration.ofSeconds(10)).header("access_token", "fixture-scheduler-reader").GET().build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        assertThat(response.statusCode()).isEqualTo(200)
        val body = JsonMapper().readTree(response.body())
        assertThat(body.path("code").asInt()).isEqualTo(200)
        val startup = body.path("data").path("schedulerStartupSwitchOn")
        assertThat(startup.isBoolean).isTrue()
        assertThat(startup.asBoolean()).isFalse()
    }
}

