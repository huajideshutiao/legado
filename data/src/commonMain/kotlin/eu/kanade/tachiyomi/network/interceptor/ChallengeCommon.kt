// Cloudflare 挑战共享定义: Android/桌面拦截器 (ChallengeInterceptorBase 体系) 与
// iOS/鸿蒙 native 挑战处理 (NativeChallenge) 共用同一份常量与判定。
package eu.kanade.tachiyomi.network.interceptor

import io.legado.app.utils.NetworkUtils
import okio.IOException

/*
 * 时间预算: 一次书源操作上限 15 秒, 排队/首次网络/求解/凭证回写/重发共享同一窗口的
 * 剩余时间, 各阶段不得重新计时。显式更短的限制仍然优先。
 */

/** 单次求解窗上限 (无外层总截止的客户端, CF 求解阶段也最多 15 秒)。 */
const val CHALLENGE_TIMEOUT_MS = 15_000L

/** CF 挂链客户端整次请求超时 = 已批一次操作 15 秒上限。 */
const val CHALLENGE_CALL_TIMEOUT_MS = CHALLENGE_TIMEOUT_MS

const val COOKIE_CLEARANCE = "cf_clearance"

private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")

/** 挑战检测: `cf-mitigated: challenge` + Server 头 (Cloudflare 官方检测方式)。 */
fun isChallengeHeaders(headers: Map<String, List<String>>): Boolean {
    var mitigated = false
    var server = false
    headers.forEach { (name, values) ->
        when (name.lowercase()) {
            "cf-mitigated" -> mitigated = values.firstOrNull() == "challenge"
            "server" -> server = values.firstOrNull() in SERVER_CHECK
        }
    }
    return mitigated && server
}

/** 从 "; name=value; ..." 串提取 cf_clearance 值 (对照 CookieStore.getKey)。 */
fun clearanceValue(cookieStr: String): String? {
    cookieStr.split(';').forEach { pair ->
        val index = pair.indexOf('=')
        if (index > 0 && pair.take(index).trim() == COOKIE_CLEARANCE) {
            return pair.substring(index + 1).trim().takeIf { it.isNotEmpty() }
        }
    }
    return null
}

// 上游为 MR.strings.information_cloudflare_bypass_failure; 宿主无 moko 资源
internal const val CLOUDFLARE_BYPASS_FAILURE_MESSAGE = "Failed to bypass Cloudflare challenge"

/** 求解明确失败的信号；HTTP 边界统一包装为 [IOException]。 */
class CloudflareBypassException : Exception()

/** 请求头 Cookie 字段剔除解前旧 cf_clearance (头是发出时快照, 不能再带进挑战页), 其余片段原样保留。 */
fun stripStaleClearance(headers: Map<String, String>): Map<String, String> {
    val cookieEntry = headers.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
        ?: return headers
    var removed = false
    val kept = cookieEntry.value.split(';').filter { pair ->
        val index = pair.indexOf('=')
        val isClearance = index > 0 && pair.take(index).trim() == COOKIE_CLEARANCE
        if (isClearance) removed = true
        !isClearance
    }
    if (!removed) return headers
    val newValue = kept.joinToString(";")
    return if (newValue.isBlank()) headers - cookieEntry.key else headers + (cookieEntry.key to newValue)
}

/**
 * CF 专用过期串枚举: 平台无法按属性列出存量 cookie 时 (AndroidX GET_COOKIE_INFO 不可用 /
 * ArkWeb API12 configCookieSync 只按 host/path/name 覆盖), 按 RFC 6265 5.1.3/5.1.4 的
 * domain/path 匹配语义生成「适用于目标 url」的有限过期串集合; 不遍历公共后缀, IP 仅 host-only。
 * 每条: cf_clearance= (空值); Max-Age=0; Path=...; [Domain=...]; HttpOnly; https 另带 Secure。
 */
fun expiredClearanceCookies(host: String, encodedPath: String, https: Boolean): List<String> {
    val lowerHost = host.lowercase()
    val registeredDomain = NetworkUtils.getSubDomain("https://$lowerHost/").lowercase()
    val entries = LinkedHashSet<String>()
    // 路径候选 (RFC 6265 5.1.4 匹配): 根 + 每个 '/' 边界的无尾/有尾前缀 + 全路径
    val paths = LinkedHashSet<String>()
    paths.add("/")
    if (encodedPath.isNotEmpty() && encodedPath != "/") {
        var index = encodedPath.indexOf('/', 1)
        while (index > 0) {
            paths.add(encodedPath.substring(0, index))
            paths.add(encodedPath.substring(0, index + 1))
            index = encodedPath.indexOf('/', index + 1)
        }
        paths.add(encodedPath)
    }
    // 域候选: host-only + host 自身到注册域之间的合法 Domain 串 (小写规范化); IP 仅 host-only
    val domains = ArrayList<String?>()
    domains.add(null)
    if (!NetworkUtils.isIPAddress(lowerHost.removeSurrounding("[", "]"))) {
        lowerHost.split('.').let { labels ->
            for (start in 0 until labels.size) {
                val suffix = labels.subList(start, labels.size).joinToString(".")
                if (suffix == registeredDomain || suffix.endsWith(".$registeredDomain")) {
                    domains.add(suffix)
                }
            }
        }
    }
    val secureAttr = if (https) "; Secure" else ""
    for (domain in domains) {
        for (path in paths) {
            val domainAttr = domain?.let { "; Domain=$it" } ?: ""
            entries.add("$COOKIE_CLEARANCE=; Max-Age=0; Path=$path$domainAttr; HttpOnly$secureAttr")
        }
    }
    return entries.toList()
}
