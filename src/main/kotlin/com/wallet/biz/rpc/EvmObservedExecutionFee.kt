package com.wallet.biz.rpc

import com.wallet.biz.outbound.EvmOutboundFields.hash
import com.wallet.biz.outbound.EvmOutboundFields.quantity
import java.math.BigDecimal
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt

/** Read-only receipt observation; a gas limit or bid is never reported as a charged fee. */
internal object EvmObservedExecutionFee {
    fun readMatched(
        requestedHash: String?, transaction: Transaction, receipt: TransactionReceipt
    ): BigDecimal? {
        val expected = hash(requestedHash) ?: return null
        if (hash(transaction.hash) != expected) return null
        val block = hash(transaction.blockHash) ?: return null
        return try {
            val blockNumber = quantity(transaction.blockNumberRaw)
            val fixedPriceLegacy = transaction.type == null &&
                transaction.maxFeePerGasRaw == null && transaction.maxPriorityFeePerGasRaw == null
            val type = if (fixedPriceLegacy) 0 else quantity(transaction.type).intValueExact()
            // The pinned client cannot verify the additional blob charge in a type-3 receipt.
            if (type !in 0..2 && type != 4) return null
            if (hash(receipt.transactionHash) != expected || hash(receipt.blockHash) != block ||
                quantity(receipt.blockNumberRaw) != blockNumber ||
                (receipt.type != null && quantity(receipt.type).intValueExact() != type)
            ) return null

            val used = quantity(receipt.gasUsedRaw)
            if (used.signum() <= 0 || used > quantity(transaction.gasRaw)) return null
            val price = receipt.effectiveGasPrice ?: if (type <= 1) transaction.gasPriceRaw else return null
            used.multiply(quantity(price)).toBigDecimal().movePointLeft(18)
        } catch (_: Exception) {
            // Receipt observation is optional; preserve transaction details without an invented fee.
            null
        }
    }
}
