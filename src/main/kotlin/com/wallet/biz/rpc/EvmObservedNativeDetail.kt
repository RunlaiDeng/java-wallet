package com.wallet.biz.rpc

import com.wallet.biz.domain.vo.TransactionVo
import com.wallet.biz.outbound.EvmOutboundFields.hash
import com.wallet.biz.outbound.EvmOutboundFields.quantity
import org.web3j.protocol.core.methods.response.Transaction

/** A declared value is not an executed native transfer. Both detail entry points use one receipt. */
internal object EvmObservedNativeDetail {
    fun read(rpc: EthRpc, requestedHash: String?, transaction: Transaction?): TransactionVo =
        TransactionVo().apply {
            pass = false
            fee = null
            if (transaction == null) return@apply
            val id = hash(requestedHash) ?: return@apply
            if (hash(transaction.hash) != id) return@apply
            txid = id
            from = transaction.from
            to = transaction.to
            val receipt = try {
                EvmExecutionStatus.matchingReceipt(rpc, id, transaction)
            } catch (_: Exception) {
                null
            } ?: return@apply
            fee = EvmObservedExecutionFee.readMatched(id, transaction, receipt)
            if (EvmExecutionStatus.success(receipt) != true) return@apply
            val wei = runCatching { quantity(transaction.valueRaw) }.getOrNull() ?: return@apply
            value = wei.toBigDecimal().movePointLeft(18)
            pass = true
        }
}
