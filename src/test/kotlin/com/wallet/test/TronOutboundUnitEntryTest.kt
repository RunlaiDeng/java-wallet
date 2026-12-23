package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.dict.AddressAdminKey
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SendPo
import com.wallet.biz.handler.service.impl.CollectServiceImpl
import com.wallet.biz.handler.service.impl.SendFeeServiceImpl
import com.wallet.biz.outbound.WithdrawalPolicyGuard
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.TokenService
import com.wallet.biz.service.WaitCollectService
import com.wallet.biz.utils.TRONUtils
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.AddressAdmin
import com.wallet.entity.domain.Token
import com.wallet.entity.domain.WaitCollect
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.springframework.web.client.RestTemplate
import tools.jackson.databind.json.JsonMapper

/** Actual outbound service entry points; only read-only, loopback fixture responses; signer never runs. */
class TronOutboundUnitEntryTest {
    private val from = "TM1zzNDZD2DPASbKcgdVoTYhfmYgtfwx9R"
    private val recipient = "TBP6KjWwt7QDFtGbeadGRmDELaBTSK7bJo"
    private val contract = "TG3XXyExBkPp9nzdajDZsozEu4BkaSJozs"

    @Test
    fun `TRX amount must be exact positive sun up to int64 before signer`() {
        Bench().use { b ->
            for (amount in listOf("0.0000001", "1.0000001", "9223372036854.775808")) {
                b.expectRejected { b.withdraw(amount) }
                assertThat(b.calls).isEmpty()
            }
            assertThat(assertThrows<IllegalStateException> { b.withdraw("9223372036854.775807") })
                .isSameAs(b.noSigner)
            assertThat(b.hsmCalls.get()).isEqualTo(1)
            assertThat(b.calls).isEmpty()
        }
    }

    @Test
    fun `TRC20 checks precision range and fee budget before requesting signing material`() {
        Bench().use { b ->
            for (amount in listOf("0.0000001", "9223372036854.775808")) {
                b.expectRejected { b.withdraw(amount, tokenTransfer = true) }
            }
            assertThat(b.calls).containsOnly("decimals()")
        }
        for (fee in listOf<Long?>(null, 0L, -1L, 15_000_000_001L)) Bench(fee = fee).use { b ->
            b.expectRejected { b.withdraw("1", tokenTransfer = true) }
            assertThat(b.calls).isEmpty()
        }
        Bench(decimals = "100").use { b ->
            b.expectRejected(ErrorCode.API_NETWORK_BUSY) { b.withdraw("1", tokenTransfer = true) }
            assertThat(b.calls).containsExactly("decimals()")
        }
    }

    @Test
    fun `uncertain native balance never becomes a funding amount or deletes collection work`() {
        Bench(balanceReply = "{}").use { b ->
            b.expectRejected(ErrorCode.API_NETWORK_BUSY) { b.fund() }
            assertThat(b.calls).containsExactly("account")
            b.expectRejected(ErrorCode.API_NETWORK_BUSY) { b.collect() }
            assertThat(b.calls).containsExactly("account", "account")
            assertThat(b.queueWrites.get()).isZero()
        }
    }

    @Test
    fun `fee funding rejects an amount too large for the durable recorded int`() {
        Bench(fee = Int.MAX_VALUE.toLong() + 1L).use { b ->
            b.expectRejected { b.fund() }
            assertThat(b.calls).isEmpty()
            assertThat(b.queueWrites.get()).isZero()
        }
    }

    @Test
    fun `native or unready rows do not trigger unused token spending checks`() {
        Bench(fee = null, nativeToken = true).use { b ->
            b.fund()
            assertThat(b.calls).isEmpty()
            assertThat(b.queueWrites.get()).isZero()
            assertThat(b.hsmCalls.get()).isZero()
        }
        Bench(fee = null).use { b ->
            b.collectToken()
            assertThat(b.calls).isEmpty()
            assertThat(b.queueWrites.get()).isZero()
            assertThat(b.hsmCalls.get()).isZero()
        }
    }

