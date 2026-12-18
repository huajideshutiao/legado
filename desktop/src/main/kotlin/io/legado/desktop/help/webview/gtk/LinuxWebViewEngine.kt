package io.legado.desktop.help.webview.gtk

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.utils.ignoreError
import kotlinx.coroutines.CancellationException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.toast.Toasters
import io.legado.app.utils.browseUrl
import io.legado.desktop.help.webview.DesktopWebViewEngineBase
import io.legado.desktop.help.webview.DesktopWebViewWindowHandleBase
import io.legado.desktop.help.webview.NavigationState
import io.legado.desktop.help.webview.SniffTimeoutException
import io.legado.desktop.help.webview.ToolbarAction
import io.legado.desktop.help.webview.WebViewFetchRequest
import io.legado.desktop.help.webview.WebViewFetchResult
import io.legado.desktop.help.webview.WebViewWindowHandle
import io.legado.desktop.help.webview.WebViewWindowRequest
import io.legado.desktop.help.webview.gtk.GtkLibs.WEBKIT_LOAD_COMMITTED
import io.legado.desktop.help.webview.gtk.GtkLibs.WEBKIT_LOAD_FINISHED
import io.legado.desktop.help.webview.gtk.GtkLibs.WEBKIT_LOAD_REDIRECTED
import io.legado.desktop.help.webview.gtk.GtkLibs.WEBKIT_LOAD_STARTED
import io.legado.desktop.help.webview.gtk.LinuxWebViewEngine.fetch
import eu.kanade.tachiyomi.network.interceptor.COOKIE_CLEARANCE
import eu.kanade.tachiyomi.network.interceptor.clearanceValue
import io.legado.desktop.help.webview.injectWebViewCookies
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Linux 系统引擎: JNA 直绑系统自带的 webkit2gtk-4.1 (主流发行版预装, 零体积增量)。
 *
 * 线程模型同 Windows WebView2Loop: 专用 GTK 线程跑 gtk_init + GLib 主循环 (见 [GtkLoop]),
 * 所有 GTK/WebKit 调用与信号回调都在该线程, 与 AWT/Skiko 零交集; 可见窗口是独立顶层
 * GTK 窗口 (登录/验证本就是弹窗语义)。
 *
 * 语义对照 app 端 `BackstageWebView` / `WebViewActivity`:
 * - 无头抓取走 [fetch]: 隐藏窗口加载 → 延时 → run_javascript 取结果 (空则每秒重试 30 次);
 * - 资源嗅探走 "resource-load-started" 信号 (WebKit 子资源开始加载时触发, 等价 app 端
 *   shouldInterceptRequest 的命中时机), overrideUrlRegex 走 uri 变化通知;
 * - cookie 回收走 WebKitCookieManager (async API 在 GTK 线程驱动转同步);
 * - 可见窗口带 GTK 工具栏, 行为对照 Windows 的 WebView2Toolbar。
 * 抓取主循环 / 常量在 [DesktopWebViewEngineBase], 这里只留 WebKitGTK 差异。
 *
 * 已知差异 (KDoc 注明, 运行时回退 HTTP 兜底):
 * - resource-load-started 无法**阻止**资源加载 (WebKitGTK 无公开拦截 API, web extension
 *   方案需打包编译 .so 违背零体积), 嗅探语义为"命中即返回结果", 与 WebView2 的 Sniffer
 *   一致 (命中后页面继续加载无影响);
 * - run_javascript 取的是 JS 值 toString (与 JavaFX 相同), 非 JSON 编码;
 * - 无头机器 (无 X11/Wayland) gtk_init_check 失败 → 回退系统浏览器。
 */
internal object LinuxWebViewEngine : DesktopWebViewEngineBase() {

    override val id: String get() = "webkit2gtk"

    override val platformLabel = PLATFORM_LABEL

    /** 系统是否装了 webkit2gtk-4.1 (供 [io.legado.desktop.help.webview.DesktopWebViewEngines.installGuide])。 */
    fun runtimeInstalled(): Boolean = GtkLibs.webkitPath() != null

