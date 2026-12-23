package com.wallet.biz.handler.service.impl


import com.wallet.biz.config.WalletProperties
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.domain.PageEntity
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.EvmOutboundFields
import com.wallet.biz.rpc.EvmScanBlockEnvelope
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.rpc.TronScanBlockEnvelope
import com.wallet.biz.rpc.TronObservedTokenCredit
import com.wallet.biz.rpc.UtxoScriptRecipient
import com.wallet.biz.rpc.UtxoWatchOnlyImport
import com.wallet.biz.service.*
import com.wallet.biz.xservice.WalletXService
import com.wallet.entity.domain.*
import com.wallet.biz.handler.service.SynService
import com.wallet.biz.mq.PushComponent
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import com.wallet.biz.cache.CacheService
import org.consenlabs.tokencore.wallet.model.ChainType
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import org.web3j.protocol.core.DefaultBlockParameterNumber
import wf.bitcoin.javabitcoindrpcclient.BitcoinJSONRPCClient
import java.math.BigDecimal
import org.slf4j.LoggerFactory
import java.util.*
import java.util.concurrent.Executors

/** 
 * Created by pie on 2019-04-12 14: 03. 
 */
@Service
class SynServiceImpl : SynService {

    private val logger = LoggerFactory.getLogger(SynServiceImpl::class.java)

    override fun synOMNI() {


        val omniRpc = rpcClient.omniRpc()

        val find = PageEntity(BlockHeight())
        find.entity.chainType = "OMNI"
        val walletHeight = walletBlockHeightService.findByEntity(find).firstOrNull()
            ?: throw  BizException(ErrorCode.DB_WALLET_HEIGHT_MUST_HAVE)
        val dbHeight = walletHeight.height

        val nodeHeight = omniRpc.blockCount.toLong()

        if (dbHeight < 0L || nodeHeight < dbHeight) {
            throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                "Omni node is behind the saved height or the checkpoint is invalid; retry without rewinding")
        }
        val scanBackNum = (cacheService.getSysConfig(SysConfigKey.BTC_SCAN_BACK).toLongOrNull() ?: 6L)
            .coerceAtLeast(0L)
        val startScanHeight = minOf(dbHeight, (nodeHeight - scanBackNum).coerceAtLeast(0L))

        fun saveForwardProgress(height: Long) {
            // Historical reprocessing is deliberate, but the saved cursor is a high-water mark.
            if (height <= walletHeight.height) return
            walletHeight.height = height
            walletBlockHeightService.save(walletHeight)
        }

