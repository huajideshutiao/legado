package io.legado.app.lib.webdav

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.parser.Parser
import io.legado.app.constant.AppLog
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.copyToFileAtomically
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.help.coroutine.printStackTraceOnDebug
import io.legado.app.help.http.OkHttpClientProviders
import io.legado.app.help.http.newCallConsume
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.text
import io.legado.app.model.analyzeRule.AnalyzeUrlCore
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.findNS
import io.legado.app.utils.findNSPrefix
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import org.intellij.lang.annotations.Language
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.MalformedURLException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * WebDav 客户端 jvmAndAndroidMain actual 实现。
 *
 * 详见 commonMain/kotlin/io/legado/app/lib/webdav/WebDav.kt expect 注释。
 *
 * - 原逻辑零变化: OkHttp + WebDavApi (PROPFIND/MKCOL/PUT/DELETE/GET)
 * - `DEFAULT_CONTENT_TYPE` 提升为 commonMain top-level `const val`, actual 直接引用
 * - `upload(file: File, ...)` 重载不在 expect 中 (File 非 KMP 类型), 作为 actual 额外成员保留
 * - 各 actual 方法移除默认参数值 (KMP 规则: 默认值只在 expect 中声明)
 */
@Suppress("unused", "MemberVisibilityCanBePrivate")
actual open class WebDav actual constructor(
    actual val path: String,
    actual val authorization: Authorization,
    private val authProvider: WebDavAuthProvider?
) {
    actual companion object {

        actual fun fromPath(path: String): WebDav {
            val id = AnalyzeUrlCore(path).serverID ?: throw WebDavException("没有serverID")
            val authorization = Authorization(id)
            // 自定义服务器的凭据也可能被改: 实际发送一律按本次查到的同一条 Server 记录覆盖
            return WebDav(path, authorization, serverAuthProvider(id))
        }

        // WebDAV getlastmodified 是 RFC 1123 格式 ("Tue, 15 Nov 1994 12:45:26 GMT")。
        // SimpleDateFormat 非线程安全, 每次解析新建实例。
        // lenient=false: 严格校验日期字段, 避免 "32 Nov"/"99:99:99" 被静默换算成其他时间。
        private const val RFC_1123_PATTERN = "EEE, dd MMM yyyy HH:mm:ss zzz"

        // 指定返回哪些属性
        @Language("xml")
        private const val DIR =
            """<?xml version="1.0"?>
            <a:propfind xmlns:a="DAV:">
                <a:prop>
                    <a:displayname/>
                    <a:resourcetype/>
                    <a:getcontentlength/>
                    <a:creationdate/>
                    <a:getlastmodified/>
                    %s
                </a:prop>
            </a:propfind>"""

        @Language("xml")
        private const val EXISTS =
            """<?xml version="1.0"?>
            <propfind xmlns="DAV:">
               <prop>
                  <resourcetype />
               </prop>
            </propfind>"""

        /** 区间读取的分块大小 (64KB): 复用一块缓冲区, 内存占用与文件体积无关 */
        private const val RANGE_READ_BUFFER_SIZE = 64 * 1024
    }


    @Suppress("DEPRECATION")
    private val url: URL = URL(CustomUrl(path).getUrl())
    actual val httpUrl: String? by lazy {
        val raw = url.toString()
            .replace("davs://", "https://")
            .replace("dav://", "http://")
        return@lazy kotlin.runCatching {
            raw.toHttpUrl().toString()
        }.getOrNull()
    }
    val webDavClient by lazy {
        // 应用层只打标记: 带标记的请求在 Cronet 拦截器入口原样放行, 重定向由 OkHttp 自己逐跳处理
        // (类型化重载: key 用 WebDavRequestTag::class.java, 与 Cronet 拦截器的查询同键)
        val tagInterceptor = Interceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .tag(WebDavRequestTag::class.java, WebDavRequestTag)
                    .build()
            )
        }
        // 凭据只在真实发送前处理 (含重定向各跳): 先删掉可能从上一跳继承下来的认证头,
        // 再按实际 URL 判范围并写唯一新头; 取不到就不发。
        val authInterceptor = Interceptor { chain ->
            var request = chain.request().newBuilder().removeHeader(authorization.name).build()
            val provider = authProvider
            if (provider != null) {
                val current = runBlockingInScope(EmptyCoroutineContext) {
                    provider.authorizationFor(request.url.toString())
                } ?: throw IOException("WebDav 请求不在当前配置范围内: ${request.url}")
                request = request
                    .newBuilder()
                    .header(current.name, current.data)
                    .build()
            } else if (request.url.host.equals(host, true)) {
                request = request
                    .newBuilder()
                    .header(authorization.name, authorization.data)
                    .build()
            }
            chain.proceed(request)
        }
        OkHttpClientProviders.get().okHttpClient.newBuilder().run {
            callTimeout(0, TimeUnit.SECONDS)
            interceptors().add(0, tagInterceptor)
            addNetworkInterceptor(authInterceptor)
            build()
        }
    }
    private val host: String?
        get() = url.host?.let {
            if (it.startsWith("[")) {
                it.substring(1, it.lastIndex)
            } else {
                it
            }
        }

    /**
     * 获取当前url文件信息
     */
    @Throws(WebDavException::class, CancellationException::class)
    actual suspend fun getWebDavFile(): WebDavFile? {
        return propFindResponse(depth = 0)?.let {
            parseBody(it).firstOrNull()
        }
    }

    /**
     * 列出当前路径下的文件
     * @return 文件列表
     */
    @Throws(WebDavException::class, CancellationException::class)
    actual suspend fun listFiles(): List<WebDavFile> {
        propFindResponse()?.let { body ->
            val normalizedPath = httpUrl?.removeSuffix("/")
            return parseBody(body).filter {
                it.httpUrl?.removeSuffix("/") != normalizedPath
            }
        }
        return emptyList()
    }

    /**
     * @param propsList 指定列出文件的哪些属性
     */
    @Throws(WebDavException::class)
    private suspend fun propFindResponse(
        propsList: List<String> = emptyList(),
        depth: Int = 1
    ): String? {
        val requestProps = StringBuilder()
        for (p in propsList) {
            requestProps.append("<a:").append(p).append("/>\n")
        }
        val requestPropsStr: String = if (requestProps.toString().isEmpty()) {
            DIR.replace("%s", "")
        } else {
            String.format(DIR, requestProps.toString() + "\n")
        }
        val url = httpUrl ?: return null
        return webDavClient.newCallConsume(0, {
            url(url)
            addHeader("Depth", depth.toString())
            // 添加RequestBody对象，可以只返回的属性。如果设为null，则会返回全部属性
            // 注意：尽量手动指定需要返回的属性。若返回全部属性，可能后由于Prop.java里没有该属性名，而崩溃。
            val requestBody = requestPropsStr.toRequestBody("text/plain".toMediaType())
            method("PROPFIND", requestBody)
        }) { response ->
            response.use {
                checkResult(it)
                it.body.text()
            }
        }
    }

    /**
     * 解析webDav返回的xml
     */
    private fun parseBody(s: String): List<WebDavFile> {
        val list = ArrayList<WebDavFile>()
        val document = kotlin.runCatching {
            Ksoup.parse(s, parser = Parser.xmlParser())
        }.getOrElse {
            Ksoup.parse(s)
        }
        val ns = document.findNSPrefix("DAV:")
        val elements = document.findNS("response", ns)
        val urlStr = httpUrl ?: return list
        val baseUrl = NetworkUtils.getBaseUrl(urlStr)
        for (element in elements) {
            //依然是优化支持 caddy 自建的 WebDav ，其目录后缀都为“/”, 所以删除“/”的判定，不然无法获取该目录项
            val href = element.findNS("href", ns)[0].text()
            val hrefDecode = UrlPathDecoder.decode(href, Charsets.UTF_8)
            val fileName = hrefDecode.removeSuffix("/").substringAfterLast("/")
            val webDavFile: WebDav
            try {
                val urlName = hrefDecode.ifEmpty {
                    url.file.replace("/", "")
                }
                val displayName = element
                    .findNS("displayname", ns)
                    .firstOrNull()?.text()?.takeIf { it.isNotEmpty() }
                    ?.let { UrlPathDecoder.decode(it, Charsets.UTF_8) } ?: fileName
                val contentType = element
                    .findNS("getcontenttype", ns)
                    .firstOrNull()?.text().orEmpty()
                val resourceType = element
                    .findNS("resourcetype", ns)
                    .firstOrNull()?.html()?.trim().orEmpty()
                val size = kotlin.runCatching {
                    element.findNS("getcontentlength", ns)
                        .firstOrNull()?.text()?.toLong() ?: 0
                }.getOrDefault(0)
                val lastModify: Long = kotlin.runCatching {
                    element.findNS("getlastmodified", ns)
                        .firstOrNull()?.text()?.let {
                            SimpleDateFormat(RFC_1123_PATTERN, Locale.US)
                                .apply {
                                    timeZone = TimeZone.getTimeZone("GMT")
                                    isLenient = false
                                }
                                .parse(it)?.time
                        }
                }.getOrNull() ?: 0
                var fullURL = NetworkUtils.getAbsoluteURL(baseUrl, hrefDecode)
                if (WebDavFile.isDir(contentType, resourceType) && !fullURL.endsWith("/")) {
                    fullURL += "/"
                }
                webDavFile = WebDavFile(
                    fullURL,
                    authorization,
                    displayName = displayName,
                    urlName = urlName,
                    size = size,
                    contentType = contentType,
                    resourceType = resourceType,
                    lastModify = lastModify,
                    // 条目继承 WebDav 的请求方法: provider 必须一起带上, 否则用条目下载/上传会退回固定凭据
                    authProvider = authProvider
                )
                list.add(webDavFile)
            } catch (e: MalformedURLException) {
                e.printStackTraceOnDebug()
            }
        }
        return list
    }

    /**
     * 文件是否存在
     */
    actual suspend fun exists(): Boolean {
        val url = httpUrl ?: return false
        return kotlin.runCatching {
            return webDavClient.newCallResponse {
                url(url)
                addHeader("Depth", "0")
                val requestBody = EXISTS.toRequestBody("application/xml".toMediaType())
                method("PROPFIND", requestBody)
            }.use { it.isSuccessful }
        }.onFailure {
            currentCoroutineContext().ensureActive()
        }.getOrDefault(false)
    }

    /**
     * 检查用户名密码是否有效
     */
    actual suspend fun check(): Boolean {
        return kotlin.runCatching {
            webDavClient.newCallResponse {
                url(url)
                addHeader("Depth", "0")
                val requestBody = EXISTS.toRequestBody("application/xml".toMediaType())
                method("PROPFIND", requestBody)
            }.use { it.code != 401 }
        }.onFailure {
            currentCoroutineContext().ensureActive()
        }.getOrDefault(true)
    }

    /**
     * 根据自己的URL，在远程处创建对应的文件夹
     * @return 是否创建成功
     */
    actual suspend fun makeAsDir(): Boolean {
        val url = httpUrl ?: return false
        //防止报错
        return kotlin.runCatching {
            if (!exists()) {
                webDavClient.newCallResponse {
                    url(url)
                    method("MKCOL", null)
                }.use {
                    checkResult(it)
                }
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav创建目录失败\n${it.localizedMessage}", it)
        }.isSuccess
    }

    /**
     * 下载到本地
     *
     * 落盘走共享整份写入契约 (见
     * [io.legado.app.help.copyToFileAtomically]): 边下边写目标同目录的唯一临时件,
     * 整份写完才原子改名就位 —— 写入期间目标名上要么不存在、要么是完整内容, 按目标路径
     * 直读的一方 (存在性判断、路径直读) 不会拿到半截下载; 传输失败或取消时目标保持原有
     * 完整内容 (或不存在), 临时件由契约清掉。父目录不存在时由契约建立。
     *
     * @param savedPath       本地的完整路径，包括最后的文件名
     * @param replaceExisting 是否替换本地的同名文件
     */
    @Throws(WebDavException::class, CancellationException::class)
    actual suspend fun downloadTo(savedPath: String, replaceExisting: Boolean) {
        val file = File(savedPath)
        if (file.exists() && !replaceExisting) {
            return
        }
        // 本请求 Job 是父门: 下载原语内部准备循环每块前与最终替换前都核它
        downloadInputStream().use { byteStream ->
            copyToFileAtomically(savedPath, byteStream, currentCoroutineContext()[Job])
        }
    }

    /**
     * 下载文件,返回ByteArray
     */
    @Throws(WebDavException::class, CancellationException::class)
    actual suspend fun download(): ByteArray = getResponse { it.readBytesChecked() }

    internal actual suspend fun downloadIfExists(): ByteArray? = getResponse {
        if (it.code == 404) null else it.readBytesChecked()
    }

    private suspend fun <T> getResponse(consume: (Response) -> T): T {
        val url = httpUrl ?: throw WebDavException("WebDav下载出错\nurl为空")
        return webDavClient.newCallConsume(0, { url(url) }) { it.use(consume) }
    }

    private fun Response.readBytesChecked(): ByteArray {
        checkResult(this)
        return body.byteStream().readBytes()
    }

    /**
     * 上传文件
     */
    @Throws(WebDavException::class, CancellationException::class)
    actual suspend fun upload(localPath: String, contentType: String) {
        upload(File(localPath), contentType)
    }

    /**
     * 上传文件 (jvmAndAndroid 额外重载, 不在 commonMain expect 中: File 非 KMP 类型)
     */
    @Throws(WebDavException::class)
    suspend fun upload(file: File, contentType: String = DEFAULT_CONTENT_TYPE) {
        kotlin.runCatching {
            withContext(IO) {
                if (!file.exists()) throw WebDavException("文件不存在")
                // 务必注意RequestBody不要嵌套，不然上传时内容可能会被追加多余的文件信息
                val fileBody = file.asRequestBody(contentType.toMediaType())
                val url = httpUrl ?: throw WebDavException("url不能为空")
                webDavClient.newCallResponse {
                    url(url)
                    put(fileBody)
                }.use {
                    checkResult(it)
                }
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav上传失败\n${it.localizedMessage}", it)
            throw WebDavException("WebDav上传失败\n${it.localizedMessage}")
        }
    }

    @Throws(WebDavException::class, CancellationException::class)
    actual suspend fun upload(byteArray: ByteArray, contentType: String) {
        // 务必注意RequestBody不要嵌套，不然上传时内容可能会被追加多余的文件信息
        kotlin.runCatching {
            withContext(IO) {
                val fileBody = byteArray.toRequestBody(contentType.toMediaType())
                val url = httpUrl ?: throw NoStackTraceException("url不能为空")
                webDavClient.newCallResponse {
                    url(url)
                    put(fileBody)
                }.use {
                    checkResult(it)
                }
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav上传失败\n${it.localizedMessage}", it)
            throw WebDavException("WebDav上传失败\n${it.localizedMessage}")
        }
    }

    @Throws(WebDavException::class, CancellationException::class)
    actual suspend fun downloadInputStream(): InputStream {
        val url = httpUrl ?: throw WebDavException("WebDav下载出错\nurl为空")
        val byteStream = webDavClient.newCallResponse {
            url(url)
        }.apply {
            checkResult(this)
        }.body.byteStream()
        return byteStream
    }

    /**
     * 移除文件/文件夹
     */
    actual suspend fun delete(): Boolean {
        val url = httpUrl ?: return false
        //防止报错
        return kotlin.runCatching {
            webDavClient.newCallResponse {
                url(url)
                method("DELETE", null)
            }.use {
                checkResult(it)
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav删除失败\n${it.localizedMessage}", it)
        }.isSuccess
    }

    /**
     * 检测返回结果是否正确
     */
    private fun checkResult(response: Response) {
        if (!response.isSuccessful) {
            val body = response.body.string()
            if (response.code == 401) {
                val headers = response.headers("WWW-Authenticate")
                val supportBasicAuth = headers.any {
                    it.startsWith("Basic", ignoreCase = true)
                }
                if (headers.isNotEmpty() && !supportBasicAuth) {
                    AppLog.put("服务器不支持BasicAuth认证")
                }
            }

            if (response.message.isNotBlank() || body.isBlank()) {
                throw WebDavException("${url}\n${response.code}:${response.message}")
            }
            val document = Ksoup.parse(body)
            val exception = document.getElementsByTag("s:exception").firstOrNull()?.text()
            val message = document.getElementsByTag("s:message").firstOrNull()?.text()
            if (exception == "ObjectNotFound") {
                throw ObjectNotFoundException(
                    message ?: "$path doesn't exist. code:${response.code}"
                )
            }
            throw WebDavException(message ?: "未知错误 code:${response.code}")
        }
    }

    @Throws(IOException::class)
    actual fun readRange(
        offset: Long,
        length: Int,
        fileSize: Long,
        onBytes: ((Long, Long, BufferedSource) -> Unit)?
    ): ByteArray {
        if (length <= 0) return ByteArray(0)
        if (fileSize in 1..offset) return ByteArray(0)

        val end = if (fileSize > 0) {
            minOf(fileSize - 1, offset + length - 1)
        } else {
            offset + length - 1
        }
        val range = "bytes=$offset-$end"

        val url = httpUrl ?: throw IOException("Invalid WebDAV URL")
        val request = Request.Builder()
            .url(url)
            .header("Range", range)
            .build()

        webDavClient.newCall(request).execute().use { response ->
            if (response.code == 200) {
                throw IOException("Server does not support Range requests")
            }
            if (!response.isSuccessful) {
                throw IOException("HTTP request failed: ${response.code}")
            }
            val body = response.body
            if (onBytes == null) return body.bytes()
            val total = body.contentLength()
            val out = Buffer()
            val buffer = ByteArray(RANGE_READ_BUFFER_SIZE)
            var read = 0L
            body.source().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    read += n
                    // 窥视源指向本次响应已读字节 (不消费), 调用方据此解析自身头部
                    onBytes(read, total, out.peek())
                }
            }
            return out.readByteArray()
        }
    }

}
