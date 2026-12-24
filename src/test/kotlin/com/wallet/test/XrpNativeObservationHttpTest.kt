package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.WebApiApplication
import com.wallet.biz.config.WalletProperties
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.address.XrpAddressCreator
import org.consenlabs.tokencore.wallet.address.XrpXAddress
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

/** Actual authenticated HTTP/H2 and local rippled-format replies; no keys or wallets. */
@SpringBootTest(
    classes=[WebApiApplication::class],webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties=[
        "spring.datasource.url=jdbc:h2:mem:xrpobservation;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa","spring.datasource.password=","spring.jpa.hibernate.ddl-auto=create-drop",
        "wallet.scheduler.enabled=false","keystore.enabled=false","wallet.operations.withdraw-enabled=false",
        "wallet.operations.key-export-enabled=false","wallet.deposit-delivery.consumer-id=17",
        "wallet.xrp-observation.enabled=true","wallet.xrp-observation.expected-network-id=1"
    ]
)
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
class XrpNativeObservationHttpTest {
    @LocalServerPort private var port=0
    @Autowired private lateinit var jdbc:JdbcTemplate
    @Autowired private lateinit var properties:WalletProperties
    private val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val endpoint="/block_chain/v1/get_xrp_native_balance"
    private val token="synthetic-xrp-readonly-operator"
    private val reader="synthetic-xrp-restricted-reader"

