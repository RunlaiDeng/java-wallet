package com.wallet.test.ui

import com.wallet.WebApiApplication
import org.consenlabs.tokencore.wallet.address.CosmosAddressCreator
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.HexFormat

/** Explicit opt-in testnet observation, one synthetic public account, no keys/funding/signing. */
object OsmosisPublicObservationFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isEmpty())
        val address = "osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7h6xruh"
        val token = "synthetic-osmosis-public-read-fixture"
        check(CosmosAddressCreator("osmo").decodeAddress(address).contentEquals(
            HexFormat.of().parseHex("f691acc67767786cfbc6eb8cef41f6cb5234cffe")))
        SpringApplicationBuilder(WebApiApplication::class.java).run(
            "--server.address=127.0.0.1", "--server.port=0",
            "--spring.datasource.url=jdbc:h2:mem:osmotestpublic;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
            "--spring.datasource.username=sa", "--spring.datasource.password=", "--spring.jpa.hibernate.ddl-auto=create-drop",
            "--wallet.scheduler.enabled=false", "--keystore.enabled=false", "--wallet.operations.withdraw-enabled=false",
            "--wallet.operations.key-export-enabled=false", "--wallet.operations.auto-create-hot-addresses=false",
            "--wallet.osmosis-observation.enabled=true", "--wallet.osmosis-observation.expected-chain-id=osmo-test-5",
            "--wallet.osmosis-observation.lcd-url=https://lcd.testnet.osmosis.zone/"
        ).use { context ->
            val jdbc = context.getBean(JdbcTemplate::class.java)
            jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
            jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-public-osmo-fixture',?)", token)
            val port = requireNotNull((context as ServletWebServerApplicationContext).webServer).port
            val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
            val request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/block_chain/v1/get_osmosis_native_balance?address=$address"))
                .header("access_token",token).timeout(Duration.ofSeconds(45)).build()
            val response=client.send(request,HttpResponse.BodyHandlers.ofString())
            val json=JsonMapper.builder().build().readTree(response.body())
            check(response.statusCode()==200 && json["code"].asInt()==200) {
                "Public observation unavailable through the actual wallet route: code=${json["code"].asInt()}"
            }
            check(response.headers().firstValue("cache-control").orElse("")=="no-store")
            val data=json["data"]
            check(data["chainId"].asString()=="osmo-test-5" && data["denom"].asString()=="uosmo" &&
                data["address"].asString()==address && data["source"].asString()=="OFFICIAL_TESTNET_LCD")
            // This is an unfunded synthetic fixture; don't infer anything about any other account.
            check(data["amountBaseUnits"].asString()=="0" && data["displayAmount"].asString()=="0.000000")
            check(data["heightStatus"].asString() in setOf("UNAVAILABLE","NODE_REPORTED"))
            if (data["heightStatus"].asString()=="UNAVAILABLE") check(data["blockHeight"].isNull)
            for (table in listOf("address","deposit","withdraw"))
                check(jdbc.queryForObject("SELECT COUNT(*) FROM $table",Long::class.java)==0L)
            println("ACTUAL_WALLET_OSMO_TESTNET_OBSERVATION="+data.toString())
        }
    }
}
