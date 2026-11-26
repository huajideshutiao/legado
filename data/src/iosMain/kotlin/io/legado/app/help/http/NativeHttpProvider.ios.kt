@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package io.legado.app.help.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.http
import kotlin.io.encoding.Base64

/**
 * iOS actual: Ktor Darwin engine (两端仅引擎工厂不同, 共享实现在 KmpHttpTypes.native.kt)。
 * 代理为纯 URL, 账号密码经请求级 Proxy-Authorization (Darwin 连接代理字典不带凭证)。
 */
internal actual fun buildNativeProxyClient(
    host: String,
    port: Int,
    username: String?,
    password: String?,
): KmpHttpClient = KmpHttpClientBuilder()
    .proxy(host, port, username, password)
    .build()

internal actual fun nativeKtorHttpClient(
    proxyHost: String?,
    proxyPort: Int,
    proxyUsername: String?,
    proxyPassword: String?,
    clientConfig: HttpClientConfig<*>.() -> Unit,
): Pair<HttpClient, String?> {
    val client = HttpClient(Darwin) {
        clientConfig()
        proxyHost?.let { engine { proxy = ProxyBuilder.http("http://$it:$proxyPort") } }
    }
    val proxyAuthHeader = if (!proxyUsername.isNullOrEmpty() && !proxyPassword.isNullOrEmpty()) {
        "Basic " + Base64.encode("$proxyUsername:$proxyPassword".encodeToByteArray())
    } else {
        null
    }
    return client to proxyAuthHeader
}