    private inner class Bench(fee: Long? = 1_000_000L, decimals: String = "6",
                              balanceReply: String = """{"address":"$from","balance":1}""",
                              nativeToken: Boolean = false) : AutoCloseable {
        private val rpcFixture = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        val hsmCalls = AtomicInteger()
        val noSigner = IllegalStateException("No signing material exists in this offline fixture")
        val calls = CopyOnWriteArrayList<String>()
        val queueWrites = AtomicInteger()
        private val rpc = RpcClient().apply {
            cacheService = mock(CacheService::class.java) { call ->
                when (call.method.name) {
                    "getSysConfig" -> "http://127.0.0.1:${rpcFixture.address.port}/".trimEnd('/')
                    "getAdminAddress" -> listOf(AddressAdmin().apply {
                        check(call.getArgument<AddressAdminKey>(0) == AddressAdminKey.TRON_GAS)
                        address = from; walletCode = "fixture-only"
                    })
                    "getWalletToken" -> token
                    else -> error("Unexpected cache method ${call.method.name}")
                }
            }
            restTemplate = RestTemplate()
        }
        private val hsm = HsmRequest().apply {
            hsmXService = mock(HsmXService::class.java) { invocation ->
                check(invocation.method.name == "exportWallet")
                hsmCalls.incrementAndGet()
                throw noSigner
            }
        }
        private val token = Token().apply {
            tokenSymbol = "FIXTURE"; chainType = ChainType.TRON; tokenAddress = if (nativeToken) null else contract
            gasLimit = fee; minCollect = BigDecimal("0.01")
        }
        private val addressDao = mock(AddressService::class.java) {
            listOf(Address().apply { address = from; walletCode = "fixture-only" })
        }
        private val tokens = mock(TokenService::class.java) { listOf(token) }
        private val queues = mock(WaitCollectService::class.java) { call ->
            when (call.method.name) {
                "getByBean" -> listOf(WaitCollect().apply { address = from; sendFee = 0; chainType = ChainType.TRON })
                else -> { queueWrites.incrementAndGet(); null }
            }
        }

        init {
            rpcFixture.createContext("/") { exchange ->
                exchange.use {
                    val path = exchange.requestURI.path
                    val reply = when (path) {
                        "/wallet/getaccount" -> balanceReply.also { calls += "account" }
                        "/wallet/triggerconstantcontract" -> {
                            val selector = mapper.readTree(exchange.requestBody.readAllBytes())["function_selector"].asString()
                            calls += selector
                            val value = if (selector == "decimals()") decimals else "1"
                            """{"result":{"result":true},"constant_result":["${value.padStart(64, '0')}"]}"""
                        }
                        else -> { calls += "blocked:$path"; error("No write route exists in this fixture") }
                    }.toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, reply.size.toLong())
                    exchange.responseBody.write(reply)
                }
            }
            rpcFixture.start()
        }

        fun withdraw(amount: String, tokenTransfer: Boolean = false): String = WalletXServiceImpl().apply {
            walletProperties = WalletProperties().apply { operations.withdrawEnabled = true }
            withdrawalPolicyGuard = WithdrawalPolicyGuard(mock(WalletChainConfigRepository::class.java),
                mock(WalletWithdrawConfigRepository::class.java))
            addressService = addressDao
            hsmRequest = hsm
            rpcClient = rpc
            walletTokenService = tokens
        }.send(SendPo().apply {
            from = this@TronOutboundUnitEntryTest.from
            to = recipient
            chain = ChainType.TRON
            this.amount = BigDecimal(amount)
            if (tokenTransfer) symbol = "FIXTURE"
        }, 19, null)

        fun fund() = SendFeeServiceImpl().apply {
            rpcClient = rpc; hsmRequest = hsm; tokenService = tokens; waitCollectService = queues
            cacheService = rpc.cacheService; tronUtils = TRONUtils().apply { rpcClient = rpc }
        }.sendFeeTRX()

        private fun collector() = CollectServiceImpl().apply {
            rpcClient = rpc; hsmRequest = hsm; walletTokenService = tokens; waitCollectService = queues
            cacheService = rpc.cacheService; tronUtils = TRONUtils().apply { rpcClient = rpc }
            addressService = addressDao
        }

        fun collect() = collector().collectTRX()

        fun collectToken() = collector().collectTRC()

        fun expectRejected(code: ErrorCode = ErrorCode.ERROR_PARAM, run: () -> Unit) {
            assertThat(assertThrows<BizException>(executable = run).code).isEqualTo(code.code)
            assertThat(hsmCalls.get()).isZero()
        }

        override fun close() = rpcFixture.stop(0)
    }
}
