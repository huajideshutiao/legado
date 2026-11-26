@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.help.http

import eu.kanade.tachiyomi.network.interceptor.COOKIE_CLEARANCE
import eu.kanade.tachiyomi.network.interceptor.NativeChallengeEngines
import eu.kanade.tachiyomi.network.interceptor.NativeChallengeSolver
import eu.kanade.tachiyomi.network.interceptor.clearanceValue
import io.legado.app.constant.AppConst.UA_NAME
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.utils.canonicalizeUri
import io.ktor.client.plugins.cookies.matches
import io.ktor.http.Cookie
import io.ktor.http.Url
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSHTTPCookie
import platform.Foundation.NSHTTPCookieDomain
import platform.Foundation.NSHTTPCookieName
import platform.Foundation.NSHTTPCookiePath
import platform.Foundation.NSHTTPCookieValue
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.setValue
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.NSObject
import kotlin.coroutines.resume

/**
 * iOS 端 [NativeChallengeSolver]: 隐藏 [WKWebView] 离屏加载挑战页, didFinishNavigation 后按
 * `delayTimeMs` 轮询 WKHTTPCookieStore (cookie 注入/读取复用 [IosBackstageWebView] 同款写法),
 * 命中即返回 [cleanupUrl] (缺省 [url]) 范围的完整 cookie 串, 写回 CookieStore 由调用方统一做。
 * 引擎无 interactive/fail 事件桥, 需人工交互的挑战靠求解窗超时放弃 (桌面同款语义)。
 */
internal object IosChallengeSolver : NativeChallengeSolver {

    override fun isAvailable(): Boolean = true

    override suspend fun awaitChallengeCookies(
        url: String,
        headerMap: Map<String, String>?,
        cleanupUrl: String?,
        delayTimeMs: Long,
        timeoutMs: Long,
    ): String {
        // getCookie 内部走 DB (SharedCookieStore runBlocking), 在切主线程之前先读 (同 IosBackstageWebView);
        // 业务 cookie 读取按实际原请求 URL (cookie 范围与过期/轮询一致)
        val pendingCookie = withContext(IoDispatcher) {
            CookieStoreProviders.get()!!.getCookie(cleanupUrl ?: url).takeIf { it.isNotBlank() }
        }
        return withTimeout(timeoutMs) {
            withContext(Dispatchers.Main) {
                val session = ChallengeSession(url, headerMap, cleanupUrl ?: url)
                var solved: String? = null
                try {
                    val cookies = session.solve(pendingCookie, delayTimeMs)
                    // 取消竞态: 已取消不算成功, 仍走收尾清理
                    coroutineContext.ensureActive()
                    solved = cookies
                    cookies
                } finally {
                    // 先停导航 (页面不再写 cookie); 未成功 (失败/取消/超时) 清本轮引擎侧凭证;
                    // 清理异常不吞, destroy 在内层 finally 保证执行
                    session.stopWebView()
                    try {
                        if (solved == null) {
                            withContext(NonCancellable) { session.clearChallengeClearance() }
                        }
                    } finally {
                        session.destroy()
                    }
                }
            }
        }
    }
}

