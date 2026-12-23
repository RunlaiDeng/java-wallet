package com.wallet.test

import com.wallet.api.scheduler.DynamicTaskScheduler
import com.wallet.api.service.RuntimeConfigService
import com.wallet.biz.cache.CacheService
import com.wallet.biz.dict.SysConfigKey
import com.wallet.biz.handler.service.CollectService
import com.wallet.biz.handler.service.SendFeeService
import com.wallet.biz.handler.service.SynService
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletFeeSupplyConfigRepository
import com.wallet.repository.WalletRpcConfigRepository
import com.wallet.repository.WalletSchedulerConfigRepository
import com.wallet.repository.WalletSecurityConfigRepository
import com.wallet.repository.WalletSweepConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock

/** Uses the actual Spring scheduler against local in-memory service doubles; no node calls. */
class ChainSyncSchedulerIsolationTest {
    @Test
    fun `failed Ethereum and Omni sync do not stop TRON or address import in the same cycle`() {
        val calls = mutableListOf<String>()
        val completed = CountDownLatch(1)
        val sync = mock(SynService::class.java) {
            when (it.method.name) {
                "synETH", "synOMNI" -> {
                    synchronized(calls) { calls += it.method.name }
                    throw IllegalStateException("Simulated node unavailable")
                }
                "synTRX", "synImportAddress" -> synchronized(calls) {
                    calls += it.method.name
                    if (it.method.name == "synImportAddress") completed.countDown()
                }
                else -> error("Unexpected scheduled task ${it.method.name}")
            }
            null
        }

        scheduler(sync).run {
            try {
                start()
                assertThat(completed.await(2, TimeUnit.SECONDS))
                    .describedAs("TRON and address import complete even when earlier node calls fail")
                    .isTrue()
                assertThat(synchronized(calls) { calls.toList() })
                    .containsExactly("synETH", "synOMNI", "synTRX", "synImportAddress")
            } finally {
                stop()
            }
        }
    }

    @Test
    fun `healthy configured chain sync keeps its established order and does not invoke disabled tasks`() {
        val calls = mutableListOf<String>()
        val completed = CountDownLatch(1)
        val sync = mock(SynService::class.java) {
            synchronized(calls) {
                calls += it.method.name
                if (it.method.name == "synImportAddress") completed.countDown()
            }
            null
        }

        scheduler(sync).run {
            try {
                start()
                assertThat(completed.await(2, TimeUnit.SECONDS)).isTrue()
                assertThat(synchronized(calls) { calls.toList() })
                    .containsExactly("synETH", "synOMNI", "synTRX", "synImportAddress")
            } finally {
                stop()
            }
        }
    }

    private fun scheduler(sync: SynService): DynamicTaskScheduler {
        val cache = mock(CacheService::class.java) {
            check(it.method.name == "getSysConfig")
            val key = it.getArgument<SysConfigKey>(0)
            if (key == SysConfigKey.SCHEDULER_CHAIN_SYNC_ENABLED) "true" else key.defaultValue
        }
        val runtime = RuntimeConfigService(
            mock(WalletSchedulerConfigRepository::class.java),
            mock(WalletChainConfigRepository::class.java),
            mock(WalletRpcConfigRepository::class.java),
            mock(WalletSweepConfigRepository::class.java),
            mock(WalletWithdrawConfigRepository::class.java),
            mock(WalletFeeSupplyConfigRepository::class.java),
            mock(WalletSecurityConfigRepository::class.java)
        )
        return DynamicTaskScheduler(
            cache, sync, mock(CollectService::class.java), mock(SendFeeService::class.java), runtime
        )
    }
}
