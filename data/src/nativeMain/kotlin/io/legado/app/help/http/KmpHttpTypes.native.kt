package io.legado.app.help.http

import io.legado.app.constant.AppConst
import io.legado.app.help.UserAgentProviders
import io.legado.app.help.http.NativeUrlEntryEncoding.NativeFormEntry
import io.legado.app.help.http.NativeUrlEntryEncoding.NativeQueryEntry
import io.legado.app.utils.canonicalizeUri
import io.legado.app.utils.Closeable
import io.legado.app.utils.InputStream
import io.legado.app.utils.requireHttpScheme
import io.legado.app.utils.toInputStream
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.InterruptedIOException
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.BodyProgress
import io.ktor.client.plugins.onDownload
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.utils.EmptyContent
import io.ktor.http.ContentType
import eu.kanade.tachiyomi.network.interceptor.NativeChallenge
import eu.kanade.tachiyomi.network.interceptor.NativeChallengeRequest
import io.ktor.http.HttpHeaders
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.authority
import io.ktor.http.parseClientCookiesHeader
import io.ktor.http.parseServerSetCookieHeader
import io.ktor.http.renderCookieHeader
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.ktor.util.AttributeKey
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.concurrent.Volatile
import okio.Buffer
import okio.GzipSource
import okio.Inflater
import okio.InflaterSource
import okio.buffer
import okio.use

/**
 * OkHttp 跨平台抽象层 native (iOS/鸿蒙) actual 实现 (基于 Ktor, 两端仅引擎工厂不同:
 * [nativeKtorHttpClient] iOS Darwin / 鸿蒙 Curl ohos fork)。详见 commonMain KmpHttpTypes.kt expect 注释。
 *
 * 与 jvmAndAndroidMain (真实 OkHttp) 的行为差异:
 * - URL 规范化: [KmpHttpUrl] 构造只做 RFC 3986 逐段语法合法化 ([canonicalizeUri]), 不做
 *   OkHttp `toHttpUrl()` 级别的默认端口移除/路径合并; Darwin 引擎经 NSURLComponents 装 URL,
 *   段内非法字符或不成套的 `%` 抛 ObjC 异常无法捕获, 故必须先合法化
 * - 响应体: [KmpResponseBody] 构造时一次性读入内存 (Ktor 流只能读一次), 非流式
 * - 协议枚举: [KmpResponseBuilder.protocol] 入参忽略; networkResponse/priorResponse/isRedirect
 *   为重定向链占位 (Ktor 不暴露中间跳)
 * - 重定向: [HttpRedirect] 库驱动循环 (checkHttpMethod=false, 方法改写在内层逐跳适配),
 *   [KmpResponse.request] 为实际最终请求; allowHttpsDowngrade 对齐 OkHttp followSslRedirects=true;
 *   builder followRedirects(false) 不安装跳转循环 (OkHttp 同名语义)
 * - 压缩: 引擎自动协商解压 (Darwin NSURLSession / Curl CURLOPT_ACCEPT_ENCODING), 引擎侧
 *   dropCompressionHeaders 剥 Content-Encoding/Length, [decompressResponseBody] 只对未剥头的路径生效
 * - 超时: 默认 connect/read/call 均 15s, 规则显式值优先; Darwin 不支持独立连接超时, 由
 *   call timeout 总超时兜底 (Ktor 官方 HttpTimeout 引擎限制表)
 * - 拦截器: [KmpRequest.prepareForSend] 请求发出前等价执行 Android app 拦截器逻辑
 *   (UA 注入 / Keep-Alive / Cache-Control / Accept-Encoding / CookieJar 标记移除 + CookieJarBridge);
 *   发送失败重试一次 (对齐 retryOnConnectionFailure, 超时/取消不重试); TLS 用系统信任库
 * - 代理: http/https 经引擎配置 (iOS 纯 URL + Proxy-Authorization 请求头; 鸿蒙 CURLOPT_PROXY,
 *   账号密码随 proxy URL userinfo, CA 目录用鸿蒙官方路径, 见 leaf)
 * - Cookie: 业务 CookieJar 启用时唯一走业务 store (无第二持久引擎存储); 未启用时仅同 call
 *   临时保存跳转 Set-Cookie (维持原引擎行为), call 结束即随请求丢弃
 *
 * expect/actual constructor 规则: commonMain 的 expect class 未显式声明 constructor (隐式
 * public 无参), actual 侧提供 public 无参 constructor 供编译期匹配, internal secondary
 * constructor 接收实际参数, 由 builder / 工厂方法调用。
 */

// region Interceptor / Chain —— nativeMain 端不实际使用 Interceptor (OkHttp 概念), 接口为编译占位
actual interface KmpInterceptor {
    actual fun intercept(chain: KmpInterceptorChain): KmpResponse
}

actual interface KmpInterceptorChain {
    actual fun request(): KmpRequest
    actual fun proceed(request: KmpRequest): KmpResponse
}
// endregion

// region HttpClient / Builder —— 用 Ktor HttpClient 包装
/**
 * native (iOS/鸿蒙) 端 [KmpHttpClient] 实现: 内部持有 Ktor [HttpClient]。
 *
 * - [newCall] 创建 [NativeKmpCall], 持有 [KmpRequest] 与 [HttpClient] 引用;
 * - [newBuilder] 返回新 [KmpHttpClientBuilder], 复制现有配置 (timeout 等)。
 *
 * 注: [ktorClient] 是 nullable, 无参 constructor 创建的实例未初始化, 调用 [newCall] 会抛异常;
 * 实际使用通过 [KmpHttpClientBuilder.build] 创建已初始化的实例。
 */
actual class KmpHttpClient {
    var ktorClient: HttpClient? = null
        private set
    private var readTimeoutMillis: Long = 0L
    internal var callTimeoutMillis: Long = 0L
    private var followRedirects: Boolean = true
    internal var proxyHost: String? = null
        private set
    internal var proxyPort: Int = 0
        private set
    internal var proxyUsername: String? = null
        private set
    internal var proxyPassword: String? = null
        private set

    /** 派生值: "Basic " + base64(user:pass); 请求发出时附加 Proxy-Authorization 头 */
    internal var proxyAuthHeader: String? = null
        private set

    // 给 expect class 匹配的 public 无参 constructor (commonMain 不直接调用)
    constructor()

    internal constructor(
        ktorClient: HttpClient,
        readTimeoutMillis: Long,
        callTimeoutMillis: Long,
        proxyHost: String? = null,
        proxyPort: Int = 0,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        proxyAuthHeader: String? = null,
        followRedirects: Boolean = true,
    ) {
        this.ktorClient = ktorClient
        this.readTimeoutMillis = readTimeoutMillis
        this.callTimeoutMillis = callTimeoutMillis
        this.proxyHost = proxyHost
        this.proxyPort = proxyPort
        this.proxyUsername = proxyUsername
        this.proxyPassword = proxyPassword
        this.proxyAuthHeader = proxyAuthHeader
        this.followRedirects = followRedirects
    }

    actual fun newCall(request: KmpRequest): KmpCall {
        ktorClient
            ?: throw IllegalStateException("KmpHttpClient not initialized (use KmpHttpClientBuilder.build())")
        return NativeKmpCall(this, request)
    }

    actual fun newBuilder(): KmpHttpClientBuilder {
        return KmpHttpClientBuilder().also {
            it.readTimeoutMillis = readTimeoutMillis
            it.callTimeoutMillis = callTimeoutMillis
            it.proxyHost = proxyHost
            it.proxyPort = proxyPort
            it.proxyUsername = proxyUsername
            it.proxyPassword = proxyPassword
            it.followRedirects = followRedirects
        }
    }
}

