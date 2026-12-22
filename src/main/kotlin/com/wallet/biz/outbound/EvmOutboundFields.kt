package com.wallet.biz.outbound

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import java.math.BigInteger
import java.util.Locale

internal object EvmOutboundFields {
    // Pinned Tokencore RC12 computes the legacy EIP-155 recovery value in a signed Int.
    private val maxChain = BigInteger.valueOf(1_073_741_805)
    private val terminalNonce = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
    private val jsSafe = BigInteger.ONE.shiftLeft(53).subtract(BigInteger.ONE)
    private val chainPattern = Regex("[1-9][0-9]{0,9}")
    private val quantityPattern = Regex("0x(?:0|[1-9a-fA-F][0-9a-fA-F]{0,63})")
    private val hexPattern = Regex("[0-9a-fA-F]*")

    fun chainId(raw: String?): BigInteger {
        val value = raw?.trim()
        if (value == null || !chainPattern.matches(value)) throw invalid("Invalid configured EVM chain ID")
        return value.toBigInteger().also {
            if (it > maxChain) throw invalid("Configured EVM chain ID exceeds the pinned legacy signer range")
        }
    }

    fun requireConfiguredChain(configured: String, requested: String?): BigInteger {
        val expected = chainId(configured)
        if (requested != null && chainId(requested) != expected) throw invalid("Signer chain ID does not match its configuration")
        return expected
    }

    fun nonce(value: BigInteger?): BigInteger {
        if (value == null || value.signum() < 0 || value >= terminalNonce) throw invalid("EVM nonce cannot be used for a transaction")
        return value
    }

    fun requiresStringNonce(value: BigInteger) = value > jsSafe

    fun quantity(value: String?): BigInteger {
        if (value == null || !quantityPattern.matches(value)) throw unavailable("Malformed EVM RPC quantity")
        return BigInteger(value.substring(2), 16)
    }

    fun address(raw: String?): String = cleanHex(raw, 40, 40) ?: throw invalid("Invalid EVM account address")
    fun data(raw: String?): String = cleanHex(raw ?: "", 0, 262_144) ?: throw invalid("Invalid EVM transaction data")
    fun signedHex(raw: String?): String = cleanHex(raw, 2, 263_168) ?: throw badSigner()
    fun hash(raw: String?): String? = cleanHex(raw, 64, 64)

    private fun cleanHex(raw: String?, min: Int, max: Int): String? {
        if (raw == null || raw.length > max + 2) return null
        val value = if (raw.startsWith("0x", ignoreCase = true)) raw.substring(2) else raw
        if (value.length !in min..max || value.length % 2 != 0 || !hexPattern.matches(value)) return null
        return "0x" + value.lowercase(Locale.ROOT)
    }

    fun badSigner() = BizException(ErrorCode.HSM_CONNECT_FAILURE.code, "Signed EVM envelope does not match the authorized transaction")
    fun unavailable(message: String) = BizException(ErrorCode.API_NETWORK_BUSY.code, message)
    fun invalid(message: String) = BizException(ErrorCode.ERROR_PARAM.code, message)
}
