package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.DailyOutboundBudget
import com.wallet.biz.outbound.EvmDurableCoordinator
import com.wallet.biz.outbound.EvmSignedEnvelope
import com.wallet.biz.outbound.EvmSpendAuthority
import com.wallet.biz.outbound.EvmSubmission
import com.wallet.biz.outbound.OutboundLedger
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.springframework.core.io.FileSystemResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator

private const val NETWORK = "eip155:11155111"
private const val ACCOUNT = "0x0000000000000000000000000000000000000001"
private val digest = "0x" + "31".repeat(32)
private val block = "0x" + "42".repeat(32)

/** No RPC or signer exists here; MySQL workers use only the CI-owned throwaway database. */
@Execution(ExecutionMode.SAME_THREAD)
class EvmDurableCoordinatorTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `operator replay validates exact intent and native daily budget is atomic across actors`() {
        DurableFixture(temp).use { db ->
            val first = EvmSpendAuthority.withdrawal(1, "same")
            val second = EvmSpendAuthority.withdrawal(2, "same")
            val limit = DailyOutboundBudget.Limit("native", BigInteger.TWO, BigInteger.valueOf(3))
            val engine = db.engine()
            assertThat(execute(engine, first, "2", 7, limit)).isEqualTo(EvmSubmission(digest, false))
            assertThat(execute(db.engine(), first, "2", 999, limit, noSigner = true)).isEqualTo(EvmSubmission(digest, true))
            assertThat(assertThrows<BizException> { execute(db.engine(), first, "3", 8, limit, noSigner = true) }.message)
                .contains("different intent")
            assertThat(assertThrows<BizException> { execute(db.engine(), second, "2", 8, limit, noSigner = true) }.message)
                .contains("Daily amount budget")
            val used = db.jdbc.queryForObject("SELECT used_amount FROM wallet_outbound_day_budget", ByteArray::class.java)!!
            assertThat(BigInteger(1, used)).isEqualTo(BigInteger.TWO)
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isNull()
        }
    }

    @Test
    fun `an acknowledgment committed during a failed balance check still replays without signing again`() {
        DurableFixture(temp).use { db ->
            val authority = EvmSpendAuthority.withdrawal(11, "preflight-race")
            val replay = db.engine().execute(authority, NETWORK, ACCOUNT, listOf("2"), null,
                { 7.toBigInteger() }, { error("The outer preflight worker must not sign") }, {},
                { error("Replay must not submit") }, preflight = {
                    assertThat(execute(db.engine(), authority, "2", 7)).isEqualTo(EvmSubmission(digest, false))
                    throw BizException(512, "The preceding submission used the balance")
                })
            assertThat(replay).isEqualTo(EvmSubmission(digest, true))
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM wallet_outbound_intent", Int::class.java)).isEqualTo(1)
        }
    }



    @Test
    fun `a matching acknowledgment during a successful same-key precheck also replays without a second signer`() {
        DurableFixture(temp).use { db ->
            val authority = EvmSpendAuthority.withdrawal(11,"precheck-success-race")
            val receipt = db.engine().execute(authority, NETWORK, ACCOUNT, listOf("2"), null,
                { 7.toBigInteger() }, { error("Outer same-key attempt must not sign") }, {},
                { error("Outer same-key attempt must not submit") }, preflight = {
                    assertThat(execute(db.engine(), authority, "2", 7)).isEqualTo(EvmSubmission(digest, false))
                })
            assertThat(receipt).isEqualTo(EvmSubmission(digest,true))
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM wallet_outbound_intent", Int::class.java)).isEqualTo(1)
        }
    }

    @Test
    fun `failed same-key precheck cannot cancel a signer that has already claimed the immutable intent`() {
        DurableFixture(temp).use { db ->
            val authority = EvmSpendAuthority.withdrawal(11, "same-key-advanced")
            val limit = DailyOutboundBudget.Limit("native", BigInteger.TWO, BigInteger.TWO)
            val outer = assertThrows<BizException> {
                db.engine().execute(authority, NETWORK, ACCOUNT, listOf("2"), limit,
                    { 7.toBigInteger() }, { error("Outer failed check must never sign") }, {},
                    { error("Outer failed check must never submit") }, preflight = {
                        assertThrows<IOException> {
                            execute(db.engine(), authority, "2", 7, limit, signingCrash = true)
                        }
                        throw BizException(512, "Fresh synthetic balance is insufficient")
                    })
            }
            assertThat(outer.message).contains("unresolved")
            assertThat(db.engine().status(authority, NETWORK)?.phase).isEqualTo("SIGNING")
            val intent = db.jdbc.queryForObject("SELECT intent_id FROM wallet_outbound_intent", String::class.java)
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java))
                .isEqualTo(intent)
            assertThat(db.jdbc.queryForObject("SELECT released FROM wallet_outbound_day_hold", Boolean::class.java)).isFalse()
            assertThat(BigInteger(1, db.jdbc.queryForObject("SELECT used_amount FROM wallet_outbound_day_budget", ByteArray::class.java)!!))
                .isEqualTo(BigInteger.TWO)
            assertThrows<BizException> {
                execute(db.engine(), EvmSpendAuthority.queue(9, EvmSpendAuthority.QueueKind.FUND_FEES), "2", 7, noSigner = true)
            }
        }
    }

    @Test
    fun `unknown write blocks higher nonce and other purpose while signer crash also leaves no next claim`() {
        DurableFixture(temp).use { db ->
            val actor = EvmSpendAuthority.withdrawal(9, "unknown")
            assertThat(assertThrows<BizException> { execute(db.engine(), actor, "2", 7, uncertain = true) }.message)
                .contains("uncertain")
            assertThat(db.jdbc.queryForObject("SELECT phase FROM wallet_outbound_intent", String::class.java)).isEqualTo("UNKNOWN")
            val sweep = EvmSpendAuthority.queue(65, EvmSpendAuthority.QueueKind.SWEEP_TOKEN)
            val fee = EvmSpendAuthority.queue(65, EvmSpendAuthority.QueueKind.FUND_FEES)
            for (next in listOf(actor, sweep, fee)) {
                assertThat(assertThrows<BizException> { execute(db.engine(), next, "2", 90, noSigner = true) }.message)
                    .contains("unresolved")
            }
            // A different account can continue, but a signer crash leaves its lane SIGNING.
            val other = "0x0000000000000000000000000000000000000002"
            assertThrows<IOException> {
                execute(db.engine(), EvmSpendAuthority.withdrawal(9, "fail-sign"), "2", 7, signingCrash = true, account = other)
            }
            assertThat(assertThrows<BizException> { execute(db.engine(), fee, "2", 91, noSigner = true, account = other) }.message)
                .contains("different intent")
            val otherFee = EvmSpendAuthority.queue(66, EvmSpendAuthority.QueueKind.FUND_FEES)
            assertThat(assertThrows<BizException> { execute(db.engine(), otherFee, "2", 91, noSigner = true, account = other) }.message)
                .contains("unresolved")
        }
    }

    @Test
    fun `acknowledgment persists nonce floor and only verified state transitions report confirmation`() {
        DurableFixture(temp).use { db ->
            val sender = EvmSpendAuthority.queue(1, EvmSpendAuthority.QueueKind.SWEEP_NATIVE)
            execute(db.engine(), sender, "2", 7)
            val prior = db.jdbc.queryForObject("SELECT intent_id FROM wallet_outbound_intent", String::class.java)!!
            assertThat(db.engine().status(sender, NETWORK)?.phase).isEqualTo("SUBMITTED")
            assertThat(db.engine().status(EvmSpendAuthority.queue(3, EvmSpendAuthority.QueueKind.SWEEP_NATIVE), NETWORK)).isNull()
            val ledger = db.ledger()
            assertThat(ledger.find(prior)?.phase).isEqualTo(OutboundLedger.Phase.SUBMITTED)
            assertThrows<OutboundLedger.Conflict> { ledger.confirm(prior, block) }
            ledger.observeInBlock(prior, digest, block)
            assertThat(ledger.confirm(prior, block).phase).isEqualTo(OutboundLedger.Phase.CONFIRMED)
            assertThat(execute(db.engine(), sender, "2", 7, noSigner = true).replay).isTrue()
            ledger.markReorged(prior, block)
            assertThrows<BizException> { execute(db.engine(), sender, "2", 7, noSigner = true) }
            val fee = EvmSpendAuthority.queue(2, EvmSpendAuthority.QueueKind.FUND_FEES)
            assertThat(assertThrows<BizException> { execute(db.engine(), fee, "2", 7, noSigner = true) }.message)
                .contains("durable floor")
            assertThat(execute(db.engine(), fee, "2", 8).replay).isFalse()
        }
    }


    @Test
    fun `a competing acknowledged intent cannot pass while another amount precheck is in progress`() {
        DurableFixture(temp).use { db ->
            val available = AtomicInteger(10)
            val nextNonce = AtomicInteger(7)
            val signed = AtomicInteger(0)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val first = EvmSpendAuthority.withdrawal(20, "slow-precheck")
            val competing = EvmSpendAuthority.queue(21, EvmSpendAuthority.QueueKind.FUND_FEES)
            fun request(authority: EvmSpendAuthority, pause: Boolean) = db.engine().execute(
                authority, NETWORK, ACCOUNT, listOf("fixture-cost-7"), null,
                { nextNonce.get().toBigInteger() },
                { signed.incrementAndGet(); EvmSignedEnvelope.Validated("fixture-no-signature", digest) },
                {}, {
                    available.addAndGet(-7)
                    nextNonce.incrementAndGet()
                }, preflight = {
                    val observed = available.get()
                    if (pause) {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                    if (observed < 7) throw BizException(512, "Fixture synthetic balance is insufficient")
                }
            )
            val pool = Executors.newSingleThreadExecutor()
            try {
                val slow = pool.submit(Callable { request(first, true) })
                check(entered.await(15, TimeUnit.SECONDS))
                val outcome = try { runCatching { request(competing, false) } }
                    finally { release.countDown() }
                assertThat(slow.get(20, TimeUnit.SECONDS)).isEqualTo(EvmSubmission(digest, false))
                assertThat(outcome.exceptionOrNull())
                    .withFailMessage("Competing payout passed while a precheck was paused: signed=%s balance=%s",
                        signed.get(), available.get()).isInstanceOf(BizException::class.java)
                assertThat(signed.get()).isEqualTo(1)
                assertThat(available.get()).isEqualTo(3)
                val failure = assertThrows<BizException> { request(competing, false) }
                assertThat(failure.code).isEqualTo(512)
                assertThat(signed.get()).isEqualTo(1)
                assertThat(db.engine().status(competing, NETWORK)?.phase).isEqualTo("CANCELLED_PRE_SIGN")
                assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isNull()
                assertThat(db.jdbc.queryForObject("SELECT floor_nonce FROM wallet_outbound_evm_lane", ByteArray::class.java)!!.decodeToString())
                    .isEqualTo("8")
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `canceling an EVM reservation releases only its own lane nonce and budget and preserves the floor`() {
        DurableFixture(temp).use { db ->
            execute(db.engine(), EvmSpendAuthority.withdrawal(1, "previous"), "2", 7)
            val ledger = db.ledger()
            val fp = "77".repeat(32)
            val limit = DailyOutboundBudget.Limit("native", BigInteger.TWO, BigInteger.TWO)
            val first = ledger.open("operator:1", NETWORK, "candidate", OutboundLedger.Purpose.WITHDRAW, fp)
            val resource = OutboundLedger.Resource.EvmNonce(NETWORK, ACCOUNT, 8.toBigInteger())
            ledger.reserveEvm(first.id, resource, limit)
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java))
                .isEqualTo(first.id)
            assertThat(ledger.cancelBeforeSigning(first.id).phase).isEqualTo(OutboundLedger.Phase.CANCELLED_PRE_SIGN)
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isNull()
            assertThat(db.jdbc.queryForObject("SELECT floor_nonce FROM wallet_outbound_evm_lane", ByteArray::class.java)!!.decodeToString())
                .isEqualTo("8")
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM wallet_outbound_reservation WHERE intent_id=?", Int::class.java, first.id)).isZero()
            assertThat(db.jdbc.queryForObject("SELECT released FROM wallet_outbound_day_hold WHERE intent_id=?", Boolean::class.java, first.id)).isTrue()
            assertThat(BigInteger(1,db.jdbc.queryForObject("SELECT used_amount FROM wallet_outbound_day_budget",ByteArray::class.java)!!)).isZero()
            val later = ledger.open("operator:2", NETWORK, "later", OutboundLedger.Purpose.WITHDRAW, fp)
            ledger.reserveEvm(later.id, resource, limit)
            ledger.cancelBeforeSigning(first.id) // stale cancellation may not clear the newer lane
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isEqualTo(later.id)
            assertThat(ledger.beginSigning(later.id)).isTrue()
            assertThrows<OutboundLedger.Conflict> { ledger.cancelBeforeSigning(later.id) }
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isEqualTo(later.id)
            ledger.recordSigned(later.id,digest)
            assertThat(ledger.beginSubmission(later.id)).isTrue()
            ledger.markUnknown(later.id)
            assertThrows<OutboundLedger.Conflict> { ledger.cancelBeforeSigning(later.id) }
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isEqualTo(later.id)
            assertThat(BigInteger(1,db.jdbc.queryForObject("SELECT used_amount FROM wallet_outbound_day_budget",ByteArray::class.java)!!)).isEqualTo(BigInteger.TWO)
        }
    }

    @Test
    fun `crash during precheck holds lane until same immutable intent is checked again`() {
        DurableFixture(temp).use { db ->
            val authority = EvmSpendAuthority.withdrawal(19, "preflight-crash")
            val other = EvmSpendAuthority.queue(8, EvmSpendAuthority.QueueKind.FUND_FEES)
            if (db.mysql) {
                val barrier = Files.createDirectory(temp.resolve("preflight-crash"))
                val worker = fork("preflight-crash", "7", barrier, "crash")
                try {
                    val expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                    while (!Files.exists(barrier.resolve("preflight.ready"))) {
                        check(worker.isAlive && System.nanoTime() < expiry) { "Worker must reach preflight barrier" }
                        Thread.sleep(15)
                    }
                    assertThat(db.engine().status(authority, NETWORK)?.phase).isEqualTo("RESERVED")
                } finally {
                    worker.destroyForcibly()
                    check(worker.waitFor(15, TimeUnit.SECONDS))
                }
                assertThat(read(fork("different-after-preflight-crash", "7"))).contains("BLOCKED").doesNotContain("SIGN","WRITE")
                assertThat(read(fork("resume-preflight", "7"))).contains("PRECHECK","BLOCKED").doesNotContain("SIGN","WRITE")
                assertThat(db.engine().status(authority, NETWORK)?.phase).isEqualTo("CANCELLED_PRE_SIGN")
                assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isNull()
                assertThat(read(fork("different-after-preflight-crash", "7"))).contains("SIGN","WRITE","NEW")
            } else {
                // An Error models loss of the worker stack before an Exception cleanup can execute.
                // Separate H2 sessions reopen the real persisted ledger; no signer can run.
                assertThrows<AssertionError> {
                    db.engine().execute(authority, NETWORK, ACCOUNT, listOf("2"), null, { 7.toBigInteger() },
                        { error("No signing during simulated process loss") }, {}, { error("No submission") },
                        preflight = { throw AssertionError("fixture worker exits") })
                }
                assertThat(db.engine().status(authority, NETWORK)?.phase).isEqualTo("RESERVED")
                assertThrows<BizException> { execute(db.engine(), other, "2", 7, noSigner = true) }
                assertThrows<BizException> {
                    db.engine().execute(authority, NETWORK, ACCOUNT, listOf("2"), null, { 7.toBigInteger() },
                        { error("No signing after failed precheck") }, {}, { error("No submission") },
                        preflight = { throw BizException(512, "Fresh fixture balance is insufficient") })
                }
                assertThat(db.engine().status(authority, NETWORK)?.phase).isEqualTo("CANCELLED_PRE_SIGN")
                assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isNull()
                assertThat(execute(db.engine(), other, "2", 7)).isEqualTo(EvmSubmission(digest,false))
            }
        }
    }

    @Test
    fun `default path stays closed on absent schema missing actor and ambiguous intent identifiers`() {
        val missing = DriverManagerDataSource("jdbc:h2:mem:missing-wallet-fixture", "sa", "")
        val disabled = WalletProperties()
        val enabled = WalletProperties().apply { operations.durableEvm = true }
        EvmDurableCoordinator(missing, disabled).verifyDurableSchema()
        assertThrows<Exception> {
            EvmDurableCoordinator(missing, enabled).verifyDurableSchema()
        }
        assertThrows<BizException> { EvmSpendAuthority.withdrawal(null, "present") }
        assertThrows<BizException> { EvmSpendAuthority.withdrawal(17, "two,keys") }
        assertThrows<BizException> { EvmSpendAuthority.queue(null, EvmSpendAuthority.QueueKind.FUND_FEES) }
        if (System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD") != null) {
            // DurableFixture only permits the disposable per-run loopback MySQL database.
            DurableFixture(temp).use { db ->
                db.engine().verifyDurableSchema()
                db.jdbc.execute("ALTER TABLE wallet_outbound_intent DROP INDEX actor_scope")
                try {
                    assertThat(assertThrows<IllegalStateException> { db.engine().verifyDurableSchema() }.message)
                        .contains("wallet_outbound_intent", "unique")
                } finally {
                    db.jdbc.execute(
                        "ALTER TABLE wallet_outbound_intent ADD UNIQUE INDEX actor_scope (actor_scope, network_ref, idempotency_key)"
                    )
                }
                db.engine().verifyDurableSchema()
            }
        }
    }

    @Test
    fun `independent wallet processes do not duplicate signatures or spend through an unresolved lane`() {
        DurableFixture(temp).use { db ->
            if (!db.mysql) {
                assertThat(read(fork("classpath-smoke", "0"))).containsExactly("FIXTURE_READY")
                // H2 file mode is single process. Re-open the coordinator from
                // scratch here; CI below also runs the real cross-process case.
                execute(db.engine(), EvmSpendAuthority.withdrawal(19, "fork-key"), "2", 7)
                assertThat(execute(db.engine(), EvmSpendAuthority.withdrawal(19, "fork-key"), "2", 7, noSigner = true).replay).isTrue()
                return@use
            }
            val barrier = Files.createDirectory(temp.resolve("fork-race"))
            val first = fork("same", "7", barrier, "first")
            val second = fork("same", "7", barrier, "second")
            val expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            try {
                while (!Files.exists(barrier.resolve("first.ready")) || !Files.exists(barrier.resolve("second.ready"))) {
                    check(first.isAlive && second.isAlive && System.nanoTime() < expiry) {
                        "Both isolated JVMs must reach the concurrency barrier"
                    }
                    Thread.sleep(15)
                }
                Files.createFile(barrier.resolve("go"))
            } catch (e: Exception) {
                first.destroyForcibly()
                second.destroyForcibly()
                throw e
            }
            val identical = read(first) + read(second)
            assertThat(identical.count { it == "SIGN" }).isEqualTo(1)
            assertThat(identical.count { it == "WRITE" }).isEqualTo(1)
            assertThat(identical.count { it == "NEW" }).isEqualTo(1)
            assertThat(identical.any { it == "REPLAY" || it == "BLOCKED" }).isTrue()
            assertThat(read(fork("unknown", "8"))).contains("SIGN", "WRITE", "BLOCKED")
            assertThat(read(fork("after-restart", "100"))).contains("BLOCKED").doesNotContain("SIGN", "WRITE")
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM wallet_outbound_evm_lane WHERE active_intent_id IS NOT NULL", Int::class.java)).isEqualTo(1)
        }
    }

    private fun fork(action: String, nonce: String, barrier: Path? = null, slot: String? = null): Process {
        val classpath = checkNotNull(System.getProperty("wallet.fixture.test.classpath")?.takeUnless(String::isBlank)) {
            "Gradle test must provide the runtime classpath for the isolated fixture worker"
        }
        val command = mutableListOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classpath, EvmDurableFixtureWorker::class.java.name, action, nonce
        )
        if (barrier != null) command.addAll(listOf(barrier.toString(), requireNotNull(slot)))
        return ProcessBuilder(command).redirectErrorStream(true).start()
    }

    private fun read(process: Process): List<String> {
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Durable fixture worker did not complete")
        }
        val output = process.inputStream.bufferedReader().readLines()
        assertThat(process.exitValue()).withFailMessage(output.joinToString("\n")).isZero()
        return output
    }
}

