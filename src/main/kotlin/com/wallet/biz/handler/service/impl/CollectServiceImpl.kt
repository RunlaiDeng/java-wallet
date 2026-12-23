package com.wallet.biz.handler.service.impl

import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.TokenSymbolKey
import com.wallet.biz.dict.AddressAdminKey
import com.wallet.biz.dict.WithType
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.KeyType
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.handler.service.CollectService
import com.wallet.biz.outbound.EvmOutboundGateway
import com.wallet.biz.outbound.EvmSpendAuthority
import com.wallet.biz.outbound.TronDurableGateway
import com.wallet.biz.outbound.TronSubmissionJournal
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressAdminService
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.TokenService
import com.wallet.biz.service.WaitCollectService
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.utils.EvmWithdrawalBudget
import com.wallet.biz.utils.OMNIUtils
import com.wallet.biz.utils.TRONUtils
import com.wallet.biz.utils.TronSpendUnits
import com.wallet.biz.xservice.WalletXService
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.Token
import com.wallet.entity.domain.WaitCollect
import org.bitcoinj.core.ECKey
import org.consenlabs.tokencore.foundation.utils.NumericUtil
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.network.BitcoinCashMainNetParams
import org.springframework.beans.factory.annotation.Autowired
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import wf.bitcoin.javabitcoindrpcclient.BitcoinJSONRPCClient
import wf.bitcoin.javabitcoindrpcclient.BitcoindRpcClient
import java.math.BigDecimal
import java.math.BigInteger

/** 
 * Created by pie on 2019-04-16 11: 34. 
 */
@Service
class CollectServiceImpl : CollectService{
    @Autowired lateinit var tronOutbound: TronDurableGateway
    private val tronLog = LoggerFactory.getLogger(CollectServiceImpl::class.java)

    private val durableTron: Boolean get() = this::tronOutbound.isInitialized && tronOutbound.enabled


    override fun collectOMNI() {
        
        
        val rpc = rpcClient.omniRpc()
        val walletToken = Token()
        walletToken.chainType = ChainType.BITCOIN
        
        
        walletTokenService.getByBean(walletToken).forEach { token ->
            val walletWaitCollect = WaitCollect()
            walletWaitCollect.chainType = token.chainType
            walletWaitCollect.tokenSymbol = token.tokenSymbol
            
            val list = waitCollectService.getByBean(walletWaitCollect)
            list.forEach loop@{
                
                val amount = omniUtils.getOMNIBalance(it.address, token.tokenAddress)
                
                var minCollect = token.minCollect
                
                if (minCollect <= BigDecimal.ZERO) {
                    
                    minCollect = BigDecimal("0.01")
                }
                if (amount < minCollect) {

                    waitCollectService.clearByBean(it)
                    return@loop
                }
                
                val utxos = walletXservice.getUtxos(token.chainType, it.address)
                
                
                val feeProviderAddrAdmin = cacheService.getAdminAddress(AddressAdminKey.BTC_GAS).firstOrNull()
                    ?: throw BizException(ErrorCode.GAS_ADDRESS_NOT_FOUND)
                
                
                val waitCollectAddr = cacheService.getAdminAddress(AddressAdminKey.BTC_COLLECT).random().address
                
                
                val feeProviderUtxos = walletXservice.getUtxos(token.chainType, feeProviderAddrAdmin.address)
                
                val sat = rpcClient.getSatPerByte()
                
                val fee = omniUtils.calculateFee(utxos.size + feeProviderUtxos.size, 2, sat)
                
                val walletAddress = Address()
                walletAddress.address = it.address
                walletAddress.chainType = token.chainType
                val walletId = addressService.findByBean(walletAddress).first().walletCode
                
                
                val txSignResult =
                    hsmRequest.signUsdtCollectTransaction(
                        token.chainType,
                        waitCollectAddr,
                        amount,
                        fee.toBigDecimal().divide(BigDecimal.TEN.pow(8)),
                        utxos,
                        feeProviderUtxos,
                        walletId,
                        feeProviderAddrAdmin.walletCode
                    )
                
                
                try {
                    rpc.sendRawTransaction(txSignResult.signedTx)
                } catch (e: Exception) {
                    
                    return@loop
                }
                
                waitCollectService.clearByBean(it)
                
                walletXservice.saveWithReocord(
                    amount,
                    txSignResult.txHash,
                    waitCollectAddr,
                    it.address,
                    WithType.COLLECT,
                    token.chainType,
                    token.tokenSymbol
                )
                
            }
        }
        

    }

