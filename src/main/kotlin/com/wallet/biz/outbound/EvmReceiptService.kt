package com.wallet.biz.outbound

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.rpc.RpcClient
import jakarta.annotation.PostConstruct
import java.math.BigInteger
import javax.sql.DataSource
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Service

/** This service writes only observations, never payout/budget/account state. */
@Service
class EvmReceiptService(source: DataSource, private val properties: WalletProperties, private val rpcClient: RpcClient) {
    private val jdbc = JdbcTemplate(source)

    @PostConstruct
    fun verifySchema() {
        if (!properties.operations.evmReceiptObservation) return
        check(properties.operations.durableEvm) { "EVM receipt observation requires durable EVM mode" }
        check(properties.operations.evmReceiptConfirmationTarget in 1..10_000) { "Invalid EVM receipt confirmation target" }
        val engine = jdbc.queryForObject(
            """SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
               AND TABLE_NAME='wallet_evm_receipt_observation'""".trimIndent(), String::class.java
        )
        check("InnoDB".equals(engine, ignoreCase = true)) { "EVM receipt observation requires its optional InnoDB table" }
        jdbc.queryForList("$SELECT_OBSERVATION AND 1=0", "")
    }

    fun observeWithdrawal(operator: Long?, key: String?): EvmReceiptObservation =
        observe(EvmSpendAuthority.withdrawal(operator, key)) { EvmReceiptRpc(rpcClient.getETHRpcUrl()) }

    internal fun observe(authority: EvmSpendAuthority, read: () -> EvmReceiptReads): EvmReceiptObservation {
        val ops = properties.operations
        if (!ops.durableEvm || !ops.evmReceiptObservation)
            throw EvmOutboundFields.invalid("EVM receipt observation is not enabled")
        check(ops.evmReceiptConfirmationTarget in 1..10_000)
        val chain = EvmOutboundFields.chainId(properties.tokencore.ethereumChainId)
        try {
            // No network I/O before matching the authorized actor and the
            // existing bound transaction hash and nonce reservation.
            val scope = findScope(authority, chain) ?: throw EvmOutboundFields.invalid("No observable EVM intent found")
            val before = load(scope)
            val result = if (before?.reorged == true) {
                EvmReceiptVerifier.Result(EvmReceiptObservation(scope.hash, "REORG_DETECTED",
                    before.anchor.hash, before.anchor.height.toString()))
            } else EvmReceiptVerifier(read(), ops.evmReceiptConfirmationTarget).verify(scope, before)
            if (chain != EvmOutboundFields.chainId(properties.tokencore.ethereumChainId) ||
                scope != findScope(authority, chain)) throw uncertain()
            when {
                result.newlyObserved != null -> save(scope, result.newlyObserved)
                before?.reorged == false && result.response.observation == "REORG_DETECTED" -> reorg(scope, before)
                load(scope) != before -> throw uncertain()
            }
            return result.response
        } catch (e: BizException) {
            throw e
        } catch (_: Exception) {
            throw uncertain()
        }
    }

    private fun findScope(authority: EvmSpendAuthority, chain: BigInteger): EvmReceiptScope? {
        val rows = jdbc.query(
            """SELECT i.intent_id, i.phase, i.tx_ref, r.coordinate FROM wallet_outbound_intent i
               JOIN wallet_outbound_reservation r ON r.intent_id=i.intent_id AND r.network_ref=i.network_ref
               WHERE i.actor_scope=? AND i.network_ref=? AND i.idempotency_key=? AND i.purpose=?
               AND r.resource_kind='EVM_NONCE'""".trimIndent(),
            RowMapper { row, _ ->
                val phase = OutboundLedger.Phase.valueOf(row.getString("phase"))
                val tx = row.getBytes("tx_ref")?.decodeToString()
                if (phase !in observable || tx == null) return@RowMapper null
                check(rawHash.matches(tx))
                val coordinate = row.getBytes("coordinate").decodeToString()
                val position = coordinate.indexOf(':')
                check(position == 42)
                val account = EvmOutboundFields.address(coordinate.substring(0, position))
                check(coordinate.substring(0, position) == account)
                val rawNonce = coordinate.substring(position + 1)
                val nonce = EvmOutboundFields.nonce(rawNonce.toBigIntegerOrNull())
                check(rawNonce == nonce.toString())
                EvmReceiptScope(row.getString("intent_id"), chain, "0x$tx", account, nonce)
            }, authority.actor.bytes(), "eip155:$chain".bytes(), authority.key.bytes(), authority.purpose.name
        )
        check(rows.size <= 1)
        return rows.singleOrNull()
    }

