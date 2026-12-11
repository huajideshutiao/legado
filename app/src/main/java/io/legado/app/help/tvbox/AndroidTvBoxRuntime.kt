// SPDX-License-Identifier: GPL-3.0-only
package io.legado.app.help.tvbox

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.os.Looper
import android.content.Context
import android.content.Intent
import com.github.catvod.Runtime
import com.github.catvod.crawler.Spider
import com.github.catvod.crawler.SpiderDebug
import com.github.catvod.runtime.NodeRuntimeApi
import com.github.catvod.runtime.PythonRuntime
import com.github.catvod.utils.Json
import com.github.catvod.utils.RuntimeModule
import com.github.catvod.utils.Task
import com.google.gson.JsonObject
import io.legado.app.data.AndroidAppDatabaseProvider
import io.legado.app.data.AppDatabaseProviders
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.UserAgentProviders
import io.legado.app.help.compat.AndroidCompatPackPlatform
import io.legado.app.help.compat.CatVodDialogs
import io.legado.app.help.compat.CatVodRuntimeHost
import io.legado.app.help.compat.CatVodRuntimeHosts
import io.legado.app.help.compat.CatVodPlaybackJson
import io.legado.app.help.compat.CompatModule
import io.legado.app.help.compat.CompatPackScripts
import io.legado.app.help.compat.CompatPacks
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.file.registerAndroidAppFilesDir
import io.legado.app.help.http.registerAndroidCookieStoreProvider
import io.legado.app.help.toast.Toasters
import io.legado.app.help.toast.registerAndroidToaster
import io.legado.app.help.ui.registerAndroidUserAgentProvider
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d 的 PyLoader/NodeRuntime Android 接线，GPL-3.0。
 * 可选 APK 只拥有具体实现；Spider、Net 和 runtime 接口由宿主定义。
 */
@SuppressLint("StaticFieldLeak")
object AndroidTvBoxRuntime {
    private const val OK = "{\"success\":true,\"code\":0}"
    private const val FAILED = "{\"success\":false,\"code\":-1}"
    private data class CachedSpider(
        val module: CompatModule,
        val api: String,
        val ext: String,
        val spider: Spider,
    )
    private val spiderLock = Any()
    private val spiders = HashMap<String, CachedSpider>()
    // Runtime 生命周期内持有的始终是 applicationContext。
    @Volatile private var context: Context? = null
    @Volatile private var pythonRuntime: PythonRuntime? = null
    @Volatile private var nodeRuntime: NodeRuntimeApi? = null
    @Volatile private var nodeClient: NodeRuntimeApi.Client? = null

    fun initialize(context: Context) {
        val app = context.applicationContext
        this.context = app
        Runtime.set(app)
        CatVodRuntimeHosts.register(AndroidCatVodRuntimeHost(app))
    }

    /** App.onCreate 的 :node 分支唯一入口；不启动配置、数据库或本地代理。 */
    fun initializeNodeProcess(application: Application) {
        registerAndroidAppFilesDir(application)
        AppDatabaseProviders.register(AndroidAppDatabaseProvider)
        registerAndroidCookieStoreProvider()
        registerAndroidToaster(application)
        registerAndroidUserAgentProvider()
        CompatPacks.register(AndroidCompatPackPlatform(application), cleanObsolete = false)
        initialize(application)
    }

    fun isActive(module: CompatModule): Boolean = CompatPacks.isActive(module)

    fun newSpider(module: CompatModule, site: TvBoxSite, @Suppress("UNUSED_PARAMETER") baseUrl: String): Spider = synchronized(spiderLock) {
        check(isActive(module)) { "TVBox ${module.title} 运行时未安装或需重启应用" }
        val previous = spiders[site.key]
        if (previous != null) {
            if (previous.module == module && previous.api == site.api && previous.ext == site.ext) {
                return@synchronized previous.spider
            }
            spiders.remove(site.key)
            destroySpider(previous.spider)
        }
        val spider = when (module) {
            CompatModule.PYTHON -> createPythonSpider(site)
            CompatModule.NODEJS -> initializeSpider(nodeClient().spider(site.api), site)
            CompatModule.QUICKJS -> throw UnsupportedOperationException("JS Spider 使用宿主 JS 装载器")
        }
        spiders[site.key] = CachedSpider(module, site.api, site.ext, spider)
        spider
    }