    @BeforeEach
    fun setup() {
        for(t in listOf("white","user")) jdbc.update("DELETE FROM $t")
        jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
        jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'synthetic-xrp-operator',?),(17,'synthetic-xrp-reader',?)",token,reader)
        calls.clear()
        redirects.set(0)
        reply={m->success(m)}
    }

    @Test
    fun `catalog isolates Testnet observation from all unsupported generic XRP routes`() {
        val xrp=catalog("XRP")
        assertThat(xrp["xrpNativeBalanceObservation"].asString()).isEqualTo("TESTNET_CONFIGURED_LOCAL_FIXTURE")
        for(f in listOf("addressCreationRoute","chainBalanceRoute","chainTransactionHashRoute","chainFeeRecommendationRoute","nativeWithdrawalRoute"))
            assertThat(xrp[f].asBoolean()).describedAs(f).isFalse()
        for(f in listOf("nativeDepositScan","tokenDepositScan","tokenWithdrawalRoute","watchOnlyImport"))
            assertThat(xrp[f].asString()).describedAs(f).isEqualTo("NONE")
        assertThat(catalog("SOLANA")["xrpNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(catalog("SOLANA")["solanaNativeBalanceObservation"].asString()).isEqualTo("NONPRODUCTION_DISABLED")
        assertThat(catalog("COSMOS")["xrpNativeBalanceObservation"].asString()).isEqualTo("NOT_APPLICABLE")
        assertThat(catalog("COSMOS")["osmosisNativeBalanceObservation"].asString()).isEqualTo("TESTNET_DISABLED")
        assertThat(body(request("/block_chain/v1/get_address_balance?chain=XRP&address=$ADDRESS"))["code"].asInt()).isEqualTo(502)
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun `classic network-neutral and tagless Testnet address return same exact validated account root`() {
        assertThat(XrpAddressCreator.decodeClassic(ADDRESS)).isEqualTo(HexFormat.of().parseHex("c8463171dd4825cb1de51ac9e0cda1e0caf05318"))
        val parsed=XrpXAddress.decode(TAGLESS)
        assertThat(parsed.network).isEqualTo(XrpXAddress.Network.TEST_NETWORK)
        assertThat(parsed.classicAddress).isEqualTo(ADDRESS)
        assertThat(parsed.destinationTag == null).isTrue()
        for((addr,type) in listOf(ADDRESS to "CLASSIC_NETWORK_NEUTRAL",TAGLESS to "UNTAGGED_TEST_X_ADDRESS")) {
            calls.clear()
            val resp=request("$endpoint?address=$addr")
            assertThat(resp.statusCode()).isEqualTo(200)
            assertThat(resp.headers().firstValue("cache-control")).hasValue("no-store")
            val d=data(resp)
            assertThat(d["network"].asString()).isEqualTo("XRPL_TESTNET")
            assertThat(d["networkId"].asString()).isEqualTo("1")
            assertThat(d["inputAddress"].asString()).isEqualTo(addr)
            assertThat(d["classicAddress"].asString()).isEqualTo(ADDRESS)
            assertThat(d["addressType"].asString()).isEqualTo(type)
            assertThat(d["accountStatus"].asString()).isEqualTo("ACCOUNT_OBSERVED")
            assertThat(d["balanceScope"].asString()).isEqualTo("ACCOUNT_ROOT_NATIVE_BALANCE")
            assertThat(d["amountBaseUnits"].isString).isTrue()
            assertThat(d["amountBaseUnits"].asString()).isEqualTo(LARGE)
            assertThat(d["displayAmount"].asString()).isEqualTo("9007199254.740993")
            assertThat(d["symbol"].asString()).isEqualTo("XRP")
            assertThat(d["displayExponent"].asInt()).isEqualTo(6)
            assertThat(d["ledgerHash"].asString()).isEqualTo(HASH)
            assertThat(d["ledgerIndex"].asString()).isEqualTo("4294967295")
            assertThat(d["validatedReported"].asBoolean()).isTrue()
            assertThat(d["ledgerAgeAtSelectionSeconds"].asString()).isEqualTo("4")
            assertThat(d["source"].asString()).isEqualTo("LOCAL_TEST_FIXTURE")
            assertCalls(INFO,ACCOUNT)
        }
        assertNoWalletRows()
    }

    @Test
    fun `native zero one drop and protocol maximum remain explicit and exact`() {
        for((a,d) in listOf("0" to "0.000000","1" to "0.000001","100000000000000000" to "100000000000.000000")) {
            calls.clear()
            reply={m->success(m,a)}
            val r=data(request("$endpoint?address=$ADDRESS"))
            assertThat(r["accountStatus"].asString()).isEqualTo("ACCOUNT_OBSERVED")
            assertThat(r["amountBaseUnits"].asString()).isEqualTo(a)
            assertThat(r["displayAmount"].asString()).isEqualTo(d)
            assertCalls(INFO,ACCOUNT)
        }
        assertNoWalletRows()
    }

    @Test
    fun `only typed account absence at exact matching validated ledger has null amount`() {
        reply={m->if(m==ACCOUNT) missing() else success(m)}
        val d=data(request("$endpoint?address=$TAGLESS"))
        assertThat(d["accountStatus"].asString()).isEqualTo("ACCOUNT_NOT_FOUND")
        assertThat(d["amountBaseUnits"].isNull).isTrue()
        assertThat(d["displayAmount"].isNull).isTrue()
        assertThat(d["classicAddress"].asString()).isEqualTo(ADDRESS)
        assertThat(d["ledgerHash"].asString()).isEqualTo(HASH)
        assertThat(d["ledgerIndex"].asString()).isEqualTo("4294967295")
        assertCalls(INFO,ACCOUNT)
        for (bad in listOf(
            missing(error="lgrNotFound",code=21), missing(error="actNotFound",code=21),
            missing().substitute(""" "validated":true """.trim(),""" "validated":false """.trim()),
            missing().substitute(HASH,OTHER_HASH), missing().substitute(ADDRESS,OTHER),
            missing().substitute(""" "ledger_index":4294967295 """.trim(),""" "ledger_index":4294967294 """.trim()),
            missing().substitute(""" "command":"account_info" """.trim(),""" "command":"account_lines" """.trim()),
            missing().substitute(""" "api_version":2 """.trim(),""" "api_version":1 """.trim()),
            missing().substitute(""" "error_code":19 """.trim(),""" "error_code":"19" """.trim()),
            result("""{"status":"error","error":"actNotFound","error_code":19,"account":"$ADDRESS"}"""),
            missing().copy(code=404), missing().substitute(""" "status":"error" """.trim(),""" "status":"success" """.trim())
        )) {
            calls.clear()
            reply={m->if(m==ACCOUNT) bad else success(m)}
            assertUnavailable()
            assertCalls(INFO,ACCOUNT)
        }
        assertNoWalletRows()
    }

    @Test
    fun `wrong network stale unsynced malformed or unverified reference stops before account query`() {
        val base=server()
        val invalid=listOf(
            base.substitute(""" "network_id":1 """.trim(),""" "network_id":0 """.trim()),
            base.substitute(""" "network_id":1 """.trim(),""" "network_id":2 """.trim()),
            base.substitute(""" "network_id":1 """.trim(),""" "network_id":"1" """.trim()),
            base.substitute(""" "network_id":1 """.trim(),""" "network_unknown":1 """.trim()),
            base.substitute(""" "server_state":"full" """.trim(),""" "server_state":"syncing" """.trim()),
            base.substitute(""" "validation_quorum":5 """.trim(),""" "validation_quorum":0 """.trim()),
            base.substitute(""" "age":4 """.trim(),""" "age":121 """.trim()),
            base.substitute(""" "age":4 """.trim(),""" "age":-1 """.trim()),
            base.substitute(""" "age":4 """.trim(),""" "age":"4" """.trim()),
            base.substitute(""" "seq":4294967295 """.trim(),""" "seq":4294967296 """.trim()),
            base.substitute(""" "seq":4294967295 """.trim(),""" "seq":0 """.trim()),
            base.substitute(""" "seq":4294967295 """.trim(),""" "seq":"10" """.trim()),
            base.substitute(HASH,"0".repeat(64)),
            base.substitute(HASH,"malformed"),
            base.substitute("validated_ledger","closed_ledger"),
            base.substitute(""" "network_id":1 """.trim(),""" "network_id":1,"amendment_blocked":true """.trim()),
            base.substitute(""" "network_id":1 """.trim(),""" "network_id":1,"network_id":0 """.trim()),
            result("""{"status":"success","info":null}"""),
            result("""{"status":"error","error":"actNotFound","error_code":19}""")
        )
        for(bad in invalid) {
            calls.clear()
            reply={m->if(m==INFO) bad else success(m)}
            assertUnavailable()
            assertCalls(INFO)
        }
        assertNoWalletRows()
    }

    @Test
    fun `invalid amount account type or ledger response never reports guessed balance`() {
        val invalidAmounts=listOf("-1","01","+1","1.0","1e3"," 1","","100000000000000001","9".repeat(100))
        val normal=account(LARGE)
        val invalid=invalidAmounts.map { account(it) } + listOf(
            normal.substitute(""" "Balance":"$LARGE" """.trim(),""" "Balance":1 """.trim()),
            normal.substitute(""" "Balance":"$LARGE" """.trim(),""" "Balance":null """.trim()),
            normal.substitute(""" "Balance":"$LARGE" """.trim(),""" "Balance":"0","Balance":"1" """.trim()),
            normal.substitute(ADDRESS,OTHER),normal.substitute("AccountRoot","Offer"),
            normal.substitute(HASH,OTHER_HASH),
            normal.substitute(""" "ledger_index":4294967295 """.trim(),""" "ledger_index":4294967294 """.trim()),
            normal.substitute(""" "ledger_index":4294967295 """.trim(),""" "ledger_index":"4294967295" """.trim()),
            normal.substitute(""" "validated":true """.trim(),""" "validated":false """.trim()),
            normal.substitute(""" "validated":true """.trim(),""" "validated":"true" """.trim()),
            normal.substitute("validated","validated_missing"),
            normal.substitute("ledger_hash","other_hash"),
            normal.substitute("ledger_index","ledger_current_index"),
            normal.substitute(""" "validated":true """.trim(),""" "validated":true,"ledger_current_index":2 """.trim()),
            normal.substitute(""" "status":"success" """.trim(),""" "status":"success","error":"foo","error_code":19 """.trim()),
            normal.copy(body=normal.body+"{}"),
            normal.copy(body="""{"result":null}"""),
            normal.copy(body="""{"result":{"status":"success"},"error":null}"""),
            Reply(302,"",location="/redirect-target"),Reply(503,"fixture-upstream-error"),
            Reply(200,"x".repeat(70000)),Reply(200,"x".repeat(70000),chunked=true),
            normal.substitute(""" "status":"success" """.trim(),""" "status":"success","warning":"load" """.trim()),
            normal.substitute(""" "status":"success" """.trim(),""" "status":"success","forwarded":true """.trim()),
            normal.substitute(""" "status":"success" """.trim(),""" "status":"success","warnings":[{"id":1002}] """.trim())
        )
        for(bad in invalid) {
            calls.clear()
            reply={m->if(m==ACCOUNT) bad else success(m)}
            assertUnavailable()
            assertCalls(INFO,ACCOUNT)
        }
        assertThat(redirects.get()).isZero()
        assertNoWalletRows()
    }

    @Test
    fun `tag zero max unsigned tag and mainnet X are rejected before network along with authorization failures`() {
        assertThat(XrpXAddress.decode(TAG_ZERO).destinationTag).isEqualTo(0L)
        assertThat(XrpXAddress.decode(TAG_MAX).destinationTag).isEqualTo(4294967295L)
        assertThat(XrpXAddress.decode(MAINNET).network).isEqualTo(XrpXAddress.Network.MAINNET)
        assertThat(body(request("$endpoint?address=$ADDRESS",null))["code"].asInt()).isNotEqualTo(200)
        assertThat(request("$endpoint?address=$ADDRESS",reader).statusCode()).isEqualTo(403)
        val invalid=listOf("","address=","address=$TAG_ZERO","address=$TAG_MAX","address=$MAINNET",
            "address=$TAG_ONE","address="+ADDRESS.dropLast(1)+"a","address="+TAGLESS.dropLast(1)+"a",
            "address="+ADDRESS.lowercase(),"address=$ADDRESS%20","address=$ADDRESS&address=$ADDRESS",
            "address=$ADDRESS&tag=0","address=$ADDRESS&destinationTag=0",
            "address=$ADDRESS&ledger_index=validated","address=$ADDRESS&chainId=1",
            "address=$ADDRESS&rpcUrl=http%3A%2F%2F127.0.0.1%3A1%2F")
        for(q in invalid) assertThat(body(request("$endpoint?$q"))["code"].asInt()).describedAs(q).isEqualTo(501)
        jdbc.update("DELETE FROM white")
        assertThat(body(request("$endpoint?address=$ADDRESS"))["code"].asInt()).isEqualTo(503)
        assertThat(calls).isEmpty()
        assertNoWalletRows()
    }

    @Test
    fun `only the fixed explicit Testnet configuration or literal fixture is allowed`() {
        val original=properties.xrpObservation
        try {
            properties.xrpObservation=original.copy(enabled=false)
            assertConfigUnavailable("TESTNET_DISABLED")
            val rejects=listOf(original.copy(expectedNetworkId="0"),original.copy(expectedNetworkId="2"),
                original.copy(expectedNetworkId=""),original.copy(expectedNetworkId="01"),
                original.copy(rpcUrl="https://s.devnet.rippletest.net:51234/"),
                original.copy(rpcUrl="https://s1.ripple.com:51234/"),
                original.copy(rpcUrl="https://s.altnet.rippletest.net/"),
                original.copy(rpcUrl="http://s.altnet.rippletest.net:51234/"),
                original.copy(rpcUrl="https://s.altnet.rippletest.net:51234/other"),
                original.copy(rpcUrl="http://localhost:${node.address.port}/"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/?q=1"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/#x"),
                original.copy(rpcUrl="http://@127.0.0.1:${node.address.port}/"),
                original.copy(rpcUrl="http://fixture-user@127.0.0.1:${node.address.port}/"),
                original.copy(rpcUrl="http://127.0.0.1:${node.address.port}/a/../"),
                original.copy(rpcUrl="http://127.0.0.1/"))
            for(p in rejects) {
                properties.xrpObservation=p
                assertConfigUnavailable("TESTNET_MISCONFIGURED")
            }
            properties.xrpObservation=original.copy(rpcUrl="https://s.altnet.rippletest.net:51234/")
            assertThat(catalog("XRP")["xrpNativeBalanceObservation"].asString()).isEqualTo("TESTNET_CONFIGURED_PUBLIC_RPC")
            assertThat(calls).isEmpty()
        } finally {properties.xrpObservation=original}
    }

    @Test
    fun `RPC timeout and total deadline never retry or invent data`() {
        reply={m->if(m==ACCOUNT) Thread.sleep(4500);success(m)}
        val started=System.nanoTime()
        assertUnavailable()
        assertThat(Duration.ofNanos(System.nanoTime()-started)).isLessThan(Duration.ofSeconds(7))
        assertCalls(INFO,ACCOUNT)
        calls.clear()
        reply={m->Thread.sleep(2700);success(m)}
        val total=System.nanoTime()
        assertUnavailable()
        assertThat(Duration.ofNanos(System.nanoTime()-total)).isLessThan(Duration.ofSeconds(8))
        assertCalls(INFO,ACCOUNT)
        assertNoWalletRows()
    }

    private fun assertConfigUnavailable(expected:String) {
        val d=body(request("$endpoint?address=$ADDRESS"))
        assertThat(d["code"].asInt()).isEqualTo(509)
        assertThat(d["msg"].asString()).doesNotContain("127.0.0.1","fixture-user")
        assertThat(catalog("XRP")["xrpNativeBalanceObservation"].asString()).isEqualTo(expected)
        assertThat(calls).isEmpty()
    }
    private fun catalog(chain:String):JsonNode {
        val d=data(request("/block_chain/v1/get_chain_capabilities"))
        assertThat(d["liveVerification"].asString()).isEqualTo("NOT_PERFORMED")
        return d["chains"].toList().single{it["chain"].asString()==chain}
    }
    private fun assertUnavailable() {
        val d=body(request("$endpoint?address=$ADDRESS"))
        assertThat(d["code"].asInt()).isEqualTo(515)
        assertThat(d["data"].asString()).isEmpty()
        assertThat(d["msg"].asString()).doesNotContain("fixture-upstream-error","127.0.0.1")
    }
    private fun assertCalls(vararg expected:String) {
        assertThat(calls.map{it.method}).containsExactly(*expected)
        assertThat(calls.all{it.httpMethod=="POST" && it.path=="/" && it.query==null && !it.credentials}).isTrue()
        for(c in calls) {
            val wanted=if(c.method==INFO) mapper.readTree("""[{"api_version":2}]""")
            else mapper.readTree("""[{"api_version":2,"account":"$ADDRESS","ledger_hash":"$HASH"}]""")
            assertThat(c.params).isEqualTo(wanted)
        }
    }
    private fun assertNoWalletRows() {
        for(t in listOf("address","deposit","withdraw"))
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM $t",Long::class.java)).isZero()
    }
    private fun data(r:HttpResponse<String>):JsonNode=body(r).also{assertThat(it["code"].asInt()).isEqualTo(200)}["data"]
    private fun body(r:HttpResponse<String>)=mapper.readTree(r.body())
    private fun request(path:String,bearer:String?=token):HttpResponse<String> {
        val r=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(12))
        if(bearer!=null) r.header("access_token",bearer)
        return client.send(r.build(),HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        private val mapper=JsonMapper.builder().build()
        // Fixed public hash-derived AccountID; not a key or wallet.
        private const val ADDRESS="rKExN7L9Qi5bu5eebADnpepFMpxCYAD9gC"
        private const val TAGLESS="TVQZ1tSLCL8gMXS6iDZaCMXMDbmtiJNUEUiNH4G4XMU67MC"
        private const val TAG_ZERO="TVQZ1tSLCL8gMXS6iDZaCMXMDbmtiJKpSVJqxxgKMDir399"
        private const val TAG_ONE="TVQZ1tSLCL8gMXS6iDZaCMXMDbmtiJKsXyN1TtWS2zSPUav"
        private const val TAG_MAX="TVQZ1tSLCL8gMXS6iDZaCMXMDbmtiJPidmmSuj2hcVFahkc"
        private const val MAINNET="XVVsT8HMoPNevrga2QFKmMmSkwEaL52wJptmy6pqvjxsuzK"
        private const val OTHER="rSyntheticMismatchedAccount"
        private const val INFO="server_info"
        private const val ACCOUNT="account_info"
        private const val HASH="0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        private const val OTHER_HASH="FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210"
        private const val LARGE="9007199254740993"
        private data class Call(val method:String,val params:JsonNode,val httpMethod:String,val path:String,val query:String?,val credentials:Boolean)
        private data class Reply(val code:Int,val body:String,val location:String?=null,val chunked:Boolean=false) {
            fun substitute(from:String,to:String):Reply {
                check(body.contains(from)) { "Bad fixture substitution: $from" }
                return copy(body=body.replace(from,to))
            }
        }
        private val calls=CopyOnWriteArrayList<Call>()
        private val redirects=AtomicInteger()
        @Volatile private var reply:(String)->Reply={m->success(m)}
        private fun result(v:String)=Reply(200,"""{"result":$v}""")
        private fun server()=result("""{"status":"success","info":{"network_id":1,"server_state":"full","validation_quorum":5,"validated_ledger":{"seq":4294967295,"hash":"$HASH","age":4}}}""")
        private fun account(amount:String)=result("""{"status":"success","ledger_hash":"$HASH","ledger_index":4294967295,"validated":true,"account_data":{"Account":"$ADDRESS","LedgerEntryType":"AccountRoot","Balance":"$amount"}}""")
        private fun missing(error:String="actNotFound",code:Int=19)=result("""{"status":"error","error":"$error","error_code":$code,"account":"$ADDRESS","ledger_hash":"$HASH","ledger_index":4294967295,"validated":true,"request":{"command":"account_info","api_version":2,"account":"$ADDRESS","ledger_hash":"$HASH"}}""")
        private fun success(m:String,amount:String=LARGE)=when(m){INFO->server();ACCOUNT->account(amount);else->error("Unexpected method")}
        private val node=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply{
            createContext("/"){ exchange->
                exchange.use{ex->
                    if(ex.requestURI.path=="/redirect-target"){
                        redirects.incrementAndGet()
                        ex.sendResponseHeaders(404,-1)
                        return@use
                    }
                    check(ex.requestURI.path=="/")
                    val data=mapper.readTree(ex.requestBody.readAllBytes())
                    val m=data["method"].asString()
                    check(m in setOf(INFO,ACCOUNT) && data.size()==2 && data["params"].isArray && data["params"].size()==1)
                    calls.add(Call(m,data["params"],ex.requestMethod,ex.requestURI.path,ex.requestURI.rawQuery,
                        ex.requestHeaders.containsKey("access_token")||ex.requestHeaders.containsKey("Authorization")||
                            ex.requestHeaders.containsKey("Cookie")))
                    val r=reply(m)
                    if(r.location!=null) ex.responseHeaders.set("Location",r.location)
                    ex.responseHeaders.set("Content-Type","application/json")
                    val bytes=r.body.toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(r.code,if(r.chunked)0 else bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            executor=Executors.newCachedThreadPool{r->Thread(r,"xrp-synthetic-fixture").apply{isDaemon=true}}
            start()
        }
        @DynamicPropertySource @JvmStatic fun props(registry:DynamicPropertyRegistry){
            registry.add("wallet.xrp-observation.rpc-url"){"http://127.0.0.1:${node.address.port}/"}
        }
        @AfterAll @JvmStatic fun stop(){node.stop(0);(node.executor as java.util.concurrent.ExecutorService).shutdownNow()}
    }
}
