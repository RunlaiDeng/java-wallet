package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.TronDurableGateway
import com.wallet.biz.outbound.TronJournalSchema
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.outbound.TronSubmissionJournal
import com.wallet.biz.outbound.TronSubmissionStatus
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.FileSystemResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ScriptUtils

/** Uses real persisted state, without a signer, real node, funded wallet or chain broadcast. */
class TronSubmissionJournalTest {
    @TempDir lateinit var folder: Path
    private val network = "ab".repeat(32)
    private val original = "12".repeat(32)
    private val otherTx = "34".repeat(32)
    private val key = TronSubmissionJournal.Authority.withdrawal(7, "one")
    private val next = TronSubmissionJournal.Authority.withdrawal(7, "two")
    private val anotherOperator = TronSubmissionJournal.Authority.withdrawal(8, "one")
    private val intent = TronSubmissionJournal.Spend("TM1zzNDZD2DPASbKcgdVoTYhfmYgtfwx9R",
        "TBP6KjWwt7QDFtGbeadGRmDELaBTSK7bJo", null, 1_000_000, null)

    @Test
    fun `a matching acknowledgment preserves identity and atomically applies local effects only once`() {
        val bench = initialize("acknowledged")
        val preparation = AtomicInteger()
        val request = AtomicInteger()
        val first = bench.gateway.submit(network, key, intent, {
            preparation.incrementAndGet(); preparation(original)
        }, {
            assertThat(reopen("acknowledged").gateway.status(network, key))
                .isEqualTo(TronSubmissionStatus("SUBMITTING", original))
            request.incrementAndGet()
            it.transactionId.uppercase()
        }) {
            bench.db.update("INSERT INTO effects (transaction_ref) VALUES (?)", it)
        }
        assertThat(first).isEqualTo(TronSubmissionJournal.Ack(original, false))
        assertThat(reopen("acknowledged").gateway.submit(network, key, intent, ::mustNotPrepare, ::mustNotSend, ::mustNotRecord))
            .isEqualTo(TronSubmissionJournal.Ack(original, true))
        assertThat(bench.db.queryForObject("SELECT COUNT(*) FROM effects", Int::class.java)).isEqualTo(1)
        assertThat(preparation.get()).isEqualTo(1)
        assertThat(request.get()).isEqualTo(1)
        assertThat(bench.gateway.status(network, anotherOperator)).isNull()
        assertThat(bench.gateway.submit(network, next, intent, { preparation(otherTx) }, { it.transactionId }, {}))
            .isEqualTo(TronSubmissionJournal.Ack(otherTx, false))
    }

    @Test
    fun `timeouts and wrong ids retain the unchanged original hash across fresh connections and isolate keys`() {
        for ((scope, failure) in listOf<Pair<String, () -> String>>(
            "timeout" to { throw IllegalStateException("Loopback timed out") },
            "foreign-id" to { otherTx }
        )) {
            val fixture = initialize(name = scope)
            val error = assertThrows<BizException> {
                fixture.gateway.submit(network, key, intent, { preparation(original) }, { failure() }, ::mustNotRecord)
            }
            assertThat(error.message).contains(original)
            val restarted = reopen(name = scope).gateway
            assertThat(restarted.status(network, key)).isEqualTo(TronSubmissionStatus("OUTCOME_UNKNOWN", original))
            assertThat(assertThrows<BizException> {
                restarted.submit(network, key, intent, ::mustNotPrepare, ::mustNotSend, ::mustNotRecord)
            }.message).contains(original)
            assertThat(assertThrows<BizException> {
                restarted.submit(network, anotherOperator, intent, ::mustNotPrepare, ::mustNotSend, ::mustNotRecord)
            }.message).doesNotContain(original)
            assertThat(restarted.status(network, anotherOperator)).isNull()
            assertThat(assertThrows<BizException> {
                restarted.submit(network, key, intent.copy(units = intent.units + 1), ::mustNotPrepare, ::mustNotSend, ::mustNotRecord)
            }.message).contains("different request")
        }
    }

