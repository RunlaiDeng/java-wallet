package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.domain.po.GetTransactionPo
import com.wallet.biz.domain.vo.BTCScript
import com.wallet.biz.handler.service.impl.SynServiceImpl
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.BlockHeightService
import com.wallet.biz.service.DepositService
import com.wallet.biz.service.WithdrawService
import com.wallet.biz.xservice.impl.BlockChainXServiceImpl
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.BlockHeight
import com.wallet.entity.domain.Deposit
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper

/** Actual scanner and detail services, using an isolated read-only Bitcoin JSON-RPC fixture. */
class BitcoinRpcAddressCompatibilityTest {
    private val owner = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"
    private val other = "1KFHE7w8BhaENAswwryaoccDb6qcT6DbYY"
    private val hash = "1a".repeat(32)
    private val heightMarker = "4b".repeat(32)

    @Test
    fun `native scanner credits a modern singular destination and preserves the old single-address format`() {
        val scripts = listOf(
            """{"type":"pubkeyhash","address":"$owner"}""",
            """{"type":"pubkeyhash","addresses":["$owner"]}""",
            """{"type":"pubkeyhash","address":"$owner","addresses":["$owner"]}"""
        )
        for (script in scripts) Fixture(script).use { f ->
            f.scan()
            assertThat(f.deposits).hasSize(1)
            val row = f.deposits.single()
            assertThat(row.address).isEqualTo(owner)
            assertThat(row.hash).isEqualTo(hash)
            assertThat(row.amount).isEqualByComparingTo("0.01234567")
            assertThat(row.chainType).isEqualTo(ChainType.BITCOIN)
            assertThat(f.checkpoints).containsExactly(12L)
            assertThat(f.calls).containsExactly("getblockcount", "getblockhash", "getblock", "getrawtransaction")
        }
    }

    @Test
    fun `ambiguous and contradictory scripts never credit the first address or stop the scan`() {
        val scripts = listOf(
            """{"type":"multisig","addresses":["$owner","$other"]}""",
            """{"type":"pubkeyhash","address":"$other","addresses":["$owner"]}""",
            """{"type":"nulldata","addresses":[]}""",
            """{"type":"pubkeyhash","address":{"recipient":"$owner"}}"""
        )
        for (script in scripts) Fixture(script).use { f ->
            f.scan()
            assertThat(f.deposits).isEmpty()
            assertThat(f.checkpoints).containsExactly(12L)
        }
    }

    @Test
    fun `both transaction details expose the same old and modern unique recipient without inventing an ambiguous one`() {
        for ((script, expected) in listOf(
            """{"type":"pubkeyhash","address":"$owner"}""" to owner,
            """{"type":"pubkeyhash","addresses":["$owner"]}""" to owner,
            """{"type":"pubkeyhash","addresses":["$owner","$other"]}""" to null,
            """{"type":"pubkeyhash","address":1234567890123456789}""" to null
        )) Fixture(script).use { f ->
            assertThat(f.detailFromWallet().address).isEqualTo(expected)
            assertThat(f.detailFromChain().address).isEqualTo(expected)
            assertThat(f.deposits).isEmpty()
            assertThat(f.calls).containsExactly("getrawtransaction", "getrawtransaction")
        }
    }

    private inner class Fixture(script: String) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        val calls = CopyOnWriteArrayList<String>()
        val checkpoints = CopyOnWriteArrayList<Long>()
        val deposits = CopyOnWriteArrayList<Deposit>()
        private val cache = mock(CacheService::class.java) {
            check(it.method.name == "getSysConfig")
            "1"
        }
        private val rpcClient = RpcClient().apply {
            cacheService = mock(CacheService::class.java) {
                check(it.method.name == "getSysConfig")
                "http://127.0.0.1:${server.address.port}/"
            }
        }
        private val wallet = WalletXServiceImpl().apply {
            rpcClient = this@Fixture.rpcClient
            walletAddressWithdrawService = mock(WithdrawService::class.java) {
                check(it.method.name == "findByWithdraw")
                emptyList<Any>()
            }
        }

        init {
            val output = mapper.createObjectNode().put("value", BigDecimal("0.01234567")).put("n", 0)
            output.set("scriptPubKey", mapper.readTree(script))
            val raw = mapper.createObjectNode().put("txid", hash).put("hash", hash)
            raw.putArray("vin").addObject().put("coinbase", "0000")
            raw.putArray("vout").add(output)
            val block = mapper.createObjectNode().put("hash", heightMarker).put("height", 12).put("confirmations", 1)
            block.putArray("tx").add(hash)
            server.createContext("/") { ex ->
                ex.use {
                    val request = mapper.readTree(ex.requestBody.readAllBytes())
                    val method = request["method"].asString()
                    calls += method
                    val response = mapper.createObjectNode().putNull("error")
                    response.set("id", request["id"])
                    when (method) {
                        "getblockcount" -> response.put("result", 12)
                        "getblockhash" -> response.put("result", heightMarker)
                        "getblock" -> response.set("result", block)
                        "getrawtransaction" -> response.set("result", raw)
                        else -> error("The fixture has only read methods; unexpected $method")
                    }
                    val body = mapper.writeValueAsBytes(response)
                    ex.responseHeaders.set("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.write(body)
                }
            }
            server.start()
        }

        fun scan() {
            val checkpoint = BlockHeight().apply { chainType = ChainType.BITCOIN; height = 11L }
            SynServiceImpl().apply {
                cacheService = cache
                walletXService = wallet
                walletBlockHeightService = mock(BlockHeightService::class.java) { call ->
                    when (call.method.name) {
                        "findByEntity" -> listOf(checkpoint)
                        "save" -> call.getArgument<BlockHeight>(0).also { checkpoints += it.height }
                        else -> error("Unexpected checkpoint method")
                    }
                }
                walletAddressService = mock(AddressService::class.java) {
                    check(it.method.name == "findByType")
                    listOf(Address().apply { address = owner; autoCollect = 0 })
                }
                walletAddressTransactionService = mock(DepositService::class.java) { call ->
                    when (call.method.name) {
                        "getByHash" -> null
                        "insert" -> call.getArgument<Deposit>(0).also { deposits += it }
                        else -> error("Unexpected deposit call")
                    }
                }
            }.synBTCOrFork(rpcClient.omniRpc(), ChainType.BITCOIN)
        }

        private fun request() = GetTransactionPo().apply { type = 100; chain = ChainType.BITCOIN; this.hash = this@BitcoinRpcAddressCompatibilityTest.hash }
        fun detailFromWallet(): BTCScript = (wallet.getTransaction(request()).single().to as List<*>).single() as BTCScript
        fun detailFromChain(): BTCScript = (BlockChainXServiceImpl().apply {
            rpcClient = this@Fixture.rpcClient
        }.getTransaction(request()).single().to as List<*>).single() as BTCScript
        override fun close() = server.stop(0)
    }
}