internal class DurableFixture(dir: Path) : AutoCloseable {
    val mysql = System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD") != null
    val source = if (mysql) mysqlFixtureSource() else
        DriverManagerDataSource("jdbc:h2:file:${dir.resolve("durable").toAbsolutePath()};DB_CLOSE_DELAY=0;LOCK_TIMEOUT=10000", "sa", "")
    private val anchor = if (mysql) null else source.connection.also { c ->
        c.createStatement().use { it.execute("SET MODE MySQL") }
    }
    val jdbc = JdbcTemplate(source)

    init {
        ResourceDatabasePopulator(
            FileSystemResource("db/migrations/2026-12-22-outbound-ledger.sql"),
            FileSystemResource("db/migrations/2026-12-22-outbound-daily-budget.sql"),
            FileSystemResource("db/migrations/2026-12-22-evm-outbound-lane.sql"),
            FileSystemResource("db/migrations/2026-12-22-evm-receipt-observation.sql")
        ).execute(source)
        for (table in listOf("wallet_evm_receipt_observation", "wallet_outbound_evm_lane", "wallet_outbound_day_hold", "wallet_outbound_day_budget",
            "wallet_outbound_reservation", "wallet_outbound_intent")) jdbc.update("DELETE FROM $table")
        if (mysql) engine().verifyDurableSchema()
    }

