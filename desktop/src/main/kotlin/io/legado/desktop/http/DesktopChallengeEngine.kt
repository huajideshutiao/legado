package io.legado.desktop.http

import kotlin.concurrent.Volatile

/**
 * CF 挑战求解引擎注入点 (本接口不依赖 JNA, 平台引擎在桌面端启动时注册)。
 *
 * 书源栈 (shared okHttpClient) 收到 Cloudflare 挑战响应时, 经本接口驱动 :desktop
 * 内嵌浏览器引擎 (WebView2 / WebKitGTK / WKWebView, 见 DesktopWebViewEngine) 离屏解挑战。
 * 未注册实现时, 书源栈不挂挑战拦截器, 行为与未启用 CF 挑战处理一致。
 *
 * 语义对齐 Android 端 eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor。
 */
interface DesktopChallengeEngine {

    /** 内嵌浏览器引擎是否可用 (三平台系统引擎缺失时 CF 挑战不可解)。 */
    fun isAvailable(): Boolean

    /**
     * 离屏加载 url 并轮询引擎 cookie 库: 引擎实现负责解前读引擎库该 url 的旧 cf_clearance
     * 作统一判定基线并定向清理 (业务层 cf_clearance 由调用方先清), 失败/取消收尾清本轮
     * 引擎侧凭证; [isSolved] 命中且与基线不同即返回命中时完整 cookie 串; 超过 [timeoutMs]
     * 抛异常 (调用方按绕过失败处理); 挑战页自动重导航属正常流程, 实现不得中断轮询。
     */
    suspend fun awaitChallengeCookies(
        url: String,
        headerMap: Map<String, String>?,
        delayTimeMs: Long = 1000L,
        timeoutMs: Long,
        cookieUrl: String = url,
        isSolved: (cookies: String) -> Boolean,
    ): String
}

object DesktopChallengeEngines {

    @Volatile
    private var impl: DesktopChallengeEngine? = null

    /** :desktop 主模块启动早期注册一次 (任何书源请求之前)。 */
    fun register(impl: DesktopChallengeEngine) {
        this.impl = impl
    }

    /** 未注册返回 null (引擎体系未就绪), 调用方据此跳过 CF 挑战处理。 */
    fun get(): DesktopChallengeEngine? = impl
}
