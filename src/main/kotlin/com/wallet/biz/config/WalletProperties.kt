package com.wallet.biz.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "wallet")
data class WalletProperties(
    var signing: SigningProps = SigningProps(),
    var externalSigner: ExternalSignerProps = ExternalSignerProps(),
    var tokencore: TokencoreProps = TokencoreProps(),
    var cors: CorsProps = CorsProps(),
    var operations: OperationsProps = OperationsProps(),
    var depositDelivery: DepositDeliveryProps = DepositDeliveryProps(),
    var bitcoin: BitcoinProps = BitcoinProps(),
    var osmosisObservation: OsmosisObservationProps = OsmosisObservationProps(),
    var solanaObservation: SolanaObservationProps = SolanaObservationProps(),
    var filecoinObservation: FilecoinObservationProps = FilecoinObservationProps()
) {
    data class BitcoinProps(var descriptorRpcUrl: String = "")

    /** Dedicated Osmosis testnet native-balance lookup; never selects a signer or wallet. */
    data class OsmosisObservationProps(
        var enabled: Boolean = false,
        var lcdUrl: String = "",
        var expectedChainId: String = ""
    )

    /** Nonproduction, read-only observations. Never selects a signer, scheduler or chain wallet. */
    data class SolanaObservationProps(
        var enabled: Boolean = false,
        var cluster: String = "",
        var rpcUrl: String = "",
        var expectedGenesisHash: String = ""
    )

    /** Fixed Calibration native actor balance research; no wallet or payment access. */
    data class FilecoinObservationProps(
        var enabled: Boolean = false,
        var rpcUrl: String = "",
        var expectedNetworkName: String = "",
        var expectedChainId: String = ""
    )

    data class DepositDeliveryProps(var consumerId: Long = 0) {
        val explicitAckEnabled: Boolean get() = consumerId > 0
    }

    data class CorsProps(var allowedOrigins: List<String> = emptyList())
    data class OperationsProps(
        var autoCreateHotAddresses: Boolean = false,
        var withdrawEnabled: Boolean = false,
        var keyExportEnabled: Boolean = false,
        var withdrawPolicyAdminUserIds: Set<Long> = emptySet(),
        var durableEvm: Boolean = false,
        var durableTron: Boolean = false,
        var tronGenesisBlockId: String = "",
        var evmReceiptObservation: Boolean = false,
        var evmReceiptConfirmationTarget: Int = 12
    )
    data class SigningProps(
        /** Default when wallet_chain_config.signing_backend is null */
        var defaultBackend: String = "TOKENCORE"
    )

    data class ExternalSignerProps(
        var baseUrl: String = "",
        var connectTimeoutMs: Int = 5000,
        var readTimeoutMs: Int = 30000,
        var allowLocalFallback: Boolean = false
    )

    /** Chain id strings passed to tokencore signTransaction (mainnet vs testnet). */
    data class TokencoreProps(
        var ethereumChainId: String = "1",
        var bitcoinChainId: String = "0"
    )
}
