package com.wallet.biz.outbound

import java.math.BigInteger
import java.util.Locale
import tools.jackson.databind.JsonNode

internal interface EvmReceiptReads {
    fun chainId(): JsonNode
    fun transaction(hash: String): JsonNode
    fun receipt(hash: String): JsonNode
    fun block(height: BigInteger): JsonNode
    fun height(): JsonNode
}

internal data class EvmReceiptScope(
    val intentId: String, val chain: BigInteger, val hash: String, val account: String, val nonce: BigInteger
)

internal data class EvmBlockAnchor(
    val height: BigInteger, val hash: String, val transactionIndex: Int, val succeeded: Boolean
)

internal data class EvmSavedObservation(val anchor: EvmBlockAnchor, val reorged: Boolean)

/** No spend authorization follows from a successful execution or a confirmation count. */
data class EvmReceiptObservation(
    val transactionHash: String,
    val observation: String,
    val blockHash: String? = null,
    val blockNumber: String? = null,
    val execution: String? = null,
    val confirmationCount: String? = null,
    val confirmationTarget: Int? = null
)

internal class EvmReceiptVerifier(private val rpc: EvmReceiptReads, private val target: Int) {
    data class Result(val response: EvmReceiptObservation, val newlyObserved: EvmBlockAnchor? = null)

    fun verify(scope: EvmReceiptScope, previous: EvmSavedObservation?): Result {
        val txHash = scope.hash
        if (previous?.reorged == true) return reorg(txHash, previous.anchor)
        ensure(quantity(rpc.chainId()) == scope.chain)
        val tx = rpc.transaction(txHash)
        val receipt = rpc.receipt(txHash)
        val head = uint64(rpc.height())
        val old = previous?.anchor
        if (old != null) {
            ensure(head >= old.height)
            val oldBlock = blockAt(old.height)
            if (oldBlock.hash != old.hash) {
                // Require two consistent observations of the replacement. A
                // temporary missing block or transport error is not a reorg.
                ensure(uint64(rpc.height()) >= old.height)
                ensure(blockAt(old.height).hash == oldBlock.hash && quantity(rpc.chainId()) == scope.chain)
                return reorg(txHash, old)
            }
        }
        if (tx.isNull || receipt.isNull) {
            // A node that still advertises the old block but omits its previously
            // observed transaction/receipt is inconsistent, not evidence of loss.
            ensure(old == null && receipt.isNull)
            if (!tx.isNull) {
                verifyTransaction(tx, scope)
                ensure(listOf("blockHash", "blockNumber", "transactionIndex").all { field(tx, it).isNull })
            }
            ensure(quantity(rpc.chainId()) == scope.chain)
            return Result(EvmReceiptObservation(txHash, if (tx.isNull) "NOT_SEEN" else "PENDING"))
        }

        val destination = verifyTransaction(tx, scope)
        ensure(txHash == hash(field(receipt, "transactionHash")) &&
            scope.account == address(field(receipt, "from")) && destination == address(field(receipt, "to")))
        val number = uint64(field(receipt, "blockNumber"))
        val blockHash = hash(field(receipt, "blockHash"))
        val index = uint64(field(receipt, "transactionIndex")).intValueExact()
        ensure(number == uint64(field(tx, "blockNumber")) && blockHash == hash(field(tx, "blockHash")) &&
            BigInteger.valueOf(index.toLong()) == uint64(field(tx, "transactionIndex")) && number <= head)
        val succeeded = when (quantity(field(receipt, "status"))) {
            BigInteger.ZERO -> false
            BigInteger.ONE -> true
            else -> unavailable()
        }
        val anchor = EvmBlockAnchor(number, blockHash, index, succeeded)
        ensure(old == null || old == anchor)
        ensureCanonicalInclusion(anchor, txHash)
        // A single early head sample can overstate depth if the node rolls
        // back or a subsequent backend is behind. Use the lower sample and
        // bracket the late sample with matching inclusion reads.
        val laterHead = uint64(rpc.height())
        ensure(laterHead >= number)
        ensureCanonicalInclusion(anchor, txHash)
        ensure(quantity(rpc.chainId()) == scope.chain)
        val depth = head.min(laterHead).subtract(number).add(BigInteger.ONE)
        return Result(
            EvmReceiptObservation(txHash, if (depth >= target.toBigInteger()) "DEPTH_REACHED" else "INCLUDED",
                blockHash, number.toString(), if (succeeded) "SUCCESS" else "REVERTED", depth.toString(), target),
            newlyObserved = if (old == null) anchor else null
        )
    }

    private fun verifyTransaction(tx: JsonNode, scope: EvmReceiptScope): String {
        ensure(hash(field(tx, "hash")) == scope.hash && address(field(tx, "from")) == scope.account &&
            uint64(field(tx, "nonce")) == scope.nonce && quantity(field(tx, "type")) == BigInteger.ZERO)
        // The only current durable sender uses legacy EIP-155 envelopes. Some
        // clients omit chainId on legacy responses; the required EIP-155
        // v must independently encode this configured chain.
        val v = quantity(field(tx, "v"))
        val expectedV = scope.chain.shiftLeft(1).add(BigInteger.valueOf(35))
        ensure(v == expectedV || v == expectedV.add(BigInteger.ONE))
        tx.get("chainId")?.let { ensure(quantity(it) == scope.chain) }
        return address(field(tx, "to"))
    }

    private fun ensureCanonicalInclusion(anchor: EvmBlockAnchor, txHash: String) {
        val canonical = blockAt(anchor.height)
        val index = anchor.transactionIndex
        ensure(canonical.hash == anchor.hash && index in 0 until canonical.hashes.size() &&
            hash(canonical.hashes[index]) == txHash)
    }

    private data class CanonicalBlock(val hash: String, val hashes: JsonNode)

    private fun blockAt(height: BigInteger): CanonicalBlock {
        val found = rpc.block(height)
        val list = field(found, "transactions")
        ensure(uint64(field(found, "number")) == height && list.isArray)
        val unique = HashSet<String>()
        for (index in 0 until list.size()) ensure(unique.add(hash(list[index])))
        return CanonicalBlock(hash(field(found, "hash")), list)
    }

    private fun reorg(hash: String, old: EvmBlockAnchor) = Result(
        EvmReceiptObservation(hash, "REORG_DETECTED", old.hash, old.height.toString())
    )

    private fun field(node: JsonNode, field: String): JsonNode =
        node.get(field)?.takeIf { node.isObject } ?: unavailable()

    private fun quantity(node: JsonNode): BigInteger =
        EvmOutboundFields.quantity(if (node.isString) node.asString() else null)

    private fun uint64(node: JsonNode): BigInteger = quantity(node).also { ensure(it.bitLength() <= 64) }
    private fun hash(node: JsonNode) = hex(node, 64)
    private fun address(node: JsonNode) = hex(node, 40)

    private fun hex(node: JsonNode, digits: Int): String {
        if (!node.isString) unavailable()
        val value = node.asString()
        if (value.length != digits + 2 || !value.startsWith("0x") ||
            !value.drop(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) unavailable()
        return value.lowercase(Locale.ROOT)
    }

    private fun ensure(ok: Boolean) { if (!ok) unavailable() }
    private fun unavailable(): Nothing =
        throw EvmOutboundFields.unavailable("EVM observation is unavailable or the node responses are inconsistent")
}
