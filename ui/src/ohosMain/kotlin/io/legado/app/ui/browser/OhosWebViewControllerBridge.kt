@file:Suppress("unused")
// napi 桥需要 @CName 导出与 CValue/CPointer 的 native 侧实验 API (与同目录其余 napi 文件同款)
@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class,
)

package io.legado.app.ui.browser

import kotlin.concurrent.Volatile

import io.legado.app.constant.AppLog
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.utils.KS_JSON
import io.legado.app.utils.ignoreError
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlin.native.CName

/**
 * 鸿蒙前台 Web 控制器桥 (napi ↔ ArkTS 可见 Web 组件)。
 *
 * # 与后台 WebView 桥的分工
 * `WebViewBridgeHandler.ets` + `legado.webViewCallback` 服务的是**后台抓取** (书源 webView 规则,
 * 隐藏 Web 组件, 单实例 FIFO 串行)。本桥服务的是 **Compose 前台 WebView slot**
 * (`WebViewRoute` / `ReadRssRoute` / 登录 Overlay, 见 [OhosWebViewSlot]), 由 ArkTS 侧以**可见**
 * Web 组件承载并直接挂到屏幕 (K/N 无法在 Compose 树内实例化 ArkUI Web), Kotlin 侧只做透明占位与
 * 显示/隐藏控制。两条链各有独立的 tsfn 与 napi 回调, 互不抢占 Web 实例。
 *
 * # 四层桥 (照抄仓库既有 Battery/Crypto 模式: tsfn 发请求 + @CName 回调返回结果)
 * 1. Kotlin 本对象 `OhosVisibleWebViewBridge` 经 tsfn lambda 发命令 JSON;
 * 2. C++ `ohos_web_controller_dispatch` → `napi_call_threadsafe_function` → ArkTS 主线程
 *    `WebControllerCallJs` → ArkTS `registerWebController` 注册的回调;
 * 3. ArkTS 完成操作后调 `legado.webControllerCallback(requestId, resultJson)` → C++ dlsym
 *    `legado_web_controller_callback` → 本文件 [onOhosWebControllerCallback] → 唤醒
 *    [OhosVisibleWebViewBridge.invokeSync] 中阻塞的 CompletableDeferred, 或投递页面事件;
 * 4. tsfn 注入由 C++ `registerWebController` 经 @CName [registerOhosWebControllerFn] 完成。
 *
 * # 协议 (与 ArkTS 侧逐字段对齐, 详见 ArkTS handler 注释)
 * 请求 (Kotlin → ArkTS) 为
 * `{ "requestId": <number>, "action": <string>, "instanceId": <string>, "payload": "<JSON>" }`
 * (与 `WebViewBridgeRequest`/`ImageBridgeRequest` 同形, 多实例身份 instanceId 为必需字段)。
 * action:
 * - `"show"`: payload `OhosWebViewControllerPayload`
 *   (url/html/headers/wideViewPort/isLogin/sourceKey/loadId),
 *   ArkTS 显示可见 Web 并加载;
 * - `"loadUrl"`: payload `OhosWebUrlPayload` (仅 url);
 * - `"runJavaScript"`: payload `OhosWebScriptPayload` (script), 结果经 `result` 字段回送;
 * - `"getCookies"`: payload `OhosWebUrlPayload` (url), 结果经 `cookie` 字段回送;
 * - `"canGoBack"` / `"getUrl"` / `"goBack"` / `"reload"` / `"exitFullScreen"`.
 *
 * 响应/事件 (ArkTS → Kotlin) 为单个 JSON, 经 `webControllerCallback(requestId, resultJson)`:
 * - `requestId > 0`: 命令响应 `OhosWebControllerResult` (`ok` + `result`/`cookie`/`canGoBack`/`url`
 *   或 `ok=false,error`);
 * - `requestId == 0`: 主动页面事件 (同一 JSON 结构, 置 `event` 字段, 并带 `instanceId` 指明归属实例):
 *   `"onPageFinished"` (带 `url`/`cookie`, 可选 `title`)、`"onReceivedTitle"` (`title`)、
 *   `"onProgressChanged"` (`progress` 0..100)、`"onUrlChanged"` (`url`)、`"onCloseWindow"`。
 *
 * cookie 同步: `onPageFinished` 事件带页面 host 域 cookie, 由 [OhosWebViewSlot] 写回
 * [io.legado.app.help.http.CookieStoreProviders] (对齐 Android/Ios slot 的 onPageFinished 语义)。
 *
 * # 未就绪降级
 * ArkTS 未调 `legado.registerWebController` 时 [isReady] 为 false, 所有命令静默丢弃, slot 保持占位
 * (与既有桥 "未注册 tsfn 即降级" 一致), 不影响其他端。
 *
 * # 线程
 * 命令侧 `runBlocking + withTimeoutOrNull` 阻塞 JS 引擎线程等待 ArkTS 回调 (同 Image/Http/WebView
 * 桥, 二者为不同线程, 无死锁); 反向结果/事件经 @CName 在 ArkTS 主线程直推, 监听器回调即在该线程
 * 执行 (与 [io.legado.app.napi.OhosPlatformEventChannel] 同口径, Compose 状态更新即在此线程)。
 */

