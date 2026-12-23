package com.wallet.biz.outbound

import com.wallet.biz.config.WalletProperties
import jakarta.annotation.PostConstruct
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.HexFormat
import javax.sql.DataSource
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.stereotype.Service

@ConsistentCopyVisibility
internal data class EvmSpendAuthority private constructor(
    val actor: String, val key: String, val purpose: OutboundLedger.Purpose
) {
    companion object {
        private val operatorKey = Regex("[a-zA-Z0-9_.-]{1,80}")
        fun withdrawal(authenticatedId: Long?, idempotencyKey: String?): EvmSpendAuthority {
            if (authenticatedId == null || authenticatedId <= 0 || idempotencyKey == null || !operatorKey.matches(idempotencyKey)) {
                throw EvmOutboundFields.invalid("Durable withdrawal requires an authenticated operator and one valid Idempotency-Key")
            }
            return EvmSpendAuthority("operator:$authenticatedId", idempotencyKey, OutboundLedger.Purpose.WITHDRAW)
        }

        fun queue(rowId: Long?, kind: QueueKind): EvmSpendAuthority {
            if (rowId == null || rowId <= 0) throw EvmOutboundFields.invalid("Durable EVM scheduler work requires a persisted queue ID")
            val purpose = if (kind == QueueKind.FUND_FEES) OutboundLedger.Purpose.FUND_FEES else OutboundLedger.Purpose.SWEEP
            return EvmSpendAuthority("wallet-scheduler", "${kind.name}:$rowId", purpose)
        }
    }

    enum class QueueKind { SWEEP_NATIVE, SWEEP_TOKEN, FUND_FEES }
}

data class EvmSubmission(val hash: String, val replay: Boolean)
data class EvmIntentStatus(val phase: String, val transactionHash: String?)

/** Only activated by the common gateway when explicitly configured at startup. */
@Service
class EvmDurableCoordinator(
    source: DataSource, private val properties: WalletProperties
) {
    private val jdbc = JdbcTemplate(source)
    private val ledger = OutboundLedger(jdbc, DataSourceTransactionManager(source), utcDay = ::databaseUtcDay)

    private fun databaseUtcDay(): LocalDate = checkNotNull(jdbc.execute(ConnectionCallback { connection ->
        // Read one authoritative UTC date on the same transactional connection
        // that locks the budget bucket. H2 is used only by the local fixtures.
        when (connection.metaData.databaseProductName) {
            "MySQL" -> connection.createStatement().use { statement ->
                statement.executeQuery("SELECT UTC_DATE()").use { result ->
                    check(result.next())
                    result.getObject(1, LocalDate::class.java)
                }
            }
            "H2" -> LocalDate.now(ZoneOffset.UTC)
            else -> error("Unsupported database for durable EVM budget")
        }
    }))

    @PostConstruct
    fun verifyDurableSchema() {
        if (!properties.operations.durableEvm) return
        val installed = jdbc.query(
            """SELECT TABLE_NAME, ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
               AND TABLE_NAME IN ('wallet_outbound_intent', 'wallet_outbound_reservation', 'wallet_outbound_day_budget',
                                  'wallet_outbound_day_hold', 'wallet_outbound_evm_lane')""".trimIndent(),
            { row, _ -> row.getString(1) to row.getString(2) }
        )
        check(installed.size == 5 && installed.all { "InnoDB".equals(it.second, ignoreCase = true) }) {
            "Durable EVM mode requires all five optional InnoDB wallet tables"
        }
        jdbc.queryForList("SELECT network_ref, account_ref, active_intent_id, floor_nonce FROM wallet_outbound_evm_lane WHERE 1=0")
    }

    internal fun status(authority: EvmSpendAuthority, network: String): EvmIntentStatus? =
        ledger.findScoped(authority.actor, network, authority.key)?.let {
            EvmIntentStatus(it.phase.name, it.transactionRef?.let { hash -> "0x$hash" })
        }

    internal fun execute(
        authority: EvmSpendAuthority, network: String, account: String, terms: List<String>,
        daily: DailyOutboundBudget.Limit?, pendingNonce: () -> BigInteger,
        sign: (BigInteger) -> EvmSignedEnvelope.Validated,
        beforeSubmit: () -> Unit, submit: (EvmSignedEnvelope.Validated) -> Unit,
        preflight: () -> Unit = {}
    ): EvmSubmission {
        val fingerprint = digest(listOf("wallet/evm/intent/v1", network, account) + terms +
            listOf(daily?.asset ?: "", daily?.amount?.toString() ?: "", daily?.maximum?.toString() ?: ""))
        fun prior() = ledger.findExact(authority.actor, network, authority.key, authority.purpose, fingerprint)
        try {
            prior()?.let { replay(it)?.let { existing -> return existing } }
            try {
                preflight()
            } catch (failure: Exception) {
                // A competing same-key attempt may have been accepted while the balance was read.
                // If it's still not acknowledged, propagate the failure without opening another request.
                prior()?.let { replay(it)?.let { existing -> return existing } }
                throw failure
            }
            val request = ledger.open(authority.actor, network, authority.key, authority.purpose, fingerprint)
            replay(request)?.let { return it }
            val nonce = pendingNonce()
            val resource = OutboundLedger.Resource.EvmNonce(network, account, nonce)
            ledger.reserveEvm(request.id, resource, daily)
            if (!ledger.beginSigning(request.id)) {
                throw EvmOutboundFields.unavailable("Existing EVM intent is already being signed")
            }
            // If the signer (or the process) fails here the intent remains
            // SIGNING. No worker retries signing or releases the account lane.
            val envelope = sign(nonce)
            ledger.recordSigned(request.id, envelope.hash)
            beforeSubmit()
            if (!ledger.beginSubmission(request.id)) {
                throw EvmOutboundFields.unavailable("Existing EVM intent is already being submitted")
            }
            try {
                submit(envelope)
                ledger.recordEvmAcceptance(request.id, resource, envelope.hash)
            } catch (failure: Exception) {
                // If DB connectivity is also lost, the committed SUBMITTING
                // state still blocks the lane. Never fall back to old sending.
                runCatching { ledger.markUnknown(request.id) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw EvmOutboundFields.unavailable("Durable EVM submission is uncertain; reconcile the existing intent")
            }
            return EvmSubmission(envelope.hash, replay = false)
        } catch (e: OutboundLedger.Conflict) {
            throw EvmOutboundFields.unavailable(e.message ?: "Durable EVM intent cannot proceed")
        }
    }

    private fun replay(request: OutboundLedger.Intent): EvmSubmission? = when (request.phase) {
        OutboundLedger.Phase.SUBMITTED, OutboundLedger.Phase.OBSERVED, OutboundLedger.Phase.CONFIRMED -> {
            val hash = request.transactionRef ?: error("Durable receipt is missing its transaction identity")
            EvmSubmission("0x$hash", replay = true)
        }
        OutboundLedger.Phase.REQUESTED, OutboundLedger.Phase.RESERVED -> null
        else -> throw EvmOutboundFields.unavailable("Existing EVM intent is unresolved or closed; do not issue a new payout")
    }

    private fun digest(terms: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (term in terms) {
            val bytes = term.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}
