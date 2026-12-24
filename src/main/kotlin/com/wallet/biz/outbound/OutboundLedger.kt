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
 * Durable spend bookkeeping. External I/O never runs while one of these
 * database transactions owns the intent, account lane, budget, or resource lock.
 */
internal class OutboundLedger(
    private val jdbc: JdbcOperations,
    transactionManager: PlatformTransactionManager,
    clock: Clock = Clock.systemUTC(),
    private val utcDay: () -> LocalDate = { LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC) },
    private val exposureFixture: EvmExposureFixturePermit? = null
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
            if (exposureFixture != null) {
                if (network != EvmExposureFixturePermit.network) throw Conflict("Exposure fixture requires Sepolia")
                requireExposureHistory()
            }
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
            val exact = row.requireExact(purpose, fingerprint)
            if (exposureFixture != null) {
                jdbc.update(
                    "INSERT INTO wallet_outbound_evm_research_origin (intent_id) VALUES (?) ON DUPLICATE KEY UPDATE intent_id=intent_id",
                    exact.id
                )
            }
            exact
        }
    }

    /** Do not infer an old exposure from a fingerprint, a daily cap or an ACK. */
    internal fun requireExposureHistory() {
        check(exposureFixture != null)
        val unknown = jdbc.queryForObject(
            """SELECT COUNT(*) FROM wallet_outbound_intent i
               LEFT JOIN wallet_outbound_evm_research_origin o ON o.intent_id=i.intent_id
               LEFT JOIN wallet_outbound_evm_exposure e ON e.intent_id=i.intent_id
               LEFT JOIN wallet_outbound_evm_lane l ON l.network_ref=e.network_ref AND l.account_ref=e.account_ref
               WHERE o.intent_id IS NULL OR
                   (i.phase IN ('REQUESTED','RESERVED','CANCELLED_PRE_SIGN') AND e.intent_id IS NOT NULL) OR
                   (i.phase NOT IN ('REQUESTED','RESERVED','CANCELLED_PRE_SIGN') AND e.intent_id IS NULL) OR
                   (e.intent_id IS NOT NULL AND (e.network_ref <> i.network_ref OR e.fingerprint <> i.fingerprint OR
                       l.active_intent_id IS NULL OR l.active_intent_id <> i.intent_id OR
                       (e.tx_ref IS NULL AND i.tx_ref IS NOT NULL) OR (e.tx_ref IS NOT NULL AND i.tx_ref IS NULL) OR
                       e.tx_ref <> i.tx_ref))""".trimIndent(),
            Int::class.java
        )
        val unexplainedFloor = jdbc.queryForObject(
            """SELECT COUNT(*) FROM wallet_outbound_evm_lane l
               LEFT JOIN wallet_outbound_evm_exposure e ON e.network_ref=l.network_ref AND e.account_ref=l.account_ref
               WHERE l.floor_nonce IS NOT NULL AND e.intent_id IS NULL""".trimIndent(),Int::class.java)
        if (unknown != 0 || unexplainedFloor != 0) throw Conflict("Exposure fixture contains unknown or inconsistent historical intents")
    }

    fun find(id: String): Intent? =
        jdbc.query("$SELECT WHERE intent_id=?", rowMapper, id).singleOrNull()?.intent

    fun findScoped(actor: String, network: String, key: String): Intent? =
        scopedRow(actor, network, key)?.intent

    /** Early replay may be resolved without creating a request, taking a lane or touching RPC balances. */
    fun findExact(actor: String, network: String, key: String, purpose: Purpose, fingerprint: String): Intent? {
        require(fingerprint.matches(hashPattern))
        return scopedRow(actor, network, key)?.requireExact(purpose, fingerprint)
    }

    private fun scopedRow(actor: String, network: String, key: String): Row? {
        require(actor.matches(scopePattern) && network.matches(networkPattern) && key.matches(scopePattern))
        return jdbc.query(
            "$SELECT WHERE actor_scope=? AND network_ref=? AND idempotency_key=?",
            rowMapper, actor.bytes(), network.bytes(), key.bytes()
        ).singleOrNull()
    }

    /** All resources are claimed as one transaction. Competing rows cannot each acquire a portion. */
    fun reserve(id: String, resources: List<Resource>, daily: DailyOutboundBudget.Limit? = null): Intent {
        check(exposureFixture == null) { "Exposure fixture only uses the exact EVM lane reservation" }
        return reserve(id, resources, daily, evmLane = null)
    }

    /** Claim one account lane and one precise nonce, atomically with any day budget. */
    fun reserveEvm(id: String, resource: Resource.EvmNonce, daily: DailyOutboundBudget.Limit?): Intent =
        reserve(id, listOf(resource), daily, resource)

    private fun reserve(
        id: String, resources: List<Resource>, daily: DailyOutboundBudget.Limit?, evmLane: Resource.EvmNonce?
    ): Intent {
        require(resources.isNotEmpty() && resources.size <= 250)
        val wanted = resources.map { it.key() }.sorted()
        require(wanted.distinct() == wanted && wanted.map { it.kind }.distinct().size == 1)
        if (wanted.first().kind == Kind.EVM_NONCE) require(wanted.size == 1)
        return atomic {
            val row = lock(id)
            require(wanted.all { it.network == row.network })
            val lane = evmLane?.let { lockEvmLane(it) }
            if (row.phase == Phase.RESERVED) {
                if (lane != null && lane.active != id) throw Conflict("This intent does not own the EVM account lane")
                if (held(id) != wanted) throw Conflict("This intent already holds different resources")
                dailyBudget.requireReplay(row, daily)
                return@atomic row
            }
            ensure(row, Phase.REQUESTED)
            if (evmLane != null && lane != null) {
                if (lane.active != null) throw Conflict("EVM account has an unresolved outbound intent")
                if (lane.floor != null && evmLane.nonce < lane.floor) {
                    throw Conflict("Observed pending nonce has not caught up with the durable floor")
                }
                check(jdbc.update(
                    "UPDATE wallet_outbound_evm_lane SET active_intent_id=? WHERE network_ref=? AND account_ref=?",
                    id, evmLane.network.bytes(), evmLane.account.lowercase(Locale.ROOT).bytes()
                ) == 1)
            }
            if (daily != null) dailyBudget.claim(row, utcDay(), daily)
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
    fun beginSigning(id: String): Boolean {
        check(exposureFixture == null) { "Exposure fixture signing claim requires exact monetary hold" }
        return claimTransition(id, Phase.RESERVED, Phase.SIGNING)
    }

    /** One transaction both records the exact money bound and claims SIGNING. */
    internal fun beginExposureFixtureSigning(
        id: String, resource: Resource.EvmNonce, fingerprint: String,
        plan: EvmExposurePlan, snapshot: EvmPendingExposureBalance
    ): Boolean = atomic {
        check(exposureFixture != null)
        val stored = lockRow(id)
        val row = stored.intent
        if (row.phase == Phase.SIGNING) return@atomic false
        ensure(row, Phase.RESERVED)
        if (row.network != EvmExposureFixturePermit.network || stored.fingerprint != fingerprint ||
            row.network != resource.network || held(id) != listOf(resource.key()))
            throw Conflict("Exposure intent coordinates do not match")
        if (lockEvmLane(resource).active != id) throw Conflict("Exposure intent does not own the account lane")
        if (jdbc.queryForObject("SELECT COUNT(*) FROM wallet_outbound_evm_research_origin WHERE intent_id=?", Int::class.java,id) != 1)
            throw Conflict("Exposure fixture intent origin is unknown")
        plan.verifyBalance(snapshot)
        try {
            jdbc.update(
                """INSERT INTO wallet_outbound_evm_exposure
                   (intent_id,network_ref,account_ref,nonce_ref,fingerprint,native_principal_wei,
                    native_max_fee_wei,gas_price_wei,gas_limit,tx_to,calldata_hash,
                    token_contract,token_recipient,token_principal_units)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""".trimIndent(),
                id,resource.network.bytes(),resource.account.lowercase(Locale.ROOT).bytes(),resource.nonce.toString().bytes(),
                HexFormat.of().parseHex(fingerprint),plan.nativePrincipalWei.exposureWord(),plan.maximumFeeWei.exposureWord(),
                plan.gasPriceWei.exposureWord(),plan.gasLimit.exposureWord(),plan.destination.bytes(),
                HexFormat.of().parseHex(plan.calldataHash),plan.tokenContract?.bytes(),plan.tokenRecipient?.bytes(),
                plan.tokenPrincipalUnits?.exposureWord()
            )
        } catch (_: DuplicateKeyException) {
            throw Conflict("Exposure fixture account or intent already has an unresolved monetary hold")
        }
        change(row, Phase.SIGNING)
        true
    }

    private fun BigInteger.exposureWord(): ByteArray {
        require(EvmExposurePlan.uint(this))
        val signed = toByteArray()
        val start = (signed.size - 32).coerceAtLeast(0)
        return ByteArray(32).also { signed.copyInto(it,32-(signed.size-start),start,signed.size) }
    }

    /** Records an expected transaction identity that an independent adapter has checked. */
    fun recordSigned(id: String, transactionRef: String): Intent = atomic {
        val row = lock(id)
        val tx = normalizedHash(transactionRef)
        if (row.phase == Phase.SIGNED && row.transactionRef == tx) return@atomic row
        ensure(row, Phase.SIGNING)
        if (exposureFixture != null) check(jdbc.update(
            "UPDATE wallet_outbound_evm_exposure SET tx_ref=? WHERE intent_id=? AND tx_ref IS NULL",
            tx.bytes(),id) == 1) { "Exposure fixture is missing its immutable hold" }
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
        check(exposureFixture == null) { "Exposure fixture must use the EVM lane-specific acceptance" }
        val row = lock(id)
        matchesTransaction(row, transactionRef)
        if (row.phase == Phase.SUBMITTED) return@atomic row
        ensure(row, Phase.SUBMITTING, Phase.UNKNOWN)
        change(row, Phase.SUBMITTED)
    }

    /** Only the gateway's matching node receipt may release a durable EVM lane. */
    fun recordEvmAcceptance(id: String, resource: Resource.EvmNonce, transactionRef: String): Intent = atomic {
        val row = lock(id)
        matchesTransaction(row, transactionRef)
        if (row.network != resource.network || held(id) != listOf(resource.key())) {
            throw Conflict("Acceptance does not match the reserved EVM resource")
        }
        if (row.phase == Phase.SUBMITTED) return@atomic row
        ensure(row, Phase.SUBMITTING, Phase.UNKNOWN)
        val lane = lockEvmLane(resource)
        if (lane.active != id) throw Conflict("EVM account lane has a different active intent")
        val next = resource.nonce.add(BigInteger.ONE)
        val sql = if (exposureFixture != null) {
            val tx = jdbc.queryForObject("SELECT tx_ref FROM wallet_outbound_evm_exposure WHERE intent_id=?",
                ByteArray::class.java,id)?.decodeToString()
            if (tx != normalizedHash(transactionRef)) throw Conflict("Exposure fixture hash does not match hold")
            // A synthetic ACK is not finality. No release, even at ACK/reorg.
            """UPDATE wallet_outbound_evm_lane SET floor_nonce=?
               WHERE network_ref=? AND account_ref=? AND active_intent_id=?""".trimIndent()
        } else """UPDATE wallet_outbound_evm_lane SET active_intent_id=NULL, floor_nonce=?
               WHERE network_ref=? AND account_ref=? AND active_intent_id=?""".trimIndent()
        check(jdbc.update(sql,next.toString().bytes(), resource.network.bytes(),
            resource.account.lowercase(Locale.ROOT).bytes(), id) == 1)
        change(row, Phase.SUBMITTED)
    }

    private data class EvmLane(val active: String?, val floor: BigInteger?)

    private fun lockEvmLane(evm: Resource.EvmNonce): EvmLane {
        val network = evm.network.bytes()
        val account = evm.account.lowercase(Locale.ROOT).bytes()
        jdbc.update(
            """INSERT INTO wallet_outbound_evm_lane (network_ref, account_ref) VALUES (?, ?)
               ON DUPLICATE KEY UPDATE account_ref=account_ref""".trimIndent(), network, account
        )
        return jdbc.query(
            """SELECT active_intent_id, floor_nonce FROM wallet_outbound_evm_lane
               WHERE network_ref=? AND account_ref=? FOR UPDATE""".trimIndent(),
            RowMapper { r, _ -> EvmLane(
                r.getString("active_intent_id"), r.getBytes("floor_nonce")?.decodeToString()?.toBigInteger()
            ) },
            network, account
        ).single()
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
        if (exposureFixture != null && jdbc.queryForObject(
                "SELECT COUNT(*) FROM wallet_outbound_evm_exposure WHERE intent_id=?", Int::class.java,id) != 0)
            throw Conflict("An exposure hold cannot be released by cancellation")
        // Match the exact reserved EVM account and this intent ID. In the
        // optional EVM schema, acquire the account row before budget/resource
        // changes (same lock order as reserveEvm). A plain generic reservation
        // may not own a lane; zero matching rows changes no other owner.
        val evmKey = held(id).singleOrNull()?.takeIf { it.kind == Kind.EVM_NONCE }
        if (evmKey != null) {
            val account = evmKey.coordinate.substringBefore(':')
            check(evmKey.network == row.network && evmAccount.matches(account))
            jdbc.update(
                """UPDATE wallet_outbound_evm_lane SET active_intent_id=NULL
                   WHERE network_ref=? AND account_ref=? AND active_intent_id=?""".trimIndent(),
                evmKey.network.bytes(), account.lowercase(Locale.ROOT).bytes(), id
            )
        }
        // Preserve floor_nonce and historical submitted/uncertain spend
        // evidence. Release only a pre-sign hold, atomically with cancellation.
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

    private fun lockRow(id: String): Row =
        jdbc.query("$SELECT WHERE intent_id=? FOR UPDATE", rowMapper, id).singleOrNull()
            ?: throw Conflict("Unknown outbound intent")

    private fun lock(id: String): Intent = lockRow(id).intent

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

    private data class Row(val intent: Intent, val fingerprint: String) {
        fun requireExact(purpose: Purpose, expected: String): Intent {
            if (intent.purpose != purpose || fingerprint != expected)
                throw Conflict("This idempotency key already has a different intent")
            return intent
        }
    }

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
