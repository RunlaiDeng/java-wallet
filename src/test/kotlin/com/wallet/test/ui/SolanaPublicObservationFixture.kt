package com.wallet.test.ui

import com.wallet.WebApiApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Opt-in Devnet public System Program observation; not a funded wallet or independent finality proof. */
object SolanaPublicObservationFixture {
    private const val RPC = "https://api.devnet.solana.com/"
    private const val SYSTEM_PROGRAM = "11111111111111111111111111111111"
    // Pin from solana-labs/solana sdk/src/genesis_config.rs, not learned from the node under test.
    private const val DEVNET_GENESIS = "EtWTRABZaYq6iMfeYKouRu166VU2xqa1wcaWoxPkrZBG"
    private val mapper = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(12)).build()

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isEmpty())
        val token = "synthetic-solana-public-read-fixture"
        check(rpc("getGenesisHash", "[]").asString() == DEVNET_GENESIS)
        SpringApplicationBuilder(WebApiApplication::class.java).run(
            "--server.address=127.0.0.1", "--server.port=0",
            "--spring.datasource.url=jdbc:h2:mem:solanadevnetpublic;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
            "--spring.datasource.username=sa", "--spring.datasource.password=", "--spring.jpa.hibernate.ddl-auto=create-drop",
            "--wallet.scheduler.enabled=false", "--keystore.enabled=false", "--wallet.operations.withdraw-enabled=false",
            "--wallet.operations.key-export-enabled=false", "--wallet.operations.auto-create-hot-addresses=false",
            "--wallet.solana-observation.enabled=true", "--wallet.solana-observation.cluster=DEVNET",
            "--wallet.solana-observation.rpc-url=$RPC", "--wallet.solana-observation.expected-genesis-hash=$DEVNET_GENESIS"
        ).use { context ->
            val jdbc = context.getBean(JdbcTemplate::class.java)
            jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
            jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-public-solana-fixture',?)", token)
            val port = requireNotNull((context as ServletWebServerApplicationContext).webServer).port
            val request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:$port/block_chain/v1/get_solana_native_balance?address=$SYSTEM_PROGRAM"))
                .header("access_token", token).timeout(Duration.ofSeconds(45)).build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            val json = mapper.readTree(response.body())
            check(response.statusCode()==200 && json["code"].asInt()==200) {
                "Official Devnet reachable through the ordinary JVM HTTP client, but wallet route returned code=${json["code"].asInt()}"
            }
            check(response.headers().firstValue("cache-control").orElse("") == "no-store")
            val data = json["data"]
            check(data["chain"].asString() == "SOLANA" && data["cluster"].asString() == "DEVNET" &&
                data["genesisHash"].asString() == DEVNET_GENESIS && data["address"].asString() == SYSTEM_PROGRAM &&
                data["commitmentRequested"].asString() == "finalized" &&
                data["source"].asString() == "CONFIGURED_NONPRODUCTION_RPC")
            val slot = data["slot"].asString().toBigInteger()
            check(slot.signum() > 0)
            check(data["lamports"].asString() == "1" && data["sol"].asString() == "0.000000001")
            // minContextSlot is a lower bound, NOT an exact historical state read.
            val independent = rpc("getAccountInfo",
                """["$SYSTEM_PROGRAM",{"commitment":"finalized","minContextSlot":$slot,"encoding":"base64"}]""")
            val account = independent["value"]
            val rpcSlot = independent["context"]["slot"].bigIntegerValue()
            check(rpcSlot >= slot && account["lamports"].bigIntegerValue() == BigInteger.ONE &&
                account["executable"].asBoolean() && account["owner"].asString() == "NativeLoader1111111111111111111111111111111")
            for (table in listOf("address","deposit","withdraw"))
                check(jdbc.queryForObject("SELECT COUNT(*) FROM $table", Long::class.java) == 0L)
            println("ACTUAL_WALLET_SOLANA_DEVNET nodeSlot=$slot secondaryReadSlot=$rpcSlot lamports=1 displaySOL=0.000000001")
        }
    }

    private fun rpc(method: String, params: String): tools.jackson.databind.JsonNode {
        check(method == "getGenesisHash" || method == "getAccountInfo")
        val response = http.send(HttpRequest.newBuilder(URI.create(RPC))
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                """{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}"""))
            .timeout(Duration.ofSeconds(12)).build(), HttpResponse.BodyHandlers.ofString())
        val json = mapper.readTree(response.body())
        check(response.statusCode() == 200 && json["jsonrpc"].asString() == "2.0" &&
            json["id"].asInt() == 1 && !json.has("error"))
        return requireNotNull(json["result"])
    }
}