    private fun load(scope: EvmReceiptScope): EvmSavedObservation? = jdbc.query(SELECT_OBSERVATION,
        RowMapper { row, _ ->
            check(row.getBytes("tx_ref").decodeToString() == scope.hash.drop(2))
            val hash = row.getBytes("block_ref").decodeToString()
            check(rawHash.matches(hash))
            val rawHeight = row.getBytes("block_height").decodeToString()
            val height = rawHeight.toBigInteger()
            check(height.signum() >= 0 && height.bitLength() <= 64 && rawHeight == height.toString())
            val index = row.getInt("tx_index")
            val status = row.getInt("execution_status")
            val reorganized = row.getInt("reorged")
            check(index >= 0 && status in 0..1 && reorganized in 0..1)
            EvmSavedObservation(EvmBlockAnchor(height, "0x$hash", index, status == 1), reorganized == 1)
        }, scope.intentId
    ).singleOrNull()

    private fun save(scope: EvmReceiptScope, anchor: EvmBlockAnchor) {
        try {
            check(jdbc.update(
                """INSERT INTO wallet_evm_receipt_observation
                   (intent_id,tx_ref,block_height,block_ref,tx_index,execution_status,reorged)
                   VALUES (?,?,?,?,?,?,0)""".trimIndent(), scope.intentId, scope.hash.drop(2).bytes(), anchor.height.toString().bytes(),
                anchor.hash.drop(2).bytes(), anchor.transactionIndex, if (anchor.succeeded) 1 else 0
            ) == 1)
        } catch (_: DuplicateKeyException) {
            // A competing independently verified identical insert may win.
            // A different or revoked anchor requires a fresh observation.
            if (load(scope) != EvmSavedObservation(anchor, false)) throw uncertain()
        }
    }

    private fun reorg(scope: EvmReceiptScope, before: EvmSavedObservation) {
        val changed = jdbc.update(
            """UPDATE wallet_evm_receipt_observation SET reorged=1
               WHERE intent_id=? AND tx_ref=? AND block_height=? AND block_ref=? AND reorged=0""".trimIndent(),
            scope.intentId, scope.hash.drop(2).bytes(), before.anchor.height.toString().bytes(), before.anchor.hash.drop(2).bytes()
        )
        if (changed != 1 && load(scope) != before.copy(reorged = true)) throw uncertain()
    }

    private fun uncertain() = EvmOutboundFields.unavailable("EVM observation could not be safely verified; try the same intent later")

    private companion object {
        const val SELECT_OBSERVATION = """SELECT tx_ref,block_height,block_ref,tx_index,execution_status,reorged
               FROM wallet_evm_receipt_observation WHERE intent_id=?"""
        val rawHash = Regex("[a-f0-9]{64}")
        val observable = setOf(OutboundLedger.Phase.SUBMITTING, OutboundLedger.Phase.UNKNOWN, OutboundLedger.Phase.SUBMITTED,
            OutboundLedger.Phase.OBSERVED, OutboundLedger.Phase.CONFIRMED, OutboundLedger.Phase.REORGED)
        fun String.bytes() = toByteArray(Charsets.US_ASCII)
    }
}
