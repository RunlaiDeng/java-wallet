package com.wallet.biz.observation

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.consenlabs.tokencore.wallet.address.CosmosAddressCreator
import org.springframework.stereotype.Service
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

/** Native OSMO testnet bank balance only; no wallet data, arbitrary denoms, private keys or writes. */
@Service
class OsmosisNativeObservation(private val properties: WalletProperties) {
    enum class Capability {
        NOT_APPLICABLE, TESTNET_DISABLED, TESTNET_MISCONFIGURED,
        TESTNET_CONFIGURED_LOCAL_FIXTURE, TESTNET_CONFIGURED_PUBLIC_LCD
    }

    fun capability(): Capability = when {
        !properties.osmosisObservation.enabled -> Capability.TESTNET_DISABLED
        else -> when (configuration()?.source) {
            Source.LOCAL_TEST_FIXTURE -> Capability.TESTNET_CONFIGURED_LOCAL_FIXTURE
            Source.OFFICIAL_TESTNET_LCD -> Capability.TESTNET_CONFIGURED_PUBLIC_LCD
            null -> Capability.TESTNET_MISCONFIGURED
        }
    }

    fun observe(address: String): Balance {
        if (!properties.osmosisObservation.enabled)
            throw BizException(ErrorCode.NOT_SUPPORT.code, "Osmosis testnet observation is disabled")
        val target = configuration()
            ?: throw BizException(ErrorCode.NOT_SUPPORT.code, "Osmosis testnet observation configuration is invalid")
        if (!validAccount(address))
            throw BizException(ErrorCode.ERROR_PARAM.code, "Expected a canonical 20-byte osmo account address")
        // All identity and native unit checks are made against this same fixed
        // trusted LCD, not a caller-selected or separately inferred network.
        val lcd = OsmosisReadOnlyLcd(target.url, target.source == Source.LOCAL_TEST_FIXTURE)
        return try {
            val identity = lcd.nodeInfo().json.get("default_node_info")
            check(identity?.isObject == true && identity.get("network")?.isString == true &&
                identity.get("network").asString() == CHAIN_ID)
            val staking = lcd.stakingParams().json.get("params")
            check(staking?.isObject == true && staking.get("bond_denom")?.isString == true &&
                staking.get("bond_denom").asString() == DENOM)
            val observation = lcd.nativeBalance(address)
            val coin = observation.json.get("balance")
            check(coin?.isObject == true && coin.get("denom")?.isString == true &&
                coin.get("denom").asString() == DENOM)
            val amount = coinAmount(coin.get("amount"))
            val height = balanceHeight(observation.heights, observation.gatewayHeights)
            Balance(CHAIN_ID, address, DENOM, amount.toString(), BigDecimal(amount, DISPLAY_EXPONENT).toPlainString(),
                "OSMO", DISPLAY_EXPONENT, height, if (height == null) HeightStatus.UNAVAILABLE else HeightStatus.NODE_REPORTED,
                target.source)
        } catch (_: Exception) {
            // Do not propagate provider contents, URLs or transport details.
            throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                "Configured Osmosis LCD did not return a valid native testnet observation")
        }
    }

    private data class Configuration(val url: HttpUrl, val source: Source)

    private fun configuration(): Configuration? {
        val p = properties.osmosisObservation
        if (p.expectedChainId != CHAIN_ID) return null
        val raw = try { URI.create(p.lcdUrl) } catch (_: IllegalArgumentException) { return null }
        if (raw.rawUserInfo != null || raw.rawQuery != null || raw.rawFragment != null ||
            raw.rawPath !in setOf("", "/")) return null
        val url = p.lcdUrl.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            url.query != null || url.encodedPath != "/") return null
        val source = when {
            url.isHttps && url.host == "lcd.testnet.osmosis.zone" && url.port == 443 -> Source.OFFICIAL_TESTNET_LCD
            url.scheme == "http" && url.host == "127.0.0.1" -> Source.LOCAL_TEST_FIXTURE
            else -> return null
        }
        return Configuration(url, source)
    }

    private fun validAccount(address: String): Boolean = try {
        CosmosAddressCreator("osmo").decodeAddress(address).size == 20
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun coinAmount(node: JsonNode?): BigInteger {
        check(node?.isString == true)
        val text = node.asString()
        check(text.matches(Regex("0|[1-9][0-9]{0,77}")))
        val amount = text.toBigInteger()
        // Cosmos SDK math.Int permits 256 bits of magnitude; balances cannot be negative.
        check(amount.signum() >= 0 && amount.bitLength() <= 256)
        return amount
    }

    private fun balanceHeight(direct: List<String>, gateway: List<String>): String? {
        // gRPC-Gateway forwards Cosmos metadata with its own HTTP prefix.
        // Each spelling is single-valued; if both are present they must agree exactly.
        check(direct.size <= 1 && gateway.size <= 1)
        val height = direct.firstOrNull() ?: gateway.firstOrNull() ?: return null
        check(gateway.isEmpty() || gateway.first() == height)
        // Only use the exact reported balance-response header, never another RPC's height.
        check(height.matches(Regex("[1-9][0-9]{0,18}")) && (height.toLongOrNull() ?: 0L) > 0)
        return height
    }

    data class Balance(
        val chainId: String, val address: String, val denom: String, val amountBaseUnits: String,
        val displayAmount: String, val symbol: String, val displayExponent: Int, val blockHeight: String?,
        val heightStatus: HeightStatus, val source: Source
    )
    enum class Source { OFFICIAL_TESTNET_LCD, LOCAL_TEST_FIXTURE }
    enum class HeightStatus { NODE_REPORTED, UNAVAILABLE }

    private companion object {
        const val CHAIN_ID = "osmo-test-5"
        const val DENOM = "uosmo"
        // Fixed testnet asset definition from Cosmos Chain Registry, not a guessed arbitrary token precision.
        const val DISPLAY_EXPONENT = 6
    }
}

