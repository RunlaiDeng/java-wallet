package com.wallet.api.config.interceptor

import com.wallet.api.controller.ChainSyncMonitoringController
import com.wallet.api.controller.DepositDeliveryController
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.PageEntity
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.service.UserService
import com.wallet.biz.service.WhiteService
import com.wallet.entity.domain.White
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler

@Component
open class RequestInterceptor : HandlerInterceptor {

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val path = request.requestURI.removePrefix(request.contextPath)
        if (handler is ResourceHttpRequestHandler || isPublicRoute(request.method, path)) return true

        val isDepositV2 = handler is HandlerMethod &&
            DepositDeliveryController::class.java.isAssignableFrom(handler.beanType)
        // Machine-readable endpoints need HTTP denial status instead of a legacy JSON envelope.
        val usesHttpDenial = isDepositV2 || (handler is HandlerMethod &&
            ChainSyncMonitoringController::class.java.isAssignableFrom(handler.beanType))
        // Trust the servlet container's remote address, not arbitrary forwarding headers.
        val ip = request.remoteAddr
        val find = PageEntity(White())
        find.entity.ip = ip
        val list = whiteService.findByEntity(find).toList()
        if (usesHttpDenial && list.isEmpty()) return refuseWithoutBody(response, HttpServletResponse.SC_FORBIDDEN)
        if (list.isEmpty()) throw BizException(ErrorCode.NOT_IN_WHITE_LIST)
        val tokenHeaders = request.getHeaders("access_token")?.let(java.util.Collections::list).orEmpty()
        val token = tokenHeaders.singleOrNull()?.takeIf(String::isNotBlank)
        val u = token?.let(userService::getByToken)
        if (usesHttpDenial && u == null) return refuseWithoutBody(response, HttpServletResponse.SC_UNAUTHORIZED)
        if (u == null) throw BizException(-100, if (token == null) "access_token为空 权限不足" else "access_token无效 权限不足")
        val reader = walletProperties.depositDelivery
        // The dedicated reader cannot inherit legacy operator access to withdrawal,
        // wallet management, admin writes, or signing routes when opted into v2.
        if (reader.explicitAckEnabled && u.id == reader.consumerId && !isDepositV2) {
            return refuseWithoutBody(response, HttpServletResponse.SC_FORBIDDEN)
        }
        request.setAttribute("user", u)

        return true
    }

    private fun refuseWithoutBody(response: HttpServletResponse, status: Int): Boolean {
        response.status = status
        response.setHeader("Cache-Control", "no-store")
        return false
    }

    private fun isPublicRoute(method: String, path: String): Boolean =
        (method == "POST" && path == "/admin/login") ||
            (method in setOf("GET", "HEAD") && (
                path == "/actuator/health" || path == "/swagger-ui.html" ||
                    path == "/v3/api-docs" || path == "/v3/api-docs.yaml" ||
                    path.startsWith("/swagger-ui/") || path.startsWith("/v3/api-docs/")
            ))

    @Autowired
    lateinit var walletProperties: WalletProperties

    @Autowired
    lateinit var whiteService: WhiteService

    @Autowired
    lateinit var userService: UserService
}
