package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.api.controller.BlockChainController
import com.wallet.biz.cache.CacheService
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.xservice.impl.BlockChainXServiceImpl
import com.wallet.biz.rpc.RpcClient
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.http.MediaType
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestTemplate
import tools.jackson.databind.json.JsonMapper

/** Use the v1 controller and the real node client's wire format, with no external requests. */
class AddressTransactionHistoryEntryTest {
    private val first = "ab".repeat(32)
    private val second = "cd".repeat(32)
    private val block = "0x" + "ef".repeat(32)

    @Test
    fun `Ethereum index hashes become RPC data and repeated references do not consume the limit`() {
        Fixture(ChainType.ETHEREUM, """{"txrefs":[
            {"tx_hash":"$first","tx_input_n":0},
            {"tx_hash":"0x${first.uppercase()}","tx_output_n":0},
            {"tx_hash":"$second","tx_output_n":0}
        ]}""").use { f ->
            val history = f.history()
            assertThat(history.map { it.txid }).containsExactly("0x$first", "0x$second")
            assertThat(history.all { it.pass }).isTrue()
            assertThat(f.calls).containsExactly(
                "eth_getTransactionByHash:0x$first", "eth_getTransactionReceipt:0x$first",
                "eth_getTransactionByHash:0x$second", "eth_getTransactionReceipt:0x$second"
            )
        }
    }

    @Test
    fun `Bitcoin references are deduplicated without adding an Ethereum prefix`() {
        Fixture(ChainType.BITCOIN, """{"txrefs":[
            {"tx_hash":"$first","tx_input_n":0},
            {"tx_hash":"$first","tx_output_n":0},
            {"tx_hash":"$second","tx_output_n":0}
        ]}""").use { f ->
            assertThat(f.history().map { it.txid }).containsExactly(first, second)
            assertThat(f.calls).containsExactly("getrawtransaction:$first", "getrawtransaction:$second")
        }
    }

    @Test
    fun `malformed history cannot request node detail or pass as successful history`() {
        for (result in listOf("""{"txrefs":[{"tx_hash":42}]}""", """{"txrefs":{"tx_hash":"$first"}}""")) {
            Fixture(ChainType.ETHEREUM, result).use { f ->
                assertThatExceptionOfType(BizException::class.java).isThrownBy { f.history() }
                assertThat(f.calls).isEmpty()
            }
        }
    }

    @Test
    fun `an address with no confirmed references has empty history`() {
        Fixture(ChainType.BITCOIN, """{"n_tx":0}""").use { f ->
            assertThat(f.history()).isEmpty()
            assertThat(f.calls).isEmpty()
        }
    }

    private inner class Fixture(private val chain: String, response: String) : AutoCloseable {
        private val mapper = JsonMapper()
        private val address = if (chain == ChainType.ETHEREUM) "0x" + "12".repeat(20)
            else "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"
        private val symbol = if (chain == ChainType.ETHEREUM) "eth" else "btc"
        private val node = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = CopyOnWriteArrayList<String>()
        private val index = RestTemplate(listOf(JacksonJsonHttpMessageConverter()))
        private val indexServer = MockRestServiceServer.bindTo(index).build().apply {
            expect(requestTo("https://api.blockcypher.com/v1/$symbol/main/addrs/$address"))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON))
        }
        private val rpc = RpcClient().apply {
            cacheService = mock(CacheService::class.java) { "http://127.0.0.1:${node.address.port}/" }
        }
        private val api = BlockChainController().apply {
            blockChainXService = BlockChainXServiceImpl().apply { rpcClient = rpc; restTemplate = index }
        }

        init {
            node.createContext("/") { exchange ->
                exchange.use {
                    val request = mapper.readTree(exchange.requestBody.readAllBytes())
                    val method = request["method"].asString()
                    val hash = request["params"][0].asString()
                    val valid = hash == (if (chain == ChainType.ETHEREUM) "0x$first" else first) ||
                        hash == (if (chain == ChainType.ETHEREUM) "0x$second" else second)
                    calls += "$method:$hash"
                    val reply = mapper.createObjectNode().put("jsonrpc", "2.0").putNull("error")
                    reply.set("id", request["id"])
                    when {
                        !valid -> {
                            reply.putNull("result")
                            reply.putObject("error").put("code", -32602).put("message", "Invalid transaction hash")
                        }
                        method == "eth_getTransactionByHash" -> reply.putObject("result")
                            .put("hash", hash).put("type", "0x2").put("blockHash", block).put("blockNumber", "0x18")
                            .put("from", address).put("to", "0x" + "34".repeat(20))
                            .put("gas", "0x5208").put("gasPrice", "0x40").put("value", "0x1").put("input", "0x")
                        method == "eth_getTransactionReceipt" -> reply.putObject("result")
                            .put("transactionHash", hash).put("type", "0x2").put("blockHash", block)
                            .put("blockNumber", "0x18").put("status", "0x1").put("gasUsed", "0x5208")
                            .put("effectiveGasPrice", "0x40")
                        method == "getrawtransaction" -> {
                            val tx = reply.putObject("result").put("txid", hash).put("hash", hash)
                            tx.putArray("vin").addObject().put("coinbase", "0000")
                            tx.putArray("vout").addObject().put("n", 0).put("value", 1)
                                .putObject("scriptPubKey").put("address", address)
                        }
                        else -> error("Only read-only wallet history RPC is supported")
                    }
                    val bytes = mapper.writeValueAsBytes(reply)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            node.start()
        }

        fun history() = api.getTransaction(chain, null, null, address, 200, 2).data!!
        override fun close() {
            try {
                indexServer.verify()
            } finally {
                node.stop(0)
            }
        }
    }
}
