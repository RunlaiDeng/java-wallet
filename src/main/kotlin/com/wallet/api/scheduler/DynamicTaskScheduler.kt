package com.wallet.api.scheduler

import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.handler.service.CollectService
import com.wallet.biz.handler.service.SendFeeService
import com.wallet.biz.handler.service.SynService
import com.wallet.api.service.RuntimeConfigService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.slf4j.LoggerFactory
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.stereotype.Component
import java.time.Duration

@Component
@ConditionalOnProperty(prefix = "wallet.scheduler", name = ["enabled"], havingValue = "true")
class DynamicTaskScheduler(
    private val cacheService: CacheService,
    private val synService: SynService,
    private val collectService: CollectService,
    private val sendFeeService: SendFeeService,
    private val runtimeConfigService: RuntimeConfigService,
    private val syncMetrics: ChainSyncMetrics? = null
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val scheduler = ThreadPoolTaskScheduler()

    @PostConstruct
    fun start() {
        scheduler.poolSize = 4
        scheduler.setThreadNamePrefix("wallet-scheduler-")
        scheduler.initialize()
        register("deposit", SysConfigKey.SCHEDULER_DEPOSIT_SCAN_MS, SysConfigKey.SCHEDULER_DEPOSIT_SCAN_ENABLED) { synService.synDeposit() }
        register(
            "sync",
            SysConfigKey.SCHEDULER_CHAIN_SYNC_MS,
            SysConfigKey.SCHEDULER_CHAIN_SYNC_ENABLED
        ) {
            runSyncStage(SyncStage.ETHEREUM, synService::synETH)
            runSyncStage(SyncStage.OMNI, synService::synOMNI)
            runSyncStage(SyncStage.TRON, synService::synTRX)
            runSyncStage(SyncStage.ADDRESS_IMPORT, synService::synImportAddress)
        }
        register("sweep", SysConfigKey.SCHEDULER_SWEEP_MS, SysConfigKey.SCHEDULER_SWEEP_ENABLED) {
            collectService.collectETH(); collectService.collectOMNI(); collectService.collectTRX(); collectService.collectTRC(); collectService.collectERC()
        }
        register("fee", SysConfigKey.SCHEDULER_FEE_SUPPLY_MS, SysConfigKey.SCHEDULER_FEE_SUPPLY_ENABLED) {
            sendFeeService.sendFeeETH(); sendFeeService.sendFeeTRX()
        }
    }

    @PreDestroy
    fun stop() {
        scheduler.shutdown()
    }

    private enum class SyncStage(val logName: String, val metricTag: String) {
        ETHEREUM("Ethereum", "ethereum"),
        OMNI("Omni", "omni"),
        TRON("TRON", "tron"),
        ADDRESS_IMPORT("address import", "address_import")
    }

    private fun runSyncStage(stage: SyncStage, task: () -> Unit) {
        val metrics = syncMetrics
        val sample = metrics?.start()
        var outcome = "error"
        try {
            task()
            outcome = "returned"
        } catch (e: InterruptedException) {
            outcome = "interrupted"
            Thread.currentThread().interrupt()
            throw e
        } catch (e: Exception) {
            // A disabled/misconfigured or unavailable node must not skip unrelated sync stages.
            log.error("wallet chain synchronization stage {} failed ({})", stage.logName, e.javaClass.simpleName)
        } finally {
            // Bound tag values to this enum and the outcome; do not attach exception or RPC details.
            if (metrics != null && sample != null) metrics.stop(sample, stage.metricTag, outcome)
        }
    }

    private fun register(name: String, intervalKey: SysConfigKey, enabledKey: SysConfigKey, task: () -> Unit) {
        scheduler.scheduleWithFixedDelay({
            try {
                if (readEnabled(name, enabledKey)) task()
            } catch (e: Exception) {
                log.error("wallet scheduled task {} failed ({})", name, e.javaClass.simpleName)
            }
        }, Duration.ofMillis(readInterval(name, intervalKey)))
    }

    private fun readEnabled(name: String, fallbackKey: SysConfigKey): Boolean {
        val cfg = runtimeConfigService.schedulerDefault()
        return when (name) {
            "deposit" -> cfg?.depositScanEnabled
            "sweep" -> cfg?.sweepEnabled
            "fee" -> cfg?.feeSupplyEnabled
            else -> null
        } ?: (cacheService.getSysConfig(fallbackKey).lowercase() == "true")
    }

    private fun readInterval(name: String, fallbackKey: SysConfigKey): Long {
        val cfg = runtimeConfigService.schedulerDefault()
        return when (name) {
            "deposit" -> cfg?.depositScanIntervalMs
            "sweep" -> cfg?.sweepIntervalMs
            "fee" -> cfg?.feeSupplyIntervalMs
            else -> null
        }.let { configured ->
            val default = fallbackKey.defaultValue.toLong()
            val interval = configured ?: cacheService.getSysConfig(fallbackKey).toLongOrNull() ?: default
            if (interval < 1000) {
                log.warn("Ignoring interval under one second for wallet task {}; using default", name)
                default
            } else interval
        }
    }
}
