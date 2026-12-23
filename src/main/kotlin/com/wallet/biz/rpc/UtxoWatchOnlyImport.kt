package com.wallet.biz.rpc

import java.net.URI
import java.util.Locale
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import wf.bitcoin.javabitcoindrpcclient.BitcoinJSONRPCClient

/** A queue row may be removed only after its configured watch-only wallet acknowledges it. */
internal object UtxoWatchOnlyImport {
    // The pinned BitcoinJSONRPCClient transport emits this string ID for each single request.
    private const val REQUEST_ID = "1"
    private const val MAX_REPLY_BYTES = 8192
    private val base58Address = Regex("[123mn][1-9A-HJ-NP-Za-km-z]{25,34}")
    private val witnessAddress = Regex("(?:bc1|tb1|bcrt1)[ac-hj-np-z02-9]{6,87}")
    private val descriptorChecksum = Regex("[a-z0-9]{8}")
    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun requireAcknowledged(rpc: BitcoinJSONRPCClient, address: String) {
        // The SDK's importAddress wrapper discards the result. Inspect the positive envelope.
        check(result(rpc, "importaddress", address, "wallet", false).isNull) {
            "Node did not acknowledge the watch-only address import"
        }
    }

    fun requireDescriptorAcknowledged(endpoint: String, address: String) {
        val uri = URI(endpoint)
        check(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
            uri.rawPath.orEmpty().let { it.startsWith("/wallet/") && it.length > 8 } &&
            uri.rawQuery == null && uri.rawFragment == null) {
            "A wallet-scoped Bitcoin RPC endpoint is required"
        }
        val lowerAddress = address.lowercase(Locale.ROOT)
        val literal = when {
            base58Address.matches(address) -> address
            witnessAddress.matches(lowerAddress) &&
                (address == lowerAddress || address == address.uppercase(Locale.ROOT)) -> lowerAddress
            else -> error("A literal Bitcoin address is required for a descriptor import")
        }
        val rpc = BitcoinJSONRPCClient(uri.toURL())
        val wallet = result(rpc, "getwalletinfo")
        check(wallet.isObject && explicitBoolean(wallet, "private_keys_enabled", false)) {
            "Bitcoin descriptor import requires a wallet with private keys disabled"
        }

        // Build only the public addr() expression. Bitcoin Core validates the network/address
        // and computes its descriptor checksum; arbitrary scripts or keys cannot enter here.
        val expression = "addr($literal)"
        val info = result(rpc, "getdescriptorinfo", expression)
        val checksum = info.path("checksum")
        check(info.isObject && explicitBoolean(info, "isrange", false) &&
            explicitBoolean(info, "hasprivatekeys", false) &&
            checksum.isString && descriptorChecksum.matches(checksum.asString())) {
            "Node did not return a valid public address descriptor"
        }
        val descriptor = "$expression#${checksum.asString()}"
        check(info.path("descriptor").let { it.isString && it.asString() == descriptor }) {
            "Node returned a different address descriptor"
        }

        val items = result(rpc, "importdescriptors", listOf(mapOf(
            "desc" to descriptor, "timestamp" to "now", "active" to false, "label" to "wallet"
        )))
        check(items.isArray && items.size() == 1)
        val item = items[0]
        check(item.isObject && explicitBoolean(item, "success", true) &&
            absentOrNull(item.path("error")) &&
            item.path("warnings").let { it.isMissingNode || it.isArray && it.size() == 0 }) {
            "Bitcoin descriptor import was not acknowledged"
        }
    }

    private fun explicitBoolean(objectNode: JsonNode, key: String, expected: Boolean): Boolean =
        objectNode.path(key).let { it.isBoolean && it.asBoolean() == expected }

    private fun absentOrNull(field: JsonNode): Boolean = field.isMissingNode || field.isNull

    private fun result(rpc: BitcoinJSONRPCClient, method: String, vararg params: Any): JsonNode {
        val reply = rpc.queryForStream(method, *params).use {
            val body = it.readNBytes(MAX_REPLY_BYTES + 1)
            check(body.size <= MAX_REPLY_BYTES)
            mapper.readTree(body)
        }
        check(reply.isObject && reply.path("id").let { it.isString && it.asString() == REQUEST_ID } &&
            absentOrNull(reply.path("error")) && !reply.path("result").isMissingNode) {
            "Node did not send a matching watch-only RPC acknowledgment"
        }
        return reply.path("result")
    }
}
