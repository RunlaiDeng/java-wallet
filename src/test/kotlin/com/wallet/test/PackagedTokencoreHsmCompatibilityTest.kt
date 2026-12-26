package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SignEthereumPo
import com.wallet.biz.outbound.EvmSignedEnvelope
import com.wallet.hsm.env.KeyStoreProperties
import com.wallet.hsm.xservice.impl.HsmXServiceImpl
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Path
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.Identity
import org.consenlabs.tokencore.wallet.WalletManager
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.model.Metadata
import org.consenlabs.tokencore.wallet.model.Network
import org.consenlabs.tokencore.wallet.transaction.EthereumTransaction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class PackagedTokencoreHsmCompatibilityTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `packaged local signer preserves EIP155 envelopes and rejects a non EVM wallet`() {
        val previousIdentity = Identity.currentIdentity
        val previousStorage = WalletManager.storage
        val previousWallets = WalletManager.getKeyMap().toMap()
        val password = "public compatibility fixture; never use for assets"
        val mnemonic = (List(11) { "abandon" } + "about").joinToString(" ")
        try {
            Identity.currentIdentity = null
            WalletManager.storage = { directory.toFile() }
            WalletManager.clearKeystoreMap()
            val identity = Identity.recoverIdentity(mnemonic, "offline", password, "", Network.TESTNET, Metadata.P2WPKH)
            val eth = identity.wallets.single { it.metadata.chainType == ChainType.ETHEREUM }
            val btc = identity.wallets.single { it.metadata.chainType == ChainType.BITCOIN }
            val sender = "0x9858effd232b4033e47d90003d41ec34ecaeda94"
            val recipient = "0x0000000000000000000000000000000000000021"
            val nonceValue = BigInteger("9007199254740993")
            assertThat(eth.address.removePrefix("0x").lowercase()).isEqualTo(sender.removePrefix("0x"))
            assertThat(EthereumTransaction::class.java.protectionDomain.codeSource.location.path)
                .endsWith("/tokencore-3.0.0-rc.32.jar")
            fun request(chain: String, wallet: String = eth.id) = SignEthereumPo().apply {
                chainId = chain
                walletId = wallet
                toAddress = recipient
                amount = BigDecimal("0.000000000000000012")
                gasPrice = BigDecimal("3")
                gasLimit = 21_000L
                nonce = nonceValue
                data = "0x"
            }
            val signer = HsmXServiceImpl().apply {
                walletProperties = WalletProperties()
                keyStoreProperties = KeyStoreProperties().apply { enabled = true; this.password = password }
            }
            val hashes = listOf("1", "50", "11155111").map { id ->
                signer.walletProperties.tokencore.ethereumChainId = id
                val signed = signer.signEthereumTransaction(request(id))
                EvmSignedEnvelope.validate(signed.signedTx, signed.txHash,
                    EvmSignedEnvelope.Fields(id.toBigInteger(), nonceValue, sender, recipient, 12.toBigInteger(),
                        BigInteger("3000000000"), 21_000.toBigInteger(), "0x")).hash
            }
            assertThat(hashes).doesNotHaveDuplicates()
            assertThrows<BizException> { signer.signEthereumTransaction(request("1")) }
            assertThrows<IllegalArgumentException> { signer.signEthereumTransaction(request("11155111", btc.id)) }
        } finally {
            WalletManager.clearKeystoreMap()
            WalletManager.getKeyMap().putAll(previousWallets)
            WalletManager.storage = previousStorage
            Identity.currentIdentity = previousIdentity
        }
    }
}
