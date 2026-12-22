package com.wallet.biz.outbound

import java.math.BigInteger
import java.time.LocalDate
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.RowMapper

/** Caller must hold the corresponding outbound intent row lock in the same DB transaction. */
internal class DailyOutboundBudget(private val jdbc: JdbcOperations) {
    data class Limit(val asset: String, val amount: BigInteger, val maximum: BigInteger) {
        init {
            require(asset.matches(assetPattern))
            require(amount.signum() > 0 && amount.bitLength() <= 256)
            require(maximum.signum() > 0 && maximum.bitLength() <= 256)
        }
    }

    private data class Hold(val asset: String, val day: LocalDate, val amount: BigInteger)

    fun claim(intent: OutboundLedger.Intent, day: LocalDate, limit: Limit) {
        require(find(intent.id) == null)
        val existing = lockBucket(intent.network, limit.asset, day)
        val after = existing.add(limit.amount)
        if (after > limit.maximum) throw OutboundLedger.Conflict("Daily amount budget would be exceeded")
        update(intent.network, limit.asset, day, after)
        jdbc.update(
            """
            INSERT INTO wallet_outbound_day_hold (intent_id, asset_ref, budget_day, amount, released)
            VALUES (?, ?, ?, ?, FALSE)
            """.trimIndent(), intent.id, limit.asset.bytes(), day, limit.amount.word()
        )
    }

    /** A replay returns the original day/amount without consuming another day's allowance. */
    fun requireReplay(intent: OutboundLedger.Intent, limit: Limit?) {
        val original = find(intent.id)
        val same = when {
            original == null -> limit == null
            limit == null -> false
            else -> original.asset == limit.asset && original.amount == limit.amount
        }
        if (!same) throw OutboundLedger.Conflict("This intent already has different daily accounting terms")
    }

    /** Only the ledger's pre-sign cancellation transition is permitted to call this. */
    fun releaseBeforeSigning(intent: OutboundLedger.Intent) {
        val hold = find(intent.id) ?: return
        val existing = lockBucket(intent.network, hold.asset, hold.day)
        val after = existing.subtract(hold.amount)
        check(after.signum() >= 0) { "Daily budget hold is inconsistent with the bucket" }
        update(intent.network, hold.asset, hold.day, after)
        check(jdbc.update("UPDATE wallet_outbound_day_hold SET released=TRUE WHERE intent_id=? AND released=FALSE", intent.id) == 1)
    }

    private fun find(id: String): Hold? =
        jdbc.query(
            "SELECT asset_ref, budget_day, amount FROM wallet_outbound_day_hold WHERE intent_id=? AND released=FALSE",
            RowMapper { r, _ -> Hold(
                r.getBytes("asset_ref").decodeToString(), r.getObject("budget_day", LocalDate::class.java),
                BigInteger(1, r.getBytes("amount"))
            ) },
            id
        ).singleOrNull()

    private fun lockBucket(network: String, asset: String, day: LocalDate): BigInteger {
        // Use one lock order from the outer intent through budget then resource
        // rows, including cancellation. Exclusive duplicate locking avoids
        // read-to-write upgrades for simultaneous requests on an existing bucket.
        jdbc.update(
            """
            INSERT INTO wallet_outbound_day_budget (network_ref, asset_ref, budget_day, used_amount)
            VALUES (?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE used_amount=used_amount
            """.trimIndent(), network.bytes(), asset.bytes(), day, BigInteger.ZERO.word()
        )
        return jdbc.query(
            """
            SELECT used_amount FROM wallet_outbound_day_budget
            WHERE network_ref=? AND asset_ref=? AND budget_day=? FOR UPDATE
            """.trimIndent(),
            RowMapper { r, _ -> BigInteger(1, r.getBytes("used_amount")) },
            network.bytes(), asset.bytes(), day
        ).single()
    }

    private fun update(network: String, asset: String, day: LocalDate, used: BigInteger) {
        check(jdbc.update(
            "UPDATE wallet_outbound_day_budget SET used_amount=? WHERE network_ref=? AND asset_ref=? AND budget_day=?",
            used.word(), network.bytes(), asset.bytes(), day
        ) == 1)
    }

    private companion object {
        val assetPattern = Regex("[a-z0-9][a-z0-9:_.-]{0,95}")

        fun String.bytes(): ByteArray = toByteArray(Charsets.US_ASCII)

        /** Unsigned integer word. MySQL DECIMAL's 65-digit ceiling is too low for this range. */
        fun BigInteger.word(): ByteArray {
            require(signum() >= 0 && bitLength() <= 256)
            val signed = toByteArray()
            val from = (signed.size - 32).coerceAtLeast(0)
            val size = signed.size - from
            return ByteArray(32).also { signed.copyInto(it, 32 - size, from, signed.size) }
        }
    }
}
