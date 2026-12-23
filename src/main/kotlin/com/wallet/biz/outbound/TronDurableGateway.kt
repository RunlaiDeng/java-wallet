package com.wallet.biz.outbound

import com.google.protobuf.Any
import com.google.protobuf.ByteString
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.rpc.RpcClient
import com.wallet.biz.rpc.TrxApi
import com.wallet.biz.utils.BasicUtils
import jakarta.annotation.PostConstruct
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat
import javax.sql.DataSource
import org.consenlabs.tokencore.wallet.transaction.TronTransaction
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.tron.trident.core.key.KeyPair
import org.tron.trident.proto.Chain
import org.tron.trident.proto.Contract
import org.web3j.abi.FunctionEncoder
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.generated.Uint256
import tools.jackson.databind.JsonNode

@Service
class TronDurableGateway(
    source: DataSource,
    manager: PlatformTransactionManager,
    private val properties: WalletProperties,
    private val rpcClient: RpcClient
) {
    private val jdbc = JdbcTemplate(source)
    private val journal = TronSubmissionJournal(jdbc, manager)
    val enabled: Boolean get() = properties.operations.durableTron

    @PostConstruct
    fun verifySchema() {
        if (!enabled) return
        network()
        val engine = jdbc.queryForObject(
            """SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
               AND TABLE_NAME='wallet_tron_submission'""".trimIndent(), String::class.java
        )
        check("InnoDB".equals(engine, ignoreCase = true)) { "Durable TRON requires its InnoDB journal" }
        jdbc.queryForList("SELECT network_ref,scope_ref,source_ref,fingerprint,attempt,phase,active_guard,tx_ref FROM wallet_tron_submission WHERE 1=0")
        val indexParts = jdbc.query(
            """SELECT INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME, NON_UNIQUE, SUB_PART FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='wallet_tron_submission'""".trimIndent(),
            RowMapper { row, _ ->
                TronJournalSchema.IndexPart(row.getString("INDEX_NAME"), row.getInt("SEQ_IN_INDEX"),
                    row.getString("COLUMN_NAME"), row.getInt("NON_UNIQUE") == 0, row.getObject("SUB_PART") == null)
            }
        )
        TronJournalSchema.requireIndexes(indexParts)
        val nullable = jdbc.queryForObject(
            """SELECT IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
               AND TABLE_NAME='wallet_tron_submission' AND COLUMN_NAME='active_guard'""".trimIndent(), String::class.java
        )
        check(nullable == "YES") { "The durable TRON sender hold must be releasable after an acknowledgment" }
    }

    fun withdrawalStatus(operator: Long?, key: String?): TronSubmissionStatus? =
        status(TronSubmissionJournal.Authority.withdrawal(operator, key))

    internal fun status(authority: TronSubmissionJournal.Authority): TronSubmissionStatus? =
        journal.status(network(), authority)

    internal fun submit(
        authority: TronSubmissionJournal.Authority,
        source: String,
        recipient: String,
        token: String?,
        units: Long,
        feeLimit: Long?,
        privateKey: () -> String,
        onAcknowledged: (String) -> Unit
    ): TronSubmissionJournal.Ack {
        val network = network()
        val intent = try {
            TronSubmissionJournal.Spend(source, recipient, token, units, feeLimit)
                .also { TronDraftVerifier.requireAddresses(it) }
        } catch (_: IllegalArgumentException) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Invalid durable TRON payment intent")
        }
        val api by lazy { rpcClient.trxApi() }
        val verifier = TronDraftVerifier(Clock.systemUTC())
        return journal.submitVerified(network, authority, intent, inspect = {
            verifyNetwork(api, network)
            val draft = if (token == null) api.createTransaction(recipient, source, units)
                else api.triggerTokenDraft(token, source, verifier.arguments(intent), checkNotNull(feeLimit))
            val reviewed = verifier.review(draft, intent)
            val height = verifier.referenceHeight(reviewed, api.getNowBlock())
            verifier.verifyReference(reviewed, height, api.getBlockByNum(height))
            reviewed
        }, ensureFresh = { verifier.ensureFresh(it) }, sign = { reviewed ->
            val hex = HexFormat.of()
            val key = try { hex.parseHex(privateKey().removePrefix("0x")) }
                catch (_: Exception) { throw BizException(ErrorCode.HSM_CONNECT_FAILURE.code, "TRON signer unavailable") }
            try {
                if (key.size != 32 || KeyPair(hex.formatHex(key)).toBase58CheckAddress() != source)
                    throw BizException(ErrorCode.HSM_CONNECT_FAILURE.code, "TRON signer does not match the requested account")
                val signed = TronTransaction.signPreparedTransaction(reviewed.unsigned, key)
                if (TronSubmissionJournal.transactionId(signed.txHash) != reviewed.id)
                    throw BizException(ErrorCode.HSM_CONNECT_FAILURE.code, "TRON signer did not preserve the verified transaction")
                TronSubmissionJournal.Prepared(reviewed.id, signed.signedTx)
            } finally {
                key.fill(0)
            }
        }, broadcast = {
            if (network != network()) throw unavailable()
            verifyNetwork(api, network)
            api.broadcastPreparedHex(it.wire, it.transactionId)
        }, onAcknowledged = onAcknowledged)
    }

    private fun verifyNetwork(api: TrxApi, expected: String) {
        val node = TronDraftVerifier.block(api.getBlockByNum(0))
        if (node.height != 0L || node.id != expected) throw unavailable()
    }

    private fun network(): String {
        if (!enabled) throw BizException(ErrorCode.ERROR_PARAM.code, "Durable TRON is not enabled")
        return TronSubmissionJournal.transactionId(properties.operations.tronGenesisBlockId)
            ?: throw BizException(ErrorCode.ERROR_PARAM.code, "Durable TRON requires a pinned genesis block ID")
    }

    private fun unavailable() = BizException(ErrorCode.API_NETWORK_BUSY.code, "TRON node does not match the configured network")
}

