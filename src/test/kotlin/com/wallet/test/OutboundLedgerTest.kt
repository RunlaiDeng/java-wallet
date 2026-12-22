package com.wallet.test

import com.wallet.biz.outbound.OutboundLedger
import com.wallet.biz.outbound.OutboundLedger.Phase
import com.wallet.biz.outbound.OutboundLedger.Purpose
import com.wallet.biz.outbound.OutboundLedger.Resource
import java.math.BigInteger
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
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

    private val evm = "eip155:1"
    private val bitcoin = "bip122:" + "0".repeat(31) + "1"
    private val account = "0x" + "aA".repeat(20)
    private val firstHash = "11".repeat(32)
    private val secondHash = "22".repeat(32)
    private val block = "33".repeat(32)

    @BeforeEach
    fun schema() {
        val db = source()
        ResourceDatabasePopulator(FileSystemResource("db/migrations/2026-12-22-outbound-ledger.sql")).execute(db)
        // This always points to a per-test H2 file, or the dedicated disposable CI schema.
        JdbcTemplate(db).apply {
            update("DELETE FROM wallet_outbound_reservation")
            update("DELETE FROM wallet_outbound_intent")
        }
    }

    @Test
    fun `idempotent concurrent creation survives reopening the file database`() {
        val gates = concurrently(6) {
            ledger().open("operator/7", evm, "withdraw.2026-01", Purpose.WITHDRAW, firstHash)
        }
        assertThat(gates.map { it.id }.distinct()).hasSize(1)
        val durable = ledger().find(gates.first().id)
        assertThat(durable).isEqualTo(gates.first())
        val reopened = ledger()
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

    private fun source(): DriverManagerDataSource {
        val fixturePassword = System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD")
        if (fixturePassword == null) {
            return DriverManagerDataSource(
                "jdbc:h2:file:${directory.resolve("outbound").toAbsolutePath()};MODE=MySQL;LOCK_TIMEOUT=10000", "sa", ""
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

    private fun ledger(): OutboundLedger = source().let { db ->
        OutboundLedger(JdbcTemplate(db), DataSourceTransactionManager(db))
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
