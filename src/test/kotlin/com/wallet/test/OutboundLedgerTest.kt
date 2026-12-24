package com.wallet.test

import com.wallet.biz.outbound.DailyOutboundBudget
import com.wallet.biz.outbound.OutboundLedger
import com.wallet.biz.outbound.OutboundLedger.Phase
import com.wallet.biz.outbound.OutboundLedger.Purpose
import com.wallet.biz.outbound.OutboundLedger.Resource
import java.math.BigInteger
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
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
import org.springframework.transaction.support.TransactionTemplate

/** Real local file-backed database, simulated actions only. Never initializes RPC or signing. */
@Execution(ExecutionMode.SAME_THREAD)
class OutboundLedgerTest {
    @TempDir
    private lateinit var directory: Path

    private lateinit var fixtureDatabase: DriverManagerDataSource
    private var h2Anchor: Connection? = null

    private val evm = "eip155:1"
    private val bitcoin = "bip122:" + "0".repeat(31) + "1"
    private val account = "0x" + "aA".repeat(20)
    private val firstHash = "11".repeat(32)
    private val secondHash = "22".repeat(32)
    private val block = "33".repeat(32)

    @BeforeEach
    fun schema() {
        fixtureDatabase = buildSource()
        keepH2Open()
        val db = source()
        ResourceDatabasePopulator(
            FileSystemResource("db/migrations/2026-12-22-outbound-ledger.sql"),
            FileSystemResource("db/migrations/2026-12-22-outbound-daily-budget.sql"),
            FileSystemResource("db/migrations/2026-12-22-evm-outbound-lane.sql")
        ).execute(db)
        // This always points to a per-test H2 file, or the dedicated disposable CI schema.
        JdbcTemplate(db).apply {
            update("DELETE FROM wallet_outbound_evm_lane")
            update("DELETE FROM wallet_outbound_day_hold")
            update("DELETE FROM wallet_outbound_day_budget")
            update("DELETE FROM wallet_outbound_reservation")
            update("DELETE FROM wallet_outbound_intent")
        }
    }

    @AfterEach
    fun closeH2Anchor() {
        h2Anchor?.close()
        h2Anchor = null
    }

    private fun keepH2Open() {
        if (fixtureDatabase.url?.startsWith("jdbc:h2:") != true) return
        val connection = fixtureDatabase.connection
        try {
            // MODE is database-wide in H2, not a property of one worker.
            // Initialize it once on a retained connection before concurrent
            // opens; don't let the engine close and reopen in Regular mode
            // between short-lived fixture transactions.
            connection.createStatement().use { it.execute("SET MODE MySQL") }
            h2Anchor = connection
        } catch (exception: Exception) {
            connection.close()
            throw exception
        }
    }

    @RepeatedTest(8)
    fun `idempotent concurrent creation survives reopening the file database`() {
        val gates = concurrently(6) {
            ledger().open("operator/7", evm, "withdraw.2026-01", Purpose.WITHDRAW, firstHash)
        }
        assertThat(gates.map { it.id }.distinct()).hasSize(1)
        val durable = ledger().find(gates.first().id)
        assertThat(durable).isEqualTo(gates.first())
        // Every worker is finished: close the last H2 connection and then
        // reopen from disk on one thread. Actual MySQL uses new JDBC sessions.
        closeH2Anchor()
        keepH2Open()
        val reopened = ledger()
        assertThat(reopened.find(gates.first().id)).isEqualTo(durable)
        assertThrows<OutboundLedger.Conflict> {
            reopened.open("operator/7", evm, "withdraw.2026-01", Purpose.WITHDRAW, secondHash)
        }
        assertThrows<OutboundLedger.Conflict> {
            reopened.open("operator/7", evm, "withdraw.2026-01", Purpose.FUND_FEES, firstHash)
        }
        assertThat(reopened.open("operator/8", evm, "withdraw.2026-01", Purpose.WITHDRAW, firstHash).id)
            .isNotEqualTo(durable?.id)
    }

