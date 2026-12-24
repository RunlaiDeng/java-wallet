package com.wallet.biz.observation

import com.google.common.io.BaseEncoding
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
import org.consenlabs.tokencore.wallet.address.FilecoinAddressCreator
import org.consenlabs.tokencore.wallet.address.FilecoinEvmAddress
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

/** Calibration native actor-balance observation only, without wallet, key, payment or scan access. */
@Service
class FilecoinNativeObservation(private val properties: WalletProperties) {
    enum class Capability {
        NOT_APPLICABLE, CALIBRATION_DISABLED, CALIBRATION_MISCONFIGURED,
        CALIBRATION_CONFIGURED_LOCAL_FIXTURE, CALIBRATION_CONFIGURED_PUBLIC_RPC
    }

    fun capability(): Capability = when {
        !properties.filecoinObservation.enabled -> Capability.CALIBRATION_DISABLED
        else -> when (configuration()?.source) {
            Source.LOCAL_CALIBRATION_FIXTURE -> Capability.CALIBRATION_CONFIGURED_LOCAL_FIXTURE
            Source.OFFICIAL_CALIBRATION_RPC -> Capability.CALIBRATION_CONFIGURED_PUBLIC_RPC
            null -> Capability.CALIBRATION_MISCONFIGURED
        }
    }

