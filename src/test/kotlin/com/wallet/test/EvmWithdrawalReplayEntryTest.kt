package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SendPo
import com.wallet.biz.outbound.EvmOutboundGateway
import com.wallet.biz.outbound.EvmSignedEnvelope
import com.wallet.biz.outbound.EvmSpendAuthority
import com.wallet.biz.outbound.WithdrawalPolicyGuard
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.TokenService
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.Token
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.math.BigDecimal
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import tools.jackson.databind.json.JsonMapper

/** Real wallet withdrawal entry plus ledger and loopback balances. No signing or real broadcast. */
class EvmWithdrawalReplayEntryTest {
    @TempDir lateinit var folder: Path
    private val source = "0x0000000000000000000000000000000000000001"
    private val recipient = "0x0000000000000000000000000000000000000002"
    private val contract = "0x0000000000000000000000000000000000000003"
    private val storedHash = "0x" + "4a".repeat(32)

    @Test
    fun `native replay returns the original hash after the sender balance drops to zero`() {
        Fixture().use { f ->
            f.seed(token = false)
            assertThat(f.withdraw("already-paid")).isEqualTo(storedHash)
            assertThat(f.calls).containsExactly("eth_chainId")
            f.checkNoSigner()
        }
    }

    @Test
    fun `token replay avoids fee and token balance reads while matching exact original calldata`() {
        Fixture().use { f ->
            f.seed(token = true)
            assertThat(f.withdraw("already-paid", token = true)).isEqualTo(storedHash)
            assertThat(f.calls).containsExactly("eth_chainId", "decimals")
            f.checkNoSigner()
            f.calls.clear()
            assertThat(assertThrows<BizException> { f.withdraw("already-paid", token = true, amount = "2") }.message)
                .contains("different intent")
            assertThat(f.calls).containsExactly("eth_chainId", "decimals")
            f.checkNoSigner()
        }
    }

