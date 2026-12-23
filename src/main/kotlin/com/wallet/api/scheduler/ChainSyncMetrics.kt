package com.wallet.api.scheduler

import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Component

@Component
class ChainSyncMetrics {
    // Boot's generic Actuator endpoint is separate from wallet API access control.
    // Keep sync data out of its registry and export it only through the wallet MVC route.
    private val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    internal fun start(): Timer.Sample = Timer.start(registry)

    internal fun stop(sample: Timer.Sample, stage: String, outcome: String) {
        sample.stop(registry.timer("wallet.scheduler.sync.stage", "stage", stage, "outcome", outcome))
    }

    fun scrape(): String = registry.scrape()

    @PreDestroy
    fun close() = registry.close()
}
