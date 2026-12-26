package com.wallet.biz.rpc

import com.wallet.biz.domain.DecodedTransferInput
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.utils.BasicUtils
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import org.consenlabs.tokencore.foundation.utils.NumericUtil
import org.slf4j.LoggerFactory
import org.springframework.web.client.RestTemplate
import java.math.BigInteger
import java.util.HexFormat

class TrxApi(val url: String, val restTemplate: RestTemplate) {

    private val logger = LoggerFactory.getLogger(TrxApi::class.java)

    val callAddress = "TM1zzNDZD2DPASbKcgdVoTYhfmYgtfwx9R"

    fun easyTransferByPrivate(
        privateKey: String,
        fromAddress: String,
        toAddress: String,
        amount: Long
    ): String {
        val res = createTransaction(toAddress, fromAddress, amount)
        val signedTransaction = signTransactionLocally(res, privateKey)
        return submitLegacy(signedTransaction)
    }

    fun easyTransferContractByPrivate(
        privateKey: String,
        contractAddress: String,
        fromAddress: String,
        toAddress: String,
        amount: Long,
        feeLimit: Long
    ): String {
        val res = contractTransfer(contractAddress, fromAddress, toAddress, amount, feeLimit)
        val signedTransaction = signTransactionLocally(res["transaction"], privateKey)
        return submitLegacy(signedTransaction)
    }

    /** Return only a matching acknowledgement; keep ambiguity visible to the caller. */
    internal fun submitLegacy(signedTransaction: JsonNode): String {
        val expected = transactionId(signedTransaction.get("txID"))
            ?: throw unavailable("Missing attempted TRON transaction ID")
        return try {
            broadcastTransaction(signedTransaction)
            expected
        } catch (_: Exception) {
            throw unavailable("TRON broadcast was not acknowledged for $expected; reconcile the original before retrying")
        }
    }

    /** A FullNode acknowledgement is not inclusion, execution or payment finality. */
    fun broadcastTransaction(signedTransaction: JsonNode): JsonNode {
        val expected = transactionId(signedTransaction.get("txID")) ?: throw unavailable("Missing attempted TRON transaction ID")
        return post("$url/wallet/broadcasttransaction", signedTransaction).also { requireAcknowledgement(it, expected) }
    }

    internal fun broadcastPreparedHex(signedHex: String, expected: String): String {
        val verified = transactionId(expected) ?: throw unavailable("Missing attempted TRON transaction ID")
        val response = post("$url/wallet/broadcasthex", mapOf("transaction" to signedHex))
        return requireAcknowledgement(response, verified)
    }

    private fun requireAcknowledgement(response: JsonNode, expected: String): String {
        val accepted = response.get("result")
        val code = response.get("code")
        if (!response.isObject || response.has("Error") || accepted?.isBoolean != true || !accepted.asBoolean() ||
            (code != null && (!code.isString || code.asString() != "SUCCESS")) ||
            transactionId(response.get("txid")) != expected) {
            throw unavailable("TRON node did not acknowledge the attempted transaction")
        }
        return expected
    }

    private fun transactionId(value: JsonNode?): String? =
        if (value?.isString == true) transactionId(value.asString()) else null

    private fun transactionId(value: String): String? =
        value.takeIf { it.length == 64 && HASH.matches(it) }?.lowercase()

    private companion object {
        val HASH = Regex("[a-fA-F0-9]{64}")
    }

    /**
     * Local offline signing using ECDSA secp256k1 - private key never leaves the process.
     * This replaces the old approach of sending private keys to a remote HTTP endpoint.
     */
    private fun signTransactionLocally(transaction: JsonNode, privateKey: String): JsonNode {
        val txId = transaction["txID"]?.asText()
            ?: throw BizException(-1, "Transaction has no txID field")
        val rawDataHex = transaction["raw_data_hex"]?.asText()
            ?: throw BizException(-1, "Transaction has no raw_data_hex field")

        val txIdBytes = NumericUtil.hexToBytes(txId)
        val privKeyBytes = NumericUtil.hexToBytes(privateKey)

        val ecKey = org.bitcoinj.core.ECKey.fromPrivate(privKeyBytes, false)
        val signature = ecKey.sign(org.bitcoinj.core.Sha256Hash.wrap(txIdBytes))

        val sigBytes = ByteArray(65)
        val rBytes = signature.r.toByteArray()
        val sBytes = signature.s.toByteArray()
        System.arraycopy(rBytes, Math.max(0, rBytes.size - 32), sigBytes, Math.max(0, 32 - rBytes.size), Math.min(32, rBytes.size))
        System.arraycopy(sBytes, Math.max(0, sBytes.size - 32), sigBytes, Math.max(0, 64 - sBytes.size), Math.min(32, sBytes.size))
        var recId = -1
        for (i in 0..3) {
            val recovered = org.bitcoinj.core.ECKey.recoverFromSignature(i, signature, org.bitcoinj.core.Sha256Hash.wrap(txIdBytes), false)
            if (recovered != null && recovered.pubKeyPoint == ecKey.pubKeyPoint) {
                recId = i
                break
            }
        }
        sigBytes[64] = recId.toByte()

        val signatureHex = NumericUtil.bytesToHex(sigBytes)

        val signedTx = obj.createObjectNode()
        signedTx.set("raw_data", transaction["raw_data"] ?: error("Missing transaction payload"))
        signedTx.put("raw_data_hex", rawDataHex)
        signedTx.put("txID", txId)
        val sigArray = signedTx.putArray("signature")
        sigArray.add(signatureHex)

        return signedTx
    }