/**
 * native (iOS/鸿蒙) 端 [KmpHttpClientBuilder] 实现: 累积 timeout 配置, [build] 时构造 Ktor [HttpClient]。
 *
 * 超时统一走 Ktor [HttpTimeout] 插件 (跨引擎标准 API; 按 Ktor 官方 HttpTimeout 引擎限制表,
 * Darwin 仅支持 Request/Socket 两项超时):
 * - `requestTimeoutMillis` 对应 OkHttp callTimeout (整个请求周期上限);
 * - `connectTimeoutMillis` 在 Darwin 引擎不支持独立设置, 赋值无效, 连接挂起由
 *   `requestTimeoutMillis` 总超时兜底;
 * - `socketTimeoutMillis` 对应 OkHttp readTimeout (两次数据包之间最大间隔);
 * - writeTimeout 不在此处单独配置。
 *
 * 默认值与 Android HttpHelper 对齐 (connect/read/write/call 均 15s):
 * 0 = 未显式配置 → 默认 15s; AnalyzeUrlCore 规则显式 timeout 时经 setter 覆盖优先。
 */
actual class KmpHttpClientBuilder actual constructor() {
    internal var readTimeoutMillis: Long = 0L
    internal var callTimeoutMillis: Long = 0L
    internal var proxyHost: String? = null
    internal var proxyPort: Int = 0
    internal var proxyUsername: String? = null
    internal var proxyPassword: String? = null
    internal var followRedirects: Boolean = true

    actual fun readTimeout(duration: Duration): KmpHttpClientBuilder {
        readTimeoutMillis = duration.inWholeMilliseconds
        return this
    }

    actual fun callTimeout(duration: Duration): KmpHttpClientBuilder {
        callTimeoutMillis = duration.inWholeMilliseconds
        return this
    }

    /**
     * 记录 HTTP 代理配置 (http/https; 引擎差异见 [nativeKtorHttpClient])。
     */
    internal fun proxy(
        host: String,
        port: Int,
        username: String?,
        password: String?
    ): KmpHttpClientBuilder {
        proxyHost = host
        proxyPort = port
        proxyUsername = username
        proxyPassword = password
        return this
    }

    /** OkHttp followRedirects 语义: false 时不安装 [HttpRedirect], 请求不跟随跳转。 */
    internal fun followRedirects(follow: Boolean): KmpHttpClientBuilder {
        followRedirects = follow
        return this
    }

    actual fun build(): KmpHttpClient {
        // 与 Android HttpHelper 对齐: connect/read/write/call 默认均 15s; 0 = 未显式配置 → 默认 15s
        // (AnalyzeUrlCore 规则显式 readTimeout/callTimeout 时经上面 setter 覆盖, 显式值优先)
        val effectiveReadTimeout =
            if (readTimeoutMillis > 0) readTimeoutMillis else DEFAULT_TIMEOUT_MS
        val effectiveCallTimeout =
            if (callTimeoutMillis > 0) callTimeoutMillis else DEFAULT_TIMEOUT_MS
        val shouldFollow = followRedirects
        val (client, proxyAuthHeader) = nativeKtorHttpClient(proxyHost, proxyPort, proxyUsername, proxyPassword) {
            // 下载进度: BodyProgress 插件在响应通道上逐字节上报 (NativeKmpCall 经 onDownload 注册,
            // 漫画页下载进度/转圈环心消费, 对照 desktop okhttp ProgressResponseBody 拦截器)
            install(BodyProgress)
            // 超时走 Ktor HttpTimeout 插件:
            // - requestTimeoutMillis 对应 OkHttp callTimeout (整个请求周期上限: 发请求到收响应)
            // - connectTimeoutMillis: Darwin 引擎不支持独立连接超时 (Ktor 官方 HttpTimeout
            //   引擎限制表), 此赋值在 iOS 无效, 连接挂起由 requestTimeoutMillis 总超时兜底
            // - socketTimeoutMillis 对应 OkHttp readTimeout (两次数据包之间最大间隔);
            //   writeTimeout 不在此处单独配置
            install(HttpTimeout) {
                requestTimeoutMillis = effectiveCallTimeout
                connectTimeoutMillis = DEFAULT_TIMEOUT_MS
                socketTimeoutMillis = effectiveReadTimeout
            }
            followRedirects = shouldFollow
            // 跳转循环/20 跳上限/取消全由库 HttpRedirect 驱动; checkHttpMethod=false 让
            // 非 GET/HEAD 也可跟随, 方法改写由内层逐跳适配 (见下方 intercept), 不自写循环;
            // shouldFollow=false 时 config 不自动安装也不手动安装 (OkHttp 语义, jsoup 按请求关闭)
            if (shouldFollow) {
                install(HttpRedirect) {
                    checkHttpMethod = false
                    // 对齐 OkHttp followSslRedirects=true 现有语义: 允许 https→http 跳转
                    allowHttpsDowngrade = true
                }
            }
        }
        // Ktor 驱动跳转；此拦截器仅补齐方法转换、跨源头清理和每跳 Cookie 同步。
        client.plugin(HttpSend).intercept { request ->
            request.attributes.getOrNull(PrevHopAttributeKey)?.let { prev ->
                if ((prev.status == 303 && request.method != HttpMethod.Head) ||
                    ((prev.status == 301 || prev.status == 302) && request.method == HttpMethod.Post)
                ) {
                    request.method = HttpMethod.Get
                    request.setBody(EmptyContent)
                    request.headers.remove(HttpHeaders.ContentLength)
                    request.headers.remove(HttpHeaders.ContentType)
                    request.headers.remove(HttpHeaders.TransferEncoding)
                }
                if (prev.url.protocol != request.url.protocol ||
                    prev.url.authority != request.url.authority
                ) {
                    request.headers.remove(HttpHeaders.Cookie)
                    request.headers.remove(HttpHeaders.Authorization)
                }
            }
            val enableCookieJar = request.attributes.getOrNull(CookieJarEnabledAttributeKey) == true
            val callCookies = request.attributes.getOrNull(CallCookiesStorageAttributeKey)
            if (enableCookieJar) {
                // 按当前 hop URL 合业务 cookie (首发已合, 同 key merge 抵消)
                CookieJarBridgeHolder.get()?.loadRequest(request.toKmpRequestSnapshot())
                    ?.header(HttpHeaders.Cookie)?.let { cookie ->
                        request.headers.remove(HttpHeaders.Cookie)
                        request.headers.append(HttpHeaders.Cookie, cookie)
                    }
            } else if (callCookies != null) {
                // 同 call 临时 cookie 按 hop URL 整头接管 (存储含播种的原值与各跳 Set-Cookie;
                // renderClientCookies 在 3.3.3 为私有, 用其公开组成 renderCookieHeader)
                val rendered = callCookies.get(request.url.build())
                    .joinToString("; ", transform = ::renderCookieHeader)
                request.headers.remove(HttpHeaders.Cookie)
                if (rendered.isNotEmpty()) request.headers.append(HttpHeaders.Cookie, rendered)
            }
            val call = execute(request)
            // 本次 status + 实际请求 URL 回写进同一 builder, 下次 takeFrom 复制即继承 (无全局状态)
            request.attributes.put(PrevHopAttributeKey, PrevHop(call.response.status.value, call.request.url))
            if (enableCookieJar) {
                // 元数据无 body, 不为读中间体 (终跳体由发送链真实读)
                CookieJarBridgeHolder.get()?.saveResponse(
                    KmpResponse(
                        code = call.response.status.value,
                        message = call.response.status.description,
                        headers = call.response.headers.entries().associate { it.key to it.value },
                        body = null,
                        contentType = call.response.headers[HttpHeaders.ContentType],
                        request = request.toKmpRequestSnapshot(call.request.url.toString()),
                    )
                )
            } else if (callCookies != null) {
                // 本跳 Set-Cookie 存入同 call 临时存储 (标准 parseServerSetCookieHeader)
                call.response.headers.getAll(HttpHeaders.SetCookie)?.forEach { setCookie ->
                    callCookies.addCookie(call.request.url, parseServerSetCookieHeader(setCookie))
                }
            }
            call
        }
        return KmpHttpClient(
            client,
            effectiveReadTimeout,
            effectiveCallTimeout,
            proxyHost,
            proxyPort,
            proxyUsername,
            proxyPassword,
            proxyAuthHeader,
            shouldFollow,
        )
    }
}

