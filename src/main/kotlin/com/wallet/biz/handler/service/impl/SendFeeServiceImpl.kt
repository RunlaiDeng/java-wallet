package com.wallet.biz.handler.service.impl

import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.AddressAdminKey
import com.wallet.biz.dict.WithType
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.KeyType
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.EvmOutboundGateway
import com.wallet.biz.outbound.EvmSpendAuthority
import com.wallet.biz.outbound.EvmPendingExposureBalance
import com.wallet.biz.outbound.TronDurableGateway
import com.wallet.biz.outbound.TronSubmissionJournal
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.TokenService
import com.wallet.biz.xservice.WalletXService
import com.wallet.biz.handler.service.SendFeeService
import com.wallet.biz.service.WaitCollectService
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.utils.EvmWithdrawalBudget
import com.wallet.biz.utils.TRONUtils
import com.wallet.biz.utils.TronSpendUnits
import com.wallet.entity.domain.Token
import com.wallet.entity.domain.WaitCollect
import org.consenlabs.tokencore.wallet.model.ChainType
import org.springframework.beans.factory.annotation.Autowired
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.lang.Exception
import java.math.BigDecimal

/** 
 * Created by pie on 2020/6/29 16: 20. 
 */
@Service
class SendFeeServiceImpl : SendFeeService{

    override fun sendFeeETH() = evmOutbound.open().use { network ->
        val tokens = tokenService.getByBean(Token().apply { chainType = ChainType.ETHEREUM })
        tokens.forEach { token ->
            val pending = WaitCollect().apply { chainType = ChainType.ETHEREUM; tokenSymbol = token.tokenSymbol }
            waitCollectService.getByBean(pending).forEach fund@{ row ->
                if (row.sendFee != 0) return@fund
                val gasPrice = rpcClient.getGasPrice(network.rpc)
                val gasLimit = token.gasLimit
                    ?: throw BizException(ErrorCode.ERROR_PARAM.code, "Token gas limit must be configured")
                val count = waitCollectService.getByBean(WaitCollect().apply {
                    address = row.address
                    chainType = row.chainType
                }).size
                if (count <= 0) return@fund
                if (evmOutbound.durableEnabled && count != 1) {
                    throw BizException(ErrorCode.WITHDRAW_POLICY_BLOCKED.code, "Durable EVM fee funding requires an unambiguous queue row")
                }
                val required = EvmWithdrawalBudget.maximumFeeWei(gasPrice, gasLimit).multiply(count.toBigInteger())
                val recipientBalance = ethUtils.getBalanceWei(network.rpc, row.address)
                if (recipientBalance < required) {
                    val amount = required.subtract(recipientBalance).toBigDecimal().movePointLeft(18)
                    val source = cacheService.getAdminAddress(AddressAdminKey.ETH_GAS).firstOrNull()
                        ?: throw BizException(ErrorCode.ADDRESS_NOT_FOUND)
                    EvmWithdrawalBudget.requireNative(amount, ethUtils.getBalanceWei(network.rpc, source.address), gasPrice, 21000L)
                    val result = evmOutbound.submit(
                        network, source.address, source.walletCode, row.address, amount, gasPrice, 21000L, null,
                        evmOutbound.queueAuthority(row.id, EvmSpendAuthority.QueueKind.FUND_FEES),
                        preflight = {
                            val fresh = ethUtils.getBalanceWei(network.rpc, source.address)
                            EvmWithdrawalBudget.requireNative(amount, fresh, gasPrice, 21000L)
                            EvmPendingExposureBalance(fresh)
                        }
                    )
                    if (!result.replay) walletXService.saveWithReocord(amount, result.hash, row.address, source.address, WithType.SEND_FEE, ChainType.ETHEREUM, "")
                }
                row.sendFee = 1
                row.sendFeeGasPrice = gasPrice
                waitCollectService.save(row)
            }
        }
    }

