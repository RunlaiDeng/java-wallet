package com.wallet.test

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.utils.ForkWithdrawalPlan
import java.math.BigDecimal
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.transaction.BitcoinTransaction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Historical fee/change arithmetic preserved without the withdrawn signing or RPC path. */
class ForkWithdrawalChangeTest {
    @Test
    fun `selected inputs keep exact change and calculate a two-output fee`() {
        val plan=plan(123000,2000000)
        assertThat(plan.inputs).hasSize(1)
        assertThat(plan.fee).isEqualTo(904L)
        assertThat(plan.change).isEqualTo(22096L)
    }

    @Test
    fun `exact funding or returning to source needs one output`() {
        val exact=plan(100768)
        assertThat(exact.inputs).hasSize(1)
        assertThat(exact.fee).isEqualTo(768L)
        assertThat(exact.change).isZero()
        val self=plan(123000,same=true)
        assertThat(self.fee).isEqualTo(768L)
        assertThat(self.change+100000).isEqualTo(122232L)
    }

    @Test
    fun `missing fee coverage or tiny change cannot become an accidental fee`() {
        assertCode(ErrorCode.INSUFFICIENT_BALANCE){plan(100000)}
        assertCode(ErrorCode.INSUFFICIENT_BALANCE){plan(101100)}
        val more=plan(101100,10000)
        assertThat(more.inputs).hasSize(2)
        assertThat(more.fee).isEqualTo(1496L)
        assertThat(more.change).isEqualTo(9604L)
    }

    @Test
    fun `fractional or out of range values and invalid rates are rejected`() {
        assertCode(ErrorCode.ERROR_PARAM){ForkWithdrawalPlan.amount(BigDecimal("0.001000001"))}
        assertCode(ErrorCode.ERROR_PARAM){ForkWithdrawalPlan.amount(BigDecimal("92233720368.54775808"))}
        assertCode(ErrorCode.ERROR_PARAM){plan(200000,rate=0)}
        assertCode(ErrorCode.API_NETWORK_BUSY){ForkWithdrawalPlan.inputAmount(BigDecimal("0.002000001"))}
    }

    private fun plan(vararg amounts:Long,same:Boolean=false,rate:Long=4):ForkWithdrawalPlan.Plan {
        val inputs=amounts.mapIndexed { index,amount ->
            BitcoinTransaction.UTXO((index+1).toString(16).padStart(64,'0'),index,amount,
                "synthetic-source","76a914"+"01".repeat(20)+"88ac","0/0")
        }
        return ForkWithdrawalPlan.select(inputs,100000,rate,same)
    }
    private fun assertCode(expected:ErrorCode,action:()->Any?) {
        assertThat(assertThrows<BizException>{action()}.code).isEqualTo(expected.code)
    }
}
