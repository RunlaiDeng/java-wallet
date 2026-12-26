package com.wallet.test.ui

import com.wallet.WebApiApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.cache.CacheManager
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.consenlabs.tokencore.wallet.model.ChainType

/** Local Wallet; remote, public ERC-20 calls only. No credential forwarded to the node. */
object PublicErc20ObservationFixture {
    private const val RPC = "https://ethereum-rpc.publicnode.com/"
    private const val USDC = "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48"
    private const val WETH = "0xc02aaa39b223fe8d0a0e5c4f27ead9083c756cc2"
    private const val FACTORY = "0x1f98431c8ad98523631ae4a59f267346ea31f984"
    private const val PUBLIC_POOL = "0x88e6a0c2ddd26feeb64f039a2c41296fcb3f5640"
    private val mapper = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(12)).build()

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isEmpty())
        val token = "synthetic-eth-erc20-read-fixture"
        SpringApplicationBuilder(WebApiApplication::class.java).run(
            "--server.address=127.0.0.1", "--server.port=0",
            "--spring.datasource.url=jdbc:h2:mem:erc20public;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
            "--spring.datasource.username=sa", "--spring.datasource.password=", "--spring.jpa.hibernate.ddl-auto=create-drop",
            "--wallet.scheduler.enabled=false", "--keystore.enabled=false", "--wallet.operations.withdraw-enabled=false",
            "--wallet.operations.key-export-enabled=false", "--wallet.operations.auto-create-hot-addresses=false"
        ).use { context ->
            val jdbc = context.getBean(JdbcTemplate::class.java)
            jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
            jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-public-erc20-fixture',?)", token)
            check(jdbc.update("UPDATE config SET config_value=? WHERE config_key='ETH_RPC_URL'",RPC) == 1)
            context.getBean(CacheManager::class.java).getCache("sys_config")?.clear()
            val port = requireNotNull((context as ServletWebServerApplicationContext).webServer).port
            check(rpc("eth_chainId","[]").asString() == "0x1")
            val block = rpc("eth_getBlockByNumber", """["latest",false]""")
            val height = block["number"].asString()
            val hash = block["hash"].asString()
            check(height.matches(Regex("0x[0-9a-f]+")) && hash.matches(Regex("0x[0-9a-f]{64}")))
            val factoryPayload = "0x1698ee82" + addressWord(USDC) + addressWord(WETH) + 500.toString(16).padStart(64,'0')
            check(call(FACTORY,factoryPayload,height) == addressWord(PUBLIC_POOL))
            val balancePayload = "0x70a08231" + addressWord(PUBLIC_POOL)
            val baseUnits = call(USDC,balancePayload,height).toBigInteger(16)
            val decimals = call(USDC,"0x313ce567",height).toBigInteger(16).intValueExact()
            check(baseUnits.signum() > 0 && decimals == 6)
            val before = call(USDC,balancePayload,"pending")
            val response=http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:$port/block_chain/v1/get_address_balance?chain=${ChainType.ETHEREUM}&address=$PUBLIC_POOL&tokenAddress=$USDC"))
                .header("access_token",token).timeout(Duration.ofSeconds(30)).build(),HttpResponse.BodyHandlers.ofString())
            val json=mapper.readTree(response.body())
            check(response.statusCode()==200 && json["code"].asInt()==200) {
                "ERC-20 wallet route returned HTTP ${response.statusCode()}, code=${json["code"].asInt()}"
            }
            val observed=json["data"].asString().toBigDecimal()
            val after=call(USDC,balancePayload,"pending")
            val pinnedAgain=call(USDC,balancePayload,height).toBigInteger(16)
            val hashAgain=rpc("eth_getBlockByNumber","""["$height",false]""")["hash"].asString()
            check(hashAgain == hash && pinnedAgain == baseUnits)
            check(before == after && observed.compareTo(BigDecimal(before.toBigInteger(16),6)) == 0)
            // A stable same-value comparison does not make the current Wallet API block-pinned.
            for (table in listOf("address","deposit","withdraw"))
                check(jdbc.queryForObject("SELECT COUNT(*) FROM $table", Long::class.java) == 0L)
            println("ACTUAL_WALLET_ERC20_READ chainId=1 blockHeight=${height.removePrefix("0x").toBigInteger(16)} blockHash=$hash pinnedBaseUnits=$baseUnits decimals=$decimals walletPending=${observed.toPlainString()} walletEqualsPinned=${observed.compareTo(BigDecimal(baseUnits,6))==0}")
        }
    }

    private fun addressWord(value: String) = value.removePrefix("0x").padStart(64,'0')
    private fun call(to: String, data: String, block: String): String {
        val result = rpc("eth_call", """[{"to":"$to","data":"$data"},"$block"]""").asString()
        check(result.matches(Regex("0x[0-9a-f]{64}")))
        return result.removePrefix("0x")
    }
    private fun rpc(method: String, params: String): tools.jackson.databind.JsonNode {
        check(method in setOf("eth_chainId","eth_getBlockByNumber","eth_call"))
        val response = http.send(HttpRequest.newBuilder(URI.create(RPC))
            .header("content-type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}"""))
            .timeout(Duration.ofSeconds(12)).build(), HttpResponse.BodyHandlers.ofString())
        val json=mapper.readTree(response.body())
        check(response.statusCode()==200 && json["jsonrpc"].asString()=="2.0" && json["id"].asInt()==1 && !json.has("error")) {
            "Public read failed: $method status ${response.statusCode()}, code ${json["error"]?.get("code")}"
        }
        return requireNotNull(json["result"])
    }
}
