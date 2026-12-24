package com.wallet.biz.rpc

import com.wallet.biz.domain.exception.BizException
import org.web3j.protocol.core.JsonRpc2_0Web3j
import org.web3j.protocol.core.Response
import org.web3j.protocol.http.HttpService
import okhttp3.OkHttpClient
import java.net.Proxy
import java.net.URI

/** 
 * Created by pie on 2019-03-20 18: 02. 
 */
class EthRpc private constructor(service: HttpService, internal val exposureFixtureOnly: Boolean) : JsonRpc2_0Web3j(service) {
    constructor(url: String) : this(HttpService(url),false)

    companion object {
        internal fun exposureFixtureLoopback(url: String): EthRpc {
            val endpoint = URI(url)
            require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1" && endpoint.port in 1..65535 &&
                endpoint.rawUserInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null &&
                (endpoint.rawPath == "/" || endpoint.rawPath.isEmpty()))
            val client=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).build()
            return EthRpc(HttpService(url,client),true)
        }
    }

    fun <T : Response<*>> handleError(t: T):T{
        if (t.hasError()) throw BizException(t.error.code,t.error.message)
        return t
    }

}
