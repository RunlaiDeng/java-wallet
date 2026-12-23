package com.wallet.biz.utils

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import java.math.BigDecimal
import java.math.BigInteger

/** Legacy API prices are whole gwei; compare in native wei or token atomic units. */
internal object EvmWithdrawalBudget {
    private val weiPerGwei = BigInteger.TEN.pow(9)

    fun maximumFeeWei(gasPriceGwei: Int, gasLimit: Long): BigInteger {
        if (gasPriceGwei <= 0 || gasLimit <= 0) throw invalid("Gas price and limit must be positive")
        return BigInteger.valueOf(gasLimit)
            .multiply(BigInteger.valueOf(gasPriceGwei.toLong()))
            .multiply(weiPerGwei)
    }

    fun requireNative(
        amount: BigDecimal?, nativeBalanceWei: BigInteger, gasPriceGwei: Int, gasLimit: Long
    ) {
        val principalWei = positiveUnits(amount, 18)
        val feeWei = maximumFeeWei(gasPriceGwei, gasLimit)
        requireBalance(nativeBalanceWei, principalWei.add(feeWei), "Insufficient native balance for amount and maximum fee")
    }

    fun requireToken(
        amount: BigDecimal?, tokenDecimals: Int, tokenBalance: BigInteger,
        nativeBalanceWei: BigInteger, gasPriceGwei: Int, gasLimit: Long
    ): BigInteger {
        val amountUnits = tokenUnits(amount, tokenDecimals)
        requireTokenBalances(amountUnits, tokenBalance, nativeBalanceWei, gasPriceGwei, gasLimit)
        return amountUnits
    }

    internal fun tokenUnits(amount: BigDecimal?, decimals: Int): BigInteger = positiveUnits(amount, decimals)

    internal fun requireTokenBalances(
        amountUnits: BigInteger, tokenBalance: BigInteger, nativeBalanceWei: BigInteger, gasPriceGwei: Int, gasLimit: Long
    ) {
        if (amountUnits.signum() <= 0 || amountUnits.bitLength() > 256) throw invalid("Token amount is invalid")
        val feeWei = maximumFeeWei(gasPriceGwei, gasLimit)
        requireBalance(tokenBalance, amountUnits, "Insufficient token balance")
        requireBalance(nativeBalanceWei, feeWei, "Insufficient native balance for maximum fee")
    }

    private fun positiveUnits(amount: BigDecimal?, decimals: Int): BigInteger {
        if (decimals !in 0..255 || amount == null || amount.signum() <= 0) {
            throw invalid("Withdrawal amount and denomination must be valid")
        }
        return AmountUnits.uint256(amount, decimals, "amount")
    }

    private fun requireBalance(available: BigInteger, required: BigInteger, insufficient: String) {
        if (available.signum() < 0 || available.bitLength() > 256) throw invalid("Invalid node balance")
        if (available < required) throw BizException(ErrorCode.INSUFFICIENT_BALANCE.code, insufficient)
    }

    private fun invalid(message: String) = BizException(ErrorCode.ERROR_PARAM.code, message)
}
