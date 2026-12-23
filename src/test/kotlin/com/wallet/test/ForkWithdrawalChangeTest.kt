package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SendPo
import com.wallet.biz.outbound.WithdrawalPolicyGuard
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import wf.bitcoin.javabitcoindrpcclient.GenericRpcException

/** Real withdrawal entry and JSON-RPC encoder; loopback stops after observing the unsigned draft. */
class ForkWithdrawalChangeTest {
    private val source = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"
    private val recipient = "1KFHE7w8BhaENAswwryaoccDb6qcT6DbYY"
    private val chainTypes = listOf(ChainType.BITCOINCASH, ChainType.BITCOINSV)

    @Test
    fun `native fork withdrawals keep funding change and calculate fees from selected inputs`() {
        for (chain in chainTypes) {
            Bench(chain, "0.00123", "0.02").use {
                it.observeDraft()
                assertThat(it.inputCount()).isEqualTo(1)
                assertThat(it.outputs()).containsExactly(recipient to "0.00100000", source to "0.00022096")
            }
        }
    }

    @Test
    fun `exact funding creates one output and identical source destination uses one combined output`() {
        Bench(ChainType.BITCOINCASH, "0.00100768").use {
            it.observeDraft()
            assertThat(it.outputs()).containsExactly(recipient to "0.00100000")
        }
        Bench(ChainType.BITCOINSV, "0.00123").use {
            it.observeDraft(to = source)
            assertThat(it.outputs()).containsExactly(source to "0.00122232")
        }
    }

    @Test
    fun `missing fee coverage or subminimum change never becomes an accidental fee`() {
        Bench(ChainType.BITCOINCASH, "0.001").use { it.reject(ErrorCode.INSUFFICIENT_BALANCE) }
        Bench(ChainType.BITCOINSV, "0.001011").use { it.reject(ErrorCode.INSUFFICIENT_BALANCE) }
        Bench(ChainType.BITCOINSV, "0.001011", "0.0001").use {
            it.observeDraft()
            assertThat(it.inputCount()).isEqualTo(2)
            assertThat(it.outputs()).containsExactly(recipient to "0.00100000", source to "0.00009604")
        }
    }

    @Test
    fun `fractional or out of range payment and fractional node input fail before transaction creation`() {
        Bench(ChainType.BITCOINCASH, "0.002").use { it.reject(ErrorCode.ERROR_PARAM, amount = "0.001000001") }
        Bench(ChainType.BITCOINSV, "0.002").use { it.reject(ErrorCode.ERROR_PARAM, amount = "92233720368.54775808") }
        Bench(ChainType.BITCOINCASH, "0.002").use { it.reject(ErrorCode.ERROR_PARAM, feeRate = 0) }
        Bench(ChainType.BITCOINSV, "0.002000001").use { it.reject(ErrorCode.API_NETWORK_BUSY) }
    }

    private inner class Bench(private val chain: String, vararg nodeAmounts: String) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        private val calls = CopyOnWriteArrayList<String>()
        private val signer = mock(HsmXService::class.java) { error("No signing material exists in this fixture") }
        private val stop = "offline fixture stopped after capturing the unsigned draft"
        @Volatile private var draft: JsonNode? = null

        init {
            val utxos = mapper.createArrayNode()
            nodeAmounts.forEachIndexed { index, amount ->
                utxos.addObject().put("confirmations", 6).put("txid", (index + 1).toString(16).padStart(64, '0'))
                    .put("vout", index).put("address", source).put("amount", BigDecimal(amount))
                    .put("scriptPubKey", "76a914" + "01".repeat(20) + "88ac")
            }
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    val method = request["method"].asString()
                    calls += method
                    val response = mapper.createObjectNode()
                    response.set("id", request["id"])
                    when (method) {
                        "listunspent" -> { response.set("result", utxos); response.putNull("error") }
                        "createrawtransaction" -> {
                            draft = request["params"]
                            response.putNull("result")
                            response.putObject("error").put("code", -32000).put("message", stop)
                        }
                        else -> {
                            response.putNull("result")
                            response.putObject("error").put("code", -32601).put("message", "no write methods in the fixture")
                        }
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun inputCount(): Int = checkNotNull(draft)[0].size()

        fun outputs(): List<Pair<String, String>> = checkNotNull(draft)[1].properties().map { (address, amount) ->
            address to amount.asString().toBigDecimal().setScale(8).toPlainString()
        }

        private fun withdraw(amount: String = "0.001", to: String = recipient, feeRate: Int = 4): String =
            WalletXServiceImpl().apply {
                walletProperties = WalletProperties().apply { operations.withdrawEnabled = true }
                withdrawalPolicyGuard = WithdrawalPolicyGuard(mock(WalletChainConfigRepository::class.java),
                    mock(WalletWithdrawConfigRepository::class.java))
                addressService = mock(AddressService::class.java) {
                    listOf(Address().apply { address = source; walletCode = "offline-fixture" })
                }
                hsmRequest = HsmRequest().apply { hsmXService = signer }
                rpcClient = RpcClient().apply {
                    cacheService = mock(CacheService::class.java) { call ->
                        check(call.method.name == "getSysConfig")
                        "http://127.0.0.1:${server.address.port}/"
                    }
                }
            }.send(SendPo().apply {
                from = source; this.to = to; this.amount = BigDecimal(amount)
                this.chain = this@Bench.chain; gas = feeRate
            }, 19, null)

        fun observeDraft(to: String = recipient) {
            assertThat(assertThrows<GenericRpcException> { withdraw(to = to) }.message).contains(stop)
            assertThat(calls).containsExactly("listunspent", "createrawtransaction")
            assertThat(outputs()).isNotEmpty()
            verifyNoInteractions(signer)
        }

        fun reject(code: ErrorCode, amount: String = "0.001", feeRate: Int = 4) {
            assertThat(assertThrows<BizException> { withdraw(amount = amount, feeRate = feeRate) }.code).isEqualTo(code.code)
            assertThat(calls).doesNotContain("createrawtransaction")
            assertThat(draft).isNull()
            verifyNoInteractions(signer)
        }

        override fun close() = server.stop(0)
    }
}
