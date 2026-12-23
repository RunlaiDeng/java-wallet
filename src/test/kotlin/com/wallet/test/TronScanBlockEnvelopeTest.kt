package com.wallet.test

import com.sun.net.httpserver.HttpServer
import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.handler.service.impl.SynServiceImpl
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.BlockHeightService
import com.wallet.biz.service.DepositService
import com.wallet.biz.service.TokenService
import com.wallet.biz.service.WithdrawService
import com.wallet.biz.utils.BasicUtils
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.BlockHeight
import com.wallet.entity.domain.Deposit
import com.wallet.entity.domain.Token
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.springframework.data.domain.PageImpl
import org.springframework.web.client.RestTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Actual scheduled TRON reader + wallet service, only a read-only loopback REST fixture. */
class TronScanBlockEnvelopeTest {
    private val txid = "13".repeat(32)
    private val recipient = "T-test-recipient"
    private val emptyRoot = "0".repeat(64)
    private val nonEmptyRoot = "4a".repeat(32)
    private val tokenRecipientHex = "31".repeat(20)
    private val tokenOwnerHex = "42".repeat(20)
    private val tokenContractHex = "53".repeat(20)
    private val tokenRecipient = BasicUtils.hexToBase58("41" + tokenRecipientHex)
    private val tokenOwner = BasicUtils.hexToBase58("41" + tokenOwnerHex)
    private val tokenContract = BasicUtils.hexToBase58("41" + tokenContractHex)
    private val mapper = JsonMapper()

    @Test
    fun `HTTP success containing a node error does not checkpoint and corrected response can recover`() {
        Fixture().use { f ->
            f.block = mapper.createObjectNode().put("Error", "synthetic transient node response")
            assertThrows<BizException> { f.scan() }
            assertThat(f.checkpoints).isEmpty()
            assertThat(f.credits).isEmpty()

            f.block = withTransfer(block(12L, nonEmptyRoot))
            f.scan()
            assertThat(f.checkpoints).containsExactly(12L)
            assertThat(f.credits).hasSize(1)
            assertThat(f.credits.single().amount).isEqualByComparingTo("1")
            assertThat(f.credits.single().hash).isEqualTo(txid)
        }
    }

    @Test
    fun `wrong heights and nonempty headers without a transaction list remain retryable`() {
        Fixture().use { f ->
            val wrongHeight = withTransfer(block(13L, nonEmptyRoot))
            val missingList = block(12L, nonEmptyRoot)
            val emptyList = block(12L, nonEmptyRoot).apply { putArray("transactions") }
            val malformedList = block(12L, emptyRoot).put("transactions", false)
            val malformedHeight = block(12L, emptyRoot).apply {
                (path("block_header").path("raw_data") as ObjectNode).put("number", "12")
            }
            for (bad in listOf(wrongHeight, missingList, emptyList, malformedList, malformedHeight)) {
                f.block = bad
                assertThrows<BizException> { f.scan() }
            }
            assertThat(f.checkpoints).isEmpty()
            assertThat(f.credits).isEmpty()
        }
    }

    @Test
    fun `verified empty block can omit transactions or include an explicit empty list`() {
        for (reply in listOf(block(12L, emptyRoot), block(12L, emptyRoot).apply { putArray("transactions") })) {
            Fixture().use { f ->
                f.block = reply
                f.scan()
                assertThat(f.checkpoints).containsExactly(12L)
                assertThat(f.credits).isEmpty()
            }
        }
    }

    @Test
    fun `native deposit requires exact positive SUN and can recover without consuming its height`() {
        Fixture().use { f ->
            val malformed = listOf("-1", "0", "1.5", "\"1234567\"", "9223372036854775808", "null")
            for (value in malformed) {
                f.block = withNativeValue(mapper.readTree(value))
                assertThrows<BizException> { f.scan() }
            }
            f.block = withNativeValue(null)
            assertThrows<BizException> { f.scan() }
            assertThat(f.checkpoints).isEmpty()
            assertThat(f.credits).isEmpty()

            f.block = withNativeValue(mapper.readTree("1345678"))
            f.scan()
            assertThat(f.credits.single().amount).isEqualByComparingTo("1.345678")
            assertThat(f.checkpoints).containsExactly(12L)
        }
    }

