package com.wallet.test

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.rpc.TrxApi
import com.wallet.biz.utils.BasicUtils
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestTemplate
import java.math.BigInteger

/**
 * Published Shasta arguments, replayed through the Wallet RPC client without
 * reaching a node, building a real payment, providing a key, or broadcasting.
 * https://developers.tron.network/docs/trc20-contract-interaction
 */
class TronTestnetAbiCompatibilityTest {
    private val base = "http://127.0.0.1:1"
    private val endpoint = "$base/wallet/triggerconstantcontract"
    private val token = "TG3XXyExBkPp9nzdajDZsozEu4BkaSJozs"
    private val owner = "TPnBjYQEMo4Yd4866KCzXdi4a169KGd63n"
    // The HTTP example queries the same published address used as owner.
    private val balanceAddress = owner
    // Base58Check(0x41 || the recipient in the official HTTP ABI example).
    private val transferAddress = "TBtvCHTpWyPaWRnhNWYBAXxRJUsuJTagWy"
    private val balanceArg = "000000000000000000000000977c20977f412c2a1aa4ef3d49fee5ec4c31cdfb"
    private val transferArgs = "00000000000000000000000015208ef33a926919ed270e2fa61367b2da3753da" +
        "0000000000000000000000000000000000000000000000000000000000000032"
    private val client = RestTemplate()
    private val server = MockRestServiceServer.bindTo(client).build()
    private val api = TrxApi(base, client)

    @Test
    fun `Shasta balanceOf uses the published 20 byte ABI address and exact raw units`() {
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST))
            .andExpect(content().json("""{"contract_address":"$token","owner_address":"$balanceAddress","visible":true,"function_selector":"balanceOf(address)","parameter":"$balanceArg"}"""))
            .andRespond(withSuccess("""{"result":{"result":true},"constant_result":["${"32".padStart(64, '0')}"]}""", MediaType.APPLICATION_JSON))
        assertThat(api.contractBalanceUnits(token, balanceAddress)).isEqualTo(BigInteger.valueOf(50))
        server.verify()
    }

    @Test
    fun `Shasta legacy transfer draft preserves the official 50 units and 100000000 sun budget`() {
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST))
            .andExpect(content().json("""{"contract_address":"$token","owner_address":"$owner","visible":true,"function_selector":"transfer(address,uint256)","parameter":"$transferArgs","fee_limit":100000000}"""))
            .andRespond(withSuccess("""{"result":{"result":true}}""", MediaType.APPLICATION_JSON))
        assertThat(api.contractTransfer(token, owner, transferAddress, 50, 100_000_000)
            .path("result").path("result").asBoolean()).isTrue()
        server.verify()
    }

    @Test
    fun `invalid TRON ABI argument addresses stop before requesting any draft or balance`() {
        val nonTron = BasicUtils.encode58Check(byteArrayOf(0x00) + ByteArray(20) { 0x22 })
        val wrongLength = BasicUtils.encode58Check(byteArrayOf(0x41) + ByteArray(19) { 0x22 })
        val invalidChecksum = balanceAddress.dropLast(1) + "1"
        for (bad in listOf(nonTron, wrongLength, invalidChecksum, "T0")) {
            assertThat(assertThrows<BizException> { api.contractBalanceOf(token, bad) }.code)
                .isEqualTo(ErrorCode.ERROR_PARAM.code)
            assertThat(assertThrows<BizException> { api.contractTransfer(token, owner, bad, 50, 100_000_000) }.code)
                .isEqualTo(ErrorCode.ERROR_PARAM.code)
        }
        server.verify()
    }
}
