package com.wallet.biz.outbound

import java.math.BigInteger
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Closed RPC surface: no arbitrary RPC names, signer, broadcast or redirected requests. */
internal class EvmReceiptRpc(private val configuredUrl: String) : EvmReceiptReads {
    private var id = 0
    override fun chainId() = read("eth_chainId")
    override fun transaction(hash: String) = read("eth_getTransactionByHash", hash)
    override fun receipt(hash: String) = read("eth_getTransactionReceipt", hash)
    override fun block(height: BigInteger) = read("eth_getBlockByNumber", "0x" + height.toString(16), false)
    override fun height() = read("eth_blockNumber")

    private fun read(method: String, vararg parameters: Any): JsonNode = try {
        val requestId = ++id
        val message = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", requestId).put("method", method)
        val params = message.putArray("params")
        parameters.forEach {
            when (it) {
                is String -> params.add(it)
                is Boolean -> params.add(it)
                else -> error("Unsupported parameter")
            }
        }
        val request = Request.Builder().url(configuredUrl)
            .post(mapper.writeValueAsBytes(message).toRequestBody(json)).build()
        http.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val body = checkNotNull(response.body)
            val limit = 4 * 1024 * 1024
            check(body.contentLength() <= limit)
            val bytes = body.byteStream().readNBytes(limit + 1)
            check(bytes.size <= limit)
            val root = mapper.readTree(bytes)
            val returnedId = root.get("id")
            val version = root.get("jsonrpc")
            check(root.isObject && version?.isString == true && version.asString() == "2.0" &&
                returnedId?.isIntegralNumber == true && returnedId.bigIntegerValue() == BigInteger.valueOf(requestId.toLong()) &&
                !root.has("error"))
            checkNotNull(root.get("result"))
        }
    } catch (_: Exception) {
        // No gateway URL, exact error body, authentication or raw JSON sent to callers.
        throw EvmOutboundFields.unavailable("Configured EVM observation node did not return a valid response")
    }

    private companion object {
        val json = "application/json".toMediaType()
        val mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(3, TimeUnit.SECONDS).build()
    }
}