    fun engine() = coordinator(source)
    fun ledger() = OutboundLedger(jdbc, DataSourceTransactionManager(source))
    override fun close() { anchor?.close() }
}

internal fun mysqlFixtureSource(): DriverManagerDataSource {
    val runId = System.getenv("GITHUB_RUN_ID")
    val password = System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD")
    check(System.getenv("GITHUB_ACTIONS") == "true" && runId != null && runId.matches(Regex("[0-9]+")))
    check(password != null && password.matches(Regex("[a-f0-9]{48}")))
    return DriverManagerDataSource(
        "jdbc:mysql://127.0.0.1:13306/wallet_outbound_durable_$runId?sslMode=REQUIRED&connectTimeout=10000&socketTimeout=15000",
        "wallet", password
    )
}

private fun coordinator(source: DriverManagerDataSource) =
    EvmDurableCoordinator(source, WalletProperties().apply { operations.durableEvm = true })

private fun execute(
    engine: EvmDurableCoordinator, actor: EvmSpendAuthority, terms: String, nonce: Long,
    limit: DailyOutboundBudget.Limit? = null, uncertain: Boolean = false, noSigner: Boolean = false,
    signingCrash: Boolean = false, account: String = ACCOUNT
) = engine.execute(actor, NETWORK, account, listOf(terms), limit, { BigInteger.valueOf(nonce) }, {
    check(!noSigner) { "Signer must not be called" }
    if (signingCrash) throw IOException("fixture signer stopped")
    EvmSignedEnvelope.Validated("fixture-no-signature", digest)
}, {}, {
    if (uncertain) throw IOException("fixture response is intentionally not known")
})