    override fun collectBTCOrFork(rpc: BitcoinJSONRPCClient, chainType: String) {
        
        
        val walletWaitCollect = WaitCollect()
        walletWaitCollect.chainType = chainType
        walletWaitCollect.tokenSymbol = TokenSymbolKey.MUST_NULL
        
        val list = waitCollectService.getByBean(walletWaitCollect)
        val sat = rpcClient.getSatPerByte()
        list.forEach loop@{
            
            
            val utxos = walletXservice.getUtxos(chainType, it.address)
            var amount = 0L
            utxos.forEach { utxo ->
                amount += utxo.amount
            }
            
            val token = cacheService.getWalletToken(chainType, chainType)
            var minCollect = token.minCollect
            
            
            val fee = omniUtils.calculateFee(utxos.size, 2, sat)
            
            if (minCollect <= BigDecimal.ZERO) {
                
                minCollect = fee.toBigDecimal().divide(BigDecimal.TEN.pow(8))
            }
            if (amount < minCollect.multiply(BigDecimal.TEN.pow(8)).toLong()) {
                waitCollectService.clearByBean(it)
                return@loop
            }

            val waitCollectAddr =
                cacheService.getAdminAddress(AddressAdminKey.getCollect(chainType)).random().address
            

            val walletAddress = Address()
            walletAddress.address = it.address
            walletAddress.chainType = chainType
            val walletId = addressService.findByBean(walletAddress).first().walletCode
            
            val realAmount = (amount - fee).toBigDecimal().divide(BigDecimal.TEN.pow(8))
            
            val txSignResult = hsmRequest.signBtcTransaction(
                chainType,
                realAmount,
                fee.toBigDecimal().divide(BigDecimal.TEN.pow(8)),
                waitCollectAddr,
                utxos,
                walletId
            )

            
            
            try {
                rpc.sendRawTransaction(txSignResult.signedTx)
            } catch (e: Exception) {
                
                return@loop
            }
            
            waitCollectService.clearByBean(it)
            
            walletXservice.saveWithReocord(
                realAmount,
                txSignResult.txHash,
                waitCollectAddr,
                it.address,
                WithType.COLLECT,
                chainType,
                ""
            )
            
        }
        
    }

    override fun collectETH() = evmOutbound.open().use { network ->
        val gasPrice = rpcClient.getGasPrice(network.rpc)
        val gasLimit = 21000L
        val fee = EvmWithdrawalBudget.maximumFeeWei(gasPrice, gasLimit)
        val pending = WaitCollect().apply {
            chainType = ChainType.ETHEREUM
            tokenSymbol = TokenSymbolKey.MUST_NULL
        }
        waitCollectService.getByBean(pending).forEach { row ->
            val balance = ethUtils.getBalanceWei(network.rpc, row.address)
            val cfgMin = cacheService.getWalletToken(ChainType.ETHEREUM, ChainType.ETHEREUM).minCollect
            val minimum = if (cfgMin.signum() > 0) cfgMin else fee.toBigDecimal().movePointLeft(18)
            if (balance.toBigDecimal().movePointLeft(18) < minimum) {
                waitCollectService.clearByBean(row)
                return@forEach
            }
            val transfer = balance.subtract(fee)
            if (transfer.signum() <= 0) return@forEach
            val amount = transfer.toBigDecimal().movePointLeft(18)
            val source = addressService.findByBean(Address().apply { chainType = ChainType.ETHEREUM; address = row.address }).first()
            val destination = evmCollectionDestination()
            EvmWithdrawalBudget.requireNative(amount, balance, gasPrice, gasLimit)
            val result = evmOutbound.submit(
                network, row.address, source.walletCode, destination, amount, gasPrice, gasLimit, null,
                evmOutbound.queueAuthority(row.id, EvmSpendAuthority.QueueKind.SWEEP_NATIVE)
            )
            waitCollectService.clearByBean(row)
            if (!result.replay) walletXservice.saveWithReocord(amount, result.hash, destination, row.address, WithType.COLLECT, ChainType.ETHEREUM, "")
        }
    }

