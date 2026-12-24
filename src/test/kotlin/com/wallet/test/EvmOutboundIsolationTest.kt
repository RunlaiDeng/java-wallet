package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SignEthereumPo
import com.wallet.biz.outbound.EvmOutboundGateway
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.signing.ChainSigningService
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.transaction.TxSignResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.springframework.web.client.RestClient
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.utils.Numeric
import tools.jackson.databind.json.JsonMapper

/** The local fixture does not have a chain, provider, live signer, or broadcaster. */
class EvmOutboundIsolationTest {
    private val mapper = JsonMapper.builder().build()
    private val key = Credentials.create("02".repeat(32))
    private val recipient = "0x0000000000000000000000000000000000000002"

    @Test
    fun `chain identity change after a valid synthetic signature never reaches the writer`() {
        Harness(changeAfterSigner = true).use {
            assertThat(assertThrows<BizException> { it.trySend() }.message).contains("identity")
            assertThat(it.signatures.get()).isEqualTo(1)
            assertThat(it.calls).doesNotContain("eth_sendRawTransaction")
        }
    }

    @Test
    fun `ambiguous simulated response keeps the account blocked even when its pending nonce advances`() {
        Harness(changeAfterSigner = false).use {
            assertThat(assertThrows<BizException> { it.trySend() }.message).contains("uncertain")
            assertThat(assertThrows<BizException> { it.trySend() }.message).contains("unresolved")
            assertThat(it.signatures.get()).isEqualTo(1)
            assertThat(it.calls.count { name -> name == "eth_sendRawTransaction" }).isEqualTo(1)
            assertThat(it.calls.count { name -> name == "eth_getTransactionCount" }).isEqualTo(1)
        }
    }

    @Test
    fun `two concurrent calls on one account cannot sign the same pending nonce`() {
        Harness(changeAfterSigner = false, acceptSyntheticWrite = true).use { b ->
            val workers = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            try {
                val attempts = List(2) {
                    workers.submit(Callable {
                        check(start.await(5, TimeUnit.SECONDS))
                        try {
                            b.trySend()
                            true
                        } catch (e: BizException) {
                            assertThat(e.message).contains("caught up")
                            false
                        }
                    })
                }
                start.countDown()
                assertThat(attempts.map { it.get(15, TimeUnit.SECONDS) }).containsExactlyInAnyOrder(true, false)
                assertThat(b.signatures.get()).isEqualTo(1)
                assertThat(b.calls.count { it == "eth_sendRawTransaction" }).isEqualTo(1)
            } finally {
                workers.shutdownNow()
            }
        }
    }

    private inner class Harness(
        private val changeAfterSigner: Boolean, private val acceptSyntheticWrite: Boolean = false
    ) : AutoCloseable {
        val calls = CopyOnWriteArrayList<String>()
        val signatures = AtomicInteger()
        private val checks = AtomicInteger()
        private val failure = AtomicReference<Throwable>()
        private val fixture = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val props = WalletProperties().apply { tokencore.ethereumChainId = "11155111" }
        private val rpc = RpcClient().apply {
            cacheService = mock(CacheService::class.java) { "http://127.0.0.1:${fixture.address.port}/" }
        }
        private val hsm = mock(HsmXService::class.java) { invocation ->
            signatures.incrementAndGet()
            val sign = invocation.getArgument<SignEthereumPo>(0)
            val transaction = RawTransaction.createEtherTransaction(
                sign.nonce, sign.gasPrice!!.movePointRight(9).toBigIntegerExact(),
                sign.gasLimit!!.toBigInteger(), sign.toAddress, sign.amount!!.movePointRight(18).toBigIntegerExact()
            )
            TxSignResult().also {
                it.signedTx = Numeric.toHexString(TransactionEncoder.signMessage(transaction, sign.chainId!!.toLong(), key))
            }
        }
        private val gateway = EvmOutboundGateway(rpc, props, HsmRequest().apply {
            chainSigningService = ChainSigningService(hsm, mock(WalletChainConfigRepository::class.java), props, mapper, RestClient.create())
        })

        init {
            fixture.createContext("/") { exchange ->
                exchange.use {
                    try {
                        val query = mapper.readTree(exchange.requestBody.bufferedReader().readText())
                        val method = query.get("method").asString()
                        val id = query.get("id").asLong()
                        calls.add(method)
                        val body = when (method) {
                            "eth_chainId" -> {
                                val c = if (checks.incrementAndGet() >= 4 && changeAfterSigner) "0x1" else "0xaa36a7"
                                """{"jsonrpc":"2.0","id":$id,"result":"$c"}"""
                            }
                            "eth_getTransactionCount" -> {
                                val n = if (!acceptSyntheticWrite && calls.contains("eth_sendRawTransaction")) "0x100000002" else "0x100000001"
                                """{"jsonrpc":"2.0","id":$id,"result":"$n"}"""
                            }
                            // Pure local responses only; the fixture has no blockchain.
                            "eth_sendRawTransaction" -> if (acceptSyntheticWrite) {
                                val hash = Numeric.toHexString(Hash.sha3(Numeric.hexStringToByteArray(query.get("params").get(0).asString())))
                                """{"jsonrpc":"2.0","id":$id,"result":"$hash"}"""
                            } else {
                                """{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"Synthetic ambiguous result"}}"""
                            }
                            else -> error("Unexpected fixture RPC request")
                        }.toByteArray()
                        exchange.responseHeaders.set("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.write(body)
                    } catch (t: Throwable) {
                        failure.set(t)
                        exchange.sendResponseHeaders(500, -1)
                    }
                }
            }
            fixture.start()
        }

        fun trySend(): String = gateway.open().use {
            gateway.submit(it, key.address, "synthetic-only", recipient, BigDecimal("0.01"), 1, 21000L, null,
                preflight = { /* This fixture isolates envelope and nonce handling, not balances. */ null }).hash
        }

        override fun close() {
            fixture.stop(0)
            failure.get()?.let { throw AssertionError("Isolated EVM gateway fixture failed", it) }
        }
    }
}
