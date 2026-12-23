package com.wallet.api.config

import com.wallet.biz.config.WalletProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.web.filter.CorsFilter
import java.net.URI

@Configuration
class CorsConfig {
    @Bean
    fun corsFilter(properties: WalletProperties): CorsFilter {
        val source = UrlBasedCorsConfigurationSource()
        val origins = properties.cors.allowedOrigins.map(String::trim).filter(String::isNotBlank).distinct()
        if (origins.isNotEmpty()) {
            origins.forEach { origin ->
                val uri = URI.create(origin)
                require(uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null &&
                    uri.path.isNullOrEmpty() && uri.query == null && uri.fragment == null) {
                    "wallet.cors.allowed-origins must contain exact HTTP(S) origins without paths"
                }
            }
            source.registerCorsConfiguration("/**", CorsConfiguration().apply {
                allowedOrigins = origins
                allowedHeaders = listOf("Access_Token", "Content-Type", "Accept") +
                    if (properties.operations.durableEvm || properties.operations.durableTron) listOf("Idempotency-Key") else emptyList()
                allowedMethods = listOf("GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS")
                allowCredentials = false
                maxAge = 3600L
            })
        }
        return CorsFilter(source)
    }
}
