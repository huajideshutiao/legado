package io.legado.desktop.help.tvbox

import android.content.Context
import com.github.catvod.crawler.Spider
import com.github.catvod.crawler.SpiderDebug
import com.github.catvod.runtime.NodeRuntimeApi
import com.github.catvod.utils.Task
import com.google.gson.JsonObject
import io.legado.app.constant.AppLog
import io.legado.app.help.compat.CatVodPlaybackJson
import io.legado.app.help.compat.CompatModule
import io.legado.app.help.compat.CompatPacks
import io.legado.app.help.tvbox.TvBoxNodeConfig
import io.legado.app.help.tvbox.TvBoxSite
import io.legado.app.help.tvbox.TvBoxPlatforms
import io.legado.app.help.tvbox.isNodeBundleConfig
import io.legado.desktop.help.webview.DesktopWebViewEngines
import io.legado.desktop.help.webview.WebViewWindowRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * 桌面 Node.js TVBox 运行时。配置导入事务使用兼容包中的 FongMi NodeBundle/Bridge/Spider；
 * 系统 node 由 NodeClient 通过 ProcessBuilder 启停，不注册为 Android native library。
 *
 * 应由 DesktopTvBoxHostPlatform 转发 TVBox 平台回调到这里；仅 Node 模块由本对象处理。
 */
object DesktopNodeRuntime : NodeRuntimeApi.Callback {

    private const val SUCCESS = "{\"success\":true,\"code\":0}"
    private const val FAILURE = "{\"success\":false,\"code\":-1}"

    private data class CachedSpider(val api: String, val ext: String, val spider: Spider)
    private data class PlayInfo(val flag: String = "", val id: String = "")

    private val lock = Any()
    private val spiders = ConcurrentHashMap<String, CachedSpider>()
    @Volatile private var runtimeClient: NodeRuntimeApi.Client? = null
    @Volatile private var playInfo = PlayInfo()

    /** 与上游 NodeRuntime.isConfig 保持一致：只识别 index.js.md5 bundle source。 */
    fun isNodeConfig(source: String): Boolean = isNodeBundleConfig(source)

    /** 仅由 Node bundle 导入事务调用；site.api=node:route 不会触发配置下载或启动。 */
    suspend fun loadNodeConfig(source: String): TvBoxNodeConfig {
        if (!isNodeConfig(source) || source.toHttpUrlOrNull() == null) {
            throw IOException("Node config requires a remote HTTP(S) index.js.md5 source")
        }
        clearRuntimeSpiders()
        playInfo = PlayInfo()
        val client = client()
        return suspendCancellableCoroutine { continuation ->
            val task = Task.submit {
                try {
                    val loaded = client.loadConfig(source)
                    continuation.resume(TvBoxNodeConfig(loaded.json(), loaded.session())) { cause, value, _ ->
                        try {
                            client.fail(NodeRuntimeApi.LoadedConfig(value.json, value.session))
                        } catch (error: Throwable) {
                            if (error !== cause) cause.addSuppressed(error)
                        }
                    }
                } catch (error: Throwable) {
                    continuation.resumeWith(Result.failure(error))
                }
            }
            continuation.invokeOnCancellation { cause ->
                try {
                    client.cancelLoad()
                } catch (error: Throwable) {
                    if (cause != null && cause !== error) cause.addSuppressed(error)
                    else SpiderDebug.log(error)
                } finally {
                    task.cancel(true)
                }
            }
        }
    }

    /** 必须在 TVBox 配置成功持久化后调用，确认签名 key 与 pending bundle。 */
    suspend fun acceptNodeConfig(config: TvBoxNodeConfig) = withContext(Dispatchers.IO) {
        checkNotNull(runtimeClient) { "No Node config load is pending" }
            .accept(NodeRuntimeApi.LoadedConfig(config.json, config.session))
    }

    /** 导入解析/落盘失败时回滚对应 session 的运行时状态。 */
    fun failNodeConfig(config: TvBoxNodeConfig) {
        val current = runtimeClient ?: return
        if (current.fail(NodeRuntimeApi.LoadedConfig(config.json, config.session))) {
            playInfo = PlayInfo()
            clearRuntimeSpiders()
        }
    }

