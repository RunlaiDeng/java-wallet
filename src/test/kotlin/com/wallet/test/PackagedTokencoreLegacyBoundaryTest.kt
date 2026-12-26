package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.po.SignBitcoinPo
import com.wallet.biz.domain.po.SignEosPo
import com.wallet.hsm.controller.HsmController
import com.wallet.hsm.env.KeyStoreProperties
import com.wallet.hsm.xservice.impl.HsmXServiceImpl
import io.eblock.eos4j.api.vo.SignParam
import org.assertj.core.api.Assertions.assertThat
import org.bitcoinj.core.Address
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.ScriptBuilder
import org.consenlabs.tokencore.wallet.WalletManager
import org.consenlabs.tokencore.wallet.address.BitcoinAddressCreator
import org.consenlabs.tokencore.wallet.address.SegWitBitcoinAddressCreator
import org.consenlabs.tokencore.wallet.keystore.EOSKeystore
import org.consenlabs.tokencore.wallet.keystore.IMTKeystore
import org.consenlabs.tokencore.wallet.keystore.V3Keystore
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.model.Metadata
import org.consenlabs.tokencore.wallet.model.Network
import org.consenlabs.tokencore.wallet.model.TokenException
import org.consenlabs.tokencore.wallet.transaction.BitcoinTransaction
import org.consenlabs.tokencore.wallet.transaction.EOSKey
import org.consenlabs.tokencore.wallet.validators.WIFValidator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.Date
import java.util.HexFormat

/**
 * Compatibility of existing local-only HSM methods, with the published scalar
 * 1 fixture and fabricated outpoint/chain. No node, broadcast, real account,
 * asset, production storage or change to default-disabled HSM configuration.
 */
class PackagedTokencoreLegacyBoundaryTest {
    private val password = "public offline compatibility fixture; never fund"
    private val keyOneTestWif = "cMahea7zqjxrtgAbB7LSGbcQUr1uX1ojuat9jZodMN87JcbXMTcA"
    private val keyOneTestAddress = "mrCDrCybB6J1vRfbwM5hemdJz73FwDBC8r"
    private val maxScalarTestWif = "cWALDjUu1tszsCBMjBjL4mhYj2wHUWYDR8Q8aSjLKzjkW5eBtpzu"
    private val keyOneEosPublic = "EOS5p78kHbL33Rn3JWkTWRE2B9uz6gy4r1KbfAKLNQGE3ovMBS5bu"
    private val network = TestNet3Params.get()

    private fun <T> localHsm(store: IMTKeystore, use: (HsmController) -> T): T {
        // Inject only the local encrypted synthetic fixture; restore all global
        // wallet records afterwards, leaving storage/identity untouched.
        val before = WalletManager.getKeyMap().toMap()
        val props = WalletProperties()
        val keys = KeyStoreProperties().apply { enabled = true; password = this@PackagedTokencoreLegacyBoundaryTest.password }
        val service = HsmXServiceImpl().apply { walletProperties = props; keyStoreProperties = keys }
        val controller = HsmController().apply {
            walletProperties = props; keyStoreProperties = keys; hsmXService = service
        }
        try {
            WalletManager.clearKeystoreMap()
            WalletManager.getKeyMap()[store.id] = store
            return use(controller)
        } finally {
            WalletManager.clearKeystoreMap()
            WalletManager.getKeyMap().putAll(before)
        }
    }

    @Test
    fun `legacy UTXO and EOS address derivation preserve valid boundary scalars and reject invalid domain`() {
        val address = BitcoinAddressCreator(network)
        val nested = SegWitBitcoinAddressCreator(network)
        assertThat(BitcoinAddressCreator::class.java.protectionDomain.codeSource.location.path)
            .endsWith("/tokencore-3.0.0-rc.35.jar")
        assertThat(address.fromPrivateKey(byteArrayOf(1))).isEqualTo(keyOneTestAddress)
        assertThat(address.fromPrivateKey(keyOneTestWif)).isEqualTo(keyOneTestAddress)
        assertThat(nested.fromPrivateKey(keyOneTestWif)).isEqualTo("2NAUYAHhujozruyzpsFRP63mbrdaU5wnEpN")
        assertThat(WIFValidator(maxScalarTestWif, network, true).validate()).isEqualTo(maxScalarTestWif)
        assertThat(address.fromPrivateKey(maxScalarTestWif)).isEqualTo("mwNHVpaPLqQZJgrv8CpFhJ4GpvJGumskXi")
        assertThat(nested.fromPrivateKey(maxScalarTestWif)).isEqualTo("2Myt98rNFVTJpSWNycRz4Svoeez2kzgwFGP")
        assertThrows<TokenException> { WIFValidator(keyOneTestWif, MainNetParams.get(), true).validate() }
        assertThrows<IllegalArgumentException> { address.fromPrivateKey(byteArrayOf(0)) }
        val groupOrder = HexFormat.of().parseHex("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141")
        assertThrows<IllegalArgumentException> { address.fromPrivateKey(groupOrder) }
        assertThrows<IllegalArgumentException> { address.fromPrivateKey(ByteArray(33)) }
        assertThat(EOSKey.privateToPublicKey(ByteArray(32).apply { this[31] = 1 })).isEqualTo(keyOneEosPublic)
        assertThrows<IllegalArgumentException> { EOSKey.privateToPublicKey(groupOrder) }
    }

