package com.wallet.biz.service

import com.wallet.repository.DepositRepository
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class DepositDeliveryService(private val repository: DepositRepository) {
    @Transactional(readOnly = true)
    fun pending(limit: Int): List<DepositEvent> {
        require(limit in 1..MAX_BATCH)
        return repository.findByIsUploadOrderByIdAsc(0, PageRequest.of(0, limit)).map { deposit ->
            DepositEvent(
                id = deposit.id.toString(),
                chain = deposit.chainType,
                hash = deposit.hash,
                recipient = deposit.address,
                token = deposit.tokenSymbol,
                amount = deposit.amount?.toPlainString(),
                confirmations = deposit.confirmations?.toString()
            )
        }
    }

    @Transactional
    fun acknowledge(id: Long): Boolean {
        require(id > 0)
        // The conditional write and subsequent status check make repeated/concurrent
        // ACKs idempotent without a read-then-write race or overwriting deposit data.
        return repository.acknowledgePending(id) == 1 || repository.existsByIdAndIsUpload(id, 1)
    }

    data class DepositEvent(
        val id: String,
        val chain: String?,
        val hash: String?,
        val recipient: String?,
        val token: String?,
        val amount: String?,
        val confirmations: String?
    )

    companion object {
        const val MAX_BATCH = 250
    }
}
