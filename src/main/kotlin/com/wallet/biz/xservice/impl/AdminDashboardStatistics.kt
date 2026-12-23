package com.wallet.biz.xservice.impl

import com.wallet.repository.AddressRepository
import com.wallet.repository.DepositRepository
import com.wallet.repository.WithdrawRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.YearMonth

/** Read-only historical row counts; this does not represent balances or settlement. */
@Service
class AdminDashboardStatistics(
    private val addresses: AddressRepository,
    private val deposits: DepositRepository,
    private val withdrawals: WithdrawRepository
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun snapshot(): Map<String, Any> {
        val addressCount = addresses.count()
        val withdrawCount = withdrawals.count()
        var depositCount = 0L
        val chainCounts = sortedMapOf<String, Long>()
        val monthCounts = sortedMapOf<YearMonth, Long>()
        var unknownDate = 0L
        // A single aggregate query supplies the two deposit charts and their
        // shared total, without loading any deposit, address or withdrawal entity.
        for (bucket in deposits.dashboardBuckets()) {
            depositCount = Math.addExact(depositCount, bucket.entries)
            chainCounts.merge(bucket.chain ?: "UNKNOWN", bucket.entries, Math::addExact)
            if (bucket.year != null && bucket.year > 0 && bucket.month != null && bucket.month in 1..12) {
                monthCounts.merge(YearMonth.of(bucket.year, bucket.month), bucket.entries, Math::addExact)
            } else {
                unknownDate = Math.addExact(unknownDate, bucket.entries)
            }
        }
        val dateLabels = monthCounts.keys.map { "${it.year}-${it.monthValue}" }.toMutableList()
        val dateValues = monthCounts.values.toMutableList()
        if (unknownDate != 0L) {
            dateLabels.add("unknown")
            dateValues.add(unknownDate)
        }
        return mapOf(
            "totalAddress" to addressCount,
            "totalDeposit" to depositCount,
            "totalWithdraw" to withdrawCount,
            "totalTx" to Math.addExact(depositCount, withdrawCount),
            "pieChart" to mapOf("labels" to chainCounts.keys.toList(), "data" to chainCounts.values.toList()),
            "areaChart" to mapOf("labels" to dateLabels, "data" to dateValues)
        )
    }
}
