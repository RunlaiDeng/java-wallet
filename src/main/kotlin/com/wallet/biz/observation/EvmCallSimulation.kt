package com.wallet.biz.observation

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.consenlabs.tokencore.wallet.transaction.EvmTransactionReview
import org.springframework.stereotype.Service
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.Proxy
import java.net.URI
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One opt-in call against an operator-selected EIP-1898 node. No signer or wallet dependency. */
@Service
class EvmCallSimulation(private val properties: WalletProperties) {
    private val slots = Semaphore(8)

    fun simulate(fields: Map<String, String>): Map<String, String> {
        val review = EvmTransactionReview.review(fields)
        val config = properties.evmSimulation.copy()
        val url = endpoint(config) ?: throw BizException(ErrorCode.NOT_SUPPORT)
        require(review.getValue("chainId") == config.expectedChainId)
        require(review.getValue("gasLimit").toBigInteger() <= BigInteger.valueOf(30_000_000))
        if (!slots.tryAcquire()) throw BizException(ErrorCode.API_NETWORK_BUSY)
        try {
            return SimulationRpc(url).run(review, fields.getValue("data"))
        } catch (_: Exception) {
            // Do not pass node messages, URLs or revert payloads through to logs.
            throw BizException(ErrorCode.API_NETWORK_BUSY)
        } finally {
            slots.release()
        }
    }

    private fun endpoint(config: WalletProperties.EvmSimulationProps): HttpUrl? {
        if (!config.enabled || !config.expectedChainId.matches(Regex("[1-9][0-9]{0,77}")) ||
            config.expectedChainId.toBigInteger().bitLength() > 256) return null
        val uri = try { URI(config.rpcUrl) } catch (_: java.net.URISyntaxException) { return null }
        if (uri.host == null || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val url = config.rpcUrl.toHttpUrlOrNull() ?: return null
        if (url.isHttps || (uri.host == "127.0.0.1" && url.host == "127.0.0.1" && url.scheme == "http")) return url
        return null
    }
}

private class SimulationRpc(private val url: HttpUrl) {
    fun run(review: Map<String, String>, calldata: String): Map<String, String> {
        val chain = quantity(rpc("eth_chainId"))
        check(chain.toString() == review.getValue("chainId"))
        val block = rpc("eth_getBlockByNumber", "latest", false)
        val hash = hex(block.get("hash"), 32)
        check(hash.length == 66 && hash.drop(2).any { it != '0' })
        val number = quantity(block.get("number"))
        val ref = mapOf("blockHash" to hash, "requireCanonical" to true)
        val balance = quantity(rpc("eth_getBalance", review.getValue("from"), ref))
        val call = mutableMapOf(
            "from" to review.getValue("from"), "to" to review.getValue("to"),
            "value" to asHex(review.getValue("valueWei")), "gas" to asHex(review.getValue("gasLimit")),
            "data" to calldata
        )
        for (price in listOf("gasPrice", "maxFeePerGas", "maxPriorityFeePerGas")) {
            review[price + "Wei"]?.let { call[price] = asHex(it) }
        }
        val details = mutableMapOf(
            "blockHash" to hash, "blockNumber" to number.toString(), "balanceWei" to balance.toString(),
            "budget" to if (balance >= review.getValue("maxTotalWei").toBigInteger()) "SUFFICIENT" else "INSUFFICIENT"
        )
        // An EVM return (even ABI false) never constitutes confirmation of a transfer.
        try {
            details["returnData"] = hex(rpc("eth_call", call, ref), 4096)
            details["execution"] = "RETURNED"
        } catch (_: Reverted) {
            details["execution"] = "REVERTED"
            details["returnData"] = "0x"
        }
        return review + details
    }

    private fun asHex(decimal: String) = "0x" + decimal.toBigInteger().toString(16)

    private fun quantity(value: JsonNode?): BigInteger {
        check(value?.isString == true)
        val raw = value.asString()
        check(raw.matches(Regex("0x(0|[1-9a-fA-F][0-9a-fA-F]{0,63})")))
        return raw.substring(2).toBigInteger(16)
    }

    private fun hex(value: JsonNode?, limit: Int): String {
        check(value?.isString == true)
        val raw = value.asString()
        check(raw.length <= 2 + 2 * limit && raw.length % 2 == 0 && raw.matches(Regex("0x[a-fA-F0-9]*")))
        return raw
    }

    private class Reverted : RuntimeException()

    private fun rpc(method: String, vararg params: Any): JsonNode {
        val id = UUID.randomUUID().toString()
        val message = mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params)
        val request = Request.Builder().url(url)
            .post(mapper.writeValueAsBytes(message).toRequestBody(json)).build()
        return http.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val body = checkNotNull(response.body)
            check(body.contentLength() <= MAX_RESPONSE)
            val bytes = body.byteStream().readNBytes(MAX_RESPONSE + 1)
            check(bytes.size <= MAX_RESPONSE)
            val obj = mapper.readTree(bytes)
            check(obj.isObject && obj.get("id")?.isString == true && obj.get("id").asString() == id &&
                obj.get("jsonrpc")?.isString == true && obj.get("jsonrpc").asString() == "2.0")
            if (obj.has("error")) {
                val error = obj.get("error")
                val code = error.get("code")
                // Only a structured execution-reverted response on eth_call is recognized.
                check(method == "eth_call" && !obj.has("result") && code?.isIntegralNumber == true &&
                    code.bigIntegerValue() == BigInteger.valueOf(3) && error.get("message")?.isString == true)
                throw Reverted()
            }
            checkNotNull(obj.get("result")).also { check(!it.isNull) }
        }
    }

    private companion object {
        const val MAX_RESPONSE = 1024 * 1024
        val json = "application/json".toMediaType()
        val mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(3, TimeUnit.SECONDS).build()
    }
}
