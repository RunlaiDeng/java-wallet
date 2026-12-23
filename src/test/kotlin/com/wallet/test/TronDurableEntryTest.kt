package com.wallet.test

import com.google.protobuf.Any
import com.google.protobuf.ByteString
import com.sun.net.httpserver.HttpServer
import com.wallet.api.controller.WalletController
import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.dict.AddressAdminKey
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SendPo
import com.wallet.biz.handler.service.impl.CollectServiceImpl
import com.wallet.biz.handler.service.impl.SendFeeServiceImpl
import com.wallet.biz.outbound.TronDurableGateway
import com.wallet.biz.outbound.TronSubmissionJournal
import com.wallet.biz.outbound.TronSubmissionStatus
import com.wallet.biz.outbound.WithdrawalPolicyGuard
import com.wallet.biz.request.HsmRequest
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.TokenService
import com.wallet.biz.service.WaitCollectService
import com.wallet.biz.utils.BasicUtils
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.AddressAdmin
import com.wallet.entity.domain.Token
import com.wallet.entity.domain.User
import com.wallet.entity.domain.WaitCollect
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.springframework.core.io.FileSystemResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.client.RestTemplate
import org.tron.trident.proto.Chain
import org.tron.trident.proto.Contract
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Runs actual wallet/controller/scheduler code and unsigned fixture construction. No private keys are available. */
class TronDurableEntryTest {
    @TempDir lateinit var folder: Path
    private val owner = BasicUtils.encode58Check(byteArrayOf(0x41) + ByteArray(20) { 1 })
    private val recipient = BasicUtils.encode58Check(byteArrayOf(0x41) + ByteArray(20) { 2 })
    private val token = BasicUtils.encode58Check(byteArrayOf(0x41) + ByteArray(20) { 3 })
    private val genesis = blockId(0)
    private val head = 1200L
    private val txid = "23".repeat(32)
    private val hex = HexFormat.of()

