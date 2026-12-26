package com.wallet.test.research

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.domain.exception.BizException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.consenlabs.tokencore.wallet.address.StellarAddressCreator
import org.springframework.boot.test.context.TestComponent
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Isolated test classpath experiment. No wallet state, keys, transactions, or caller-chosen upstream. */
internal class StellarTestnetHorizonProbe private constructor(private val root: HttpUrl, private val local: Boolean) {
    fun observe(address: String): Observation {
        if (!StellarAddressCreator.isValid(address))
            throw BizException(ErrorCode.ERROR_PARAM.code, "Expected a canonical Stellar G address")
        return try {
            val identity = read(root).json
            check(identity.get("network_passphrase").stringValue() == NETWORK)
            val account = read(root.newBuilder().addPathSegment("accounts").addPathSegment(address).build())
            check(account.json.get("account_id").stringValue() == address)
            if (account.json.has("id")) check(account.json.get("id").stringValue() == address)
            val balances = account.json.get("balances")
            check(balances?.isArray == true && balances.all { it.isObject && it.get("asset_type")?.isString == true })
            val native = balances.single { it.get("asset_type").asString() == "native" }
            check(!native.has("asset_code") && !native.has("asset_issuer") && !native.has("liquidity_pool_id"))
            val decimal = native.get("balance").stringValue()
            check(decimal.matches(AMOUNT))
            val stroops = decimal.replace(".", "").toLong() // Non-negative, sign and int64 bound checked.
            val modified = account.json.get("last_modified_ledger")
            check(modified?.isIntegralNumber == true)
            val lastModified = ledger(modified.asString())
            check(account.latestLedgers.size <= 1)
            val observed = account.latestLedgers.singleOrNull()?.let(::ledger)
            // Account modification and the ledger of this Horizon response are different fields.
            check(observed == null || lastModified <= observed)
            Observation("STELLAR", "TESTNET", address, "XLM", 7, stroops.toString(),
                BigDecimal.valueOf(stroops, 7).toPlainString(), lastModified.toString(), observed?.toString(),
                if (local) "LOCAL_TEST_FIXTURE" else "SDF_TESTNET_HORIZON")
        } catch (_: Exception) {
            throw BizException(ErrorCode.API_NETWORK_BUSY.code, "No valid Stellar TESTNET Horizon observation")
        }
    }

    data class Observation(
        val chain: String, val network: String, val address: String, val symbol: String,
        val displayExponent: Int, val stroops: String, val xlm: String,
        val accountLastModifiedLedger: String, val horizonLatestLedger: String?, val source: String
    )

    private data class Reply(val json: JsonNode, val latestLedgers: List<String>)

    private fun read(url: HttpUrl): Reply {
        val request = Request.Builder().url(url).get().header("Accept", "application/hal+json, application/json")
            .cacheControl(CacheControl.FORCE_NETWORK).build()
        val client = if (local) fixtureClient else officialClient
        return client.newCall(request).execute().use { response ->
            check(response.code == 200)
            val body = checkNotNull(response.body)
            val contentType = checkNotNull(body.contentType())
            check(contentType.type == "application" && (contentType.subtype == "json" || contentType.subtype == "hal+json"))
            check(body.contentLength() <= MAX_BYTES)
            val bytes = body.byteStream().readNBytes(MAX_BYTES + 1)
            check(bytes.size <= MAX_BYTES)
            val json = mapper.readTree(bytes)
            check(json.isObject && !json.has("error"))
            Reply(json, response.headers.values("latest-ledger"))
        }
    }

    private fun JsonNode?.stringValue(): String {
        check(this?.isString == true)
        return asString()
    }

    private fun ledger(raw: String): Long {
        check(raw.matches(POSITIVE_LEDGER))
        return raw.toLong().also { check(it <= 0xffff_ffffL) }
    }

    companion object {
        const val NETWORK = "Test SDF Network ; September 2015"
        private const val MAX_BYTES = 64 * 1024
        private val AMOUNT = Regex("(0|[1-9][0-9]{0,11})\\.[0-9]{7}")
        private val POSITIVE_LEDGER = Regex("[1-9][0-9]{0,9}")
        private val mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private fun baseClient() = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
        private val fixtureClient = baseClient().proxy(Proxy.NO_PROXY).callTimeout(3, TimeUnit.SECONDS).build()
        // Ordinary JVM trust stores and egress only. No custom TLS or fallback destination.
        private val officialClient = baseClient().callTimeout(12, TimeUnit.SECONDS).build()

        fun official() = StellarTestnetHorizonProbe("https://horizon-testnet.stellar.org/".toHttpUrl(), false)

        fun loopback(port: Int): StellarTestnetHorizonProbe {
            require(port in 1..65535)
            return StellarTestnetHorizonProbe("http://127.0.0.1:$port/".toHttpUrl(), true)
        }
    }
}

/** Explicitly imported only by the HTTP test; no component or route in the production Boot JAR. */
@TestComponent
@RestController
internal class StellarTestnetResearchController {
    // Empty/disabled by default. Set only in the isolated test JVM, not through HTTP or app config.
    var probe: StellarTestnetHorizonProbe? = null

    @GetMapping("/block_chain/v1/test_only_stellar_native_balance")
    fun observe(
        @RequestParam(required = false) address: String?,
        request: HttpServletRequest, response: HttpServletResponse
    ): TokenResponse<StellarTestnetHorizonProbe.Observation> {
        response.setHeader("Cache-Control", "no-store")
        if (request.method != "GET" || address == null || request.parameterMap.keys != setOf("address") ||
            request.getParameterValues("address")?.size != 1)
            throw BizException(ErrorCode.ERROR_PARAM.code, "Only one public address parameter is accepted")
        val active = probe ?: throw BizException(ErrorCode.NOT_SUPPORT.code, "Stellar TESTNET research is disabled")
        return TokenResponse(active.observe(address))
    }
}
