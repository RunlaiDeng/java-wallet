package com.wallet.biz.outbound

import java.math.BigInteger
import org.web3j.crypto.Hash
import org.web3j.crypto.SignedRawTransaction
import org.web3j.crypto.TransactionDecoder
import org.web3j.crypto.TransactionEncoder
import org.web3j.utils.Numeric

/** Verify the existing standard EIP-155 signer output using the installed Web3j library. */
internal object EvmSignedEnvelope {
    data class Fields(
        val chainId: BigInteger, val nonce: BigInteger, val from: String, val to: String,
        val valueWei: BigInteger, val gasPriceWei: BigInteger, val gasLimit: BigInteger, val data: String
    )
    data class Validated(val raw: String, val hash: String)

    fun validate(raw: String?, reportedHash: String?, expected: Fields): Validated = try {
        val canonical = EvmOutboundFields.signedHex(raw)
        val tx = TransactionDecoder.decode(canonical) as? SignedRawTransaction ?: throw EvmOutboundFields.badSigner()
        val bytes = Numeric.hexStringToByteArray(canonical)
        if (!tx.type.isLegacy || tx.chainId != expected.chainId.longValueExact() ||
            tx.nonce != expected.nonce || EvmOutboundFields.address(tx.from) != expected.from ||
            EvmOutboundFields.address(tx.to) != expected.to || tx.value != expected.valueWei ||
            tx.gasPrice != expected.gasPriceWei || tx.gasLimit != expected.gasLimit ||
            EvmOutboundFields.data(tx.data) != expected.data ||
            !bytes.contentEquals(TransactionEncoder.encode(tx, tx.signatureData))
        ) throw EvmOutboundFields.badSigner()
        val hash = Numeric.toHexString(Hash.sha3(bytes))
        if (reportedHash != null && EvmOutboundFields.hash(reportedHash) != hash) throw EvmOutboundFields.badSigner()
        Validated(canonical, hash)
    } catch (_: Exception) {
        throw EvmOutboundFields.badSigner()
    }
}
