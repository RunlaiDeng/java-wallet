package com.wallet.api.config.interceptor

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
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler

@Component
open class RequestInterceptor : HandlerInterceptor {

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val path = request.requestURI.removePrefix(request.contextPath)
        if (handler is ResourceHttpRequestHandler || isPublicRoute(request.method, path)) return true

        // Trust the servlet container's remote address, not arbitrary forwarding headers.
        val ip = request.remoteAddr
        val find = PageEntity(White())
        find.entity.ip = ip
        val list = whiteService.findByEntity(find).toList()
        if (list.isEmpty()) throw BizException(ErrorCode.NOT_IN_WHITE_LIST)
        val token = request.getHeader("access_token")?.takeIf(String::isNotBlank) ?: throw BizException(-100, "access_token为空 权限不足")
        val u = userService.getByToken(token) ?: throw BizException(-100, "access_token无效 权限不足")
        request.setAttribute("user", u)

        return true
    }

    private fun isPublicRoute(method: String, path: String): Boolean =
        (method == "POST" && path == "/admin/login") ||
            (method in setOf("GET", "HEAD") && (
                path == "/actuator/health" || path == "/swagger-ui.html" ||
                    path == "/v3/api-docs" || path == "/v3/api-docs.yaml" ||
                    path.startsWith("/swagger-ui/") || path.startsWith("/v3/api-docs/")
            ))

    @Autowired
    lateinit var whiteService: WhiteService

    @Autowired
    lateinit var userService: UserService
}
