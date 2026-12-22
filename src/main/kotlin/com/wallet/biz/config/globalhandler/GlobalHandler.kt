package com.wallet.hsm.config.globalhandler

import com.wallet.biz.domain.dict.TokenResponse
import com.wallet.biz.domain.exception.BizException
import org.slf4j.LoggerFactory
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import wf.bitcoin.javabitcoindrpcclient.BitcoinRPCException


@RestControllerAdvice
class GlobalHandler {

    private val logger = LoggerFactory.getLogger(GlobalHandler::class.java)

    @ExceptionHandler(Exception::class)
    fun handleException(e: Exception): TokenResponse<Any?> {
        logger.error("Unhandled wallet exception ({})", e.javaClass.simpleName)
        return TokenResponse(-1, "Internal server error", "")
    }

    @ExceptionHandler(BizException::class)
    fun handleException(e: BizException): TokenResponse<Any?> {
        logger.warn("Business exception: code={}", e.code)
        return TokenResponse(e.code, e.message ?: "Business error", "")
    }

    @ExceptionHandler(BitcoinRPCException::class)
    fun handleBizException(e: BitcoinRPCException): TokenResponse<Any?> {
        logger.error("Bitcoin RPC exception: code={}", e.rpcError?.code)
        return TokenResponse(e.rpcError?.code ?: -1, "RPC error", "")
    }

}
