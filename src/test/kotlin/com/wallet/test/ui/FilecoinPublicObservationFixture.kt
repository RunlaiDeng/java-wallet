package com.wallet.test.ui

import com.wallet.WebApiApplication
import org.consenlabs.tokencore.wallet.address.FilecoinAddressCreator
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

/** Explicit opt-in, one public hash-derived address. No key generation, funding or payment. */
object FilecoinPublicObservationFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isEmpty())
        val address = "t1zvooz4awlkzml2vgaivkmdtb3pfqcjxdgiavsfq"
        val token = "synthetic-calibration-public-read-fixture"
        check(FilecoinAddressCreator.decodeProtocolOne(address).contentEquals(
            HexFormat.of().parseHex("01cd5cecf0165ab2c5eaa6022aa60e61dbcb0126e3")))
        SpringApplicationBuilder(WebApiApplication::class.java).run(
            "--server.address=127.0.0.1", "--server.port=0",
            "--spring.datasource.url=jdbc:h2:mem:filcalpublic;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
            "--spring.datasource.username=sa", "--spring.datasource.password=", "--spring.jpa.hibernate.ddl-auto=create-drop",
            "--wallet.scheduler.enabled=false", "--keystore.enabled=false", "--wallet.operations.withdraw-enabled=false",
            "--wallet.operations.key-export-enabled=false", "--wallet.operations.auto-create-hot-addresses=false",
            "--wallet.osmosis-observation.enabled=false", "--wallet.solana-observation.enabled=false",
            "--wallet.filecoin-observation.enabled=true", "--wallet.filecoin-observation.expected-network-name=calibrationnet",
            "--wallet.filecoin-observation.expected-chain-id=314159",
            "--wallet.filecoin-observation.rpc-url=https://api.calibration.node.glif.io/rpc/v1"
        ).use { context ->
            val jdbc = context.getBean(JdbcTemplate::class.java)
            jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
            jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-public-fil-fixture',?)", token)
            val port = requireNotNull((context as ServletWebServerApplicationContext).webServer).port
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/block_chain/v1/get_filecoin_native_balance?address=$address"))
                .header("access_token",token).timeout(Duration.ofSeconds(45)).build()
            val response = client.send(req,HttpResponse.BodyHandlers.ofString())
            val json = JsonMapper.builder().build().readTree(response.body())
            check(response.statusCode()==200 && json["code"].asInt()==200) {
                "Public Calibration observation unavailable through wallet route: code=${json["code"].asInt()}"
            }
            check(response.headers().firstValue("cache-control").orElse("")=="no-store")
            val data = json["data"]
            check(data["networkName"].asString()=="calibrationnet" && data["chainId"].asString()=="314159" &&
                data["address"].asString()==address && data["source"].asString()=="OFFICIAL_CALIBRATION_RPC")
            // Only missing actor is accepted for this deterministic keyless fixture.
            // Never print an unexpected existing actor's balance as fixture evidence.
            check(data["actorStatus"].asString()=="ACTOR_NOT_FOUND") { "Synthetic actor absence not established" }
            check(listOf("actorId","amountBaseUnits","displayAmount").all { data[it].isNull })
            check(data["referenceTipsetCids"].isArray && data["referenceTipsetCids"].size()>0)
            check(data["heightStatus"].asString() in setOf("NODE_REPORTED_REFERENCE","UNAVAILABLE"))
            if(data["heightStatus"].asString()=="UNAVAILABLE") check(data["referenceTipsetHeight"].isNull)
            for (table in listOf("address","deposit","withdraw"))
                check(jdbc.queryForObject("SELECT COUNT(*) FROM $table",Long::class.java)==0L)
            println("ACTUAL_WALLET_FIL_CALIBRATION_OBSERVATION="+data.toString())
        }
    }
}