    override fun collectERC() = evmOutbound.open().use { network ->
        val tokens = walletTokenService.getByBean(Token().apply { chainType = ChainType.ETHEREUM })
        tokens.forEach { token ->
            val contract = token.tokenAddress ?: return@forEach
            val decimals = ethUtils.getWithdrawalTokenDecimals(network.rpc, contract)
            val pending = WaitCollect().apply { chainType = ChainType.ETHEREUM; tokenSymbol = token.tokenSymbol }
            waitCollectService.getByBean(pending).forEach collect@{ row ->
                if (row.sendFee != 1) return@collect
                val units = ethUtils.getWithdrawalTokenBalance(network.rpc, contract, row.address)
                val amount = units.toBigDecimal().movePointLeft(decimals)
                val minimum = if (token.minCollect.signum() > 0) token.minCollect else BigDecimal("0.01")
                if (amount < minimum) {
                    waitCollectService.clearByBean(row)
                    return@collect
                }
                val gasPrice = row.sendFeeGasPrice ?: rpcClient.getGasPrice(network.rpc)
                val gasLimit = token.gasLimit
                    ?: throw BizException(ErrorCode.ERROR_PARAM.code, "Token gas limit must be configured")
                val funds = ethUtils.getBalanceWei(network.rpc, row.address)
                EvmWithdrawalBudget.requireToken(amount, decimals, units, funds, gasPrice, gasLimit)
                val source = addressService.findByBean(Address().apply { chainType = ChainType.ETHEREUM; address = row.address }).first()
                val destination = evmCollectionDestination()
                val result = evmOutbound.submit(
                    network, row.address, source.walletCode, contract, BigDecimal.ZERO, gasPrice, gasLimit,
                    ethUtils.createContractTransferData(units, destination),
                    evmOutbound.queueAuthority(row.id, EvmSpendAuthority.QueueKind.SWEEP_TOKEN)
                )
                waitCollectService.clearByBean(row)
                if (!result.replay) walletXservice.saveWithReocord(amount, result.hash, destination, row.address, WithType.COLLECT, ChainType.ETHEREUM, token.tokenSymbol)
            }
        }
    }

    private fun evmCollectionDestination(): String {
        val addresses = cacheService.getAdminAddress(AddressAdminKey.ETH_COLLECT)
        return (if (evmOutbound.durableEnabled) addresses.minByOrNull { it.address.lowercase() } else addresses.randomOrNull())
            ?.address ?: throw BizException(ErrorCode.COLLECT_ADDRESS_NOT_FOUND)
    }