    /**
     * 引擎是否可用: 库能加载且 GTK 线程能迭代主循环。
     *
     * 不缓存结论: 启动失败与主循环随线程结束都由 [GtkLoop.ensureStarted] 在下一次调用时整代
     * 重建重试, 缓存 false 会把可恢复的失败固化成本次运行内不可用。
     */
    override fun isAvailable(): Boolean = runCatching {
        GtkLibs.ensureLoaded() && GtkLoop.ensureStarted()
    }.getOrDefault(false)

    override suspend fun fetch(request: WebViewFetchRequest): WebViewFetchResult {
        if (!isAvailable()) throw NoStackTraceException("WebKitGTK 引擎不可用")
        val sniffing = isSniffing(request)
        val session = GtkLoop.await { GtkSession.create(visible = false) }
            ?: throw NoStackTraceException("WebKitGTK 会话创建失败")
        try {
            return withTimeout(AppConst.timeLimit) {
                if (sniffing) runSniffer(session, request) else runHtml(session, request)
            }
        } finally {
            GtkLoop.post { session.destroy() }
        }
    }

    /** 对应 app 端 HtmlWebViewClient: 等页面 + 延时 + 反复执行 JS 直到拿到非空结果。 */
    private suspend fun runHtml(
        session: GtkSession,
        request: WebViewFetchRequest,
    ): WebViewFetchResult {
        val navigation = NavigationState()
        // cookie 注入 (对齐 Windows/Mac fetch 路径): 导航前把 CookieStore 已有 cookie 灌进
        // WebKitGTK, 否则回源会丢掉此前 HTTP 侧登录拿到的会话 (与回收互补成闭环)
        injectWebViewCookies(request.url, platformLabel) { domain, cookie ->
            GtkLoop.await { session.addCookies(domain, cookie, COOKIE_TIMEOUT_MS) }
        }
        GtkLoop.await {
            session.onLoadChanged = { _, event ->
                // 导航开始即重新计时 (对照 app 端 onPageStarted); 重定向看 WebKit 主框架
                // REDIRECTED 事件 (对照 WebView2 isRedirected)
                if (event == WEBKIT_LOAD_STARTED || event == WEBKIT_LOAD_REDIRECTED) {
                    navigation.onNavigation(redirected = event == WEBKIT_LOAD_REDIRECTED)
                }
                // cookie 回收时机对齐 onPageFinished (COMMITTED 起 URL 已定, FINISHED 兜底)
                if (event == WEBKIT_LOAD_COMMITTED || event == WEBKIT_LOAD_FINISHED) {
                    val uri = session.currentUri()
                    if (!uri.isNullOrBlank()) {
                        harvestTagCookies(uri, request.cookieTag) {
                            GtkLoop.await { session.cookies(uri, COOKIE_TIMEOUT_MS) }
                        }
                    }
                }
            }
            session.start(request)
        }

        return awaitScriptBody(
            request,
            navigation,
            evaluate = { script -> GtkLoop.await { session.executeScript(script) } },
            currentUrl = { GtkLoop.await { session.currentUri() }.takeIf { !it.isNullOrBlank() } },
        )
    }

    /**
     * 对应 app 端 SnifferWebClient: 命中 overrideUrlRegex (uri 变化) / sourceRegex
     * (resource-load-started) 即以该地址作为结果。
     */
    private suspend fun runSniffer(
        session: GtkSession,
        request: WebViewFetchRequest,
    ): WebViewFetchResult {
        val hit = CompletableDeferred<Pair<String, Map<String, String>>>()
        val (overridePattern, sourcePattern) = snifferPatterns(request)
        // cookie 注入同 runHtml: 嗅探也是真实导航, 命中前页面已按请求携带登录态
        injectWebViewCookies(request.url, platformLabel) { domain, cookie ->
            GtkLoop.await { session.addCookies(domain, cookie, COOKIE_TIMEOUT_MS) }
        }
        GtkLoop.await {
            session.onUriChanged = { uri ->
                if (snifferMatches(uri, overridePattern)) hit.complete(uri to emptyMap())
            }
            session.onResourceStarted = { uri, headers ->
                if (snifferMatches(uri, sourcePattern)) hit.complete(uri to headers())
            }
            session.onLoadChanged = { _, event ->
                if (event == WEBKIT_LOAD_FINISHED) {
                    // app 端在 onPageStarted 延时注入 JS, 这里等页面就绪后补一次
                    injectJsOnPageReady(request) { session.executeScript(it) }
                }
            }
            // WebSettings 等价项 (自动起播/禁图), 对照 app 端 TvBoxSniffer.createWebView
            session.applySnifferSettings()
            session.start(request)
        }
        val (resultUrl, headers) = withTimeoutOrNull(AppConst.timeLimit) { hit.await() }
            ?: throw SniffTimeoutException("资源嗅探超时")
        return snifferResult(request, resultUrl, playHeaders(headers, request.url))
    }

