package com.wallet.api.controller

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.observation.XrpNativeObservation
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
class XrpNativeObservationController(private val observer: XrpNativeObservation) {
    @GetMapping("get_xrp_native_balance")
    @Operation(summary = "XRPL 测试网原生余额观察（默认关闭）",
        description = "Read-only XRPL Testnet native AccountRoot balance for one classic or untagged T-address. Only the fixed configured test network and matching validated ledger hash/index; typed missing account yields null amounts. No destination tag, endpoint, wallet or payment inputs. Not a tag-specific or spendable balance or independent consensus proof.")
    fun observe(
        @RequestParam(required = false) address: String?,
        request: HttpServletRequest, response: HttpServletResponse
    ): TokenResponse<XrpNativeObservation.Balance> {
        response.setHeader("Cache-Control", "no-store")
        if (address == null || request.parameterMap.keys != setOf("address") ||
            request.parameterMap["address"]?.size != 1) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Only one public address parameter is accepted")
        }
        return TokenResponse(observer.observe(address))
    }
}
