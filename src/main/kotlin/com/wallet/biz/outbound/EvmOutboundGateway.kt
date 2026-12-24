package com.wallet.biz.outbound

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.EthRpc
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.utils.AmountUnits
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap
import org.consenlabs.tokencore.wallet.model.ChainType
import org.springframework.stereotype.Service
import org.web3j.protocol.core.DefaultBlockParameterName

/** Wallet-specific legacy EVM pipeline; this does not enable any chain. */
@Service
class EvmOutboundGateway(
    private val rpcClient: RpcClient, private val walletProperties: WalletProperties, private val hsmRequest: HsmRequest,
    private val durable: EvmDurableCoordinator? = null
) {
    class Network internal constructor(val rpc: EthRpc, internal val chainId: BigInteger) : AutoCloseable {
        override fun close() = rpc.shutdown()
    }
    private data class Lane(val chain: BigInteger, val address: String)
    private data class Floor(val next: BigInteger, val uncertain: Boolean)
    // Local serialization only. Persisted idempotency/address reservations are not connected.
    private val floors = ConcurrentHashMap<Lane, Floor>()
    private val locks = Array(128) { Any() }

    fun open(): Network {
        durable?.checkFixtureMode(durableEnabled)
        val expected = EvmOutboundFields.chainId(walletProperties.tokencore.ethereumChainId)
        val client = if (durable?.exposureFixtureMode == true) EthRpc.exposureFixtureLoopback(rpcClient.getETHRpcUrl())
            else rpcClient.ethRpc()
        val network = Network(client, expected)
        return try {
            requireIdentity(network)
            network
        } catch (e: Exception) {
            network.close()
            throw e
        }
    }

    internal val durableEnabled: Boolean get() = walletProperties.operations.durableEvm

    fun withdrawalStatus(authenticatedId: Long?, key: String?): EvmIntentStatus? {
        if (!durableEnabled) throw EvmOutboundFields.invalid("Durable EVM mode is not enabled")
        val authority = EvmSpendAuthority.withdrawal(authenticatedId, key)
        val network = EvmOutboundFields.chainId(walletProperties.tokencore.ethereumChainId)
        val engine = durable ?: throw EvmOutboundFields.unavailable("Durable EVM coordinator is unavailable")
        if (engine.exposureFixtureMode) throw EvmOutboundFields.unavailable("Exposure fixture cannot publish wallet payment status")
        return engine.status(authority, "eip155:$network")
    }

    internal fun queueAuthority(id: Long?, kind: EvmSpendAuthority.QueueKind): EvmSpendAuthority? =
        if (durableEnabled) EvmSpendAuthority.queue(id, kind) else null

    internal fun submit(
        network: Network, from: String, walletCode: String, to: String, amount: BigDecimal,
        gasPriceGwei: Int, gasLimit: Long, data: String?,
        authority: EvmSpendAuthority? = null, dailyMaximum: BigDecimal? = null,
        // All production routes must supply a fresh pending-balance check
        // against the exact intended amounts, including scheduler paths.
        preflight: () -> EvmPendingExposureBalance?
    ): EvmSubmission {
        durable?.checkFixtureMode(durableEnabled)
        val sender = EvmOutboundFields.address(from)
        val destination = EvmOutboundFields.address(to)
        val payload = EvmOutboundFields.data(data)
        val value = AmountUnits.uint256(amount, 18, "amount")
        if (gasPriceGwei <= 0 || gasLimit <= 0) throw EvmOutboundFields.invalid("Gas price and limit must be positive")
        val gasPrice = BigInteger.valueOf(gasPriceGwei.toLong()).multiply(BigInteger.TEN.pow(9))
        fun sign(nonce: BigInteger): EvmSignedEnvelope.Validated {
            requireIdentity(network)
            val signed = hsmRequest.signEthtransaction(
                ChainType.ETHEREUM, network.chainId.toString(), nonce, amount, BigDecimal(gasPriceGwei),
                gasLimit, destination, walletCode, payload
            )
            return EvmSignedEnvelope.validate(
                signed.signedTx, signed.txHash,
                EvmSignedEnvelope.Fields(network.chainId, nonce, sender, destination, value, gasPrice, BigInteger.valueOf(gasLimit), payload)
            )
        }
        fun nonce(): BigInteger {
            requireIdentity(network)
            return pendingNonce(network, sender)
        }
        fun send(envelope: EvmSignedEnvelope.Validated) {
            val reply = network.rpc.ethSendRawTransaction(envelope.raw).send()
            if (reply.hasError() || EvmOutboundFields.hash(reply.result) != envelope.hash) {
                throw EvmOutboundFields.unavailable("Uncertain EVM submission")
            }
        }

        if (durableEnabled) {
            val scoped = authority ?: throw EvmOutboundFields.invalid("Durable EVM submission requires a verified intent identity")
            val engine = durable ?: throw EvmOutboundFields.unavailable("Durable EVM coordinator is unavailable")
            val daily = dailyMaximum?.let {
                if (scoped.purpose != OutboundLedger.Purpose.WITHDRAW || value.signum() <= 0 || payload != "0x") {
                    throw EvmOutboundFields.invalid("Native withdrawal budget does not authorize this transaction")
                }
                DailyOutboundBudget.Limit("native", value, AmountUnits.uint256(it, 18, "daily withdrawal limit"))
            }
            if (engine.exposureFixtureMode) {
                check(network.chainId.toString() == "11155111" && network.rpc.exposureFixtureOnly)
                val plan = EvmExposurePlan.fromTerms(destination,value,gasPrice,BigInteger.valueOf(gasLimit),payload)
                // No actual HSM or node write invokes in the fixture branch.
                // Even an already acknowledged synthetic fixture reference
                // cannot leak as a successful service result.
                engine.executeExposureFixture(scoped,sender,walletCode,plan,daily,::nonce,preflight,
                    ExposureFixtureOutcome.STOP_WITHOUT_SIGNING)
                throw ExposureFixtureStopped()
            }
            return engine.execute(
                scoped, "eip155:${network.chainId}", sender,
                listOf(walletCode, destination, value.toString(), gasPrice.toString(), gasLimit.toString(), payload),
                daily, ::nonce, ::sign, { requireIdentity(network) }, ::send, preflight = { preflight() }
            )
        }
        if (authority != null || dailyMaximum != null) throw EvmOutboundFields.invalid("Durable EVM mode is not enabled")
        val lane = Lane(network.chainId, sender)
        return synchronized(locks[lane.hashCode() and (locks.size - 1)]) {
            val previous = floors[lane]
            if (previous?.uncertain == true) {
                throw EvmOutboundFields.unavailable("Previous EVM submission is unresolved; do not retry the payout")
            }
            preflight()
            val nonce = nonce()
            if (previous != null && nonce < previous.next) {
                throw EvmOutboundFields.unavailable("EVM pending nonce has not caught up with the previous submission")
            }
            val envelope = sign(nonce)
            requireIdentity(network)
            val next = nonce.add(BigInteger.ONE)
            try {
                send(envelope)
                floors[lane] = Floor(next, uncertain = false)
            } catch (_: Exception) {
                floors[lane] = Floor(next, uncertain = true)
                throw EvmOutboundFields.unavailable("EVM submission is uncertain; check the transaction before retrying")
            }
            EvmSubmission(envelope.hash, replay = false)
        }
    }

    private fun requireIdentity(network: Network) {
        if (EvmOutboundFields.chainId(walletProperties.tokencore.ethereumChainId) != network.chainId) {
            throw EvmOutboundFields.unavailable("Configured EVM chain identity changed during the request")
        }
        val observed = try {
            EvmOutboundFields.quantity(network.rpc.handleError(network.rpc.ethChainId().send()).result)
        } catch (_: Exception) {
            throw EvmOutboundFields.unavailable("EVM node chain identity is unavailable")
        }
        if (observed != network.chainId) {
            throw EvmOutboundFields.unavailable("EVM node chain identity does not match the wallet configuration")
        }
    }

    private fun pendingNonce(network: Network, sender: String): BigInteger {
        val response = try {
            network.rpc.handleError(network.rpc.ethGetTransactionCount(sender, DefaultBlockParameterName.PENDING).send())
        } catch (_: Exception) {
            throw EvmOutboundFields.unavailable("EVM pending nonce is unavailable")
        }
        return EvmOutboundFields.nonce(EvmOutboundFields.quantity(response.result))
    }
}