    override fun sendFeeTRX() {
        
        
        val api = rpcClient.trxApi()
        val walletToken = Token()
        walletToken.chainType = ChainType.TRON
        
        tokenService.getByBean(walletToken).filter { !it.tokenAddress.isNullOrBlank() }.forEach { token ->
            val walletWaitCollect = WaitCollect()
            walletWaitCollect.chainType = ChainType.TRON
            walletWaitCollect.tokenSymbol = token.tokenSymbol
            
            val list = waitCollectService.getByBean(walletWaitCollect)
            list.forEach loop@{
                if (it.sendFee == 0) {
                    val authority = if (durableTron) TronSubmissionJournal.Authority.scheduled(TronSubmissionJournal.Kind.FUND_FEES, it.id) else null
                    val previous = authority?.let { tronOutbound.status(it) }
                    if (previous != null && previous.phase != "BROADCAST_ACKNOWLEDGED") return@loop
                    val storedFee = TronSpendUnits.queueFeeTarget(token.gasLimit)
                    val fee = storedFee.toLong()
                    val sendAddrAdmin =
                        cacheService.getAdminAddress(AddressAdminKey.TRON_GAS).firstOrNull()
                            ?: throw BizException(
                                ErrorCode.ADDRESS_NOT_FOUND
                            )
                    val balance = api.accountBalanceSun(it.address)
                    if (balance < fee) {
                        if (authority != null) {
                            if (previous != null) return@loop
                            val amount = fee - balance
                            try {
                                tronOutbound.submit(authority, sendAddrAdmin.address, it.address, null, amount, null,
                                    { hsmRequest.exportWallet(sendAddrAdmin.walletCode, KeyType.PRIVATE) }) { hash ->
                                        walletXService.saveWithReocord(BigDecimal.valueOf(amount, TronSpendUnits.SUN_DECIMALS),
                                            hash, it.address, sendAddrAdmin.address, WithType.SEND_FEE, ChainType.TRON, "")
                                    }
                            } catch (e: BizException) {
                                tronLog.warn("Durable TRON fee funding row {} needs review: {}", it.id, e.msg)
                            }
                            // A node acknowledgement is not the destination's observed balance.
                            // Next run must independently observe enough balance before triggering collection.
                            return@loop
                        }
                        val privateKey = hsmRequest.exportWallet(sendAddrAdmin.walletCode, KeyType.PRIVATE)
                        val reduceBalance = fee - balance

                        val node = api.easyTransferByPrivate(privateKey, it.address, reduceBalance)

                        val txid = node["transaction"]["txID"].textValue()
                        val realAmount = BigDecimal(reduceBalance).divide(BigDecimal.TEN.pow(6))
                        walletXService.saveWithReocord(
                            realAmount,
                            txid,
                            it.address,
                            sendAddrAdmin.address,
                            WithType.SEND_FEE,
                            ChainType.TRON,
                            ""
                        )

                    }
                    it.sendFee = 1
                    it.sendFeeGasPrice = storedFee
                    
                    waitCollectService.save(it)
                }
            }
        }
    }

    @Autowired
    lateinit var evmOutbound: EvmOutboundGateway
    @Autowired
    lateinit var tronOutbound: TronDurableGateway
    private val tronLog = LoggerFactory.getLogger(SendFeeServiceImpl::class.java)
    private val durableTron: Boolean get() = this::tronOutbound.isInitialized && tronOutbound.enabled

    @Autowired
    lateinit var walletXService: WalletXService
    @Autowired
    lateinit var hsmRequest: HsmRequest
    @Autowired
    lateinit var rpcClient: RpcClient
    @Autowired
    lateinit var tokenService: TokenService
    @Autowired
    lateinit var waitCollectService: WaitCollectService
    @Autowired
    lateinit var cacheService: CacheService
    @Autowired
    lateinit var ethUtils: ETHUtils
    @Autowired
    lateinit var tronUtils: TRONUtils

}
