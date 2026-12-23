package com.wallet.test

import com.wallet.api.controller.BlockChainController
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.CalculationFeePo
import com.wallet.biz.xservice.impl.BlockChainXServiceImpl
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Calls the actual v1 quote controller and implementation; EVM quotes need no RPC or keys. */
class EvmFeeQuoteEntryTest {
    private val service = BlockChainXServiceImpl()
    private val api = BlockChainController().apply { blockChainXService = service }

    @Test
    fun `ordinary quote preserves wei output and a deliberately zero gas price remains representable`() {
        val ordinary = api.calculationFee(20, 21_000, null, ChainType.ETHEREUM).data
        assertThat(ordinary).isEqualByComparingTo("420000000000000")
        val zeroPrice = api.calculationFee(0, 21_000, null, ChainType.ETHEREUM).data
        assertThat(zeroPrice).isEqualByComparingTo("0")
    }

    @Test
    fun `full request types do not overflow into a negative or truncated wei quote`() {
        val quote = api.calculationFee(20, Long.MAX_VALUE, null, ChainType.ETHEREUM).data
        assertThat(quote).isEqualByComparingTo("184467440737095516140000000000")
    }

    @Test
    fun `missing negative or zero gas limits and missing or negative prices are parameter errors`() {
        val badValues = listOf(
            1 to null, -1 to 21_000L, 1 to -21_000L, 1 to 0L
        )
        for ((gas, gasLimit) in badValues) {
            val response = assertThrows<BizException> {
                api.calculationFee(gas, gasLimit, null, ChainType.ETHEREUM)
            }
            assertThat(response.code).isEqualTo(ErrorCode.ERROR_PARAM.code)
        }
        // HTTP binds gas as required; the service also rejects incomplete internal requests.
        val internal = assertThrows<BizException> {
            service.calculationFee(CalculationFeePo().apply {
                chain = ChainType.ETHEREUM
                gasLimit = 21_000
            })
        }
        assertThat(internal.code).isEqualTo(ErrorCode.ERROR_PARAM.code)
    }
}
