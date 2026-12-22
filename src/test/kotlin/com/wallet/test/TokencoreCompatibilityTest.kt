package com.wallet.test

import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.foundation.utils.MnemonicUtil
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.transaction.TxSignResult
import org.junit.jupiter.api.Test

/** Exercise the same package and types the application links, without importing or creating keys. */
class TokencoreCompatibilityTest {
    @Test
    fun `adapter validates the established bitcoin ethereum and tron chain IDs`() {
        listOf(ChainType.BITCOIN, ChainType.ETHEREUM, ChainType.TRON).forEach(ChainType::validate)
    }

    @Test
    fun `public mnemonic checksum vector matches the consumed library`() {
        // BIP39 all-zero entropy vector, not a secret or a wallet used by this service.
        val words = MnemonicUtil.toMnemonicCodes(ByteArray(16))
        assertThat(words).hasSize(12)
        assertThat(words.take(11)).allMatch { it == "abandon" }
        assertThat(words.last()).isEqualTo("about")
        MnemonicUtil.validateMnemonics(words)
    }

    @Test
    fun `external signer response can be adapted with published result type`() {
        val value = TxSignResult().apply {
            signedTx = "synthetic-body"
            txHash = "synthetic-hash"
            wtxID = "witness-id"
        }
        assertThat(value.signedTx).isEqualTo("synthetic-body")
        assertThat(value.txHash).isEqualTo("synthetic-hash")
        assertThat(value.wtxID).isEqualTo("witness-id")
    }
}
