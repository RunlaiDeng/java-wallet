package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.*
import java.nio.file.Files
import java.nio.file.Path
import java.math.BigInteger
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.springframework.core.io.FileSystemResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator

private const val LAB_NETWORK = "eip155:11155111"
private const val LAB_ACCOUNT = "0x0000000000000000000000000000000000000001"
private const val LAB_OTHER_ACCOUNT = "0x0000000000000000000000000000000000000004"
private const val LAB_DEST = "0x0000000000000000000000000000000000000002"
private const val LAB_TOKEN = "0x0000000000000000000000000000000000000003"
private val LAB_NONCE = BigInteger("9007199254740993")
private val LAB_VALUE = BigInteger.ONE.shiftLeft(128).add(BigInteger.ONE)
private val LAB_GAS = 21_000.toBigInteger()
private val LAB_PRICE = BigInteger("40000000000")
private val LAB_FEE = LAB_PRICE.multiply(LAB_GAS)

internal fun exposureProps() = WalletProperties().apply {
    operations.durableEvm = true
    tokencore.ethereumChainId = "11155111"
}
internal fun mysqlExposureSource(): DriverManagerDataSource {
    val id = System.getenv("GITHUB_RUN_ID")
    val pw = System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD")
    check(System.getenv("GITHUB_ACTIONS") == "true" && id != null && id.matches(Regex("[0-9]+")))
    check(pw != null && pw.matches(Regex("[a-f0-9]{48}")))
    return DriverManagerDataSource("jdbc:mysql://127.0.0.1:13306/wallet_outbound_exposure_$id?sslMode=REQUIRED&connectTimeout=10000&socketTimeout=15000","wallet",pw)
}

internal class ExposureDbFixture(dir: Path) : AutoCloseable {
    // Production builds have no fixture mode. A non-CI run explicitly skips
    // these tests rather than attempting to provision their restricted lab DB.
    init { assumeTrue(System.getenv("GITHUB_ACTIONS") == "true" && System.getenv("GITHUB_RUN_ID")?.matches(Regex("[0-9]+")) == true) }
    val mysql = System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD") != null
    val source = if (mysql) mysqlExposureSource() else DriverManagerDataSource(
        "jdbc:h2:file:${dir.resolve("wallet-exposure-research").toAbsolutePath()};DB_CLOSE_DELAY=0;LOCK_TIMEOUT=10000","sa","")
    private val anchor = if (mysql) null else source.connection.also { c -> c.createStatement().use { it.execute("SET MODE MySQL") } }
    val jdbc = JdbcTemplate(source)
    init {
        ResourceDatabasePopulator(
            FileSystemResource("db/migrations/2026-12-22-outbound-ledger.sql"),
            FileSystemResource("db/migrations/2026-12-22-outbound-daily-budget.sql"),
            FileSystemResource("db/migrations/2026-12-22-evm-outbound-lane.sql"),
            FileSystemResource("db/research/evm-exposure-fixture.sql")
        ).execute(source)
        for (table in listOf("wallet_outbound_evm_exposure","wallet_outbound_evm_research_origin","wallet_outbound_evm_lane",
            "wallet_outbound_day_hold","wallet_outbound_day_budget","wallet_outbound_reservation","wallet_outbound_intent"))
            jdbc.update("DELETE FROM $table")
    }
    fun engine(props: WalletProperties = exposureProps()) = EvmDurableCoordinator.forExposureFixture(source,props)
    fun count(table: String): Int = requireNotNull(jdbc.queryForObject("SELECT COUNT(*) FROM $table",Int::class.java))
    fun word(column: String): BigInteger = BigInteger(1,jdbc.queryForObject("SELECT $column FROM wallet_outbound_evm_exposure",ByteArray::class.java)!!)
    fun binary(column: String): String? = jdbc.queryForObject("SELECT $column FROM wallet_outbound_evm_exposure",ByteArray::class.java)?.decodeToString()
    fun hex(column: String): String = java.util.HexFormat.of().formatHex(
        jdbc.queryForObject("SELECT $column FROM wallet_outbound_evm_exposure",ByteArray::class.java)!!)
    override fun close() { anchor?.close() }
}

