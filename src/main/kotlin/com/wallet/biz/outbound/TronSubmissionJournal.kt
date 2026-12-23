package com.wallet.biz.outbound

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.RowMapper
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

data class TronSubmissionStatus(val phase: String, val transactionId: String?)

/** Fail-closed coordination for one authorized transfer on one pinned TRON network. */
internal class TronSubmissionJournal(jdbc: JdbcOperations, manager: PlatformTransactionManager) {
    private val db = jdbc
    private val changes = TransactionTemplate(manager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    @ConsistentCopyVisibility
    internal data class Authority private constructor(val scope: String) {
        companion object {
            fun withdrawal(operatorId: Long?, key: String?): Authority {
                if (operatorId == null || operatorId < 1 || key == null ||
                    !Regex("[A-Za-z0-9._:-]{1,96}").matches(key)) {
                    throw incorrect("Durable TRON withdrawals require an authenticated operator and Idempotency-Key")
                }
                return Authority("withdraw:$operatorId:$key")
            }

            fun scheduled(kind: Kind, rowId: Long?): Authority {
                if (rowId == null || rowId < 1) throw incorrect("No persisted TRON queue row")
                return Authority("schedule:${kind.name}:$rowId")
            }
        }
    }

    enum class Kind { SWEEP, FUND_FEES }

    internal data class Spend(val source: String, val recipient: String, val contract: String?, val units: Long, val feeLimit: Long?) {
        init {
            require(source.matches(TRON_ADDRESS) && recipient.matches(TRON_ADDRESS))
            require(contract == null || contract.matches(TRON_ADDRESS))
            require(units > 0 && ((contract == null && feeLimit == null) || (contract != null && feeLimit != null && feeLimit > 0)))
        }

        val fingerprint: ByteArray
            get() = digest(listOf(source, recipient, contract.orEmpty(), units.toString(), feeLimit?.toString().orEmpty())
                .joinToString("\u0000"))
    }

    internal data class Prepared(val transactionId: String, val wire: String)
    internal data class Ack(val transactionId: String, val replay: Boolean)

    internal fun status(network: String, authority: Authority): TronSubmissionStatus? =
        load(networkBytes(network), scope(authority), false)?.status()

    /**
     * The caller supplies its allowlisted/prepared transaction. Never keep a database transaction
     * open across node or signer calls. An acknowledgement callback may only mutate local DB.
     */
    internal fun submit(
        network: String,
        authority: Authority,
        intent: Spend,
        prepare: () -> Prepared,
        broadcast: (Prepared) -> String,
        onAcknowledged: (String) -> Unit
    ): Ack {
        return submitVerified(network, authority, intent, inspect = { Unit }, sign = { prepare() },
            broadcast = broadcast, onAcknowledged = onAcknowledged)
    }

    internal fun <Draft : Any> submitVerified(
        network: String,
        authority: Authority,
        intent: Spend,
        inspect: () -> Draft,
        ensureFresh: (Draft) -> Unit = {},
        sign: (Draft) -> Prepared,
        broadcast: (Prepared) -> String,
        onAcknowledged: (String) -> Unit
    ): Ack {
        val networkRef = networkBytes(network)
        val intentRef = scope(authority)
        val sourceRef = digest(intent.source)
        val fingerprint = intent.fingerprint
        val attempt = UUID.randomUUID().toString()

        // Duplicate read-only inspection may race. Only the durable claim
        // elects the single worker permitted to contact the signing material.
        load(networkRef, intentRef, false)?.let { return replay(it, fingerprint) }
        if (db.queryForObject(
                "SELECT COUNT(*) FROM wallet_tron_submission WHERE network_ref=? AND source_ref=? AND active_guard=1",
                Int::class.java, networkRef, sourceRef
            ) != 0) {
            load(networkRef, intentRef, false)?.let { return replay(it, fingerprint) }
            throw uncertain("This TRON sender has a different unresolved payment")
        }
        val inspected = inspect()
        val initial = atomic {
            db.update(
                """INSERT INTO wallet_tron_submission
                    (network_ref, scope_ref, source_ref, fingerprint, attempt, phase, active_guard)
                    VALUES (?,?,?,?,?,'PREPARING',1)
                    ON DUPLICATE KEY UPDATE attempt=attempt""".trimIndent(),
                networkRef, intentRef, sourceRef, fingerprint, attempt
            )
            val current = load(networkRef, intentRef, true)
                ?: throw uncertain("This TRON sender has a different unresolved payment")
            if (current.attempt == attempt) ensureFresh(inspected)
            current
        }
        if (initial.attempt != attempt) return replay(initial, fingerprint)

        // The claim is committed before calling a signer; failure or a process loss
        // here cannot authorize another signature for the same attempt.
        val draft = sign(inspected)
        val txid = transactionId(draft.transactionId) ?: throw uncertain("The TRON attempt has no verified transaction ID")
        val ready = draft.copy(transactionId = txid)
        atomic {
            check(db.update(
                """UPDATE wallet_tron_submission SET phase='SUBMITTING', tx_ref=?
                   WHERE network_ref=? AND scope_ref=? AND attempt=? AND phase='PREPARING'""".trimIndent(),
                hex.parseHex(txid), networkRef, intentRef, attempt
            ) == 1)
        }
        try {
            val acknowledged = transactionId(broadcast(ready))
            if (acknowledged != txid) throw uncertain("An unrelated TRON response cannot acknowledge this payment")
            atomic {
                check(db.update(
                    """UPDATE wallet_tron_submission SET phase='BROADCAST_ACKNOWLEDGED', active_guard=NULL
                       WHERE network_ref=? AND scope_ref=? AND attempt=? AND phase='SUBMITTING' AND tx_ref=?""".trimIndent(),
                    networkRef, intentRef, attempt, hex.parseHex(txid)
                ) == 1)
                onAcknowledged(txid)
                true
            }
        } catch (_: Exception) {
            // A restart, timeout, declined/malformed result or failure recording local effects
            // never clears the source lane. If this update fails, SUBMITTING itself holds it.
            try {
                atomic {
                    db.update(
                        """UPDATE wallet_tron_submission SET phase='OUTCOME_UNKNOWN'
                           WHERE network_ref=? AND scope_ref=? AND attempt=? AND phase='SUBMITTING' AND tx_ref=?""".trimIndent(),
                        networkRef, intentRef, attempt, hex.parseHex(txid)
                    )
                }
            } catch (_: Exception) { /* Keep the already committed attempt and hold. */ }
            throw uncertain("TRON outcome unknown; original transaction $txid; do not resubmit")
        }
        return Ack(txid, replay = false)
    }

    private fun replay(current: Row, fingerprint: ByteArray): Ack {
        if (!current.fingerprint.contentEquals(fingerprint)) {
            throw incorrect("This TRON payment key is already bound to a different request")
        }
        if (current.phase == Phase.BROADCAST_ACKNOWLEDGED) return Ack(checkNotNull(current.txid), replay = true)
        throw uncertain("TRON payment remains held${current.txid?.let { "; original transaction $it" }.orEmpty()}; do not resubmit")
    }

    private data class Row(val fingerprint: ByteArray, val attempt: String, val phase: Phase, val txid: String?) {
        fun status() = TronSubmissionStatus(phase.name, txid)
    }

    private enum class Phase { PREPARING, SUBMITTING, OUTCOME_UNKNOWN, BROADCAST_ACKNOWLEDGED }

    private fun load(network: ByteArray, scope: ByteArray, lock: Boolean): Row? = db.query(
        """SELECT fingerprint,attempt,phase,tx_ref FROM wallet_tron_submission
           WHERE network_ref=? AND scope_ref=?""".trimIndent() + if (lock) " FOR UPDATE" else "",
        RowMapper { row, _ ->
            val phase = Phase.valueOf(row.getString("phase"))
            val txid = row.getBytes("tx_ref")?.let(hex::formatHex)
            check((phase == Phase.PREPARING) == (txid == null))
            Row(row.getBytes("fingerprint"), row.getString("attempt"), phase, txid)
        }, network, scope
    ).singleOrNull()

    private fun <T : Any> atomic(work: () -> T): T = checkNotNull(changes.execute { work() })
    private fun scope(authority: Authority) = digest(authority.scope)

    companion object {
        private val hex = HexFormat.of()
        private val id = Regex("[a-fA-F0-9]{64}")
        private val TRON_ADDRESS = Regex("T[1-9A-HJ-NP-Za-km-z]{33}")
        fun transactionId(raw: String?): String? = raw?.takeIf { it.length == 64 && id.matches(it) }?.lowercase()
        private fun networkBytes(network: String): ByteArray = hex.parseHex(checkNotNull(transactionId(network)))
        private fun digest(raw: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(raw.encodeToByteArray())
        private fun incorrect(detail: String) = BizException(ErrorCode.ERROR_PARAM.code, detail)
        private fun uncertain(detail: String) = BizException(ErrorCode.API_NETWORK_BUSY.code, detail)
    }
}
