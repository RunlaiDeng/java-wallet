package com.wallet.biz.observation

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.consenlabs.tokencore.wallet.address.XrpAddressCreator
import org.consenlabs.tokencore.wallet.address.XrpXAddress
import org.springframework.stereotype.Service
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Fixed XRPL Testnet AccountRoot research only; no wallet data, tag-level balances or payment access. */
@Service
class XrpNativeObservation(private val properties: WalletProperties) {
    enum class Capability {
        NOT_APPLICABLE, TESTNET_DISABLED, TESTNET_MISCONFIGURED,
        TESTNET_CONFIGURED_LOCAL_FIXTURE, TESTNET_CONFIGURED_PUBLIC_RPC
    }

    fun capability(): Capability = when {
        !properties.xrpObservation.enabled -> Capability.TESTNET_DISABLED
        else -> when (configuration()?.source) {
            Source.LOCAL_TEST_FIXTURE -> Capability.TESTNET_CONFIGURED_LOCAL_FIXTURE
            Source.OFFICIAL_TESTNET_RPC -> Capability.TESTNET_CONFIGURED_PUBLIC_RPC
            null -> Capability.TESTNET_MISCONFIGURED
        }
    }

    fun observe(address: String): Balance {
        if (!properties.xrpObservation.enabled)
            throw BizException(ErrorCode.NOT_SUPPORT.code, "XRPL Testnet observation is disabled")
        val target = configuration()
            ?: throw BizException(ErrorCode.NOT_SUPPORT.code, "XRPL Testnet observation configuration is invalid")
        val account = parseAccount(address)
            ?: throw BizException(ErrorCode.ERROR_PARAM.code, "Expected a canonical classic or untagged test-network T-address")
        val rpc = XrpTestnetReadOnlyRpc(target.url, target.source == Source.LOCAL_TEST_FIXTURE)
        return try {
            val server = rpc.serverInfo()
            val info = checkNotNull(server.get("info"))
            check(success(server) && info.isObject && uint32(info.get("network_id")) == 1L &&
                info.get("server_state")?.literal() in setOf("full", "validating", "proposing") &&
                (!info.has("amendment_blocked") || info.get("amendment_blocked").isBoolean &&
                    !info.get("amendment_blocked").asBoolean()) && !info.has("closed_ledger"))
            check(uint32(info.get("validation_quorum")) > 0)
            val tip = checkNotNull(info.get("validated_ledger"))
            check(tip.isObject)
            val hash = ledgerHash(tip.get("hash"))
            val sequence = uint32(tip.get("seq"))
            check(sequence > 0)
            val age = uint32(tip.get("age"))
            check(age <= MAX_LEDGER_AGE_SECONDS)

            // Query the exact validated hash from this same configured node; do
            // not use a shifting "validated" shortcut for the account lookup.
            val observed = rpc.accountInfo(account.classic, hash)
            check(observed.get("validated")?.isBoolean == true && observed.get("validated").asBoolean() &&
                !observed.has("ledger_current_index") && ledgerHash(observed.get("ledger_hash")) == hash &&
                uint32(observed.get("ledger_index")) == sequence)
            val amount = if (success(observed)) {
                check(!observed.has("queue_data"))
                val root = checkNotNull(observed.get("account_data"))
                check(root.isObject && root.get("Account")?.literal() == account.classic &&
                    root.get("LedgerEntryType")?.literal() == "AccountRoot")
                val raw = checkNotNull(root.get("Balance")).literal()
                check(raw.matches(Regex("0|[1-9][0-9]{0,17}")))
                raw.toBigInteger().also { check(it <= MAX_DROPS) }
            } else {
                // Only the typed account_info error for this exact account and
                // validated anchor is absence. A wrong ledger, generic error or
                // absent/ambiguous response cannot masquerade as zero or absence.
                check(observed.get("status")?.literal() == "error" &&
                    observed.get("error")?.literal() == "actNotFound" && uint32(observed.get("error_code")) == 19L &&
                    observed.get("account")?.literal() == account.classic && !observed.has("account_data"))
                val request = checkNotNull(observed.get("request"))
                check(request.isObject && request.get("command")?.literal() == "account_info" &&
                    request.get("account")?.literal() == account.classic &&
                    ledgerHash(request.get("ledger_hash")) == hash && uint32(request.get("api_version")) == 2L &&
                    !request.has("ledger_index"))
                null
            }
            Balance("XRPL_TESTNET", "1", address, account.classic, account.type,
                if (amount == null) AccountStatus.ACCOUNT_NOT_FOUND else AccountStatus.ACCOUNT_OBSERVED,
                amount?.toString(), amount?.let { BigDecimal(it, 6).toPlainString() }, "XRP", 6,
                "ACCOUNT_ROOT_NATIVE_BALANCE", hash, sequence.toString(), true, age.toString(), target.source)
        } catch (_: Exception) {
            throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                "Configured XRPL Testnet RPC did not return a valid pinned account observation")
        }
    }

    private data class Account(val classic: String, val type: AddressType)
    private data class Configuration(val url: HttpUrl, val source: Source)

    private fun parseAccount(address: String): Account? = try {
        when {
            address.startsWith("r") && XrpAddressCreator.decodeClassic(address).size == 20 ->
                Account(address, AddressType.CLASSIC_NETWORK_NEUTRAL)
            address.startsWith("T") -> XrpXAddress.decode(address).let {
                // A tag is not a separate ledger account. Even a zero tag is a
                // tag: reject instead of falsely labeling the account balance.
                if (it.network != XrpXAddress.Network.TEST_NETWORK || it.destinationTag != null ||
                    XrpXAddress.encode(it.classicAddress, null, it.network) != address) null
                else Account(it.classicAddress, AddressType.UNTAGGED_TEST_X_ADDRESS)
            }
            else -> null
        }
    } catch (_: IllegalArgumentException) { null }

    private fun configuration(): Configuration? {
        val p = properties.xrpObservation
        if (p.expectedNetworkId != "1") return null
        val raw = try { URI.create(p.rpcUrl) } catch (_: IllegalArgumentException) { return null }
        if (raw.rawUserInfo != null || raw.rawQuery != null || raw.rawFragment != null ||
            raw.rawPath !in setOf("", "/")) return null
        val url = p.rpcUrl.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            url.query != null || url.encodedPath != "/") return null
        val source = when {
            raw.host == PUBLIC_HOST && url.isHttps && url.host == PUBLIC_HOST && url.port == 51234 ->
                Source.OFFICIAL_TESTNET_RPC
            raw.host == "127.0.0.1" && url.scheme == "http" && url.host == "127.0.0.1" && raw.port in 1..65535 ->
                Source.LOCAL_TEST_FIXTURE
            else -> return null
        }
        return Configuration(url, source)
    }

    private fun JsonNode.literal(): String {
        check(isString)
        return asString()
    }

    private fun uint32(node: JsonNode?): Long {
        check(node?.isIntegralNumber == true)
        val n = node.bigIntegerValue()
        check(n.signum() >= 0 && n.bitLength() <= 32)
        return n.toLong()
    }

    private fun ledgerHash(node: JsonNode?): String {
        val value = checkNotNull(node).literal()
        check(value.matches(Regex("[0-9a-fA-F]{64}")) && value.any { it != '0' })
        return value.uppercase(Locale.ROOT)
    }

    private fun success(result: JsonNode): Boolean = result.get("status")?.literal() == "success" &&
        !result.has("error") && !result.has("error_code")

    data class Balance(
        val network: String, val networkId: String, val inputAddress: String, val classicAddress: String,
        val addressType: AddressType, val accountStatus: AccountStatus, val amountBaseUnits: String?,
        val displayAmount: String?, val symbol: String, val displayExponent: Int, val balanceScope: String,
        val ledgerHash: String, val ledgerIndex: String, val validatedReported: Boolean,
        val ledgerAgeAtSelectionSeconds: String, val source: Source
    )
    enum class Source { OFFICIAL_TESTNET_RPC, LOCAL_TEST_FIXTURE }
    enum class AddressType { CLASSIC_NETWORK_NEUTRAL, UNTAGGED_TEST_X_ADDRESS }
    enum class AccountStatus { ACCOUNT_OBSERVED, ACCOUNT_NOT_FOUND }

    private companion object {
        const val PUBLIC_HOST = "s.altnet.rippletest.net"
        const val MAX_LEDGER_AGE_SECONDS = 120L
        val MAX_DROPS = BigInteger("100000000000000000")
    }
}