/**
 * 两端真实 Ktor engine factory (iOS Darwin / 鸿蒙 Curl ohos fork) 的窄分派点: 引擎专属配置
 * 只允许出现在 leaf。第二返回值为代理认证请求头 (iOS: "Basic ..." 随请求发 Proxy-Authorization;
 * 鸿蒙: null, 账号密码经 proxy URL userinfo 走库通道, 不额外上行请求头)。
 */
internal expect fun nativeKtorHttpClient(
    proxyHost: String?,
    proxyPort: Int,
    proxyUsername: String?,
    proxyPassword: String?,
    clientConfig: HttpClientConfig<*>.() -> Unit,
): Pair<HttpClient, String?>

/** 上一跳事实 (单请求 attributes): 状态码 + 实际请求 URL; 每跳执行后回写, 随 takeFrom 继承。 */
private class PrevHop(val status: Int, val url: Url)

private val PrevHopAttributeKey = AttributeKey<PrevHop>("legadoPrevHop")
private val CookieJarEnabledAttributeKey = AttributeKey<Boolean>("legadoEnableCookieJar")

/** 未启用业务 CookieJar 时，只在本次请求的跳转之间保留 Cookie。 */
private val CallCookiesStorageAttributeKey = AttributeKey<AcceptAllCookiesStorage>("legadoCallCookies")

/** [HttpRequestBuilder] 当前 hop 的 [KmpRequest] 快照 (仅 URL/method/headers; cookie 桥不用 body)。 */
private fun HttpRequestBuilder.toKmpRequestSnapshot(finalUrl: String? = null): KmpRequest = KmpRequest(
    finalUrl ?: url.buildString(),
    method.value,
    headers.entries().flatMap { (name, values) -> values.map { name to it } },
    null,
)
// endregion

// region Request / Builder —— 数据载体, 持有 url/method/headers/body
/**
 * nativeMain 端 [KmpRequest] 实现: 数据载体, 持有请求 URL/method/headers/body。
 *
 * 由 [KmpRequestBuilder.build] 构造, 在 [NativeKmpCall] 内转为 Ktor [HttpRequestBuilder]。
 */