    @Test
    fun `native wallet prepares one validated draft only then persistent same sender guard blocks new keys`() {
        Bench("native").use { b ->
            assertThat(assertThrows<BizException> { b.withdraw("one") }.code).isEqualTo(ErrorCode.HSM_CONNECT_FAILURE.code)
            assertThat(b.hsmCalls.get()).isEqualTo(1)
            assertThat(b.requests).containsExactly("block:0", "draft", "head", "block:$head")
            val rebuilt = b.gateway()
            assertThat(assertThrows<BizException> { b.withdraw("one", rebuilt) }.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            assertThat(assertThrows<BizException> { b.withdraw("different", rebuilt) }.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            assertThat(b.hsmCalls.get()).isEqualTo(1)
            assertThat(b.requests).hasSize(4)
            val response = MockHttpServletResponse()
            val controller = WalletController().apply { tronOutbound = rebuilt }
            val actor = User().apply { id = 7L }
            assertThat(controller.sendStatusTron(actor, listOf("one"), response).data)
                .isEqualTo(TronSubmissionStatus("PREPARING", null))
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store")
            assertThrows<BizException> { controller.sendStatusTron(User().apply { id = 8L }, listOf("one"), response) }
            assertThat(b.requests).hasSize(4)
        }
    }

    @Test
    fun `real TRC20 withdrawal checks token calldata and fee cap before asking for a key`() {
        Bench("token").use { b ->
            assertThat(assertThrows<BizException> { b.withdraw("token", tokenTransfer = true) }.code)
                .isEqualTo(ErrorCode.HSM_CONNECT_FAILURE.code)
            assertThat(b.requests).containsExactly("decimals()", "balanceOf(address)", "block:0", "token-draft", "head", "block:$head")
            assertThat(b.hsmCalls.get()).isEqualTo(1)
        }
    }

    @Test
    fun `a rejected unsigned draft does not reach the signer or strand the sender`() {
        Bench("raw-amount", draftAmount = 2_000_000).use { b ->
            assertThat(assertThrows<BizException> { b.withdraw("draft") }.code).isEqualTo(ErrorCode.API_NETWORK_BUSY.code)
            assertThat(b.requests).containsExactly("block:0", "draft")
            assertThat(b.hsmCalls.get()).isZero()
            assertThat(b.gateway().withdrawalStatus(7, "draft")).isNull()
            b.draftAmount = 1_000_000L
            assertThat(assertThrows<BizException> { b.withdraw("draft") }.code).isEqualTo(ErrorCode.HSM_CONNECT_FAILURE.code)
            assertThat(b.hsmCalls.get()).isEqualTo(1)
            assertThat(b.gateway().withdrawalStatus(7, "draft")).isEqualTo(TronSubmissionStatus("PREPARING", null))
        }
    }

    @Test
    fun `funding is not reissued after unknown result and acknowledgment alone never marks queue ready`() {
        Bench("funding").use { b ->
            val scope = TronSubmissionJournal.Authority.scheduled(TronSubmissionJournal.Kind.FUND_FEES, 41L)
            val spend = TronSubmissionJournal.Spend(owner, recipient, null, 1_000_000, null)
            b.seed(scope, spend, true)
            b.fund()
            assertThat(b.queueWrites.get()).isZero()
            assertThat(b.requests).containsExactly("account")
            b.balance = 1_000_000
            b.fund()
            assertThat(b.queueWrites.get()).isEqualTo(1)
            assertThat(b.requests).containsExactly("account", "account")
            assertThat(b.hsmCalls.get()).isZero()
        }
        Bench("fee-unknown").use { b ->
            val scope = TronSubmissionJournal.Authority.scheduled(TronSubmissionJournal.Kind.FUND_FEES, 41L)
            b.seed(scope, TronSubmissionJournal.Spend(owner, recipient, null, 1_000_000, null), false)
            b.fund()
            assertThat(b.gateway().status(scope)).isEqualTo(TronSubmissionStatus("OUTCOME_UNKNOWN", txid))
            assertThat(b.queueWrites.get()).isZero()
            assertThat(b.hsmCalls.get()).isZero()
            assertThat(b.requests).isEmpty()
        }
    }

    @Test
    fun `held native or token sweep is not prepared or deleted on an alternate worker`() {
        Bench("sweep").use { b ->
            val scope = TronSubmissionJournal.Authority.scheduled(TronSubmissionJournal.Kind.SWEEP, 41L)
            b.seed(scope, TronSubmissionJournal.Spend(recipient, owner, null, 1_000_000, null), false)
            b.collect(false)
            b.collect(true)
            assertThat(b.requests).isEmpty()
            assertThat(b.queueWrites.get()).isZero()
            assertThat(b.hsmCalls.get()).isZero()
        }
    }

    private inner class Bench(name: String, @Volatile var draftAmount: Long = 1_000_000L) : AutoCloseable {
        private val db = DriverManagerDataSource("jdbc:h2:file:${folder.resolve(name).toAbsolutePath()};MODE=MySQL;LOCK_TIMEOUT=10000", "sa", "")
        private val manager = DataSourceTransactionManager(db)
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val mapper = JsonMapper()
        private val props = WalletProperties().apply {
            operations.withdrawEnabled = true; operations.durableTron = true; operations.tronGenesisBlockId = genesis
        }
        @Volatile var balance = 0L
        val queueWrites = AtomicInteger()
        val hsmCalls = AtomicInteger()
        val requests = CopyOnWriteArrayList<String>()
        private val rpc = RpcClient().apply {
            restTemplate = RestTemplate()
            cacheService = mock(CacheService::class.java) { call ->
                when (call.method.name) {
                    "getSysConfig" -> "http://127.0.0.1:${server.address.port}"
                    "getAdminAddress" -> {
                        check(call.getArgument<AddressAdminKey>(0) == AddressAdminKey.TRON_GAS)
                        listOf(AddressAdmin().apply { address = owner; walletCode = "no-key-fixture" })
                    }
                    else -> error("Unexpected cache call")
                }
            }
        }
        private val hsm = HsmRequest().apply {
            hsmXService = mock(HsmXService::class.java) {
                hsmCalls.incrementAndGet()
                error("No private material exists in this fixture")
            }
        }
        private val row = WaitCollect().apply { id = 41L; address = recipient; sendFee = 0; chainType = ChainType.TRON }
        private val queues = mock(WaitCollectService::class.java) {
            when (it.method.name) {
                "getByBean" -> listOf(row)
                "save" -> row.also { queueWrites.incrementAndGet() }
                "clearById", "clearByBean" -> { queueWrites.incrementAndGet(); null }
                else -> error("Unexpected queue call")
            }
        }
        private val tokens = mock(TokenService::class.java) {
            listOf(Token().apply {
                chainType = ChainType.TRON; tokenSymbol = "OFFLINE"; tokenAddress = token; gasLimit = 1_000_000L
            })
        }

        init {
            db.connection.use {
                ScriptUtils.executeSqlScript(it, FileSystemResource("db/migrations/2026-12-23-tron-submission.sql"))
            }
            server.createContext("/") { exchange ->
                exchange.use {
                    val body = exchange.requestBody.readAllBytes().takeIf { it.isNotEmpty() }?.let(mapper::readTree)
                    val answer = when (exchange.requestURI.path) {
                        "/wallet/getblockbynum" -> {
                            val height = checkNotNull(body)["num"].asLong()
                            requests += "block:$height"; blockJson(height)
                        }
                        "/wallet/getnowblock" -> { requests += "head"; blockJson(head) }
                        "/wallet/createtransaction" -> {
                            requests += "draft"
                            check(checkNotNull(body)["owner_address"].asString() == owner && body["to_address"].asString() == recipient)
                            draftJson(draftAmount)
                        }
                        "/wallet/triggerconstantcontract" -> {
                            val selector = checkNotNull(body)["function_selector"].asString()
                            requests += selector
                            val word = when (selector) {
                                "decimals()" -> "6"
                                "balanceOf(address)" -> 2_000_000.toString(16)
                                else -> error("Unsupported read in fixture")
                            }
                            mapper.readTree("""{"result":{"result":true},"constant_result":["${word.padStart(64, '0')}"]}""")
                        }
                        "/wallet/triggersmartcontract" -> {
                            requests += "token-draft"
                            val req = checkNotNull(body)
                            check(req["contract_address"].asString() == token && req["owner_address"].asString() == owner
                                && req["function_selector"].asString() == "transfer(address,uint256)"
                                && req["fee_limit"].asLong() == 1_000_000L)
                            val parameters = tokenParameters(draftAmount)
                            check(req["parameter"].asString() == parameters)
                            mapper.createObjectNode().also {
                                it.putObject("result").put("result", true)
                                it.set("transaction", draftJson(draftAmount, tokenTransfer = true))
                            }
                        }
                        "/wallet/getaccount" -> {
                            requests += "account"
                            mapper.createObjectNode().put("address", recipient).put("balance", balance)
                        }
                        else -> {
                            requests += "blocked:${exchange.requestURI.path}"
                            mapper.createObjectNode().put("Error", "Signing or broadcast unavailable in this fixture")
                        }
                    }
                    val bytes = mapper.writeValueAsBytes(answer)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun gateway() = TronDurableGateway(db, DataSourceTransactionManager(db), props, rpc)

        fun withdraw(key: String, gateway: TronDurableGateway = gateway(), tokenTransfer: Boolean = false): String = WalletXServiceImpl().apply {
            walletProperties = props
            tronOutbound = gateway
            withdrawalPolicyGuard = WithdrawalPolicyGuard(mock(WalletChainConfigRepository::class.java),
                mock(WalletWithdrawConfigRepository::class.java))
            addressService = mock(AddressService::class.java) { listOf(Address().apply {
                address = owner; walletCode = "offline-keyless"
            }) }
            hsmRequest = hsm
            rpcClient = rpc
            walletTokenService = tokens
        }.send(SendPo().apply {
            from = owner; to = recipient; chain = ChainType.TRON; amount = BigDecimal.ONE
            if (tokenTransfer) symbol = "OFFLINE"
        }, 7, key)

        fun seed(scope: TronSubmissionJournal.Authority, intent: TronSubmissionJournal.Spend, accepted: Boolean) {
            val local = TronSubmissionJournal(JdbcTemplate(db), manager)
            val run = {
                local.submit(genesis, scope, intent, { TronSubmissionJournal.Prepared(txid, "no-signed-bytes") },
                    { if (accepted) txid else error("simulated uncertainty") }, {})
            }
            if (accepted) run() else assertThrows<BizException> { run() }
        }

        fun fund() = SendFeeServiceImpl().apply {
            tronOutbound = gateway(); rpcClient = rpc; hsmRequest = hsm; tokenService = tokens
            cacheService = rpc.cacheService; waitCollectService = queues
        }.sendFeeTRX()

        fun collect(token: Boolean) {
            row.sendFee = if (token) 1 else 0
            val worker = CollectServiceImpl().apply {
                tronOutbound = gateway(); rpcClient = rpc; hsmRequest = hsm; walletTokenService = tokens
                cacheService = rpc.cacheService; waitCollectService = queues
            }
            if (token) worker.collectTRC() else worker.collectTRX()
        }

        private fun blockJson(height: Long): JsonNode = mapper.createObjectNode()
            .put("blockID", blockId(height)).also { it.putObject("block_header").putObject("raw_data").put("number", height) }

        private fun tokenParameters(amount: Long): String =
            "0".repeat(24) + hex.formatHex(BasicUtils.decode58Check(recipient)!!).drop(2) + amount.toString(16).padStart(64, '0')

        private fun draftJson(amount: Long, tokenTransfer: Boolean = false): JsonNode {
            val now = System.currentTimeMillis()
            val ownerBytes = ByteString.copyFrom(BasicUtils.decode58Check(owner)!!)
            val contract = Chain.Transaction.Contract.newBuilder()
            if (tokenTransfer) {
                val details = Contract.TriggerSmartContract.newBuilder().setOwnerAddress(ownerBytes)
                    .setContractAddress(ByteString.copyFrom(BasicUtils.decode58Check(token)!!))
                    .setData(ByteString.copyFrom(hex.parseHex("a9059cbb" + tokenParameters(amount)))).build()
                contract.setType(Chain.Transaction.Contract.ContractType.TriggerSmartContract).setParameter(Any.pack(details))
            } else {
                val details = Contract.TransferContract.newBuilder().setOwnerAddress(ownerBytes)
                    .setToAddress(ByteString.copyFrom(BasicUtils.decode58Check(recipient)!!)).setAmount(amount).build()
                contract.setType(Chain.Transaction.Contract.ContractType.TransferContract).setParameter(Any.pack(details))
            }
            val raw = Chain.Transaction.raw.newBuilder()
                .setTimestamp(now).setExpiration(now + 60_000)
                .setRefBlockBytes(ByteString.copyFrom(ByteBuffer.allocate(2).putShort(head.toShort()).array()))
                .setRefBlockHash(ByteString.copyFrom(hex.parseHex(blockId(head)).copyOfRange(8,16)))
                .setFeeLimit(if (tokenTransfer) 1_000_000L else 0L)
                .addContract(contract.build()).build().toByteArray()
            return mapper.createObjectNode().put("raw_data_hex", hex.formatHex(raw))
                .put("txID", hex.formatHex(MessageDigest.getInstance("SHA-256").digest(raw)))
        }

        override fun close() = server.stop(0)
    }

    private fun blockId(height: Long): String = HexFormat.of().formatHex(ByteBuffer.allocate(8).putLong(height).array()) + "56".repeat(24)
}