    fun observe(address: String): Balance {
        if (!properties.filecoinObservation.enabled)
            throw BizException(ErrorCode.NOT_SUPPORT.code, "Filecoin Calibration observation is disabled")
        val target = configuration()
            ?: throw BizException(ErrorCode.NOT_SUPPORT.code, "Filecoin Calibration observation configuration is invalid")
        val addressType = typeOf(address)
            ?: throw BizException(ErrorCode.ERROR_PARAM.code, "Expected a canonical Calibration t1, t3 or ordinary t410f public address")
        val rpc = CalibrationReadOnlyRpc(target.url, target.source == Source.LOCAL_CALIBRATION_FIXTURE)
        return try {
            check(rpc.networkName().literal() == NETWORK)
            check(rpc.chainId().literal() == HEX_CHAIN_ID)
            val head = rpc.chainHead()
            check(head.isObject)
            val keys = checkNotNull(head.get("Cids"))
            check(keys.isArray && keys.size() in 1..34)
            val cids = keys.toList().map { blockCid(it) }
            check(cids.toSet().size == cids.size)
            val heightNode = head.get("Height")
            val height = if (heightNode == null || heightNode.isNull) null else unsigned(heightNode, 63).toString()

            // Both subsequent reads are evaluated by the same node at the exact same
            // tipset key, not two independent "latest" states.
            val actorId = rpc.lookupId(address, keys)?.literal()
            if (actorId != null) {
                check(actorId.matches(Regex("t0(0|[1-9][0-9]{0,19})")) &&
                    actorId.substring(2).toBigInteger().bitLength() <= 64)
            }
            val amount = if (actorId == null) null else {
                val actor = rpc.actor(address, keys)
                check(actor.isObject)
                actorCid(actor.get("Code"))
                actorCid(actor.get("Head"))
                unsigned(actor.get("Nonce"), 64)
                val balance = checkNotNull(actor.get("Balance")).literal()
                check(balance.matches(Regex("0|[1-9][0-9]{0,77}")))
                balance.toBigInteger().also { check(it.bitLength() <= 256) }
            }

            Balance(NETWORK, CHAIN_ID, address, addressType,
                if (actorId == null) ActorStatus.ACTOR_NOT_FOUND else ActorStatus.ACTOR_OBSERVED,
                actorId, amount?.toString(), amount?.let { BigDecimal(it, DISPLAY_EXPONENT).toPlainString() },
                "FIL", DISPLAY_EXPONENT, cids, height,
                if (height == null) HeightStatus.UNAVAILABLE else HeightStatus.NODE_REPORTED_REFERENCE,
                target.source)
        } catch (_: Exception) {
            // Do not expose provider URLs, error contents, raw replies or exception details.
            throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                "Configured Filecoin RPC did not return a valid pinned Calibration observation")
        }
    }

    private data class Configuration(val url: HttpUrl, val source: Source)

    private fun configuration(): Configuration? {
        val p = properties.filecoinObservation
        if (p.expectedNetworkName != NETWORK || p.expectedChainId != CHAIN_ID) return null
        val raw = try { URI.create(p.rpcUrl) } catch (_: IllegalArgumentException) { return null }
        if (raw.rawUserInfo != null || raw.rawQuery != null || raw.rawFragment != null ||
            raw.rawPath != "/rpc/v1") return null
        val url = p.rpcUrl.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            url.query != null || url.encodedPath != "/rpc/v1") return null
        val source = when {
            raw.host == PUBLIC_HOST && url.isHttps && url.host == PUBLIC_HOST && url.port == 443 ->
                Source.OFFICIAL_CALIBRATION_RPC
            raw.host == "127.0.0.1" && url.scheme == "http" && url.host == "127.0.0.1" && raw.port in 1..65535 ->
                Source.LOCAL_CALIBRATION_FIXTURE
            else -> return null
        }
        return Configuration(url, source)
    }

    private fun typeOf(address: String): AddressType? = try {
        when {
            address.matches(Regex("t1[a-z2-7]{39}")) && FilecoinAddressCreator.decodeProtocolOne(address).size == 21 ->
                AddressType.SECP256K1
            address.matches(Regex("t3[a-z2-7]{84}")) && FilecoinAddressCreator.decodeProtocolThree(address).size == 49 ->
                AddressType.BLS
            address.matches(Regex("t410f[a-z2-7]{39}")) &&
                FilecoinEvmAddress.fromFilecoinAddress(FilecoinEvmAddress.Network.TEST_NETWORK, address)
                    .toFilecoinAddress() == address -> AddressType.EAM
            else -> null
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun JsonNode.literal(): String {
        check(isString)
        return asString()
    }

    private fun unsigned(node: JsonNode?, bits: Int): BigInteger {
        check(node?.isIntegralNumber == true)
        return node.bigIntegerValue().also { check(it.signum() >= 0 && it.bitLength() <= bits) }
    }

    private fun blockCid(node: JsonNode): String {
        val (text, bytes) = cid(node)
        // Lotus block CIDv1, DAG-CBOR and blake2b-256 multihash.
        check(bytes.size == 38 && bytes.copyOfRange(0, 6).contentEquals(BLOCK_CID_PREFIX))
        return text
    }

    private fun actorCid(node: JsonNode?) {
        val (_, bytes) = cid(checkNotNull(node))
        // Actor code/head links may have different codecs and multihashes; validate
        // canonical CIDv1 structure, not an allowlist of actor types or state proof.
        var offset = 0
        fun varint(): Long {
            var value = 0L
            for (shift in 0..56 step 7) {
                check(offset < bytes.size)
                val byte = bytes[offset++].toInt() and 255
                value = value or ((byte and 127).toLong() shl shift)
                if (byte and 128 == 0) {
                    check(shift == 0 || byte != 0)
                    return value
                }
            }
            error("CID varint exceeds bound")
        }
        check(varint() == 1L)
        check(varint() > 0)
        varint()
        check(varint() == (bytes.size - offset).toLong() && offset < bytes.size)
    }

    private fun cid(node: JsonNode): Pair<String, ByteArray> {
        check(node.isObject && node.size() == 1)
        val text = checkNotNull(node.get("/")).literal()
        check(text.matches(Regex("b[a-z2-7]{2,255}")))
        val data = BASE32.decode(text.substring(1))
        check(BASE32.encode(data) == text.substring(1))
        return text to data
    }

    data class Balance(
        val networkName: String, val chainId: String, val address: String, val addressType: AddressType,
        val actorStatus: ActorStatus, val actorId: String?, val amountBaseUnits: String?, val displayAmount: String?,
        val symbol: String, val displayExponent: Int, val referenceTipsetCids: List<String>,
        val referenceTipsetHeight: String?, val heightStatus: HeightStatus, val source: Source
    )
    enum class Source { OFFICIAL_CALIBRATION_RPC, LOCAL_CALIBRATION_FIXTURE }
    enum class AddressType { SECP256K1, BLS, EAM }
    enum class ActorStatus { ACTOR_OBSERVED, ACTOR_NOT_FOUND }
    enum class HeightStatus { NODE_REPORTED_REFERENCE, UNAVAILABLE }

    private companion object {
        const val PUBLIC_HOST = "api.calibration.node.glif.io"
        const val NETWORK = "calibrationnet"
        const val CHAIN_ID = "314159"
        const val HEX_CHAIN_ID = "0x4cb2f"
        const val DISPLAY_EXPONENT = 18
        val BLOCK_CID_PREFIX = byteArrayOf(1, 0x71, 0xa0.toByte(), 0xe4.toByte(), 2, 32)
        val BASE32 = BaseEncoding.base32().lowerCase().omitPadding()
    }
}

/** Closed transport: five specific read-only RPC methods; no generic method, signer or writes. */
private class CalibrationReadOnlyRpc(private val url: HttpUrl, local: Boolean) {
    private val client = if (local) localClient else publicClient
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (local) 9 else 35L)

    fun networkName(): JsonNode = checkNotNull(read("Filecoin.StateNetworkName", mapper.createArrayNode()))
    fun chainId(): JsonNode = checkNotNull(read("eth_chainId", mapper.createArrayNode()))
    fun chainHead(): JsonNode = checkNotNull(read("Filecoin.ChainHead", mapper.createArrayNode(), limit = HEAD_LIMIT))
    fun lookupId(address: String, keys: JsonNode): JsonNode? = read("Filecoin.StateLookupID",
        mapper.createArrayNode().add(address).add(keys), allowActorNotFound = true)
    fun actor(address: String, keys: JsonNode): JsonNode = checkNotNull(read("Filecoin.StateGetActor",
        mapper.createArrayNode().add(address).add(keys)))

    private fun read(method: String, params: JsonNode, limit: Int = STANDARD_LIMIT,
                     allowActorNotFound: Boolean = false): JsonNode? {
        val id = UUID.randomUUID().toString()
        val msg = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method)
        msg.set("params", params)
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .cacheControl(CacheControl.FORCE_NETWORK).post(mapper.writeValueAsBytes(msg).toRequestBody(json)).build()
        val call = client.newCall(request)
        val remaining = deadline - System.nanoTime()
        check(remaining > 0)
        call.timeout().timeout(minOf(remaining, call.timeout().timeoutNanos()), TimeUnit.NANOSECONDS)
        return call.execute().use { res ->
            check(res.isSuccessful)
            val body = checkNotNull(res.body)
            check(body.contentLength() <= limit)
            val bytes = body.byteStream().readNBytes(limit + 1)
            check(bytes.size <= limit)
            val root = mapper.readTree(bytes)
            check(root.isObject && root.get("jsonrpc")?.isString == true && root.get("jsonrpc").asString() == "2.0" &&
                root.get("id")?.isString == true && root.get("id").asString() == id &&
                root.has("result") != root.has("error"))
            if (root.has("error")) {
                val err = root.get("error")
                // Lotus >= 1.35.0 typed ErrActorNotFound from StateLookupID only.
                // Generic provider failures (including old code 3) do not establish absence.
                check(allowActorNotFound && err?.isObject == true &&
                    err.get("code")?.isIntegralNumber == true && err.get("code").bigIntegerValue() == BigInteger.valueOf(11) &&
                    err.get("message")?.isString == true && err.get("message").asString() == "actor not found")
                null
            } else {
                checkNotNull(root.get("result")).also { check(!it.isNull) }
            }
        }
    }

    private companion object {
        const val STANDARD_LIMIT = 64 * 1024
        const val HEAD_LIMIT = 1024 * 1024
        val json = "application/json".toMediaType()
        val mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        private fun builder() = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
        val localClient = builder().proxy(Proxy.NO_PROXY).callTimeout(3, TimeUnit.SECONDS).build()
        // Use ordinary trusted JVM proxy/TLS for this single fixed HTTPS endpoint.
        val publicClient = builder().callTimeout(12, TimeUnit.SECONDS).build()
    }
}
