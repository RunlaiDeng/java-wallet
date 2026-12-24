package com.wallet.biz.outbound

import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tools.jackson.databind.JsonNode

/**
 * Isolated read-only research; this result never authorizes a spend or releases a hold.
 * Two operator-trusted sources must agree. Agreement is not a consensus or state proof.
 */
internal class EvmFinalizedBalanceEvidence(
    firstUrl: String,
    secondUrl: String,
    expectedChainId: String,
    expectedGenesisHash: String,
    private val minimumHeight: BigInteger,
    private val maximumAge: Duration,
    private val clock: Clock = Clock.systemUTC()
) {
    private val sources = sources(firstUrl, secondUrl)
    private val chain = EvmOutboundFields.chainId(expectedChainId)
    private val genesis = hash(expectedGenesisHash).also { require(it != zeroHash) }
    init {
        require(minimumHeight.signum() >= 0 && minimumHeight.bitLength() <= 64)
        require(maximumAge >= Duration.ofSeconds(1) && maximumAge <= Duration.ofHours(24))
    }

    data class Snapshot(
        val chainId: BigInteger, val height: BigInteger, val blockHash: String, val blockTime: Instant,
        val account: String, val nativeWei: BigInteger, val tokenContract: String?, val tokenUnits: BigInteger?
    )

    private data class Header(val height: BigInteger, val hash: String, val time: Instant)
    private data class Amounts(val native: BigInteger, val token: BigInteger?)

    fun read(account: String, tokenContract: String? = null): Snapshot {
        val address = EvmOutboundFields.address(account)
        val token = tokenContract?.let(EvmOutboundFields::address)
        val rpc = sources.map { EvmReceiptRpc(it) }
        rpc.forEach(::verifyIdentity)
        val reported = rpc.map { header(it.finalizedBlock()) }
        val anchor = reported.minBy { it.height }
        ensure(anchor.height >= minimumHeight && fresh(anchor))
        // If the finalized heights differ, re-read the lower height on both
        // providers. Do not read balances by block number or fallback to latest.
        rpc.forEach { verifyCanonical(it, anchor) }
        reported.forEach {
            ensure(it.time >= anchor.time && fresh(it))
            if (it.height == anchor.height) ensure(it == anchor)
        }
        val values = rpc.map { source ->
            val native = quantity(source.nativeBalanceAtHash(address, anchor.hash))
            val units = token?.let { source.tokenWord(it, address, anchor.hash) }
            Amounts(native, units)
        }
        ensure(values[0] == values[1])
        rpc.forEachIndexed { index, source ->
            val later = header(source.finalizedBlock())
            ensure(later.height >= reported[index].height && later.time >= reported[index].time && fresh(later))
            if (later.height == reported[index].height) ensure(later == reported[index])
            verifyCanonical(source, anchor)
            verifyIdentity(source)
        }
        ensure(fresh(anchor))
        return Snapshot(chain, anchor.height, anchor.hash, anchor.time, address, values[0].native, token, values[0].token)
    }

    private fun verifyIdentity(rpc: EvmReceiptRpc) {
        ensure(quantity(rpc.chainId()) == chain)
        val block = rpc.block(BigInteger.ZERO)
        ensure(quantity(field(block, "number")) == BigInteger.ZERO && hash(string(field(block, "hash"))) == genesis)
    }

    private fun verifyCanonical(rpc: EvmReceiptRpc, expected: Header) {
        ensure(header(rpc.block(expected.height)) == expected)
    }

    private fun fresh(header: Header): Boolean {
        val now = clock.instant()
        return !header.time.isAfter(now) && Duration.between(header.time, now) <= maximumAge
    }

    private fun header(node: JsonNode): Header {
        val height = quantity(field(node, "number"))
        val hash = hash(string(field(node, "hash")))
        val seconds = quantity(field(node, "timestamp"))
        ensure(height.bitLength() <= 64 && hash != zeroHash && seconds <= maxInstantSecond)
        return Header(height, hash, Instant.ofEpochSecond(seconds.longValueExact()))
    }

    private fun EvmReceiptRpc.tokenWord(contract: String, account: String, blockHash: String): BigInteger {
        val word = string(tokenBalanceAtHash(contract, account, blockHash))
        ensure(word.length == 66 && fullWord.matches(word))
        return BigInteger(word.substring(2), 16)
    }

    private fun quantity(node: JsonNode) = EvmOutboundFields.quantity(string(node))
    private fun string(node: JsonNode) = node.takeIf { it.isString }?.asString() ?: unavailable()
    private fun field(node: JsonNode, name: String) =
        if (node.isObject) node.get(name) ?: unavailable() else unavailable()

    private companion object {
        val fullWord = Regex("0x[0-9a-fA-F]{64}")
        val zeroHash = "0x" + "0".repeat(64)
        val maxInstantSecond = BigInteger.valueOf(Instant.MAX.epochSecond)
        fun hash(value: String) = value.takeIf { it.length == 66 && fullWord.matches(it) }
            ?.let(EvmOutboundFields::hash) ?: unavailable()
        fun ensure(value: Boolean) { if (!value) unavailable() }
        fun unavailable(): Nothing = throw EvmOutboundFields.unavailable("Finalized EVM balance evidence is unavailable or inconsistent")

        fun sources(first: String, second: String): List<String> {
            val urls = listOf(first, second).map { value ->
                value.toHttpUrlOrNull()?.takeIf {
                    it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
                        (it.isHttps || it.host == "127.0.0.1" || it.host == "::1")
                } ?: throw EvmOutboundFields.invalid("Invalid finalized EVM evidence endpoint")
            }
            val a = urls[0]
            val b = urls[1]
            // Distinct origin gates obvious self-comparison; operators must
            // still ensure the upstream clients are independent.
            if (a.host == b.host && a.port == b.port)
                throw EvmOutboundFields.invalid("Finalized EVM evidence requires two distinct endpoint origins")
            return urls.map { it.toString() }
        }
    }
}