/** ArkTS `registerWebController` 发来的前台 Web 命令 (Kotlin → ArkTS, 与既有桥请求同形)。 */
@Serializable
private data class OhosWebControllerRequest(
    val requestId: Long,
    val action: String,
    /** 实例身份 (每槽位随机生成且唯一; ArkTS 桥按它隔离各实例记录)。 */
    val instanceId: String,
    val payload: String,
)

/**
 * `show` / `loadUrl` 命令 payload。
 *
 * @param url 目标 URL (与 html 二选一)
 * @param html 非空时以 loadDataWithBaseURL 加载 (对齐 Android loadDataWithBaseURL / iOS loadHTMLString)
 * @param headers 请求头 (含 User-Agent; 复用既有 [OhosNativeBridge.WebViewHeader], 字段 name/value 一致)
 * @param wideViewPort 是否 `useWideViewPort + loadWithOverviewMode` (对齐 Android slot)
 * @param isLogin 登录/验证场景 (cookie 需按 sourceKey 另存一份)
 * @param sourceKey 书源 key (isLogin 时按它回写 cookie)
 * @param loadId 加载身份 (RSS 明确加载动作; 同 URL 同 HTML 的明确刷新也是新动作; 默认 0 =
 *   非 RSS 既有调用方, ArkTS 侧去重键不含身份)
 */
@Serializable
data class OhosWebViewControllerPayload(
    val url: String? = null,
    val html: String? = null,
    val headers: List<OhosNativeBridge.WebViewHeader>? = null,
    val wideViewPort: Boolean = false,
    val isLogin: Boolean = false,
    val sourceKey: String? = null,
    val loadId: Long = 0,
)

/** `runJavaScript` 命令 payload。 */
@Serializable
data class OhosWebScriptPayload(
    val script: String,
)

/** 仅带 url 的命令 payload (`loadUrl` / `getCookies`); 无参命令省略该字段。 */
@Serializable
data class OhosWebUrlPayload(
    val url: String? = null,
)

/**
 * ArkTS → Kotlin 前台 Web 响应/事件 (与 ArkTS handler 逐字段对齐)。
 *
 * 命令响应 (`requestId > 0`) 用 [ok]/[result]/[cookie]/[canGoBack]/[url]/[error];
 * 主动页面事件 (`requestId == 0`) 用 [event] + 对应字段 ([url]/[cookie]/[title]/[progress])。
 */
@Serializable
data class OhosWebControllerResult(
    val ok: Boolean = true,
    val result: String? = null,
    val cookie: String? = null,
    val canGoBack: Boolean? = null,
    val url: String? = null,
    val error: String? = null,
    val event: String? = null,
    val title: String? = null,
    val progress: Int? = null,
    /** 实例身份 (仅主动事件 requestId=0 携带, 按它路由到对应槽位的监听器)。 */
    val instanceId: String? = null,
)

/** 前台 Web 页面事件监听器 (由 [OhosWebViewSlot] 按实例注册, 每个存活网页一份)。 */
fun interface OhosWebViewPageListener {
    fun onPageEvent(event: OhosWebControllerResult)
}

/**
 * 前台 Web 控制器桥真实实现 (napi tsfn ↔ ArkTS 可见 Web 组件)。
 *
 * 多实例: 每个槽位 (每存活网页) 一个 ArkTS Web 组件, 实例身份 instanceId 由 [OhosWebViewSlot]
 * 随机生成并随命令信封下发; 页面事件由 ArkTS 在事件 JSON 里带回 instanceId, 按实例路由到
 * 各槽位监听器。被压栈页面仍保留自己的历史与状态。
 */
object OhosVisibleWebViewBridge {

