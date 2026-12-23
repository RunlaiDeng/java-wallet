package com.wallet.api.controller

import com.wallet.api.scheduler.ChainSyncMetrics
import io.swagger.v3.oas.annotations.Operation
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("admin/monitoring")
class ChainSyncMonitoringController(private val metrics: ChainSyncMetrics) {
    @GetMapping("chain-sync", produces = [MediaType.TEXT_PLAIN_VALUE])
    @Operation(summary = "导出链同步阶段计量，不查询节点或修改钱包状态")
    fun scrape(): ResponseEntity<String> = ResponseEntity.ok()
        .contentType(PROMETHEUS_TEXT)
        .cacheControl(CacheControl.noStore())
        .body(metrics.scrape())

    companion object {
        private val PROMETHEUS_TEXT = MediaType.parseMediaType("text/plain;version=0.0.4;charset=utf-8")
    }
}