private fun native() = EvmExposurePlan.fromTerms(LAB_DEST,LAB_VALUE,LAB_PRICE,LAB_GAS,"0x")
private fun token() = EvmExposurePlan.fromTerms(LAB_TOKEN,BigInteger.ZERO,LAB_PRICE,LAB_GAS,
    "0xa9059cbb"+"0".repeat(24)+LAB_DEST.substring(2)+LAB_VALUE.toString(16).padStart(64,'0'))
private fun available(plan: EvmExposurePlan) = EvmPendingExposureBalance(
    plan.nativePrincipalWei.add(plan.maximumFeeWei),plan.tokenPrincipalUnits)
private fun scope(key: String) = EvmSpendAuthority.withdrawal(19,key)
private fun runFixture(engine:EvmDurableCoordinator, key:String, plan:EvmExposurePlan = native(),
                       account:String = LAB_ACCOUNT, observed:EvmPendingExposureBalance = available(plan),
                       outcome:ExposureFixtureOutcome = ExposureFixtureOutcome.SYNTHETIC_ACK,
                       day:DailyOutboundBudget.Limit? = null) =
    engine.executeExposureFixture(scope(key),account,"synthetic-wallet",plan,day,{ LAB_NONCE },{ observed },outcome)

@Execution(ExecutionMode.SAME_THREAD)
class EvmExposureResearchTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `native exact bound is stored atomically with signing and one wei short instead cancels`() {
        ExposureDbFixture(temp).use { f ->
            val plan=native()
            val total=LAB_VALUE.add(LAB_FEE)
            val day=DailyOutboundBudget.Limit("native", LAB_VALUE, LAB_VALUE)
            val short=assertThrows<BizException>{runFixture(f.engine(),"short",plan,observed=EvmPendingExposureBalance(total.subtract(BigInteger.ONE)),day=day)}
            assertThat(short.code).isEqualTo(512)
            assertThat(f.count("wallet_outbound_evm_exposure")).isZero()
            assertThat(f.engine().status(scope("short"),LAB_NETWORK)?.phase).isEqualTo("CANCELLED_PRE_SIGN")
            assertThat(f.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane",String::class.java)).isNull()
            assertThrows<ExposureFixtureStopped> {
                runFixture(f.engine(),"exact",plan,day=day,outcome=ExposureFixtureOutcome.STOP_WITHOUT_SIGNING)
            }
            assertThat(f.engine().status(scope("exact"),LAB_NETWORK)?.phase).isEqualTo("SIGNING")
            assertThat(f.word("native_principal_wei")).isEqualTo(LAB_VALUE)
            assertThat(f.word("native_max_fee_wei")).isEqualTo(LAB_FEE)
            assertThat(f.word("gas_price_wei")).isEqualTo(LAB_PRICE)
            assertThat(f.word("gas_limit")).isEqualTo(LAB_GAS)
            assertThat(f.binary("network_ref")).isEqualTo(LAB_NETWORK)
            assertThat(f.binary("nonce_ref")).isEqualTo(LAB_NONCE.toString())
            assertThat(f.binary("account_ref")).isEqualTo(LAB_ACCOUNT)
            assertThat(f.binary("tx_to")).isEqualTo(LAB_DEST)
            // Independent OpenSSL KECCAK-256 of an empty byte sequence.
            assertThat(f.hex("calldata_hash")).isEqualTo("c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470")
            assertThat(f.binary("token_contract")).isNull()
            assertThat(f.binary("tx_ref")).isNull()
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM wallet_outbound_evm_exposure e JOIN wallet_outbound_intent i ON e.intent_id=i.intent_id AND e.fingerprint=i.fingerprint",Int::class.java)).isEqualTo(1)
            assertThat(BigInteger(1,f.jdbc.queryForObject("SELECT used_amount FROM wallet_outbound_day_budget",ByteArray::class.java)!!)).isEqualTo(LAB_VALUE)
        }
    }

