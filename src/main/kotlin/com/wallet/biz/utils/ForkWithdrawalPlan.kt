package com.wallet.biz.utils

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import java.math.BigDecimal
import org.consenlabs.tokencore.wallet.transaction.BitcoinTransaction

/** Historical BCH/BSV fee/change arithmetic and exact input parsing; no enabled outbound route. */
internal object ForkWithdrawalPlan {
    const val SCALE = 8
    // Wallet-side minimum for a legacy P2PKH change output, not a chain-wide guarantee.
    private const val MINIMUM_CHANGE = 546L

    data class Plan(
        val inputs: List<BitcoinTransaction.UTXO>,
        val fee: Long,
        val change: Long
    )

    fun amount(value: BigDecimal?): Long = AmountUnits.signedLong(value, SCALE, "Withdrawal amount")
        .also { if (it <= 0) throw invalid("Withdrawal amount must be positive") }

    fun select(candidates: List<BitcoinTransaction.UTXO>, value: Long, rate: Long, sameAddress: Boolean): Plan {
        if (value <= 0 || rate <= 0) throw invalid("Withdrawal amount and fee rate must be positive")
        val selected = ArrayList<BitcoinTransaction.UTXO>()
        val coordinates = HashSet<Pair<String, Int>>()
        var total = 0L
        for (input in candidates) {
            if (input.amount <= 0 || input.vout < 0 ||
                input.txHash.isNullOrBlank() || !coordinates.add(input.txHash.lowercase() to input.vout)) {
                throw BizException(ErrorCode.API_NETWORK_BUSY.code, "The node returned an invalid or duplicate input")
            }
            total = try {
                Math.addExact(total, input.amount)
            } catch (_: ArithmeticException) {
                throw BizException(ErrorCode.API_NETWORK_BUSY.code, "The selected input total is not representable")
            }
            selected.add(input)
            if (total < value) continue
            val availableForFeeAndChange = total - value
            val feeOneOutput = fee(selected.size, 1, rate)
            if (availableForFeeAndChange == feeOneOutput) return Plan(selected, feeOneOutput, 0)
            if (sameAddress && availableForFeeAndChange > feeOneOutput)
                return Plan(selected, feeOneOutput, availableForFeeAndChange - feeOneOutput)
            val feeTwoOutputs = fee(selected.size, 2, rate)
            if (availableForFeeAndChange >= feeTwoOutputs &&
                availableForFeeAndChange - feeTwoOutputs >= MINIMUM_CHANGE)
                return Plan(selected, feeTwoOutputs, availableForFeeAndChange - feeTwoOutputs)
        }
        throw BizException(ErrorCode.INSUFFICIENT_BALANCE.code, "Insufficient spendable balance for the requested amount, fee, and change")
    }

    fun inputAmount(value: BigDecimal?): Long = try {
        AmountUnits.signedLong(value, SCALE, "Input amount")
            .also { if (it <= 0) throw invalid("Input amount must be positive") }
    } catch (_: BizException) {
        throw BizException(ErrorCode.API_NETWORK_BUSY.code, "The node returned an invalid input amount")
    }

    private fun fee(inputs: Int, outputs: Int, rate: Long): Long = try {
        Math.multiplyExact(10L + 148L * inputs + 34L * outputs, rate)
    } catch (_: ArithmeticException) {
        throw invalid("The requested fee is not representable")
    }

    private fun invalid(message: String) = BizException(ErrorCode.ERROR_PARAM.code, message)
}
