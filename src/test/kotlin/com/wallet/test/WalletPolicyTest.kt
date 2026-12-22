package com.wallet.test

import com.wallet.api.config.interceptor.RequestInterceptor
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.service.UserService
import com.wallet.biz.service.WhiteService
import com.wallet.biz.signing.SigningBackend
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.biz.domain.po.SendPo
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.data.domain.Page
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.math.BigDecimal

class WalletPolicyTest {
    @Test
    fun `the login and health paths need no wallet token`() {
        val interceptor = RequestInterceptor()
        assertThat(interceptor.preHandle(MockHttpServletRequest("POST", "/admin/login"), MockHttpServletResponse(), Any())).isTrue()
        assertThat(interceptor.preHandle(MockHttpServletRequest("GET", "/actuator/health"), MockHttpServletResponse(), Any())).isTrue()
    }

    @Test
    fun `protected routes go through the allowlist`() {
        val interceptor = RequestInterceptor()
        interceptor.whiteService = mock(WhiteService::class.java) { Page.empty<com.wallet.entity.domain.White>() }
        interceptor.userService = mock(UserService::class.java)
        val request = MockHttpServletRequest("GET", "/wallet/v1/get_hot_address")
        assertThatThrownBy { interceptor.preHandle(request, MockHttpServletResponse(), Any()) }
            .isInstanceOf(BizException::class.java)
        verifyNoInteractions(interceptor.userService)
    }

    @Test
    fun `most permissive wallet operations still require explicit configuration`() {
        val properties = WalletProperties()
        assertThat(properties.operations.keyExportEnabled).isFalse()
        assertThat(properties.externalSigner.allowLocalFallback).isFalse()
        val wallet = WalletXServiceImpl()
        wallet.walletProperties = properties
        val command = SendPo().apply { amount = BigDecimal.ONE }
        assertThatThrownBy { wallet.send(command) }.isInstanceOf(BizException::class.java)
            .hasMessage("Withdrawals are disabled")
    }

    @Test
    fun `unknown signer backend does not become a local key operation`() {
        assertThat(SigningBackend.parse(" external ", SigningBackend.TOKENCORE)).isEqualTo(SigningBackend.EXTERNAL)
        assertThatThrownBy { SigningBackend.parse("misconfigured", SigningBackend.TOKENCORE) }
            .isInstanceOf(IllegalStateException::class.java)
    }
}
