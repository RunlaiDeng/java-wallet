package com.wallet.biz.rpc

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.utils.BasicUtils
import java.math.BigInteger
import java.util.HexFormat
import tools.jackson.databind.JsonNode

/** A single unambiguous event for a previously supported direct TRC-20 transfer. */
internal object TronObservedTokenCredit {
    private const val TRANSFER = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
    private val word = Regex("[a-fA-F0-9]{64}")
    private val contractHex = Regex("[a-fA-F0-9]{40}")
    private val addressWord = Regex("0{24}[a-fA-F0-9]{40}")
    private val falseWord = "0".repeat(64)

    fun units(info: JsonNode, txid: String, height: Long, token: String, from: String, to: String): BigInteger {
        if (!info.isObject || info.hasNonNull("Error") || info.hasNonNull("error") ||
            info.path("id").let { !it.isString || !it.asString().equals(txid, ignoreCase = true) } ||
            info.path("blockNumber").let { !it.isIntegralNumber || it.bigIntegerValue() != BigInteger.valueOf(height) } ||
            info.path("result").let { !it.isMissingNode && (!it.isString || it.asString() !in setOf("SUCESS", "SUCCESS")) } ||
            info.path("receipt").path("result").let { !it.isString || it.asString() != "SUCCESS" }
        ) throw unavailable()

        val returned = info.path("contractResult")
        val explicitFalse = returned.isArray && returned.size() == 1 &&
            returned.path(0).let { it.isString && it.asString() == falseWord }
        val logs = info.path("log")
        if (logs.isMissingNode && explicitFalse) return BigInteger.ZERO
        if (!logs.isArray) throw unavailable()

        val contract = wireAddress(token)
        val sender = wireAddress(from)
        val recipient = wireAddress(to)
        var observed: BigInteger? = null
        for (event in logs) {
            val emitter = event.path("address").takeIf { it.isString }?.asString()?.removePrefix("0x")
                ?.takeIf { contractHex.matches(it) }?.lowercase() ?: throw unavailable()
            if (emitter != contract) continue
            val topics = event.path("topics")
            if (!topics.isArray) throw unavailable()
            val signature = topics.path(0)
            if (!signature.isString || !signature.asString().equals(TRANSFER, ignoreCase = true)) continue
            if (topics.size() != 3) throw unavailable()
            if (topicAddress(topics.path(1)) != sender || topicAddress(topics.path(2)) != recipient) continue
            // The FullNode receipt does not give a log index for these entries. Refuse ambiguous repeats.
            if (observed != null || explicitFalse) throw unavailable()
            val amount = event.path("data").takeIf { it.isString }?.asString()
                ?.takeIf { word.matches(it) } ?: throw unavailable()
            observed = BigInteger(amount, 16)
        }
        return observed ?: BigInteger.ZERO
    }

    private fun wireAddress(base58: String): String = try {
        val bytes = BasicUtils.decode58Check(base58)
        if (bytes?.size != 21 || bytes[0] != 0x41.toByte()) throw unavailable()
        HexFormat.of().formatHex(bytes, 1, 21)
    } catch (_: Exception) {
        throw unavailable()
    }

    private fun topicAddress(node: JsonNode): String =
        node.takeIf { it.isString }?.asString()?.takeIf { addressWord.matches(it) }
            ?.substring(24)?.lowercase() ?: throw unavailable()

    fun unavailable() = BizException(ErrorCode.API_NETWORK_BUSY.code,
        "Direct TRC-20 deposit receipt could not be verified; retry this height")
}
