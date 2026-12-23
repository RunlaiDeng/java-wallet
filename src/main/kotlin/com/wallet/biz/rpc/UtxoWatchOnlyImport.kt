package com.wallet.biz.rpc

import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import wf.bitcoin.javabitcoindrpcclient.BitcoinJSONRPCClient

/** A queue row may be removed only after the legacy watch-only RPC acknowledges it. */
internal object UtxoWatchOnlyImport {
    // The pinned BitcoinJSONRPCClient transport emits this string ID for each single request.
    private const val REQUEST_ID = "1"
    private const val MAX_REPLY_BYTES = 8192
    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun requireAcknowledged(rpc: BitcoinJSONRPCClient, address: String) {
        // The SDK's importAddress wrapper discards the result. Keep its existing endpoint,
        // authentication and timeouts, but inspect the complete success envelope ourselves.
        val reply = rpc.queryForStream("importaddress", address, "wallet", false).use {
            val body = it.readNBytes(MAX_REPLY_BYTES + 1)
            check(body.size <= MAX_REPLY_BYTES)
            mapper.readTree(body)
        }
        check(reply.isObject && reply.path("id").let { it.isString && it.asString() == REQUEST_ID } &&
            reply.path("result").isNull && reply.path("error").let { it.isMissingNode || it.isNull }) {
            "Node did not acknowledge the watch-only address import"
        }
    }
}
