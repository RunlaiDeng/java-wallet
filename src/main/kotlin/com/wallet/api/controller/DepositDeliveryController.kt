package com.wallet.api.controller

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.service.DepositDeliveryService
import com.wallet.entity.domain.User
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestAttribute
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/wallet/v2/deposits")
class DepositDeliveryController(
    private val properties: WalletProperties,
    private val delivery: DepositDeliveryService
) {
    @GetMapping
    fun pending(
        @RequestAttribute(name = "user", required = false) caller: User?,
        @RequestParam(defaultValue = "100") limit: String
    ): ResponseEntity<List<DepositDeliveryService.DepositEvent>> {
        denied(caller)?.let { return ResponseEntity.status(it).cacheControl(CacheControl.noStore()).build() }
        val count = limit.toIntOrNull()?.takeIf { it in 1..DepositDeliveryService.MAX_BATCH }
            ?: return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(delivery.pending(count))
    }

    @PostMapping("/ack", "/{id}/ack")
    fun acknowledge(
        @RequestAttribute(name = "user", required = false) caller: User?,
        @PathVariable(name = "id", required = false) id: String?
    ): ResponseEntity<Void> {
        denied(caller)?.let { return ResponseEntity.status(it).cacheControl(CacheControl.noStore()).build() }
        val depositId = id?.toLongOrNull()?.takeIf { it > 0 }
            ?: return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build()
        val status = if (delivery.acknowledge(depositId)) HttpStatus.NO_CONTENT else HttpStatus.NOT_FOUND
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build()
    }

    private fun denied(caller: User?): HttpStatus? =
        when {
            !properties.depositDelivery.explicitAckEnabled -> HttpStatus.NOT_FOUND
            caller?.id != properties.depositDelivery.consumerId -> HttpStatus.FORBIDDEN
            else -> null
        }
}