    @Test
    fun `token and native maximum fee are distinct and each one unit short rejects`() {
        ExposureDbFixture(temp).use { f ->
            val plan=token()
            for ((i,sample) in listOf(EvmPendingExposureBalance(LAB_FEE.subtract(BigInteger.ONE),LAB_VALUE),
                EvmPendingExposureBalance(LAB_FEE,LAB_VALUE.subtract(BigInteger.ONE))).withIndex()) {
                assertThat(assertThrows<BizException> { runFixture(f.engine(),"token-short-$i",plan,observed=sample) }.code).isEqualTo(512)
            }
            assertThat(f.count("wallet_outbound_evm_exposure")).isZero()
            assertThrows<ExposureFixtureStopped>{runFixture(f.engine(),"token-exact",plan,outcome=ExposureFixtureOutcome.STOP_WITHOUT_SIGNING)}
            assertThat(f.word("native_principal_wei")).isZero()
            assertThat(f.word("native_max_fee_wei")).isEqualTo(LAB_FEE)
            assertThat(f.word("token_principal_units")).isEqualTo(LAB_VALUE)
            assertThat(f.binary("token_contract")).isEqualTo(LAB_TOKEN)
            assertThat(f.binary("token_recipient")).isEqualTo(LAB_DEST)
            assertThat(f.binary("tx_to")).isEqualTo(LAB_TOKEN)
            // Independent OpenSSL KECCAK-256 of the exact 68-byte synthetic transfer ABI.
            assertThat(f.hex("calldata_hash")).isEqualTo("a4a38fc3d3f896982149c2c8e226b0b526f74174107e1ea3d20ceb2c889949b1")
            assertThat(f.count("wallet_outbound_day_hold")).isZero()
            assertThat(assertThrows<BizException> { f.engine().executeExposureFixture(scope("bad-cap"),LAB_OTHER_ACCOUNT,
                "synthetic-wallet",plan,DailyOutboundBudget.Limit("native",LAB_VALUE,LAB_VALUE),{ LAB_NONCE },{ available(plan) },
                ExposureFixtureOutcome.SYNTHETIC_ACK) }.message).contains("native withdrawal principal")
        }
    }