    /** tsfn 引用保护锁 (与 [io.legado.app.napi.OhosNativeBridge] 同模式)。 */
    private val lock = SynchronizedObject()

    /** C++ tsfn dispatch 入口 (由 @CName registerOhosWebControllerFn 注入)。 */
    @Volatile
    private var dispatch: ((String) -> Unit)? = null

    /** 同步命令等待槽: requestId → 等待项 (含归属实例, 释放时按实例清)。 */
    private class PendingSync(val deferred: CompletableDeferred<String>, val instanceId: String)

    private val pending = mutableMapOf<Long, PendingSync>()

    /** 异步命令回调槽: requestId → 回调项 (evaluateJavascript 用, 不阻塞调用线程)。 */
    private class PendingAsync(val instanceId: String, val onResult: (String?) -> Unit)

    private val asyncCallbacks = mutableMapOf<Long, PendingAsync>()

    /** 请求自增 ID (原子性由 [lock] 保护)。 */
    private var requestCounter = 0L

    /** 页面事件监听器 (Compose slot 按实例注册; 事件 JSON 带 instanceId 路由)。 */
    private val pageListeners = mutableMapOf<String, OhosWebViewPageListener>()

    /** ArkTS `registerWebController` 是否已完成 (tsfn 注入)。 */
    fun isReady(): Boolean = dispatch != null

    /** 注入 tsfn (由 @CName [registerOhosWebControllerFn] 调用)。 */
    fun registerDispatch(tsfn: (String) -> Unit) {
        synchronized(lock) {
            dispatch = tsfn
        }
    }

    /** 注册本实例页面事件监听器 (slot 组合时设置, 也是实例活跃登记)。 */
    fun setPageListener(instanceId: String, listener: OhosWebViewPageListener) {
        synchronized(lock) { pageListeners[instanceId] = listener }
    }

    /** 取下一个请求 ID。 */
    private fun nextRequestId(): Long = synchronized(lock) { ++requestCounter }

    /**
     * 发送请求 JSON 到 ArkTS: 与实例登记/释放同一临界区完成「除 release 外核活跃登记 →
     * 取 dispatch → tsfn 入队」, 同一 tsfn 队列内保证旧命令只能排在 release 之前,
     * release 后不会再有同 id 旧命令。tsfn 未注入/实例已释放/入队失败返回 false。
     */
    private fun sendRequest(requestId: Long, action: String, payloadJson: String, instanceId: String): Boolean {
        synchronized(lock) {
            // release 是释放协议自身的正常步骤 (撤销登记与排命令同锁排序), 绕活跃检查;
            // 其余命令只发给活跃实例 (检查后释放被同锁排序阻断, 不会先 release 后旧 show)
            if (action != "release" && !pageListeners.containsKey(instanceId)) {
                return false
            }
            val tsfn = dispatch ?: return false
            val json = KS_JSON.encodeToString(
                OhosWebControllerRequest(
                    requestId = requestId,
                    action = action,
                    instanceId = instanceId,
                    payload = payloadJson,
                )
            )
            return runCatching { tsfn(json) }.isSuccess
        }
    }

    /** fire-and-forget 命令 (无结果等待)。 */
    private fun fire(action: String, payloadJson: String, instanceId: String) {
        sendRequest(nextRequestId(), action, payloadJson, instanceId)
    }

    /**
     * 同步命令: 阻塞等待 ArkTS 返回原始结果 JSON。
     *
     * @param action 命令 action
     * @param payloadJson payload JSON 字符串
     * @param instanceId 实例身份 (归属记账; 实例释放时未决等待被释放)
     * @param timeoutMs 超时毫秒 (前台操作含页面加载, 给 15s, 对齐 AppConst.timeLimit)
     * @return ArkTS 返回的结果 JSON; tsfn 未注册/发送失败/超时返回 null
     */
    fun invokeSync(action: String, payloadJson: String, instanceId: String, timeoutMs: Long = 15000L): String? {
        val requestId = nextRequestId()
        val deferred = CompletableDeferred<String>()
        synchronized(lock) { pending[requestId] = PendingSync(deferred, instanceId) }
        if (!sendRequest(requestId, action, payloadJson, instanceId)) {
            synchronized(lock) { pending.remove(requestId) }
            return null
        }
        val result = runBlocking { withTimeoutOrNull(timeoutMs) { deferred.await() } }
        synchronized(lock) { pending.remove(requestId) }
        return result
    }

