package com.wallet.test.ui

import com.wallet.WebApiApplication
import org.consenlabs.tokencore.wallet.address.XrpAddressCreator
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

/** Opt-in read of a public hash-derived account ID, without wallet/key creation or funding. */
object XrpPublicObservationFixture {
    @JvmStatic
    fun main(args:Array<String>) {
        require(args.isEmpty())
        val address="rKExN7L9Qi5bu5eebADnpepFMpxCYAD9gC"
        val token="synthetic-xrp-public-read-fixture"
        check(XrpAddressCreator.decodeClassic(address).contentEquals(
            HexFormat.of().parseHex("c8463171dd4825cb1de51ac9e0cda1e0caf05318")))
        SpringApplicationBuilder(WebApiApplication::class.java).run(
            "--server.address=127.0.0.1","--server.port=0",
            "--spring.datasource.url=jdbc:h2:mem:xrppublic;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
            "--spring.datasource.username=sa","--spring.datasource.password=","--spring.jpa.hibernate.ddl-auto=create-drop",
            "--wallet.scheduler.enabled=false","--keystore.enabled=false","--wallet.operations.withdraw-enabled=false",
            "--wallet.operations.key-export-enabled=false","--wallet.operations.auto-create-hot-addresses=false",
            "--wallet.osmosis-observation.enabled=false","--wallet.solana-observation.enabled=false",
            "--wallet.xrp-observation.enabled=true","--wallet.xrp-observation.expected-network-id=1",
            "--wallet.xrp-observation.rpc-url=https://s.altnet.rippletest.net:51234/"
        ).use {context->
            val jdbc=context.getBean(JdbcTemplate::class.java)
            jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
            jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-public-xrp-fixture',?)",token)
            val port=requireNotNull((context as ServletWebServerApplicationContext).webServer).port
            val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
            val req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/block_chain/v1/get_xrp_native_balance?address=$address"))
                .header("access_token",token).timeout(Duration.ofSeconds(30)).build()
            val response=client.send(req,HttpResponse.BodyHandlers.ofString())
            val json=JsonMapper.builder().build().readTree(response.body())
            check(response.statusCode()==200 && json["code"].asInt()==200) {
                "Public XRPL Testnet observation unavailable through wallet route: code=${json["code"].asInt()}"
            }
            check(response.headers().firstValue("cache-control").orElse("")=="no-store")
            val d=json["data"]
            check(d["network"].asString()=="XRPL_TESTNET" && d["networkId"].asString()=="1" &&
                d["classicAddress"].asString()==address && d["source"].asString()=="OFFICIAL_TESTNET_RPC")
            // Never report an unexpected existing actor's amount as fixture evidence.
            check(d["accountStatus"].asString()=="ACCOUNT_NOT_FOUND") { "Synthetic account absence not established" }
            check(d["amountBaseUnits"].isNull && d["displayAmount"].isNull && d["validatedReported"].asBoolean())
            check(d["ledgerHash"].asString().matches(Regex("[0-9A-F]{64}")) && d["ledgerIndex"].asString().toLong()>0)
            for(t in listOf("address","deposit","withdraw"))
                check(jdbc.queryForObject("SELECT COUNT(*) FROM $t",Long::class.java)==0L)
            println("ACTUAL_WALLET_XRP_TESTNET_OBSERVATION="+d.toString())
        }
    }
}