    @Test
    fun `a crashed request or failed local bookkeeping retains the lock and never repeats signing`() {
        val fixture = initialize("crash")
        assertThrows<AssertionError> {
            fixture.gateway.submit(network, key, intent, { preparation(original) }, {
                throw AssertionError("Test-only abrupt exit before handling the node reply")
            }, ::mustNotRecord)
        }
        val reopened = reopen("crash")
        val restarted = reopened.gateway
        assertThat(restarted.status(network, key)).isEqualTo(TronSubmissionStatus("SUBMITTING", original))
        assertThrows<BizException> { restarted.submit(network, key, intent, ::mustNotPrepare, ::mustNotSend, ::mustNotRecord) }

        val secondNetwork = "cd".repeat(32)
        assertThrows<BizException> {
            restarted.submit(secondNetwork, key, intent, { preparation(otherTx) }, { it.transactionId }) {
                reopened.db.update("INSERT INTO effects (transaction_ref) VALUES (?)", it)
                throw IllegalStateException("Local bookkeeping failed")
            }
        }
        assertThat(fixture.db.queryForObject("SELECT COUNT(*) FROM effects", Int::class.java)).isZero()
        assertThat(restarted.status(secondNetwork, key)).isEqualTo(TronSubmissionStatus("OUTCOME_UNKNOWN", otherTx))
    }

    @Test
    fun `independent workers share the hold while the first prepares and read no premature transaction id`() {
        val fixture = initialize("concurrent")
        val starting = CountDownLatch(1)
        val complete = CountDownLatch(1)
        Executors.newSingleThreadExecutor().use { worker ->
            val first = worker.submit<TronSubmissionJournal.Ack> {
                fixture.gateway.submit(network, key, intent, {
                    starting.countDown()
                    check(complete.await(20, TimeUnit.SECONDS))
                    preparation(original)
                }, { it.transactionId }, {})
            }
            try {
                check(starting.await(15, TimeUnit.SECONDS))
                val second = reopen("concurrent").gateway
                assertThat(second.status(network, key)).isEqualTo(TronSubmissionStatus("PREPARING", null))
                assertThrows<BizException> {
                    second.submit(network, next, intent, ::mustNotPrepare, ::mustNotSend, ::mustNotRecord)
                }
                assertThrows<BizException> {
                    second.submit(network, key, intent, ::mustNotPrepare, ::mustNotSend, ::mustNotRecord)
                }
            } finally {
                complete.countDown()
            }
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(TronSubmissionJournal.Ack(original, false))
        }
    }

    @Test
    fun `concurrent read only inspection cannot turn an already accepted request into a new signature`() {
        val fixture = initialize("preflight_race")
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val signatures = AtomicInteger()
        Executors.newSingleThreadExecutor().use { worker ->
            val lateReader = worker.submit<TronSubmissionJournal.Ack> {
                fixture.gateway.submitVerified(network, key, intent, inspect = {
                    started.countDown()
                    check(finish.await(20, TimeUnit.SECONDS))
                    "old-unsigned-draft"
                }, sign = { error("Reader can no longer sign this key") },
                    broadcast = ::mustNotSend, onAcknowledged = ::mustNotRecord)
            }
            try {
                check(started.await(15, TimeUnit.SECONDS))
                val winner = reopen("preflight_race").gateway
                assertThat(winner.status(network, key)).isNull()
                assertThat(winner.submitVerified(network, key, intent, inspect = { "new-unsigned-draft" },
                    sign = { signatures.incrementAndGet(); preparation(otherTx) },
                    broadcast = { it.transactionId }, onAcknowledged = {}))
                    .isEqualTo(TronSubmissionJournal.Ack(otherTx, false))
            } finally {
                finish.countDown()
            }
            assertThat(lateReader.get(10, TimeUnit.SECONDS)).isEqualTo(TronSubmissionJournal.Ack(otherTx, true))
            assertThat(signatures.get()).isEqualTo(1)
        }
    }