/** Forked by the CI integration test, with deliberately non-transactional placeholder actions. */
object EvmDurableFixtureWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        val action = args.first()
        if (action == "classpath-smoke") {
            // Verify a separate process can load the real fixture's test,
            // Spring JDBC and MySQL driver classes without touching a socket.
            Class.forName(EvmDurableCoordinatorTest::class.java.name)
            Class.forName("org.springframework.jdbc.core.JdbcTemplate")
            Class.forName("com.mysql.cj.jdbc.Driver")
            println("FIXTURE_READY")
            return
        }
        val engine = coordinator(mysqlFixtureSource())
        val scope = when (action) {
            "same" -> EvmSpendAuthority.withdrawal(19, "fork-key")
            "unknown" -> EvmSpendAuthority.withdrawal(19, "unknown-fork")
            "after-restart" -> EvmSpendAuthority.queue(7, EvmSpendAuthority.QueueKind.FUND_FEES)
            "preflight-crash", "resume-preflight" -> EvmSpendAuthority.withdrawal(19, "preflight-crash")
            "different-after-preflight-crash" -> EvmSpendAuthority.queue(8, EvmSpendAuthority.QueueKind.FUND_FEES)
            else -> error("unsupported fixture")
        }
        if (args.size == 4 && action != "preflight-crash") {
            val directory = Path.of(args[2])
            check(args[3] in setOf("first", "second") && directory.fileName.toString() == "fork-race")
            Files.createFile(directory.resolve("${args[3]}.ready"))
            val expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!Files.exists(directory.resolve("go"))) {
                check(System.nanoTime() < expiry) { "Missing parent fixture barrier" }
                Thread.sleep(15)
            }
        }
        try {
            val receipt = engine.execute(scope, NETWORK, ACCOUNT, listOf("2"), null, { args[1].toBigInteger() }, {
                println("SIGN")
                EvmSignedEnvelope.Validated("fixture-no-signature", digest)
            }, {}, {
                println("WRITE")
                Thread.sleep(300)
                if (action == "unknown") throw IOException("fixture response is intentionally not known")
            }, preflight = {
                if (action == "preflight-crash") {
                    check(args.size == 4 && args[3] == "crash")
                    val dir = Path.of(args[2])
                    check(dir.fileName.toString() == "preflight-crash")
                    Files.createFile(dir.resolve("preflight.ready"))
                    Thread.sleep(30_000)
                    error("Parent must stop the fixture process before any signer substitute")
                }
                if (action == "resume-preflight") {
                    println("PRECHECK")
                    throw BizException(512, "Fresh fixture balance is insufficient")
                }
            })
            println(if (receipt.replay) "REPLAY" else "NEW")
        } catch (_: BizException) {
            println("BLOCKED")
        }
    }
}