    /** 解析结果 JSON (失败返回 null)。 */
    private fun parseResult(json: String?): OhosWebControllerResult? {
        if (json.isNullOrEmpty()) return null
        return runCatching {
            KS_JSON.decodeFromString(OhosWebControllerResult.serializer(), json)
        }.getOrNull()
    }

    /** 安全调用监听器 (ArkTS 主线程直推; Compose 状态更新即在该线程, 与平台事件通道同口径)。 */
    private fun invokeListenerSafely(block: () -> Unit) {
        ignoreError(block)
    }

    /** 显示并加载前台 Web (含 headers/html/宽视口/登录标记; 命令带实例身份)。 */
    fun show(config: WebViewConfig, instanceId: String) {
        val payload = OhosWebViewControllerPayload(
            url = config.url,
            html = config.html,
            headers = config.headerMap.takeIf { it.isNotEmpty() }
                ?.map { (name, value) -> OhosNativeBridge.WebViewHeader(name, value) },
            wideViewPort = config.wideViewPort,
            isLogin = config.isLogin,
            sourceKey = config.sourceKey.takeIf { it.isNotBlank() },
            loadId = config.loadId,
        )
        fire("show", KS_JSON.encodeToString(payload), instanceId)
    }

    /** 加载 URL (不携带 headers, show 才带完整配置)。 */
    fun loadUrl(url: String, instanceId: String) {
        fire("loadUrl", KS_JSON.encodeToString(OhosWebUrlPayload(url = url)), instanceId)
    }

    /** 同步执行 JS 并取回结果 (接口保留; 前台 host 走异步 [evaluateJavascript] 避免阻塞回调线程)。 */
    fun runJavaScript(script: String, instanceId: String): String? {
        val json = invokeSync("runJavaScript", KS_JSON.encodeToString(OhosWebScriptPayload(script)), instanceId)
        return parseResult(json)?.result
    }

    /** 异步执行 JS, 结果经 [onResult] 回调 (在 ArkTS 主线程回推; 不阻塞调用线程)。 */
    fun evaluateJavascript(script: String, instanceId: String, onResult: (String?) -> Unit) {
        val requestId = nextRequestId()
        synchronized(lock) { asyncCallbacks[requestId] = PendingAsync(instanceId, onResult) }
        if (!sendRequest(requestId, "runJavaScript", KS_JSON.encodeToString(OhosWebScriptPayload(script)), instanceId)) {
            synchronized(lock) { asyncCallbacks.remove(requestId) }
            onResult(null)
        }
    }

    /** 取当前页面 cookie (同步; 失败返回 null)。 */
    fun getCookies(url: String, instanceId: String): String? {
        val json = invokeSync("getCookies", KS_JSON.encodeToString(OhosWebUrlPayload(url = url)), instanceId)
        return parseResult(json)?.cookie
    }

    /** 当前页 URL (同步; 失败返回 null, 调用方回退预取 URL)。 */
    fun getUrl(instanceId: String): String? {
        val json = invokeSync("getUrl", KS_JSON.encodeToString(OhosWebUrlPayload()), instanceId)
        return parseResult(json)?.url
    }

    /** 是否可后退 (同步; 失败返回 false)。 */
    fun canGoBack(instanceId: String): Boolean {
        val json = invokeSync("canGoBack", KS_JSON.encodeToString(OhosWebUrlPayload()), instanceId)
        return parseResult(json)?.canGoBack ?: false
    }

    /** 后退一步 (fire-and-forget)。 */
    fun goBack(instanceId: String) {
        fire("goBack", KS_JSON.encodeToString(OhosWebUrlPayload()), instanceId)
    }

    /** 重新加载当前页 (fire-and-forget)。 */
    fun reload(instanceId: String) {
        fire("reload", KS_JSON.encodeToString(OhosWebUrlPayload()), instanceId)
    }

    /** 退出网页 HTML5 视频全屏 (fire-and-forget)。 */
    fun exitFullScreen(instanceId: String) {
        fire("exitFullScreen", KS_JSON.encodeToString(OhosWebUrlPayload()), instanceId)
    }

