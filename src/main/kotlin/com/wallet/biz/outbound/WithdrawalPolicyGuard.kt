package com.wallet.biz.outbound

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.math.BigDecimal
import org.consenlabs.tokencore.wallet.model.ChainType
import org.springframework.stereotype.Component

/** Resolve a native budget only for an explicit, durable and bounded withdrawal. */
@Component
class WithdrawalPolicyGuard(
    private val chains: WalletChainConfigRepository,
    private val policies: WalletWithdrawConfigRepository
) {
    fun requireAllowed(
        chain: String?, symbol: String?, amount: BigDecimal, callData: String?, durableEvm: Boolean = false
    ): BigDecimal? {
        val network = requireKnownChain(chain)
        LegacyForkOutboundSafety.requireAllowed(network)
        chains.findByChain(network)?.let { chainPolicy ->
            if (chainPolicy.enabled != true || chainPolicy.withdrawEnabled != true) {
                throw blocked("Withdrawals are disabled for this chain")
            }
        }
        // A deployment that explicitly enabled the global flag and never set a
        // withdrawal policy keeps the original behavior. A present, incomplete
        // policy is not treated as an absent policy.
        val policy = policies.findByChain(network) ?: return null
        if (policy.withdrawEnabled != true) throw blocked("Withdrawals are disabled by the configured policy")
        if (policy.manualReviewEnabled != false) {
            throw blocked("The configured approval workflow is required but not available")
        }
        val daily = readCap(policy.dailyWithdrawLimit)
        if (daily.signum() > 0 && (!durableEvm || network != ChainType.ETHEREUM)) {
            throw blocked("The configured daily limit requires durable accounting that is not enabled")
        }
        val nativeMax = readCap(policy.maxAutoWithdrawAmount)
        if (nativeMax.signum() > 0 || daily.signum() > 0) {
            if (symbol != null) throw blocked("A native-coin limit cannot authorize a token withdrawal")
            if (callData != null && callData.isNotEmpty() && callData != "0x") {
                throw blocked("A native-coin limit cannot authorize contract call data")
            }
            if (nativeMax.signum() > 0 && amount > nativeMax) throw blocked("Withdrawal exceeds the configured native-coin amount limit")
            if (daily.signum() > 0 && amount > daily) throw blocked("Withdrawal exceeds the configured native-coin daily limit")
        }
        return daily.takeIf { it.signum() > 0 }
    }

    private fun readCap(value: String?): BigDecimal = try {
        parseCap(value)
    } catch (_: BizException) {
        throw blocked("Withdrawal policy contains an invalid or missing amount limit")
    }

    companion object {
        private val knownChains = setOf(
            ChainType.ETHEREUM, ChainType.TRON, ChainType.BITCOIN, ChainType.DASH, ChainType.LITECOIN,
            ChainType.BITCOINCASH, ChainType.BITCOINSV, ChainType.DOGECOIN
        )
        private val decimal = Regex("[0-9]{1,45}(\\.[0-9]{1,18})?")

        internal fun parseCap(value: String?): BigDecimal {
            if (value == null || value.length > 64 || !decimal.matches(value)) {
                throw BizException(ErrorCode.ERROR_PARAM.code, "Withdrawal limits must be exact nonnegative decimals")
            }
            return value.toBigDecimal()
        }

        internal fun requireKnownChain(value: String?): String {
            if (value == null || value !in knownChains) throw BizException(ErrorCode.NO_THIS_CHAIN_TYPE)
            return value
        }

        private fun blocked(message: String) = BizException(ErrorCode.WITHDRAW_POLICY_BLOCKED.code, message)
    }
}
