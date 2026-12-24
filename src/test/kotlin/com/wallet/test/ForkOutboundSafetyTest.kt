package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.github.kiulian.converter.AddressConverter
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SendPo
import com.wallet.biz.handler.service.impl.CollectServiceImpl
import com.wallet.biz.outbound.WithdrawalPolicyGuard
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.BitcoinFork
import com.wallet.biz.rpc.LegacyForkPublicRpc
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.rpc.UtxoWatchOnlyImport
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.WaitCollectService
import com.wallet.biz.service.WithdrawService
import com.wallet.biz.xservice.WalletXService
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import org.assertj.core.api.Assertions.assertThat
import org.bitcoinj.core.Base58
import org.bitcoinj.core.Sha256Hash
import org.consenlabs.tokencore.wallet.address.BitcoinCashAddress
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import tools.jackson.databind.json.JsonMapper
import wf.bitcoin.javabitcoindrpcclient.BitcoinJSONRPCClient
import wf.bitcoin.javabitcoindrpcclient.GenericRpcException
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** All inputs are dummy labels; no signing key, valid payment, or external RPC is involved. */
class ForkOutboundSafetyTest {
    private val forks=listOf(ChainType.BITCOINCASH,ChainType.BITCOINSV)
    private val publicAddress=(byteArrayOf(0)+ByteArray(20){0x42}).let {
        Base58.encode(it+Sha256Hash.hashTwice(it).copyOf(4))
    }
    private val cashAddress=BitcoinCashAddress.fromHash(BitcoinCashAddress.Network.MAINNET,
        BitcoinCashAddress.Type.P2PKH,ByteArray(20){0x42}).encode()

    @Test
    fun `both fork withdrawals reject before policy address signer RPC or records even with switch on`() {
        val chains=mock(WalletChainConfigRepository::class.java)
        val policies=mock(WalletWithdrawConfigRepository::class.java)
        val address=mock(AddressService::class.java)
        val cache=mock(CacheService::class.java)
        val rpcCache=mock(CacheService::class.java)
        val rpc=RpcClient().apply { cacheService=rpcCache }
        val signer=mock(HsmXService::class.java)
        val hsm=HsmRequest().apply { hsmXService=signer }
        val records=mock(WithdrawService::class.java)
        val service=WalletXServiceImpl().apply {
            walletProperties=WalletProperties().apply{operations.withdrawEnabled=true}
            withdrawalPolicyGuard=WithdrawalPolicyGuard(chains,policies)
            addressService=address
            cacheService=cache
            rpcClient=rpc
            hsmRequest=hsm
            walletAddressWithdrawService=records
        }
        for (chain in forks) for (from in listOf(null,"synthetic-source")) {
            val po=SendPo().apply {
                this.chain=chain;this.from=from;to="synthetic-destination";amount=BigDecimal.ONE
                gas=4
            }
            val e=assertThrows<BizException>{service.send(po,19,null)}
            assertThat(e.code).isEqualTo(ErrorCode.WITHDRAW_POLICY_BLOCKED.code)
            assertThat(e.msg).contains("BCH/BSV","disabled").doesNotContain("synthetic-source","synthetic-destination")
            assertThat(po.from).isEqualTo(from)
            assertThat(po.fromWalletCode).isNull()
        }
        verifyNoInteractions(chains,policies,address,cache,rpcCache,signer,records)
    }

    @Test
    fun `both collection entry points reject forks before queue reads signer or node`() {
        val queue=mock(WaitCollectService::class.java)
        val address=mock(AddressService::class.java)
        val rpcCache=mock(CacheService::class.java)
        val rpc=RpcClient().apply { cacheService=rpcCache }
        val signer=mock(HsmXService::class.java)
        val hsm=HsmRequest().apply { hsmXService=signer }
        val wallet=mock(WalletXService::class.java)
        val cache=mock(CacheService::class.java)
        val service=CollectServiceImpl().apply {
            waitCollectService=queue
            addressService=address
            rpcClient=rpc
            hsmRequest=hsm
            walletXservice=wallet
            cacheService=cache
        }
        LocalRpc().use { stub ->
            for (chain in forks) {
                val node=stub.factory().bitcoinStyleRpc(chain)
                for (entry in listOf({service.collectBCHOrFork(node,chain)},{service.collectBTCOrFork(node,chain)})) {
                    val e=assertThrows<BizException>{entry()}
                    assertThat(e.code).isEqualTo(ErrorCode.WITHDRAW_POLICY_BLOCKED.code)
                    assertThat(e.msg).contains("BCH/BSV","disabled")
                }
            }
            assertThat(stub.calls).isEmpty()
        }
        verifyNoInteractions(queue,address,rpcCache,signer,wallet,cache)
    }

