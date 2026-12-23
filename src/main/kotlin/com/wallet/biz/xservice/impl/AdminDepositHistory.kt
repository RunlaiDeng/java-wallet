package com.wallet.biz.xservice.impl

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.entity.domain.Deposit
import com.wallet.entity.domain.QDeposit
import com.wallet.repository.DepositRepository
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.Date

/** Bounded history for the admin table, independent of deposit-delivery ACK. */
@Service
class AdminDepositHistory(private val deposits: DepositRepository) {
    private companion object {
        val allowedSort = setOf("id", "createdAt", "chainType", "tokenSymbol")
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun page(page: Int, size: Int, search: String, sort: String, order: String): AdminDepositPage {
        if (page < 0 || size !in 1..100 || page.toLong() * size > Int.MAX_VALUE ||
            search.length > 128 || sort !in allowedSort || order !in setOf("asc", "desc")) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Invalid admin history page, size, search or sort")
        }
        val direction = if (order == "asc") Sort.Direction.ASC else Sort.Direction.DESC
        val ordering = if (sort == "id") Sort.by(Sort.Order(direction, sort))
            else Sort.by(Sort.Order(direction, sort), Sort.Order.desc("id"))
        val q = QDeposit.deposit
        val text = search.trim()
        var predicate = q.id.isNotNull
        if (text.isNotEmpty()) {
            // QueryDSL binds and escapes substring patterns rather than using
            // client text as SQL syntax. Search the entire stored history.
            predicate = predicate.and(q.hash.containsIgnoreCase(text)
                .or(q.address.containsIgnoreCase(text))
                .or(q.chainType.containsIgnoreCase(text))
                .or(q.tokenSymbol.containsIgnoreCase(text))
                .or(q.id.stringValue().containsIgnoreCase(text))
                .or(q.amount.stringValue().containsIgnoreCase(text))
                .or(q.createdAt.stringValue().containsIgnoreCase(text.replace('T', ' '))))
        }
        val rows = deposits.findAll(predicate, PageRequest.of(page, size, ordering))
        return AdminDepositPage(rows.totalElements, rows.content.map(AdminDepositRow::from), page, size)
    }
}

/** Exact stored ID and amount strings avoid JavaScript rounding in the browser. */
data class AdminDepositRow(
    val id: String, val hash: String?, val address: String?, val chainType: String?,
    val tokenSymbol: String?, val amount: String?, val createdAt: Date?
) {
    companion object {
        fun from(row: Deposit) = AdminDepositRow(
            requireNotNull(row.id).toString(), row.hash, row.address, row.chainType,
            row.tokenSymbol, row.amount?.toPlainString(), row.createdAt
        )
    }
}

data class AdminDepositPage(val total: Long, val rows: List<AdminDepositRow>, val page: Int, val size: Int)