actual class KmpRequest {
    internal var urlStr: String = "http://localhost/"
        private set
    internal var method: String = "GET"
        private set
    internal var headers: List<Pair<String, String>> = emptyList()
        private set
    internal var body: KmpRequestBody? = null
        private set

    constructor()

    internal constructor(
        urlStr: String,
        method: String,
        headers: List<Pair<String, String>>,
        body: KmpRequestBody?
    ) {
        this.urlStr = urlStr
        this.method = method
        this.headers = headers
        this.body = body
    }

    actual fun newBuilder(): KmpRequestBuilder {
        return KmpRequestBuilder().also { b ->
            b.urlStr = urlStr
            b.method = method
            b.headers.addAll(headers)
            b.body = body
        }
    }

    actual fun header(name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    actual val url: KmpHttpUrl
        get() = KmpHttpUrl(urlStr)
}

actual class KmpRequestBuilder actual constructor() {
    internal var urlStr: String = "http://localhost/"
    internal var method: String = "GET"
    internal val headers: MutableList<Pair<String, String>> = mutableListOf()
    internal var body: KmpRequestBody? = null

    actual fun url(url: String): KmpRequestBuilder {
        // 经值类型构造入口, 与 url(KmpHttpUrl) 共用同一条合法化路径
        return url(KmpHttpUrl(url))
    }

    actual fun url(url: KmpHttpUrl): KmpRequestBuilder {
        urlStr = url.urlStr ?: "http://localhost/"
        return this
    }

    actual fun addHeader(name: String, value: String): KmpRequestBuilder {
        headers.add(name to value)
        return this
    }

    actual fun header(name: String, value: String): KmpRequestBuilder {
        // OkHttp header() 替换同名 header; 这里移除已有同名, 再添加 (行为对齐)
        headers.removeAll { it.first.equals(name, ignoreCase = true) }
        headers.add(name to value)
        return this
    }

    actual fun removeHeader(name: String): KmpRequestBuilder {
        headers.removeAll { it.first.equals(name, ignoreCase = true) }
        return this
    }

    actual fun get(): KmpRequestBuilder {
        method = "GET"
        body = null
        return this
    }

    actual fun post(body: KmpRequestBody): KmpRequestBuilder {
        method = "POST"
        this.body = body
        return this
    }

    actual fun method(method: String, body: KmpRequestBody?): KmpRequestBuilder {
        this.method = method.uppercase()
        this.body = body
        return this
    }

    actual fun build(): KmpRequest {
        return KmpRequest(urlStr, method, headers.toList(), body)
    }
}
// endregion

// region Response / Builder / Body —— 用 Ktor HttpResponse 包装
/**
 * nativeMain 端 [KmpResponse] 实现: 持有 Ktor [HttpResponse] 元数据 + 已读出的 body 字节。
 *
 * - [code]/[message]/[headers]/[isSuccessful] 取自 [HttpResponse];
 *   [request] 为实际最终请求 (来自 Ktor call.request, 与 OkHttp request 语义一致)
 * - [body] 为内存字节 ([NativeKmpResponseBody]), 构造时不读流, 可多次访问 (非 OkHttp 流式)
 * - [networkResponse]/[priorResponse]/[isRedirect] 为重定向链占位 (Ktor 不暴露中间跳)
 */
actual class KmpResponse : Closeable {
    internal var codeVal: Int = 200
        private set
    internal var messageVal: String = "OK"
        private set
    internal var headersVal: Map<String, List<String>> = emptyMap()
        private set
    internal var bodyBytes: ByteArray? = null
        private set
    internal var contentTypeStr: String? = null
        private set
    internal var requestVal: KmpRequest = KmpRequest()
        private set
    internal var priorResponseVal: KmpResponse? = null
        private set

    constructor()

    // 给 Ktor 实际请求构造: body 为发送链已读出的字节 (构造不读流), gzip/deflate 按
    // Content-Encoding 透明解压 (对齐 Android DecompressInterceptor); finalUrl 为最终请求
    // URL (与原始请求不同 = 发生过重定向)
    internal constructor(
        ktorResponse: HttpResponse,
        request: KmpRequest,
        finalUrl: String? = null,
        rawBody: ByteArray,
    ) {
        codeVal = ktorResponse.status.value
        messageVal = ktorResponse.status.description
        headersVal = ktorResponse.headers.entries().associate { it.key to it.value }
        contentTypeStr = ktorResponse.headers[HttpHeaders.ContentType]
        bodyBytes = decompressResponseBody(
            rawBody,
            ktorResponse.headers[HttpHeaders.ContentEncoding]
        )
        // OkHttp 语义: response.request = 实际发送的请求。一律取 Ktor call.request 真实快照
        // (重定向后 method/headers 可能变化, 如 303 回原 URL, 不能按 URL 是否变化决定是否读取)。
        // priorResponse 合成一个 302 占位 (Ktor 不暴露重定向链中间跳, 只标记发生过重定向,
        // 供 WebBook.checkRedirect 的调试日志判定)
        val actualCallRequest = ktorResponse.call.request
        // 最终 method 为 GET/HEAD 时 body 置 null (重定向语义); 307/308 等保方法保留原字节体
        val finalBody = when (actualCallRequest.method.value.uppercase()) {
            "GET", "HEAD" -> null
            else -> request.body
        }
        val finalRequest = KmpRequest(
            finalUrl ?: request.url.toString(),
            actualCallRequest.method.value,
            actualCallRequest.headers.entries().flatMap { (name, values) -> values.map { name to it } },
            finalBody,
        )
        requestVal = finalRequest
        priorResponseVal = if (finalUrl != null && finalUrl != request.url.toString()) {
            KmpResponse(
                code = 302,
                message = "redirect",
                headers = emptyMap(),
                body = null,
                contentType = null,
                request = request,
            )
        } else {
            null
        }
    }

    // 给 StrResponse 等手动构造场景 (用 KmpResponseBuilder)
    internal constructor(
        code: Int,
        message: String,
        headers: Map<String, List<String>>,
        body: ByteArray?,
        contentType: String?,
        request: KmpRequest
    ) {
        this.codeVal = code
        this.messageVal = message
        this.headersVal = headers
        this.bodyBytes = body
        this.contentTypeStr = contentType
        this.requestVal = request
    }

    actual val code: Int get() = codeVal
    actual val message: String get() = messageVal
    actual val body: KmpResponseBody
        get() = NativeKmpResponseBody(bodyBytes ?: ByteArray(0), contentTypeStr)
    actual val isSuccessful: Boolean get() = codeVal in 200..299
    actual val request: KmpRequest get() = requestVal
    actual val networkResponse: KmpResponse? get() = null
    actual val priorResponse: KmpResponse? get() = priorResponseVal
    actual val isRedirect: Boolean get() = codeVal in 300..399

    actual fun headers(): KmpHeaders = KmpHeaders(headersVal)

    actual fun headers(name: String): List<String> =
        headersVal.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            ?: emptyList()

    actual fun newBuilder(): KmpResponseBuilder {
        return KmpResponseBuilder().also { b ->
            b.codeVal = codeVal
            b.messageVal = messageVal
            b.headersVal.putAll(headersVal)
            b.bodyBytes = bodyBytes
            b.contentTypeStr = contentTypeStr
            b.requestVal = requestVal
        }
    }

    actual override fun close() {
        // body 已读入内存, 无底层流需关闭; Ktor HttpResponse 由 HttpClient 管理
    }
}

// KP4 修复: header 从 expect class 成员改为扩展函数 (避免 typealias 默认参数限制)
// nativeMain actual 实现: 从 headersVal 中查找首个匹配 (不区分大小写, 与 OkHttp 行为一致)
actual fun KmpResponse.header(name: String, defaultValue: String?): String? {
    return headersVal.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
        ?: defaultValue
}

actual class KmpResponseBuilder actual constructor() {
    internal var codeVal: Int = 200
    internal var messageVal: String = "OK"
    internal val headersVal: MutableMap<String, List<String>> = LinkedHashMap()
    internal var bodyBytes: ByteArray? = null
    internal var contentTypeStr: String? = null
    internal var requestVal: KmpRequest = KmpRequest()

    actual fun code(code: Int): KmpResponseBuilder {
        codeVal = code
        return this
    }

    actual fun message(message: String): KmpResponseBuilder {
        messageVal = message
        return this
    }

    actual fun protocol(protocol: KmpProtocol): KmpResponseBuilder {
        // Ktor 不暴露 Protocol 概念, 忽略入参 (与 stub 行为一致)
        return this
    }

    actual fun request(request: KmpRequest): KmpResponseBuilder {
        requestVal = request
        return this
    }

    actual fun removeHeader(name: String): KmpResponseBuilder {
        headersVal.keys.removeAll { it.equals(name, ignoreCase = true) }
        return this
    }

    actual fun body(body: KmpResponseBody): KmpResponseBuilder {
        // KmpResponseBody 在 nativeMain 是 NativeKmpResponseBody, 取其 bytes 缓存
        val nativeBody = body as? NativeKmpResponseBody
        bodyBytes = nativeBody?.bytesValue
        contentTypeStr = nativeBody?.contentTypeValue
        return this
    }

    actual fun build(): KmpResponse {
        return KmpResponse(codeVal, messageVal, headersVal, bodyBytes, contentTypeStr, requestVal)
    }
}

/**
 * nativeMain 端 [KmpResponseBody] 实现: 包装已缓存的字节数组。
 *
 * Ktor [HttpResponse.bodyAsBytes] 是 suspend 且流只能读一次;
 * 这里在 [KmpResponse] 构造时一次性读到 [bytesValue], 之后 [bytes]/[string]/[byteStream]
 * 均从内存缓存读取, 可多次访问 (与 OkHttp ResponseBody 行为对齐)。
 */
actual abstract class KmpResponseBody : Closeable {
    actual fun bytes(): ByteArray = (this as NativeKmpResponseBody).bytesValue
    actual fun byteStream(): InputStream = (this as NativeKmpResponseBody).bytesValue.toInputStream()
    actual abstract fun contentType(): KmpMediaType?
    actual fun string(): String = bytes().decodeToString()
    actual override fun close() {
        // 内存字节数组, 无需关闭
    }

    actual companion object {
        actual val EMPTY: KmpResponseBody
            get() = NativeKmpResponseBody(ByteArray(0), null)
    }
}

/**
 * nativeMain 端 [KmpResponseBody] 真实实现类 (内部用)。
 *
 * 与 jvmAndAndroidMain 经 typealias 等价 okhttp3.ResponseBody 不同,
 * nativeMain 用真实 class 继承 [KmpResponseBody], 持有字节数组缓存。
 */
internal class NativeKmpResponseBody(
    internal val bytesValue: ByteArray,
    internal val contentTypeValue: String?
) : KmpResponseBody() {
    override fun contentType(): KmpMediaType? = contentTypeValue?.let { NativeKmpMediaType(it) }
}
// endregion

// region Call / Callback —— 用协程包裹 Ktor suspend 调用
/**
 * nativeMain 端 [KmpCall] 实现: 用协程 [CoroutineScope] 包裹 Ktor 请求。
 *
 * - [enqueue] 启动协程异步执行, 完成后回调 [KmpCallback] (在 [Dispatchers.Default] 上)
 * - [execute] 用 [runBlocking] 阻塞当前线程同步执行 (与 OkHttp execute 行为对齐)
 * - [cancel] 取消协程 Job (与 OkHttp Call.cancel 行为对齐)
 *
 * 注: [execute] 在 Kotlin/Native 主线程调用可能 deadlock (与 JVM runBlocking 行为不同),
 * 调用方需在后台线程使用 (与 WebDav.native.kt 中 readRange 同样模式)。
 */
internal class NativeKmpCall(
    private val client: KmpHttpClient,
    private val request: KmpRequest
) : KmpCall {
    // call 生命周期唯一执行 Job: scope (enqueue) 与同步 execute 共用, cancel 取消同一个
    private val job = Job()
    private val scope = CoroutineScope(job + Dispatchers.Default)

    /** 每 call 绝对截止 (limitCallTimeout 调用时即定 = markNow+remaining, 不在 enqueue 后重新起算)。 */
    @Volatile
    internal var perCallDeadline: TimeSource.Monotonic.ValueTimeMark? = null

    override fun enqueue(responseCallback: KmpCallback) {
        scope.launch {
            try {
                val response = executeKtor()
                responseCallback.onResponse(this@NativeKmpCall, response)
            } catch (e: Exception) {
                // 转 okio.IOException (与 OkHttp Callback.onFailure 签名对齐)
                val ioException = if (e is okio.IOException) e else okio.IOException(e.message, e)
                responseCallback.onFailure(this@NativeKmpCall, ioException)
            }
        }
    }

    override fun cancel() {
        job.cancel()
    }

    override fun execute(): KmpResponse = runBlocking(job) { executeKtor() }

    /**
     * 单次 call 的真实 suspend 流程: 最外层唯一窗口 = min(client call timeout, 每 call
     * 剩余预算, 15 秒操作上限), 包首次网络/挑战排队求解/凭证回写/重发/读体, 各阶段共享剩余。
     * 重发补回 CookieJar 标记后走同一 prepareForSend 合入新凭证 (标记不出网)。
     */
    private suspend fun executeKtor(): KmpResponse {
        // 有效绝对截止 = min(每 call 截止, call 开始+client call timeout, call 开始+15 秒上限);
        // 剩余 <=0 时 withTimeout 立即标准超时, 不给过期预算补正数
        val callStart = TimeSource.Monotonic.markNow()
        val configuredDeadline = callStart + if (client.callTimeoutMillis > 0) {
            client.callTimeoutMillis.milliseconds
        } else Duration.INFINITE
        val deadline = perCallDeadline?.let { minOf(it, configuredDeadline) } ?: configuredDeadline
        return withTimeout(deadline - TimeSource.Monotonic.markNow()) {
            NativeChallenge.handle(
                enableCookieJar = request.header(cookieJarHeader) != null,
                proxied = client.proxyHost != null,
                deadline = deadline,
                // 挑战求解元数据取自实际发生挑战的请求 (重定向后最终请求)
                challengeRequest = { resp ->
                    NativeChallengeRequest(resp.request.url.toString(), resp.request.method, resp.request.headers.toMap())
                },
            ) { first ->
                sendKmp(
                    if (first == null) request else first.request.withCookieJarMarker(),
                    deadline,
                )
            }
        }
    }

    /** 业务 cookie 栈重发补回内部 CookieJar 标记 (prepareForSend 摘除, 标记不出网)。 */
    private fun KmpRequest.withCookieJarMarker(): KmpRequest =
        if (request.header(cookieJarHeader) != null) {
            newBuilder().header(cookieJarHeader, "1").build()
        } else {
            this
        }

    /**
     * 实际执行 Ktor 请求 (suspend): 应用层拦截器等价逻辑 + Ktor 请求 + 失败重试。
     *
     * 流程 (对照 Android HttpHelper.createOkHttpClient 的 app 拦截器):
     * 1. [KmpRequest.prepareForSend]: UA 注入 / Keep-Alive / Connection / Cache-Control /
     *    Accept-Encoding / "CookieJar" 标记头移除 + CookieJarBridge.loadRequest 注入 Cookie 头;
     * 2. 代理认证头 Proxy-Authorization (仅代理客户端配置账号密码时);
     * 3. 单请求 timeout 用本 call 唯一窗口的剩余时间 (不重新计时, 不新建 client);
     * 4. 发送失败重试一次 (对齐 OkHttp retryOnConnectionFailure=true; 超时/取消不重试);
     * 5. body 在 suspend 链真实读出 (取消/超时如实传播); cookie 由内层 HttpSend 每跳
     *    经 CookieJarBridge (业务) 或同 call 临时存储 (未启用) 回写, 不在此处重复写。
     */
    private suspend fun sendKmp(kmpRequest: KmpRequest, deadline: TimeSource.Monotonic.ValueTimeMark): KmpResponse {
        val ktorClient = client.ktorClient
            ?: throw IllegalStateException("KmpHttpClient not initialized (use KmpHttpClientBuilder.build())")
        val enableCookieJar = kmpRequest.header(cookieJarHeader) != null
        val prepared = kmpRequest.prepareForSend()
        val ktorRequest = prepared.toKtorHttpRequestBuilder()
        client.proxyAuthHeader?.let { ktorRequest.header(HttpHeaders.ProxyAuthorization, it) }
        ktorRequest.attributes.put(CookieJarEnabledAttributeKey, enableCookieJar)
        if (!enableCookieJar) {
            // 同 call 一次性 cookie 存储: 原请求显式 Cookie 头先按原 URL 作用域入库
            // (标准 parseClientCookiesHeader, 空值/原值保留; Cookie.fillDefaults 在 addCookie
            // 内按 URL 补域/路径), 后续 hop 由存储按 hop URL 过滤回放, 不裸转发跨域旧头
            val callCookies = AcceptAllCookiesStorage()
            ktorRequest.attributes.put(CallCookiesStorageAttributeKey, callCookies)
            ktorRequest.headers[HttpHeaders.Cookie]?.let { header ->
                val url = ktorRequest.url.build()
                parseClientCookiesHeader(header).forEach { (name, value) ->
                    callCookies.addCookie(url, Cookie(name, value, encoding = CookieEncoding.RAW, path = "/"))
                }
            }
        }
        // 发送/读体都在本 call 唯一窗口内: 剩余 <=0 时 withTimeout 立即标准超时, 不再发请求
        val remainingMs = (deadline - TimeSource.Monotonic.markNow()).inWholeMilliseconds
        return withTimeout(remainingMs) {
            ktorRequest.timeout { requestTimeoutMillis = remainingMs }
            // 字节级下载进度: Ktor onDownload (BodyProgress 插件) 按 url 广播到注册表
            // (漫画页 Image 的 DisposableEffect 监听转圈环心; 无监听者时仅遍历空表)
            ktorRequest.onDownload { bytesSentTotal, contentLength ->
                DownloadProgressRegistry.notify(prepared.url.toString(), bytesSentTotal, contentLength)
            }
            val httpResponse = ktorClientRequest(ktorClient, ktorRequest)
            // Ktor 自动跟随重定向: 响应关联的最终请求 URL (与 prepared.url 不同即发生过重定向)
            val finalUrl = httpResponse.call.request.url.toString()
            val rawBody = httpResponse.bodyAsBytes()
            KmpResponse(httpResponse, prepared, finalUrl, rawBody)
        }
    }

    /** retryOnConnectionFailure(true) 等价: 非超时类传输错误重试一次 (OkHttp 默认重试) */
    private suspend fun ktorClientRequest(
        ktorClient: HttpClient,
        ktorRequest: HttpRequestBuilder
    ): HttpResponse {
        suspend fun send(): HttpResponse {
            ktorRequest.attributes.remove(PrevHopAttributeKey)
            return ktorClient.request(ktorRequest)
        }
        return try {
            send()
        } catch (e: IOException) {
            // Ktor 各引擎异常 (ConnectTimeoutException / SocketTimeoutException /
            // HttpRequestTimeoutException 等) 均继承 kotlinx.io.IOException
            if (!e.isRetryableTransportError()) throw e
            // body 是内存字节 (ByteArrayContent), 可安全重发
            send()
        }
    }

    private fun Throwable.isRetryableTransportError(): Boolean {
        if (this is CancellationException) return false
        // 超时类异常不重试 (与 OkHttp 对 InterruptedIOException 不重试一致)
        if (this is InterruptedIOException) return false
        if (this is ConnectTimeoutException) return false
        if (this is HttpRequestTimeoutException) return false
        return true
    }
}

/** 每 call 绝对截止下发 (调用时即定); 按更短原则设置, 不得扩大已配置的超时, 不新建 client。 */
internal actual fun KmpCall.limitCallTimeout(timeoutMillis: Long) {
    val call = this as NativeKmpCall
    val deadline = TimeSource.Monotonic.markNow() + timeoutMillis.milliseconds
    val existing = call.perCallDeadline
    if (existing == null || deadline < existing) {
        call.perCallDeadline = deadline
    }
}
actual interface KmpCall {
    actual fun enqueue(responseCallback: KmpCallback)
    actual fun cancel()
    actual fun execute(): KmpResponse
}

actual interface KmpCallback {
    actual fun onFailure(call: KmpCall, e: okio.IOException)
    actual fun onResponse(call: KmpCall, response: KmpResponse)
}
// endregion

// region FormBody / HttpUrl / MediaType / RequestBody / Headers / Protocol
actual class KmpFormBodyBuilder actual constructor() {
    // OkHttp FormBody: add/addEncoded 入口即完成 canonicalize (FORM_ENCODE_SET, 标志决定 %/+ 语义),
    // build 只拼接 —— 与 OkHttp names/values 列表存放已编码条目同构
    private val entries: MutableList<NativeFormEntry> = mutableListOf()

    actual fun add(name: String, value: String): KmpFormBodyBuilder {
        // OkHttp add: 未编码入参 (`+`→%2B, 空格→`+`, FORM_ENCODE_SET 编码)
        entries.add(
            NativeFormEntry(
                NativeUrlEntryEncoding.encodeFormComponent(name),
                NativeUrlEntryEncoding.encodeFormComponent(value),
            )
        )
        return this
    }

    actual fun addEncoded(name: String, value: String): KmpFormBodyBuilder {
        // OkHttp addEncoded: `%` 原样保留 (strict=false 不校验三元组), `+` 保持,
        // 其余 FORM_ENCODE_SET 字符仍重编码; 与 jvmAndAndroidMain (真实 OkHttp) 行为一致
        entries.add(
            NativeFormEntry(
                NativeUrlEntryEncoding.encodeFormEncodedComponent(name),
                NativeUrlEntryEncoding.encodeFormEncodedComponent(value),
            )
        )
        return this
    }

    /**
     * 构造 form-urlencoded body (内部用)。
     *
     * 与 OkHttp FormBody 一致: key=value 用 & 分隔, 条目均为入口已编码形态, 直接拼接。
     */
    internal fun buildFormBody(): KmpRequestBody {
        val sb = StringBuilder()
        entries.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append('&')
            sb.append(entry.encodedName).append('=').append(entry.encodedValue)
        }
        return NativeKmpRequestBody(
            sb.toString().encodeToByteArray(),
            NativeKmpMediaType("application/x-www-form-urlencoded")
        )
    }
}

