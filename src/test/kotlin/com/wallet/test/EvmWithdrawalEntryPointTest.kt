package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.dict.AddressAdminKey
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SendPo
import com.wallet.biz.domain.po.SignEthereumPo
import com.wallet.biz.handler.service.impl.CollectServiceImpl
import com.wallet.biz.handler.service.impl.SendFeeServiceImpl
import com.wallet.biz.outbound.EvmOutboundGateway
import com.wallet.biz.outbound.ExposureFixtureStopped
import com.wallet.biz.outbound.EvmDurableCoordinator
import com.wallet.biz.outbound.WithdrawalPolicyGuard
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.TokenService
import com.wallet.biz.service.WaitCollectService
import com.wallet.biz.signing.ChainSigningService
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.AddressAdmin
import com.wallet.entity.domain.Token
import com.wallet.entity.domain.WaitCollect
import com.wallet.entity.domain.WalletWithdrawConfig
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.math.BigDecimal
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.mockito.Mockito.mock
import org.springframework.web.client.RestClient
import tools.jackson.databind.json.JsonMapper

/** Actual wallet/scheduler entry points, read-only local RPC fixture, a substitute that never signs. */
@Execution(ExecutionMode.SAME_THREAD)
class EvmWithdrawalEntryPointTest {
    @TempDir
    lateinit var durableTemp: Path
    private val from = "0x0000000000000000000000000000000000000001"
    private val recipient = "0x0000000000000000000000000000000000000002"
    private val contract = "0x0000000000000000000000000000000000000003"
    private val gasFee = BigInteger("21000000000000")
    private val bigNonce = BigInteger("9007199254740993")
    private val mapper = JsonMapper.builder().build()

    @Test
    fun `native principal plus fee resolves exact boundary without requesting nonce on insufficient funds`() {
        Bench(balance = gasFee).use {
            reject(it, ErrorCode.INSUFFICIENT_BALANCE) { it.withdraw(false, "0.000000000000000001") }
            assertThat(it.calls).doesNotContain("eth_getTransactionCount")
        }
        Bench(balance = gasFee.add(BigInteger.ONE)).use {
            assertThat(assertThrows<IllegalStateException> { it.withdraw(false, "0.000000000000000001") })
                .isSameAs(it.stop)
        }
    }

    @Test
    fun `token withdrawal rejects insufficient principal or native gas before asking nonce`() {
        Bench(tokenUnits = BigInteger("1999999")).use {
            reject(it, ErrorCode.INSUFFICIENT_BALANCE) { it.withdraw(true, "2") }
            assertThat(it.calls).doesNotContain("eth_getTransactionCount")
        }
        Bench(balance = gasFee.subtract(BigInteger.ONE)).use {
            reject(it, ErrorCode.INSUFFICIENT_BALANCE) { it.withdraw(true, "2") }
            assertThat(it.calls).doesNotContain("eth_getTransactionCount")
        }
    }

    @Test
    fun `token withdrawal never truncates a fractional atomic unit`() {
        Bench().use { b -> reject(b, ErrorCode.ERROR_PARAM) { b.withdraw(true, "1.23456789") } }
    }

    @Test
    fun `all five actual paths fail before signing or balance reads on mismatched network`() {
        for (route in 0..4) Bench(chainResponse = { "0x1" }).use { b ->
            reject(b, ErrorCode.API_NETWORK_BUSY) { b.spend(route) }
            assertThat(b.calls).containsExactly("eth_chainId")
        }
    }

    @Test
    fun `all five paths hand the same full width nonce and verified chain to their signer substitute`() {
        for (route in 0..4) Bench().use { b ->
            assertThat(assertThrows<IllegalStateException> { b.spend(route) }).isSameAs(b.stop)
            val saw = b.captured.get()
            assertThat(saw.chainId).isEqualTo("11155111")
            assertThat(saw.nonce).isEqualTo(bigNonce)
            assertThat(b.calls.count { it == "eth_chainId" }).isGreaterThanOrEqualTo(3)
            assertThat(b.calls).doesNotContain("eth_sendRawTransaction")
        }
    }

