package com.wallet.test

import com.google.protobuf.TextFormat
import java.math.BigInteger
import java.security.MessageDigest
import java.util.HexFormat
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.Wallet
import org.consenlabs.tokencore.wallet.model.ChainType
import org.consenlabs.tokencore.wallet.model.Metadata
import org.consenlabs.tokencore.wallet.transaction.TronTransaction
import org.junit.jupiter.api.Test
import org.tron.trident.core.ApiWrapper
import org.tron.trident.core.transaction.BlockId
import org.tron.trident.proto.Chain
import org.tron.trident.proto.Contract
import org.web3j.abi.FunctionEncoder
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.generated.Uint256

/** Packaged-library consumer smoke only. The Java Wallet backend does not route TRON through this method. */
class PackagedTokencoreTrc20ApiCompatibilityTest {
    @Test
    fun `packaged explicit fee overload interoperates with installed Trident protobuf and Web3j ABI offline`() {
        val publicFixture = "0".repeat(63) + "1"
        val owner = "TMVQGm1qAQYVdetCeGRRkTWYYrLXuHK2HC"
        val recipient = "4100000000000000000000000000000000000000ab"
        val token = "4100000000000000000000000000000000000000cd"
        val feeLimit = 17_000_000L
        val amount = BigInteger.ONE.shiftLeft(200).add(BigInteger("124001"))
        val keylessInProduction = object : Wallet(null) {
            override fun getMetadata() = Metadata().apply { chainType = ChainType.TRON }
            override fun getAddress() = owner
            override fun decryptMainKey(password: String) = HexFormat.of().parseHex(publicFixture)
        }
        assertThat(TronTransaction::class.java.protectionDomain.codeSource.location.path)
            .endsWith("/tokencore-3.0.0-rc.33.jar")
        val api = ApiWrapper("127.0.0.1:1", "127.0.0.1:1", publicFixture)
        try {
            val block = ByteArray(32).apply { this[14] = 52 }
            api.enableLocalCreate(BlockId(block, 1200), System.currentTimeMillis() + 60_000)
            val signed = TronTransaction(owner, recipient, token, amount).setClient(api)
                .signTrc20Transaction("legacy-unused", "public-fixture", keylessInProduction, feeLimit)
            val decoded = Chain.Transaction.newBuilder()
            TextFormat.getParser().merge(signed.signedTx, decoded)
            val raw = decoded.rawData
            assertThat(raw.feeLimit).isEqualTo(feeLimit)
            assertThat(raw.contractCount).isEqualTo(1)
            val trigger = raw.getContract(0).parameter.unpack(Contract.TriggerSmartContract::class.java)
            assertThat(trigger.ownerAddress).isEqualTo(ApiWrapper.parseAddress(owner))
            assertThat(trigger.contractAddress).isEqualTo(ApiWrapper.parseAddress(token))
            val expected = FunctionEncoder.encode(Function("transfer",
                listOf(Address("0x" + recipient.drop(2)), Uint256(amount)), emptyList())).removePrefix("0x")
            assertThat(HexFormat.of().formatHex(trigger.data.toByteArray())).isEqualTo(expected)
            assertThat(decoded.signatureList.single().size()).isEqualTo(65)
            assertThat(signed.txHash).isEqualTo(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())))
        } finally {
            api.close()
        }
    }
}
