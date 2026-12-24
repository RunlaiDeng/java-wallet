package com.wallet.biz.outbound.research

import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import org.web3j.crypto.Hash

/**
 * Offline Sepolia-only research. Not a bean, route, signer, broadcaster, or
 * spend authority. Every observation is caller-supplied; no node, DB, HSM,
 * account ownership, code/delegation state, gas estimate or settlement is read.
 */
internal object Eip1559NativeIntentResearch {
    private val one = BigInteger.ONE
    private val two = BigInteger.TWO
    private val maxUint256 = one.shiftLeft(256).subtract(one)
    private val maxUint64 = one.shiftLeft(64).subtract(one)
    private val minGas = 21_000.toBigInteger()
    private val sepolia = 11_155_111.toBigInteger()
    private val curveOrder = BigInteger("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)
    private val maxQuoteAge = Duration.ofSeconds(30)
    private const val maxEnvelopeBytes = 384
    private val addressSyntax = Regex("0x[0-9a-f]{40}")
    private val hashSyntax = Regex("0x[0-9a-f]{64}")
    private val hex = HexFormat.of()

    data class Intent(
        val chainId: BigInteger,
        val nonce: BigInteger,
        val gasLimit: BigInteger,
        val destination: String,
        val principalWei: BigInteger,
        val maxPriorityFeePerGasWei: BigInteger,
        val maxFeePerGasWei: BigInteger
    )
    // This is a synthetic input sample, not a trusted real-time quote.
    data class Quote(
        val chainId: BigInteger?,
        val baseFeePerGasWei: BigInteger?,
        val maxPriorityFeePerGasWei: BigInteger?,
        val maxFeePerGasWei: BigInteger?,
        val observedAt: Instant?,
        val expiresAt: Instant?
    )
    data class MaximumCost(
        val principalWei: BigInteger,
        val maximumFeeWei: BigInteger,
        val maximumTotalWei: BigInteger
    )
    data class ShapeNotAuthorization(
        val fixtureHash: String,
        val cost: MaximumCost
    ) {
        // This is intentionally not configurable or a signer validation result.
        val identityOrAuthorizationVerified: Boolean get() = false
    }

    /** Exact worst-case arithmetic; no authorization, reservation or actual fee estimate. */
    fun checkSyntheticMaximumCost(
        intent: Intent, quote: Quote?, simulatedAvailableWei: BigInteger?, now: Instant
    ): MaximumCost {
        checkField(intent.chainId == sepolia, "Research requires Sepolia chain ID")
        checkField(intent.nonce.signum() >= 0 && intent.nonce < maxUint64, "Nonce outside transaction range")
        checkField(intent.gasLimit >= minGas && intent.gasLimit <= maxUint64, "Gas limit outside research range")
        checkField(addressSyntax.matches(intent.destination) && intent.destination != "0x" + "0".repeat(40),
            "Nonzero 20-byte destination required")
        checkField(uint256(intent.principalWei) && intent.principalWei.signum() > 0, "Positive uint256 principal required")
        checkField(uint256(intent.maxPriorityFeePerGasWei) && uint256(intent.maxFeePerGasWei) &&
            intent.maxFeePerGasWei.signum() > 0 &&
            intent.maxPriorityFeePerGasWei <= intent.maxFeePerGasWei, "Invalid fee caps")

        val q = quote ?: reject("Complete fee quote required")
        val baseFee = q.baseFeePerGasWei ?: reject("Complete fee quote required")
        val observed = q.observedAt ?: reject("Complete fee quote required")
        val expires = q.expiresAt ?: reject("Complete fee quote required")
        checkField(q.chainId == sepolia && q.maxPriorityFeePerGasWei == intent.maxPriorityFeePerGasWei &&
            q.maxFeePerGasWei == intent.maxFeePerGasWei, "Quote does not match intent")
        checkField(uint256(baseFee) && baseFee <= intent.maxFeePerGasWei, "Invalid sampled base fee")
        checkField(!now.isBefore(observed) && now.isBefore(expires) && expires.isAfter(observed) &&
            Duration.between(observed, expires) <= maxQuoteAge, "Missing, future, or stale fee quote")

        val available = simulatedAvailableWei ?: reject("Synthetic balance required")
        checkField(uint256(available), "Synthetic balance outside uint256")
        val maximumFee = intent.gasLimit.multiply(intent.maxFeePerGasWei)
        val maximumTotal = intent.principalWei.add(maximumFee)
        checkField(uint256(maximumTotal), "Maximum total outside uint256")
        checkField(available >= maximumTotal, "Synthetic balance is below principal plus maximum fee")
        return MaximumCost(intent.principalWei, maximumFee, maximumTotal)
    }

    /**
     * Check the entire original typed/RLP byte sequence against an offline
     * synthetic intent and independent fixture digest. Only the ECDSA scalar
     * and recovery-parity *shape* is checked. No sender recovery, identity,
     * signature authenticity, authorization, reservation or submission.
     * This function never outputs raw transaction bytes or signing material.
     */
    fun inspectSignedShapeNotAuthorization(
        rawHex: String?, independentlyExpectedHash: String?, intent: Intent,
        quote: Quote?, simulatedAvailableWei: BigInteger?, now: Instant
    ): ShapeNotAuthorization {
        val cost = checkSyntheticMaximumCost(intent, quote, simulatedAvailableWei, now)
        val raw = rawHex ?: reject("Complete typed fixture required")
        checkField(raw.startsWith("0x") && raw.length in 4..(2 + 2 * maxEnvelopeBytes) && raw.length % 2 == 0,
            "Malformed typed fixture")
        // Require canonical textual representation in this explicit fixture boundary.
        checkField(raw.substring(2).all { it in '0'..'9' || it in 'a'..'f' }, "Malformed typed fixture")
        val original = hex.parseHex(raw.substring(2))
        val expectedHash = independentlyExpectedHash ?: reject("Independent fixture hash required")
        checkField(hashSyntax.matches(expectedHash), "Invalid independent fixture hash")

        val wire = Type2Reader(original)
        checkField(wire.quantity() == intent.chainId && wire.quantity() == intent.nonce &&
            wire.quantity() == intent.maxPriorityFeePerGasWei && wire.quantity() == intent.maxFeePerGasWei &&
            wire.quantity() == intent.gasLimit, "Typed header differs from intent")
        checkField(("0x" + hex.formatHex(wire.shortString(20))) == intent.destination &&
            wire.quantity() == intent.principalWei, "Typed destination or value differs from intent")
        checkField(wire.shortString(0).isEmpty(), "Research requires empty data")
        wire.emptyAccessList()
        val parity = wire.quantity()
        val r = wire.quantity()
        val s = wire.quantity()
        wire.requireEnd()
        checkField((parity == BigInteger.ZERO || parity == one) &&
            r.signum() > 0 && r < curveOrder &&
            s.signum() > 0 && s <= curveOrder.divide(two), "Invalid structural signature scalars")
        val actualHash = "0x" + hex.formatHex(Hash.sha3(original))
        checkField(actualHash == expectedHash, "Raw fixture hash differs")
        return ShapeNotAuthorization(actualHash, cost)
    }

    private fun uint256(value: BigInteger): Boolean = value.signum() >= 0 && value <= maxUint256
    private fun checkField(valid: Boolean, message: String) {
        if (!valid) reject(message)
    }
    private fun reject(message: String): Nothing = throw IllegalArgumentException(message)

    /**
     * Narrow non-recursive canonical RLP reader for this fixed 12-field family.
     * All strings are short (at most 32 bytes); the only permitted inner list
     * is the empty access list. Bound both header lengths and field lengths and
     * consume the entire original sequence, with no ignored extensions.
     */
    private class Type2Reader(private val bytes: ByteArray) {
        private var cursor = 0
        init {
            checkField(read() == 2, "Research requires type 2")
            val prefix = read()
            val payloadLength = when (prefix) {
                in 0xc0..0xf7 -> prefix - 0xc0
                0xf8, 0xf9 -> {
                    val first = read()
                    checkField(first > 0, "Noncanonical RLP list length")
                    val length = if (prefix == 0xf8) first else (first shl 8) or read()
                    checkField(length >= 56, "Noncanonical RLP list length")
                    // First nonzero byte also requires minimal length-of-length.
                    length
                }
                else -> reject("Malformed RLP list")
            }
            checkField(payloadLength == bytes.size - cursor, "Typed fixture has incorrect list length")
        }
        private fun read(): Int {
            checkField(cursor < bytes.size, "Truncated typed fixture")
            return bytes[cursor++].toInt() and 255
        }
        fun shortString(limit: Int): ByteArray {
            val tag = read()
            if (tag < 0x80) {
                checkField(limit >= 1, "Unexpected nonempty RLP string")
                return byteArrayOf(tag.toByte())
            }
            checkField(tag in 0x80..0xb7, "Unexpected RLP type or length")
            val length = tag - 0x80
            checkField(length <= limit && length <= bytes.size - cursor, "RLP string outside field bound")
            val value = bytes.copyOfRange(cursor, cursor + length)
            cursor += length
            checkField(length != 1 || (value[0].toInt() and 255) >= 0x80, "Noncanonical RLP string")
            return value
        }
        fun quantity(): BigInteger {
            val data = shortString(32)
            checkField(data.isEmpty() || data[0] != 0.toByte(), "Noncanonical RLP integer")
            return if (data.isEmpty()) BigInteger.ZERO else BigInteger(1, data)
        }
        fun emptyAccessList() {
            checkField(read() == 0xc0, "Research requires empty access list")
        }
        fun requireEnd() {
            checkField(cursor == bytes.size, "Typed fixture has extra fields or bytes")
        }
    }
}
