package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.api.controller.BlockChainController
import com.wallet.biz.cache.CacheService
import com.wallet.biz.domain.po.GetTransactionPo
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.xservice.impl.BlockChainXServiceImpl
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper

/** Offline transaction details through both genuine entrypoints; mock only the public-read node. */
class Erc20ObservedDetailEntryTest {
    private val asset = "0x" + "12".repeat(20)
    private val sender = "0x" + "23".repeat(20)
    private val recipient = "0x" + "34".repeat(20)
    private val txid = "0x" + "45".repeat(32)
    private val block = "0x" + "56".repeat(32)

    @Test
    fun `direct token detail shows the actual receipt transfer not the requested amount`() {
        Fixture().use { f ->
            for (detail in f.details()) {
                assertThat(detail.value).isEqualByComparingTo("0.00009")
                assertThat(detail.txid).isEqualTo(txid)
                assertThat(detail.to).isEqualTo(recipient)
                assertThat(detail.pass).isTrue()
                assertThat(detail.fee).isEqualByComparingTo("0.00000000000084")
            }
            assertThat(f.decimalsTags).containsExactly("0x18", "0x18")
            assertThat(f.receiptCalls).hasSize(2)
        }
    }

    @Test
    fun `revert or unavailable receipt never reports delivered token amount`() {
        for ((status, pending, matches) in listOf(
            Triple("0x0", false, true), Triple(null, false, true),
            Triple("0x1", true, true), Triple("0x1", false, false)
        )) {
            Fixture(status, pending, matches).use { f ->
                for (detail in f.details()) {
                    assertThat(detail.value).isNull()
                    assertThat(detail.pass).isFalse()
                    if (status == "0x0") assertThat(detail.fee).isEqualByComparingTo("0.00000000000084")
                }
                assertThat(f.decimalsTags).isEmpty()
            }
        }
    }

    @Test
    fun `unrelated receipt events and non transfer methods do not become token movements`() {
        listOf(
            { Fixture(eventRecipient = "0x" + "67".repeat(20)) },
            { Fixture(selector = "095ea7b3") },
            { Fixture(decimals = "0x") }
        ).forEach { make ->
            make().use { f ->
                for (detail in f.details()) {
                    assertThat(detail.pass).isFalse()
                    assertThat(detail.value).isNull()
                }
            }
        }
    }

    private fun word(hex: String) = hex.padStart(64, '0')

    private inner class Fixture(
        status: String? = "0x1",
        pending: Boolean = false,
        matches: Boolean = true,
        eventRecipient: String = recipient,
        selector: String = "a9059cbb",
        private val decimals: String = "0x" + word("6")
    ) : AutoCloseable {
        private val mapper = JsonMapper()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val decimalsTags = CopyOnWriteArrayList<String>()
        val receiptCalls = CopyOnWriteArrayList<String>()
        private val rpc = RpcClient().apply {
            cacheService = mock(CacheService::class.java) {
                check(it.method.name == "getSysConfig")
                "http://127.0.0.1:${server.address.port}/"
            }
        }
        private val eth = ETHUtils().apply { rpcClient = rpc }
        init {
            val tx = mapper.createObjectNode().put("hash", txid).put("type", "0x2")
                .put("from", sender).put("to", asset).put("gas", "0x10000").put("gasPrice", "0x64")
                .put("value", "0x0").put("input", "0x" + selector + word(recipient.drop(2)) + word("64"))
            if (!pending) tx.put("blockHash", block).put("blockNumber", "0x18")
            val receipt = mapper.createObjectNode().put("transactionHash", txid)
                .put("blockHash", if (matches) block else "0x" + "78".repeat(32)).put("blockNumber", "0x18")
                .put("gasUsed", "0x5208").put("effectiveGasPrice", "0x28").put("type", "0x2")
            if (status != null) receipt.put("status", status)
            val log = receipt.putArray("logs").addObject().put("address", asset).put("transactionHash", txid)
                .put("blockHash", block).put("blockNumber", "0x18").put("logIndex", "0x0")
                .put("removed", false).put("data", "0x" + word("5a"))
            log.putArray("topics")
                .add("0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef")
                .add("0x" + word(sender.drop(2))).add("0x" + word(eventRecipient.drop(2)))
            server.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    val response = mapper.createObjectNode().put("jsonrpc", "2.0")
                    response.set("id", request["id"])
                    when (val method = request["method"].asString()) {
                        "eth_getTransactionByHash" -> { check(request["params"][0].asString() == txid); response.set("result", tx) }
                        "eth_getTransactionReceipt" -> {
                            receiptCalls.add(request["params"][0].asString())
                            if (pending) response.putNull("result") else response.set("result", receipt)
                        }
                        "eth_call" -> {
                            check(request["params"][0]["to"].asString() == asset)
                            check(request["params"][0]["data"].asString() == "0x313ce567")
                            decimalsTags.add(request["params"][1].asString())
                            response.put("result", decimals)
                        }
                        else -> error("Offline fixture supports read-only detail RPC, not $method")
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun details() = listOf(
            BlockChainController().apply {
                blockChainXService = BlockChainXServiceImpl().apply { rpcClient = rpc; ethUtils = eth }
            }.getTransaction(ChainType.ETHEREUM, asset, txid, null, 100, null).data!!.single(),
            WalletXServiceImpl().apply { rpcClient = rpc; ethUtils = eth }.getTransaction(GetTransactionPo().apply {
                chain = ChainType.ETHEREUM
                hash = txid
                tokenAddress = asset
                type = 100
            }).single()
        )

        override fun close() = server.stop(0)
    }
}