actual fun KmpFormBodyBuilder.buildKmpRequestBody(): KmpRequestBody = this.buildFormBody()

/**
 * nativeMain 端 [KmpHttpUrl] 实现: 持有语法合法的 http(s) URI 字符串。
 *
 * 构造即做 RFC 3986 逐段合法化 ([canonicalizeUri]) 并校验 scheme ([requireHttpScheme]),
 * 非 http/https 直接抛 —— 「urlStr 恒为合法 http(s) URI」是本类型的不变式,
 * 消费方 (Ktor 请求构造 / [KmpRequest.urlStr] / 重定向回填) 不需要再校验或转义。
 * 除此之外不做 OkHttp `toHttpUrl()` 级别的语义规范化 (默认端口移除/路径合并等)。
 */
actual class KmpHttpUrl {
    internal var urlStr: String? = null
        private set

    constructor()

    internal constructor(urlStr: String) {
        // 对齐 okhttp: 非 http/https 直接抛(消息同 HttpUrl.parse), 由上层 catch 后回退 localhost
        this.urlStr = urlStr.canonicalizeUri().requireHttpScheme()
    }

    actual fun newBuilder(): KmpHttpUrlBuilder {
        return KmpHttpUrlBuilder(urlStr ?: "http://localhost/")
    }

    override fun toString(): String = urlStr ?: ""
}

