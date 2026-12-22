package com.wallet.test

import com.wallet.biz.config.WalletAddressPolicy
import com.wallet.biz.domain.exception.BizException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.consenlabs.tokencore.wallet.address.SolanaAddressCreator
import org.consenlabs.tokencore.wallet.address.SolanaKeyMaterial
import org.consenlabs.tokencore.wallet.chain.ChainCapabilities
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.transaction.SolanaAssociatedTokenAccount
import org.consenlabs.tokencore.wallet.transaction.SolanaTokenTransfer
import org.junit.jupiter.api.Test

/** Regression of the exact SDK consumer classpath, not a live wallet integration. */
class SolanaCoreCandidateTest {
    @Test
    fun `public example phrase derives the expected Solana SDK address without enabling wallet routes`() {
        // Public Solana Cookbook test phrase; never use as a funded wallet.
        val words = "neither lonely flavor argue grass remind eye tag avocado spot unusual intact"
        val path = SolanaKeyMaterial.accountPath(0)
        val fixture = SolanaKeyMaterial.deriveSeed(words, path)
        try {
            assertThat(SolanaAddressCreator().fromPrivateKey(fixture))
                .isEqualTo("5vftMkHL72JaJG6ExQfGAsT2uGVHpRR7oTNUPMs68Y2N")
        } finally {
            fixture.fill(0)
        }
        val level = ChainCapabilities.describe(ChainType.SOLANA).get(ChainCapabilities.Feature.RPC_BROADCAST)
        assertThat(level).isEqualTo(ChainCapabilities.Level.NOT_IMPLEMENTED)
        assertThatThrownBy { WalletAddressPolicy.requireLegacyChain(ChainType.SOLANA) }
            .isInstanceOf(BizException::class.java)
    }

    @Test
    fun `classic SPL and Token-2022 ATA are derived under their distinct explicit programs`() {
        // Synthetic addresses cross-checked by the published Rust SDK fixture in Tokencore RC12.
        val mint = "3WTypo2uYrwMHJ5yFFwUPX6T25n39PwNwke7pz22P4Ut"
        val owner = "3ogUn1GNXoASaRbxPNeVJnVv5rG4EPBtmQmX61jVorUe"
        val payer = "FAe4sisG95oZ42w7buUn5qEE4TAnfTTFPiguZUHmhiF"
        val classic = SolanaTokenTransfer.Program.TOKEN_PROGRAM
        val token2022 = SolanaTokenTransfer.Program.TOKEN_2022_NO_EXTRA_ACCOUNTS
        assertThat(SolanaAssociatedTokenAccount.deriveAddress(owner, mint, classic))
            .isEqualTo("9iCSX6hY2DDTAU4kx4fFMxTrK2xBuhY8hxE9sXgrgMCp")
        val address2022 = SolanaAssociatedTokenAccount.deriveAddress(payer, mint, token2022)
        assertThat(address2022).isEqualTo("FuXHzP35zXr4T9bv5w4vc3fGjZmV2gqSkJ8tSRfu2e5H")
        assertThat(address2022).isNotEqualTo(SolanaAssociatedTokenAccount.deriveAddress(payer, mint, classic))
    }
}
