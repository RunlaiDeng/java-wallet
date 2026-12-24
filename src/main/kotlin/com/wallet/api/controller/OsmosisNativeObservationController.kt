package com.wallet.api.controller

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.observation.OsmosisNativeObservation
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
class OsmosisNativeObservationController(private val observer: OsmosisNativeObservation) {
    @GetMapping("get_osmosis_native_balance")
    @Operation(summary = "Osmosis 测试网原生余额观察（默认关闭）",
        description = "Read-only osmo-test-5 native uosmo bank balance for one canonical osmo account. No denomination, chain, LCD or signing inputs. A trusted configured test LCD supplies the chain ID, staking denom and balance; absent response block height is explicitly unavailable. Not custody, spendable balance or independent proof.")
    fun observe(
        @RequestParam(required = false) address: String?,
        request: HttpServletRequest, response: HttpServletResponse
    ): TokenResponse<OsmosisNativeObservation.Balance> {
        response.setHeader("Cache-Control", "no-store")
        if (address == null || request.parameterMap.keys != setOf("address") ||
            request.parameterMap["address"]?.size != 1) {
            throw BizException(ErrorCode.ERROR_PARAM.code, "Only one public address parameter is accepted")
        }
        return TokenResponse(observer.observe(address))
    }
}
