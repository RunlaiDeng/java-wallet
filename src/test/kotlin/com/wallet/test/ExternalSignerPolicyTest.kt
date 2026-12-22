package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SignBitcoinPo
import com.wallet.biz.signing.ChainSigningService
import com.wallet.hsm.xservice.HsmXService
import com.wallet.repository.WalletChainConfigRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import tools.jackson.databind.json.JsonMapper

class ExternalSignerPolicyTest {
    @Test
    fun `valid mock response never calls local signing`() {
        val fixture = Fixture()
        fixture.server.expect(requestTo("https://signer.test/v1/sign"))
            .andRespond(withSuccess("""{"signedTx":"synthetic-response","txHash":"synthetic-id"}""", MediaType.APPLICATION_JSON))
        val result = fixture.service.signBitcoin("BITCOIN", SignBitcoinPo())
        assertThat(result.signedTx).isEqualTo("synthetic-response")
        assertThat(result.txHash).isEqualTo("synthetic-id")
        fixture.server.verify()
        verifyNoInteractions(fixture.hsm)
    }

    @Test
    fun `external signer cannot select local keys unless explicitly enabled`() {
        val fixture = Fixture()
        fixture.server.expect(requestTo("https://signer.test/v1/sign"))
            .andRespond(withSuccess("""{"mode":"fallback"}""", MediaType.APPLICATION_JSON))
        assertThatThrownBy { fixture.service.signBitcoin("BITCOIN", SignBitcoinPo()) }
            .isInstanceOf(BizException::class.java)
            .hasMessage("External signer requested disabled local fallback")
        fixture.server.verify()
        verifyNoInteractions(fixture.hsm)
    }

    private class Fixture {
        val hsm: HsmXService = mock(HsmXService::class.java)
        private val repo = mock(WalletChainConfigRepository::class.java)
        private val builder = RestClient.builder()
        val server: MockRestServiceServer = MockRestServiceServer.bindTo(builder).build()
        val service = ChainSigningService(
            hsm,
            repo,
            WalletProperties(
                signing = WalletProperties.SigningProps("EXTERNAL"),
                externalSigner = WalletProperties.ExternalSignerProps(baseUrl = "https://signer.test")
            ),
            JsonMapper.builder().build(),
            builder.build()
        )
    }
}
