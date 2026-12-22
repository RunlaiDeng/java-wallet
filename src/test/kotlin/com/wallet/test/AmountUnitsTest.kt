package com.wallet.test

import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.utils.AmountUnits
import com.wallet.biz.rpc.RpcClient
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger

class AmountUnitsTest {
    @Test
    fun `bitcoin fee units convert from coin per kilovbyte and round up`() {
        assertThat(RpcClient.feeRateToSatPerVByte(BigDecimal("0.000102"), BigDecimal.ONE)).isEqualTo(11L)
        assertThatThrownBy { RpcClient.feeRateToSatPerVByte(BigDecimal.ZERO, BigDecimal.ONE) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `one satoshi and one wei remain exact`() {
        assertThat(AmountUnits.signedLong(BigDecimal("0.00000001"), 8, "amount")).isEqualTo(1L)
        assertThat(AmountUnits.uint256(BigDecimal("0.000000000000000001"), 18, "amount")).isEqualTo(BigInteger.ONE)
    }

    @Test
    fun `trailing zeros and zero are accepted`() {
        assertThat(AmountUnits.signedLong(BigDecimal("1.0000000100"), 8, "amount")).isEqualTo(100000001L)
        assertThat(AmountUnits.uint256(BigDecimal("0E-1000000"), 18, "amount")).isEqualTo(BigInteger.ZERO)
    }

    @Test
    fun `reject negative fractional or missing units`() {
        for (value in listOf(null, BigDecimal("-0.00000001"), BigDecimal("0.000000015"))) {
            assertThatThrownBy { AmountUnits.signedLong(value, 8, "amount") }.isInstanceOf(BizException::class.java)
        }
    }

    @Test
    fun `signed long and uint256 bounds fail instead of wrapping`() {
        assertThat(AmountUnits.signedLong(BigDecimal("92233720368.54775807"), 8, "amount")).isEqualTo(Long.MAX_VALUE)
        assertThatThrownBy { AmountUnits.signedLong(BigDecimal("92233720368.54775808"), 8, "amount") }
            .isInstanceOf(BizException::class.java)
        val maxUint = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE)
        assertThat(AmountUnits.uint256(BigDecimal(maxUint), 0, "amount")).isEqualTo(maxUint)
        assertThatThrownBy { AmountUnits.uint256(BigDecimal(maxUint.add(BigInteger.ONE)), 0, "amount") }
            .isInstanceOf(BizException::class.java)
        assertThatThrownBy { AmountUnits.uint256(BigDecimal("1E+1000000"), 18, "amount") }
            .isInstanceOf(BizException::class.java)
    }
}