        if (startScanHeight < nodeHeight)
            for (scanHeight in (startScanHeight + 1)..nodeHeight) {


                val map = walletAddressService.findByType(ChainType.BITCOIN)
                    .map { it.address to it }.toMap()
                if (map.isEmpty()) {
                    saveForwardProgress(scanHeight)
                    continue
                }
                val walletToken = Token()
                walletToken.chainType = ChainType.BITCOIN
                val contractMap = walletTokenService.getByBean(walletToken).associateBy { it.tokenAddress }


                val listedIds = omniRpc.omniListBlockTransactions(scanHeight)
                val listedBlock = if (listedIds.isEmpty()) null else {
                    canonicalOmniHash(omniRpc.getBlockHash(scanHeight.toInt())) ?: throw unverifiableOmniBlock()
                }
                listedIds.forEach { listed ->
                    val expectedTx = canonicalOmniHash(listed) ?: throw unverifiableOmniBlock()
                    val tx = omniRpc.omniGetTransaction(expectedTx)
                    val confirmations = tx.confirmations?.takeIf { it > 0 }?.toLong()
                        ?: throw unverifiableOmniBlock()
                    if (canonicalOmniHash(tx.txid) != expectedTx || tx.block?.toLongOrNull() != scanHeight ||
                        canonicalOmniHash(tx.blockhash) != listedBlock
                    ) throw unverifiableOmniBlock()
                    if (tx.valid == "false") return@forEach
                    if (tx.valid != "true") throw unverifiableOmniBlock()
                    // A subsequent detail call may see the node one block ahead of our sampled head.
                    val confirmedAtSample = minOf(confirmations, nodeHeight - scanHeight + 1)
                    val addressInContract =
                        walletXService.checkAddressInContract(contractMap, tx.propertyid.toString())
                    if (addressInContract) {
                        val contract = contractMap.getValue(tx.propertyid.toString())
                        val addressInDb = walletXService.checkAddressInDb(map, tx.referenceaddress)
                        if (addressInDb) {
                            val amount = tx.amount ?: throw unverifiableOmniBlock()
                            if (amount.signum() < 0) throw unverifiableOmniBlock()
                            if (amount.signum() == 0) return@forEach

                            walletAddressTransactionService.getByHash(expectedTx)?.let { existingDeposit ->
                                walletAddressTransactionService.refreshConfirmations(existingDeposit.id, confirmedAtSample)
                                return@forEach
                            }
                            val transaction = Deposit()
                            transaction.address = tx.referenceaddress
                            transaction.chainType = contract.chainType
                            transaction.tokenSymbol = contract.tokenSymbol
                            transaction.hash = expectedTx
                            transaction.amount = amount
                            transaction.isUpload = 0
                            transaction.confirmTime = Date()
                            transaction.confirmations = confirmedAtSample
                            walletAddressTransactionService.insert(transaction)

                            map[tx.referenceaddress]?.let {
                                if (it.autoCollect == 1) {

                                    val walletWaitCollect = WaitCollect()
                                    walletWaitCollect.address = transaction.address
                                    walletWaitCollect.chainType = transaction.chainType
                                    walletWaitCollect.tokenSymbol = transaction.tokenSymbol
                                    walletWaitCollect.sendFee = 0
                                    walletWaitCollectService.save(walletWaitCollect)
                                } else {
                                }
                            }
                        }
                    }
                }
                saveForwardProgress(scanHeight)
            }

    }

    private val omniHashPattern = Regex("[a-fA-F0-9]{64}")

    private fun canonicalOmniHash(raw: String?): String? =
        raw?.takeIf { omniHashPattern.matches(it) }?.lowercase()

    private fun unverifiableOmniBlock() =
        BizException(ErrorCode.API_NETWORK_BUSY.code, "Omni transaction could not be matched to this block; retry this height")

    override fun synETH() {


        val ethRpc = rpcClient.ethRpc()
        val find = PageEntity(BlockHeight())
        find.entity.chainType = ChainType.ETHEREUM
        val walletHeight = walletBlockHeightService.findByEntity(find).firstOrNull()
            ?: throw  BizException(ErrorCode.DB_WALLET_HEIGHT_MUST_HAVE)
        val dbHeight = walletHeight.height

        val nodeHeight = try {
            val response = ethRpc.handleError(ethRpc.ethBlockNumber().send())
            EvmOutboundFields.quantity(response.result).longValueExact()
        } catch (_: Exception) {
            throw BizException(ErrorCode.API_NETWORK_BUSY.code, "Ethereum node height is unavailable; retry without rewinding")
        }
        if (dbHeight < 0L || nodeHeight < dbHeight) {
            throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                "Ethereum node is behind the saved height or the checkpoint is invalid; retry without rewinding")
        }
        if (dbHeight == nodeHeight) return
        val scanBackNum = (cacheService.getSysConfig(SysConfigKey.ETH_SCAN_BACK).toLongOrNull() ?: 12L)
            .coerceAtLeast(0L)
        val startScanHeight = minOf(dbHeight, (nodeHeight - scanBackNum).coerceAtLeast(0L))

        fun saveForwardProgress(height: Long) {
            // Backscan refreshes observations, not the persisted progress of the forward scan.
            if (height <= walletHeight.height) return
            walletHeight.height = height
            walletBlockHeightService.save(walletHeight)
        }
        if (startScanHeight < nodeHeight)
            for (scanHeight in (startScanHeight + 1)..nodeHeight) {

                val confirmations = nodeHeight - scanHeight

                val map = walletAddressService.findByType(ChainType.ETHEREUM).associateBy { it.address }
                val walletToken = Token()
                walletToken.chainType = ChainType.ETHEREUM

                val contractMap = walletTokenService.getByBean(walletToken).associateBy { it.tokenAddress }
                if (map.isEmpty()) {
                    saveForwardProgress(scanHeight)
                    continue
                }

                val ethBlock = ethRpc.ethGetBlockByNumber(
                    DefaultBlockParameterNumber(scanHeight), true
                ).send()
                EvmScanBlockEnvelope.transactions(ethBlock, scanHeight).forEach {
                    walletXService.synEthByTransaction(it, map, contractMap, confirmations)
                }

                saveForwardProgress(scanHeight)
            }

    }

    override fun synBTCOrFork(rpc: BitcoinJSONRPCClient, chainType: String) {


        val find = PageEntity(BlockHeight())
        find.entity.chainType = chainType
        val walletHeight = walletBlockHeightService.findByEntity(find).firstOrNull()
            ?: throw  BizException(ErrorCode.DB_WALLET_HEIGHT_MUST_HAVE)
        val dbHeight = walletHeight.height

        val nodeHeight = rpc.blockCount.toLong()

        if (dbHeight < 0L || nodeHeight < dbHeight) {
            throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                "UTXO node is behind the saved height or the checkpoint is invalid; retry without rewinding")
        }
        val scanBackNum = (cacheService.getSysConfig(SysConfigKey.BTC_SCAN_BACK).toLongOrNull() ?: 6L)
            .coerceAtLeast(0L)
        val startScanHeight = minOf(dbHeight, (nodeHeight - scanBackNum).coerceAtLeast(0L))

        fun saveForwardProgress(height: Long) {
            // Recheck recent observations without lowering the durable forward cursor.
            if (height <= walletHeight.height) return
            walletHeight.height = height
            walletBlockHeightService.save(walletHeight)
        }
        if (startScanHeight < nodeHeight)
            for (scanHeight in (startScanHeight + 1)..nodeHeight) {


                val map = walletAddressService.findByType(chainType)
                    .map { it.address to it }.toMap()
                if (map.isEmpty()) {
                    saveForwardProgress(scanHeight)
                    continue
                }

                val block = rpc.getBlock(scanHeight.toInt())
                block.tx()!!.forEach {

                    val tx = rpc.getRawTransaction(it)
                    if (tx.vOut() == null) {
//                        
                        return@forEach
                    }
                    val txidIsSendFee = walletXService.checkTxidIsSendFee(it)
                    if (txidIsSendFee) {
                        //是本钱包发送手续费交易，跳过入账操作
                        return@forEach
                    }
                    val amountMap = HashMap<String, BigDecimal>()
                    tx.vOut()!!.forEach loop@{ vout ->
                        val addr = UtxoScriptRecipient.single(vout.scriptPubKey()) ?: return@loop

                        val addressInDb = walletXService.checkAddressInDb(map, addr)
                        if (addressInDb) {

                            walletAddressTransactionService.getByHash(it)?.let { tx ->

                                walletAddressTransactionService.refreshConfirmations(tx.id, block.confirmations().toLong())
                                return@forEach
                            }
                            amountMap[addr] = (amountMap[addr] ?: BigDecimal.ZERO) + vout.value()

                        }
                    }

                    amountMap.forEach amountFor@{ (addr, value) ->
                        if (value.compareTo(BigDecimal("0.00000546")) == 0) {

                            return@amountFor
                        }
                        val transaction = Deposit()
                        transaction.amount = value
                        transaction.isUpload = 0
                        transaction.hash = it
                        transaction.address = addr
                        transaction.chainType = chainType
                        transaction.confirmations = block.confirmations().toLong()
                        transaction.confirmTime = Date()
                        walletAddressTransactionService.insert(transaction)

                        map[addr]?.let {
                            if (it.autoCollect == 1) {
                                val walletWaitCollect = WaitCollect()
                                walletWaitCollect.address = transaction.address
                                walletWaitCollect.chainType = transaction.chainType
                                walletWaitCollect.sendFee = 0
                                walletWaitCollectService.save(walletWaitCollect)
                            } else {

                            }
                        }
                    }
                }
                saveForwardProgress(scanHeight)
            }
    }

    override fun synEOS() {
//        
//        
//        val rpc = rpcClient.eosRpc()
//        
//        val waitCollectAddr = cacheService.getAdminAddress(WalletAddressAdminKey.EOS_COLLECT).random().address
//        
//        val res = rpc.getActions(waitCollectAddr, 0, 100)
//        res.actions.forEach {
//
//        }
    }

    override fun synTRX() {
        val api = rpcClient.trxApi()
        val find = PageEntity(BlockHeight())
        find.entity.chainType = ChainType.TRON
        val walletHeight = walletBlockHeightService.findByEntity(find).firstOrNull()
            ?: throw  BizException(ErrorCode.DB_WALLET_HEIGHT_MUST_HAVE)
        val dbHeight = walletHeight.height

        val nodeHeight = TronScanBlockEnvelope.height(api.getNowBlock())

        val scanBackNum = cacheService.getSysConfig(SysConfigKey.TRX_SCAN_BACK).toLongOrNull() ?: 6L

        val startScanHeight = if (nodeHeight - dbHeight < scanBackNum)
            nodeHeight - scanBackNum
        else dbHeight
        if (startScanHeight < nodeHeight)
            for (scanHeight in (startScanHeight + 1)..nodeHeight) {
                val diffHeight = nodeHeight - scanHeight
                val map = walletAddressService.findByType(ChainType.TRON)
                    .map { it.address to it }.toMap()

                val walletToken = Token()
                walletToken.chainType = ChainType.TRON
                val contractMap = walletTokenService.getByBean(walletToken).associateBy { it.tokenAddress }
                TronScanBlockEnvelope.transactions(api.getBlockByNum(scanHeight), scanHeight).let {
                    it.forEach forTransaction@{
                        val txid = it["txID"].textValue()
                        val contractRet = it["ret"]?.get(0)?.get("contractRet")?.asText() ?: "FAIL"
                        if (contractRet != "SUCCESS") return@forTransaction
                        val txidIsSendFee = walletXService.checkTxidIsSendFee(txid)
                        if (txidIsSendFee) {
                            //是本钱包发送手续费交易，跳过入账操作
                            return@forTransaction
                        }

                        //使用节点源数据解析
                        it["raw_data"]["contract"].forEach forContract@{
                            when (it["type"].textValue()) {
                                "TransferContract" -> {
                                    val payment = it.path("parameter").path("value")
                                    val to = payment.path("to_address").takeIf { field -> field.isString }
                                        ?.asString()?.takeIf { address -> address.isNotBlank() }
                                        ?: throw invalidTronDeposit()
                                    val addressInDb = walletXService.checkAddressInDb(map, to)
                                    if (addressInDb) {
                                        val amount = exactNativeTronAmount(payment.path("amount"))

                                        walletAddressTransactionService.getByHash(txid)?.let { tx ->

                                            walletAddressTransactionService.refreshConfirmations(tx.id, diffHeight)
                                            return@forContract
                                        }
                                        val transaction = Deposit()
                                        transaction.amount = amount
                                        transaction.isUpload = 0
                                        transaction.hash = txid
                                        transaction.address = to
                                        transaction.chainType = ChainType.TRON
                                        transaction.confirmations = diffHeight
                                        transaction.confirmTime = Date()
                                        walletAddressTransactionService.insert(transaction)
                                    }
                                    map[to]?.let {
                                        if (it.autoCollect == 1) {

                                            val walletWaitCollect = WaitCollect()
                                            walletWaitCollect.address = to
                                            walletWaitCollect.chainType = ChainType.TRON
                                            walletWaitCollect.sendFee = 0
                                            walletWaitCollectService.save(walletWaitCollect)
                                        } else {

                                        }
                                    }
                                }
                                "TransferAssetContract" -> {
                                    //not to do
                                }
                                "TriggerSmartContract" -> {
                                    val contractAddress = it["parameter"]["value"]["contract_address"].textValue()
                                    val contractInDb =
                                        walletXService.checkAddressInContract(contractMap, contractAddress)
                                    if (contractInDb) {
                                        val data = it["parameter"]["value"]["data"].textValue()
                                        val contract = contractMap.getValue(contractAddress)
                                        val input = api.decodeTransferInput(data)
                                        if (input.pass && input.methodID == "a9059cbb") {
                                            val addressInDb = walletXService.checkAddressInDb(map, input.to)
                                            if (addressInDb) {

                                                val sender = it.path("parameter").path("value").path("owner_address")
                                                    .takeIf { field -> field.isString }?.asString()
                                                    ?: throw TronObservedTokenCredit.unavailable()
                                                val recipient = input.to ?: throw TronObservedTokenCredit.unavailable()
                                                val units = api.observeTokenCredit(
                                                    txid, scanHeight, contractAddress, sender, recipient)
                                                if (units.signum() == 0) return@forContract
                                                val decimals = api.contractDecimals(contractAddress)
                                                val amount = units.toBigDecimal().movePointLeft(decimals)
                                                val symbol = contract.tokenSymbol?.takeIf { name -> name.isNotBlank() }
                                                    ?: throw TronObservedTokenCredit.unavailable()
                                                val existing = walletAddressTransactionService.findByEntity(PageEntity(Deposit().apply {
                                                    hash = txid
                                                    chainType = ChainType.TRON
                                                    address = recipient
                                                    tokenSymbol = symbol
                                                }).apply { size = 2 })
                                                if (existing.totalElements > 1L) throw TronObservedTokenCredit.unavailable()
                                                existing.content.firstOrNull()?.let { earlier ->
                                                    if (earlier.amount?.compareTo(amount) != 0) {
                                                        throw BizException(ErrorCode.API_NETWORK_BUSY.code,
                                                            "Previously recorded TRC-20 amount disagrees with its receipt")
                                                    }
                                                    walletAddressTransactionService.refreshConfirmations(earlier.id, diffHeight)
                                                    return@forContract
                                                }
                                                val transaction = Deposit()
                                                transaction.chainType = ChainType.TRON
                                                transaction.address = recipient
                                                transaction.amount = amount
                                                transaction.confirmTime = Date()
                                                transaction.tokenSymbol = symbol
                                                transaction.isUpload = 0
                                                transaction.hash = txid
                                                transaction.confirmations = diffHeight
                                                walletAddressTransactionService.insert(transaction)


                                                map[input.to!!]?.let {
                                                    if (it.autoCollect == 1) {

                                                        val walletWaitCollect = WaitCollect()
                                                        walletWaitCollect.address = transaction.address
                                                        walletWaitCollect.chainType = transaction.chainType
                                                        walletWaitCollect.tokenSymbol = transaction.tokenSymbol
                                                        walletWaitCollect.sendFee = 0
                                                        walletWaitCollectService.save(walletWaitCollect)
                                                    } else {

                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                walletHeight.height = scanHeight
                walletBlockHeightService.save(walletHeight)
            }
    }

    private fun exactNativeTronAmount(field: JsonNode): BigDecimal {
        val units = field.takeIf { it.isIntegralNumber }?.bigIntegerValue()
        if (units == null || units.signum() <= 0 || units.bitLength() > 63) throw invalidTronDeposit()
        return units.toBigDecimal().movePointLeft(6)
    }

    private fun invalidTronDeposit() =
        BizException(ErrorCode.API_NETWORK_BUSY.code, "Invalid native TRON deposit fields; retry this block")

    override fun synImportAddress() {
        val list = walletWaitImportService.findAll()
        if (list.isEmpty()) return
        val descriptorUrl = walletProperties.bitcoin.descriptorRpcUrl.trim()
        val (descriptors, legacy) = list.partition {
            descriptorUrl.isNotEmpty() && it.chainType == ChainType.BITCOIN
        }
        val executor = Executors.newFixedThreadPool(10)
        try {
            legacy.forEach { row -> executor.execute { importWatchOnlyAddress(row, null) } }
            if (descriptors.isNotEmpty()) {
                // A descriptor wallet permits only one rescan at a time.
                executor.execute { descriptors.forEach { row -> importWatchOnlyAddress(row, descriptorUrl) } }
            }
        } finally {
            executor.shutdown()
            executor.awaitTermination(5, java.util.concurrent.TimeUnit.MINUTES)
        }
    }

    private fun importWatchOnlyAddress(row: WaitImport, descriptorUrl: String?) {
        try {
            val id = checkNotNull(row.id)
            val chain = checkNotNull(row.chainType)
            val address = checkNotNull(row.address)
            check(chain.isNotBlank() && address.isNotBlank())
            if (descriptorUrl == null) {
                UtxoWatchOnlyImport.requireAcknowledged(rpcClient.bitcoinStyleRpc(chain), address)
            } else {
                UtxoWatchOnlyImport.requireDescriptorAcknowledged(descriptorUrl, address)
            }
            walletWaitImportService.deleteById(id)
        } catch (e: Exception) {
            // Keep the pending row, but never log RPC bodies, auth, or the address.
            logger.warn("Watch-only address import still pending for row {} ({})", row.id, e.javaClass.simpleName)
        }
    }

    override fun synDeposit() {
        if (walletProperties.depositDelivery.explicitAckEnabled) return
        val list = walletXService.getDepositTransaction()
        if(list.isNotEmpty()){
            val json = obj.writeValueAsString(list)

            val modes = cacheService.getSysConfig(SysConfigKey.DEPOSIT_NOTIFY_MODE).split(",").toSet()
            modes.forEach {
                when (it) {
                    "post" -> pushComponent.sendMsgToService(json)
                    "rabbitmq" -> pushComponent.sendMsgToMq(json)
                    else -> throw BizException(ErrorCode.NOT_SUPPORT_MODE)
                }
            }
            walletXService.saveUploadedDepositTransaction(list)
        }
    }

    @Autowired
    lateinit var rpcClient: RpcClient

    @Autowired
    lateinit var pushComponent: PushComponent

    @Autowired
    lateinit var walletBlockHeightService: BlockHeightService

    @Autowired
    lateinit var walletAddressService: AddressService

    @Autowired
    lateinit var walletAddressTransactionService: DepositService

    @Autowired
    lateinit var walletWaitCollectService: WaitCollectService

    @Autowired
    lateinit var walletProperties: WalletProperties

    @Autowired
    lateinit var walletXService: WalletXService

    @Autowired
    lateinit var walletTokenService: TokenService

    @Autowired
    lateinit var cacheService: CacheService

    @Autowired
    lateinit var walletWaitImportService: WaitImportService
    private val obj = JsonMapper.builder().build()
}
