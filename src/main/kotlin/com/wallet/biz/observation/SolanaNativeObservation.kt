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
import org.consenlabs.tokencore.wallet.address.SolanaAddressCreator
import org.springframework.stereotype.Service
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.net.Proxy
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Research-only read of a public Solana account's native lamports.
 * No dynamic RPC methods, token-account interpretation, wallet state or key access.
 */
@Service
class SolanaNativeObservation(private val properties: WalletProperties) {
    enum class Capability {
        NOT_APPLICABLE, NONPRODUCTION_DISABLED, NONPRODUCTION_MISCONFIGURED, NONPRODUCTION_CONFIGURED
    }

    /** Local configuration inspection only; no network and no endpoint/pin disclosed. */
    fun capability(): Capability = when {
        !properties.solanaObservation.enabled -> Capability.NONPRODUCTION_DISABLED
        configuration() == null -> Capability.NONPRODUCTION_MISCONFIGURED
        else -> Capability.NONPRODUCTION_CONFIGURED
    }

    fun observe(address: String): Balance {
        if (!properties.solanaObservation.enabled)
            throw BizException(ErrorCode.NOT_SUPPORT.code, "Nonproduction Solana observation is disabled")
        val target = configuration()
            ?: throw BizException(ErrorCode.NOT_SUPPORT.code, "Nonproduction Solana observation configuration is invalid")
        if (!canonicalHashOrAddress(address))
            throw BizException(ErrorCode.ERROR_PARAM.code, "Expected a canonical 32-byte Base58 Solana public address")

        // Pin a trusted configured node's cluster before reading its reported balance.
        // The node itself still supplies both answers: no independent cluster/finality certification.
        val rpc = ReadOnlySolanaRpc(target.url)
        return try {
            val genesis = rpc.genesis()
            check(genesis.isString && genesis.asString() == target.genesisHash)
            val observation = rpc.balance(address)
            check(observation.isObject)
            val context = checkNotNull(observation.get("context"))
            check(context.isObject)
            val slot = u64(context.get("slot"))
            val lamports = u64(observation.get("value"))
            Balance("SOLANA", target.cluster, target.genesisHash, address, "finalized",
                slot.toString(), lamports.toString(), BigDecimal(lamports, 9).toPlainString(),
                "CONFIGURED_NONPRODUCTION_RPC")
        } catch (_: Exception) {
            // No provider URL, raw body, exception message or upstream error leaked.
            throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                "Configured Solana observation node did not return a valid pinned response")
        }
    }

    private data class Configuration(val cluster: String, val url: HttpUrl, val genesisHash: String)

    private fun configuration(): Configuration? {
        val p = properties.solanaObservation
        val raw = try { URI.create(p.rpcUrl) } catch (_: IllegalArgumentException) { return null }
        if (raw.rawUserInfo != null || raw.rawQuery != null || raw.rawFragment != null ||
            raw.rawPath !in setOf("", "/")) return null
        val url = p.rpcUrl.toHttpUrlOrNull() ?: return null
        // A caller cannot change the destination. Only the named official public
        // test endpoints or one explicit literal loopback HTTP endpoint are permitted.
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            url.query != null || url.encodedPath != "/") return null
        val allowed = when (p.cluster) {
            "DEVNET" -> url.isHttps && url.host == "api.devnet.solana.com" && url.port == 443
            "TESTNET" -> url.isHttps && url.host == "api.testnet.solana.com" && url.port == 443
            "LOCALNET" -> url.scheme == "http" && url.host == "127.0.0.1"
            else -> false
        }
        if (!allowed || !canonicalHashOrAddress(p.expectedGenesisHash) || p.expectedGenesisHash == MAINNET_GENESIS)
            return null
        return Configuration(p.cluster, url, p.expectedGenesisHash)
    }

    private fun canonicalHashOrAddress(value: String) = try {
        SolanaAddressCreator.decodeAddress(value).size == 32
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun u64(node: JsonNode?): BigInteger {
        check(node?.isIntegralNumber == true)
        val value = node.bigIntegerValue()
        check(value.signum() >= 0 && value.bitLength() <= 64)
        return value
    }

    data class Balance(
        val chain: String, val cluster: String, val genesisHash: String, val address: String,
        val commitmentRequested: String, val slot: String, val lamports: String, val sol: String,
        val source: String
    )

    private companion object {
        // Full Solana mainnet genesis hash (Solana developer documentation); the
        // research route explicitly rejects even a loopback proxy reporting it.
        const val MAINNET_GENESIS = "5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d"
    }
}

/** Closed transport for precisely two public, read-only RPC methods. */
private class ReadOnlySolanaRpc(private val url: HttpUrl) {
    fun genesis(): JsonNode = read("getGenesisHash", mapper.createArrayNode())
    fun balance(address: String): JsonNode = read("getBalance",
        mapper.createArrayNode().add(address).add(mapper.createObjectNode().put("commitment", "finalized")))

    private fun read(method: String, params: JsonNode): JsonNode {
        val id = UUID.randomUUID().toString()
        val message = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method)
        message.set("params", params)
        val req = Request.Builder().url(url).post(mapper.writeValueAsBytes(message).toRequestBody(json)).build()
        return http.newCall(req).execute().use { res ->
            check(res.isSuccessful)
            val body = checkNotNull(res.body)
            check(body.contentLength() <= MAX_RESPONSE_BYTES)
            val bytes = body.byteStream().readNBytes(MAX_RESPONSE_BYTES + 1)
            check(bytes.size <= MAX_RESPONSE_BYTES)
            val root = mapper.readTree(bytes)
            check(root.isObject && root.get("jsonrpc")?.isString == true && root.get("jsonrpc").asString() == "2.0" &&
                root.get("id")?.isString == true && root.get("id").asString() == id && !root.has("error"))
            checkNotNull(root.get("result")).also { check(!it.isNull) }
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 64 * 1024
        val json = "application/json".toMediaType()
        val mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(3, TimeUnit.SECONDS).build()
    }
}
