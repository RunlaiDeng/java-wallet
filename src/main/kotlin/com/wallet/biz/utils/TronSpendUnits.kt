package com.wallet.biz.utils

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import java.math.BigDecimal

/** Exact display-to-wire boundaries for the remaining legacy TRON spend paths. */
internal object TronSpendUnits {
    const val SUN_DECIMALS = 6
    private const val MAX_CONTRACT_FEE_SUN = 15_000_000_000L

    fun native(value: BigDecimal?): Long = positive(AmountUnits.signedLong(value, SUN_DECIMALS, "TRX amount"))

    fun token(value: BigDecimal?, decimals: Int): Long {
        if (decimals !in 0..255) throw invalid("TRC-20 decimals are invalid")
        // The legacy transaction adapter accepts Long, not full uint256.
        return positive(AmountUnits.signedLong(value, decimals, "TRC-20 amount"))
    }

    fun contractFeeLimit(fee: Long?): Long {
        if (fee == null || fee !in 1..MAX_CONTRACT_FEE_SUN)
            throw invalid("TRC-20 fee limit must be between 1 and 15000000000 sun")
        return fee
    }

    fun queueFeeTarget(fee: Long?): Int {
        val checked = contractFeeLimit(fee)
        if (checked > Int.MAX_VALUE) throw invalid("TRON funding target exceeds the legacy queue column")
        return checked.toInt()
    }

    private fun positive(value: Long): Long {
        if (value <= 0) throw invalid("TRON transfer must have a positive base-unit amount")
        return value
    }

    private fun invalid(message: String) = BizException(ErrorCode.ERROR_PARAM.code, message)
}