    @Test
    fun `actual configured fork node clients refuse all legacy remote signing handoffs`() {
        LocalRpc().use{stub ->
            for (chain in forks) {
                val client=stub.factory().bitcoinStyleRpc(chain)
                assertThat(client).isInstanceOf(if(chain==ChainType.BITCOINCASH) BitcoinFork.BchRpc::class.java else BitcoinFork.BsvRpc::class.java)
                val restricted=client as LegacyForkPublicRpc
                // Intentionally not a WIF, signing key, or transaction. These
                // inherited and explicit transport paths must fail before body serialization.
                val dummy="fixture-not-private-key"
                val draft="fixture-not-transaction"
                val attempts=listOf<()->Any?>(
                    { restricted.signRawTransaction(draft,null,listOf(dummy)) },
                    { restricted.signRawTransaction(draft,listOf(dummy)) },
                    { restricted.signRawTransaction(draft) },
                    { restricted.signRawTransaction(draft,null,listOf(dummy),"ALL") },
                    { restricted.query("signrawtransactionwithkey",draft,listOf(dummy)) },
                    { restricted.query("signrawtransaction",draft,null,listOf(dummy)) },
                    { restricted.queryForStream("signrawtransactionwithkey",draft,listOf(dummy)).use{it.read()} },
                    { restricted.queryForStream("importprivkey",dummy).use{it.read()} },
                    { restricted.batchQuery("signrawtransaction",emptyList<Any>()) },
                    { restricted.batchQuery("getblockcount",emptyList<Any>()) },
                    { restricted.importPrivKey(dummy) },
                    { restricted.sendRawTransaction(draft) },
                    { restricted.query("fixture-unapproved",dummy) },
                    { restricted.query("importaddress",dummy,"wallet",false) },
                    { restricted.queryForStream("importaddress",dummy,"wallet",false).use{it.read()} },
                    { restricted.query("importaddress",publicAddress,dummy,false) },
                    { restricted.query("listunspent",0,10,arrayOf(dummy)) },
                    { restricted.query("getrawtransaction",dummy,1) },
                    { restricted.query("getblockcount",dummy) }
                )
                for(attempt in attempts) {
                    val rejected=assertThrows<GenericRpcException>{attempt()}
                    assertThat(rejected.message).isEqualTo("BCH/BSV remote signing and unapproved node operations are disabled")
                    assertThat(rejected.message).doesNotContain(dummy,draft,"127.0.0.1")
                }
                assertThat(stub.calls).isEmpty()
            }
        }
    }

    @Test
    fun `configured fork clients retain actual public reads and watch-only import`() {
        LocalRpc().use{stub->
            for(chain in forks) {
                stub.calls.clear()
                val client=stub.factory().bitcoinStyleRpc(chain)
                assertThat(client.blockCount).isEqualTo(7)
                assertThat(client.getBlock(7).hash()).isEqualTo(BLOCK_HASH)
                assertThat(client.getRawTransaction(TX_HASH).txId()).isEqualTo(TX_HASH)
                assertThat(client.estimateSmartFee(2).feeRate()).isEqualByComparingTo("0.00001000")
                assertThat(client.listUnspent(0,Int.MAX_VALUE,publicAddress)).isEmpty()
                UtxoWatchOnlyImport.requireAcknowledged(client,publicAddress)
                val expected=mutableListOf("getblockcount","getblockhash","getblock","getrawtransaction","estimatesmartfee","listunspent","importaddress")
                if(chain==ChainType.BITCOINCASH) {
                    assertThat(AddressConverter.toCashAddress(publicAddress)).isEqualTo(cashAddress)
                    UtxoWatchOnlyImport.requireAcknowledged(client,cashAddress)
                    UtxoWatchOnlyImport.requireAcknowledged(client,cashAddress.substringAfter(':'))
                    assertThat(client.listUnspent(0,Int.MAX_VALUE,cashAddress)).isEmpty()
                    expected.addAll(listOf("importaddress","importaddress","listunspent"))
                } else {
                    assertThrows<GenericRpcException>{UtxoWatchOnlyImport.requireAcknowledged(client,cashAddress)}
                }
                assertThat(stub.calls).containsExactlyElementsOf(expected)
            }
        }
    }

    companion object {
        private const val BLOCK_HASH="1111111111111111111111111111111111111111111111111111111111111111"
        private const val TX_HASH="2222222222222222222222222222222222222222222222222222222222222222"
    }

    private class LocalRpc:AutoCloseable {
        private val mapper=JsonMapper.builder().build()
        val calls=CopyOnWriteArrayList<String>()
        private val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/"){exchange->
                exchange.use {
                    val body=mapper.readTree(it.requestBody.readAllBytes())
                    val method=body["method"].asString()
                    calls.add(method)
                    val out=mapper.createObjectNode()
                    out.set("id",body["id"])
                    when(method){
                        "getblockcount"->{out.put("result",7);out.putNull("error")}
                        "getblockhash"->{out.put("result",BLOCK_HASH);out.putNull("error")}
                        "getblock"->{
                            out.putObject("result").put("hash",BLOCK_HASH).put("height",7).putArray("tx").add(TX_HASH)
                            out.putNull("error")
                        }
                        "getrawtransaction"->{out.putObject("result").put("txid",TX_HASH).putArray("vout");out.putNull("error")}
                        "estimatesmartfee"->{out.putObject("result").put("feerate",BigDecimal("0.00001000"));out.putNull("error")}
                        "listunspent"->{out.putArray("result");out.putNull("error")}
                        "importaddress"->{out.putNull("result");out.putNull("error")}
                        else->{out.putNull("result");out.putObject("error").put("code",-32601).put("message","fixture disallows signing or writes")}
                    }
                    val bytes=mapper.writeValueAsBytes(out)
                    it.responseHeaders.set("Content-Type","application/json")
                    it.sendResponseHeaders(200,bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            start()
        }
        fun factory()=RpcClient().apply {
            cacheService=mock(CacheService::class.java) { call->
                check(call.method.name=="getSysConfig")
                "http://127.0.0.1:${server.address.port}/"
            }
        }
        override fun close()=server.stop(0)
    }
}
