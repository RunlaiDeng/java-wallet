package com.wallet.test

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.utils.EvmWithdrawalBudget
import java.math.BigDecimal
import java.math.BigInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class EvmWithdrawalBudgetTest {
    private val oneWei = BigDecimal("0.000000000000000001")
    private val nativeFee = BigInteger("21000000000000")
    private val validRecipient = "0x0000000000000000000000000000000000000001"

    @Test
    fun `maximum gas fee expands before multiplying rather than overflowing a long`() {
        val fee = EvmWithdrawalBudget.maximumFeeWei(Int.MAX_VALUE, Long.MAX_VALUE)
        val expected = BigInteger("2147483647").multiply(BigInteger("9223372036854775807"))
            .multiply(BigInteger("1000000000"))
        assertThat(fee).isEqualTo(expected)
        assertThat(fee.bitLength()).isGreaterThan(63)
        assertThat(EvmWithdrawalBudget.maximumFeeWei(1, 21000L)).isEqualTo(nativeFee)
        listOf(0 to 21000L, -1 to 21000L, 1 to 0L, 1 to -1L).forEach { (price, limit) ->
            assertThat(assertThrows<BizException> { EvmWithdrawalBudget.maximumFeeWei(price, limit) }.code)
                .isEqualTo(ErrorCode.ERROR_PARAM.code)
        }
    }

    @Test
    fun `native transfer must have its principal and all maximum gas before signing`() {
        EvmWithdrawalBudget.requireNative(oneWei, nativeFee.add(BigInteger.ONE), 1, 21000L)
        assertThat(assertThrows<BizException> {
            EvmWithdrawalBudget.requireNative(oneWei, nativeFee, 1, 21000L)
        }.code).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE.code)
    }

    @Test
    fun `token transfer validates native fee and token principal independently`() {
        val amount = BigDecimal("1.234567")
        val units = BigInteger("1234567")
        assertThat(EvmWithdrawalBudget.requireToken(amount, 6, units, nativeFee, 1, 21000L)).isEqualTo(units)
        for ((tokens, native) in listOf(units.subtract(BigInteger.ONE) to nativeFee, units to nativeFee.subtract(BigInteger.ONE))) {
            assertThat(assertThrows<BizException> {
                EvmWithdrawalBudget.requireToken(amount, 6, tokens, native, 1, 21000L)
            }.code).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE.code)
        }
        val payload = ETHUtils().createContractTransferData(units, validRecipient)
        assertThat(payload).startsWith("0xa9059cbb").endsWith(units.toString(16).padStart(64, '0'))
    }

    @Test
    fun `fractional smallest unit fails rather than truncating the signed payload`() {
        val available = BigInteger("999999999999999999")
        for (amount in listOf(null, BigDecimal.ZERO, BigDecimal("-0.001"), BigDecimal("1.23456789"))) {
            assertThat(assertThrows<BizException> {
                EvmWithdrawalBudget.requireToken(amount, 6, available, available, 1, 21000L)
            }.code).isEqualTo(ErrorCode.ERROR_PARAM.code)
        }
        assertThrows<BizException> { EvmWithdrawalBudget.requireNative(BigDecimal("1E-19"), nativeFee, 1, 21000L) }
        assertThrows<BizException> { ETHUtils().createContractTransferData(BigDecimal("1.23456789"), validRecipient, 6) }
    }

    @Test
    fun `malformed node ABI words cannot become zero decimals or a spendable amount`() {
        val utils = ETHUtils()
        assertThat(utils.decodeWithdrawalWord("0x" + "0".repeat(64))).isEqualTo(BigInteger.ZERO)
        assertThat(utils.decodeWithdrawalWord("0x" + "f".repeat(64))).isEqualTo(BigInteger.TWO.pow(256).subtract(BigInteger.ONE))
        for (word in listOf(null, "", "0x", "0x00", "0x" + "f".repeat(65), "0x" + "x".repeat(64))) {
            assertThat(assertThrows<BizException> { utils.decodeWithdrawalWord(word) }.code)
                .isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
        }
    }
}
