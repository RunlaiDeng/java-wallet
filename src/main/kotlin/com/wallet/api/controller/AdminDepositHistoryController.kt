package com.wallet.api.controller

import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.xservice.impl.AdminDepositHistory
import com.wallet.biz.xservice.impl.AdminDepositPage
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
class AdminDepositHistoryController(private val history: AdminDepositHistory) {
    @GetMapping("get_transaction_page")
    @Operation(summary = "分页查询充值历史", description = "Read-only stored deposit history: page starts at 0, size 1..100; search is literal substring over displayed fields, sort is id, createdAt, chainType or tokenSymbol, order asc/desc. No delivery ACK or node access.")
    fun getDepositPage(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
        @RequestParam(defaultValue = "") search: String,
        @RequestParam(defaultValue = "id") sort: String,
        @RequestParam(defaultValue = "desc") order: String,
        response: HttpServletResponse
    ): TokenResponse<AdminDepositPage> {
        response.setHeader("Cache-Control", "no-store")
        return TokenResponse(history.page(page, size, search, sort, order))
    }
}
