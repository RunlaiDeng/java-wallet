package com.wallet.api.controller

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.observation.SolanaNativeObservation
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
class SolanaNativeObservationController(private val observer: SolanaNativeObservation) {
    @GetMapping("get_solana_native_balance")
    @Operation(summary = "Solana 非生产网络原生余额观察（默认关闭）",
        description = "Only the public address is accepted; no token, mint, endpoint, cluster, commitment or signer parameters. Configured trusted nonproduction RPC supplies the account lamports and slot with finalized commitment requested. Not spendable balance or independent finality proof.")
    fun observe(
        @RequestParam(required = false) address: String?,
        request: HttpServletRequest, response: HttpServletResponse
    ): TokenResponse<SolanaNativeObservation.Balance> {
        response.setHeader("Cache-Control", "no-store")
        if (address == null || request.parameterMap.keys != setOf("address") ||
            request.parameterMap["address"]?.size != 1) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Only one public address parameter is accepted")
        }
        return TokenResponse(observer.observe(address))
    }
}
