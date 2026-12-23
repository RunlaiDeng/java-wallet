package com.wallet.biz.rpc

import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.EvmOutboundFields.hash
import com.wallet.biz.outbound.EvmOutboundFields.quantity
import java.math.BigInteger
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt

/** Interprets standard receipt logs of an already matched direct ERC-20 transfer request. */
internal object Erc20ObservedTransfer {
    private const val TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
    private val addressPattern = Regex("0x[0-9a-fA-F]{40}")
    private val addressWord = Regex("0x0{24}[0-9a-fA-F]{40}")
    private val uintWord = Regex("0x[0-9a-fA-F]{64}")

    fun units(receipt: TransactionReceipt, scanned: Transaction, contract: String, recipient: String): BigInteger {
        val from = address(scanned.from)
        val to = address(recipient)
        val token = address(contract)
        val logs = receipt.logs ?: throw EvmExecutionStatus.unavailable()
        val seen = mutableSetOf<BigInteger>()
        var total = BigInteger.ZERO
        for (log in logs) {
            if (address(log.address) != token) continue
            val topics = log.topics ?: throw EvmExecutionStatus.unavailable()
            if (!TRANSFER_TOPIC.equals(topics.firstOrNull(), ignoreCase = true)) continue
            if (topics.size != 3) throw EvmExecutionStatus.unavailable()
            if (topicAddress(topics[1]) != from || topicAddress(topics[2]) != to) continue
            if (log.isRemoved || hash(log.transactionHash) != hash(scanned.hash) ||
                hash(log.blockHash) != hash(scanned.blockHash) ||
                readQuantity(log.blockNumberRaw) != readQuantity(scanned.blockNumberRaw) ||
                !seen.add(readQuantity(log.logIndexRaw))
            ) throw EvmExecutionStatus.unavailable()
            val data = log.data?.takeIf { uintWord.matches(it) } ?: throw EvmExecutionStatus.unavailable()
            total += BigInteger(data.substring(2), 16)
            if (total.bitLength() > 256) throw EvmExecutionStatus.unavailable()
        }
        return total
    }

    private fun readQuantity(raw: String?): BigInteger = try {
        quantity(raw)
    } catch (_: BizException) {
        throw EvmExecutionStatus.unavailable()
    }

    private fun topicAddress(value: String?): String =
        value?.takeIf { addressWord.matches(it) }?.substring(26)?.lowercase()?.let { "0x$it" }
            ?: throw EvmExecutionStatus.unavailable()

    private fun address(value: String?): String =
        value?.takeIf { addressPattern.matches(it) }?.lowercase() ?: throw EvmExecutionStatus.unavailable()
}
