package com.wallet.api.controller

import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.observation.EvmCallSimulation
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.parameters.RequestBody
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.consenlabs.tokencore.wallet.transaction.EvmTransactionReview
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

private const val TX_EXAMPLE = """{"chainId":"1","expectedChainId":"1","from":"0x1111111111111111111111111111111111111111","to":"0x2222222222222222222222222222222222222222","valueWei":"1000000000000000","gasLimit":"21000","maxFeePerGasWei":"2000000000","maxPriorityFeePerGasWei":"1000000000","data":"0x"}"""
private const val ADDRESS_EXAMPLE = """{"family":"BITCOIN","network":"MAINNET","address":"bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"}"""

@RestController
@RequestMapping("block_chain/v1", consumes = ["application/json"], produces = ["application/json"])
@Tag(name = "Wallet review", description = "只读核对。全部字段为字符串，金额和手续费使用最小单位。")
class WalletReviewController(private val simulation: EvmCallSimulation) {

    @PostMapping("review_receive_address")
    @Operation(summary = "离线核对指定网络的公开收款地址，不验证所有权或余额",
        requestBody = RequestBody(required = true, content = [Content(mediaType = "application/json",
            examples = [ExampleObject(value = ADDRESS_EXAMPLE)])]))
    fun address(request: HttpServletRequest, response: HttpServletResponse) =
        review(request, response, 1024, ReceiveAddressQr::review)

    @PostMapping("review_evm_transaction")
    @Operation(summary = "离线解读 EVM 转账、授权和执行费上限，不签名或广播",
        requestBody = RequestBody(required = true, content = [Content(mediaType = "application/json",
            examples = [ExampleObject(value = TX_EXAMPLE)])]))
    fun transaction(request: HttpServletRequest, response: HttpServletResponse) =
        review(request, response, TX_LIMIT, EvmTransactionReview::review)

    @PostMapping("simulate_evm_transaction")
    @Operation(summary = "在预设节点上固定区块执行 eth_call 并检查原生币预算，默认关闭",
        requestBody = RequestBody(required = true, content = [Content(mediaType = "application/json",
            examples = [ExampleObject(value = TX_EXAMPLE)])]))
    fun simulate(request: HttpServletRequest, response: HttpServletResponse) =
        review(request, response, TX_LIMIT, simulation::simulate)

    // Read a bounded body before decoding. Jackson's automatic binding to
    // Map<String, String> would coerce JSON numbers and collapse duplicate keys.
    private fun review(
        request: HttpServletRequest,
        response: HttpServletResponse,
        limit: Int,
        inspect: (Map<String, String>) -> Map<String, String>
    ): TokenResponse<Map<String, String>> {
        response.setHeader("Cache-Control", "no-store")
        try {
            require(request.queryString == null && request.getHeader("Content-Encoding") == null)
            require(request.contentLengthLong <= limit)
            val bytes = request.inputStream.readNBytes(limit + 1)
            require(bytes.size <= limit)
            val obj = mapper.readTree(bytes)
            require(obj.isObject && obj.size() in 1..10)
            val fields = obj.properties().associate { (name, node) ->
                require(node.isString)
                name to node.asString()
            }
            return TokenResponse(inspect(fields))
        } catch (_: JacksonException) {
            throw BizException(ErrorCode.ERROR_PARAM)
        } catch (_: IllegalArgumentException) {
            // Never echo incoming calldata, an address or an exception from a codec.
            throw BizException(ErrorCode.ERROR_PARAM)
        }
    }

    private companion object {
        const val TX_LIMIT = 72 * 1024
        val mapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    }
}
