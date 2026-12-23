package com.wallet.biz.rpc

import com.wallet.biz.outbound.EvmOutboundFields.hash
import com.wallet.biz.outbound.EvmOutboundFields.quantity
import com.wallet.biz.outbound.EvmOutboundFields.unavailable
import java.math.BigInteger
import org.web3j.protocol.core.methods.response.EthBlock

/** Checks identity and the full-transaction representation returned by the configured node. */
internal object EvmScanBlockEnvelope {
    fun transactions(response: EthBlock, requestedHeight: Long): List<EthBlock.TransactionObject> {
        if (response.hasError()) throw invalidBlock()
        val block = response.block ?: throw invalidBlock()
        val expectedHeight = BigInteger.valueOf(requestedHeight)
        if (quantity(block.numberRaw) != expectedHeight) throw invalidBlock()
        val verifiedHash = hash(block.hash) ?: throw invalidBlock()
        val entries = block.transactions ?: throw invalidBlock()
        val seen = HashSet<String>()
        // Validate the complete block before letting a caller write the first deposit.
        return entries.map { entry ->
            val tx = entry as? EthBlock.TransactionObject ?: throw invalidBlock()
            val id = hash(tx.hash) ?: throw invalidBlock()
            if (hash(tx.blockHash) != verifiedHash || quantity(tx.blockNumberRaw) != expectedHeight ||
                !seen.add(id)
            ) throw invalidBlock()
            tx
        }
    }

    private fun invalidBlock() = unavailable("Ethereum block response is incomplete or inconsistent; retry this height")
}