    @Test
    fun `freshness rejection while acquiring the sender row rolls back without a signing hold`() {
        val fixture = initialize("stale_preflight")
        assertThrows<IllegalStateException> {
            fixture.gateway.submitVerified(network, key, intent, inspect = { "expired" },
                ensureFresh = { error("Stale unsigned draft") }, sign = { mustNotPrepare() },
                broadcast = ::mustNotSend, onAcknowledged = ::mustNotRecord)
        }
        val restarted = reopen("stale_preflight").gateway
        assertThat(restarted.status(network, key)).isNull()
        assertThat(restarted.submit(network, key, intent, { preparation(original) }, { it.transactionId }, {}))
            .isEqualTo(TronSubmissionJournal.Ack(original, false))
    }

    @Test
    fun `startup accepts only full exact primary and active sender unique coordinates`() {
        val primary = listOf("network_ref", "scope_ref").mapIndexed { i, column ->
            TronJournalSchema.IndexPart("PRIMARY", i + 1, column, true, true)
        }
        val lane = listOf("network_ref", "source_ref", "active_guard").mapIndexed { i, column ->
            TronJournalSchema.IndexPart("wallet_active_lane", i + 1, column, true, true)
        }
        TronJournalSchema.requireIndexes((primary + lane).reversed())
        assertThrows<IllegalStateException> { TronJournalSchema.requireIndexes(primary) }
        assertThrows<IllegalStateException> { TronJournalSchema.requireIndexes(lane) }
        assertThrows<IllegalStateException> {
            TronJournalSchema.requireIndexes(primary + lane.map { it.copy(unique = false) })
        }
        assertThrows<IllegalStateException> {
            TronJournalSchema.requireIndexes(primary + lane.map { it.copy(fullColumn = false) })
        }
        assertThrows<IllegalStateException> {
            TronJournalSchema.requireIndexes(primary + lane.map { if (it.order == 2) it.copy(column = "scope_ref") else it })
        }
    }

    private fun preparation(id: String) = TronSubmissionJournal.Prepared(id, "synthetic-not-signed")
    private fun mustNotPrepare(): TronSubmissionJournal.Prepared = error("Retry called the preparation path")
    private fun mustNotSend(@Suppress("UNUSED_PARAMETER") p: TronSubmissionJournal.Prepared): String = error("Retry was sent")
    private fun mustNotRecord(@Suppress("UNUSED_PARAMETER") hash: String): Unit = error("Retry added local effects")
    private data class Fixture(val gateway: TronSubmissionJournal, val db: JdbcTemplate)

    private fun initialize(name: String): Fixture {
        val source = dataSource(name)
        source.connection.use {
            ScriptUtils.executeSqlScript(it, FileSystemResource("db/migrations/2026-12-23-tron-submission.sql"))
        }
        if (System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD") != null) {
            val props = WalletProperties().apply {
                operations.durableTron = true
                operations.tronGenesisBlockId = network
            }
            TronDurableGateway(source, DataSourceTransactionManager(source), props, RpcClient()).verifySchema()
        }
        return fixture(source).also { it.db.execute("CREATE TABLE effects (transaction_ref VARCHAR(64) NOT NULL)") }
    }

    private fun reopen(name: String) = fixture(dataSource(name))

    private fun dataSource(name: String): DriverManagerDataSource {
        val password = System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD")
            ?: return DriverManagerDataSource(
                "jdbc:h2:file:${folder.resolve(name).toAbsolutePath()};MODE=MySQL;LOCK_TIMEOUT=10000", "sa", ""
            )
        val runId = System.getenv("GITHUB_RUN_ID")
        check(System.getenv("GITHUB_ACTIONS") == "true" && runId != null && runId.matches(Regex("[0-9]+")))
        check(password.matches(Regex("[a-f0-9]{48}")) &&
            name in setOf("acknowledged", "crash", "concurrent", "timeout", "foreign-id", "preflight_race", "stale_preflight"))
        val schema = "wallet_tron_${runId}_${name.replace('-', '_')}"
        return DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:13306/$schema?sslMode=REQUIRED&connectTimeout=10000&socketTimeout=15000",
            "wallet", password
        )
    }

    private fun fixture(source: DriverManagerDataSource): Fixture {
        val db = JdbcTemplate(source)
        return Fixture(TronSubmissionJournal(db, DataSourceTransactionManager(source)), db)
    }
}
