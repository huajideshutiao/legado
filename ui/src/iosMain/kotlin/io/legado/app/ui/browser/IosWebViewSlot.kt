@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import io.legado.app.help.getUserAgent
import io.legado.app.help.http.CookieStoreProviders
import io.legado.app.utils.canonicalizeUri
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSHTTPCookie
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.setValue
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKUIDelegateProtocol
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.NSObject

/**
 * iOS 真实 WebView slot: WKWebView 经 UIKitView 嵌入 Compose。
 *
 * 对照 app 端 AndroidWebView: JS/domStorage + onPageFinished cookie 同步。
 * WKWebView 默认启用 JS / DOM storage / mixed content, 无需显式配置;
 * didFinish 时取 WKHTTPCookieStore.allCookies, 转 "k=v; k=v" 同步到
 * [CookieStoreProviders] 供 OkHttp 复用登录态 (等价 Android CookieManager.getCookie),
 * 并回调 [WebViewCallbacks.onPageFinished] (CF 挑战检测/验证回传由 WebViewRoute 处理)。
 *
 * 加载语义对照 AndroidWebView: [WebViewConfig.headerMap] 注入 loadRequest 请求头,
 * [WebViewConfig.html] 非空时 loadHTMLString (POST body/data: 解包/原始 HTML);
 * [WebViewCallbacks.host] 暴露 evaluateJavaScript/canGoBack/goBack 供路由执行验证回传。
 *
 * delegate 弱引用: WKWebView.navigationDelegate 是 weak, 用 remember 持有 navDelegate
 * 强引用防 GC 回收 (模式同 IosFilePicker activeDelegates)。
 */
@Composable
fun IosWebViewSlot(
    config: WebViewConfig,
    modifier: Modifier = Modifier,
    callbacks: WebViewCallbacks = WebViewCallbacks(),
) {
    val webView = remember {
        WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
    }
    // 长驻 delegate 读最新 config/callbacks (事件由 WKWebView 异步回调, 不能捕获首帧实例)
    val latestConfig by rememberUpdatedState(config)
    val latestCallbacks by rememberUpdatedState(callbacks)
    // WKWebView delegate 均为 weak, remember 持强引用防 GC 回收; 经 getter 读最新值
    val navDelegate = remember { WebViewNavDelegate({ latestCallbacks }) { latestConfig } }
    val uiDelegate = remember { WebViewUiDelegate({ latestCallbacks }) }
    // 已实际执行的加载身份键 (仅明确加载动作 loadId != 0 与 html 模式判等用;
    // loadId == 0 的 URL 模式走原 view.URL 比较, 不用它)
    var appliedLoadKey by remember { mutableStateOf<String?>(null) }

    SideEffect {
        webView.navigationDelegate = navDelegate
        webView.UIDelegate = uiDelegate
        callbacks.host = WebViewHostImpl(webView)
    }

    UIKitView(
        factory = { webView },
        modifier = modifier,
        update = { view ->
            val html = config.html
            if (config.loadId != 0L) {
                // 明确加载动作 (RSS): 加载身份 (loadId) 驱动, 同身份重组不重载 (相同 HTML
                // 结果也是新动作照样加载); URL 模式同身份也不重载 (重复动作照发)
                val loadKey = if (html == null) {
                    "${config.loadId}:${config.url}"
                } else {
                    "${config.loadId}:html:${config.url}:${html.hashCode()}"
                }
                if (appliedLoadKey != loadKey) {
                    appliedLoadKey = loadKey
                    applyLoad(view, config, html)
                }
            } else if (html == null) {
                // 无身份的既有调用方 (浏览器/登录) 保持原判定: 当前实际地址与目标地址不同时
                // 才加载 (页面已跳到目标地址后同 config 重组不重复加载), 不按身份键判等;
                // 加载后清身份键, 避免先 HTML A → URL B → 同一 HTML A 被旧 HTML 键去重仍显示 B
                if (view.URL?.absoluteString != config.url) {
                    appliedLoadKey = null
                    applyLoad(view, config, null)
                }
            } else {
                // html 模式: 同 HTML/同 base 无关重组不反复 load (不退一次性标记旧机制)
                val loadKey = "0:html:${config.url}:${html.hashCode()}"
                if (appliedLoadKey != loadKey) {
                    appliedLoadKey = loadKey
                    applyLoad(view, config, html)
                }
            }
        },
    )
}

