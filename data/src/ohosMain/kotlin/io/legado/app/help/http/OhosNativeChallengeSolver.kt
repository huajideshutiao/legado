package io.legado.app.help.http

import eu.kanade.tachiyomi.network.interceptor.CloudflareBypassException
import eu.kanade.tachiyomi.network.interceptor.NativeChallengeEngines
import eu.kanade.tachiyomi.network.interceptor.NativeChallengeSolver
import eu.kanade.tachiyomi.network.interceptor.expiredClearanceCookies
import io.ktor.http.Url
import io.ktor.http.isSecure
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.utils.KS_JSON
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString

/**
 * 鸿蒙端 [NativeChallengeSolver]: 经既有 webView 桥 (tsfn + @CName, action="solveChallenge",
 * 与 ArkTS WebViewBridgeHandler 字面量对齐) 把求解请求发给隐藏 Web 组件 —— 加载前
 * configCookieSync 注入业务层 cookie, UA/请求头按 headerMap 对齐 (headerMap 已由
 * NativeChallenge 取实际请求快照, cf_clearance 绑定 UA), ArkTS 侧读引擎库旧值作统一
 * 判定基线并定向过期目标凭证, 轮询命中回传完整 cookie 串; cookie 写回 CookieStore
 * 由调用方 (NativeChallenge.solve) 统一做。
 *
 * 挑战求解与 webView 规则请求分流 (固定协议): 普通规则请求仍走 ArkTS FIFO 串行队列,
 * 挑战请求携预生成的 cf 过期 Set-Cookie 串 (expiredClearanceCookies) 与绝对截止
 * deadlineMs 由 ArkTS 立即在独立短命隐藏 Web 上求解, 不与规则请求互斥排队。
 */
private object OhosNativeChallengeSolver : NativeChallengeSolver {

    override fun isAvailable(): Boolean = OhosNativeBridge.isWebViewBridgeReady()

    override suspend fun awaitChallengeCookies(
        url: String,
        headerMap: Map<String, String>?,
        cleanupUrl: String?,
        delayTimeMs: Long,
        timeoutMs: Long,
    ): String {
        if (!isAvailable()) {
            throw CloudflareBypassException()
        }
        // 加载页用 challenge url; cookie 范围 (业务读取/过期/回传) 按实际原请求 URL
        val cookieTarget = cleanupUrl ?: url
        // CookieStore 读取走 DB (SharedCookieStore 内部 runBlocking), 切到 IO 线程做;
        // 业务层 cf_clearance 已由调用方 (NativeChallenge) 解前移除, 注入串不含它
        val pendingCookie = withContext(IoDispatcher) {
            CookieStoreProviders.get()!!.getCookie(cookieTarget).takeIf { it.isNotBlank() }
        }
        // 预生成 cf 过期 Set-Cookie 串: ArkTS 按 cookieUrl 对引擎库精准过期, 不复刻域/路径枚举
        val targetUrl = Url(cookieTarget)
        val payload = OhosNativeBridge.WebViewRequestPayload(
            url = url,
            cookieUrl = cookieTarget,
            headers = headerMap.orEmpty().map { (name, value) ->
                OhosNativeBridge.WebViewHeader(name, value)
            },
            delayTime = delayTimeMs,
            cookie = pendingCookie,
            timeoutMs = timeoutMs,
            clearanceCookies = expiredClearanceCookies(
                targetUrl.host, targetUrl.encodedPath, targetUrl.protocol.isSecure()
            ),
        )
        // suspend 桥与调用方同一求解窗 (桥函数入口定格绝对截止下发; 到期以真实超时上抛,
        // 不转 CF 失败掩盖超时; null 仅表示桥 tsfn 未注册)
        val response = OhosNativeBridge.invokeWebView(
            KS_JSON.encodeToString(payload),
            htmlRaw = null,
            timeoutMs = timeoutMs,
            action = "solveChallenge",
        )
        // 固定协议解码: 错误如实传播 (不吞成伪 CF 失败); 到期事实经 timedOut 以标准超时呈现
        val result = response?.resultJson?.let {
            KS_JSON.decodeFromString(OhosNativeBridge.WebViewResult.serializer(), it)
        } ?: throw CloudflareBypassException()
        if (result.timedOut) {
            withTimeout(0) { }   // 真实截止到期: 标准库 TimeoutCancellationException 上抛
        }
        if (!result.ok) throw CloudflareBypassException()
        return result.cookie?.takeIf { it.isNotBlank() } ?: throw CloudflareBypassException()
    }
}

/** 宿主启动早期注册一次 (registerOhosProviders 中, 任何书源请求之前)。 */
fun registerOhosNativeChallengeSolver() {
    NativeChallengeEngines.register(OhosNativeChallengeSolver)
}