    @Test
    fun `all five live service functions enter the opt-in durable lane before any substituted signer`() {
        for (route in 0..4) {
            DurableFixture(Files.createDirectory(durableTemp.resolve("route-$route"))).use { db ->
                Bench(durableDb = db, nativeLimit = route == 0).use { bench ->
                    assertThat(assertThrows<IllegalStateException> { bench.spend(route) }).isSameAs(bench.stop)
                    assertThat(db.jdbc.queryForObject("SELECT phase FROM wallet_outbound_intent", String::class.java)).isEqualTo("SIGNING")
                    assertThat(db.jdbc.queryForObject("SELECT account_ref FROM wallet_outbound_evm_lane", ByteArray::class.java)!!.decodeToString()).isEqualTo(from)
                    assertThat(db.jdbc.queryForObject("SELECT actor_scope FROM wallet_outbound_intent", ByteArray::class.java)!!.decodeToString())
                        .isEqualTo(if (route <= 1) "operator:19" else "wallet-scheduler")
                    val purpose = listOf("WITHDRAW", "WITHDRAW", "SWEEP", "SWEEP", "FUND_FEES")[route]
                    assertThat(db.jdbc.queryForObject("SELECT purpose FROM wallet_outbound_intent", String::class.java)).isEqualTo(purpose)
                    if (route == 0) {
                        assertThat(BigInteger(1, db.jdbc.queryForObject("SELECT amount FROM wallet_outbound_day_hold", ByteArray::class.java)!!))
                            .isEqualTo(BigInteger.TEN.pow(18))
                    } else {
                        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM wallet_outbound_day_hold", Int::class.java)).isZero()
                    }
                }
            }
        }
    }


    @Test
    fun `durable native withdrawal rechecks principal plus fee after occupying nonce lane`() = insufficientAfterNonce(0)

    @Test
    fun `durable token withdrawal rechecks native fee after occupying nonce lane`() = insufficientAfterNonce(1)

    @Test
    fun `durable native collection rechecks fixed planned amount plus fee after occupying nonce lane`() = insufficientAfterNonce(2)

    @Test
    fun `durable token collection rechecks native fee after occupying nonce lane`() = insufficientAfterNonce(3)

    @Test
    fun `durable fee funding rechecks funding source amount plus fee after occupying nonce lane`() = insufficientAfterNonce(4)

    @Test
    fun `durable token principal is independently rechecked after occupying nonce lane`() {
        for (route in listOf(1,3)) insufficientAfterNonce(route, tokenOnly = true)
    }

    private fun insufficientAfterNonce(route: Int, tokenOnly: Boolean = false) {
        DurableFixture(Files.createDirectory(durableTemp.resolve("changed-$route-$tokenOnly"))).use { db ->
            Bench(durableDb = db, nativeLimit = route == 0,
                balanceAfterNonce = if (tokenOnly) null else BigInteger.ZERO,
                tokenUnitsAfterNonce = if (tokenOnly) BigInteger.ZERO else null).use { b ->
                reject(b, ErrorCode.INSUFFICIENT_BALANCE) { b.spend(route) }
                assertThat(b.calls).contains("eth_getTransactionCount")
                assertThat(db.jdbc.queryForObject("SELECT phase FROM wallet_outbound_intent", String::class.java))
                    .isEqualTo("CANCELLED_PRE_SIGN")
                assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane", String::class.java)).isNull()
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM wallet_outbound_reservation", Int::class.java)).isZero()
                if (route == 0) {
                    assertThat(db.jdbc.queryForObject("SELECT released FROM wallet_outbound_day_hold", Boolean::class.java)).isTrue()
                    assertThat(BigInteger(1, db.jdbc.queryForObject("SELECT used_amount FROM wallet_outbound_day_budget", ByteArray::class.java)!!)).isZero()
                }
            }
        }
    }


