package com.wallet.hsm.xservice.impl

import com.wallet.biz.config.WalletAddressPolicy
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.KeyType
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.*
import com.wallet.biz.domain.vo.AddressVo
import com.wallet.biz.outbound.EvmOutboundFields
import com.wallet.biz.utils.AmountUnits
import com.wallet.hsm.env.KeyStoreProperties
import com.wallet.hsm.xservice.HsmXService
import org.consenlabs.tokencore.foundation.utils.MnemonicUtil
import org.consenlabs.tokencore.wallet.Identity
import org.consenlabs.tokencore.wallet.Wallet
import org.consenlabs.tokencore.wallet.WalletManager
import org.consenlabs.tokencore.wallet.model.*
import org.consenlabs.tokencore.wallet.transaction.BitcoinTransaction
import org.consenlabs.tokencore.wallet.transaction.EOSTransaction
import org.consenlabs.tokencore.wallet.transaction.EthereumTransaction
import org.consenlabs.tokencore.wallet.transaction.TxSignResult
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.math.BigInteger

/** 
 * Created by pie on 2019-02-16 14: 19. 
 */
@Service
class HsmXServiceImpl : HsmXService {


    @Synchronized
    override fun deriveWallets(chainTypes: List<String>): List<AddressVo> {
        requireEnabled()
        WalletAddressPolicy.requireBatch(chainTypes.size)
        chainTypes.forEach(WalletAddressPolicy::requireLegacyChain)
        return chainTypes.map {
            val addressVo = AddressVo()
            val wallet = deriveWallet(it)
            addressVo.address = wallet.address
            addressVo.walletCode = wallet.id
            addressVo
        }
    }