/** The documented XRPL HTTP transport: one method and one parameter object, no arbitrary RPC. */
private class XrpTestnetReadOnlyRpc(private val url: HttpUrl, local: Boolean) {
    private val client = if (local) localClient else publicClient
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if(local) 5 else 20L)

    fun serverInfo(): JsonNode = read("server_info", mapper.createObjectNode().put("api_version",2))
    fun accountInfo(account: String, ledger: String): JsonNode = read("account_info",
        mapper.createObjectNode().put("api_version",2).put("account",account).put("ledger_hash",ledger))

    private fun read(method: String, params: JsonNode): JsonNode {
        val message = mapper.createObjectNode().put("method",method)
        message.set("params",mapper.createArrayNode().add(params))
        val request = Request.Builder().url(url).header("Accept","application/json")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .post(mapper.writeValueAsBytes(message).toRequestBody(json)).build()
        val call = client.newCall(request)
        val remaining = deadline-System.nanoTime()
        check(remaining>0)
        call.timeout().timeout(minOf(remaining,call.timeout().timeoutNanos()),TimeUnit.NANOSECONDS)
        // XRPL's documented one-request HTTP format has no mandatory RPC id:
        // each synchronous response corresponds to that HTTP call. Verify the
        // result shape and exact account/hash/ledger correlation at the service.
        return call.execute().use { res ->
            check(res.code==200)
            val body=checkNotNull(res.body)
            check(body.contentLength()<=LIMIT)
            val bytes=body.byteStream().readNBytes(LIMIT+1)
            check(bytes.size<=LIMIT)
            val root=mapper.readTree(bytes)
            check(root.isObject && !root.has("error") && !root.has("error_code"))
            val result=checkNotNull(root.get("result"))
            check(result.isObject && result.get("status")?.isString==true)
            if(root.has("status")) check(root.get("status").isString &&
                root.get("status").asString()==result.get("status").asString())
            for (envelope in listOf(root,result)) {
                check(!envelope.has("forwarded") || envelope.get("forwarded").isBoolean && !envelope.get("forwarded").asBoolean())
                if(envelope.has("warning")) check(envelope.get("warning").isString &&
                    envelope.get("warning").asString()!="load")
                if(envelope.has("warnings")) {
                    val warnings=envelope.get("warnings")
                    check(warnings.isArray && warnings.toList().all {
                        it.isObject && it.get("id")?.isIntegralNumber==true && it.get("id").bigIntegerValue() !in
                            setOf(BigInteger.valueOf(1002),BigInteger.valueOf(1003),BigInteger.valueOf(2001))
                    })
                }
            }
            result
        }
    }

    private companion object {
        const val LIMIT=64*1024
        val json="application/json".toMediaType()
        val mapper=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private fun builder()=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
        val localClient=builder().proxy(Proxy.NO_PROXY).callTimeout(3,TimeUnit.SECONDS).build()
        val publicClient=builder().callTimeout(12,TimeUnit.SECONDS).build()
    }
}
