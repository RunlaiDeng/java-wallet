package com.wallet.test

import com.github.kiulian.converter.AddressConverter
import com.wallet.biz.config.WalletAddressPolicy
import com.wallet.biz.domain.exception.BizException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test

class CompatibilitySafetyTest {
    @Test
    fun `vendored converter preserves published CashAddr mapping in both directions`() {
        val legacy = "1BpEi6DfDAUFd7GtittLSdBeYJvcoaVggu"
        val cash = "bitcoincash:qpm2qsznhks23z7629mms6s4cwef74vcwvy22gdx6a"
        assertThat(AddressConverter.toCashAddress(legacy)).isEqualTo(cash)
        assertThat(AddressConverter.toLegacyAddress(cash)).isEqualTo(legacy)
    }

    @Test
    fun `larger core capability matrix does not enable new wallet routes`() {
        WalletAddressPolicy.requireLegacyChain(ChainType.BITCOINCASH)
        WalletAddressPolicy.requireLegacyChain(ChainType.FILECOIN)
        listOf("SOLANA", "SUI", "CARDANO", "TON", null).forEach {
            assertThatThrownBy { WalletAddressPolicy.requireLegacyChain(it) }.isInstanceOf(BizException::class.java)
        }
        assertThatThrownBy { WalletAddressPolicy.requireBatch(101) }.isInstanceOf(BizException::class.java)
    }
}