    fun spiderBySiteKey(siteKey: String): Spider? = synchronized(spiderLock) { spiders[siteKey]?.spider }

    fun isNodeConfig(source: String): Boolean = isNodeBundleConfig(source)

    suspend fun loadNodeConfig(source: String): TvBoxNodeConfig {
        require(isNodeConfig(source)) { "不是 Node bundle 配置" }
        clearNodeSpiders()
        AndroidNodeCallback.clear()
        val client = nodeClient()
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

    suspend fun acceptNodeConfig(config: TvBoxNodeConfig) = runInterruptible(IoDispatcher) {
        nodeClient().accept(NodeRuntimeApi.LoadedConfig(config.json, config.session))
    }

    fun failNodeConfig(config: TvBoxNodeConfig) {
        if (nodeClient?.fail(NodeRuntimeApi.LoadedConfig(config.json, config.session)) == true) AndroidNodeCallback.clear()
    }

    fun clearNodeRuntime() {
        var failure: Throwable? = null
        try {
            nodeClient?.cancelLoad()
        } catch (error: Throwable) {
            failure = error
        }
        synchronized(spiderLock) {
            try {
                clearNodeSpiders()
            } catch (error: Throwable) {
                failure = appendFailure(failure, error)
            }
            try {
                nodeClient?.clear()
            } catch (error: Throwable) {
                failure = appendFailure(failure, error)
            }
            AndroidNodeCallback.clear()
            failure?.let { throw it }
        }
    }

    fun clearSpiders() {
        var failure: Throwable? = null
        synchronized(spiderLock) {
            val active = spiders.values.toList()
            spiders.clear()
            for (cached in active) {
                try {
                    destroySpider(cached.spider)
                } catch (error: Throwable) {
                    failure = appendFailure(failure, error)
                }
            }
            failure?.let { throw it }
        }
    }

    private fun clearNodeSpiders() = synchronized(spiderLock) {
        val active = spiders.filterValues { it.module == CompatModule.NODEJS }
        active.keys.forEach { spiders.remove(it) }
        var failure: Throwable? = null
        for (cached in active.values) {
            try {
                destroySpider(cached.spider)
            } catch (error: Throwable) {
                failure = appendFailure(failure, error)
            }
        }
        failure?.let { throw it }
    }

    fun startNodeProcess(context: Context, intent: Intent) {
        initialize(context)
        nodeRuntime().startProcess(requireContext(), intent)
    }

    private fun createPythonSpider(site: TvBoxSite): Spider {
        val runtime = pythonRuntime ?: synchronized(this) {
            pythonRuntime ?: RuntimeModule.PYTHON.entry(PythonRuntime::class.java).also {
                it.initialize()
                pythonRuntime = it
            }
        }
        val host = CatVodRuntimeHosts.get()
        return initializeSpider(
            runtime.spider(site.api, site.key, CatVodRuntimeHosts.cookies(host), host::userAgent),
            site,
        )
    }

    private fun initializeSpider(spider: Spider, site: TvBoxSite): Spider {
        spider.siteKey = site.key
        try {
            spider.init(requireContext(), site.ext)
            return spider
        } catch (error: Throwable) {
            try {
                destroySpider(spider)
            } catch (closing: Throwable) {
                if (closing !== error) error.addSuppressed(closing)
            }
            throw error
        }
    }

    private fun destroySpider(spider: Spider) {
        var failure: Throwable? = null
        try {
            spider.close()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            spider.destroy()
        } catch (error: Throwable) {
            failure = appendFailure(failure, error)
        }
        failure?.let { throw it }
    }

    private fun nodeClient(): NodeRuntimeApi.Client = nodeClient ?: synchronized(this) {
        nodeClient ?: nodeRuntime().create(requireContext(), AndroidNodeCallback).also { nodeClient = it }
    }

    private fun nodeRuntime(): NodeRuntimeApi = nodeRuntime ?: synchronized(this) {
        nodeRuntime ?: RuntimeModule.NODEJS.entry(NodeRuntimeApi::class.java).also { nodeRuntime = it }
    }

    private fun requireContext(): Context = checkNotNull(context) { "Android TVBox Runtime 未初始化" }

    private fun appendFailure(previous: Throwable?, next: Throwable): Throwable {
        if (previous == null) return next
        if (previous !== next) previous.addSuppressed(next)
        return previous
    }

    private object AndroidNodeCallback : NodeRuntimeApi.Callback {
        @Volatile private var playInfo: Pair<String, String>? = null

        fun clear() {
            playInfo = null
        }

        override fun onMessage(action: String, options: JsonObject): String = try {
            val host = CatVodRuntimeHosts.get()
            when (action) {
                "toast" -> {
                    val message = Json.safeString(options, "message")
                    if (message.isNotEmpty()) host.toast(message)
                    OK
                }
                "getPlayInfo" -> playInfoJson()
                "getCookie" -> JsonObject().apply {
                    addProperty("success", true)
                    addProperty("code", 0)
                    addProperty("cookie", host.getCookie(Json.safeString(options, "url")))
                }.toString()
                "setCookie" -> if (host.setCookie(Json.safeString(options, "url"), Json.safeString(options, "cookie"))) OK else FAILED
                "getUserAgent" -> JsonObject().apply {
                    addProperty("success", true)
                    addProperty("code", 0)
                    addProperty("ua", host.userAgent())
                }.toString()
                // 弹幕和 Web UI 扩展尚无宿主实现；按原协议失败。
                else -> FAILED
            }
        } catch (error: Exception) {
            SpiderDebug.log(error)
            FAILED
        }

        private fun playInfoJson(): String {
            val current = playInfo
            return CatVodPlaybackJson.get(current?.first.orEmpty(), current?.second.orEmpty())
        }

        override fun onPlayInfo(flag: String, id: String) {
            playInfo = flag to id
        }
    }
}

/** Android CatVod UI/host integration; Dialog completion is owned by the shared Compose root. */
private class AndroidCatVodRuntimeHost(override val appContext: Context) : CatVodRuntimeHost {
    override fun activity(): Activity? = LifecycleHelp.currentActivity
    override fun isUiThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()
    override fun userAgent(): String = UserAgentProviders.get()
    override fun getCookie(url: String): String {
        val target = requireNotNull(url.toHttpUrlOrNull()) { "Invalid cookie URL" }
        return checkNotNull(io.legado.app.help.http.CookieStoreProviders.get()) { "CookieStoreProvider 未注册" }
            .getCookie(target.toString()).takeUnless { '\r' in it || '\n' in it }.orEmpty()
    }

    override fun setCookie(url: String, value: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        if (value.isEmpty() || '\r' in value || '\n' in value) return false
        checkNotNull(io.legado.app.help.http.CookieStoreProviders.get()) { "CookieStoreProvider 未注册" }
            .setCookie(target.toString(), value)
        return true
    }

    override fun toast(message: String) = Toasters.get().toast(message)

    override fun dialog(optionsJson: String, callback: Function<String, CompletableFuture<String>>?): CompletableFuture<String> =
        CatVodDialogs.show(optionsJson, callback)

    override fun evaluateJs(source: String, optionsJson: String): CompletableFuture<String> =
        CompatPackScripts.evaluate(source, optionsJson)
}
