package com.wallet.test

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.wallet.biz.config.WalletProperties
import com.wallet.hsm.config.globalhandler.GlobalHandler
import com.wallet.biz.domain.dict.KeyType
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.ImportWalletPo
import com.wallet.biz.domain.po.SignEthereumPo
import com.wallet.biz.outbound.EvmSignedEnvelope
import com.wallet.hsm.config.ScanKeyStoreConfig
import com.wallet.hsm.controller.HsmController
import com.wallet.hsm.env.KeyStoreProperties
import com.wallet.hsm.xservice.impl.HsmXServiceImpl
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.Identity
import org.consenlabs.tokencore.wallet.WalletManager
import org.consenlabs.tokencore.wallet.keystore.HDMnemonicKeystore
import org.consenlabs.tokencore.wallet.keystore.IMTKeystore
import org.consenlabs.tokencore.wallet.keystore.V3Keystore
import org.consenlabs.tokencore.wallet.keystore.V3MnemonicKeystore
import org.consenlabs.tokencore.wallet.model.BIP44Util
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.model.Metadata
import org.consenlabs.tokencore.wallet.model.Network
import org.consenlabs.tokencore.wallet.model.TokenException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Real local HSM controller and keystore files, isolated from application
 * storage. Public fixture words/scalars only, no network or broadcast.
 */