    @Test
    fun `monetary overflow and nonstandard payload are not valid exposure plans`() {
        val max = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE)
        assertThrows<BizException>{EvmExposurePlan.fromTerms(LAB_DEST,max,LAB_PRICE,LAB_GAS,"0x")}
        assertThrows<BizException>{EvmExposurePlan.fromTerms(LAB_DEST,LAB_VALUE,max,LAB_GAS,"0x")}
        assertThrows<BizException>{EvmExposurePlan.fromTerms(LAB_TOKEN,BigInteger.ZERO,LAB_PRICE,LAB_GAS,"0xa9059cbb")}
        assertThrows<BizException>{EvmExposurePlan.fromTerms(LAB_TOKEN,BigInteger.ONE,LAB_PRICE,LAB_GAS,token().calldata)}
    }

    @Test
    fun `rollback after insert cannot leave exposure or begin signing and same immutable intent can recheck`() {
        ExposureDbFixture(temp).use { f ->
            // Fail the actual phase UPDATE after the INSERT. Both must roll back.
            f.jdbc.execute("ALTER TABLE wallet_outbound_intent ADD CONSTRAINT fixture_no_signing CHECK (phase <> 'SIGNING')")
            try {
                assertThrows<Exception> { runFixture(f.engine(),"rollback",outcome=ExposureFixtureOutcome.STOP_WITHOUT_SIGNING) }
                assertThat(f.count("wallet_outbound_evm_exposure")).isZero()
                assertThat(f.engine().status(scope("rollback"),LAB_NETWORK)?.phase).isEqualTo("RESERVED")
                assertThat(f.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane",String::class.java)).isNotNull()
            } finally {
                f.jdbc.execute(if(f.mysql) "ALTER TABLE wallet_outbound_intent DROP CHECK fixture_no_signing"
                    else "ALTER TABLE wallet_outbound_intent DROP CONSTRAINT fixture_no_signing")
            }
            assertThrows<ExposureFixtureStopped> { runFixture(f.engine(),"rollback",outcome=ExposureFixtureOutcome.STOP_WITHOUT_SIGNING) }
            assertThat(f.count("wallet_outbound_evm_exposure")).isEqualTo(1)
            assertThat(f.engine().status(scope("rollback"),LAB_NETWORK)?.phase).isEqualTo("SIGNING")
        }
    }

    @Test
    fun `synthetic ACK and reorg retain single exposure and lane even for higher nonce and other asset`() {
        ExposureDbFixture(temp).use { f ->
            val first=runFixture(f.engine(),"acked")
            assertThat(first.replay).isFalse()
            assertThat(runFixture(f.engine(),"acked")).isEqualTo(EvmSubmission(first.hash,true))
            assertThat(f.binary("tx_ref")).isEqualTo(first.hash.removePrefix("0x"))
            val id=f.jdbc.queryForObject("SELECT intent_id FROM wallet_outbound_evm_exposure",String::class.java)!!
            val ledger=f.engine().exposureFixtureLedger()
            assertThat(f.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane",String::class.java)).isEqualTo(id)
            assertThat(f.jdbc.queryForObject("SELECT floor_nonce FROM wallet_outbound_evm_lane",ByteArray::class.java)!!.decodeToString()).isEqualTo(LAB_NONCE.add(BigInteger.ONE).toString())
            val verifiedBlock="0x"+"a1".repeat(32)
            ledger.observeInBlock(id,first.hash,verifiedBlock)
            ledger.confirm(id,verifiedBlock)
            ledger.markReorged(id,verifiedBlock)
            val plan=token()
            assertThrows<BizException> {
                f.engine().executeExposureFixture(EvmSpendAuthority.queue(3,EvmSpendAuthority.QueueKind.SWEEP_TOKEN),LAB_ACCOUNT,
                    "synthetic-wallet",plan,null,{ LAB_NONCE.add(BigInteger.ONE) },{ available(plan) },ExposureFixtureOutcome.SYNTHETIC_ACK)
            }
            assertThrows<OutboundLedger.Conflict> { ledger.cancelBeforeSigning(id) }
            assertThat(f.count("wallet_outbound_evm_exposure")).isEqualTo(1)
            assertThat(f.word("native_principal_wei")).isEqualTo(LAB_VALUE)
            assertThat(f.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane",String::class.java)).isEqualTo(id)
            assertThrows<BizException> { runFixture(f.engine(),"acked") } // reorg is not a successful replay
        }
    }

    @Test
    fun `synthetic unknown persists exposure and signed hash across new sessions`() {
        ExposureDbFixture(temp).use { f ->
            assertThrows<BizException>{runFixture(f.engine(),"unknown",outcome=ExposureFixtureOutcome.SYNTHETIC_UNKNOWN)}
            assertThat(f.engine().status(scope("unknown"),LAB_NETWORK)?.phase).isEqualTo("UNKNOWN")
            assertThat(f.binary("tx_ref")).isNotNull()
            assertThrows<BizException>{runFixture(f.engine(),"unknown")}
            assertThrows<BizException>{runFixture(f.engine(),"blocked")}
            assertThat(f.count("wallet_outbound_evm_exposure")).isEqualTo(1)
        }
    }

    @Test
    fun `old unknown history missing schema ordinary mode and non-fixture database cannot enter exposure`() {
        ExposureDbFixture(temp).use { f ->
            assertThrows<BizException> { EvmDurableCoordinator(f.source,exposureProps()).verifyDurableSchema() }
            assertThrows<BizException> { f.engine().checkFixtureMode(false) }
            // The normal gateway receives the same coordinator bean; refuse before RPC.
            val ordinary=EvmDurableCoordinator(f.source,WalletProperties())
            assertThrows<BizException>{ ordinary.checkFixtureMode(false) }
            assertThrows<Exception>{EvmDurableCoordinator.forExposureFixture(
                DriverManagerDataSource("jdbc:h2:mem:not-the-lab","sa",""),exposureProps())}
            assertThrows<Exception>{EvmDurableCoordinator.forExposureFixture(f.source,WalletProperties())}
            val old=OutboundLedger(f.jdbc,DataSourceTransactionManager(f.source))
            old.open("operator:19",LAB_NETWORK,"pre-existing",OutboundLedger.Purpose.WITHDRAW,"12".repeat(32))
            assertThrows<OutboundLedger.Conflict>{f.engine()}
            f.jdbc.update("DELETE FROM wallet_outbound_intent")
            f.jdbc.execute("DROP TABLE wallet_outbound_evm_exposure")
            assertThrows<Exception>{f.engine()}
        }
    }

    @Test
    fun `same-key workers cannot duplicate exposure while different key cannot pass`() {
        ExposureDbFixture(temp).use { f ->
            val start=CountDownLatch(1)
            val pool=Executors.newFixedThreadPool(2)
            try {
                val workers=(1..2).map { pool.submit(Callable {
                    check(start.await(5,TimeUnit.SECONDS))
                    runCatching { runFixture(f.engine(),"same") }
                }) }
                start.countDown()
                val outcomes=workers.map { it.get(20,TimeUnit.SECONDS) }
                assertThat(outcomes.mapNotNull { it.getOrNull() }.count { !it.replay }).isEqualTo(1)
                assertThat(f.count("wallet_outbound_evm_exposure")).isEqualTo(1)
                assertThrows<BizException>{runFixture(f.engine(),"another")}
            } finally { pool.shutdownNow() }
        }
    }

    @Test
    fun `a stopped independent worker cannot release monetary exposure on restart`() {
        ExposureDbFixture(temp).use { f ->
            if (!f.mysql) {
                assertThrows<ExposureFixtureStopped>{runFixture(f.engine(),"crash",outcome=ExposureFixtureOutcome.STOP_WITHOUT_SIGNING)}
                assertThrows<BizException>{runFixture(f.engine(),"after-crash")}
                assertThrows<BizException>{runFixture(f.engine(),"crash")}
            } else {
                val marker=Files.createDirectory(temp.resolve("exposure-worker"))
                val worker=fork("stop",marker)
                try {
                    val expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
                    while (!Files.exists(marker.resolve("held"))) {
                        check(worker.isAlive && System.nanoTime()<expires)
                        Thread.sleep(15)
                    }
                    assertThat(f.engine().status(scope("crash"),LAB_NETWORK)?.phase).isEqualTo("SIGNING")
                    assertThat(f.count("wallet_outbound_evm_exposure")).isEqualTo(1)
                } finally {
                    worker.destroyForcibly()
                    check(worker.waitFor(15,TimeUnit.SECONDS))
                }
                for (action in listOf("other","same")) {
                    val next=fork(action,marker)
                    check(next.waitFor(30,TimeUnit.SECONDS))
                    val out=next.inputStream.bufferedReader().readLines()
                    assertThat(next.exitValue()).withFailMessage(out.joinToString("\n")).isZero()
                    assertThat(out).contains("BLOCKED").doesNotContain("ACK")
                }
            }
            assertThat(f.count("wallet_outbound_evm_exposure")).isEqualTo(1)
            assertThat(f.engine().status(scope("crash"),LAB_NETWORK)?.phase).isEqualTo("SIGNING")
        }
    }

    private fun fork(action:String,marker:Path): Process {
        val cp=checkNotNull(System.getProperty("wallet.fixture.test.classpath"))
        return ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",cp,
            ExposureFixtureWorker::class.java.name,action,marker.toString()).redirectErrorStream(true).start()
    }
}

object ExposureFixtureWorker {
    @JvmStatic
    fun main(args:Array<String>) {
        val engine=EvmDurableCoordinator.forExposureFixture(mysqlExposureSource(),exposureProps())
        when(args[0]) {
            "stop" -> {
                try { runFixture(engine,"crash",outcome=ExposureFixtureOutcome.STOP_WITHOUT_SIGNING) }
                catch (_: ExposureFixtureStopped) {
                    val marker=Path.of(args[1]); check(marker.fileName.toString()=="exposure-worker")
                    Files.createFile(marker.resolve("held"))
                    Thread.sleep(30_000)
                    error("Parent must terminate stopped worker")
                }
                error("Stopped fixture cannot return")
            }
            "other","same" -> try {
                runFixture(engine,if(args[0]=="same") "crash" else "after-crash")
                println("ACK")
            } catch (_: BizException) { println("BLOCKED") }
            else -> error("Invalid fixture action")
        }
    }
}
