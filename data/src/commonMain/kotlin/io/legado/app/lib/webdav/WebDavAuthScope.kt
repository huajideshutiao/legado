package io.legado.app.lib.webdav

import io.legado.app.data.AppDbProviders
import io.kotlingeekdev.urireference.URIReference

/**
 * 配置绑定 WebDav 客户端的动态认证。
 *
 * 每次真实发送 (含重定向的每一跳) 都按本次实际请求 URL 取一次当前凭据; 返回 null 表示该 URL
 * 不在当前配置范围内, 请求不得发送。实现方只读当前配置快照, 不改实际请求 URL。
 */
/**
 * WebDav 请求标记: 这类请求必须走 OkHttp 自己的重定向链。
 *
 * 重定向的每一跳都要重新按实际 URL 校验范围并取该跳凭据 (见 [WebDavAuthProvider]); Cronet 的
 * 重定向在引擎内部发出下一跳, 会绕过这条逐跳校验, 故携带本标记的请求不进 Cronet。
 */
object WebDavRequestTag

fun interface WebDavAuthProvider {
    suspend fun authorizationFor(requestUrl: String): Authorization?
}

/**
 * 自定义服务器 (serverID) 的动态认证: 每次真实发送查一次库, 凭据与校验范围取自**同一条** Server 记录。
 *
 * 记录被删除、配置无法解析或请求不在该记录地址范围内时返回 null (不发请求, 不回退旧凭据)。
 * 与 [io.legado.app.help.AppWebDavShared] 的默认配置 provider 分开: 这条路径没有全局配置兜底。
 */
fun serverAuthProvider(serverID: Long): WebDavAuthProvider = WebDavAuthProvider { requestUrl ->
    val config = AppDbProviders.get().serverDao.get(serverID)?.getWebDavConfig()
    if (config == null || !isRequestUrlInScope(config.url, requestUrl)) null
    else Authorization(config)
}

/**
 * [requestUrl] 是否落在配置的根地址 [scopeUrl] 范围内。
 *
 * 只比较规范化后的 scheme / host / 有效端口 / path, query 与 fragment 不参与; 比较用的路径由
 * 上游 URI 库规范化 (点段、大小写、百分号编码点段), 实际请求 URL 一律不改。
 *
 * 目录边界: 根地址自身及其真实后代放行, 前缀相同的兄弟目录不放行
 * (`/dav/a` 与 `/dav/a/` 都放行 `/dav/a`、`/dav/a/x`, 不放行 `/dav/ab`)。
 * 根地址允许不带结尾斜杠。
 *
 * 任一侧无法解析时返回 false: 范围无法确认时不放行, 不回退到旧凭据。
 */
fun isRequestUrlInScope(scopeUrl: String, requestUrl: String): Boolean {
    val scope = normalizeUri(scopeUrl) ?: return false
    val request = normalizeUri(requestUrl) ?: return false
    val scopeScheme = httpScheme(scope.scheme) ?: return false
    val requestScheme = httpScheme(request.scheme) ?: return false
    if (!scopeScheme.equals(requestScheme, ignoreCase = true)) return false
    val scopeHost = scope.host?.value ?: return false
    val requestHost = request.host?.value ?: return false
    if (!scopeHost.equals(requestHost, ignoreCase = true)) return false
    if (effectivePort(scope, scopeScheme) != effectivePort(request, requestScheme)) return false
    val basePath = declaredRootPath(scope.path.orEmpty())
    val targetPath = request.path.orEmpty()
    // 目录边界: 根地址自身 (带不带结尾斜杠都算自身) 与真实后代放行, 前缀相同的兄弟不放行
    val prefix = if (basePath == "/") "/" else "$basePath/"
    if (targetPath == basePath || targetPath == prefix) return true
    return targetPath.startsWith(prefix)
}

/** URI 规范化两遍: 上游库一次规范化后仍可能出现新的点段/编码点段, 二次规范化后才是稳定形态。 */
private fun normalizeUri(url: String): URIReference? = runCatching {
    URIReference.parse(url).normalize()?.normalize()
}.getOrNull()

/** WebDav 配置里的 dav/davs 与实际 HTTP 协议等价。 */
private fun httpScheme(scheme: String?): String? = when (scheme?.lowercase()) {
    "dav" -> "http"
    "davs" -> "https"
    "http", "https" -> scheme.lowercase()
    else -> null
}

/**
 * 声明的根路径去掉可选的一个结尾斜杠。
 *
 * 配置里 `/dav/a` 与 `/dav/a/` 是同一个根: 两种写法都要放行请求到根自身。只去掉声明的这一个
 * 结尾斜杠, 路径内部的空段 (如 `/dav//a`) 不折叠, 以免把不同路径当成同一范围。
 */
private fun declaredRootPath(path: String): String =
    if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path

/**
 * 有效端口: 显式端口优先, 缺省按协议 (HTTP 80 / HTTPS 443)。
 *
 * 上游库用 -1 表示端口未指定 (RFC 3986 的端口语法允许 0), 故显式 `:0` 必须与缺省端口不同。
 */
private fun effectivePort(ref: URIReference, scheme: String): Int {
    val port = ref.port
    if (port >= 0) return port
    return if (scheme == "https") 443 else 80
}