/** 单次求解会话: WebView 与状态字段只在主线程创建/读写 (同 IosBackstageWebViewHandle)。 */
private class ChallengeSession(
    private val url: String,
    private val headerMap: Map<String, String>?,
    cookieUrl: String,
) {

    private val targetUrl = Url(cookieUrl)

    /**
     * WKWebViewConfiguration 未赋值 websiteDataStore 时用默认持久数据存储 (Apple 官方语义),
     * 新建 configuration 与系统其他 WKWebView 共享同一 cookie 库, 残留旧凭证必须显式清理。
     */
    private val configuration = WKWebViewConfiguration()

    private val cookieStore = configuration.websiteDataStore.httpCookieStore

    private var webView: WKWebView? = null

    /** navigationDelegate 是 weak 引用, 必须自己持强引用防 GC (同 IosBackstageWebView)。 */
    private var delegate: NavDelegate? = null

    /** didFinishNavigation 的一次性放行信号; 挑战页自动重导航时已消费, 轮询不中断。 */
    private var startResume: (() -> Unit)? = null

    suspend fun solve(pendingCookie: String?, delayTimeMs: Long): String {
        // 统一判定基线 = 引擎库 cookie 范围的真实旧 cf_clearance, 读出即定向清理
        val old = clearChallengeClearance()
        val view = WKWebView(CGRectMake(0.0, 0.0, 375.0, 667.0), configuration)
        // cf_clearance 绑定 UA: 挑战页 customUserAgent 取实际请求的 UA 头 (大小写不敏感);
        // 请求未带 UA 头时实际请求也无 UA 头, 挑战页保留引擎默认
        headerMap?.entries?.firstOrNull { it.key.equals(UA_NAME, ignoreCase = true) }?.value
            ?.let { view.customUserAgent = it }
        val navDelegate = NavDelegate { startResume?.invoke(); startResume = null }
        delegate = navDelegate
        view.navigationDelegate = navDelegate
        webView = view
        injectCookies(pendingCookie)
        val nsUrl = NSURL.URLWithString(url.canonicalizeUri())
            ?: throw NoStackTraceException("url解析失败: $url")
        val request = NSMutableURLRequest(uRL = nsUrl)
        headerMap?.forEach { (name, value) ->
            request.setValue(value, forHTTPHeaderField = name)
        }
        view.loadRequest(request)
        // didFinishNavigation 回调经主队列投递, 挂起点让出后 startResume 必已就绪
        suspendCancellableCoroutine<Unit> { block ->
            startResume = { if (block.isActive) block.resume(Unit) }
        }
        while (true) {
            delay(delayTimeMs)
            val cookies = readCookies() ?: continue
            val clearance = clearanceValue(cookies) ?: continue
            if (clearance != old) return cookies
        }
    }

    /** 引擎库 cookie 范围内命中的 cf_clearance 逐个 deleteCookie 并等 completion; 返回删除前旧值。 */
    suspend fun clearChallengeClearance(): String? {
        val targets = suspendCancellableCoroutine<List<NSHTTPCookie>> { block ->
            cookieStore.getAllCookies { all ->
                val matched = all.orEmpty().filterIsInstance<NSHTTPCookie>()
                    .filter { it.name == COOKIE_CLEARANCE && it.matchesTarget(targetUrl) }
                if (block.isActive) block.resume(matched)
            }
        }
        val old = targets.firstNotNullOfOrNull { it.value.takeIf { v -> v.isNotBlank() } }
        targets.forEach { cookie ->
            suspendCancellableCoroutine<Unit> { block ->
                cookieStore.deleteCookie(cookie) { if (block.isActive) block.resume(Unit) }
            }
        }
        return old
    }

    /** 加载前把业务层 cookie 注入 WKHTTPCookieStore, 替代安卓全局 CookieManager 的隐式共享。 */
    private suspend fun injectCookies(cookie: String?) {
        if (cookie.isNullOrBlank()) return
        cookieToMap(cookie).forEach { (name, value) ->
            val properties = mapOf<Any?, Any?>(
                NSHTTPCookieName to name,
                NSHTTPCookieValue to value,
                NSHTTPCookieDomain to targetUrl.host,
                NSHTTPCookiePath to "/",
            )
            val nsCookie = NSHTTPCookie.cookieWithProperties(properties) ?: return@forEach
            // setCookie 是异步的, 必须等它落库再 loadRequest
            suspendCancellableCoroutine<Unit> { block ->
                cookieStore.setCookie(nsCookie) { if (block.isActive) block.resume(Unit) }
            }
        }
    }

    /** 轮询 WKHTTPCookieStore 全量 cookie (含 HttpOnly), 按 cookie 范围的域/路径/安全属性过滤。 */
    private suspend fun readCookies(): String? = suspendCancellableCoroutine { block ->
        cookieStore.getAllCookies { all ->
            val cookie = all.orEmpty()
                .filterIsInstance<NSHTTPCookie>()
                .filter { it.matchesTarget(targetUrl) }
                .joinToString("; ") { "${it.name}=${it.value}" }
            if (block.isActive) block.resume(cookie.takeIf { it.isNotBlank() })
        }
    }

    /** 停止页面加载 (导航不再继续写 cookie; 主线程)。 */
    fun stopWebView() {
        webView?.stopLoading()
    }

    fun destroy() {
        webView?.let {
            it.stopLoading()
            it.navigationDelegate = null
        }
        // 未 attach 到视图层级, 引用清零后由 ARC 回收
        webView = null
        delegate = null
    }
}

/**
 * NSHTTPCookie 范围判定: 无前导点 domain = host-only (平台语义), host 全等才适用
 * (Ktor Cookie.matches 默认按可子域匹配, 会误清父域 host-only); 其余域/路径/安全属性
 * 借 [Cookie.matches] 处理。
 */
private fun NSHTTPCookie.matchesTarget(target: Url): Boolean {
    if (domain.startsWith(".")) {
        return toKtorCookie().matches(target)
    }
    return domain == target.host && toKtorCookie().matches(target)
}

/** NSHTTPCookie 映射 io.ktor.http.Cookie (域/路径/安全属性按原值), 供 [Cookie.matches] 范围判定。 */
private fun NSHTTPCookie.toKtorCookie(): Cookie =
    Cookie(name = name, value = value, domain = domain, path = path, secure = secure)

/** WKNavigationDelegate: didFinishNavigation 仅作轮询启动信号, 其余导航事件不拦截 (默认放行)。 */
private class NavDelegate(
    private val onFinish: () -> Unit,
) : NSObject(), WKNavigationDelegateProtocol {

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) {
        onFinish()
    }
}

/** 宿主启动早期注册一次 (任何书源请求之前)。 */
fun registerIosChallengeSolver() {
    NativeChallengeEngines.register(IosChallengeSolver)
}