    @Test
    fun `all five actual service entrypoints bind an exact monetary exposure in the isolated ledger before stopping`() {
        for (route in 0..4) {
            ExposureDbFixture(Files.createDirectory(durableTemp.resolve("exposure-route-$route"))).use { db ->
                Bench(researchDb=db,nativeLimit=route==0).use { b ->
                    assertThrows<ExposureFixtureStopped>{b.spend(route)}
                    assertThat(b.captured.get()).isNull() // actual configured HSM substitute never called
                    assertThat(b.calls).doesNotContain("eth_sendRawTransaction")
                    assertThat(db.count("wallet_outbound_evm_exposure")).isEqualTo(1)
                    assertThat(db.jdbc.queryForObject("SELECT phase FROM wallet_outbound_intent",String::class.java))
                        .isEqualTo("SIGNING")
                    assertThat(db.jdbc.queryForObject("SELECT active_intent_id FROM wallet_outbound_evm_lane",String::class.java))
                        .isEqualTo(db.jdbc.queryForObject("SELECT intent_id FROM wallet_outbound_evm_exposure",String::class.java))
                    assertThat(db.binary("account_ref")).isEqualTo(from)
                    assertThat(db.binary("nonce_ref")).isEqualTo(bigNonce.toString())
                    assertThat(db.word("native_max_fee_wei")).isEqualTo(gasFee)
                    val principal=listOf(BigInteger.TEN.pow(18),BigInteger.ZERO,BigInteger("5000000000000000000").subtract(gasFee),BigInteger.ZERO,gasFee)[route]
                    assertThat(db.word("native_principal_wei")).isEqualTo(principal)
                    if(route==1 || route==3) {
                        assertThat(db.word("token_principal_units")).isEqualTo(if(route==1) 1_000_000.toBigInteger() else 2_000_000.toBigInteger())
                        assertThat(db.binary("token_contract")).isEqualTo(contract)
                        assertThat(db.binary("token_recipient")).isEqualTo(recipient)
                    } else assertThat(db.binary("token_contract")).isNull()
                    assertThat(db.binary("tx_ref")).isNull() // no signer or fake ACK through actual service path
                    if(route==0) assertThat(BigInteger(1,db.jdbc.queryForObject("SELECT amount FROM wallet_outbound_day_hold",ByteArray::class.java)!!)).isEqualTo(principal)
                    else assertThat(db.count("wallet_outbound_day_hold")).isZero()
                }
            }
        }
    }

    @Test
    fun `ordinary gateway with the isolated research database cannot even open a node in disabled mode`() {
        ExposureDbFixture(durableTemp).use { db ->
            val props=WalletProperties()
            val cache=mock(CacheService::class.java) { error("Ordinary mode must not open an exposure fixture node") }
            val rpc=RpcClient().apply { cacheService=cache }
            val signer=mock(HsmXService::class.java) { error("Exposure fixture must not invoke a signer") }
            val hsm=HsmRequest().apply { hsmXService=signer }
            val gateway=EvmOutboundGateway(rpc,props,hsm,EvmDurableCoordinator(db.source,props))
            assertThrows<BizException>{gateway.open()}
            val laboratory=exposureProps()
            val researchGateway=EvmOutboundGateway(rpc,laboratory,hsm,db.engine(laboratory))
            assertThrows<BizException>{researchGateway.withdrawalStatus(19,"fixture")}
            org.mockito.Mockito.verifyNoInteractions(cache,signer)
        }
    }

    @Test
    fun `opted-in withdrawal without an operator key and token with a native budget stop before any node activity`() {
        DurableFixture(durableTemp).use { db ->
            Bench(durableDb = db, nativeLimit = true).use { bench ->
                reject(bench, ErrorCode.ERROR_PARAM) { bench.withdraw(false, key = null) }
                reject(bench, ErrorCode.WITHDRAW_POLICY_BLOCKED) { bench.withdraw(true) }
                assertThat(bench.calls).isEmpty()
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM wallet_outbound_intent", Int::class.java)).isZero()
            }
        }
    }

    @Test
    fun `nonce at EIP terminal boundary or invalid node quantity stops before signing`() {
        for (response in listOf("0xffffffffffffffff", "0x00", "not-a-quantity")) Bench(nonceResponse = response).use { b ->
            assertThrows<BizException> { b.spend(0) }
            assertThat(b.captured.get()).isNull()
            assertThat(b.calls).doesNotContain("eth_sendRawTransaction")
        }
    }