    override fun collectTRX() {
        
        val api = rpcClient.trxApi()
        val walletWaitCollect = WaitCollect()
        walletWaitCollect.chainType = ChainType.TRON
        walletWaitCollect.tokenSymbol = TokenSymbolKey.MUST_NULL
        val list = waitCollectService.getByBean(walletWaitCollect)
        list.forEach loop@{
            val authority = if (durableTron) TronSubmissionJournal.Authority.scheduled(TronSubmissionJournal.Kind.SWEEP, it.id) else null
            if (authority != null && tronOutbound.status(authority) != null) return@loop
            val balance = api.accountBalanceSun(it.address)
            val realAmount = balance.toBigDecimal().movePointLeft(TronSpendUnits.SUN_DECIMALS)
            
            val token = cacheService.getWalletToken(ChainType.TRON, ChainType.TRON)
            var minCollect = token.minCollect
            
            if (minCollect <= BigDecimal.ZERO) {
                
                minCollect = BigDecimal("0.01")
            }
            if (realAmount < minCollect) {
                
                if (authority == null) waitCollectService.clearByBean(it) else waitCollectService.clearById(it.id)
                return@loop
            }

            val walletAddress = Address()
            walletAddress.chainType = ChainType.TRON
            walletAddress.address = it.address
            val walletCode = addressService.findByBean(walletAddress).first().walletCode
            val destinations = cacheService.getAdminAddress(AddressAdminKey.TRON_COLLECT)
            if (authority != null) {
                val destination = destinations.minByOrNull { it.address }?.address ?: throw BizException(ErrorCode.COLLECT_ADDRESS_NOT_FOUND)
                try {
                    tronOutbound.submit(authority, it.address, destination, null, balance, null,
                        { hsmRequest.exportWallet(walletCode, KeyType.PRIVATE) }) { hash ->
                            walletXservice.saveWithReocord(realAmount, hash, destination, it.address, WithType.COLLECT, ChainType.TRON, "")
                            waitCollectService.clearById(it.id)
                        }
                } catch (e: BizException) {
                    tronLog.warn("Durable TRON native sweep row {} needs review: {}", it.id, e.msg)
                }
                return@loop
            }
            val privateKey = hsmRequest.exportWallet(walletCode, KeyType.PRIVATE)
            val waitCollectAddr = destinations.random().address
            val node = api.easyTransferByPrivate(privateKey, waitCollectAddr, balance)
            val txid = node["transaction"]["txID"].textValue()
            
            waitCollectService.clearByBean(it)
            
            walletXservice.saveWithReocord(
                realAmount,
                txid,
                waitCollectAddr,
                it.address,
                WithType.COLLECT,
                ChainType.TRON,
                ""
            )
        }
        
    }

    override fun collectTRC() {
        
        val api = rpcClient.trxApi()
        val walletToken = Token()
        walletToken.chainType = ChainType.TRON
        walletTokenService.getByBean(walletToken).forEach { token ->
            if (token.tokenAddress.isNullOrBlank()) return@forEach
            val walletWaitCollect = WaitCollect()
            walletWaitCollect.chainType = ChainType.TRON
            walletWaitCollect.tokenSymbol = token.tokenSymbol
            val ready = waitCollectService.getByBean(walletWaitCollect).filter { it.sendFee == 1 }.map { row ->
                row to if (durableTron) TronSubmissionJournal.Authority.scheduled(TronSubmissionJournal.Kind.SWEEP, row.id) else null
            }.filter { (_, authority) -> authority == null || tronOutbound.status(authority) == null }
            if (ready.isEmpty()) return@forEach
            val fee = TronSpendUnits.contractFeeLimit(token.gasLimit)
            val decimals = api.contractDecimals(token.tokenAddress)
            ready.forEach row@{ (it, authority) ->
                val units = api.contractBalanceUnits(token.tokenAddress, it.address)
                val realAmount = units.toBigDecimal().movePointLeft(decimals)
                val balance = TronSpendUnits.token(realAmount, decimals)
                val walletAddress = Address()
                walletAddress.chainType = ChainType.TRON
                walletAddress.address = it.address
                val walletCode = addressService.findByBean(walletAddress).first().walletCode
                val destinations = cacheService.getAdminAddress(AddressAdminKey.TRON_COLLECT)
                if (authority != null) {
                    val destination = destinations.minByOrNull { it.address }?.address ?: throw BizException(ErrorCode.COLLECT_ADDRESS_NOT_FOUND)
                    try {
                        tronOutbound.submit(authority, it.address, destination, token.tokenAddress, balance, fee,
                            { hsmRequest.exportWallet(walletCode, KeyType.PRIVATE) }) { hash ->
                                walletXservice.saveWithReocord(realAmount, hash, destination, it.address, WithType.COLLECT, ChainType.TRON, token.tokenSymbol)
                                waitCollectService.clearById(it.id)
                            }
                    } catch (e: BizException) {
                        tronLog.warn("Durable TRON token sweep row {} needs review: {}", it.id, e.msg)
                    }
                    return@row
                }
                val privateKey = hsmRequest.exportWallet(walletCode, KeyType.PRIVATE)
                val waitCollectAddr = destinations.random().address

                val res = api.easyTransferContractByPrivate(
                    privateKey,
                    token.tokenAddress,
                    it.address,
                    waitCollectAddr,
                    balance,
                    fee
                )
                val txid = res["txid"].textValue()
                waitCollectService.clearByBean(it)
                
                walletXservice.saveWithReocord(
                    realAmount,
                    txid,
                    waitCollectAddr,
                    it.address,
                    WithType.COLLECT,
                    ChainType.TRON,
                    ""
                )
            }
        }
        
    }