    /** 返回已经启动的 Node 服务所对应的 Spider；此处不从 site.api 反推 bundle source。 */
    fun newSpider(site: TvBoxSite): Spider = synchronized(lock) {
        CompatPacks.require(CompatModule.NODEJS)
        val cached = spiders[site.key]
        if (cached != null && cached.api == site.api && cached.ext == site.ext) return@synchronized cached.spider
        val spider = client().spider(site.api)
        try {
            spider.siteKey = site.key
            spider.init(TvBoxPlatforms.get().appContext, site.ext)
        } catch (failure: Throwable) {
            try {
                spider.destroy()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
        spiders.put(site.key, CachedSpider(site.api, site.ext, spider))?.spider?.destroy()
        spider
    }

    fun spiderBySiteKey(siteKey: String): Spider? = spiders[siteKey]?.spider

    fun clearRuntimeSpiders() {
        val current = synchronized(lock) {
            spiders.values.map { it.spider }.also { spiders.clear() }
        }
        var failure: Throwable? = null
        current.forEach { spider ->
            try {
                spider.destroy()
            } catch (error: Throwable) {
                if (failure == null) failure = error
                else if (failure !== error) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    fun clearNodeRuntime() {
        val current = runtimeClient ?: synchronized(lock) { runtimeClient }
        var failure: Throwable? = null
        try {
            current?.clear()
        } catch (error: Throwable) {
            failure = error
        }
        playInfo = PlayInfo()
        try {
            clearRuntimeSpiders()
        } catch (error: Throwable) {
            if (failure == null) failure = error
            else if (failure !== error) failure.addSuppressed(error)
        }
        failure?.let { throw it }
    }

    override fun onPlayInfo(flag: String?, id: String?) {
        playInfo = PlayInfo(flag.orEmpty(), id.orEmpty())
    }

    override fun onMessage(action: String?, options: JsonObject?): String {
        val opt = options ?: JsonObject()
        return try {
            when (action) {
                "toast" -> {
                    val message = opt.string("message")
                    if (message.isNotEmpty()) DesktopCatVodRuntimeHost.toast(message)
                    SUCCESS
                }
                "getPlayInfo" -> playInfoJson()
                "danmuPush", "clearDanmu" -> FAILURE
                "openWeb", "openInternalWebview" -> openWeb(opt)
                "getCookie" -> getCookie(opt)
                "setCookie" -> setCookie(opt)
                "getUserAgent" -> JsonObject().apply {
                    addProperty("success", true)
                    addProperty("code", 0)
                    addProperty("ua", DesktopCatVodRuntimeHost.userAgent())
                }.toString()
                else -> FAILURE
            }
        } catch (failure: Exception) {
            AppLog.put("桌面 Node runtime callback failed", failure)
            FAILURE
        }
    }

    private fun openWeb(options: JsonObject): String {
        val url = options.string("url")
        if (url.toHttpUrlOrNull() == null) return FAILURE
        val mode = options.string("mode")
        if (mode.isNotEmpty() && mode != "browser") return FAILURE
        val cookies = options.get("cookie")
        if (cookies != null && !cookies.isJsonNull) {
            if (!cookies.isJsonArray || !cookies.asJsonArray.isEmpty) return FAILURE
        }
        val engine = DesktopWebViewEngines.get() ?: return FAILURE
        if (engine.openWindow(
                WebViewWindowRequest(
                    url = url,
                    title = url,
                    userAgent = DesktopCatVodRuntimeHost.userAgent(),
                ),
            ) == null
        ) return FAILURE
        return SUCCESS
    }

    private fun getCookie(options: JsonObject): String {
        val cookies = DesktopCatVodRuntimeHost.getCookie(options.string("url"))
        return JsonObject().apply {
            addProperty("success", true)
            addProperty("code", 0)
            addProperty("cookie", cookies)
        }.toString()
    }

    private fun setCookie(options: JsonObject): String =
        if (DesktopCatVodRuntimeHost.setCookie(options.string("url"), options.string("cookie"))) SUCCESS else FAILURE

    private fun playInfoJson(): String {
        val current = playInfo
        return CatVodPlaybackJson.get(current.flag, current.id)
    }

    private fun client(): NodeRuntimeApi.Client {
        runtimeClient?.let { return it }
        return synchronized(lock) {
            runtimeClient ?: run {
                CompatPacks.require(CompatModule.NODEJS)
                val context = TvBoxPlatforms.get().appContext
                val runtimeRoot = CompatPacks.directory(CompatModule.NODEJS)
                val bootstrap = File(runtimeRoot, "node/bridge/bootstrap.js")
                val clientClass = CompatPacks.classLoader(CompatModule.NODEJS)
                    .loadClass("com.fongmi.nodejs.NodeClient")
                (clientClass.getConstructor(Context::class.java, NodeRuntimeApi.Callback::class.java, File::class.java)
                    .newInstance(context, this, bootstrap) as NodeRuntimeApi.Client).also { runtimeClient = it }
            }
        }
    }

    private fun JsonObject.string(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
}