actual class KmpHttpUrlBuilder {
    private val baseUrl: String
    private var encodedFragment: String? = null

    /**
     * OkHttp encodedQueryNamesAndValues 等价: null = 无 query (encodedQuery(null) 清除)。
     * 条目均为**入口已编码**形态 (OkHttp add/parse 时 canonicalize, build/toString 只拼接),
     * 值内原始 `=` 等按入口 encodeSet 语义原样保留。
     */
    private var queryEntries: MutableList<NativeQueryEntry>? = null

    constructor(urlStr: String = "http://localhost/") {
        // OkHttp 解析顺序: query 结束于 '#', fragment 在 query 之后独立保存
        val hashPos = urlStr.indexOf('#')
        val beforeFragment = if (hashPos >= 0) urlStr.substring(0, hashPos) else urlStr
        if (hashPos >= 0) encodedFragment = urlStr.substring(hashPos + 1)
        baseUrl = beforeFragment.substringBefore('?')
        if ('?' in beforeFragment) {
            // OkHttp parse: 整段 query 按 QUERY_ENCODE_SET 合法化 (alreadyEncoded=true, 保留 %/`+`,
            // 值内 `=` 不动) 后拆名值; build 直接回拼, parse→toString 往返不变
            appendParsedQuery(beforeFragment.substringAfter('?'))
        }
    }

    actual fun encodedQuery(encodedQuery: String?): KmpHttpUrlBuilder {
        // OkHttp 语义: null 清除整段 query (build 不再拼 '?'); 非 null 整段替换, 后续 add 继续追加
        queryEntries = null
        if (encodedQuery != null) appendParsedQuery(encodedQuery)
        return this
    }

    actual fun addQueryParameter(name: String, value: String?): KmpHttpUrlBuilder {
        // OkHttp addQueryParameter: 未编码入参 (QUERY_COMPONENT_ENCODE_SET, `%`→%25, `+`→%2B, 空格→%20)
        if (queryEntries == null) queryEntries = mutableListOf()
        queryEntries!!.add(
            NativeQueryEntry(
                NativeUrlEntryEncoding.encodeQueryComponent(name),
                value?.let { NativeUrlEntryEncoding.encodeQueryComponent(it) },
            )
        )
        return this
    }

    actual fun addEncodedQueryParameter(encodedName: String, encodedValue: String?): KmpHttpUrlBuilder {
        // OkHttp addEncodedQueryParameter: 已编码入参 (QUERY_COMPONENT_REENCODE_SET,
        // `%`/`+` 原样保留, 仅 ` "'<>#&=` 重编码), strict=false 不校验三元组
        if (queryEntries == null) queryEntries = mutableListOf()
        queryEntries!!.add(
            NativeQueryEntry(
                NativeUrlEntryEncoding.encodeQueryEncodedComponent(encodedName),
                encodedValue?.let { NativeUrlEntryEncoding.encodeQueryEncodedComponent(it) },
            )
        )
        return this
    }

    actual fun build(): KmpHttpUrl {
        val sb = StringBuilder(baseUrl)
        queryEntries?.let { entries ->
            // OkHttp Builder.toString: 列表非 null 即拼 '?', 条目为入口已编码形态, 直接拼接
            sb.append('?').append(NativeUrlEntryEncoding.joinQuery(entries))
        }
        encodedFragment?.let { sb.append('#').append(it) }
        return KmpHttpUrl(sb.toString())
    }

    private fun appendParsedQuery(query: String) {
        val entries = queryEntries ?: mutableListOf<NativeQueryEntry>().also { queryEntries = it }
        NativeUrlEntryEncoding.splitQuery(NativeUrlEntryEncoding.encodeQuerySegment(query))
            .mapTo(entries) { (n, v) -> NativeQueryEntry(n, v) }
    }
}

