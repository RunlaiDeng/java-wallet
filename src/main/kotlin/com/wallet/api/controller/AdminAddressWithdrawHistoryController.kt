package com.wallet.api.controller

import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.xservice.impl.AdminAddressRow
import com.wallet.biz.xservice.impl.AdminAddressWithdrawHistory
import com.wallet.biz.xservice.impl.AdminHistoryPage
import com.wallet.biz.xservice.impl.AdminWithdrawRow
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("admin")
@Tag(name = "Admin API", description = "管理后台接口")
class AdminAddressWithdrawHistoryController(private val history: AdminAddressWithdrawHistory) {
    @GetMapping("get_addr_page")
    @Operation(summary = "分页查询地址清单", description = "Read-only stored address metadata: page starts at 0, size 1..100; literal search on displayed fields or collection labels; sort id, createdAt, chainType or autoCollect. Does not export key material.")
    fun getAddressPage(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
        @RequestParam(defaultValue = "") search: String,
        @RequestParam(defaultValue = "id") sort: String,
        @RequestParam(defaultValue = "desc") order: String,
        response: HttpServletResponse
    ): TokenResponse<AdminHistoryPage<AdminAddressRow>> {
        response.setHeader("Cache-Control", "no-store")
        return TokenResponse(history.addressPage(page, size, search, sort, order))
    }

    @GetMapping("get_withdraw_page")
    @Operation(summary = "分页查询提现记录", description = "Read-only stored withdrawal history: page starts at 0, size 1..100; literal search on displayed fields or transaction labels; sort id, createdAt, chainType, tokenSymbol, amount or withdrawType. Does not initiate or modify any transaction.")
    fun getWithdrawPage(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
        @RequestParam(defaultValue = "") search: String,
        @RequestParam(defaultValue = "id") sort: String,
        @RequestParam(defaultValue = "desc") order: String,
        response: HttpServletResponse
    ): TokenResponse<AdminHistoryPage<AdminWithdrawRow>> {
        response.setHeader("Cache-Control", "no-store")
        return TokenResponse(history.withdrawPage(page, size, search, sort, order))
    }
}