    private fun requireEnabled() {
        if (!keyStoreProperties.enabled) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Local keystore is disabled")
        }
    }

    private fun deriveWallet(chainType: String): Wallet {
        requireEnabled()
        val chainTypes = ArrayList<String>()
        chainTypes.add(chainType)
        return identity.deriveWalletsByMnemonics(
            chainTypes,
            keyStoreProperties.password,
            MnemonicUtil.randomMnemonicCodes()
        ).first()
    }

    override fun signBitcoinTransaction(signBitcoinPo: SignBitcoinPo): TxSignResult {
        requireEnabled()
        val wallet = WalletManager.mustFindWalletById(signBitcoinPo.walletId)
        val bitcoinTransaction = BitcoinTransaction(
            signBitcoinPo.toAddress,
            0,
            AmountUnits.signedLong(signBitcoinPo.amount, 8, "amount"),
            AmountUnits.signedLong(signBitcoinPo.fee, 8, "fee"),
            signBitcoinPo.utxos
        )
        val chainIdStr = signBitcoinPo.chainId ?: walletProperties.tokencore.bitcoinChainId
        return bitcoinTransaction.signTransaction(
            chainIdStr,
            keyStoreProperties.password,
            wallet
        )
    }

    override fun signEthereumTransaction(signEthereumPo: SignEthereumPo): TxSignResult {
        requireEnabled()
        val chainId = EvmOutboundFields.requireConfiguredChain(walletProperties.tokencore.ethereumChainId, signEthereumPo.chainId)
        val nonce = EvmOutboundFields.nonce(signEthereumPo.nonce)
        val wallet = WalletManager.mustFindWalletById(signEthereumPo.walletId)
        val ethereumTransaction = EthereumTransaction(
            nonce,
            AmountUnits.uint256(signEthereumPo.gasPrice, 9, "gasPrice"),
            BigInteger.valueOf(signEthereumPo.gasLimit!!),
            signEthereumPo.toAddress,
            AmountUnits.uint256(signEthereumPo.amount, 18, "amount"),
            signEthereumPo.data
        )
        return ethereumTransaction.signTransaction(
            chainId.toString(),
            keyStoreProperties.password,
            wallet
        )
    }

    override fun signEosTransaction(signEosPo: SignEosPo): TxSignResult {
        requireEnabled()
        val wallet = WalletManager.mustFindWalletById(signEosPo.walletId)
        val eosTransaction = EOSTransaction(
            signEosPo.signParam,
            EOSContract.TRANSFER,
            signEosPo.fromAddress,
            signEosPo.toAddress,
            "${signEosPo.amount} EOS",
            ""
        )
        return eosTransaction.signTransaction(keyStoreProperties.password, wallet)
    }

    override fun signUsdtTransaction(signUsdtPo: SignUsdtPo): TxSignResult {
        requireEnabled()
        val wallet = WalletManager.mustFindWalletById(signUsdtPo.walletId)
        val bitcoinTransaction = BitcoinTransaction(
            signUsdtPo.toAddress,
            0,
            AmountUnits.signedLong(signUsdtPo.amount, 8, "amount"),
            AmountUnits.signedLong(signUsdtPo.fee, 8, "fee"),
            signUsdtPo.utxos
        )
        val chainIdStr = signUsdtPo.chainId ?: walletProperties.tokencore.bitcoinChainId
        return bitcoinTransaction.signUsdtTransaction(
            chainIdStr,
            keyStoreProperties.password,
            wallet
        )
    }

    override fun signUsdtCollectTransaction(signUsdtCollectPo: SignUsdtCollectPo): TxSignResult {
        requireEnabled()
        val wallet = WalletManager.mustFindWalletById(signUsdtCollectPo.walletId)
        val feeProviderWallet = WalletManager.mustFindWalletById(signUsdtCollectPo.feeProviderWalletId)
        val bitcoinTransaction = BitcoinTransaction(
            signUsdtCollectPo.toAddress,
            0,
            AmountUnits.signedLong(signUsdtCollectPo.amount, 8, "amount"),
            AmountUnits.signedLong(signUsdtCollectPo.fee, 8, "fee"),
            signUsdtCollectPo.utxos
        )
        val chainIdStr = signUsdtCollectPo.chainId ?: walletProperties.tokencore.bitcoinChainId
        return bitcoinTransaction.signUsdtCollectTransaction(
            chainIdStr,
            keyStoreProperties.password,
            wallet, feeProviderWallet, signUsdtCollectPo.feeProviderUtxos
        )
    }

    @Synchronized
    override fun importWallet(importWalletPo: ImportWalletPo): AddressVo {
        requireEnabled()
        WalletAddressPolicy.requireLegacyChain(importWalletPo.chain)
        val name: String
        val path: String
        when (importWalletPo.chain) {
            ChainType.BITCOIN -> {
                name = "BTC"
                path = BIP44Util.BITCOIN_MAINNET_PATH
            }
            ChainType.BITCOINCASH -> {
                name = "BCH"
                path = BIP44Util.BITCOINCASH_MAINNET_PATH
            }
            ChainType.BITCOINSV -> {
                name = "BSV"
                path = BIP44Util.BITCOINSV_MAINNET_PATH
            }
            ChainType.ETHEREUM -> {
                name = "ETH"
                path = BIP44Util.ETHEREUM_PATH
            }
            ChainType.LITECOIN -> {
                name = "LTC"
                path = BIP44Util.LITECOIN_MAINNET_PATH
            }
            ChainType.DASH -> {
                name = "DASH"
                path = BIP44Util.DASH_MAINNET_PATH
            }
            ChainType.TRON -> {
                name = "TRON"
                path = BIP44Util.TRON_PATH
            }
            ChainType.EOS -> {
                name = "EOS"
                path = BIP44Util.EOS_PATH
            }
            ChainType.DOGECOIN -> {
                name = "DOGE"
                path = BIP44Util.DOGECOIN_MAINNET_PATH
            }
            ChainType.FILECOIN -> {
                name = "FIL"
                path = BIP44Util.FILECOIN_PATH
            }
            else -> throw BizException(ErrorCode.NO_THIS_TYPE)
        }
        val metadata = Metadata(
            importWalletPo.chain,
            Network.MAINNET,
            name,
            ""
        )
        val overwrite = allowImportOverwrite(metadata, importWalletPo, path)
        val wallet = try {
            when (importWalletPo.type) {
                KeyType.PRIVATE -> {
                    metadata.source = Metadata.FROM_PRIVATE
                    WalletManager.importWalletFromPrivateKey(
                        metadata,
                        importWalletPo.key,
                        keyStoreProperties.password,
                        overwrite
                    )
                }
                KeyType.MNEMONIC -> {
                    metadata.source = Metadata.FROM_MNEMONIC
                    WalletManager.importWalletFromMnemonic(
                        metadata,
                        importWalletPo.key,
                        path,
                        keyStoreProperties.password,
                        overwrite
                    )
                }
                else -> throw BizException(ErrorCode.NO_THIS_TYPE)
            }
        } catch (failure: TokenException) {
            if (!overwrite && failure.message == Messages.WALLET_EXISTS) {
                throw ambiguousWalletAddress()
            }
            throw failure
        }
        val addressVo = AddressVo()
        addressVo.address = wallet.address
        addressVo.walletCode = wallet.id
        addressVo.chainType=wallet.metadata.chainType
        return addressVo
    }

    override fun exportWallet(walletId: String, type: Int): String {
        requireEnabled()
        return when (type) {
            KeyType.PRIVATE -> WalletManager.exportPrivateKey(walletId, keyStoreProperties.password)
            KeyType.MNEMONIC -> WalletManager.exportMnemonic(walletId, keyStoreProperties.password).mnemonic
            else -> throw BizException(ErrorCode.NO_THIS_TYPE)
        }
    }

    @Synchronized
    override fun flushWalletToIdentity() {
        val keymap = WalletManager.getKeyMap()
        val identityWallets = identity.wallets.associateBy { it.id }
        keymap.forEach { (key, value) ->
            val v = identityWallets[key]
            if (v == null) {
                identity.addWallet(Wallet(value))
            }
        }
    }

    @Synchronized
    override fun removeUselessWallet(useWalletMap: Map<String, String>) {
        WalletManager.scanWallets()
        flushWalletToIdentity()
        val walletIds = WalletManager.getKeyMap().map {
            it.key
        }
        walletIds.forEach {
            val exist = useWalletMap[it]
            if (exist == null) {
                WalletManager.removeWallet(it, keyStoreProperties.password)
            }
        }
    }

    override fun getAllWallets(): List<AddressVo> {
        return WalletManager.getKeyMap().map {
            val vo = AddressVo()
            vo.chainType=it.value.metadata.chainType
            vo.address=it.value.address
            vo.walletCode=it.key
            vo
        }
    }

    @Synchronized
    override fun getWalletByAddress(type: String, address: String): String {
        return uniqueWalletId(type, address) ?: throw BizException(ErrorCode.ADDRESS_NOT_FOUND)
    }

    private fun ambiguousWalletAddress() = BizException(
        ErrorCode.ERROR_PARAM.code,
        "Multiple wallet records may match this chain and address; identify the wallet by record ID"
    )

    // Historical backups may legitimately have the same address under distinct
    // IDs. A first-match lookup must not silently select one record for an
    // address-keyed operation. Preserve the exact legacy chain/address match.
    private fun uniqueWalletId(chain: String, address: String): String? {
        if (address.isBlank()) return null
        val matches = WalletManager.getKeyMap().entries.asSequence()
            .filter { it.value.metadata?.chainType == chain && it.value.address == address }
            .take(2).toList()
        if (matches.size > 1 || matches.any { it.key != it.value.id }) throw ambiguousWalletAddress()
        return matches.singleOrNull()?.key
    }

    private fun allowImportOverwrite(metadata: Metadata, request: ImportWalletPo, path: String): Boolean {
        // Leave the ordinary single-record import and overwrite contract alone.
        // Only do the extra derivation when this chain has ambiguous backups.
        val seen = HashSet<String>()
        val ambiguous = WalletManager.getKeyMap().values.any { stored ->
            val address = stored.address
            stored.metadata?.chainType == metadata.chainType && !address.isNullOrBlank() && !seen.add(address)
        }
        if (!ambiguous) return true
        // Use Core's read-only existing-key lookup, with the same import
        // metadata/path. Its chosen ID is not trusted; only its matching
        // address is used to check uniqueness. Where a preflight cannot
        // resolve an address, allowing only a NEW record is the safe fallback.
        val candidate = try {
            when (request.type) {
                KeyType.PRIVATE -> WalletManager.findWalletByPrivateKey(metadata.chainType, metadata.network,
                    request.key, metadata.segWit)
                KeyType.MNEMONIC -> WalletManager.findWalletByMnemonic(metadata.chainType, metadata.network,
                    request.key, path, metadata.segWit)
                else -> null
            }
        } catch (_: TokenException) {
            null
        }
        val address = candidate?.address ?: return false
        return uniqueWalletId(metadata.chainType, address) != null
    }

    companion object {
        val identity: Identity
            get() = Identity.currentIdentity
                ?: throw IllegalStateException("Identity not initialized. Ensure ScanKeyStoreConfig has run.")
    }

    @Autowired
    lateinit var keyStoreProperties: KeyStoreProperties

    @Autowired
    lateinit var walletProperties: WalletProperties
}
