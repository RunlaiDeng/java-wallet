package com.wallet.biz.token

import com.wallet.biz.config.WalletAddressPolicy
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.outbound.LegacyForkOutboundSafety
import com.wallet.biz.observation.OsmosisNativeObservation
import com.wallet.biz.observation.SolanaNativeObservation
import org.consenlabs.tokencore.wallet.model.ChainType
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

/** Inventory of declared backend routes. Deliberately makes no node queries or custody checks. */
@Service
class WalletRouteInventory(
    private val catalog: TokenCatalogService,
    private val wallet: WalletProperties,
    private val osmosisObservation: OsmosisNativeObservation,
    private val solanaObservation: SolanaNativeObservation,
    @Value("\${wallet.scheduler.enabled:false}") schedulerBooleanProperty: Boolean,
    @Value("\${wallet.scheduler.enabled:false}") schedulerLiteralProperty: String
) {
    // Keep existing Boolean binding/validation, but reflect the scheduler's
    // @ConditionalOnProperty(havingValue = "true") literal startup gate.
    private val schedulerStartupSwitchOn =
        schedulerBooleanProperty && schedulerLiteralProperty.equals("true", ignoreCase = true)

    fun snapshot(): CapabilitySnapshot {
        val registered = catalog.snapshot().symbolsByChain
        val chains = (knownIdentifiers + registered.keys).sorted().map { chain ->
            val bitcoin = chain == ChainType.BITCOIN
            val queryRoute = chain in chainQueryRoutes
            ChainCapability(
                chain = chain,
                catalogSymbols = registered[chain]?.toList() ?: emptyList(),
                addressCreationRoute = WalletAddressPolicy.hasLegacyChainRoute(chain),
                chainBalanceRoute = queryRoute,
                chainTransactionHashRoute = queryRoute,
                chainFeeRecommendationRoute = queryRoute,
                // Dedicated fixed-network test read, not generic Cosmos support.
                osmosisNativeBalanceObservation = if (chain == ChainType.COSMOS) osmosisObservation.capability()
                    else OsmosisNativeObservation.Capability.NOT_APPLICABLE,
                // This dedicated nonproduction route does not change the legacy balance API.
                solanaNativeBalanceObservation = if (chain == ChainType.SOLANA) solanaObservation.capability()
                    else SolanaNativeObservation.Capability.NOT_APPLICABLE,
                nativeWithdrawalRoute = chain in nativeWithdrawalRoutes && !LegacyForkOutboundSafety.isBlocked(chain),
                legacyForkOutboundSafety = if (LegacyForkOutboundSafety.isBlocked(chain))
                    LegacyForkOutboundStatus.LEGACY_NODE_SIGNING_BLOCKED else LegacyForkOutboundStatus.NOT_APPLICABLE,
                // This is an inventory of the backend implementation, not an
                // SDK feature flag. A future SDK pin alone cannot enable it.
                bchNativePaymentAdapter = if (chain == ChainType.BITCOINCASH)
                    BchNativePaymentAdapter.LEGACY_NODE_SIGNING_DISABLED_TYPED_ADAPTER_NOT_INTEGRATED
                else BchNativePaymentAdapter.NOT_APPLICABLE,
                tokenWithdrawalRoute = when (chain) {
                    ChainType.BITCOIN -> TokenWithdrawalRoute.OMNI_ROUTE_DECLARED
                    ChainType.ETHEREUM -> TokenWithdrawalRoute.ERC20_ROUTE_DECLARED
                    ChainType.TRON -> TokenWithdrawalRoute.TRC20_ROUTE_DECLARED
                    else -> TokenWithdrawalRoute.NONE
                },
                nativeDepositScan = when {
                    chain == ChainType.ETHEREUM || chain == ChainType.TRON -> NativeDepositScan.SCHEDULER_STAGE_DECLARED
                    chain in utxoChains -> NativeDepositScan.IMPLEMENTED_NOT_SCHEDULED
                    else -> NativeDepositScan.NONE
                },
                tokenDepositScan = when (chain) {
                    ChainType.BITCOIN -> TokenDepositScan.OMNI_STAGE_DECLARED
                    ChainType.ETHEREUM -> TokenDepositScan.ERC20_STAGE_DECLARED
                    ChainType.TRON -> TokenDepositScan.TRC20_STAGE_DECLARED
                    else -> TokenDepositScan.NONE
                },
                watchOnlyImport = when {
                    bitcoin -> WatchOnlyImport.LEGACY_RPC_OR_OPT_IN_DESCRIPTOR
                    chain in utxoChains -> WatchOnlyImport.LEGACY_RPC
                    else -> WatchOnlyImport.NONE
                },
                descriptorImportSelected = bitcoin && wallet.bitcoin.descriptorRpcUrl.isNotBlank()
            )
        }
        return CapabilitySnapshot(
            liveVerification = "NOT_PERFORMED",
            schedulerStartupSwitchOn = schedulerStartupSwitchOn,
            withdrawalGlobalSwitchOn = wallet.operations.withdrawEnabled,
            chains = chains
        )
    }

    data class CapabilitySnapshot(
        val liveVerification: String,
        val schedulerStartupSwitchOn: Boolean,
        val withdrawalGlobalSwitchOn: Boolean,
        val chains: List<ChainCapability>
    )

    data class ChainCapability(
        val chain: String,
        val catalogSymbols: List<String>,
        val addressCreationRoute: Boolean,
        val chainBalanceRoute: Boolean,
        val chainTransactionHashRoute: Boolean,
        val chainFeeRecommendationRoute: Boolean,
        val osmosisNativeBalanceObservation: OsmosisNativeObservation.Capability,
        val solanaNativeBalanceObservation: SolanaNativeObservation.Capability,
        val nativeWithdrawalRoute: Boolean,
        val legacyForkOutboundSafety: LegacyForkOutboundStatus,
        val bchNativePaymentAdapter: BchNativePaymentAdapter,
        val tokenWithdrawalRoute: TokenWithdrawalRoute,
        val nativeDepositScan: NativeDepositScan,
        val tokenDepositScan: TokenDepositScan,
        val watchOnlyImport: WatchOnlyImport,
        val descriptorImportSelected: Boolean
    )

    enum class LegacyForkOutboundStatus { LEGACY_NODE_SIGNING_BLOCKED, NOT_APPLICABLE }
    enum class BchNativePaymentAdapter { LEGACY_NODE_SIGNING_DISABLED_TYPED_ADAPTER_NOT_INTEGRATED, NOT_APPLICABLE }
    enum class NativeDepositScan { SCHEDULER_STAGE_DECLARED, IMPLEMENTED_NOT_SCHEDULED, NONE }
    enum class TokenDepositScan { OMNI_STAGE_DECLARED, ERC20_STAGE_DECLARED, TRC20_STAGE_DECLARED, NONE }
    enum class TokenWithdrawalRoute { OMNI_ROUTE_DECLARED, ERC20_ROUTE_DECLARED, TRC20_ROUTE_DECLARED, NONE }
    enum class WatchOnlyImport { LEGACY_RPC_OR_OPT_IN_DESCRIPTOR, LEGACY_RPC, NONE }

    private companion object {
        val utxoChains = setOf(
            ChainType.BITCOIN, ChainType.BITCOINCASH, ChainType.BITCOINSV, ChainType.LITECOIN,
            ChainType.DASH, ChainType.DOGECOIN
        )
        // Names from the pinned core, additional staged optional modules, and
        // the legacy wallet. Inclusion here does NOT assert those modules are linked.
        val knownIdentifiers = utxoChains + setOf(
            ChainType.ETHEREUM, ChainType.TRON, ChainType.EOS, ChainType.FILECOIN,
            ChainType.SOLANA, ChainType.COSMOS, ChainType.XRP, ChainType.APTOS,
            ChainType.SUI, ChainType.STELLAR, ChainType.NEAR, ChainType.POLKADOT_ASSET_HUB,
            "TON", "CARDANO"
        )
        val chainQueryRoutes = setOf(ChainType.BITCOIN, ChainType.ETHEREUM)
        val nativeWithdrawalRoutes = utxoChains + setOf(ChainType.ETHEREUM, ChainType.TRON)
    }
}
