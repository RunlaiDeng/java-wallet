package com.wallet.biz.rpc

import com.wallet.biz.domain.vo.TransactionVo
import com.wallet.biz.outbound.EvmOutboundFields.hash
import com.wallet.biz.utils.ETHUtils
import org.web3j.protocol.core.methods.response.Transaction

/** Read-only detail for a direct transfer, not a parser for arbitrary contract method calldata. */
internal object Erc20ObservedDetail {
    private val contractAddress = Regex("0x[0-9a-fA-F]{40}")
    private val directTransferCall = Regex("0xa9059cbb0{24}([0-9a-fA-F]{40})[0-9a-fA-F]{64}")

    fun read(
        rpc: EthRpc, eth: ETHUtils, requestedHash: String?, transaction: Transaction?, requestedContract: String
    ): TransactionVo = TransactionVo().apply {
        pass = false
        fee = null
        if (transaction == null) return@apply
        val id = hash(requestedHash) ?: return@apply
        val contract = requestedContract.takeIf { contractAddress.matches(it) } ?: return@apply
        if (hash(transaction.hash) != id || !contract.equals(transaction.to, ignoreCase = true)) return@apply
        txid = id
        from = transaction.from
        val recipient = transaction.input?.let { directTransferCall.matchEntire(it) }
            ?.groupValues?.get(1)?.let { "0x${it.lowercase()}" }
        to = recipient
        val receipt = try {
            EvmExecutionStatus.matchingReceipt(rpc, id, transaction)
        } catch (_: Exception) {
            null
        } ?: return@apply
        fee = EvmObservedExecutionFee.readMatched(id, transaction, receipt)
        if (recipient == null || EvmExecutionStatus.success(receipt) != true) return@apply
        try {
            val units = Erc20ObservedTransfer.units(receipt, transaction, contract, recipient)
            if (units.signum() <= 0) return@apply
            val decimals = eth.getObservedTokenDecimals(rpc, contract, receipt.blockNumber)
            value = units.toBigDecimal().movePointLeft(decimals)
            pass = true
        } catch (_: Exception) {
            // Missing or inconsistent evidence does not establish movement or an amount.
        }
    }
}
