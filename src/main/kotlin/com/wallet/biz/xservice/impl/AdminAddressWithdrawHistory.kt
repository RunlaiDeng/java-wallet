package com.wallet.biz.xservice.impl

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.QAddress
import com.wallet.entity.domain.QWithdraw
import com.wallet.entity.domain.Withdraw
import com.wallet.repository.AddressRepository
import com.wallet.repository.WithdrawRepository
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.Date

/** Stored admin metadata only. No access to signing, withdrawal, or key export services. */
@Service
class AdminAddressWithdrawHistory(private val addresses: AddressRepository, private val withdrawals: WithdrawRepository) {
    private companion object {
        val addressSort = setOf("id", "createdAt", "chainType", "autoCollect")
        val withdrawSort = setOf("id", "createdAt", "chainType", "tokenSymbol", "amount", "withdrawType")
        val collectLabels = mapOf(0 to "不自动归集", 1 to "自动归集")
        val withdrawLabels = mapOf(100 to "提现", 200 to "归集", 300 to "发送gas手续费")
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun addressPage(page: Int, size: Int, search: String, sort: String, order: String): AdminHistoryPage<AdminAddressRow> {
        val request = request(page, size, search, sort, order, addressSort)
        val q = QAddress.address1
        val text = search.trim()
        var predicate = q.id.isNotNull
        if (text.isNotEmpty()) {
            val status = matchingLabels(collectLabels, text)
            var match = q.address.containsIgnoreCase(text)
                .or(q.chainType.containsIgnoreCase(text))
                .or(q.walletCode.containsIgnoreCase(text))
                .or(q.id.stringValue().containsIgnoreCase(text))
                .or(q.autoCollect.stringValue().containsIgnoreCase(text))
                .or(q.createdAt.stringValue().containsIgnoreCase(text.replace('T', ' ')))
            if (status.isNotEmpty()) match = match.or(q.autoCollect.`in`(status))
            predicate = predicate.and(match)
        }
        val rows = addresses.findAll(predicate, request)
        return AdminHistoryPage(rows.totalElements, rows.content.map(AdminAddressRow::from), page, size)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun withdrawPage(page: Int, size: Int, search: String, sort: String, order: String): AdminHistoryPage<AdminWithdrawRow> {
        val request = request(page, size, search, sort, order, withdrawSort)
        val q = QWithdraw.withdraw
        val text = search.trim()
        var predicate = q.id.isNotNull
        if (text.isNotEmpty()) {
            val status = matchingLabels(withdrawLabels, text)
            var match = q.hash.containsIgnoreCase(text)
                .or(q.fromAddress.containsIgnoreCase(text))
                .or(q.toAddress.containsIgnoreCase(text))
                .or(q.chainType.containsIgnoreCase(text))
                .or(q.tokenSymbol.containsIgnoreCase(text))
                .or(q.id.stringValue().containsIgnoreCase(text))
                .or(q.amount.stringValue().containsIgnoreCase(text))
                .or(q.withdrawType.stringValue().containsIgnoreCase(text))
                .or(q.createdAt.stringValue().containsIgnoreCase(text.replace('T', ' ')))
            if (status.isNotEmpty()) match = match.or(q.withdrawType.`in`(status))
            predicate = predicate.and(match)
        }
        val rows = withdrawals.findAll(predicate, request)
        return AdminHistoryPage(rows.totalElements, rows.content.map(AdminWithdrawRow::from), page, size)
    }

    private fun request(page: Int, size: Int, search: String, sort: String, order: String, allowed: Set<String>): PageRequest {
        if (page < 0 || size !in 1..100 || page.toLong() * size > Int.MAX_VALUE ||
            search.length > 128 || sort !in allowed || order !in setOf("asc", "desc")) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Invalid admin history page, size, search or sort")
        }
        val direction = if (order == "asc") Sort.Direction.ASC else Sort.Direction.DESC
        val ordering = if (sort == "id") Sort.by(Sort.Order(direction, sort))
            else Sort.by(Sort.Order(direction, sort), Sort.Order.desc("id"))
        return PageRequest.of(page, size, ordering)
    }

    // An exact label takes precedence: "自动归集" must not also select "不自动归集".
    private fun matchingLabels(labels: Map<Int, String>, text: String): List<Int> {
        val exact = labels.filterValues { it.equals(text, ignoreCase = true) }.keys.toList()
        return exact.ifEmpty { labels.filterValues { it.contains(text, ignoreCase = true) }.keys.toList() }
    }
}

data class AdminHistoryPage<T>(val total: Long, val rows: List<T>, val page: Int, val size: Int)

/** The wallet reference is existing authorized metadata, not exported key material. */
data class AdminAddressRow(
    val id: String, val address: String?, val chainType: String?, val autoCollect: Int?,
    val walletCode: String?, val createdAt: Date?
) {
    companion object {
        fun from(row: Address) = AdminAddressRow(
            requireNotNull(row.id).toString(), row.address, row.chainType, row.autoCollect,
            row.walletCode, row.createdAt
        )
    }
}

data class AdminWithdrawRow(
    val id: String, val hash: String?, val fromAddress: String?, val toAddress: String?,
    val amount: String?, val chainType: String?, val tokenSymbol: String?, val withdrawType: Int?, val createdAt: Date?
) {
    companion object {
        fun from(row: Withdraw) = AdminWithdrawRow(
            requireNotNull(row.id).toString(), row.hash, row.fromAddress, row.toAddress,
            row.amount?.toPlainString(), row.chainType, row.tokenSymbol, row.withdrawType, row.createdAt
        )
    }
}
