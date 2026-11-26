// Copyright The Mihon Authors. Apache-2.0.
// 移植自 mihon core/common .../network/interceptor/CloudflareInterceptor.kt (main);
// 差异: toast 换 AppLog, 挑战状态机 (同 host 去重/挑战窗口/重发) 收在共享基类
// ChallengeInterceptorBase (Android 与桌面同一份), 本类只提供 WebView 求解通道。
//
// 与上游的运行期差异 (主动偏离, 依据):
// 1. 不按"首个加载完成的文档是不是挑战页"提前放弃 —— 外层拦截器已用官方挑战头
//    (cf-mitigated: challenge) 判定过这确实是挑战, 内层再猜一次会在 1~2 秒内误失败
//    (CF 的 JS 挑战页常以 200 返回, 不会触发 HTTP 错误回调, 猜不出"挑战页")。
// 2. 非 GET 请求改用站点根页面加载 —— WebView 只能发 GET, 直接加载别的请求方式的
//    地址常落到一个不返挑战的端点 (与上游同一处理)。
//
// 覆盖范围: Android (本模块)、桌面 (:desktop) 与 iOS/鸿蒙 (native 共享栈 NativeChallenge)
// 挂 CF 自动解挑战。
package eu.kanade.tachiyomi.network.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.webkit.CookieManagerCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.legado.app.constant.AppLog
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.http.CookieStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class CloudflareInterceptor(
    private val context: Context,
    private val cookieResolver: ChallengeCookieResolver,
    defaultUserAgentProvider: () -> String,
) : WebViewInterceptor(context, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)

    // 挑战事件转发脚本: CF 挑战页以 postMessage (source=cloudflare-challenge) 上报
    // interactiveBegin/fail, 转给 mihon 桥 (上游同款)
    private val listenerScript = """
        addEventListener("message", ({data}) => {
            if (data?.source === "cloudflare-challenge") {
                mihon?.postMessage(data.event);
            }
        })
    """.trimIndent()

    /**
     * 解出的 cookie 能否随重发请求带上。
     *
     * [cookieResolver] 是宿主 OkHttp CookieJar (插件栈 client 自带 AndroidCookieJar) 时,
     * OkHttp 自己会把 webkit CookieManager 里的新 cf_clearance 合进重发请求; 书源栈的
     * BookSourceChallengeCookieResolver 且 client 无 CookieJar, cookie 只在请求带
     * CookieJar 伪头时由 cookie bridge 合入 —— 未启用 cookie 的书源解了也带不上。
     */
    override fun canCarrySolvedCookies(request: Request): Boolean =
        cookieResolver is CookieJar || super.canCarrySolvedCookies(request)

    override fun oldClearance(request: Request): String? =
        cookieResolver.get(request.url)
            .firstOrNull { it.name == COOKIE_CLEARANCE }
            ?.value

    override fun clearClearance(request: Request) {
        cookieResolver.remove(request.url, COOKIE_NAMES, 0)
    }

    override suspend fun solve(request: Request, oldClearance: String?, timeoutMs: Long) {
        val solvedClearance = withTimeout(timeoutMs) {
            resolveWithWebView(request, oldClearance)
        }
        // 回写业务 store 并读回验证一致才算成功: cookie 空/读写不一致走真实错误, 取消不发布
        val cookieStr = withContext(Dispatchers.Main.immediate) {
            val str = CookieManager.getInstance().getCookie(request.url.toString())
            CookieManager.getInstance().flush()
            str ?: throw IOException("挑战 cookie 回读为空")
        }
        withContext(IoDispatcher) { CookieStore.replaceCookie(request.url.toString(), cookieStr) }
        currentCoroutineContext().ensureActive()
        val written = withContext(IoDispatcher) {
            clearanceValue(CookieStore.getCookie(request.url.toString()))
        }
        if (written != solvedClearance) throw IOException("挑战凭证回写读回不一致")
    }

    /**
     * WebView 挑战会话: 主线程创建/注册/加载, 挂起等待明确结果 (成功=解出的 cf_clearance 值);
     * 失败/取消 finally 收尾: 停导航/移桥 → 精确删除本轮凭证 → destroy (destroy 保证执行)。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun resolveWithWebView(request: Request, oldClearance: String?): String {
        // WebView 只能发 GET: 非 GET 请求改在站点根页面获取放行凭证 (凭证覆盖整站)
        val challengeUrl = if (request.method == "GET") {
            request.url.toString()
        } else {
            request.url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
        }
        // 请求头是发出时快照: 剔旧 cf_clearance 再过安全头过滤, 不把旧凭证注回挑战页
        val headers = parseHeaders(
            stripStaleClearance(request.headers.toMap()).entries.fold(Headers.Builder()) { b, (name, value) ->
                b.add(name, value)
            }.build()
        )
        // isolated world 让桥对象对页面脚本不可见; 不支持时回落 addJavascriptInterface (上游同款)
        val useIsolatedWorld =
            WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)

        return withContext(Dispatchers.Main.immediate) {
            // 创建前核销取消: 取消先到不再创建/加载
            currentCoroutineContext().ensureActive()
            // 加载前定向过期 webkit 侧旧凭证 (每条 setCookie 等真实 ValueCallback 回执后才 load)
            expireClearanceCookies(request.url)
            val webview = createWebView(request)
            var scriptHandler: ScriptHandler? = null
            var renderGone = false
            var solved: String? = null
            // 单次归属: 回调 (JS 桥线程等) 一律 executor 转主线程后只触发一次结果
            val finished = AtomicBoolean(false)
            try {
                solved = suspendCancellableCoroutine { continuation ->
                    fun signal(value: String?, error: Exception?) {
                        executor.execute {
                            if (!finished.compareAndSet(false, true)) return@execute
                            if (continuation.isActive) {
                                if (error != null) continuation.resumeWithException(error)
                                else continuation.resume(value!!)
                            }
                        }
                    }

                    fun onChallengeEvent(event: String) {
                        // 挑战需人工交互或明确失败, 无法静默通过, 放弃 (上游同款)
                        if (event == "interactiveBegin" || event == "fail") {
                            signal(null, CloudflareBypassException())
                        }
                    }

                    if (useIsolatedWorld) {
                        val world = WebViewCompat.getExecutionWorld(webview, "mihon")
                        val origins = setOf(request.url.origin())
                        WebViewCompat.addWebMessageListener(webview, "mihon", origins, world) { _, message, _, isMainFrame, _ ->
                            if (isMainFrame) message.data?.let(::onChallengeEvent)
                        }
                        // document start 注入: 跨导航存活, 挑战页自动重导航不丢监听 (上游同款)
                        scriptHandler = WebViewCompat.addJavaScriptOnEvent(
                            webview,
                            listenerScript,
                            WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
                            origins,
                            world,
                        )
                    } else {
                        webview.addJavascriptInterface(
                            object {
                                @Suppress("unused")
                                @JavascriptInterface
                                fun postMessage(event: String) = onChallengeEvent(event)
                            },
                            "mihon",
                        )
                    }

                    webview.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            // 主线程回调: 读到与基线不同的新 cf_clearance 即成功 (基线=删除前旧值)
                            val clearance = cookieResolver.get(request.url)
                                .firstOrNull { it.name == COOKIE_CLEARANCE }
                                ?.takeIf { it.value.isNotBlank() && it.value != oldClearance }?.value
                            if (clearance != null) {
                                signal(clearance, null)
                                return
                            }
                            // 文档级注入: isolated world 已在 document start 注入, 仅回落分支需要
                            if (!useIsolatedWorld) {
                                view.evaluateJavascript(listenerScript, null)
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            req: WebResourceRequest?,
                            errorResponse: WebResourceResponse?,
                        ) {
                            // 挑战页以 200 返回不走这里; 主文档返回非挑战错误才没有可等的东西
                            if (req?.isForMainFrame == true &&
                                errorResponse?.responseHeaders?.get("cf-mitigated") != "challenge"
                            ) {
                                AppLog.put("挑战求解放弃: 主文档返回非挑战错误 ${errorResponse?.statusCode}\n$challengeUrl")
                                signal(null, CloudflareBypassException())
                            }
                        }

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            // 渲染进程已无法继续求解, 判定失败; 不消费该事件会崩整个 app (上游同款)
                            renderGone = true
                            signal(null, CloudflareBypassException())
                            return true
                        }
                    }

                    webview.loadUrl(challengeUrl, headers)
                }
            } finally {
                // 渲染进程已 gone 的 WebView 只允许 destroy, 但仍清本轮凭证
                withContext(NonCancellable) {
                    try {
                        if (!renderGone) {
                            if (useIsolatedWorld) {
                                WebViewCompat.removeWebMessageListener(
                                    webview,
                                    WebViewCompat.getExecutionWorld(webview, "mihon"),
                                    "mihon",
                                )
                            } else {
                                webview.removeJavascriptInterface("mihon")
                            }
                            scriptHandler?.remove()
                            webview.stopLoading()
                        }
                        if (solved == null) expireClearanceCookies(request.url)
                    } finally {
                        webview.destroy()
                    }
                }
            }
            solved!!
        }
    }

    /**
     * webkit 侧定向过期旧 cf_clearance: GET_COOKIE_INFO 可用时按真实属性精确过期
     * (OkHttp Cookie 重建, 保留 secure/httpOnly), 否则按域/路径候选枚举;
     * 每条 setCookie 等真实 ValueCallback 回执后才继续。
     */
    private suspend fun expireClearanceCookies(url: HttpUrl) {
        val expired = if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
            CookieManagerCompat.getCookieInfo(CookieManager.getInstance(), url.toString())
                .mapNotNull { Cookie.parse(url, it) }
                .filter { it.name in COOKIE_NAMES }
                .map { cookie ->
                    val builder = Cookie.Builder()
                        .name(cookie.name)
                        .value("")
                        .path(cookie.path)
                    if (cookie.hostOnly) builder.hostOnlyDomain(cookie.domain) else builder.domain(cookie.domain)
                    if (cookie.secure) builder.secure()
                    if (cookie.httpOnly) builder.httpOnly()
                    builder.expiresAt(0).build().toString()
                }
        } else {
            expiredClearanceCookies(url.host, url.encodedPath, url.isHttps)
        }
        val manager = CookieManager.getInstance()
        for (cookie in expired) {
            suspendCancellableCoroutine<Unit> { cont ->
                manager.setCookie(url.toString(), cookie) { cont.resume(Unit) }
            }
        }
    }
}

private val COOKIE_NAMES = listOf("cf_clearance")

// An origin rule without a port only matches the scheme's default one (上游同款)
private fun HttpUrl.origin(): String {
    return if (port == HttpUrl.defaultPort(scheme)) "$scheme://$host" else "$scheme://$host:$port"
}