    /**
     * 无头 CF 挑战求解: 复用 runHtml 的注入/导航路径, 主循环改为原生 cookie 轮询
     * (WebKitCookieManager, 含 HttpOnly); 引擎 cookie 库旧值作统一判定基线并定向清理,
     * 超时窗在本方法 withTimeout 保证 (不受 fetch 的 AppConst.timeLimit 限制)。
     */
    override suspend fun awaitChallengeCookies(
        url: String,
        headerMap: Map<String, String>?,
        delayTimeMs: Long,
        timeoutMs: Long,
        cookieUrl: String,
        isSolved: (cookies: String) -> Boolean,
    ): String {
        if (!isAvailable()) throw NoStackTraceException("WebKitGTK 引擎不可用")
        // 会话创建与注入/轮询共享同一超时预算 (不额外提前 20s); 取消丢弃已创建句柄时由 finally 清理
        val sessionHolder = arrayOfNulls<GtkSession>(1)
        var solvedCookies: String? = null
        try {
            return withTimeout<String>(timeoutMs) {
                // 可取消创建: call 取消后迟到的会话立即 destroy, 不再发页面
                val session = GtkLoop.awaitCancellable(
                    block = { GtkSession.create(visible = false) },
                    release = { GtkLoop.post { it.destroy() } },
                )?.also { sessionHolder[0] = it }
                    ?: throw NoStackTraceException("WebKitGTK 会话创建失败")
                // 统一判定基线 = 引擎 cookie 库该 url 的真实旧 cf_clearance, 读出即定向清理
                val old = clearanceValue(GtkLoop.await { session.cookies(cookieUrl, COOKIE_TIMEOUT_MS) }.orEmpty())
                GtkLoop.await { session.deleteCookies(COOKIE_CLEARANCE, cookieUrl, COOKIE_TIMEOUT_MS) }
                val request = WebViewFetchRequest(url = url, headerMap = headerMap, delayTime = delayTimeMs)
                injectWebViewCookies(request.url, platformLabel) { domain, cookie ->
                    GtkLoop.await { session.addCookies(domain, cookie, COOKIE_TIMEOUT_MS) }
                }
                GtkLoop.await { session.start(request) }
                while (true) {
                    delay(delayTimeMs)
                    val cookies = GtkLoop.await { session.cookies(cookieUrl, COOKIE_TIMEOUT_MS) } ?: continue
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
            sessionHolder[0]?.let { session ->
                try {
                    withContext(NonCancellable) {
                        GtkLoop.await { session.stopLoading() }
                        if (solvedCookies == null) {
                            GtkLoop.await { session.deleteCookies(COOKIE_CLEARANCE, cookieUrl, COOKIE_TIMEOUT_MS) }
                        }
                    }
                } finally {
                    GtkLoop.post { session.destroy() }
                }
            }
        }
    }

    override fun openWindow(request: WebViewWindowRequest): WebViewWindowHandle? {
        if (!isAvailable()) return null
        val handle = GtkWindowHandle(request)
        scope.launch { handle.open() }
        return handle
    }
}

/** 日志里的平台名 (cookie 回写失败信息前缀, 引擎与窗口句柄共用)。 */
private const val PLATFORM_LABEL = "WebKitGTK"

/**
 * 可见窗口句柄: 独立 GTK 顶层窗口 + 工具栏 + WebKitWebView。
 * 所有 GTK 操作经 [GtkLoop.post] / [GtkLoop.await] 在 GTK 线程执行;
 * 历史栈 / 禁用源 / 删除源 / 确定按钮等公共语义见 [DesktopWebViewWindowHandleBase]。
 */
private class GtkWindowHandle(
    request: WebViewWindowRequest,
) : DesktopWebViewWindowHandleBase(request) {

    override val platformLabel = PLATFORM_LABEL

    @Volatile
    private var session: GtkSession? = null

    /** 应用一次窗口请求 (仅在本引擎 GtkLoop 上直接执行): 标题、源菜单目标、UA 与内容均取自本份请求。 */
    private fun applyWindowRequest(created: GtkSession, load: WebViewWindowRequest) {
        acceptRequest(load)
        created.setWindowTitle(load.title)
        created.toolbar?.updateSourceKey(load.cookieTag)
        created.start(
            WebViewFetchRequest(url = load.url, html = load.html, headerMap = load.headerMap),
            userAgent = load.effectiveUserAgent,
        )
    }

    suspend fun open() {
        val created = GtkLoop.await {
            GtkSession.create(
                visible = true,
                title = request.title,
                toolbar = GtkToolbar(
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
            AppLog.put("WebKitGTK 窗口创建失败: ${request.title}")
            close()
            return
        }
        if (closedOnce.get()) {
            GtkLoop.post { created.destroy() }
            return
        }
        session = created
        currentUrl = request.url
        GtkLoop.post { created.setUserAgent(request.effectiveUserAgent) }
        // 对照原版 AppCookieManager.applyToWebView(url) (同 Windows/Mac 可见窗口)
        injectWebViewCookies(request.url, platformLabel, "窗口 cookie") { domain, cookie ->
            GtkLoop.await {
                created.addCookies(domain, cookie, DesktopWebViewEngineBase.COOKIE_TIMEOUT_MS)
            }
        }
        if (closedOnce.get()) {
            GtkLoop.post { created.destroy() }
            return
        }
        // RSS 收藏态反推: shared 侧书架操作完成后经 onStarChanged 更新窗口星图标 (同 Windows)
        request.rssActions?.onStarChanged = { starred -> created.toolbar?.setStarred(starred) }
        GtkLoop.post {
            created.onLoadChanged = { _, event ->
                when (event) {
                    WEBKIT_LOAD_STARTED -> created.toolbar?.setLoading(true)
                    WEBKIT_LOAD_COMMITTED, WEBKIT_LOAD_FINISHED -> {
                        val url = created.currentUri()
                        if (!url.isNullOrBlank()) {
                            currentUrl = url
                            harvestWindowCookies(url, request.cookieTag) {
                                GtkLoop.await {
                                    created.cookies(url, DesktopWebViewEngineBase.COOKIE_TIMEOUT_MS)
                                }
                            }
                            // 只在导航完成时回调: LOAD_COMMITTED 也命中本分支, 提前回调会在
                            // DOM 就绪前多执行一次; 与 Windows/macOS 引擎的同名回调语义对齐
                            if (event == WEBKIT_LOAD_FINISHED) {
                                ignoreError { request.onNavigated(url) }
                            }
                            val toolbar = created.toolbar
                            toolbar?.setLoading(false)
                            if (isLoginChecking()) {
                                // 对照 menu_ok isLogin 分支: reload 后下次导航完成即关窗
                                close()
                            } else if (toolbar != null && event == WEBKIT_LOAD_FINISHED) {
                                onNavigationForHistory(url)
                                toolbar.setCanNavigate(canGoBackInHistory(), canGoForwardInHistory())
                                if (request.rssActions == null) {
                                    // 非 RSS 窗口动态标题 (对齐 onReceivedTitle): 非空且非 http 前缀才更新;
                                    // RSS 窗口标题是当前订阅名, 不被网页标题覆盖
                                    val docTitle = runCatching {
                                        created.executeScript("document.title")
                                    }.getOrNull()
                                    if (!docTitle.isNullOrBlank() && !docTitle.startsWith("http")) {
                                        created.setWindowTitle(docTitle)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            created.onClosed = { close() }
            created.onPageCloseRequested = {
                request.onPageCloseRequested?.invoke() ?: close()
            }
            // 页面元素全屏状态 → 窗口请求回调 (DesktopWebViewSlot 桥接回 WebViewScreen:
            // 顶栏隐藏 + 返回键优先退出全屏)
            created.onFullscreenChanged = { full -> request.onFullScreenChanged(full) }
            // 初始加载: 本收尾已在 GtkLoop 上, 直接应用当前窗口请求 (初始 UA 为请求的 effectiveUserAgent)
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
                // 非 RSS 窗口保持引擎 reload (对照原版 menu_refresh → webView.reload(), 同 Windows)
                val rss = request.rssActions
                if (rss != null) {
                    rss.onRefresh()
                } else {
                    target.toolbar?.setLoading(true)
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

            // RSS 模式按钮 (2026-08-07: RSS 阅读去页面外壳, 功能移入窗口工具栏)
            ToolbarAction.STAR_TOGGLE -> request.rssActions?.onStarToggle()

            ToolbarAction.READ_ALOUD -> request.rssActions?.onReadAloud {
                // 页面还活着时抓 outerHTML (对照原版 readAloud 的 evaluateJavascript;
                // GTK executeScript 返回 JS 值 toString, 非 JSON 编码, 无需 unwrapScriptResult)
                runCatching {
                    GtkLoop.await { target.executeScript(DesktopWebViewEngineBase.DEFAULT_JS) }
                }.getOrNull()
            }

            ToolbarAction.SHARE -> request.rssActions?.onShare()

            ToolbarAction.LOGIN -> request.rssActions?.onLogin()

            ToolbarAction.OK -> onOkPressed(
                reloadForCheck = {
                    target.toolbar?.setLoading(true)
                    target.reload()
                },
                evalDefaultJs = {
                    GtkLoop.await { target.executeScript(DesktopWebViewEngineBase.DEFAULT_JS) }
                },
            )

            // 禁用源 (对照原版 menu_disable_source → viewModel.disableSource { finish() }):
            // 成功后关窗, 失败记录日志不关窗
            ToolbarAction.DISABLE_SOURCE -> onDisableSource()

            // 删除源 (对照原版 menu_delete_source → alert 确认后 deleteSource { finish() })
            ToolbarAction.DELETE_SOURCE -> onDeleteSource { target.confirmDelete(it) }

            // 菜单按钮在 GtkToolbar 内部直接弹菜单 (浏览器打开/拷贝 URL/禁用源/删除源), 无动作分发;
            // Windows 的 MENU 仅用于刷新溢出菜单导致的动态高度, GTK 弹出菜单不改变布局
            ToolbarAction.MENU -> Unit

            // 最大化/还原切换 (对照原版 menu_full_screen)
            ToolbarAction.FULL_SCREEN -> {
                target.toggleMaximize()
            }

            ToolbarAction.CLOSE -> close()
        }
    }

    override fun navigateInWindow(url: String) {
        val target = session ?: return
        GtkLoop.post { target.loadUri(url) }
    }

    override suspend fun evaluateJavascript(script: String): String? {
        val target = session ?: return null
        return GtkLoop.await { target.executeScript(script) }
    }

    override fun reload() {
        val target = session ?: return
        GtkLoop.post { target.reload() }
    }

    override fun loadContent(request: WebViewWindowRequest) {
        // 在本引擎 loop 内取当前会话并应用; 窗口已关或会话未建出时不加载
        GtkLoop.post {
            session?.let { created -> applyWindowRequest(created, request) }
        }
    }

    override fun destroySession() {
        val target = session
        session = null
        if (target != null) {
            // 先置 disposed 再销毁: 队列残留的 setStarred 任务直接跳过 (防悬垂句柄)
            target.toolbar?.dispose()
            GtkLoop.post { target.destroy() }
        }
    }
}