/** Closed transport: exactly three fixed REST GET paths, no signer, writes or redirects. */
private class OsmosisReadOnlyLcd(private val root: HttpUrl, local: Boolean) {
    private val client = if (local) localClient else publicClient

    fun nodeInfo() = read(root.newBuilder().addPathSegments("cosmos/base/tendermint/v1beta1/node_info").build())
    fun stakingParams() = read(root.newBuilder().addPathSegments("cosmos/staking/v1beta1/params").build())
    fun nativeBalance(address: String) = read(root.newBuilder().addPathSegments("cosmos/bank/v1beta1/balances")
        .addPathSegment(address).addPathSegment("by_denom").addQueryParameter("denom", "uosmo").build())

    data class Result(val json: JsonNode, val heights: List<String>, val gatewayHeights: List<String>)

    private fun read(url: HttpUrl): Result {
        val request = Request.Builder().url(url).get().header("Accept", "application/json")
            .cacheControl(CacheControl.FORCE_NETWORK).build()
        return client.newCall(request).execute().use { res ->
            check(res.isSuccessful)
            val body = checkNotNull(res.body)
            check(body.contentLength() <= MAX_RESPONSE_BYTES)
            val bytes = body.byteStream().readNBytes(MAX_RESPONSE_BYTES + 1)
            check(bytes.size <= MAX_RESPONSE_BYTES)
            val json = mapper.readTree(bytes)
            check(json.isObject && !json.has("error") && !json.has("code"))
            Result(json, res.headers.values("x-cosmos-block-height"),
                res.headers.values("grpc-metadata-x-cosmos-block-height"))
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 64 * 1024
        val mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private fun builder() = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
        val localClient = builder().proxy(Proxy.NO_PROXY).callTimeout(3, TimeUnit.SECONDS).build()
        // Fixed HTTPS host still uses the process's ordinary trusted JVM proxy/TLS configuration.
        val publicClient = builder().callTimeout(12, TimeUnit.SECONDS).build()
    }
}
