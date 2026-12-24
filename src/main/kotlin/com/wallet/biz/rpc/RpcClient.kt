package com.wallet.biz.rpc

import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.rpc.BitcoinFork.*
import tools.jackson.databind.JsonNode
import org.consenlabs.tokencore.wallet.model.ChainType
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import org.springframework.web.client.RestTemplate
import wf.bitcoin.javabitcoindrpcclient.BitcoinJSONRPCClient
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class RpcClient {

    private val logger = LoggerFactory.getLogger(RpcClient::class.java)

    fun getGasPrice(): Int = gasPrice { ethRpc() }
    fun getGasPrice(rpc: EthRpc): Int = gasPrice(allowFallback = !rpc.exposureFixtureOnly) { rpc }
    private fun gasPrice(allowFallback: Boolean = true, rpc: () -> EthRpc): Int {
        val nodePrice = runCatching {
            val response = rpc().ethGasPrice().send()
            require(!response.hasError())
            response.gasPrice.toBigDecimal().movePointLeft(9).positiveInt()
        }.getOrNull()
        if (nodePrice != null) return nodePrice
        if (!allowFallback) throw BizException(ErrorCode.ERROR_PARAM.code, "Exposure fixture gas estimate unavailable")

        val fallback = cacheService.getSysConfig(SysConfigKey.ETH_GAS_FALLBACK_URL).trim()
        if (fallback.isNotEmpty()) {
            val estimate = runCatching {
                val level = cacheService.getSysConfig(SysConfigKey.ETH_GAS_LEVEL)
                val scale = configuredFeeMultiplier()
                val response = restTemplate.getForObject(fallback, JsonNode::class.java)
                require(response != null && response.path(level).isNumber)
                response.path(level).decimalValue().multiply(scale).movePointLeft(1).positiveInt()
            }.getOrNull()
            if (estimate != null) return estimate
        }
        throw BizException(ErrorCode.ERROR_PARAM.code, "Ethereum gas estimate unavailable; supply a reviewed gas price")
    }

    fun getSatPerByte(chainType: String = ChainType.BITCOIN, targetBlocks: Int? = null): Long {
        val blocks = targetBlocks ?: when (cacheService.getSysConfig(SysConfigKey.BTC_GAS_LEVEL)) {
            "hourFee" -> 6
            "halfHourFee" -> 3
            else -> 2
        }
        return runCatching {
            val result = bitcoinStyleRpc(chainType).estimateSmartFee(blocks)
            val rate = result.feeRate() ?: error("Node supplied no fee estimate")
            feeRateToSatPerVByte(rate, configuredFeeMultiplier())
        }.getOrElse {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Node fee estimate unavailable; supply a reviewed fee rate")
        }
    }

    private fun configuredFeeMultiplier(): BigDecimal {
        val configured = cacheService.getSysConfig(SysConfigKey.GAS_PROP).trim()
        val value = if (configured.isEmpty()) BigDecimal.ONE else configured.toBigDecimal()
        require(value.signum() > 0 && value <= BigDecimal.ONE)
        return value
    }

    private fun BigDecimal.positiveInt(): Int {
        require(signum() > 0)
        return setScale(0, RoundingMode.CEILING).intValueExact()
    }

    companion object {
        /** Node fee is coin/kvirtual-byte; wallet legacy API accepts base unit per virtual byte. */
        internal fun feeRateToSatPerVByte(rate: BigDecimal, multiplier: BigDecimal): Long {
            require(rate.signum() > 0 && multiplier.signum() > 0)
            return rate.movePointRight(5).multiply(multiplier).setScale(0, RoundingMode.CEILING).longValueExact()
        }
    }

    fun omniRpc(): OmniRpc {
        val url = getBTCOrForkRpcUrl(SysConfigKey.OMNI_RPC_URL)
        return OmniRpc(url)
    }

    fun ethRpc(): EthRpc {
        val url = getETHRpcUrl()
        return EthRpc(url)
    }

    fun bchRpc(): BchRpc {
        val url = getBTCOrForkRpcUrl(SysConfigKey.BCH_RPC_URL)
        return BchRpc(url)
    }

    fun ltcRpc(): LtcRpc {
        val url = getBTCOrForkRpcUrl(SysConfigKey.LTC_RPC_URL)
        return LtcRpc(url)
    }

    fun bsvRpc(): BsvRpc {
        val url = getBTCOrForkRpcUrl(SysConfigKey.BSV_RPC_URL)
        return BsvRpc(url)
    }

    fun dashRpc(): DashRpc {
        val url = getBTCOrForkRpcUrl(SysConfigKey.DASH_RPC_URL)
        return DashRpc(url)
    }

    fun dogeRpc(): DogeRpc {
        val url = getBTCOrForkRpcUrl(SysConfigKey.DOGE_RPC_URL)
        return DogeRpc(url)
    }

    private fun getBTCOrForkRpcUrl(key: SysConfigKey): String {
        val url = cacheService.getSysConfig(key)
        if (url.isBlank()) {
            logger.error("RPC URL not configured for $key")
            throw IllegalStateException("RPC URL not configured for $key")
        }
        return url
    }

    internal fun getETHRpcUrl(): String {
        val url = cacheService.getSysConfig(SysConfigKey.ETH_RPC_URL)
        if (url.isBlank()) {
            logger.error("ETH RPC URL not configured")
            throw IllegalStateException("ETH RPC URL not configured")
        }
        return url
    }

    fun trxApi(): TrxApi {
        val url = cacheService.getSysConfig(SysConfigKey.TRX_API_URL)
        return TrxApi(url, restTemplate)
    }

    /** UTXO-style chains that use a Bitcoin JSON-RPC compatible node. */
    fun bitcoinStyleRpc(chainType: String): BitcoinJSONRPCClient {
        return when (chainType) {
            ChainType.BITCOIN -> omniRpc()
            ChainType.LITECOIN -> ltcRpc()
            ChainType.BITCOINCASH -> bchRpc()
            ChainType.BITCOINSV -> bsvRpc()
            ChainType.DASH -> dashRpc()
            ChainType.DOGECOIN -> dogeRpc()
            else -> throw IllegalStateException("No UTXO RPC client for chain: $chainType")
        }
    }

    @Autowired
    lateinit var cacheService: com.wallet.biz.cache.CacheService

    @Autowired
    lateinit var restTemplate: RestTemplate
}
