package io.legado.desktop.help.webview.mac

import com.sun.jna.Callback
import com.sun.jna.Pointer
import eu.kanade.tachiyomi.network.interceptor.COOKIE_CLEARANCE
import eu.kanade.tachiyomi.network.interceptor.clearanceValue
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.utils.ignoreError
import kotlinx.coroutines.CancellationException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.getUserAgent
import io.legado.app.help.http.WebViewSnifferScripts
import io.legado.app.help.toast.Toasters
import io.legado.app.utils.browseUrl
import io.legado.app.utils.canonicalizeUri
import io.legado.desktop.help.webview.DesktopWebViewEngineBase
import io.legado.desktop.help.webview.DesktopWebViewWindowHandleBase
import io.legado.desktop.help.webview.NavigationState
import io.legado.desktop.help.webview.SniffTimeoutException
import io.legado.desktop.help.webview.ToolbarAction
import io.legado.desktop.help.webview.WebViewFetchRequest
import io.legado.desktop.help.webview.WebViewFetchResult
import io.legado.desktop.help.webview.WebViewWindowHandle
import io.legado.desktop.help.webview.WebViewWindowRequest
import io.legado.desktop.help.webview.injectWebViewCookies
import io.legado.desktop.help.webview.mac.ObjC.fromId
import io.legado.desktop.help.webview.mac.ObjC.ns
import io.legado.desktop.help.webview.mac.ObjC.property
import io.legado.desktop.help.webview.mac.ObjC.ptr
import io.legado.desktop.help.webview.mac.ObjC.void
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.awt.Toolkit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * macOS 系统引擎: JNA + Objective-C 直绑系统框架 WKWebView (零体积增量)。
 *
 * 线程模型: AppKit 主线程 = AWT EDT (见 [ObjC] 说明), 所有 AppKit 操作经 [CocoaLoop] 投递。
 *
 * 语义对照 app 端 `BackstageWebView` / `WebViewActivity`:
 * - 无头抓取: 隐藏窗口 WKWebView → loadRequest (注入 header/UA) → 延时 → evaluateJavaScript
 *   取结果 (空则每秒重试 30 次) → cookie 回收;
 * - 嗅探: WKWebView 无子资源拦截 API (WKURLSchemeHandler 不能接管 http/https), 用
 *   document-start 注入 JS hook (fetch/XHR) + performance entries 轮询兜底静态资源;
 *   overrideUrlRegex 走导航完成地址。命中语义为"轮询发现即返回" (比 Android 拦截语义滞后
 *   一个轮询周期, 且无法阻止资源加载), KDoc 注明差异;
 *   两段脚本 ([WebViewSnifferScripts.SNIFF_HOOK_JS] / [WebViewSnifferScripts.SNIFF_COLLECT_JS])
 *   已上移 commonMain, 与 iOS 端 `IosBackstageWebView` 共用同一份;
 * - cookie 注入/回收走 WKHTTPCookieStore (block API, 主线程发起 + 协程挂起等待);
 * - 可见窗口带 AppKit 工具栏, 行为对照 Windows WebView2Toolbar。
 * 抓取主循环 / 常量在 [DesktopWebViewEngineBase], 这里只留 WKWebView 差异。
 *
 * # TVBox 网页嗅探迁移所需能力评估 (2026-10, 本轮仅出方案不实现)
 *
 * Android `TvBoxSniffer` 依赖 `shouldInterceptRequest` 的请求头/响应替换/证书放行/WebSettings。
 * 对照 WKWebView (macOS):
 *
 * 1. **请求头读取 (WebView 实际发出的 Referer/Cookie/UA)** — 不可做。
 *    WKWebView 不向宿主暴露子资源请求 (`WKNavigationDelegate` 只给主框架导航),
 *    `WKURLSchemeHandler` 仅接管自定义 scheme, 对 http/https **不生效** (官方文档:
 *    https://developer.apple.com/documentation/webkit/wkurlschemehandler)。
 *    JS hook 能拿到 `fetch`/XHR 的 URL, 但**拿不到浏览器自设的 Referer/User-Agent**,
 *    也无法读 HttpOnly Cookie。故 [playHeaders] 在 mac 上只能靠 UA=宿主 UA + Referer=解析页 兜底。
 *    可能的降级: 用 `WKWebViewConfiguration.setURLSchemeHandler` 只接管一个自建 scheme 不现实;
 *    或改用 `WKWebView` 私有 API `_setCustomUserAgent` 仅能定 UA。
 *
 * 2. **响应替换 (吞广告/命中请求)** — 不可做。
 *    WKWebView 无公开的子资源拦截/响应改写 API (无 `shouldInterceptRequest` 等价物),
 *    `WKURLSchemeHandler` 对 http/https 无效。降级方案: 嗅探语义退化为
 *    「JS hook + performance 轮询发现即返回」(当前 [runSniffer] 已如此),
 *    命中后**无法阻止**资源继续加载, 也无法吞广告请求。
 *
 * 3. **证书错误放行** — 可做。
 *    实现 `WKNavigationDelegate` 的
 *    `webView:didReceiveAuthenticationChallenge:completionHandler:`, 对
 *    `NSURLAuthenticationMethodServerTrust` 回 `NSURLSessionAuthChallengeUseCredential` +
 *    `[NSURLCredential credentialForTrust:challenge.protectionSpace.serverTrust]`,
 *    等价 `SslErrorHandler.proceed()`。查证:
 *    https://developer.apple.com/documentation/webkit/wknavigationdelegate/webview(_:didreceive:completionhandler:)
 *    现有 [MacSession] 的 delegate 只注册了 `webView:didFinishNavigation:` 与
 *    `webView:didFailNavigation:withError:`, 新增一个方法签名即可 (ObjC.newDelegateClass 支持多方法)。
 *
 * 4. **WebSettings 等价项** — 部分可做。
 *    - `mediaPlaybackRequiresUserGesture=false` → `WKWebViewConfiguration.mediaTypesRequiringUserActionForPlayback`
 *      设为 `WKAudiovisualMediaTypeNone` (值 0)。查证:
 *      https://developer.apple.com/documentation/webkit/wkwebviewconfiguration/mediatypesrequiringuseractionforplayback
 *      需在 [MacSession.create] 构造 configuration 时设置 (创建后只读)。
 *    - `blockNetworkImage` / `mixedContentMode` / `setAcceptThirdPartyCookies` — WKWebView 无公开等价 API。
 *
 * 结论: mac 可补齐 3 (证书) 与 4 的 autoplay 一项; 1/2 为平台硬限制, TVBox 嗅探在 mac 上
 * 应降级为「JS hook 发现即返回 + 无法防盗链头/无法吞广告」, 并在调用方按 `engine.id` 分支处理。
 */
internal object MacWebViewEngine : DesktopWebViewEngineBase() {

    override val id: String get() = "wkwebview"

    override val platformLabel = PLATFORM_LABEL

    private const val SNIFF_INTERVAL_MS = 500L

    /**
     * 引擎是否可用: mac 上 WKWebView 框架必然存在, 做一次最小调用确认 runtime 可用。
     *
     * 不缓存结论 (与 Linux 端同一判据): 探测失败往往是一次性的运行时初始化问题, 缓存 false
     * 会把可恢复的失败固化成本次运行内不可用; 每次现探的开销只是一次 ObjC 类查找。
     */
    override fun isAvailable(): Boolean = runCatching {
        ObjC.cls("WKWebView") != Pointer.NULL
    }.getOrDefault(false)

    override suspend fun fetch(request: WebViewFetchRequest): WebViewFetchResult {
        if (!isAvailable()) throw NoStackTraceException("WKWebView 引擎不可用")
        val sniffing = isSniffing(request)
        val session = CocoaLoop.await { MacSession.create(visible = false, sniff = sniffing) }
            ?: throw NoStackTraceException("WKWebView 会话创建失败")
        try {
            return withTimeout(AppConst.timeLimit) {
                if (sniffing) runSniffer(session, request) else runHtml(session, request)
            }
        } finally {
            CocoaLoop.post { session.destroy() }
        }
    }

    private suspend fun runHtml(
        session: MacSession,
        request: WebViewFetchRequest,
    ): WebViewFetchResult {
        // WKWebView 只暴露 didFinishNavigation, 故按"每次导航完成"重新计时 (见 awaitScriptBody)
        val navigation = NavigationState()
        injectWebViewCookies(request.url, platformLabel) { domain, cookie ->
            session.addCookies(domain, cookie, COOKIE_TIMEOUT_MS)
        }
        CocoaLoop.await {
            session.onNavigated = { url ->
                navigation.onNavigation(redirected = !url.isNullOrBlank() && url != request.url)
                if (!url.isNullOrBlank()) {
                    harvestTagCookies(url, request.cookieTag) { session.cookies(COOKIE_TIMEOUT_MS) }
                }
            }
            session.start(request)
        }

        return awaitScriptBody(
            request,
            navigation,
            evaluate = { script -> session.evaluateJavascript(script) },
            currentUrl = {
                CocoaLoop.await { session.currentUrl() }.takeIf { !it.isNullOrBlank() }
            },
        )
    }

    /** 嗅探: hook + performance 轮询; overrideUrlRegex 走导航地址。 */
    private suspend fun runSniffer(
        session: MacSession,
        request: WebViewFetchRequest,
    ): WebViewFetchResult {
        val (overridePattern, sourcePattern) = snifferPatterns(request)
        val seen = HashSet<String>()
        val sniffed = CompletableDeferred<String>()
        injectWebViewCookies(request.url, platformLabel) { domain, cookie ->
            session.addCookies(domain, cookie, COOKIE_TIMEOUT_MS)
        }
        CocoaLoop.await {
            session.onNavigated = { url ->
                if (!url.isNullOrBlank()) {
                    harvestTagCookies(url, request.cookieTag) { session.cookies(COOKIE_TIMEOUT_MS) }
                    if (snifferMatches(url, overridePattern)) sniffed.complete(url)
                }
            }
            session.start(request)
        }

        val deadline = System.currentTimeMillis() + AppConst.timeLimit
        while (System.currentTimeMillis() < deadline) {
            val body = session.evaluateJavascript(WebViewSnifferScripts.SNIFF_COLLECT_JS) ?: ""
            ignoreError {
                val urls = Json.parseToJsonElement(body).jsonArray
                for (element in urls) {
                    val url = element.jsonPrimitive.contentOrNull ?: continue
                    if (seen.add(url) && snifferMatches(url, sourcePattern)) {
                        sniffed.complete(url)
                        break
                    }
                }
            }
            val hitUrl = withTimeoutOrNull(SNIFF_INTERVAL_MS + 100) { sniffed.await() }
            if (hitUrl != null) {
                // 命中带头: 与 Windows/GTK 引擎 (子资源回调可读到 requestHeaders) 同一口径。
                // WKWebView 读不到子资源请求头, 故这里只能把"主框架导航用的请求头 (= 书源 headerMap)"
                // 交给 [playHeaders], 缺失项回退 UA=宿主 UA + Referer=解析页。
                // 浏览器自设的 Referer/UA 与 HttpOnly Cookie 在 mac 上拿不到 (见类 KDoc 平台限制)。
                return snifferResult(
                    request,
                    hitUrl,
                    playHeaders(request.headerMap ?: emptyMap(), request.url),
                )
            }
            delay(SNIFF_INTERVAL_MS)
        }
        throw SniffTimeoutException("资源嗅探超时")
    }

    /**
     * 无头 CF 挑战求解: 复用 runHtml 的注入/导航路径, 主循环改为原生 cookie 轮询
     * (WKHTTPCookieStorage, 含 HttpOnly); 引擎 cookie 库旧值作统一判定基线并定向清理,
     * 读取/判定/删除均限定目标 url 实际范围 (域/路径/安全匹配), 超时窗在本方法
     * withTimeout 保证 (不受 fetch 的 AppConst.timeLimit 限制)。
     */
    override suspend fun awaitChallengeCookies(
        url: String,
        headerMap: Map<String, String>?,
        delayTimeMs: Long,
        timeoutMs: Long,
        cookieUrl: String,
        isSolved: (cookies: String) -> Boolean,
    ): String {
        if (!isAvailable()) throw NoStackTraceException("WKWebView 引擎不可用")
        // 会话创建与注入/轮询共享同一超时预算 (不额外提前 20s); 取消丢弃已创建句柄时由 finally 清理
        val sessionHolder = arrayOfNulls<MacSession>(1)
        var solvedCookies: String? = null
        try {
            return withTimeout<String>(timeoutMs) {
                // 可取消创建: call 取消后迟到的会话立即 destroy, 不再发页面
                val session = CocoaLoop.awaitCancellable(
                    block = { MacSession.create(visible = false, sniff = false) },
                    release = { CocoaLoop.post { it.destroy() } },
                )?.also { sessionHolder[0] = it }
                    ?: throw NoStackTraceException("WKWebView 会话创建失败")
                // 统一判定基线 = 引擎 cookie 库该 url 的真实旧 cf_clearance, 读出即定向清理
                val old = clearanceValue(session.cookies(cookieUrl, COOKIE_TIMEOUT_MS).orEmpty())
                session.deleteCookies(COOKIE_CLEARANCE, cookieUrl, COOKIE_TIMEOUT_MS)
                val request = WebViewFetchRequest(url = url, headerMap = headerMap, delayTime = delayTimeMs)
                injectWebViewCookies(request.url, platformLabel) { domain, cookie ->
                    session.addCookies(domain, cookie, COOKIE_TIMEOUT_MS)
                }
                CocoaLoop.await { session.start(request) }
                while (true) {
                    delay(delayTimeMs)
                    val cookies = session.cookies(cookieUrl, COOKIE_TIMEOUT_MS) ?: continue
                    val clearance = clearanceValue(cookies) ?: continue
                    if (clearance != old && isSolved(cookies)) {
                        coroutineContext.ensureActive()
                        solvedCookies = cookies
                        return@withTimeout cookies
                    }
                }
                error("unreachable")
            }
        } finally {
            // 失败/取消收尾: 先停导航, 未成功才清本轮凭证; NonCancellable 只包有界收尾,
            // destroy 保证执行, 原始错误不吞; 创建前取消无句柄可清
            withContext(NonCancellable) {
                sessionHolder[0]?.let { session ->
                    try {
                        session.stopLoading()
                        if (solvedCookies == null) {
                            session.deleteCookies(COOKIE_CLEARANCE, cookieUrl, COOKIE_TIMEOUT_MS)
                        }
                    } finally {
                        CocoaLoop.post { session.destroy() }
                    }
                }
            }
        }
    }

    override fun openWindow(request: WebViewWindowRequest): WebViewWindowHandle? {
        if (!isAvailable()) return null
        val handle = MacWindowHandle(request)
        scope.launch { handle.open() }
        return handle
    }
}

/**
 * WKWebView 会话: 隐藏窗口 (无头) 或可见窗口 + delegate + cookie store。
 * 创建/销毁在 EDT (主线程); JS/cookie 异步操作经 block 回调 + 协程挂起取回。
 */
internal class MacSession private constructor(
    val webView: Pointer,
    private val window: Pointer?,
    private val cookieStore: Pointer?,
    val toolbar: MacToolbar?,
) {

    /** 同步 OS 窗口标题 (工具栏已不绘制标题文字, 2026-08-06)。 */
    fun setWindowTitle(title: String) {
        val w = window ?: return
        void(w, "setTitle:", ns(title))
    }

    /** 全屏切换 (NSWindow toggleFullScreen:, 对照原版 menu_full_screen)。 */
    fun toggleFullScreen() {
        val w = window ?: return
        void(w, "toggleFullScreen:", null)
    }

    /** 导航完成回调 (主线程), 参数为当前 URL。 */
    var onNavigated: ((String) -> Unit)? = null

    /** 窗口关闭回调 (主线程)。 */
    var onClosed: (() -> Unit)? = null

    /** 页面调用 window.close() 的回调 (主线程, 页面仍存活)。 */
    var onPageCloseRequested: (() -> Unit)? = null

    /** delegate 强引用 (navigationDelegate/UIDelegate 是 weak, 被 GC 后回调即断)。 */
    private lateinit var navDelegate: Pointer

    /** UIDelegate 强引用 (window.close() 经 webViewDidClose: 回调)。 */
    private lateinit var uiDelegate: Pointer

    /** 窗口 delegate 强引用 (同上)。 */
    private var windowDelegate: Pointer? = null

    companion object {

        /** NSWindow styleMask: Titled|Closable|Miniaturizable|Resizable */
        private const val STYLE_MASK = 1 or 2 or 4 or 8
        private const val NSBackingStoreBuffered = 2

        private fun sniffUserScript(): Pointer {
            val script = ptr(ObjC.cls("WKUserScript"), "alloc")!!
            ptr(
                script,
                "initWithSource:injectionTime:forMainFrameOnly:",
                ns(WebViewSnifferScripts.SNIFF_HOOK_JS),
                0L, // WKUserScriptInjectionTimeAtDocumentStart
                1L, // forMainFrameOnly
            )!!
            return script
        }

        /**
         * 创建会话 (主线程)。[sniff] 时注入 document-start hook。
         * 返回 null = 创建失败。
         */
        fun create(
            visible: Boolean,
            title: String = "legado",
            toolbar: MacToolbar? = null,
            sniff: Boolean = false,
        ): MacSession? {
            return runCatching {
                val config = ptr(ObjC.cls("WKWebViewConfiguration"), "alloc")!!
                ptr(config, "init")!!
                if (sniff) {
                    val ucc = property(config, "userContentController")
                    void(ucc, "addUserScript:", sniffUserScript())
                }
                val webView = ptr(ObjC.cls("WKWebView"), "alloc")!!
                ptr(
                    webView,
                    "initWithFrame:configuration:",
                    frame(0.0, 0.0, 1000.0, 700.0),
                    config,
                )!!
                val cookieStore =
                    property(property(config, "websiteDataStore")!!, "httpCookieStore")

                val window: Pointer?
                if (visible) {
                    // 弹窗语义: 默认屏幕居中 (与 Windows 引擎行为一致);
                    // Cocoa 坐标原点在左下, 居中 origin 需按屏幕尺寸计算
                    val screen = Toolkit.getDefaultToolkit().screenSize
                    val winW =
                        kotlin.math.min(1000, (screen.width * 0.8).toInt().coerceAtLeast(400))
                    val winH =
                        kotlin.math.min(700, (screen.height * 0.8).toInt().coerceAtLeast(300))
                    val originX = ((screen.width - winW) / 2).coerceAtLeast(0)
                    val originY = ((screen.height - winH) / 2).coerceAtLeast(0)
                    window = ptr(ObjC.cls("NSWindow"), "alloc")!!
                    ptr(
                        window,
                        "initWithContentRect:styleMask:backing:defer:",
                        frame(
                            originX.toDouble(),
                            originY.toDouble(),
                            winW.toDouble(),
                            winH.toDouble(),
                        ),
                        STYLE_MASK.toLong(),
                        NSBackingStoreBuffered.toLong(),
                        0L,
                    )!!
                    void(window, "setTitle:", ns(title))
                    void(window, "setContentView:", webView)
                    void(window, "makeKeyAndOrderFront:", null)
                } else {
                    // 无头: 隐藏窗口承载 WKWebView (不显示, 不 orderFront)
                    window = ptr(ObjC.cls("NSWindow"), "alloc")!!
                    ptr(
                        window,
                        "initWithContentRect:styleMask:backing:defer:",
                        frame(0.0, 0.0, 1.0, 1.0),
                        STYLE_MASK.toLong(),
                        NSBackingStoreBuffered.toLong(),
                        0L,
                    )!!
                    void(window, "setContentView:", webView)
                }

                // delegate 的 impl 需要引用 session, 而 session 依赖 delegate ——
                // 用 AtomicReference 先建 holder, session 创建后回填
                val sessionRef = AtomicReference<MacSession?>(null)
                val session = MacSession(webView, window, cookieStore, toolbar)
                sessionRef.set(session)

                session.navDelegate = ObjC.newDelegateClass(
                    "LegadoNavDelegate",
                    listOf(
                        "webView:didFinishNavigation:" to "v@:@@",
                        "webView:didFailNavigation:withError:" to "v@:@@@",
                    ),
                ) { method, _, args ->
                    when (method) {
                        "webView:didFinishNavigation:" -> {
                            val target = sessionRef.get() ?: return@newDelegateClass
                            val url = target.currentUrl()
                            if (!url.isNullOrBlank()) target.onNavigated?.invoke(url)
                        }

                        else -> Unit
                    }
                }
                void(webView, "setNavigationDelegate:", session.navDelegate)

                session.uiDelegate = ObjC.newDelegateClass(
                    "LegadoUiDelegate",
                    listOf("webViewDidClose:" to "v@:@"),
                ) { _, _, _ ->
                    sessionRef.get()?.onPageCloseRequested?.invoke()
                }
                void(webView, "setUIDelegate:", session.uiDelegate)

                if (visible) {
                    session.windowDelegate = ObjC.newDelegateClass(
                        "LegadoWindowDelegate",
                        listOf("windowWillClose:" to "v@:@"),
                    ) { _, _, _ ->
                        sessionRef.get()?.onClosed?.invoke()
                    }
                    void(window, "setDelegate:", session.windowDelegate)
                }

                session
            }.onFailure { e ->
                AppLog.put("WKWebView 会话创建失败", e)
            }.getOrNull()
        }

        private fun frame(x: Double, y: Double, w: Double, h: Double) =
            ObjC.NSRect().apply {
                origin.x = x; origin.y = y
                size.width = w; size.height = h
            }
    }

    // ==================== 生命周期 ====================

    fun destroy() {
        // close 释放窗口; webView 由 alloc 持有需手动 release (ARC 手动模式)
        ignoreError { window?.let { void(it, "close") } }
        ignoreError { void(webView, "release") }
    }

    // ==================== 加载 ====================

    fun setUserAgent(userAgent: String) {
        void(webView, "setCustomUserAgent:", ns(userAgent))
    }

    /** 对应 app 端 load(): html 优先, 否则加载 url (带 headerMap); UA 用 [userAgent]。主线程。 */
    fun start(
        request: WebViewFetchRequest,
        userAgent: String = request.headerMap.getUserAgent(),
    ) {
        setUserAgent(userAgent)
        val html = request.html
        when {
            !html.isNullOrEmpty() -> {
                val base = request.url?.takeIf { it.isNotBlank() }
                    ?.let { ptr(ObjC.cls("NSURL"), "URLWithString:", ns(it.canonicalizeUri())) }
                void(webView, "loadHTMLString:baseURL:", ns(html), base)
            }

            !request.url.isNullOrEmpty() -> {
                val nsUrl = ptr(ObjC.cls("NSURL"), "URLWithString:", ns(request.url.canonicalizeUri())) ?: return
                val req = ptr(ObjC.cls("NSMutableURLRequest"), "requestWithURL:", nsUrl)!!
                request.headerMap?.forEach { (name, value) ->
                    void(req, "setValue:forHTTPHeaderField:", ns(value), ns(name))
                }
                void(webView, "loadRequest:", req)
            }

            else -> throw NoStackTraceException("url 与 html 不能同时为空")
        }
    }

    fun reload() {
        void(webView, "reload")
    }

    /** 当前地址 (主线程)。 */
    fun currentUrl(): String? {
        val url = property(webView, "URL")
        return url?.let { fromId(ptr(it, "absoluteString")) }
    }

    /** 属性读取 (主线程), 如 title。 */
    fun propertyString(name: String): String? = ObjC.propertyString(webView, name)

    // ==================== JS ====================

    /**
     * 执行 JS 并取回结果 (suspend; 主线程发起, block 回调完成)。
     * 返回归一文本 (NSString 原样 / NSNumber stringValue / 其余 null), 对齐 iOS 端
     * IosWebViewHost 的 evaluateJavaScript 归一逻辑。
     */
    suspend fun evaluateJavascript(script: String): String? {
        val future = CompletableFuture<String?>()
        // holder: completionHandler 可能在本函数超时返回之后才触发, 生命周期只能由回调自己结束
        val holder = arrayOfNulls<ObjC.ObjCBlock>(1)
        val block = ObjC.ObjCBlock(object : Callback {
            fun invoke(block: Pointer, result: Pointer?, error: Pointer?): Pointer? {
                val value = if (error != null) {
                    val msg = fromId(ptr(error, "localizedDescription"))
                    AppLog.put("WKWebView JS 执行失败: $msg")
                    null
                } else {
                    fromId(result)
                }
                future.complete(value)
                holder[0]?.dispose()
                return null
            }
        })
        holder[0] = block
        CocoaLoop.post {
            void(webView, "evaluateJavaScript:completionHandler:", ns(script), block.pointer())
        }
        return withTimeoutOrNull(AppConst.timeLimit) { future.await() }
    }

    // ==================== Cookie ====================

    /**
     * 注入 cookie (形如 "k=v; k=v") 到 [domain] (suspend)。
     * 逐条 NSHTTPCookie 构造 + setCookie:completionHandler: 等待全部完成。
     */
    suspend fun addCookies(domain: String, cookie: String, timeoutMs: Long): Boolean {
        val store = cookieStore ?: return false
        val entries = cookie.split(';').mapNotNull { entry ->
            val index = entry.indexOf('=')
            if (index <= 0) null
            else {
                val name = entry.substring(0, index).trim()
                val value = entry.substring(index + 1).trim()
                if (name.isEmpty()) null else name to value
            }
        }
        if (entries.isEmpty()) return false
        val done = CountDownLatch(entries.size)
        val failed = AtomicBoolean(false)
        for ((name, value) in entries) {
            val gCookie = buildCookie(name, value, domain) ?: run {
                failed.set(true)
                done.countDown()
                continue
            }
            val holder = arrayOfNulls<ObjC.ObjCBlock>(1)
            val block = ObjC.ObjCBlock(object : Callback {
                fun invoke(block: Pointer): Pointer? {
                    done.countDown()
                    holder[0]?.dispose()
                    return null
                }
            })
            holder[0] = block
            CocoaLoop.post {
                void(store, "setCookie:completionHandler:", gCookie, block.pointer())
            }
        }
        return runCatching {
            done.await(timeoutMs, TimeUnit.MILLISECONDS) && !failed.get()
        }.getOrDefault(false)
    }

    /** 构造 NSHTTPCookie (Name/Value/Domain/Path), 无效返回 null。 */
    private fun buildCookie(name: String, value: String, domain: String): Pointer? {
        val cookieCls = ObjC.cls("NSHTTPCookie")
        val objects = ObjC.nsArray(ns(name), ns(value), ns(domain), ns("/"))
        val keys = ObjC.nsArray(ns("Name"), ns("Value"), ns("Domain"), ns("Path"))
        val merged = ObjC.clsPtr(
            ObjC.cls("NSDictionary"),
            "dictionaryWithObjects:forKeys:count:",
            objects, keys, 4L,
        )!!
        val cookie = ObjC.clsPtr(cookieCls, "cookieWithProperties:", merged)
        if (cookie == null) {
            AppLog.put("WKWebView cookie 构造失败: $name")
            return null
        }
        return cookie
    }

    /** 取全部 cookie, 拼 "k=v; k=v" (suspend)。 */
    suspend fun cookies(timeoutMs: Long): String? = readAllCookies(timeoutMs)

    /** 取目标 [url] 实际范围内 cookie, 拼 "k=v; k=v" (域/路径/安全匹配, suspend)。 */
    suspend fun cookies(url: String, timeoutMs: Long): String? {
        val target = url.toHttpUrl()
        return readAllCookies(timeoutMs) { nsCookieMatches(it, target) }
    }

    /**
     * getAllCookies 读全库并按 [filter] 过滤 (null = 不过滤), 拼 "k=v; k=v";
     * block 引用由回调出口自行释放 (超时后仍会触发的 ObjCBlock 不提前 free)。
     */
    private suspend fun readAllCookies(timeoutMs: Long, filter: ((Pointer) -> Boolean)? = null): String? {
        val store = cookieStore ?: return null
        val future = CompletableFuture<String?>()
        val holder = arrayOfNulls<ObjC.ObjCBlock>(1)
        val block = ObjC.ObjCBlock(object : Callback {
            fun invoke(block: Pointer, cookies: Pointer?): Pointer? {
                val parts = ArrayList<String>()
                if (cookies != null) {
                    val count = ObjC.arrayCount(cookies)
                    for (i in 0 until count) {
                        val cookie = ObjC.arrayObject(cookies, i) ?: continue
                        if (filter != null && !filter(cookie)) continue
                        val name = fromId(ObjC.property(cookie, "name"))
                        val value = fromId(ObjC.property(cookie, "value"))
                        if (!name.isNullOrEmpty()) parts.add("$name=$value")
                    }
                }
                future.complete(parts.joinToString("; ").takeIf { it.isNotBlank() })
                holder[0]?.dispose()
                return null
            }
        })
        holder[0] = block
        CocoaLoop.post {
            void(store, "getAllCookiesWithCompletionHandler:", block.pointer())
        }
        return withTimeoutOrNull(timeoutMs) { future.await() }
    }

    /** NSHTTPCookie 实际域/路径/安全属性映射 okhttp3.Cookie: 前导点 = domain 语义, 否则 host-only。 */
    private fun nsCookieMatches(cookie: Pointer, url: okhttp3.HttpUrl): Boolean {
        val name = fromId(ObjC.property(cookie, "name")) ?: return false
        val value = fromId(ObjC.property(cookie, "value")) ?: return false
        val domain = fromId(ObjC.property(cookie, "domain")) ?: return false
        val path = fromId(ObjC.property(cookie, "path")) ?: return false
        val builder = Cookie.Builder()
            .name(name)
            .value(value)
            .path(path)
        if (domain.startsWith(".")) builder.domain(domain.removePrefix(".")) else builder.hostOnlyDomain(domain)
        if (ObjC.bool(cookie, "isSecure")) builder.secure()
        return builder.build().matches(url)
    }

    /**
     * 逐个删除目标 [url] 实际范围内名为 [name] 的 cookie
     * (WKHTTPCookieStorage deleteCookie:completionHandler:, 公开老 API); 返回删除数 (suspend)。
     */
    suspend fun deleteCookies(name: String, url: String, timeoutMs: Long): Int {
        val store = cookieStore ?: return 0
        val targetUrl = url.toHttpUrl()
        val deleted = CompletableFuture<Int>()
        val holder = arrayOfNulls<ObjC.ObjCBlock>(1)
        val block = ObjC.ObjCBlock(object : Callback {
            fun invoke(block: Pointer, cookies: Pointer?): Pointer? {
                val targets = ArrayList<Pointer>()
                if (cookies != null) {
                    val count = ObjC.arrayCount(cookies)
                    for (i in 0 until count) {
                        val cookie = ObjC.arrayObject(cookies, i) ?: continue
                        val cookieName = fromId(ObjC.property(cookie, "name"))
                        if (cookieName == name && nsCookieMatches(cookie, targetUrl)) {
                            targets.add(cookie)
                        }
                    }
                }
                if (targets.isEmpty()) {
                    deleted.complete(0)
                    holder[0]?.dispose()
                    return null
                }
                // 逐个 deleteCookie 并等 completion (系统在调用时持有 cookie 引用)
                val done = java.util.concurrent.atomic.AtomicInteger(0)
                targets.forEach { cookie ->
                    val perHolder = arrayOfNulls<ObjC.ObjCBlock>(1)
                    val perBlock = ObjC.ObjCBlock(object : Callback {
                        fun invoke(block: Pointer): Pointer? {
                            done.incrementAndGet()
                            if (done.get() == targets.size) deleted.complete(targets.size)
                            perHolder[0]?.dispose()
                            return null
                        }
                    })
                    perHolder[0] = perBlock
                    void(store, "deleteCookie:completionHandler:", cookie, perBlock.pointer())
                }
                holder[0]?.dispose()
                return null
            }
        })
        holder[0] = block
        CocoaLoop.post {
            void(store, "getAllCookiesWithCompletionHandler:", block.pointer())
        }
        return withTimeout(timeoutMs) { deleted.await() }
    }

    /** 停止页面加载 (Cocoa 串行队列保证先于后续 cookie 操作执行)。 */
    fun stopLoading() {
        CocoaLoop.post { void(webView, "stopLoading") }
    }
}

/** NSAlert.runModal 返回值: 第一个按钮 (确定) = 1000 (NSAlertFirstButtonReturn)。 */
private const val NS_ALERT_FIRST_BUTTON = 1000

/** 日志里的平台名 (cookie 注入/回写失败信息前缀, 引擎与窗口句柄共用)。 */
private const val PLATFORM_LABEL = "WKWebView"

/**
 * 可见窗口句柄。历史栈 / cookie 回收 / 禁用源 / 删除源 / 确定按钮等公共语义见
 * [DesktopWebViewWindowHandleBase], 这里只留 AppKit 差异。
 */
private class MacWindowHandle(
    request: WebViewWindowRequest,
) : DesktopWebViewWindowHandleBase(request) {

    override val platformLabel = PLATFORM_LABEL

    @Volatile
    private var session: MacSession? = null

    /** 应用一次窗口请求 (仅在本引擎 CocoaLoop 上直接执行): 标题、源菜单目标、UA 与内容均取自本份请求。 */
    private fun applyWindowRequest(created: MacSession, load: WebViewWindowRequest) {
        acceptRequest(load)
        created.setWindowTitle(load.title)
        created.toolbar?.updateSourceKey(load.cookieTag)
        created.start(
            WebViewFetchRequest(url = load.url, html = load.html, headerMap = load.headerMap),
            userAgent = load.effectiveUserAgent,
        )
    }

    suspend fun open() {
        val created = CocoaLoop.await {
            MacSession.create(
                visible = true,
                title = request.title,
                toolbar = MacToolbar(
                    onAction = { action -> onToolbarAction(action) },
                    rssActions = request.rssActions,
                    // 确定按钮仅登录/验证模式显示 (三端对齐 Windows)
                    showOk = request.isLogin || request.saveResult,
                    // 书源 key 非空时菜单显示 禁用源/删除源 (2026-08-08)
                    sourceKey = request.cookieTag,
                ),
            )
        }
        if (created == null) {
            AppLog.put("WKWebView 窗口创建失败: ${request.title}")
            close()
            return
        }
        if (closedOnce.get()) {
            CocoaLoop.post { created.destroy() }
            return
        }
        session = created
        currentUrl = request.url
        CocoaLoop.post { created.setUserAgent(request.effectiveUserAgent) }
        // RSS 收藏态反推: shared 侧书架操作完成后经 onStarChanged 更新窗口星图标 (对照 Windows 引擎)
        request.rssActions?.onStarChanged = { starred -> created.toolbar?.setStarred(starred) }
        // cookie 注入 (suspend): 确保在启动导航前完成注入
        injectWebViewCookies(
            request.url,
            platformLabel,
            subject = "窗口 cookie"
        ) { domain, cookie ->
            created.addCookies(domain, cookie, DesktopWebViewEngineBase.COOKIE_TIMEOUT_MS)
        }
        if (closedOnce.get()) {
            CocoaLoop.post { created.destroy() }
            return
        }
        CocoaLoop.post {
            created.onNavigated = { url ->
                currentUrl = url
                harvestWindowCookies(url, request.cookieTag) {
                    created.cookies(DesktopWebViewEngineBase.COOKIE_TIMEOUT_MS)
                }
                ignoreError { request.onNavigated(url) }
                val toolbar = created.toolbar
                if (isLoginChecking()) {
                    // 对照 menu_ok isLogin 分支: reload 后下次导航完成即关窗
                    close()
                } else if (toolbar != null) {
                    onNavigationForHistory(url)
                    toolbar.setCanNavigate(canGoBackInHistory(), canGoForwardInHistory())
                    if (request.rssActions == null) {
                        val docTitle = created.propertyString("title")
                        // 非 RSS 窗口仅同步 OS 窗口标题; RSS 窗口标题是当前订阅名, 不被网页标题覆盖
                        if (!docTitle.isNullOrBlank() && !docTitle.startsWith("http")) {
                            created.setWindowTitle(docTitle)
                        }
                    }
                }
            }
            created.onClosed = { close() }
            created.onPageCloseRequested = {
                request.onPageCloseRequested?.invoke() ?: close()
            }
            // 初始加载: 本收尾已在 CocoaLoop 上, 直接应用当前窗口请求 (初始 UA 为请求的 effectiveUserAgent)
            applyWindowRequest(created, request)
        }
    }

    private fun onToolbarAction(action: ToolbarAction) {
        val target = session ?: return
        when (action) {
            ToolbarAction.BACK -> if (!navigateHistory(back = true)) {
                // 无历史时返回 = 关闭窗口 (对照原版 WebViewActivity toolbar 返回箭头
                // = finish(), 与 Windows 引擎行为一致, 避免"返回不可用"的困惑)
                close()
            }

            ToolbarAction.FORWARD -> navigateHistory(back = false)

            ToolbarAction.REFRESH -> {
                // RSS 窗口刷新钮: shared 侧发起一次明确加载 (结果经 loadContent 更新本窗口);
                // 非 RSS 窗口保持引擎 reload (对照原版 menu_refresh → webView.reload(), 同 Windows/GTK)
                val rss = request.rssActions
                if (rss != null) {
                    rss.onRefresh()
                } else {
                    target.reload()
                }
            }

            // 复制当前页 URL (对照原版 menu_copy_url, 与 Windows 引擎行为一致)
            ToolbarAction.COPY_URL -> {
                val url = currentUrl ?: request.url
                try {
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard
                        .setContents(java.awt.datatransfer.StringSelection(url), null)
                    Toasters.get().toast("已复制 URL")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.put("复制 URL 失败", e)
                }
            }

            // 系统浏览器打开当前页 (对照原版 menu_open_in_browser)
            ToolbarAction.OPEN_IN_BROWSER -> {
                browseUrl(currentUrl ?: request.url)
            }

            // 菜单按钮 (⋯) 在工具栏内部直接弹 NSMenu, 不经过引擎分发
            ToolbarAction.MENU -> Unit

            // RSS 模式按钮 (2026-08-07: RSS 阅读去页面外壳, 功能移入窗口工具栏)
            ToolbarAction.STAR_TOGGLE -> request.rssActions?.onStarToggle()

            ToolbarAction.READ_ALOUD -> request.rssActions?.onReadAloud {
                // 页面还活着时抓 outerHTML (对照原版 readAloud 的 evaluateJavascript;
                // 与 onOkPressed saveResult 分支抓取方式一致)
                runCatching { target.evaluateJavascript(DesktopWebViewEngineBase.DEFAULT_JS) }.getOrNull()
            }

            ToolbarAction.SHARE -> request.rssActions?.onShare()

            ToolbarAction.LOGIN -> request.rssActions?.onLogin()

            // 最大化/全屏切换 (对照原版 menu_full_screen): NSWindow toggleFullScreen
            ToolbarAction.FULL_SCREEN -> {
                target.toggleFullScreen()
            }

            ToolbarAction.OK -> onOkPressed(
                reloadForCheck = { target.reload() },
                evalDefaultJs = { target.evaluateJavascript(DesktopWebViewEngineBase.DEFAULT_JS) },
            )

            // 禁用源 (对照原版 menu_disable_source → viewModel.disableSource { finish() }):
            // 成功后关窗, 失败记录日志不关窗
            ToolbarAction.DISABLE_SOURCE -> onDisableSource()

            // 删除源 (对照原版 menu_delete_source → alert 确认后 deleteSource { finish() })
            ToolbarAction.DELETE_SOURCE -> onDeleteSource { confirmViaAlert(it) }

            ToolbarAction.CLOSE -> close()
        }
    }

    /** NSAlert 模态 (EDT): 确定 = firstButton(1000), 取消 = second(1001)。 */
    private fun confirmViaAlert(message: String): Boolean {
        val alert = ptr(ObjC.cls("NSAlert"), "alloc")!!
        ptr(alert, "init")!!
        void(alert, "setMessageText:", ns("删除源"))
        void(alert, "setInformativeText:", ns(message))
        void(alert, "addButtonWithTitle:", ns("确认"))
        void(alert, "addButtonWithTitle:", ns("取消"))
        val confirmed = ObjC.int(alert, "runModal") == NS_ALERT_FIRST_BUTTON
        void(alert, "release")
        return confirmed
    }

    private fun loadUrl(session: MacSession, url: String) {
        val nsUrl = ptr(ObjC.cls("NSURL"), "URLWithString:", ns(url.canonicalizeUri())) ?: return
        val req = ptr(ObjC.cls("NSMutableURLRequest"), "requestWithURL:", nsUrl)!!
        void(session.webView, "loadRequest:", req)
    }

    override fun navigateInWindow(url: String) {
        val target = session ?: return
        CocoaLoop.post { loadUrl(target, url) }
    }

    override suspend fun evaluateJavascript(script: String): String? {
        val target = session ?: return null
        return target.evaluateJavascript(script)
    }

    override fun reload() {
        val target = session ?: return
        CocoaLoop.post { target.reload() }
    }

    override fun loadContent(request: WebViewWindowRequest) {
        // 在本引擎 loop 内取当前会话并应用; 窗口已关或会话未建出时不加载
        CocoaLoop.post {
            session?.let { created -> applyWindowRequest(created, request) }
        }
    }

    override fun destroySession() {
        val target = session
        session = null
        if (target != null) {
            // 先置 disposed 再销毁: 队列残留的 setStarred 任务直接跳过 (防悬垂句柄)
            target.toolbar?.dispose()
            CocoaLoop.post { target.destroy() }
        }
    }
}
