package com.wallet.biz.config

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import org.consenlabs.tokencore.wallet.model.ChainType

/** An added signing-library identifier does not enable new wallet application routes. */
internal object WalletAddressPolicy {
    private val legacyChains = setOf(
        ChainType.BITCOIN, ChainType.BITCOINCASH, ChainType.BITCOINSV, ChainType.DASH,
        ChainType.LITECOIN, ChainType.DOGECOIN, ChainType.ETHEREUM, ChainType.TRON,
        ChainType.EOS, ChainType.FILECOIN
    )

    fun hasLegacyChainRoute(chain: String?): Boolean = chain in legacyChains

    fun requireLegacyChain(chain: String?) {
        if (!hasLegacyChainRoute(chain)) throw BizException(ErrorCode.NO_THIS_CHAIN_TYPE.code, "Address service not enabled for this chain")
    }

    fun requireBatch(size: Int) {
        if (size !in 1..100) throw BizException(ErrorCode.ERROR_PARAM.code, "Address batch size must be between 1 and 100")
    }
}
