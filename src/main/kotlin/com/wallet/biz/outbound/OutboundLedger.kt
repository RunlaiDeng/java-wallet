package com.wallet.biz.outbound

import java.math.BigInteger
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.RowMapper
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

/**
 * Durable outbound primitives for offline testing. No HTTP endpoint, scheduler,
 * wallet RPC, signer, or broadcast client is connected to this class.
 */
internal class OutboundLedger(
    private val jdbc: JdbcOperations,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock = Clock.systemUTC()
) {
    private val dailyBudget = DailyOutboundBudget(jdbc)
    // A caller must not carry these locks across sign/RPC or roll a reservation
    // back after interacting with the outside world.
    private val transactions = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    enum class Purpose { WITHDRAW, SWEEP, FUND_FEES }

    enum class Phase {
        REQUESTED, RESERVED, SIGNING, SIGNED, SUBMITTING, UNKNOWN, SUBMITTED,
        OBSERVED, CONFIRMED, REORGED, CANCELLED_PRE_SIGN
    }

    @ConsistentCopyVisibility
    data class Intent internal constructor(
        val id: String,
        val network: String,
        val purpose: Purpose,
        val phase: Phase,
        val transactionRef: String?,
        val blockRef: String?
    )

    /** The service must supply a canonical fingerprint of the validated intent, not a client value. */
    fun open(actor: String, network: String, key: String, purpose: Purpose, fingerprint: String): Intent {
        require(actor.matches(scopePattern) && key.matches(scopePattern))
        require(network.matches(networkPattern))
        require(fingerprint.matches(hashPattern))
        return atomic {
            // Duplicate INSERT alone can acquire a shared lock in InnoDB and
            // deadlock when multiple retries upgrade to FOR UPDATE. A no-op
            // duplicate update takes the exclusive lock from the start and never
            // changes the original purpose or fingerprint.
            jdbc.update(
                """
                INSERT INTO wallet_outbound_intent
                (intent_id, actor_scope, network_ref, idempotency_key, purpose, fingerprint, phase)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE intent_id=intent_id
                """.trimIndent(),
                UUID.randomUUID().toString(), actor.bytes(), network.bytes(), key.bytes(),
                purpose.name, HexFormat.of().parseHex(fingerprint), Phase.REQUESTED.name
            )
            val row = jdbc.query(
                "$SELECT WHERE actor_scope=? AND network_ref=? AND idempotency_key=? FOR UPDATE",
                rowMapper, actor.bytes(), network.bytes(), key.bytes()
            ).singleOrNull() ?: error("No request found after opening outbound intent")
            if (row.intent.purpose != purpose || row.fingerprint != fingerprint) {
                throw Conflict("This idempotency key already has a different intent")
            }
            row.intent
        }
    }

    fun find(id: String): Intent? =
        jdbc.query("$SELECT WHERE intent_id=?", rowMapper, id).singleOrNull()?.intent

    /** All resources are claimed as one transaction. Competing rows cannot each acquire a portion. */
    fun reserve(id: String, resources: List<Resource>, daily: DailyOutboundBudget.Limit? = null): Intent {
        require(resources.isNotEmpty() && resources.size <= 250)
        val wanted = resources.map { it.key() }.sorted()
        require(wanted.distinct() == wanted && wanted.map { it.kind }.distinct().size == 1)
        if (wanted.first().kind == Kind.EVM_NONCE) require(wanted.size == 1)
        return atomic {
            val row = lock(id)
            require(wanted.all { it.network == row.network })
            if (row.phase == Phase.RESERVED) {
                if (held(id) != wanted) throw Conflict("This intent already holds different resources")
                dailyBudget.requireReplay(row, daily)
                return@atomic row
            }
            ensure(row, Phase.REQUESTED)
            if (daily != null) dailyBudget.claim(row, LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC), daily)
            for (key in wanted) {
                try {
                    jdbc.update(
                        "INSERT INTO wallet_outbound_reservation (network_ref, resource_kind, coordinate, intent_id) VALUES (?, ?, ?, ?)",
                        key.network.bytes(), key.kind.name, key.coordinate.bytes(), id
                    )
                } catch (_: DuplicateKeyException) {
                    throw Conflict("A spend resource is already reserved")
                }
            }
            change(row, Phase.RESERVED)
        }
    }

    /** Persist that signing started; only the first worker may call the signer. */
    fun beginSigning(id: String): Boolean = claimTransition(id, Phase.RESERVED, Phase.SIGNING)

    /** Records an expected transaction identity that an independent adapter has checked. */
    fun recordSigned(id: String, transactionRef: String): Intent = atomic {
        val row = lock(id)
        val tx = normalizedHash(transactionRef)
        if (row.phase == Phase.SIGNED && row.transactionRef == tx) return@atomic row
        ensure(row, Phase.SIGNING)
        change(row, Phase.SIGNED, tx = tx)
    }

    /** Persist that a submission attempt may occur; never retry by claiming a new nonce/output. */
    fun beginSubmission(id: String): Boolean = claimTransition(id, Phase.SIGNED, Phase.SUBMITTING)

    fun markUnknown(id: String): Intent = atomic {
        val row = lock(id)
        if (row.phase == Phase.UNKNOWN) return@atomic row
        ensure(row, Phase.SUBMITTING)
        change(row, Phase.UNKNOWN)
    }

    fun recordAcceptance(id: String, transactionRef: String): Intent = atomic {
        val row = lock(id)
        matchesTransaction(row, transactionRef)
        if (row.phase == Phase.SUBMITTED) return@atomic row
        ensure(row, Phase.SUBMITTING, Phase.UNKNOWN)
        change(row, Phase.SUBMITTED)
    }

    /** A later observer may also resolve an unknown submission by locating the same transaction. */
    fun observeInBlock(id: String, transactionRef: String, blockRef: String): Intent = atomic {
        val row = lock(id)
        matchesTransaction(row, transactionRef)
        val block = normalizedHash(blockRef)
        if (row.phase == Phase.OBSERVED && row.blockRef == block) return@atomic row
        ensure(row, Phase.SUBMITTING, Phase.UNKNOWN, Phase.SUBMITTED, Phase.REORGED)
        change(row, Phase.OBSERVED, block = block)
    }

    /** The caller supplies confirmation evidence after joining its configured canonical chain. */
    fun confirm(id: String, blockRef: String): Intent = atomic {
        val row = lock(id)
        if (row.blockRef != normalizedHash(blockRef)) throw Conflict("Confirmation is for a different inclusion")
        if (row.phase == Phase.CONFIRMED) return@atomic row
        ensure(row, Phase.OBSERVED)
        change(row, Phase.CONFIRMED)
    }

    /** Reorg markers retain the original spend claim. They do not enable another payout. */
    fun markReorged(id: String, oldBlockRef: String): Intent = atomic {
        val row = lock(id)
        if (row.blockRef != normalizedHash(oldBlockRef)) throw Conflict("Reorg is for a different inclusion")
        if (row.phase == Phase.REORGED) return@atomic row
        ensure(row, Phase.OBSERVED, Phase.CONFIRMED)
        change(row, Phase.REORGED)
    }

    /** Never release a reservation after a signing attempt has begun, even if its outcome is unknown. */
    fun cancelBeforeSigning(id: String): Intent = atomic {
        val row = lock(id)
        if (row.phase == Phase.CANCELLED_PRE_SIGN) return@atomic row
        ensure(row, Phase.REQUESTED, Phase.RESERVED)
        dailyBudget.releaseBeforeSigning(row)
        jdbc.update("DELETE FROM wallet_outbound_reservation WHERE intent_id=?", id)
        change(row, Phase.CANCELLED_PRE_SIGN)
    }

    private fun claimTransition(id: String, from: Phase, to: Phase): Boolean = atomic {
        val row = lock(id)
        if (row.phase == to) return@atomic false
        ensure(row, from)
        change(row, to)
        true
    }

    private fun held(id: String): List<Key> =
        jdbc.query(
            "SELECT network_ref, resource_kind, coordinate FROM wallet_outbound_reservation WHERE intent_id=?",
            RowMapper { r, _ -> Key(r.getBytes("network_ref").decodeToString(),
                Kind.valueOf(r.getString("resource_kind")), r.getBytes("coordinate").decodeToString()) }, id
        ).sorted()

    private fun lock(id: String): Intent =
        jdbc.query("$SELECT WHERE intent_id=? FOR UPDATE", rowMapper, id).singleOrNull()?.intent
            ?: throw Conflict("Unknown outbound intent")

    private fun change(row: Intent, phase: Phase, tx: String? = row.transactionRef, block: String? = row.blockRef): Intent {
        check(jdbc.update(
            "UPDATE wallet_outbound_intent SET phase=?, tx_ref=?, block_ref=? WHERE intent_id=?",
            phase.name, tx?.bytes(), block?.bytes(), row.id
        ) == 1)
        return row.copy(phase = phase, transactionRef = tx, blockRef = block)
    }

    private fun ensure(row: Intent, vararg expected: Phase) {
        if (row.phase !in expected) throw Conflict("Outbound intent is not ready for this transition")
    }

    private fun matchesTransaction(row: Intent, tx: String) {
        if (row.transactionRef != normalizedHash(tx)) throw Conflict("Observation is for a different transaction")
    }

    private fun <T : Any> atomic(run: () -> T): T = checkNotNull(transactions.execute { run() })

    class Conflict(message: String) : IllegalStateException(message)

    sealed interface Resource {
        data class EvmNonce(val network: String, val account: String, val nonce: BigInteger) : Resource
        data class Utxo(val network: String, val transactionRef: String, val outputIndex: Long) : Resource
    }

    private fun Resource.key(): Key = when (this) {
        is Resource.EvmNonce -> {
            require(evmNetwork.matches(network) && evmAccount.matches(account) && nonce.signum() >= 0 && nonce.bitLength() <= 64)
            Key(network, Kind.EVM_NONCE, "${account.lowercase(Locale.ROOT)}:${nonce}")
        }
        is Resource.Utxo -> {
            require(utxoNetwork.matches(network) && outputIndex in 0..0xffffffffL)
            Key(network, Kind.UTXO, "${normalizedHash(transactionRef)}:${outputIndex}")
        }
    }

    private enum class Kind { EVM_NONCE, UTXO }

    private data class Key(val network: String, val kind: Kind, val coordinate: String) : Comparable<Key> {
        override fun compareTo(other: Key): Int = compareValuesBy(this, other, Key::network, Key::kind, Key::coordinate)
    }

    private data class Row(val intent: Intent, val fingerprint: String)

    private companion object {
        const val SELECT = "SELECT intent_id, network_ref, purpose, phase, tx_ref, block_ref, fingerprint FROM wallet_outbound_intent"
        val scopePattern = Regex("[a-zA-Z0-9_.:/-]{1,96}")
        val evmNetwork = Regex("eip155:[1-9][0-9]{0,30}")
        val utxoNetwork = Regex("bip122:[a-f0-9]{32}")
        val networkPattern = Regex("${evmNetwork.pattern}|${utxoNetwork.pattern}")
        val evmAccount = Regex("0x[a-fA-F0-9]{40}")
        val hashPattern = Regex("[a-f0-9]{64}")

        val rowMapper = RowMapper { r, _ ->
            Row(
                Intent(
                    r.getString("intent_id"), r.getBytes("network_ref").decodeToString(),
                    Purpose.valueOf(r.getString("purpose")), Phase.valueOf(r.getString("phase")),
                    r.getBytes("tx_ref")?.decodeToString(), r.getBytes("block_ref")?.decodeToString()
                ),
                HexFormat.of().formatHex(r.getBytes("fingerprint"))
            )
        }

        fun String.bytes(): ByteArray = toByteArray(Charsets.US_ASCII)

        fun normalizedHash(value: String): String {
            val data = value.lowercase(Locale.ROOT).removePrefix("0x")
            require(data.matches(hashPattern))
            return data
        }
    }
}
