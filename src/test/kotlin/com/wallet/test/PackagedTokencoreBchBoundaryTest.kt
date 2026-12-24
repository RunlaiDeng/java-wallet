package com.wallet.test

import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.Wallet
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.model.Metadata
import org.consenlabs.tokencore.wallet.transaction.BitcoinTransaction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A refusal-only package smoke: no real or synthetic key material is created or accessed. */
class PackagedTokencoreBchBoundaryTest {
    @Test
    fun `pinned RC28 refuses BCH wallet and chain aliases before secret access or input mutation`() {
        assertThat(BitcoinTransaction::class.java.protectionDomain.codeSource.location.path)
            .endsWith("/tokencore-3.0.0-rc.28.jar")
        val metadata = Metadata().apply { chainType = ChainType.BITCOINCASH }
        val inaccessible = object : Wallet(null) {
            override fun getMetadata() = metadata
            override fun decryptMainKey(password: String): ByteArray = error("Must not touch a key")
            override fun exportPrivateKey(password: String): String = error("Must not touch a key")
        }
        val inputs = arrayListOf<BitcoinTransaction.UTXO>()
        val legacy = BitcoinTransaction("not-a-recipient", 0, 3000, 1000, inputs)
        val actions: List<() -> Any?> = listOf(
            { legacy.signTransaction("BTC", "not-a-password", inaccessible) },
            { legacy.signUsdtTransaction("BTC", "not-a-password", inaccessible) },
            { legacy.signUsdtCollectTransaction("BTC", "not-a-password", inaccessible, inaccessible, listOf(BitcoinTransaction.UTXO())) },
            { legacy.signUsdtSegWitTransaction("BTC", "not-a-password", inaccessible) },
            { legacy.signSegWitTransaction("BTC", "not-a-password", inaccessible) },
            { legacy.signMultiTransaction("BTC", "not-a-password", listOf(inaccessible)) },
            { legacy.signTransaction("BCH", "not-a-password", null) },
            { legacy.signTransaction("bitcoincash", "not-a-password", null) }
        )
        actions.forEach { refuse ->
            val failure = assertThrows<IllegalArgumentException> { refuse() }
            assertThat(failure.message).contains("Use BitcoinCashPayment for native BCH")
            assertThat(inputs).isEmpty()
        }
    }
}