    override fun collectBCHOrFork(rpc: BitcoinJSONRPCClient, chainType: String) {
        
        
        val walletWaitCollect = WaitCollect()
        walletWaitCollect.chainType = chainType
        walletWaitCollect.tokenSymbol = TokenSymbolKey.MUST_NULL
        
        val list = waitCollectService.getByBean(walletWaitCollect)
        list.forEach loop@{
            
            
            val utxos = walletXservice.getUtxos(chainType, it.address)
            var amount = 0L
            utxos.forEach { utxo ->
                amount += utxo.amount
            }
            
            val token = cacheService.getWalletToken(chainType, chainType)
            var minCollect = token.minCollect
            
            val sat = rpcClient.getSatPerByte()
            
            val fee = omniUtils.calculateFee(utxos.size, 2, sat)
            
            if (minCollect <= BigDecimal.ZERO) {
                minCollect = fee.toBigDecimal().divide(BigDecimal.TEN.pow(8))
            }
            if (amount < minCollect.multiply(BigDecimal.TEN.pow(8)).toLong()) {

                waitCollectService.clearByBean(it)
                return@loop
            }

            val waitCollectAddr =
                cacheService.getAdminAddress(AddressAdminKey.getCollect(chainType)).random().address
            
            val walletAddress = Address()
            walletAddress.address = it.address
            walletAddress.chainType = chainType
            val walletId = addressService.findByBean(walletAddress).first().walletCode
            
            val realAmount = (amount - fee).toBigDecimal().divide(BigDecimal.TEN.pow(8))
            

            val privateKey = hsmRequest.exportWallet(walletId, KeyType.PRIVATE)

            val txHash = try {

                val inputs = utxos.map {
                    BitcoindRpcClient.BasicTxInput(it.txHash, it.vout, it.address)
                }
                val outputs = listOf(BitcoindRpcClient.BasicTxOutput(waitCollectAddr, realAmount))
                val unsignedTx = rpc.createRawTransaction(inputs, outputs)
                val eckey = ECKey.fromPrivate(NumericUtil.hexToBigInteger(privateKey))
                val wifiKey = eckey.getPrivateKeyAsWiF(BitcoinCashMainNetParams.get())
                val signedTx = rpc.signRawTransaction(unsignedTx, null, listOf(wifiKey))
                rpc.sendRawTransaction(signedTx)
            } catch (e: Exception) {
                
                return@loop
            }
            
            waitCollectService.clearByBean(it)
            
            walletXservice.saveWithReocord(
                realAmount,
                txHash,
                waitCollectAddr,
                it.address,
                WithType.COLLECT,
                chainType,
                ""
            )
            
        }
        
    }

