package com.wallet.biz.rpc

import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.EvmOutboundFields
import com.wallet.biz.outbound.EvmOutboundFields.hash
import com.wallet.biz.outbound.EvmOutboundFields.quantity
import java.math.BigInteger
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt

/** A null result is unverified, not evidence of execution failure. */
internal object EvmExecutionStatus {
    fun read(rpc: EthRpc, requestedHash: String?, scanned: Transaction? = null): Boolean? =
        matchingReceipt(rpc, requestedHash, scanned)?.let(::success)

    fun matchingReceipt(rpc: EthRpc, requestedHash: String?, scanned: Transaction? = null): TransactionReceipt? {
        val expected = hash(requestedHash) ?: return null
        val expectedBlock = scanned?.let { hash(it.blockHash) ?: return null }
        val expectedNumber = scanned?.let { blockNumber(it.blockNumberRaw) ?: return null }
        val response = try {
            rpc.ethGetTransactionReceipt(expected).send()
        } catch (_: Exception) {
            throw unavailable()
        }
        if (response.hasError()) throw unavailable()

        val receipt = response.transactionReceipt.orElse(null) ?: return null
        val observedBlock = hash(receipt.blockHash) ?: return null
        val observedNumber = blockNumber(receipt.blockNumberRaw) ?: return null
        if (hash(receipt.transactionHash) != expected ||
            (scanned != null && (observedBlock != expectedBlock || observedNumber != expectedNumber))
        ) return null

        return receipt
    }

    // Web3j 4.10 treats an absent status as success for pre-Byzantium compatibility.
    // We cannot infer a successful execution or money movement from it.
    fun success(receipt: TransactionReceipt): Boolean? = when (receipt.status) {
        "0x1" -> true
        "0x0" -> false
        else -> null
    }

    private fun blockNumber(raw: String?): BigInteger? = try {
        quantity(raw)
    } catch (_: BizException) {
        null
    }

    fun unavailable() = EvmOutboundFields.unavailable("Ethereum receipt observation is unavailable; retry without crediting")
}