    @Test
    fun `a new key or another operator still cannot withdraw without balance`() {
        Fixture().use { f ->
            f.seed(token = false)
            assertThat(assertThrows<BizException> { f.withdraw("fresh") }.code).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE.code)
            assertThat(assertThrows<BizException> { f.withdraw("already-paid", operator = 8) }.code)
                .isEqualTo(ErrorCode.INSUFFICIENT_BALANCE.code)
            // A new durable intent must obtain the lane/nonce first, then
            // check the fresh pending balance. Both attempts are terminal
            // pre-sign cancellations, not new submissions or resource holds.
            assertThat(f.calls).containsExactly(
                "eth_chainId", "eth_chainId", "eth_getTransactionCount", "eth_getBalance",
                "eth_chainId", "eth_chainId", "eth_getTransactionCount", "eth_getBalance")
            f.checkPhasesAndHold(expectedCancelled = 2, expectedRequested = 0)
            f.checkNoSigner()
            f.calls.clear()
            assertThat(f.withdraw("already-paid")).isEqualTo(storedHash)
            assertThat(f.calls).containsExactly("eth_chainId")
            f.checkPhasesAndHold(expectedCancelled = 2, expectedRequested = 0)
            f.checkNoSigner()
        }
    }

    @Test
    fun `missing node nonce refuses new durable intent without releasing or changing the acknowledged one`() {
        Fixture().use { f ->
            f.seed(token = false)
            f.nonceAvailable = false
            assertThat(assertThrows<BizException> { f.withdraw("fresh") }.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            assertThat(f.calls).containsExactly("eth_chainId", "eth_chainId", "eth_getTransactionCount")
            f.checkPhasesAndHold(expectedCancelled = 0, expectedRequested = 1)
            f.checkNoSigner()
        }
    }

    private inner class Fixture : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val db = DurableFixture(folder)
        private val mapper = JsonMapper()
        private val props = WalletProperties().apply { operations.withdrawEnabled = true; operations.durableEvm = true }
        private val rpc = RpcClient().apply {
            cacheService = mock(CacheService::class.java) {
                check(it.method.name == "getSysConfig")
                "http://127.0.0.1:${server.address.port}"
            }
        }
        private val ethUtils = ETHUtils().apply { rpcClient = rpc }
        private val unsignedOnly = mock(HsmXService::class.java) { error("No signer exists for the replay fixture") }
        private val hsm = HsmRequest().apply { hsmXService = unsignedOnly }
        private val tokenConfig = Token().apply {
            chainType = ChainType.ETHEREUM; tokenSymbol = "FIXTURE"; tokenAddress = contract; gasLimit = 21_000
        }
        val calls = CopyOnWriteArrayList<String>()
        @Volatile var nonceAvailable = true

        init {
            server.createContext("/") { ex ->
                ex.use {
                    val request = mapper.readTree(ex.requestBody.readAllBytes())
                    val method = request["method"].asString()
                    val response = mapper.createObjectNode().put("jsonrpc", "2.0")
                    response.set("id", request["id"])
                    when (method) {
                        "eth_chainId" -> { calls += method; response.put("result", "0x1") }
                        "eth_getBalance" -> {
                            calls += method
                            check(request["params"][1].asString() == "pending")
                            response.put("result", "0x0")
                        }
                        "eth_getTransactionCount" -> {
                            calls += method
                            check(request["params"][0].asString() == source && request["params"][1].asString() == "pending")
                            if (nonceAvailable) response.put("result", "0x8")
                            else response.putObject("error").put("code", -32601).put("message", "Unavailable fixture nonce")
                        }
                        "eth_call" -> when (request["params"][0]["data"].asString().take(10)) {
                            "0x313ce567" -> { calls += "decimals"; response.put("result", "0x" + "12".padStart(64, '0')) }
                            "0x70a08231" -> { calls += "token-balance"; response.put("result", "0x" + "0".repeat(64)) }
                            else -> error("Only the expected reads exist in this fixture")
                        }
                        else -> {
                            calls += "blocked:$method"
                            response.putObject("error").put("code", -32601).put("message", "No signing or broadcast")
                        }
                    }
                    val bytes = mapper.writeValueAsBytes(response)
                    ex.responseHeaders.set("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun seed(token: Boolean) {
            val amount = BigInteger.TEN.pow(18)
            val terms = listOf("fixture-wallet", if (token) contract else recipient, if (token) "0" else amount.toString(),
                BigInteger.TEN.pow(9).toString(), "21000", if (token) ethUtils.createContractTransferData(amount, recipient) else "0x")
            db.engine().execute(EvmSpendAuthority.withdrawal(7, "already-paid"), "eip155:1", source, terms, null,
                { BigInteger.valueOf(7) }, { EvmSignedEnvelope.Validated("fixture-no-signed-bytes", storedHash) }, {}, {})
        }

        fun withdraw(key: String, token: Boolean = false, amount: String = "1", operator: Long = 7): String =
            WalletXServiceImpl().apply {
                walletProperties = props
                withdrawalPolicyGuard = WithdrawalPolicyGuard(mock(WalletChainConfigRepository::class.java),
                    mock(WalletWithdrawConfigRepository::class.java))
                addressService = mock(AddressService::class.java) {
                    listOf(Address().apply { address = source; walletCode = "fixture-wallet" })
                }
                walletTokenService = mock(TokenService::class.java) { listOf(tokenConfig) }
                hsmRequest = hsm
                rpcClient = rpc
                this.ethUtils = this@Fixture.ethUtils
                evmOutbound = EvmOutboundGateway(rpc, props, hsm, db.engine())
            }.send(SendPo().apply {
                from = source; to = recipient; chain = ChainType.ETHEREUM; this.amount = BigDecimal(amount)
                gas = 1
                if (token) symbol = "FIXTURE"
            }, operator, key)

        fun checkPhasesAndHold(expectedCancelled: Int, expectedRequested: Int) {
            fun count(phase: String) = requireNotNull(db.jdbc.queryForObject(
                "SELECT COUNT(*) FROM wallet_outbound_intent WHERE phase=?", Int::class.java, phase))
            assertThat(count("SUBMITTED")).isEqualTo(1)
            assertThat(count("CANCELLED_PRE_SIGN")).isEqualTo(expectedCancelled)
            assertThat(count("REQUESTED")).isEqualTo(expectedRequested)
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM wallet_outbound_intent", Int::class.java))
                .isEqualTo(1 + expectedCancelled + expectedRequested)
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM wallet_outbound_reservation",Int::class.java)).isEqualTo(1)
            assertThat(db.jdbc.queryForObject("SELECT coordinate FROM wallet_outbound_reservation",ByteArray::class.java)!!.decodeToString())
                .isEqualTo("$source:7")
            assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane",String::class.java)).isNull()
            assertThat(db.jdbc.queryForObject("SELECT floor_nonce FROM wallet_outbound_evm_lane",ByteArray::class.java)!!.decodeToString())
                .isEqualTo("8")
        }
        fun checkNoSigner() = verifyNoInteractions(unsignedOnly)
        override fun close() { server.stop(0); db.close() }
    }
}