    override fun scanAllCoin() {
        val list = addressService.findAll()
        val addrAdminMap = addressAdminService.findAll().associateBy { it.address }
        val addrMap = list.associateBy { "${it.chainType}_${it.address}" } as HashMap
        hsmRequest.getAllWallets().forEach {
            if (addrMap["${it.chainType}_${it.address}"] == null && addrAdminMap[it.address] == null) {
                val address = Address()
                address.autoCollect = 1
                address.chainType = it.chainType
                address.address = it.address
                address.walletCode = it.walletCode
                addressService.save(address)
                addrMap["${it.chainType}_${it.address}"] = address
            }
        }

        val tokenMap = walletTokenService.findAll().filter { it.tokenAddress.isNotBlank() }.groupBy { it.chainType }
        addrMap.values.forEach { addr ->
            when (addr.chainType) {
                ChainType.BITCOIN -> {
                    val balance = omniUtils.getBTCBalance(addr.address)
                    if (balance > BigDecimal.ZERO) {
                        //无视autoCollect字段
                        val walletWaitCollect = WaitCollect()
                        walletWaitCollect.address = addr.address
                        walletWaitCollect.chainType = addr.chainType
                        walletWaitCollect.sendFee = 0
                        waitCollectService.save(walletWaitCollect)
                    }
                    val tokenList = tokenMap[ChainType.BITCOIN]
                    tokenList?.forEach {
                        val tokenBalance = omniUtils.getOMNIBalance(addr.address, it.tokenAddress)
                        if (tokenBalance > BigDecimal.ZERO) {
                            //无视autoCollect字段
                            val walletWaitCollect = WaitCollect()
                            walletWaitCollect.address = addr.address
                            walletWaitCollect.chainType = addr.chainType
                            walletWaitCollect.tokenSymbol = it.tokenSymbol
                            walletWaitCollect.sendFee = 0
                            waitCollectService.save(walletWaitCollect)
                        }
                    }
                }
                ChainType.ETHEREUM -> {
                    val balance = ethUtils.getBalance(addr.address)
                    if (balance > BigDecimal.ZERO) {
                        //无视autoCollect字段
                        val walletWaitCollect = WaitCollect()
                        walletWaitCollect.address = addr.address
                        walletWaitCollect.chainType = addr.chainType
                        walletWaitCollect.sendFee = 0
                        waitCollectService.save(walletWaitCollect)
                    }
                    val tokenList = tokenMap[ChainType.ETHEREUM]
                    tokenList?.forEach {
                        val tokenBalance = ethUtils.getContractBalance(it.tokenAddress, addr.address)
                        if (tokenBalance > BigDecimal.ZERO) {
                            //无视autoCollect字段
                            val walletWaitCollect = WaitCollect()
                            walletWaitCollect.address = addr.address
                            walletWaitCollect.chainType = addr.chainType
                            walletWaitCollect.tokenSymbol = it.tokenSymbol
                            walletWaitCollect.sendFee = 0
                            waitCollectService.save(walletWaitCollect)
                        }
                    }
                }
                ChainType.TRON -> {
                    val balance = tronUtils.getBalance(addr.address)
                    if (balance > BigDecimal.ZERO) {
                        //无视autoCollect字段
                        val walletWaitCollect = WaitCollect()
                        walletWaitCollect.address = addr.address
                        walletWaitCollect.chainType = addr.chainType
                        walletWaitCollect.sendFee = 0
                        waitCollectService.save(walletWaitCollect)
                    }
                    val tokenList = tokenMap[ChainType.TRON]
                    tokenList?.forEach {
                        val tokenBalance = tronUtils.getContractBalance(it.tokenAddress, addr.address)
                        if (tokenBalance > BigDecimal.ZERO) {
                            //无视autoCollect字段
                            val walletWaitCollect = WaitCollect()
                            walletWaitCollect.address = addr.address
                            walletWaitCollect.chainType = addr.chainType
                            walletWaitCollect.tokenSymbol = it.tokenSymbol
                            walletWaitCollect.sendFee = 0
                            waitCollectService.save(walletWaitCollect)
                        }
                    }
                }
            }

        }
    }

    @Autowired
    lateinit var evmOutbound: EvmOutboundGateway

    @Autowired
    lateinit var waitCollectService: WaitCollectService

    @Autowired
    lateinit var addressService: AddressService

    @Autowired
    lateinit var hsmRequest: HsmRequest

    @Autowired
    lateinit var walletXservice: WalletXService

    @Autowired
    lateinit var addressAdminService: AddressAdminService

    @Autowired
    lateinit var rpcClient: RpcClient

    @Autowired
    lateinit var walletTokenService: TokenService

    @Autowired
    lateinit var ethUtils: ETHUtils

    @Autowired
    lateinit var omniUtils: OMNIUtils

    @Autowired
    lateinit var cacheService: CacheService

    @Autowired
    lateinit var tronUtils: TRONUtils

}