    fun easyTransferByPrivate(privateKey: String, toAddress: String, amount: Long): String {
        val fromAddress = getAddressFromPrivateKey(privateKey)
        return easyTransferByPrivate(privateKey, fromAddress, toAddress, amount)
    }

    private fun getAddressFromPrivateKey(privateKey: String): String {
        val ecKey = org.bitcoinj.core.ECKey.fromPrivate(NumericUtil.hexToBytes(privateKey), false)
        val pubKeyBytes = ecKey.pubKeyPoint.getEncoded(false)
        val addressBytes = ByteArray(21)
        addressBytes[0] = 0x41
        val hash = org.web3j.crypto.Hash.sha3(pubKeyBytes.copyOfRange(1, pubKeyBytes.size))
        System.arraycopy(hash, 12, addressBytes, 1, 20)
        return BasicUtils.encode58Check(addressBytes)
    }

    fun accounts(address: String): JsonNode {
        val map = hashMapOf(
            "address" to address,
            "visible" to true
        )
        return try {
            post("$url/wallet/getaccount", map)
        } catch (e: Exception) {
            throw BizException(-1, "地址有误")
        }
    }

    fun decodeTransferInput(inputData: String): DecodedTransferInput {
        val i = DecodedTransferInput()
        try {
            i.methodID = inputData.substring(0, 8)
            var addressHex = inputData.substring(30, 72)
            if (addressHex.substring(0, 2) == "00") addressHex = addressHex.replaceRange(0, 2, "41")
            i.to = BasicUtils.hexToBase58(addressHex)
            i.value = NumericUtil.hexToBigInteger(inputData.substring(72))
            i.pass = true
        } catch (e: Exception) {
            i.pass = false
        }
        return i
    }

    fun getBlockByNum(num: Long): JsonNode {
        val map = hashMapOf(
            "num" to num,
            "visible" to true
        )
        return post("$url/wallet/getblockbynum", map)
    }

    fun getNowBlock(): JsonNode {
        return get("$url/wallet/getnowblock")
    }

    internal fun observeTokenCredit(id: String, height: Long, token: String, sender: String, recipient: String): BigInteger {
        val expected = transactionId(id) ?: throw TronObservedTokenCredit.unavailable()
        val reply = try {
            post("$url/wallet/gettransactioninfobyid", mapOf("value" to expected))
        } catch (_: Exception) {
            throw TronObservedTokenCredit.unavailable()
        }
        return TronObservedTokenCredit.units(reply, expected, height, token, sender, recipient)
    }

    fun createTransaction(toAddress: String, ownerAddress: String, amount: Long): JsonNode {
        val map =
            hashMapOf("to_address" to toAddress, "owner_address" to ownerAddress, "amount" to amount, "visible" to true)
        return post("$url/wallet/createtransaction", map)
    }

    internal fun triggerTokenDraft(contract: String, source: String, arguments: String, feeLimit: Long): JsonNode {
        val body = mapOf("contract_address" to contract, "owner_address" to source,
            "function_selector" to "transfer(address,uint256)", "parameter" to arguments,
            "fee_limit" to feeLimit, "call_value" to 0, "visible" to true)
        val reply = post("$url/wallet/triggersmartcontract", body)
        val ok = reply.get("result")?.get("result")
        val draft = reply.get("transaction")
        if (ok?.isBoolean != true || !ok.asBoolean() || draft?.isObject != true || reply.has("Error"))
            throw unavailable("TRON node could not prepare the reviewed token payment")
        return draft
    }