    /**
     * 释放本实例 (ArkUIView2 onRelease / 组件离开组合时调用, 幂等): 同一临界区摘本
     * instanceId 的 listener/pending/async 并经 tsfn 排 release 命令 (FIFO: 既有命令先处理);
     * 结束等待/回调在锁外执行 (外部回调不持锁, 防重入影响其他实例)。重复调用无未决项时
     * 只重复排 release, ArkTS 侧记录不存在时为 no-op, 不会重复结束回调。
     */
    fun releaseInstance(instanceId: String) {
        val (settledPending, settledAsync) = synchronized(lock) {
            val settledPending = pending.entries
                .filter { it.value.instanceId == instanceId }
                .onEach { pending.remove(it.key) }
                .map { it.value }
            val settledAsync = asyncCallbacks.entries
                .filter { it.value.instanceId == instanceId }
                .onEach { asyncCallbacks.remove(it.key) }
                .map { it.value }
            pageListeners.remove(instanceId)
            // release 命令与撤销登记同锁排序: 排队队列里旧命令只能排在它之前
            sendRequest(nextRequestId(), "release", "{}", instanceId)
            settledPending to settledAsync
        }
        // 锁外结束等待/回调: 外部回调不持锁执行, 防重入影响其他实例
        settledPending.forEach { it.deferred.complete("") }
        settledAsync.forEach { it.onResult(null) }
    }

    /**
     * ArkTS → Kotlin 前台 Web 结果/事件入口 (由 @CName [onOhosWebControllerCallback] 调用)。
     *
     * @param requestId >0 = 命令响应 (唤醒等待方); =0 = 主动页面事件 (投递给 [pageListener])
     * @param resultJson 结果/事件 JSON ([OhosWebControllerResult])
     */
    fun onCallback(requestId: Long, resultJson: String) {
        if (requestId == 0L) {
            val event = parseResult(resultJson) ?: return
            // 按事件携带的实例身份路由 ( ArkTS 只推给存活实例; 无主事件静默丢弃)
            val listener = event.instanceId?.let { id ->
                synchronized(lock) { pageListeners[id] }
            } ?: return
            invokeListenerSafely { listener.onPageEvent(event) }
            return
        }
        // 先查异步槽 (evaluateJavascript), 再查同步槽
        val asyncCallback = synchronized(lock) { asyncCallbacks.remove(requestId) }
        if (asyncCallback != null) {
            val result = parseResult(resultJson)
            invokeListenerSafely { asyncCallback.onResult(result?.result) }
            return
        }
        val deferred = synchronized(lock) { pending.remove(requestId)?.deferred }
        if (deferred == null) {
            AppLog.putDebug("未知 requestId 的前台 Web 回调: $requestId", tag = "ohos-webview")
            return
        }
        deferred.complete(resultJson)
    }
}

/**
 * 注入前台 Web 控制器 tsfn (由 C++ legado_napi.cpp RegisterWebControllerCallback 调用)。
 *
 * 调用链: `ArkTS legado.registerWebController(cb)` → C++ 创建 napi_threadsafe_function →
 * C++ dlsym("legado_register_web_controller_fn") → 本函数 → [OhosVisibleWebViewBridge.registerDispatch]。
 *
 * # 顶层 @CName (非 object 成员)
 * 本函数刻意定义为顶层函数: C++ 侧 dlsym 后按 `void(*)(const char*)` 调用, 只压入逻辑实参
 * (与既有 `legado_register_toast_fn` 等由 object 成员导出、编译后仍额外占一个 thiz 寄存器的
 * 历史形态不同)。顶层函数无 thiz, x0 即 dispatch 指针, 调用约定与 C++ 侧逐字一致。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_web_controller_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_web_controller_fn")
fun registerOhosWebControllerFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosVisibleWebViewBridge.registerDispatch { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * ArkTS → Kotlin 前台 Web 结果/事件回调 (由 C++ legado_napi.cpp WebControllerCallback 调用)。
 *
 * 调用链: `ArkTS legado.webControllerCallback(requestId, resultJson)` → napi (C++) →
 * dlsym("legado_web_controller_callback") → 本函数 → [OhosVisibleWebViewBridge.onCallback]。
 *
 * # 顶层 @CName
 * 同 [registerOhosWebControllerFn]: 顶层函数保证 x0=requestId、x1=result 指针, 与 C++
 * `legado_int64_cstr_void_fn` 调用约定一致。
 *
 * @param requestId 与 [OhosVisibleWebViewBridge.invokeSync]/[OhosVisibleWebViewBridge.evaluateJavascript]
 *   生成的 requestId 对应; 0 表示主动页面事件
 * @param result 结果/事件 JSON (UTF-8 C 字符串)
 */
@CName("legado_web_controller_callback")
fun onOhosWebControllerCallback(requestId: Long, result: CPointer<ByteVar>) {
    OhosVisibleWebViewBridge.onCallback(requestId, result.toKString())
}