actual open class KmpMediaType {
    internal var value: String = ""
        private set

    constructor()

    internal constructor(value: String) {
        this.value = value
    }

    override fun toString(): String = value
}

actual abstract class KmpRequestBody

/**
 * nativeMain 端 [KmpRequestBody] 真实实现 (内部用): 持有字节数据 + MediaType。
 *
 * 与 jvmAndAndroidMain 经 typealias 等价 okhttp3.RequestBody 不同,
 * nativeMain 用真实 class 继承 [KmpRequestBody], 在 [NativeKmpCall] 中转为 Ktor [ByteArrayContent]。
 */
internal class NativeKmpRequestBody(
    internal val bytes: ByteArray,
    internal val contentType: KmpMediaType?
) : KmpRequestBody()

actual class KmpHeaders {
    private var map: Map<String, List<String>> = emptyMap()

    constructor()

    constructor(map: Map<String, List<String>>) {
        this.map = map
    }

    actual fun toMultimap(): Map<String, List<String>> = map
}

actual enum class KmpProtocol {
    HTTP_1_0, HTTP_1_1, SPDY_3, HTTP_2, H2_PRIOR_KNOWLEDGE, QUIC
}
// endregion

// region 扩展函数 actual 实现
actual fun String.toKmpHttpUrl(): KmpHttpUrl = KmpHttpUrl(this)