    @Test
    fun `an unrelated native transfer cannot block this wallet on missing amount metadata`() {
        Fixture().use { f ->
            f.block = withNativeValue(null, "T-untracked-fixture")
            f.scan()
            assertThat(f.credits).isEmpty()
            assertThat(f.checkpoints).containsExactly(12L)
        }
    }

    @Test
    fun `direct TRC20 credits observed amount and sequential re-read only refreshes the same row`() {
        Fixture(tokenMode = true).use { f ->
            f.block = withToken()
            f.info = tokenInfo(amount = "5a")
            f.scan()
            f.checkpoints.clear()
            f.scan()
            assertThat(f.credits).hasSize(1)
            assertThat(f.credits.single().amount).isEqualByComparingTo("90")
            assertThat(f.refreshed).containsExactly(51L)
            assertThat(f.credits.single().tokenSymbol).isEqualTo("FIX")
        }
    }

    @Test
    fun `TRC20 failed transfer without event cannot be credited from calldata`() {
        Fixture(tokenMode = true).use { f ->
            f.block = withToken()
            f.info = tokenInfo(amount = null, returnedFalse = true)
            f.scan()
            assertThat(f.credits).isEmpty()
            assertThat(f.checkpoints).containsExactly(12L)
        }
    }

    @Test
    fun `TRC20 uncertain or ambiguous receipt leaves the block for retry and can recover`() {
        Fixture(tokenMode = true).use { f ->
            f.block = withToken()
            for (bad in listOf(
                mapper.createObjectNode(), tokenInfo(amount = "5a", height = 13),
                tokenInfo(amount = "5a", duplicate = true), tokenInfo(amount = null)
            )) {
                f.info = bad
                assertThrows<BizException> { f.scan() }
            }
            assertThat(f.credits).isEmpty()
            assertThat(f.checkpoints).isEmpty()
            f.info = tokenInfo(amount = "5a")
            f.scan()
            assertThat(f.credits.single().amount).isEqualByComparingTo("90")
            assertThat(f.checkpoints).containsExactly(12L)
        }
    }

    private fun withToken() = block(12L, nonEmptyRoot).apply {
        val tx = putArray("transactions").addObject().put("txID", txid)
        tx.putArray("ret").addObject().put("contractRet", "SUCCESS")
        tx.putObject("raw_data").putArray("contract").addObject().put("type", "TriggerSmartContract")
            .putObject("parameter").putObject("value")
            .put("owner_address", tokenOwner).put("contract_address", tokenContract)
            .put("data", "a9059cbb" + tokenRecipientHex.padStart(64, '0') + "64".padStart(64, '0'))
    }

    private fun tokenInfo(amount: String?, height: Long = 12, returnedFalse: Boolean = false, duplicate: Boolean = false) =
        mapper.createObjectNode().put("id", txid).put("blockNumber", height).apply {
            putObject("receipt").put("result", "SUCCESS")
            putArray("contractResult").add((if (returnedFalse) "0" else "1").padStart(64, '0'))
            if (amount != null) {
                val event = mapper.createObjectNode().put("address", tokenContractHex)
                    .put("data", amount.padStart(64, '0'))
                event.putArray("topics")
                    .add("ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef")
                    .add(tokenOwnerHex.padStart(64, '0')).add(tokenRecipientHex.padStart(64, '0'))
                val logs = putArray("log").add(event)
                if (duplicate) logs.add(event)
            }
        }

    private fun withNativeValue(amount: JsonNode?, to: String = recipient): ObjectNode =
        withTransfer(block(12L, nonEmptyRoot)).apply {
            val value = path("transactions").path(0).path("raw_data").path("contract").path(0)
                .path("parameter").path("value") as ObjectNode
            value.put("to_address", to)
            if (amount == null) value.remove("amount") else value.set("amount", amount)
        }

    private fun block(height: Long, root: String) = mapper.createObjectNode().apply {
        put("blockID", height.toString(16).padStart(16, '0') + "ab".repeat(24))
        putObject("block_header").putObject("raw_data").put("number", height).put("txTrieRoot", root)
    }