    fun contractTransfer(
        contractAddress: String,
        fromAddress: String,
        toAddress: String,
        amount: Long,
        feeLimit: Long
    ): JsonNode {
        val parameter = abiAddressWord(toAddress) +
            NumericUtil.bigIntegerToHexWithZeroPadded(amount.toBigInteger(), 64)
        return triggerConstantContract(contractAddress, "transfer(address,uint256)", fromAddress, parameter, feeLimit)
    }

    fun contractBalanceOf(contractAddress: String, address: String): JsonNode {
        val parameter = abiAddressWord(address)
        return triggerConstantContract(contractAddress, "balanceOf(address)", address, parameter)
    }

    /** The 0x41 prefix belongs to the TRON address, not the 20-byte ABI argument. */
    private fun abiAddressWord(address: String): String {
        val decoded = try {
            if (address.length == 34) BasicUtils.decode58Check(address) else null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (decoded?.size != 21 || decoded[0] != 0x41.toByte())
            throw BizException(ErrorCode.ERROR_PARAM.code, "Invalid TRON address for ABI argument")
        return "0".repeat(24) + HexFormat.of().formatHex(decoded, 1, 21)
    }

    /** Spending code must not reinterpret an unavailable read as a zero account balance. */
    fun accountBalanceSun(address: String): Long = try {
        val account = accounts(address)
        val owner = account.get("address")
        check(account.isObject && !account.has("Error") && owner?.isString == true && owner.asString() == address)
        val balance = account.get("balance")
        // Protobuf JSON may omit zero-valued fields, but only an identified
        // successful account response can justify treating omission as zero.
        if (balance == null) 0L
        else {
            val raw = when {
                balance.isIntegralNumber -> balance.bigIntegerValue().toString()
                balance.isString -> balance.asString()
                else -> error("Invalid native balance type")
            }
            check(Regex("0|[1-9][0-9]{0,18}").matches(raw))
            raw.toLong()
        }
    } catch (_: Exception) {
        throw unavailable("TRON account balance could not be verified")
    }

    fun contractBalanceUnits(contractAddress: String, address: String): BigInteger =
        readConstantWord { contractBalanceOf(contractAddress, address) }

    fun contractDecimals(contractAddress: String): Int {
        val value = readConstantWord { triggerConstantContract(contractAddress, "decimals()", callAddress) }
        if (value.bitLength() > 8) throw unavailable("TRC-20 decimals could not be verified")
        return value.toInt()
    }

    private fun readConstantWord(query: () -> JsonNode): BigInteger = try {
        val node = query()
        val success = node.get("result")?.get("result")
        val response = node.get("constant_result")
        check(success?.isBoolean == true && success.asBoolean() && response?.isArray == true && response.size() == 1)
        val word = response[0]
        check(word.isString && Regex("[A-Fa-f0-9]{64}").matches(word.asString()))
        word.asString().toBigInteger(16)
    } catch (_: Exception) {
        throw unavailable("TRC-20 contract response could not be verified")
    }

    private fun unavailable(message: String) = BizException(ErrorCode.API_NETWORK_BUSY.code, message)

    fun triggerConstantContract(contractAddress: String, functionSelector: String, ownerAddress: String): JsonNode {
        val map = hashMapOf(
            "contract_address" to contractAddress,
            "function_selector" to functionSelector,
            "owner_address" to ownerAddress,
            "visible" to true
        )
        return post("$url/wallet/triggerconstantcontract", map)
    }

    fun triggerConstantContract(
        contractAddress: String,
        functionSelector: String,
        ownerAddress: String,
        parameter: String
    ): JsonNode {
        val map = hashMapOf(
            "contract_address" to contractAddress,
            "function_selector" to functionSelector,
            "owner_address" to ownerAddress,
            "parameter" to parameter,
            "visible" to true
        )
        return post("$url/wallet/triggerconstantcontract", map)
    }

    fun triggerConstantContract(
        contractAddress: String,
        functionSelector: String,
        ownerAddress: String,
        parameter: String,
        feeLimit: Long
    ): JsonNode {
        val map = hashMapOf(
            "contract_address" to contractAddress,
            "function_selector" to functionSelector,
            "owner_address" to ownerAddress,
            "parameter" to parameter,
            "fee_limit" to feeLimit,
            "visible" to true
        )
        return post("$url/wallet/triggerconstantcontract", map)
    }

    private fun post(url: String, body: Any): JsonNode {
        return restTemplate.postForObject(url, obj.writeValueAsString(body), JsonNode::class.java)!!
    }

    private fun get(url: String): JsonNode {
        return restTemplate.getForObject(url, JsonNode::class.java)!!
    }

    fun getTransactionInfo(txid: String): JsonNode {
        return get("https://apilist.tronscan.org/api/transaction-info?hash=$txid")
    }

    private val obj = JsonMapper.builder().build()
}