    @Test
    fun `existing bitcoin HSM entry matches independently verified synthetic boundary signature`() {
        val meta = Metadata(ChainType.BITCOIN, Network.TESTNET, "offline fixture", "").apply {
            source = Metadata.FROM_WIF
            segWit = Metadata.NONE
        }
        val store = V3Keystore.create(meta, password, keyOneTestWif)
        assertThat(store.address).isEqualTo(keyOneTestAddress)
        val lock = HexFormat.of().formatHex(ScriptBuilder.createOutputScript(Address.fromBase58(network, keyOneTestAddress)).program)
        val request = SignBitcoinPo().apply {
            chainId = "BTC"
            walletId = store.id
            toAddress = "mp5cELDJZ2pUNYrF1i5dCyT34j48UzaKRU"
            amount = BigDecimal("0.00004000")
            fee = BigDecimal("0.00000500")
            utxos = arrayListOf(BitcoinTransaction.UTXO("5a".repeat(32), 17, 22_000, keyOneTestAddress, lock, "0/0", 0xffffffffL))
        }
        val signed = localHsm(store) { controller ->
            val result = controller.signBitcoinTransaction(request)
            assertThat(result.code).isEqualTo(200)
            requireNotNull(result.data)
        }
        // Official RC28 fixture was independently decoded and its low-S
        // signature, outputs and txid verified with Libauth, using this
        // fabricated outpoint. These bytes have never been broadcast.
        assertThat(signed.txHash).isEqualTo("b715149229b840cebd7de0627230d332ec8ff57b69c40df5910a4a46823f51c8")
        assertThat(signed.signedTx).isEqualTo("01000000015a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a110000006a47304402202df85b7b72b78e27b6bd275b87487a633c711ebb4f482e3ef279886788320355022059846c747eebf023253f499739f79567e550f30270c6f87dc3a64ae1c83c825001210279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798ffffffff02a00f0000000000001976a9145dedfbf9ea599dd4e3ca6a80b333c472fd0b3f6988ac5c440000000000001976a914751e76e8199196d454941c45d1b3a323f1433bd688ac00000000")
    }

    @Test
    fun `existing EOS HSM entry matches independent SDK structured synthetic request`() {
        val mapper = JsonMapper()
        val expected = javaClass.getResourceAsStream("/tokencore-rc28-eos-hsm-vector.json")!!.use { mapper.readTree(it) }
        val raw = ByteArray(32).apply { this[31] = 1 }
        val permission = EOSKeystore.PermissionObject().apply {
            this.permission = "active"
            publicKey = keyOneEosPublic
        }
        val store = EOSKeystore.create(Metadata(ChainType.EOS, Network.TESTNET, "offline fixture", ""),
            password, expected["from"].asString(), listOf(EOSKey.fromPrivate(raw).toBase58()), listOf(permission))
        val request = SignEosPo().apply {
            walletId = store.id
            fromAddress = expected["from"].asString()
            toAddress = expected["to"].asString()
            amount = BigDecimal(expected["amount"].asString())
            signParam = SignParam().apply {
                chainId = expected["chainId"].asString()
                headBlockTime = Date(expected["headMillis"].asLong())
                exp = expected["expirySeconds"].asLong()
                lastIrreversibleBlockNum = expected["lastBlock"].asLong()
                refBlockPrefix = expected["refPrefix"].asLong()
            }
        }
        localHsm(store) { controller ->
            val result = controller.signEosTransaction(request)
            assertThat(result.code).isEqualTo(200)
            val signed = requireNotNull(result.data)
            assertThat(signed.txHash).isEmpty()
            // Actual signed JSON includes the canonical low-16 TAPOS reference;
            // the independent WharfKit fixture verifies the fabricated-chain signature.
            assertThat(mapper.readTree(signed.signedTx)).isEqualTo(expected["request"])
            request.amount = BigDecimal("-1.2300")
            assertThrows<IllegalArgumentException> { controller.signEosTransaction(request) }
        }
    }
}