/** Uses Trident protobuf and Web3j ABI codecs; checks an unsigned draft before requesting a key. */
internal class TronDraftVerifier(private val clock: Clock) {
    internal data class Reviewed(val unsigned: Chain.Transaction, val id: String)
    internal data class Block(val height: Long, val id: String)

    fun arguments(intent: TronSubmissionJournal.Spend): String = HEX.formatHex(callData(intent)).drop(8)

    fun review(candidate: JsonNode, intent: TronSubmissionJournal.Spend): Reviewed = validated {
        val id = candidate.get("txID")
        val rawHex = candidate.get("raw_data_hex")
        require(id?.isString == true && rawHex?.isString == true && !candidate.has("Error") && !candidate.has("signature"))
        val expectedId = requireNotNull(TronSubmissionJournal.transactionId(id.asString()))
        val rawText = rawHex.asString()
        require(rawText.length in 2..16384 && rawText.length % 2 == 0)
        val bytes = HEX.parseHex(rawText)
        require(HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) == expectedId)
        val raw = Chain.Transaction.raw.parseFrom(bytes)
        require(raw.toByteArray().contentEquals(bytes))
        val now = clock.millis()
        require(raw.expiration > now && raw.expiration <= now + 600_000 &&
            raw.timestamp in (now - 600_000)..(now + 60_000))
        require(raw.contractCount == 1 && raw.authsCount == 0 && raw.data.isEmpty && raw.scripts.isEmpty &&
            raw.unknownFields.asMap().isEmpty() && raw.refBlockBytes.size() == 2 && raw.refBlockHash.size() == 8)
        val contract = if (intent.contract == null) {
            require(raw.feeLimit == 0L)
            Chain.Transaction.Contract.newBuilder().setType(Chain.Transaction.Contract.ContractType.TransferContract)
                .setParameter(Any.pack(Contract.TransferContract.newBuilder()
                    .setOwnerAddress(address(intent.source)).setToAddress(address(intent.recipient))
                    .setAmount(intent.units).build())).build()
        } else {
            require(raw.feeLimit == intent.feeLimit)
            Chain.Transaction.Contract.newBuilder().setType(Chain.Transaction.Contract.ContractType.TriggerSmartContract)
                .setParameter(Any.pack(Contract.TriggerSmartContract.newBuilder().setOwnerAddress(address(intent.source))
                    .setContractAddress(address(intent.contract)).setData(ByteString.copyFrom(callData(intent))).build())).build()
        }
        require(contract == raw.getContract(0))
        Reviewed(Chain.Transaction.newBuilder().setRawData(raw).build(), expectedId)
    }

    fun ensureFresh(draft: Reviewed) = validated {
        require(draft.unsigned.rawData.expiration > clock.millis() + 2_000)
    }

    fun referenceHeight(draft: Reviewed, headResponse: JsonNode): Long = validated {
        val head = block(headResponse).height
        val raw = draft.unsigned.rawData
        val low = ByteBuffer.wrap(raw.refBlockBytes.toByteArray()).short.toInt() and 0xffff
        val window = head - (head and 0xffff)
        val candidate = window + low
        val height = if (candidate > head) candidate - 65536 else candidate
        require(height >= 0 && head - height <= 32 && (raw.refBlockNum == 0L || raw.refBlockNum == height))
        height
    }

    fun verifyReference(draft: Reviewed, height: Long, reference: JsonNode) = validated {
        val block = block(reference)
        require(block.height == height &&
            HEX.parseHex(block.id).copyOfRange(8, 16).contentEquals(draft.unsigned.rawData.refBlockHash.toByteArray()))
    }

    companion object {
        private val HEX = HexFormat.of()

        fun block(response: JsonNode): Block = validated {
            val id = response.get("blockID")
            val header = response.get("block_header")?.get("raw_data")
            require(id?.isString == true && header?.isObject == true && !response.has("Error"))
            val hash = requireNotNull(TronSubmissionJournal.transactionId(id.asString()))
            val heightField = header.get("number")
            val height = if (heightField == null) 0L else {
                require(heightField.isIntegralNumber)
                heightField.bigIntegerValue().longValueExact()
            }
            require(height >= 0 && ByteBuffer.wrap(HEX.parseHex(hash)).long == height)
            Block(height, hash)
        }

        fun requireAddresses(intent: TronSubmissionJournal.Spend) {
            address(intent.source); address(intent.recipient); intent.contract?.let(::address)
        }

        private fun address(base58: String): ByteString {
            require(base58.length == 34)
            val decoded = requireNotNull(BasicUtils.decode58Check(base58))
            require(decoded.size == 21 && decoded[0] == 0x41.toByte() && BasicUtils.encode58Check(decoded) == base58)
            return ByteString.copyFrom(decoded)
        }

        private fun callData(intent: TronSubmissionJournal.Spend): ByteArray = HEX.parseHex(
            FunctionEncoder.encode(Function("transfer", listOf(
                Address(BigInteger(1, address(intent.recipient).substring(1).toByteArray())), Uint256(intent.units.toBigInteger())
            ), emptyList())).removePrefix("0x")
        )

        private fun <T> validated(block: () -> T): T = try { block() } catch (_: Exception) {
            throw BizException(ErrorCode.API_NETWORK_BUSY.code, "Could not verify the prepared TRON transaction")
        }
    }
}

internal object TronJournalSchema {
    data class IndexPart(val index: String, val order: Int, val column: String?, val unique: Boolean, val fullColumn: Boolean)

    fun requireIndexes(parts: List<IndexPart>) {
        val admissible = parts.groupBy { it.index }.mapNotNull { (index, entries) ->
            val sorted = entries.sortedBy { it.order }
            if (sorted.any { !it.unique || !it.fullColumn || it.column == null } ||
                sorted.map { it.order } != (1..sorted.size).toList()) null
            else index to sorted.map { it.column!!.lowercase() }
        }.toMap()
        check(admissible["PRIMARY"] == listOf("network_ref", "scope_ref")) {
            "Durable TRON requires its exact network-and-intent primary key"
        }
        check(admissible.any { (name, columns) ->
            name != "PRIMARY" && columns == listOf("network_ref", "source_ref", "active_guard")
        }) { "Durable TRON requires the exact single active-sender unique index" }
    }
}
