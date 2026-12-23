package com.wallet.biz.rpc

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import tools.jackson.databind.JsonNode

/** Structural checks against the configured FullNode, not independent chain finality. */
internal object TronScanBlockEnvelope {
    private val tag = Regex("[0-9a-fA-F]{64}")
    private val emptyRoot = "0".repeat(64)

    private fun rawHeader(block: JsonNode): JsonNode {
        val id = block.path("blockID")
        if (!block.isObject || block.hasNonNull("Error") || block.hasNonNull("error") ||
            !id.isString || !tag.matches(id.asString())
        ) throw unavailable()
        return block.path("block_header").path("raw_data")
    }

    private fun readHeight(header: JsonNode): Long {
        val number = header.path("number")
        if (!number.isIntegralNumber) throw unavailable()
        val height = number.bigIntegerValue()
        if (height.signum() < 0 || height.bitLength() > 63) throw unavailable()
        return height.toLong()
    }

    fun height(block: JsonNode): Long = readHeight(rawHeader(block))

    fun transactions(block: JsonNode, expectedHeight: Long): List<JsonNode> {
        val header = rawHeader(block)
        if (readHeight(header) != expectedHeight) throw unavailable()
        val root = header.path("txTrieRoot")
        if (!root.isString || !tag.matches(root.asString())) throw unavailable()
        val node = block.path("transactions")
        // Java-Tron emits the all-zero root for a truly empty block, whose REST list may be omitted.
        if (root.asString() == emptyRoot) {
            if (node.isMissingNode || (node.isArray && node.size() == 0)) return emptyList()
        } else if (node.isArray && node.size() > 0 && node.all { it.isObject }) {
            return node.toList()
        }
        throw unavailable()
    }

    private fun unavailable() =
        BizException(ErrorCode.API_NETWORK_BUSY.code, "TRON block response is unavailable or inconsistent; retry this height")
}