actual fun String.toKmpMediaType(): KmpMediaType = NativeKmpMediaType(this)

actual fun String.toKmpRequestBody(contentType: KmpMediaType?): KmpRequestBody =
    NativeKmpRequestBody(this.encodeToByteArray(), contentType)

actual fun ByteArray.toKmpRequestBody(contentType: KmpMediaType?): KmpRequestBody =
    NativeKmpRequestBody(this, contentType)

actual fun <T : Any> KmpRequestBuilder.tagKmp(tagClass: KClass<T>, tag: T?): KmpRequestBuilder {
    // OkHttp tag 用于拦截器中按类型取请求关联对象; nativeMain 端不用 Interceptor, 这里 no-op
    return this
}

actual fun Any?.asKmpResponseBody(contentType: KmpMediaType?, length: Long): KmpResponseBody {
    // commonMain 中 DecompressInterceptor 用此扩展包装 BufferedSource 为 ResponseBody;
    // nativeMain 端 DecompressPlatform.native.kt 是 stub (decompressBody 返回 null), 此函数实际不执行
    // 兜底返回空 body (与 stub 行为对齐, 不抛异常避免 DecompressInterceptor 编译失败)
    val bytes = (this as? ByteArray) ?: ByteArray(0)
    return NativeKmpResponseBody(bytes, contentType?.toString())
}
// endregion

// region 内部辅助函数 / 类
/**
 * [KmpMediaType] 真实构造类 (内部用)。
 */
internal class NativeKmpMediaType(value: String) : KmpMediaType(value)

/**
 * 把 [KmpRequest] 转换为 Ktor [HttpRequestBuilder]。
 *
 * - URL/method 直接传入
 * - headers 逐个加 (与 OkHttp Request.Builder.addHeader 行为一致)
 * - body 转为 [ByteArrayContent]
 */
private fun KmpRequest.toKtorHttpRequestBuilder(): HttpRequestBuilder {
    return HttpRequestBuilder().apply {
        url(this@toKtorHttpRequestBuilder.urlStr)
        method = when (this@toKtorHttpRequestBuilder.method) {
            "GET" -> HttpMethod.Get
            "POST" -> HttpMethod.Post
            "PUT" -> HttpMethod.Put
            "DELETE" -> HttpMethod.Delete
            "HEAD" -> HttpMethod.Head
            "PATCH" -> HttpMethod.Patch
            "OPTIONS" -> HttpMethod.Options
            else -> HttpMethod(this@toKtorHttpRequestBuilder.method)
        }
        this@toKtorHttpRequestBuilder.headers.forEach { (name, value) ->
            header(name, value)
        }
        this@toKtorHttpRequestBuilder.body?.let { rb ->
            val nativeRb = rb as? NativeKmpRequestBody ?: return@let
            val ctStr = nativeRb.contentType?.toString()
            if (ctStr != null) {
                contentType(ContentType.parse(ctStr))
            }
            setBody(ByteArrayContent(nativeRb.bytes))
        }
    }
}

/**
 * 应用层拦截器等价逻辑 (对照 Android HttpHelper.createOkHttpClient 的 app 拦截器):
 * - UA 注入: 无 UA 头时填 UserAgentProviders.get(); UA 值为 "null" 时移除 (Android 同款);
 * - Keep-Alive / Connection / Cache-Control 固定头 (Android 拦截器逐请求添加);
 * - Accept-Encoding: 无显式 Accept-Encoding 且无 Range 时加 "gzip, deflate"
 *   (对齐 Android DecompressInterceptor 的 transparentDecompress 条件; 响应侧 [decompressResponseBody] 解压);
 * - "CookieJar" 标记头移除 (Android 拦截器在启用 cookieJar 时移除, 标记绝不上行给服务器);
 * - cookieJar 启用时经 [CookieJarBridgeHolder.loadRequest] 注入 Cookie 头 (Android 拦截器同款)。
 */
private fun KmpRequest.prepareForSend(): KmpRequest {
    val builder = newBuilder()
    val ua = header(AppConst.UA_NAME)
    if (ua == null) {
        builder.addHeader(AppConst.UA_NAME, UserAgentProviders.get())
    } else if (ua == "null") {
        builder.removeHeader(AppConst.UA_NAME)
    }
    builder.addHeader("Keep-Alive", "300")
    builder.addHeader("Connection", "Keep-Alive")
    builder.addHeader("Cache-Control", "no-cache")
    if (header("Accept-Encoding") == null && header("Range") == null) {
        builder.addHeader("Accept-Encoding", "gzip, deflate")
    }

    if (header(cookieJarHeader) != null) {
        builder.removeHeader(cookieJarHeader)
        return CookieJarBridgeHolder.get()?.loadRequest(builder.build()) ?: builder.build()
    }
    return builder.build()
}

/**
 * 透明 gzip/deflate 解压 (对齐 Android DecompressInterceptor: 仅 "gzip"/"deflate")。
 *
 * okio 3.x 的 GzipSource / InflaterSource 在 Kotlin/Native 可用 (纯 Kotlin 实现);
 * deflate 用 nowrap=true (raw deflate, 与 Android java.util.zip.Inflater(true) 一致)。
 * 解压失败回退原字节 (与 OkHttp 解压失败抛异常不同, 尽力而为)。
 */
private fun decompressResponseBody(bytes: ByteArray, contentEncoding: String?): ByteArray {
    return when (contentEncoding?.lowercase()) {
        "gzip", "x-gzip" -> runCatching {
            GzipSource(Buffer().write(bytes)).buffer().use { it.readByteArray() }
        }.getOrDefault(bytes)

        "deflate" -> runCatching {
            InflaterSource(Buffer().write(bytes), Inflater(true)).buffer()
                .use { it.readByteArray() }
        }.getOrDefault(bytes)

        else -> bytes
    }
}

/** 默认超时 (对齐 Android HttpHelper: connect/read/write/call 均 15s) */
private const val DEFAULT_TIMEOUT_MS = 15_000L
// endregion
