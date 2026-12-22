package com.wallet.test

import com.wallet.api.config.CorsConfig
import com.wallet.biz.config.WalletProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class DurableEvmCorsTest {
    @Test
    fun `idempotency header is available only in opt-in mode for a configured exact origin`() {
        val trusted = "https://wallet-console.example.invalid"
        val active = preflight(trusted, enabled = true)
        assertThat(active.status).isEqualTo(200)
        assertThat(active.getHeader("Access-Control-Allow-Origin")).isEqualTo(trusted)
        assertThat(active.getHeader("Access-Control-Allow-Headers")).containsIgnoringCase("idempotency-key")
        val inactive = preflight(trusted, enabled = false)
        // Spring can return a partial allow-list. The browser still refuses
        // a requested header absent from it.
        assertThat(inactive.getHeader("Access-Control-Allow-Headers")).containsIgnoringCase("Access_Token")
            .doesNotContainIgnoringCase("Idempotency-Key")
        assertThat(preflight(trusted, enabled = false, headers = "Idempotency-Key").status).isEqualTo(403)
        assertThat(preflight("https://untrusted.example.invalid", enabled = true).status).isEqualTo(403)
    }

    private fun preflight(
        origin: String, enabled: Boolean, headers: String = "Idempotency-Key,Access_Token"
    ): MockHttpServletResponse {
        val filter = CorsConfig().corsFilter(WalletProperties().apply {
            operations.durableEvm = enabled
            cors.allowedOrigins = listOf("https://wallet-console.example.invalid")
        })
        val request = MockHttpServletRequest("OPTIONS", "/wallet/v1/send").apply {
            addHeader("Origin", origin)
            addHeader("Access-Control-Request-Method", "POST")
            addHeader("Access-Control-Request-Headers", headers)
        }
        return MockHttpServletResponse().also { filter.doFilter(request, it, MockFilterChain()) }
    }
}
