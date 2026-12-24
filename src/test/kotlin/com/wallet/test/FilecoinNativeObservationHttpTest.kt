package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.WebApiApplication
import com.wallet.biz.config.WalletProperties
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.address.FilecoinAddressCreator
import org.consenlabs.tokencore.wallet.address.FilecoinEvmAddress
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Actual Spring HTTP/auth/database and loopback JSON-RPC; only synthetic addresses, no keys. */
@SpringBootTest(
    classes = [WebApiApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:filecoinobservation;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false", "keystore.enabled=false", "wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false", "wallet.deposit-delivery.consumer-id=17",
        "wallet.filecoin-observation.enabled=true", "wallet.filecoin-observation.expected-network-name=calibrationnet",
        "wallet.filecoin-observation.expected-chain-id=314159"
    ]
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FilecoinNativeObservationHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var properties: WalletProperties
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val endpoint = "/block_chain/v1/get_filecoin_native_balance"
    private val token = "synthetic-fil-readonly-operator"
    private val reader = "synthetic-fil-restricted-reader"

    @BeforeEach
    fun setup() {
        for (table in listOf("white", "user")) jdbc.update("DELETE FROM $table")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-fil-operator',?), (17,'synthetic-fil-reader',?)",token,reader)
        calls.clear()
        redirects.set(0)
        reply = { method, id -> success(method,id) }
    }

    @Test
    fun `catalog explicitly separates Calibration observation from unsupported production routes`() {
        val fil = catalog("FILECOIN")
        assertThat(fil["filecoinNativeBalanceObservation"].asString()).isEqualTo("CALIBRATION_CONFIGURED_LOCAL_FIXTURE")
        assertThat(fil["addressCreationRoute"].asBoolean()).isTrue()
        for (field in listOf("chainBalanceRoute","chainTransactionHashRoute","chainFeeRecommendationRoute","nativeWithdrawalRoute"))
            assertThat(fil[field].asBoolean()).describedAs(field).isFalse()
        assertThat(fil["nativeDepositScan"].asString()).isEqualTo("NONE")
        assertThat(fil["tokenDepositScan"].asString()).isEqualTo("NONE")
        assertThat(fil["tokenWithdrawalRoute"].asString()).isEqualTo("NONE")
        assertThat(catalog("COSMOS")["filecoinNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(catalog("COSMOS")["osmosisNativeBalanceObservation"].asString()).isEqualTo("TESTNET_DISABLED")
        assertThat(catalog("SOLANA")["filecoinNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(catalog("SOLANA")["solanaNativeBalanceObservation"].asString()).isEqualTo("NONPRODUCTION_DISABLED")
        assertThat(body(request("/block_chain/v1/get_address_balance?chain=FILECOIN&address=$ADDRESS"))["code"].asInt()).isEqualTo(502)
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun `SDK validated t1 t3 and ordinary t410 addresses get exact state and identical lookup keys`() {
        assertThat(FilecoinAddressCreator.decodeProtocolOne(ADDRESS)).isEqualTo(HexFormat.of().parseHex("01cd5cecf0165ab2c5eaa6022aa60e61dbcb0126e3"))
        assertThat(FilecoinAddressCreator.decodeProtocolThree(BLS).size).isEqualTo(49)
        assertThat(FilecoinEvmAddress.fromFilecoinAddress(FilecoinEvmAddress.Network.TEST_NETWORK,EAM).toFilecoinAddress()).isEqualTo(EAM)
        for ((addr,type) in listOf(ADDRESS to "SECP256K1",BLS to "BLS",EAM to "EAM")) {
            calls.clear()
            val resp=request("$endpoint?address=$addr")
            assertThat(resp.statusCode()).isEqualTo(200)
            assertThat(resp.headers().firstValue("cache-control")).hasValue("no-store")
            val data=data(resp)
            assertThat(data["address"].asString()).isEqualTo(addr)
            assertThat(data["addressType"].asString()).isEqualTo(type)
            assertThat(data["networkName"].asString()).isEqualTo("calibrationnet")
            assertThat(data["chainId"].asString()).isEqualTo("314159")
            assertThat(data["actorStatus"].asString()).isEqualTo("ACTOR_OBSERVED")
            assertThat(data["actorId"].asString()).isEqualTo("t012345")
            assertThat(data["amountBaseUnits"].isString).isTrue()
            assertThat(data["amountBaseUnits"].asString()).isEqualTo(MAX)
            assertThat(data["displayAmount"].asString()).isEqualTo(BigDecimal(BigInteger(MAX),18).toPlainString())
            assertThat(data["displayExponent"].asInt()).isEqualTo(18)
            assertThat(data["symbol"].asString()).isEqualTo("FIL")
            assertThat(data["source"].asString()).isEqualTo("LOCAL_CALIBRATION_FIXTURE")
            assertThat(data["referenceTipsetHeight"].asString()).isEqualTo("9007199254740993")
            assertThat(data["heightStatus"].asString()).isEqualTo("NODE_REPORTED_REFERENCE")
            assertThat(data["referenceTipsetCids"].toList().map { it.asString() }).containsExactly(CID1,CID2)
            assertCalls(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR,addr=addr)
        }
        assertNoWalletRows()
    }

    @Test
    fun `missing reference height is explicit and actual zero and one atto remain exact`() {
        reply={m,id->success(m,id,"0",null)}
        val zero=data(request("$endpoint?address=$ADDRESS"))
        assertThat(zero["amountBaseUnits"].asString()).isEqualTo("0")
        assertThat(zero["displayAmount"].asString()).isEqualTo("0.000000000000000000")
        assertThat(zero["referenceTipsetHeight"].isNull).isTrue()
        assertThat(zero["heightStatus"].asString()).isEqualTo("UNAVAILABLE")
        assertCalls(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR)
        calls.clear()
        reply={m,id->success(m,id,"1","0")}
        val one=data(request("$endpoint?address=$ADDRESS"))
        assertThat(one["displayAmount"].asString()).isEqualTo("0.000000000000000001")
        assertThat(one["referenceTipsetHeight"].asString()).isEqualTo("0")
        assertThat(one["heightStatus"].asString()).isEqualTo("NODE_REPORTED_REFERENCE")
        assertCalls(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR)
        assertNoWalletRows()
    }

    @Test
    fun `only exact typed lookup absence is reported as missing actor never zero`() {
        reply={method,id->if(method==LOOKUP) errorReply(id,11,"actor not found") else success(method,id)}
        val d=data(request("$endpoint?address=$ADDRESS"))
        assertThat(d["actorStatus"].asString()).isEqualTo("ACTOR_NOT_FOUND")
        for (field in listOf("actorId","amountBaseUnits","displayAmount")) assertThat(d[field].isNull).describedAs(field).isTrue()
        assertThat(d["referenceTipsetHeight"].asString()).isEqualTo("9007199254740993")
        assertCalls(NETWORK,CHAIN,HEAD,LOOKUP)
        for ((code,message) in listOf(1 to "actor not found",3 to "actor not found",11 to "fixture-upstream-error",
            11 to "actor not found: uncertain",11 to "Actor not found")) {
            calls.clear()
            reply={m,id->if(m==LOOKUP) errorReply(id,code,message) else success(m,id)}
            assertUnobservable()
            assertCalls(NETWORK,CHAIN,HEAD,LOOKUP)
        }
        calls.clear()
        reply={m,id->if(m==ACTOR) errorReply(id,11,"actor not found") else success(m,id)}
        assertUnobservable()
        assertCalls(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR)
        assertNoWalletRows()
    }

    @Test
    fun `network name and EVM chain identity must both match before any account lookup`() {
        for ((method,bad) in listOf(NETWORK to "\"mainnet\"",NETWORK to "null",CHAIN to "\"0x13a\"",CHAIN to "314159",CHAIN to "\"0x04cb2f\"")) {
            calls.clear()
            reply={m,id->if(m==method) result(id,bad) else success(m,id)}
            assertUnobservable()
            if(method==NETWORK) assertCalls(NETWORK) else assertCalls(NETWORK,CHAIN)
        }
        assertNoWalletRows()
    }

    @Test
    fun `malformed or inconsistent tipset and lookup ID never produce observation`() {
        val badHeads=listOf(
            """{}""","""{"Cids":[]}""","""{"Cids":null}""",
            """{"Cids":[{"/":"$CID1"},{"/":"$CID1"}]}""",
            """{"Cids":[{"/":"$CID1","other":"x"}]}""",
            """{"Cids":[{"/":"$CID3"},{"/":"not-a-cid"}]}""",
            """{"Cids":[{"/":"$CID1"}],"Height":-1}""",
            """{"Cids":[{"/":"$CID1"}],"Height":"10"}""",
            """{"Cids":[{"/":"$CID1"}],"Height":9223372036854775808}""",
            """{"Cids":[{"/":"$CID1"}],"Height":0.1}"""
        )
        for (bad in badHeads) {
            calls.clear()
            reply={m,id->if(m==HEAD) result(id,bad) else success(m,id)}
            assertUnobservable()
            assertCalls(NETWORK,CHAIN,HEAD)
        }
        for (bad in listOf("null","\"f012345\"","\"t001\"","\"t099999999999999999999\"","\"t0-1\"","1","{}")) {
            calls.clear()
            reply={m,id->if(m==LOOKUP) result(id,bad) else success(m,id)}
            assertUnobservable()
            assertCalls(NETWORK,CHAIN,HEAD,LOOKUP)
        }
        assertNoWalletRows()
    }

    @Test
    fun `invalid actor amount links nonce envelope or transport never guessed or redirected`() {
        val invalidAmounts=listOf("-1","01","+1","1.0","1e3"," 1","",BigInteger.ONE.shiftLeft(256).toString(),"9".repeat(100))
        val variants=invalidAmounts.map { actorJson("\"$it\"") } + listOf(
            actorJson("0"), actorJson("null"), actorJson("\"0\"",nonce="-1"), actorJson("\"0\"",nonce="18446744073709551616"),
            actorJson("\"0\"",nonce="\"1\""),actorJson("\"0\"",code="not-a-cid"),
            actorJson("\"0\"",head="babc"),"""{"Balance":"0"}""",
            """{"Balance":"0","Balance":"1","Code":{"/":"$CID1"},"Head":{"/":"$CID3"},"Nonce":0}"""
        )
        for (bad in variants) {
            calls.clear()
            reply={m,id->if(m==ACTOR) result(id,bad) else success(m,id)}
            assertUnobservable()
            assertCalls(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR)
        }
        val envelopeProblems:List<(String)->Reply> = listOf(
            { id->result(id,actorJson("\"0\"")).let { it.copy(body=it.body+"{}") } },
            { _->result("wrong-id",actorJson("\"0\"")) },
            { id->Reply(200,"""{"jsonrpc":"1.0","id":"$id","result":{}}""") },
            { id->Reply(200,"""{"jsonrpc":"2.0","id":"$id","result":{},"error":null}""") },
            { id->Reply(200,"""{"jsonrpc":"2.0","id":"$id"}""") },
            { id->Reply(200,"""{"jsonrpc":"2.0","id":"$id","id":"$id","result":{}}""") },
            { _->Reply(302,"",location="/redirect-target") },
            { _->Reply(503,"fixture-upstream-error") },
            { _->Reply(200,"x".repeat(70000)) },
            { _->Reply(200,"x".repeat(70000),chunked=true) }
        )
        for (bad in envelopeProblems) {
            calls.clear()
            reply={m,id->if(m==ACTOR) bad(id) else success(m,id)}
            assertUnobservable()
            assertCalls(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR)
        }
        assertThat(redirects.get()).isZero()
        assertNoWalletRows()
    }

    @Test
    fun `authorization and canonical public address checks occur before any upstream call`() {
        assertThat(body(request("$endpoint?address=$ADDRESS",null))["code"].asInt()).isNotEqualTo(200)
        assertThat(request("$endpoint?address=$ADDRESS",reader).statusCode()).isEqualTo(403)
        val invalid=listOf("","address=","address=f"+ADDRESS.substring(1),
            "address=f"+BLS.substring(1),"address=f"+EAM.substring(1),"address="+ADDRESS+"%3D",
            "address="+ADDRESS.uppercase(),"address="+ADDRESS.dropLast(1)+"a",
            "address="+BLS.dropLast(1)+"a","address="+EAM.dropLast(1)+"a",
            "address=t01234","address=t2"+ADDRESS.substring(2),"address=t411f"+EAM.substring(5),
            "address=0x81a2b3c4d5e6f70123456789abcdef9876543210",
            "address=t410f74aaaaaaaaaaaaaaaaaaaaaaaaaaaaabvo5mkdi",
            "address=t410faaaaaaaaaaaaaaaaaaaaaaaaaaaaaaabdxsahhy",
            "address=$ADDRESS&address=$ADDRESS","address=$ADDRESS&height=1",
            "address=$ADDRESS&rpcUrl=http%3A%2F%2F127.0.0.1%3A1%2Frpc%2Fv1","address=$ADDRESS&chainId=314159")
        for(q in invalid) assertThat(body(request("$endpoint?$q"))["code"].asInt()).describedAs(q).isEqualTo(501)
        jdbc.update("DELETE FROM white")
        assertThat(body(request("$endpoint?address=$ADDRESS"))["code"].asInt()).isEqualTo(503)
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun `disabled or unapproved server endpoint configuration never contacts node`() {
        val original=properties.filecoinObservation
        try {
            properties.filecoinObservation=original.copy(enabled=false)
            assertConfigurationUnavailable("CALIBRATION_DISABLED")
            val rejects=listOf(original.copy(expectedNetworkName="mainnet"),original.copy(expectedChainId="314"),
                original.copy(expectedNetworkName=""), original.copy(expectedChainId=""),
                original.copy(rpcUrl="https://api.node.glif.io/rpc/v1"),
                original.copy(rpcUrl="https://api.calibration.node.glif.io:444/rpc/v1"),
                original.copy(rpcUrl="http://api.calibration.node.glif.io/rpc/v1"),
                original.copy(rpcUrl="http://localhost:${node.address.port}/rpc/v1"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/rpc/v1?q=1"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/rpc/v1#x"),
                original.copy(rpcUrl="http://@127.0.0.1:${node.address.port}/rpc/v1"),
                original.copy(rpcUrl="http://fixture-user@127.0.0.1:${node.address.port}/rpc/v1"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/rpc/v0/../v1"),
                original.copy(rpcUrl="http://127.0.0.1/rpc/v1"))
            for(config in rejects) {
                properties.filecoinObservation=config
                assertConfigurationUnavailable("CALIBRATION_MISCONFIGURED")
            }
            properties.filecoinObservation=original.copy(rpcUrl="https://api.calibration.node.glif.io/rpc/v1")
            assertThat(catalog("FILECOIN")["filecoinNativeBalanceObservation"].asString()).isEqualTo("CALIBRATION_CONFIGURED_PUBLIC_RPC")
            assertThat(calls).isEmpty()
        } finally {properties.filecoinObservation=original}
    }

    @Test
    fun `slow fixture is rejected without retry or fabricated amount`() {
        reply={m,id->if(m==ACTOR) Thread.sleep(4500);success(m,id)}
        val started=System.nanoTime()
        assertUnobservable()
        assertThat(Duration.ofNanos(System.nanoTime()-started)).isLessThan(Duration.ofSeconds(8))
        assertCalls(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR)
        assertNoWalletRows()
    }

    @Test
    fun `overall observation budget bounds multiple individually responsive calls`() {
        // Each RPC separately responds within its three-second call deadline, but
        // the combined fourth reply exceeds the nine-second observation deadline.
        reply={m,id->Thread.sleep(2400);success(m,id)}
        val started=System.nanoTime()
        assertUnobservable()
        assertThat(Duration.ofNanos(System.nanoTime()-started)).isLessThan(Duration.ofSeconds(12))
        assertCalls(NETWORK,CHAIN,HEAD,LOOKUP)
        // Let the synthetic server finish the timed-out response before another test.
        Thread.sleep(800)
        assertNoWalletRows()
    }

    private fun assertConfigurationUnavailable(expected:String) {
        val result=body(request("$endpoint?address=$ADDRESS"))
        assertThat(result["code"].asInt()).isEqualTo(509)
        assertThat(result["msg"].asString()).doesNotContain("127.0.0.1","fixture-user")
        assertThat(catalog("FILECOIN")["filecoinNativeBalanceObservation"].asString()).isEqualTo(expected)
        assertThat(calls).isEmpty()
    }
    private fun catalog(chain:String):JsonNode {
        val data=data(request("/block_chain/v1/get_chain_capabilities"))
        assertThat(data["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        return data["chains"].toList().single{it["chain"].asString()==chain}
    }
    private fun assertUnobservable() {
        val d=body(request("$endpoint?address=$ADDRESS"))
        assertThat(d["code"].asInt()).isEqualTo(515)
        assertThat(d["data"].asString()).isEmpty()
        assertThat(d["msg"].asString()).doesNotContain("fixture-upstream-error","127.0.0.1")
    }
    private fun assertCalls(vararg expected:String,addr:String=ADDRESS) {
        assertThat(calls.map{it.method}).containsExactly(*expected)
        assertThat(calls.all{it.httpMethod=="POST" && it.path=="/rpc/v1" && it.query==null && !it.credentials}).isTrue()
        assertThat(calls.map{it.id}.toSet()).hasSize(calls.size)
        for(call in calls) {
            val wants=if(call.method in setOf(LOOKUP,ACTOR)) mapper.readTree("""["$addr",$KEYS]""") else mapper.readTree("[]")
            assertThat(call.params).isEqualTo(wants)
        }
    }
    private fun assertNoWalletRows() {
        for(table in listOf("address","deposit","withdraw"))
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM $table",Long::class.java)).isZero()
    }
    private fun data(r:HttpResponse<String>):JsonNode=body(r).also{assertThat(it["code"].asInt()).isEqualTo(200)}["data"]
    private fun body(r:HttpResponse<String>)=mapper.readTree(r.body())
    private fun request(path:String,bearer:String?=token):HttpResponse<String> {
        val req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
        if(bearer!=null) req.header("access_token",bearer)
        return client.send(req.build(),HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        private val mapper=JsonMapper.builder().build()
        // Fixed public hash-derived payload: no private key or account was created.
        private const val ADDRESS="t1zvooz4awlkzml2vgaivkmdtb3pfqcjxdgiavsfq"
        private const val BLS="t3rhwogchz2hybgf3feew6zkmws6yrfvq7tpu2l4ptpaffcm23h74yc5d2bmwkef43s3jmbsicjzjcjjcf5xeq"
        private const val EAM="t410fqgrlhrgv433qci2fm6e2xtpptb3fimqq3yns2oq"
        private const val NETWORK="Filecoin.StateNetworkName"
        private const val CHAIN="eth_chainId"
        private const val HEAD="Filecoin.ChainHead"
        private const val LOOKUP="Filecoin.StateLookupID"
        private const val ACTOR="Filecoin.StateGetActor"
        private const val CID1="bafy2bzacebqwcylbmfqwcylbmfqwcylbmfqwcylbmfqwcylbmfqwcylbmfqwc"
        private const val CID2="bafy2bzacebrgeytcmjrgeytcmjrgeytcmjrgeytcmjrgeytcmjrgeytcmjrge"
        private const val CID3="bafy2bzacebrwgy3dmnrwgy3dmnrwgy3dmnrwgy3dmnrwgy3dmnrwgy3dmnrwg"
        private const val KEYS="""[{"/":"$CID1"},{"/":"$CID2"}]"""
        private val MAX=BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE).toString()
        private data class Call(val method:String,val id:String,val params:JsonNode,val path:String,val httpMethod:String,
                                val query:String?,val credentials:Boolean)
        private data class Reply(val code:Int,val body:String,val location:String?=null,val chunked:Boolean=false)
        private val calls=CopyOnWriteArrayList<Call>()
        private val redirects=AtomicInteger()
        @Volatile private var reply:(String,String)->Reply={m,id->success(m,id)}
        private fun result(id:String,v:String)=Reply(200,"""{"jsonrpc":"2.0","id":"$id","result":$v}""")
        private fun errorReply(id:String,code:Int,message:String)=Reply(200,"""{"jsonrpc":"2.0","id":"$id","error":{"code":$code,"message":"$message"}}""")
        private fun actorJson(amount:String,nonce:String="18446744073709551615",code:String=CID1,head:String=CID3)=
            """{"Balance":$amount,"Nonce":$nonce,"Code":{"/":"$code"},"Head":{"/":"$head"}}"""
        private fun success(m:String,id:String,amount:String=MAX,height:String?="9007199254740993")=when(m) {
            NETWORK -> result(id,"\"calibrationnet\"")
            CHAIN -> result(id,"\"0x4cb2f\"")
            HEAD -> result(id,"""{"Cids":$KEYS${if(height==null)"" else ",\"Height\":$height"}}""")
            LOOKUP -> result(id,"\"t012345\"")
            ACTOR -> result(id,actorJson("\"$amount\""))
            else -> error("Unexpected non-read RPC method")
        }
        private val node=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/") { exchange ->
                exchange.use { ex->
                    if(ex.requestURI.path=="/redirect-target") {
                        redirects.incrementAndGet()
                        ex.sendResponseHeaders(404,-1)
                        return@use
                    }
                    check(ex.requestURI.path=="/rpc/v1")
                    val request=mapper.readTree(ex.requestBody.readAllBytes())
                    check(request["jsonrpc"].asString()=="2.0" && request["id"].isString)
                    val m=request["method"].asString()
                    val id=request["id"].asString()
                    check(m in setOf(NETWORK,CHAIN,HEAD,LOOKUP,ACTOR))
                    calls.add(Call(m,id,request["params"],ex.requestURI.path,ex.requestMethod,ex.requestURI.rawQuery,
                        ex.requestHeaders.containsKey("access_token")||ex.requestHeaders.containsKey("Authorization")||
                            ex.requestHeaders.containsKey("Cookie")))
                    val r=reply(m,id)
                    if(r.location!=null) ex.responseHeaders.set("Location",r.location)
                    ex.responseHeaders.set("Content-Type","application/json")
                    val bytes=r.body.toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(r.code,if(r.chunked) 0 else bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            executor=Executors.newCachedThreadPool{r -> Thread(r,"fil-synthetic-fixture").apply{isDaemon=true}}
            start()
        }
        @DynamicPropertySource @JvmStatic fun props(registry:DynamicPropertyRegistry) {
            registry.add("wallet.filecoin-observation.rpc-url"){"http://127.0.0.1:${node.address.port}/rpc/v1"}
        }
        @AfterAll @JvmStatic fun stopFixture(){node.stop(0);(node.executor as java.util.concurrent.ExecutorService).shutdownNow()}
    }
}
