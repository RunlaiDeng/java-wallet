package com.wallet.api.controller

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.observation.FilecoinNativeObservation
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("block_chain/v1")
@Tag(name = "BlockChain API", description = "区块链接口")
class FilecoinNativeObservationController(private val observer: FilecoinNativeObservation) {
    @GetMapping("get_filecoin_native_balance")
    @Operation(summary = "Filecoin Calibration 原生余额观察（默认关闭）",
        description = "Read-only Calibration actor balance for one canonical t1, t3 or ordinary t410f address. Fixed network and exact reference tipset key; typed actor absence yields null amounts. Reference height is node-reported, not finalized or spendable balance proof. No RPC, wallet, payment or signing inputs.")
    fun observe(
        @RequestParam(required = false) address: String?,
        request: HttpServletRequest, response: HttpServletResponse
    ): TokenResponse<FilecoinNativeObservation.Balance> {
        response.setHeader("Cache-Control", "no-store")
        if (address == null || request.parameterMap.keys != setOf("address") ||
            request.parameterMap["address"]?.size != 1) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Only one public address parameter is accepted")
        }
        return TokenResponse(observer.observe(address))
    }
}
