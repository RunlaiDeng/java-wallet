package com.wallet.biz.utils

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import java.math.BigDecimal
import java.math.BigInteger

/** Convert decimal display units to exact integer units; never silently round. */
internal object AmountUnits {
    fun signedLong(value: BigDecimal?, decimals: Int, field: String): Long = try {
        exact(value, decimals, field).longValueExact()
    } catch (_: ArithmeticException) {
        throw invalid(field)
    }

    fun uint256(value: BigDecimal?, decimals: Int, field: String): BigInteger =
        exact(value, decimals, field).also { if (it.bitLength() > 256) throw invalid(field) }

    private fun exact(value: BigDecimal?, decimals: Int, field: String): BigInteger {
        if (value == null || value.signum() < 0) throw invalid(field)
        if (value.signum() == 0) return BigInteger.ZERO
        // Bound construction before rescaling an exponent supplied by an API client.
        val integerDigits = value.precision().toLong() - value.scale().toLong() + decimals
        if (integerDigits !in 1..78) throw invalid(field)
        return try {
            value.scaleByPowerOfTen(decimals).toBigIntegerExact()
        } catch (_: ArithmeticException) {
            throw invalid(field)
        }
    }

    private fun invalid(field: String) =
        BizException(ErrorCode.ERROR_PARAM.code, "$field must be non-negative and exactly representable")
}
