@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.help.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.curl.Curl
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.URLProtocol
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.posix.getuid

/** 鸿蒙 Curl 引擎使用系统及当前用户的受信 CA，代理凭证仅交给引擎。 */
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
    val client = HttpClient(Curl) {
        clientConfig()
        engine {
            caInfo = nativeCaInfo()
            caPath = nativeCaPath()
            proxyHost?.let { proxy = ProxyBuilder.http(proxyUrl(it, proxyPort, proxyUsername, proxyPassword)) }
        }
    }
    return client to null
}

/** Curl 同时要求有效的 CA 文件；完整信任集合由 CA 目录提供。 */
private fun nativeCaInfo(): String =
    FileSystem.SYSTEM
        .list("/etc/security/certificates".toPath())
        .first { FileSystem.SYSTEM.metadata(it).isRegularFile }
        .toString()

/** 官方 CA 目录: 系统 + 固定用户 0 + 当前用户 (http_exec.cpp 同口径; 去重, 冒号分隔)。 */
private fun nativeCaPath(): String = listOf(
    "/etc/security/certificates",
    "/data/certificates/user_cacerts/0/",
    "/data/certificates/user_cacerts/${getuid() / 200000u}/",
).distinct().joinToString(":")

/** http://[user:password@]host:port (userinfo 经 Ktor URLBuilder 标准编码; 无账号时纯 URL)。 */
private fun proxyUrl(host: String, port: Int, username: String?, password: String?): Url =
    URLBuilder(
        protocol = URLProtocol.HTTP,
        host = host,
        port = port,
        user = username?.takeIf { it.isNotEmpty() },
        password = password?.takeIf { !username.isNullOrEmpty() },
    ).build()
