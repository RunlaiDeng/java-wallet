package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SignEthereumPo
import com.wallet.biz.outbound.EvmSignedEnvelope
import com.wallet.biz.signing.ChainSigningService
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import java.math.BigInteger
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.transaction.EthereumTransaction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.utils.Numeric
import tools.jackson.databind.json.JsonMapper

/** Public, synthetic signing vectors only; never calls a wallet keystore, HSM, or node. */
class EvmSignedEnvelopeTest {
    private val seed = "01".repeat(32)
    private val credentials = Credentials.create(seed)
    private val chain = BigInteger("11155111")
    private val nonce = BigInteger("9007199254740993")
    private val gasPrice = BigInteger("1000000000")
    private val gasLimit = BigInteger("21000")
    private val value = BigInteger("1")
    private val to = "0x0000000000000000000000000000000000000002"
    private val expected = EvmSignedEnvelope.Fields(chain, nonce, credentials.address, to, value, gasPrice, gasLimit, "0x")

    @Test
    fun `verified wire fields match both standard Web3j and pinned tokencore synthetic signer outputs`() {
        val web3j = TransactionEncoder.signMessage(
            RawTransaction.createEtherTransaction(nonce, gasPrice, gasLimit, to, value), chain.toLong(), credentials
        )
        assertThat(EvmSignedEnvelope.validate(Numeric.toHexString(web3j), null, expected).hash)
            .isEqualTo(Numeric.toHexString(Hash.sha3(web3j)))
        // This exact RC12 pure codec entry signs a test vector without any keystore.
        val legacy = EthereumTransaction(nonce, gasPrice, gasLimit, to, value, "0x")
        val method = EthereumTransaction::class.java.getDeclaredMethod("signTransaction", Int::class.javaPrimitiveType, ByteArray::class.java)
        check(method.trySetAccessible())
        val coreWire = method.invoke(legacy, chain.toInt(), Numeric.hexStringToByteArray(seed)) as String
        val accepted = EvmSignedEnvelope.validate(coreWire, null, expected)
        assertThat(accepted.hash).isEqualTo(Numeric.toHexString(Hash.sha3(Numeric.hexStringToByteArray(coreWire))))
        assertThat(accepted.raw).startsWith("0x")
    }

    @Test
    fun `different requested network nonce recipients amount gas and data never validate`() {
        val raw = Numeric.toHexString(TransactionEncoder.signMessage(
            RawTransaction.createEtherTransaction(nonce, gasPrice, gasLimit, to, value), chain.toLong(), credentials
        ))
        val actual = EvmSignedEnvelope.validate(raw, null, expected)
        assertThat(EvmSignedEnvelope.validate(raw, actual.hash, expected)).isEqualTo(actual)
        for (different in listOf(
            expected.copy(chainId = BigInteger.ONE), expected.copy(nonce = BigInteger.ONE),
            expected.copy(from = to), expected.copy(to = credentials.address), expected.copy(valueWei = BigInteger.TWO),
            expected.copy(gasPriceWei = BigInteger.TWO), expected.copy(gasLimit = BigInteger.TWO),
            expected.copy(data = "0x01")
        )) assertThrows<BizException> { EvmSignedEnvelope.validate(raw, actual.hash, different) }
        assertThrows<BizException> { EvmSignedEnvelope.validate(raw, "0x" + "11".repeat(32), expected) }
        assertThrows<BizException> { EvmSignedEnvelope.validate(raw + "00", null, expected) }
    }

    @Test
    fun `external signer receives verified chain and lossless large nonce without changing small numeric payloads`() {
        val props = WalletProperties().apply {
            tokencore.ethereumChainId = chain.toString()
            signing.defaultBackend = "EXTERNAL"
            externalSigner.baseUrl = "http://fixture.invalid"
        }
        val builder = RestClient.builder()
        val mockServer = MockRestServiceServer.bindTo(builder).build()
        val service = ChainSigningService(
            mock(HsmXService::class.java), mock(WalletChainConfigRepository::class.java), props,
            JsonMapper.builder().build(), builder.build()
        )
        mockServer.expect(requestTo("http://fixture.invalid/v1/sign"))
            .andExpect(content().json("""{"kind":"signEthereum","payload":{"chainId":"11155111","nonce":42}}"""))
            .andRespond(withSuccess("""{"signedTx":"0x01"}""", MediaType.APPLICATION_JSON))
        mockServer.expect(requestTo("http://fixture.invalid/v1/sign"))
            .andExpect(content().json("""{"kind":"signEthereum","payload":{"chainId":"11155111","nonce":"9007199254740993"}}"""))
            .andRespond(withSuccess("""{"signedTx":"0x02"}""", MediaType.APPLICATION_JSON))
        service.signEthereum("ETHEREUM", SignEthereumPo().apply { nonce = BigInteger.valueOf(42) })
        service.signEthereum("ETHEREUM", SignEthereumPo().apply { nonce = this@EvmSignedEnvelopeTest.nonce })
        assertThrows<BizException> {
            service.signEthereum("ETHEREUM", SignEthereumPo().apply { chainId = "1"; nonce = BigInteger.ONE })
        }
        mockServer.verify()
    }
}
