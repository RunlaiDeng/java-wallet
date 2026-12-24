package com.wallet.biz.outbound

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import org.consenlabs.tokencore.wallet.model.ChainType

/** No configuration can re-enable the withdrawn legacy node-signing routes. */
internal object LegacyForkOutboundSafety {
    private val blocked = setOf(ChainType.BITCOINCASH, ChainType.BITCOINSV)

    fun isBlocked(chain: String?): Boolean = chain != null && chain in blocked

    fun requireAllowed(chain: String?) {
        if (isBlocked(chain)) reject()
    }

    fun reject(): Nothing = throw BizException(ErrorCode.WITHDRAW_POLICY_BLOCKED.code,
        "BCH/BSV legacy withdrawals and collection are disabled until a safe dedicated adapter is integrated")
}
