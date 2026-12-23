package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.api.controller.BlockChainController
import com.wallet.biz.cache.CacheService
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.xservice.impl.BlockChainXServiceImpl
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper

/** Actual ERC-20 balance route with actual Web3j eth_call against a loopback response fixture. */
class Erc20ObservedBalanceEntryTest {
    private val asset = "0x" + "17".repeat(20)
    private val account = "0x" + "29".repeat(20)

    @Test
    fun `valid raw units zero balances and legitimate zero decimals are preserved`() {
        Fixture(word("75bcd15"), word("6")).use {
            assertThat(it.balance()).isEqualByComparingTo("123.456789")
            assertThat(it.calls).containsExactly("balanceOf", "decimals")
        }
        Fixture(word("0"), word("6")).use {
            assertThat(it.balance()).isEqualByComparingTo("0")
        }
        Fixture(word("75bcd15"), word("0")).use {
            assertThat(it.balance()).isEqualByComparingTo("123456789")
        }
    }

    @Test
    fun `node without a complete balance result is not reported as zero`() {
        for (answer in listOf("0x", null, "0x00", word("g"))) {
            Fixture(answer, word("6")).use { f ->
                val err = assertThrows<BizException> { f.balance() }
                assertThat(err.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            }
        }
    }

    @Test
    fun `unverified precision never turns base units into wallet balance`() {
        for (answer in listOf("0x", null, "0x06", word("100"))) {
            Fixture(word("75bcd15"), answer).use { f ->
                val err = assertThrows<BizException> { f.balance() }
                assertThat(err.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            }
        }
    }

    private fun word(value: String) = "0x" + value.padStart(64, '0')

    private inner class Fixture(private val units: String?, private val decimals: String?) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        val calls = CopyOnWriteArrayList<String>()
        private val rpc = RpcClient().apply {
            cacheService = mock(CacheService::class.java) {
                check(it.method.name == "getSysConfig")
                "http://127.0.0.1:${server.address.port}/"
            }
        }
        private val api = BlockChainController().apply {
            blockChainXService = BlockChainXServiceImpl().apply {
                rpcClient = rpc
                ethUtils = ETHUtils().apply { rpcClient = rpc }
            }
        }
        init {
            server.createContext("/") { ex ->
                ex.use {
                    val request = mapper.readTree(ex.requestBody.readAllBytes())
                    check(request["method"].asString() == "eth_call")
                    val call = request["params"][0]
                    check(call["to"].asString() == asset)
                    val args = call["data"].asString()
                    val value = when {
                        args.startsWith("0x70a08231") -> { calls += "balanceOf"; units }
                        args == "0x313ce567" -> { calls += "decimals"; decimals }
                        else -> error("Only balanceOf and decimals are available on the fixture")
                    }
                    val result = mapper.createObjectNode().put("jsonrpc", "2.0")
                    result.set("id", request["id"])
                    if (value == null) result.putNull("result") else result.put("result", value)
                    val body = mapper.writeValueAsBytes(result)
                    ex.responseHeaders.set("content-type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.write(body)
                }
            }
            server.start()
        }

        fun balance() = api.getAddressBalance(account, ChainType.ETHEREUM, asset).data!!
        override fun close() = server.stop(0)
    }
}
