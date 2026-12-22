package com.wallet.biz.config

import org.springframework.boot.restclient.RestTemplateBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.net.http.HttpClient
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.web.client.RestTemplate
import java.time.Duration

@Configuration
open class RestTemplateConfig {

    @Bean
    @Primary
    open fun rest(restTemplateBuilder: RestTemplateBuilder): RestTemplate {
        val restTemplate = restTemplateBuilder
            .connectTimeout(Duration.ofSeconds(10))
            .readTimeout(Duration.ofSeconds(30))
            .build()
        restTemplate.messageConverters.add(OctetStreamJsonConverter())
        return restTemplate
    }

    @Bean
    fun externalSignerClient(builder: RestClient.Builder, properties: WalletProperties): RestClient {
        val config = properties.externalSigner
        require(config.connectTimeoutMs > 0 && config.readTimeoutMs > 0) { "External signer timeouts must be positive" }
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(config.connectTimeoutMs.toLong()))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
        val factory = JdkClientHttpRequestFactory(client).apply {
            setReadTimeout(Duration.ofMillis(config.readTimeoutMs.toLong()))
        }
        return builder.clone().requestFactory(factory).build()
    }

    private class OctetStreamJsonConverter : JacksonJsonHttpMessageConverter() {
        init {
            supportedMediaTypes = listOf(MediaType.APPLICATION_OCTET_STREAM)
        }
    }
}