class HsmRestoredKeystoreCompatibilityTest {
    @TempDir lateinit var directory: Path
    private val oldPassword = "public compatibility fixture only"
    private val newPassword = "public rotated compatibility fixture only"
    private val words = List(11) { "abandon" } + "about"
    private val phrase = words.joinToString(" ")
    private val fixtureRaw = "0".repeat(63) + "7"
    private val mapper = ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL)
    private val walletDir: Path get() = directory.resolve("wallets")

    private fun raw(): V3Keystore = V3Keystore.create(
        Metadata(ChainType.ETHEREUM, Network.MAINNET, "synthetic restored raw", "").apply { source = Metadata.FROM_PRIVATE },
        oldPassword, fixtureRaw)

    private fun duplicateMnemonic(): V3MnemonicKeystore =
        V3MnemonicKeystore.create(Metadata(ChainType.ETHEREUM, Network.MAINNET, "synthetic restored mnemonic", "").apply {
            source = Metadata.FROM_MNEMONIC
        }, oldPassword, words, BIP44Util.ETHEREUM_PATH)

    private fun store(record: IMTKeystore) {
        mapper.writeValue(walletDir.resolve(record.id + ".json").toFile(), record)
    }

    private fun snapshot() = Files.list(walletDir).use { stream ->
        stream.filter { Files.isRegularFile(it) }.iterator().asSequence().associate {
            it.fileName.toString() to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(it)))
        }
    }

    private fun controller(password: String): HsmController {
        val props = WalletProperties().apply { tokencore.ethereumChainId = "11155111" }
        val keys = KeyStoreProperties().apply {
            enabled = true
            dir = directory.toString()
            this.password = password
        }
        val service = HsmXServiceImpl().apply {
            walletProperties = props
            keyStoreProperties = keys
        }
        return HsmController().apply {
            walletProperties = props
            keyStoreProperties = keys
            hsmXService = service
        }
    }

    private fun restart(password: String = oldPassword) {
        Identity.currentIdentity = null
        WalletManager.clearKeystoreMap()
        val config = ScanKeyStoreConfig().apply {
            keyStoreProperties = KeyStoreProperties().apply {
                enabled = true
                dir = directory.toString()
                this.password = password
            }
        }
        config.init()
    }

    private fun prepared(run: (String) -> Unit) {
        val priorIdentity = Identity.currentIdentity
        val priorStorage = WalletManager.storage
        val priorWallets = WalletManager.getKeyMap().toMap()
        try {
            Identity.currentIdentity = null
            WalletManager.storage = { directory.toFile() }
            WalletManager.clearKeystoreMap()
            val identity = Identity.recoverIdentity(phrase, "public offline fixture", oldPassword, "", Network.TESTNET, Metadata.P2WPKH)
            val eth = identity.wallets.single { it.metadata.chainType == ChainType.ETHEREUM }
            run(eth.id)
        } finally {
            WalletManager.clearKeystoreMap()
            WalletManager.getKeyMap().putAll(priorWallets)
            WalletManager.storage = priorStorage
            Identity.currentIdentity = priorIdentity
        }
    }

    private fun importRequest(key: String, type: Int, chainType: String = ChainType.ETHEREUM) = ImportWalletPo().apply {
        chain = chainType
        this.key = key
        this.type = type
    }

    @Test
    fun `restored duplicate records retain both ids but cannot resolve an ambiguous address`() = prepared { uniqueId ->
        val a = raw()
        val b = raw()
        assertThat(a.id).isNotEqualTo(b.id)
        assertThat(a.address).isEqualTo(b.address)
        store(a); store(b)
        val files = snapshot()
        restart()
        val hsm = controller(oldPassword)
        val loaded = requireNotNull(hsm.getAllWallets().data)
        assertThat(loaded.filter { it.address == a.address }.map { it.walletCode })
            .containsExactlyInAnyOrder(a.id, b.id)
        assertThat(hsm.checkWallet(a.id).data).isTrue()
        assertThat(hsm.checkWallet(b.id).data).isTrue()
        val unique = WalletManager.mustFindWalletById(uniqueId)
        assertThat(hsm.getWalletByAddress(ChainType.ETHEREUM, unique.address).data).isEqualTo(uniqueId)
        val ambiguous = assertThrows<BizException> { hsm.getWalletByAddress(ChainType.ETHEREUM, a.address) }
        assertThat(ambiguous.message).contains("Multiple wallet records")
        val mvc = MockMvcBuilders.standaloneSetup(hsm).setControllerAdvice(GlobalHandler()).build()
        val response = mvc.perform(get("/hsm/get_wallet_by_address").param("type", ChainType.ETHEREUM)
            .param("address", a.address)).andReturn().response
        assertThat(response.status).isEqualTo(200) // existing legacy response envelope
        assertThat(response.contentAsString).contains("\"code\":501", "Multiple wallet records")
            .doesNotContain(a.id, b.id)
        assertThrows<BizException> { hsm.getWalletByAddress(ChainType.ETHEREUM, "0x" + "00".repeat(20)) }
        assertThat(snapshot()).isEqualTo(files)
    }

    @Test
    fun `restored same address blocks private overwrite while unrelated import remains valid`() = prepared { uniqueId ->
        val a = raw()
        val b = raw()
        store(a); store(b)
        val hdBackup = duplicateMnemonic()
        assertThat(hdBackup.address).isEqualTo(WalletManager.mustFindWalletById(uniqueId).address)
        store(hdBackup)
        restart()
        val hsm = controller(oldPassword)
        val files = snapshot()
        val failure = runCatching { hsm.importWallet(importRequest(fixtureRaw, KeyType.PRIVATE)) }.exceptionOrNull()
        assertThat(snapshot() == files).describedAs("ambiguous private import must leave every original file unchanged").isTrue()
        assertThat(failure).isInstanceOf(BizException::class.java)
        val unrelated = "0".repeat(63) + "8"
        val imported = requireNotNull(hsm.importWallet(importRequest(unrelated, KeyType.PRIVATE)).data)
        assertThat(hsm.getWalletByAddress(ChainType.ETHEREUM, imported.address!!).data).isEqualTo(imported.walletCode)
        val reimported = requireNotNull(hsm.importWallet(importRequest(unrelated, KeyType.PRIVATE)).data)
        assertThat(reimported.walletCode).isEqualTo(imported.walletCode)
        restart()
        assertThat(hsm.checkWallet(imported.walletCode!!).data).isTrue()
        // Neither original backup changed during the unrelated valid import.
        assertThat(snapshot()[a.id + ".json"]).isEqualTo(files[a.id + ".json"])
        assertThat(snapshot()[b.id + ".json"]).isEqualTo(files[b.id + ".json"])
        assertThat(snapshot()[hdBackup.id + ".json"]).isEqualTo(files[hdBackup.id + ".json"])
    }

    @Test
    fun `restored same address blocks mnemonic overwrite of selected historical files`() = prepared { uniqueId ->
        val duplicate = duplicateMnemonic()
        assertThat(duplicate.address).isEqualTo(WalletManager.mustFindWalletById(uniqueId).address)
        store(duplicate)
        restart()
        val hsm = controller(oldPassword)
        val files = snapshot()
        val failure = runCatching { hsm.importWallet(importRequest(phrase, KeyType.MNEMONIC)) }.exceptionOrNull()
        assertThat(snapshot() == files).describedAs("ambiguous mnemonic import must leave every original file unchanged").isTrue()
        assertThat(failure).isInstanceOf(BizException::class.java)
        assertThat(hsm.checkWallet(uniqueId).data).isTrue()
        assertThat(hsm.checkWallet(duplicate.id).data).isTrue()
    }

    @Test
    fun `existing BTC WIF and HD import paths reject only ambiguous restored targets`() = prepared {
        val wif = "KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU76rnZwVdz" // public scalar 7 fixture
        fun rawBtc() = V3Keystore.create(Metadata(ChainType.BITCOIN, Network.MAINNET, "synthetic BTC raw", "").apply {
            source = Metadata.FROM_WIF
        }, oldPassword, wif)
        fun hdBtc() = HDMnemonicKeystore.create(Metadata(ChainType.BITCOIN, Network.MAINNET, "synthetic BTC HD", "").apply {
            source = Metadata.FROM_MNEMONIC
        }, oldPassword, words, BIP44Util.BITCOIN_MAINNET_PATH)
        val a = rawBtc(); val b = rawBtc(); val c = hdBtc(); val d = hdBtc()
        assertThat(a.address).isEqualTo(b.address)
        assertThat(c.address).isEqualTo(d.address).isNotEqualTo(a.address)
        listOf(a, b, c, d).forEach(::store)
        restart()
        val files = snapshot()
        val hsm = controller(oldPassword)
        assertThrows<BizException> { hsm.importWallet(importRequest(wif, KeyType.PRIVATE, ChainType.BITCOIN)) }
        assertThrows<BizException> { hsm.importWallet(importRequest(phrase, KeyType.MNEMONIC, ChainType.BITCOIN)) }
        assertThat(snapshot()).isEqualTo(files)
        val otherWif = "L5oLkpV3aqBjhki6LmvChTCV6odsp4SXM6FfU2Gppt5kFLaHLuZ9" // public n−1 fixture
        val first = requireNotNull(hsm.importWallet(importRequest(otherWif, KeyType.PRIVATE, ChainType.BITCOIN)).data)
        val second = requireNotNull(hsm.importWallet(importRequest(otherWif, KeyType.PRIVATE, ChainType.BITCOIN)).data)
        assertThat(second.walletCode).isEqualTo(first.walletCode)
        assertThat(hsm.getWalletByAddress(ChainType.BITCOIN, first.address!!).data).isEqualTo(first.walletCode)
        listOf(a,b,c,d).forEach {
            assertThat(snapshot()[it.id + ".json"]).isEqualTo(files[it.id + ".json"])
        }
    }

    @Test
    fun `selected RC30 rotation retains sibling file and existing explicit HSM id after rescan`() = prepared {
        val a = raw()
        val b = raw()
        store(a); store(b)
        restart()
        val before = snapshot()
        assertThat(WalletManager::class.java.protectionDomain.codeSource.location.path)
            .endsWith("/tokencore-3.0.0-rc.30.jar")
        assertThrows<TokenException> { WalletManager.changePassword(a.id, "wrong synthetic password", newPassword) }
        assertThat(snapshot()).isEqualTo(before)
        WalletManager.changePassword(a.id, oldPassword, newPassword)
        assertThat(snapshot()[b.id + ".json"]).isEqualTo(before[b.id + ".json"])
        assertThat(snapshot()[a.id + ".json"]).isNotEqualTo(before[a.id + ".json"])
        restart(newPassword)
        val hsm = controller(newPassword)
        assertThat(hsm.checkWallet(a.id).data).isTrue()
        assertThat(hsm.checkWallet(b.id).data).isTrue()
        assertThat(WalletManager.mustFindWalletById(a.id).keystore.verifyPassword(newPassword)).isTrue()
        assertThat(WalletManager.mustFindWalletById(a.id).keystore.verifyPassword(oldPassword)).isFalse()
        assertThat(WalletManager.mustFindWalletById(b.id).keystore.verifyPassword(oldPassword)).isTrue()
        assertThat(WalletManager.mustFindWalletById(b.id).keystore.verifyPassword(newPassword)).isFalse()
        val to = "0x0000000000000000000000000000000000000021"
        val req = SignEthereumPo().apply {
            walletId = a.id
            chainId = "11155111"
            nonce = BigInteger("9007199254740993")
            toAddress = to
            amount = BigDecimal("0.000000000000000012")
            gasPrice = BigDecimal("3")
            gasLimit = 21_000L
            data = "0x"
        }
        val signed = requireNotNull(hsm.signEthereumTransaction(req).data)
        EvmSignedEnvelope.validate(signed.signedTx, signed.txHash,
            EvmSignedEnvelope.Fields(BigInteger("11155111"), requireNotNull(req.nonce),
                "0x" + a.address.removePrefix("0x"), to, BigInteger.valueOf(12),
                BigInteger("3000000000"), BigInteger.valueOf(21_000), "0x"))
        req.walletId = b.id
        assertThrows<TokenException> { hsm.signEthereumTransaction(req) }
        // Core rotation is per-record, not a backend whole-keystore API.
        // A shared HSM password cannot unlock both mixed-password records.
    }
}