/** 加载前应用书源 UA (无配置时回落 HTTP UA), 再按 html/url 分流实际加载。 */
private fun applyLoad(view: WKWebView, config: WebViewConfig, html: String?) {
    view.customUserAgent = config.headerMap.getUserAgent()
    if (html == null) {
        loadWithHeaders(view, config)
    } else {
        // 新加载更新 HTML 与 baseURL (相对资源按 base 原点解析)
        view.loadHTMLString(
            html,
            baseURL = config.url.takeIf { it.isNotBlank() }
                ?.let { NSURL.URLWithString(it.canonicalizeUri()) },
        )
    }
}

/** 带 headerMap 的请求加载 (loadRequest 请求头注入, 对照 Android loadUrl(url, headers))。 */
private fun loadWithHeaders(webView: WKWebView, config: WebViewConfig) {
    val nsUrl = NSURL.URLWithString(config.url.canonicalizeUri()) ?: return
    val request = NSMutableURLRequest(uRL = nsUrl)
    config.headerMap.forEach { (key, value) -> request.setValue(value, forHTTPHeaderField = key) }
    webView.loadRequest(request)
}

/**
 * WKNavigationDelegate: 仅监听 didFinish, 取 WKHTTPCookieStore cookie 同步到业务层 store,
 * 并回调 [WebViewCallbacks.onPageFinished]。
 *
 * cookie 写入与 Android 端对齐原版 WebViewActivity: 用 setCookie 覆写 (cookie 串是页面加载后的
 * 权威快照, replaceCookie 的合并会把服务端刚清掉的旧值并回去); [WebViewConfig.isLogin] 时再按
 * 书源 key 写一份, 供 OkHttp 复用登录态。
 */
private class WebViewNavDelegate(
    private val callbacks: () -> WebViewCallbacks,
    private val config: () -> WebViewConfig,
) : NSObject(), WKNavigationDelegateProtocol {
    override fun webView(
        webView: WKWebView,
        didFinishNavigation: WKNavigation?,
    ) {
        val url = webView.URL?.absoluteString ?: return
        val cfg = config()
        val store = webView.configuration.websiteDataStore.httpCookieStore
        store.getAllCookies { cookies ->
            // 拼接 "k=v; k=v" 形式 (对照 Android CookieManager.getCookie 输出格式)
            val cookieString = cookies.orEmpty().joinToString("; ") {
                val cookie = it as NSHTTPCookie
                "${cookie.name}=${cookie.value}"
            }
            if (cookieString.isNotBlank()) {
                CookieStoreProviders.get()?.setCookie(url, cookieString)
                if (cfg.isLogin) {
                    CookieStoreProviders.get()?.setCookie(cfg.sourceKey, cookieString)
                }
            }
        }
        callbacks().onPageFinished?.invoke(url)
        // 页面 URL 状态同步 (页面内跳转后菜单取最新链接)
        callbacks().onUrlChanged?.invoke(url)
    }
}

/**
 * WKUIDelegate: 网页 `window.close()` → [WebViewCallbacks.onCloseWindow]
 * (对照 Android CommonWebChromeClient.onCloseWindow; 未接线时不做任何事, 等价 super)。
 */
private class WebViewUiDelegate(
    private val callbacks: () -> WebViewCallbacks,
) : NSObject(), WKUIDelegateProtocol {
    override fun webViewDidClose(webView: WKWebView) {
        callbacks().onCloseWindow?.invoke()
    }
}

/** [WebViewHost] 的 iOS 实现, 直通 WKWebView。 */
private class WebViewHostImpl(private val webView: WKWebView) : WebViewHost {
    override fun evaluateJavascript(script: String, onResult: (String?) -> Unit) {
        webView.evaluateJavaScript(script) { result, error ->
            onResult(
                when {
                    error != null -> null
                    // 布尔结果 (如 `!!window._cf_chl_opt`) 归一为 "true"/"false", 对齐 Android
                    result is Boolean -> if (result) "true" else "false"
                    result is NSNumber -> if (result.boolValue) "true" else "false"
                    else -> result?.toString()
                }
            )
        }
    }

    override fun canGoBack(): Boolean = webView.canGoBack

    override fun goBack() {
        webView.goBack()
    }

    override fun getUrl(): String? = webView.URL?.absoluteString

    override fun reload() {
        webView.reload()
    }
}