    @Test
    fun `withdrawal sweep and fee workers contend for the same canonical account nonce`() {
        val engine = ledger()
        val intents = Purpose.entries.map { engine.open("route", evm, it.name, it, firstHash) }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(intents.size)
        try {
            val futures = intents.mapIndexed { idx, intent ->
                pool.submit(Callable {
                    check(start.await(5, TimeUnit.SECONDS))
                    val sameAccount = if (idx == 1) account.lowercase() else account
                    try {
                        ledger().reserve(intent.id, listOf(Resource.EvmNonce(evm, sameAccount, BigInteger.TEN)))
                        true
                    } catch (_: OutboundLedger.Conflict) {
                        false
                    }
                })
            }
            start.countDown()
            assertThat(futures.map { it.get(15, TimeUnit.SECONDS) }.count { it }).isEqualTo(1)
            assertThat(intents.map { ledger().find(it.id)?.phase }.count { it == Phase.RESERVED }).isEqualTo(1)
            val otherNetwork = "eip155:137"
            val other = engine.open("route", otherNetwork, "different-network", Purpose.WITHDRAW, firstHash)
            assertThrows<IllegalArgumentException> {
                engine.reserve(other.id, listOf(Resource.EvmNonce(evm, account, BigInteger.TEN)))
            }
            assertThat(engine.reserve(other.id, listOf(Resource.EvmNonce(otherNetwork, account, BigInteger.TEN))).phase)
                .isEqualTo(Phase.RESERVED)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `multiple UTXO claims roll back fully if any input is held by a different intent`() {
        val engine = ledger()
        val first = engine.open("operator/7", bitcoin, "reserve-first", Purpose.FUND_FEES, firstHash)
        val second = engine.open("batch", bitcoin, "reserve-second", Purpose.SWEEP, firstHash)
        val third = engine.open("operator/8", bitcoin, "reserve-third", Purpose.WITHDRAW, secondHash)
        val free = Resource.Utxo(bitcoin, firstHash, 0)
        val held = Resource.Utxo(bitcoin, secondHash, 1)
        assertThat(engine.reserve(first.id, listOf(held)).phase).isEqualTo(Phase.RESERVED)
        assertThrows<OutboundLedger.Conflict> { engine.reserve(second.id, listOf(free, held)) }
        assertThat(ledger().find(second.id)?.phase).isEqualTo(Phase.REQUESTED)
        assertThat(ledger().reserve(third.id, listOf(free)).phase).isEqualTo(Phase.RESERVED)
        assertThat(engine.reserve(first.id, listOf(held)).phase).isEqualTo(Phase.RESERVED)
        assertThrows<OutboundLedger.Conflict> { engine.reserve(first.id, listOf(free)) }
    }

    @Test
    fun `the reservation commits independently of a caller rollback`() {
        val db = source()
        val manager = DataSourceTransactionManager(db)
        val engine = OutboundLedger(JdbcTemplate(db), manager)
        val nonce = Resource.EvmNonce(evm, account, BigInteger.ONE)
        val intent = engine.open("operator", evm, "outer-rollback", Purpose.WITHDRAW, firstHash)
        assertThrows<IllegalStateException> {
            TransactionTemplate(manager).executeWithoutResult {
                engine.reserve(intent.id, listOf(nonce))
                error("simulated failure in an outer caller")
            }
        }
        assertThat(ledger().find(intent.id)?.phase).isEqualTo(Phase.RESERVED)
        val other = engine.open("worker", evm, "reservation-still-held", Purpose.SWEEP, secondHash)
        assertThrows<OutboundLedger.Conflict> { engine.reserve(other.id, listOf(nonce)) }
    }

    @Test
    fun `only one worker can start signing or submission and ambiguous timeout holds the allocation`() {
        val engine = ledger()
        val intent = engine.open("operator/7", evm, "outgoing", Purpose.WITHDRAW, firstHash)
        val nonce = Resource.EvmNonce(evm, account, BigInteger("18446744073709551615"))
        engine.reserve(intent.id, listOf(nonce))
        assertThat(concurrently(6) { ledger().beginSigning(intent.id) }.count { it }).isEqualTo(1)
        assertThrows<OutboundLedger.Conflict> { ledger().cancelBeforeSigning(intent.id) }
        assertThat(ledger().recordSigned(intent.id, firstHash).phase).isEqualTo(Phase.SIGNED)
        assertThat(concurrently(6) { ledger().beginSubmission(intent.id) }.count { it }).isEqualTo(1)
        assertThat(engine.markUnknown(intent.id).phase).isEqualTo(Phase.UNKNOWN)
        val reopened = ledger()
        assertThat(reopened.find(intent.id)?.phase).isEqualTo(Phase.UNKNOWN)
        assertThrows<OutboundLedger.Conflict> { reopened.beginSubmission(intent.id) }
        assertThrows<OutboundLedger.Conflict> { reopened.recordAcceptance(intent.id, secondHash) }
        val another = reopened.open("cron", evm, "later-funding", Purpose.FUND_FEES, secondHash)
        assertThrows<OutboundLedger.Conflict> { reopened.reserve(another.id, listOf(nonce)) }
        assertThat(reopened.recordAcceptance(intent.id, firstHash).phase).isEqualTo(Phase.SUBMITTED)
    }

    @Test
    fun `inclusion confirmation and reorg are separate states without unlocking a spend`() {
        val engine = ledger()
        val intent = engine.open("operator/7", bitcoin, "one-utxo", Purpose.WITHDRAW, firstHash)
        val outpoint = Resource.Utxo(bitcoin, secondHash, 1)
        engine.reserve(intent.id, listOf(outpoint))
        engine.beginSigning(intent.id)
        engine.recordSigned(intent.id, firstHash)
        engine.beginSubmission(intent.id)
        engine.markUnknown(intent.id)
        assertThat(engine.observeInBlock(intent.id, firstHash, block).phase).isEqualTo(Phase.OBSERVED)
        assertThrows<OutboundLedger.Conflict> { engine.confirm(intent.id, secondHash) }
        assertThat(engine.confirm(intent.id, block).phase).isEqualTo(Phase.CONFIRMED)
        assertThat(ledger().markReorged(intent.id, block).phase).isEqualTo(Phase.REORGED)
        val another = engine.open("route", bitcoin, "no-second-pay", Purpose.SWEEP, secondHash)
        assertThrows<OutboundLedger.Conflict> { ledger().reserve(another.id, listOf(outpoint)) }
        assertThat(engine.observeInBlock(intent.id, firstHash, secondHash).blockRef).isEqualTo(secondHash)
    }

    @Test
    fun `cancellation before a signer claim safely frees a reservation`() {
        val engine = ledger()
        val intent = engine.open("buyer", evm, "first", Purpose.WITHDRAW, firstHash)
        val nonce = Resource.EvmNonce(evm, account, BigInteger.ONE)
        engine.reserve(intent.id, listOf(nonce))
        assertThat(engine.cancelBeforeSigning(intent.id).phase).isEqualTo(Phase.CANCELLED_PRE_SIGN)
        val next = engine.open("seller", evm, "next", Purpose.FUND_FEES, secondHash)
        assertThat(ledger().reserve(next.id, listOf(nonce)).phase).isEqualTo(Phase.RESERVED)
    }

    @Test
    fun `six independent workers cannot cumulatively reserve more than three daily units`() {
        val idx = AtomicLong()
        val results = concurrently(6) {
            val n = idx.incrementAndGet()
            val engine = ledger(startDay)
            val intent = engine.open("actor-$n", evm, "request-$n", Purpose.WITHDRAW, firstHash)
            try {
                engine.reserve(intent.id, nonce(n), cap(1, 3))
                true
            } catch (_: OutboundLedger.Conflict) {
                false
            }
        }
        assertThat(results.count { it }).isEqualTo(3)
        val engine = ledger(startDay)
        val next = engine.open("actor", evm, "after-limit", Purpose.WITHDRAW, firstHash)
        assertThrows<OutboundLedger.Conflict> { engine.reserve(next.id, nonce(7), cap(1, 3)) }
    }

    @Test
    fun `full uint256 amount limits are exact at the last atomic unit`() {
        val engine = ledger(startDay)
        val maximum = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE)
        val first = engine.open("actor", evm, "huge", Purpose.WITHDRAW, firstHash)
        engine.reserve(first.id, nonce(1), DailyOutboundBudget.Limit("native", maximum.subtract(BigInteger.ONE), maximum))
        val exact = engine.open("actor", evm, "exact", Purpose.WITHDRAW, firstHash)
        engine.reserve(exact.id, nonce(2), DailyOutboundBudget.Limit("native", BigInteger.ONE, maximum))
        val overflow = engine.open("actor", evm, "one-too-many", Purpose.WITHDRAW, firstHash)
        assertThrows<OutboundLedger.Conflict> {
            engine.reserve(overflow.id, nonce(3), DailyOutboundBudget.Limit("native", BigInteger.ONE, maximum))
        }
        assertThat(engine.find(overflow.id)?.phase).isEqualTo(Phase.REQUESTED)
    }

    @Test
    fun `UTC midnight allows a new day but an idempotent request is not charged twice`() {
        val yesterday = ledger(startDay)
        val today = ledger(nextDay)
        val durable = yesterday.open("actor", evm, "a", Purpose.WITHDRAW, firstHash)
        yesterday.reserve(durable.id, nonce(1), cap(2, 2))
        assertThat(today.reserve(durable.id, nonce(1), cap(2, 2)).phase).isEqualTo(Phase.RESERVED)
        assertThrows<OutboundLedger.Conflict> { today.reserve(durable.id, nonce(1), cap(1, 2)) }
        val second = today.open("actor", evm, "b", Purpose.WITHDRAW, firstHash)
        assertThat(today.reserve(second.id, nonce(2), cap(2, 2)).phase).isEqualTo(Phase.RESERVED)
        // Releasing the earlier claim refunds only the original UTC day.
        today.cancelBeforeSigning(durable.id)
        val third = today.open("actor", evm, "c", Purpose.WITHDRAW, firstHash)
        assertThrows<OutboundLedger.Conflict> { today.reserve(third.id, nonce(3), cap(1, 2)) }
        assertThat(yesterday.reserve(third.id, nonce(3), cap(2, 2)).phase).isEqualTo(Phase.RESERVED)
    }

    @Test
    fun `asset budgets are independent and conflicting resource rollback does not consume them`() {
        val engine = ledger(startDay)
        val first = engine.open("actor", evm, "native", Purpose.WITHDRAW, firstHash)
        engine.reserve(first.id, nonce(1), cap(2, 2))
        val tokenHold = cap(2, 2, "erc20:fixture")
        val second = engine.open("actor", evm, "token", Purpose.WITHDRAW, firstHash)
        assertThrows<OutboundLedger.Conflict> { engine.reserve(second.id, nonce(1), tokenHold) }
        assertThat(engine.reserve(second.id, nonce(2), tokenHold).phase).isEqualTo(Phase.RESERVED)
        assertThrows<OutboundLedger.Conflict> { engine.reserve(second.id, nonce(2), cap(2, 2)) }
    }

    @Test
    fun `unknown submission cannot refund limits while cancellation before signing can`() {
        val engine = ledger(startDay)
        val first = engine.open("actor", evm, "cancelled", Purpose.WITHDRAW, firstHash)
        engine.reserve(first.id, nonce(1), cap(2, 2))
        engine.cancelBeforeSigning(first.id)
        engine.cancelBeforeSigning(first.id)
        val later = engine.open("actor", evm, "later", Purpose.WITHDRAW, firstHash)
        engine.reserve(later.id, nonce(2), cap(2, 2))
        engine.beginSigning(later.id)
        engine.recordSigned(later.id, firstHash)
        engine.beginSubmission(later.id)
        engine.markUnknown(later.id)
        assertThrows<OutboundLedger.Conflict> { engine.cancelBeforeSigning(later.id) }
        val third = engine.open("actor", evm, "third", Purpose.WITHDRAW, firstHash)
        assertThrows<OutboundLedger.Conflict> { ledger(startDay).reserve(third.id, nonce(3), cap(1, 2)) }
    }

    private fun cap(amount: Long, maximum: Long, asset: String = "native") =
        DailyOutboundBudget.Limit(asset, BigInteger.valueOf(amount), BigInteger.valueOf(maximum))

    private fun nonce(value: Long) = listOf(Resource.EvmNonce(evm, account, BigInteger.valueOf(value)))

    // Deliberately set a non-UTC clock zone. Both days must be based on UTC instants.
    private val startDay = Clock.fixed(Instant.parse("2026-12-22T23:59:59Z"), ZoneOffset.ofHours(-5))
    private val nextDay = Clock.fixed(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.ofHours(-5))

    private fun source(): DriverManagerDataSource = fixtureDatabase

    private fun buildSource(): DriverManagerDataSource {
        val fixturePassword = System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD")
        if (fixturePassword == null) {
            return DriverManagerDataSource(
                "jdbc:h2:file:${directory.resolve("outbound").toAbsolutePath()};DB_CLOSE_DELAY=0;LOCK_TIMEOUT=10000", "sa", ""
            )
        }
        val ciRun = System.getenv("GITHUB_RUN_ID")
        check(System.getenv("GITHUB_ACTIONS") == "true" && ciRun != null && ciRun.matches(Regex("[0-9]+")))
        check(fixturePassword.matches(Regex("[a-f0-9]{48}")))
        return DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:13306/wallet_outbound_fixture_${ciRun}?sslMode=REQUIRED&connectTimeout=10000&socketTimeout=15000",
            "wallet", fixturePassword
        )
    }

    private fun ledger(clock: Clock = Clock.systemUTC()): OutboundLedger = source().let { db ->
        OutboundLedger(JdbcTemplate(db), DataSourceTransactionManager(db), clock)
    }

    private fun <T : Any> concurrently(number: Int, task: () -> T): List<T> {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(number)
        return try {
            val jobs = List(number) {
                pool.submit(Callable {
                    check(start.await(5, TimeUnit.SECONDS))
                    task()
                })
            }
            start.countDown()
            jobs.map { it.get(20, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