    @Test
    fun `changed node chain before signing stops and an oversized legacy chain never opens RPC`() {
        Bench(chainResponse = { attempt -> if (attempt < 3) "0xaa36a7" else "0x1" }).use { b ->
            reject(b, ErrorCode.API_NETWORK_BUSY) { b.spend(0) }
            assertThat(b.calls).contains("eth_getTransactionCount")
        }
        Bench(configured = "1073741806").use { b ->
            reject(b, ErrorCode.ERROR_PARAM) { b.spend(0) }
            assertThat(b.calls).isEmpty()
        }
    }

    private fun reject(b: Bench, code: ErrorCode, action: () -> Unit) {
        assertThat(assertThrows<BizException>(executable = action).code).isEqualTo(code.code)
        assertThat(b.captured.get()).isNull()
        assertThat(b.calls).doesNotContain("eth_sendRawTransaction")
    }

    private inner class Bench(
        private val balance: BigInteger = BigInteger("5000000000000000000"),
        private val tokenUnits: BigInteger = BigInteger("2000000"),
        // Node fixture changes its observed state at the pending-nonce boundary.
        private val balanceAfterNonce: BigInteger? = null,
        private val tokenUnitsAfterNonce: BigInteger? = null,
        private val nonceResponse: String = "0x" + bigNonce.toString(16),
        private val configured: String = "11155111",
        private val chainResponse: (Int) -> String = { "0xaa36a7" },
        private val durableDb: DurableFixture? = null,
        private val researchDb: ExposureDbFixture? = null,
        private val nativeLimit: Boolean = false
    ) : AutoCloseable {
        val captured = AtomicReference<SignEthereumPo>()
        val calls = CopyOnWriteArrayList<String>()
        val stop = IllegalStateException("signer substitute stops before signing")
        private val failure = AtomicReference<Throwable>()
        private val fixture = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val props = WalletProperties().apply {
            operations.withdrawEnabled = true
            operations.durableEvm = durableDb != null || researchDb != null
            tokencore.ethereumChainId = configured
        }
        private val token = Token().apply {
            chainType = ChainType.ETHEREUM
            tokenSymbol = "FIXTURE"
            tokenAddress = contract
            gasLimit = 21000L
            minCollect = BigDecimal("0.001")
        }
        private val admin = mock(CacheService::class.java) { call ->
            when (call.method.name) {
                "getSysConfig" -> "http://127.0.0.1:${fixture.address.port}/"
                "getWalletToken" -> token
                "getAdminAddress" -> listOf(AddressAdmin().apply {
                    address = if (call.getArgument<AddressAdminKey>(0) == AddressAdminKey.ETH_GAS) from else recipient
                    walletCode = "local-fixture"
                })
                else -> error("Unexpected fixture cache operation")
            }
        }
        private val rpc = RpcClient().apply { cacheService = admin }
        private val ethereum = ETHUtils().apply { rpcClient = rpc }
        private val chains = mock(WalletChainConfigRepository::class.java)
        private val address = mock(AddressService::class.java) { listOf(Address().apply {
            address = from
            walletCode = "local-fixture"
        }) }
        private val tokens = mock(TokenService::class.java) { listOf(token) }
        private val hsm = mock(HsmXService::class.java) { invocation ->
            check(invocation.method.name == "signEthereumTransaction")
            captured.set(invocation.getArgument(0))
            throw stop
        }
        private val gateway = EvmOutboundGateway(rpc, props, HsmRequest().apply {
            chainSigningService = ChainSigningService(hsm, chains, props, mapper, RestClient.create())
        }, researchDb?.engine(props) ?: durableDb?.engine())

        init {
            fixture.createContext("/") { exchange ->
                exchange.use {
                    try {
                        val input = mapper.readTree(exchange.requestBody.bufferedReader().readText())
                        val method = input.get("method").asString()
                        calls.add(method)
                        val params = input.get("params")
                        val result = when (method) {
                            "eth_chainId" -> chainResponse(calls.count { it == method })
                            "eth_getTransactionCount" -> nonceResponse.also {
                                check(params.get(0).asString() == from && params.get(1).asString() == "pending")
                            }
                            "eth_getBalance" -> {
                                check(params.get(1).asString() == "pending")
                                val current = if (params.get(0).asString() == recipient) BigInteger.ZERO
                                    else if ("eth_getTransactionCount" in calls) balanceAfterNonce ?: balance else balance
                                "0x" + current.toString(16)
                            }
                            "eth_gasPrice" -> "0x3b9aca00"
                            "eth_call" -> {
                                val data = params.get(0).get("data").asString()
                                val number = when {
                                    data.startsWith("0x313ce567") -> BigInteger.valueOf(6)
                                    data.startsWith("0x70a08231") -> {
                                        check(params.get(1).asString() == "pending")
                                        if ("eth_getTransactionCount" in calls) tokenUnitsAfterNonce ?: tokenUnits else tokenUnits
                                    }
                                    else -> error("Unexpected read-only fixture ABI")
                                }
                                "0x" + number.toString(16).padStart(64, '0')
                            }
                            else -> error("No broadcast is implemented by the read-only fixture")
                        }
                        val response = """{"jsonrpc":"2.0","id":${input.get("id").asLong()},"result":"$result"}""".toByteArray()
                        exchange.responseHeaders.set("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, response.size.toLong())
                        exchange.responseBody.write(response)
                    } catch (e: Throwable) {
                        failure.set(e)
                        exchange.sendResponseHeaders(500, -1)
                    }
                }
            }
            fixture.start()
        }

        fun withdraw(asset: Boolean, amount: String = "1", key: String? = if (durableDb != null || researchDb != null) "fixture-key" else null): String {
            val wallet = WalletXServiceImpl().apply {
                walletProperties = props
                evmOutbound = gateway
                rpcClient = rpc
                ethUtils = ethereum
                val policy = if (nativeLimit) mock(WalletWithdrawConfigRepository::class.java) {
                    WalletWithdrawConfig().apply {
                        chain = "ETHEREUM"
                        withdrawEnabled = true
                        manualReviewEnabled = false
                        dailyWithdrawLimit = "10"
                        maxAutoWithdrawAmount = "0"
                    }
                } else mock(WalletWithdrawConfigRepository::class.java)
                withdrawalPolicyGuard = WithdrawalPolicyGuard(chains, policy)
                addressService = address
                walletTokenService = tokens
            }
            return wallet.send(SendPo().apply {
                chain = ChainType.ETHEREUM
                from = this@EvmWithdrawalEntryPointTest.from
                to = recipient
                this.amount = amount.toBigDecimal()
                gas = 1
                if (asset) symbol = "FIXTURE"
            }, if (durableDb != null || researchDb != null) 19L else null, key)
        }

        fun spend(route: Int) {
            when (route) {
                0 -> withdraw(false)
                1 -> withdraw(true)
                2, 3 -> CollectServiceImpl().apply {
                    evmOutbound = gateway
                    rpcClient = rpc
                    ethUtils = ethereum
                    waitCollectService = pending(from, 1)
                    cacheService = admin
                    addressService = address
                    walletTokenService = tokens
                }.let { if (route == 2) it.collectETH() else it.collectERC() }
                4 -> SendFeeServiceImpl().apply {
                    evmOutbound = gateway
                    rpcClient = rpc
                    ethUtils = ethereum
                    waitCollectService = pending(recipient, 0)
                    cacheService = admin
                    tokenService = tokens
                }.sendFeeETH()
                else -> error("Unknown fixture route")
            }
        }

        private fun pending(owner: String, fee: Int) = mock(WaitCollectService::class.java) { call ->
            check(call.method.name == "getByBean")
            listOf(WaitCollect().apply { id = 82; address = owner; sendFee = fee; chainType = ChainType.ETHEREUM })
        }

        override fun close() {
            fixture.stop(0)
            failure.get()?.let { throw AssertionError("Local EVM fixture failed", it) }
        }
    }
}