    private fun withTransfer(b: ObjectNode) = b.apply {
        val tx = putArray("transactions").addObject().put("txID", txid)
        tx.putArray("ret").addObject().put("contractRet", "SUCCESS")
        tx.putObject("raw_data").putArray("contract").addObject().put("type", "TransferContract")
            .putObject("parameter").putObject("value")
            .put("to_address", recipient).put("amount", 1_000_000L)
    }

    private inner class Fixture(private val tokenMode: Boolean = false) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        @Volatile var block = block(12L, emptyRoot)
        @Volatile var info = mapper.createObjectNode()
        val checkpoints = CopyOnWriteArrayList<Long>()
        val credits = CopyOnWriteArrayList<Deposit>()
        val refreshed = CopyOnWriteArrayList<Long>()
        private val walletAddress = Address().apply { address = if (tokenMode) tokenRecipient else recipient; autoCollect = 0 }
        private val token = Token().apply { chainType = ChainType.TRON; tokenAddress = tokenContract; tokenSymbol = "FIX" }
        private val cache = mock(CacheService::class.java) {
            when (it.getArgument<SysConfigKey>(0)) {
                SysConfigKey.TRX_API_URL -> "http://127.0.0.1:${server.address.port}"
                SysConfigKey.TRX_SCAN_BACK -> "1"
                else -> error("Unexpected config")
            }
        }
        private val rpc = RpcClient().apply { cacheService = cache; restTemplate = RestTemplate() }
        private val wallet = WalletXServiceImpl().apply {
            walletAddressWithdrawService = mock(WithdrawService::class.java) { emptyList<Any>() }
        }
        init {
            server.createContext("/") { ex ->
                ex.use {
                    val result = when (ex.requestURI.path) {
                        "/wallet/getnowblock" -> this@TronScanBlockEnvelopeTest.block(12L, emptyRoot)
                        "/wallet/getblockbynum" -> {
                            val body = mapper.readTree(ex.requestBody.readAllBytes())
                            check(body["num"].longValue() == 12L)
                            block
                        }
                        "/wallet/gettransactioninfobyid" -> {
                            val req = mapper.readTree(ex.requestBody.readAllBytes())
                            check(req["value"].asString() == txid)
                            info
                        }
                        "/wallet/triggerconstantcontract" -> mapper.createObjectNode().apply {
                            putObject("result").put("result", true)
                            putArray("constant_result").add("0".repeat(64))
                        }
                        else -> error("Read-only TRON fixture does not support ${ex.requestURI.path}")
                    }
                    val body = mapper.writeValueAsBytes(result)
                    ex.responseHeaders.set("content-type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.write(body)
                }
            }
            server.start()
        }

        fun scan() = SynServiceImpl().apply {
            rpcClient = rpc
            cacheService = cache
            walletXService = wallet
            walletAddressService = mock(AddressService::class.java) { listOf(walletAddress) }
            walletTokenService = mock(TokenService::class.java) { if (tokenMode) listOf(token) else emptyList<Any>() }
            walletAddressTransactionService = mock(DepositService::class.java) {
                when (it.method.name) {
                    "getByHash" -> credits.firstOrNull()
                    "findByEntity" -> PageImpl(credits.toList())
                    "insert" -> it.getArgument<Deposit>(0).also { row -> row.id = 51L; credits += row }
                    "refreshConfirmations" -> { refreshed += it.getArgument<Long>(0); null }
                    else -> error("Unexpected deposit method")
                }
            }
            walletBlockHeightService = mock(BlockHeightService::class.java) {
                when (it.method.name) {
                    "findByEntity" -> listOf(BlockHeight().apply {
                        chainType = ChainType.TRON
                        height = checkpoints.lastOrNull() ?: 11
                    })
                    "save" -> it.getArgument<BlockHeight>(0).also { x -> checkpoints += x.height }
                    else -> error("Unexpected checkpoint method")
                }
            }
        }.synTRX()

        override fun close() = server.stop(0)
    }
}
