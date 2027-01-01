package io.legado.app.model.tvbox

import com.github.catvod.Init
import com.github.catvod.crawler.Spider
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.help.compat.CompatModule
import io.legado.app.help.compat.CompatPacks
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.deleteOrphanAtomicWriteTempFiles
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.tvbox.TvBoxConfig
import io.legado.app.help.tvbox.TvBoxCmsSpider
import io.legado.app.help.tvbox.TvBoxJarLoader
import io.legado.app.help.tvbox.TvBoxJsSpiderLoader
import io.legado.app.help.tvbox.TvBoxLocalProxy
import io.legado.app.help.tvbox.TvBoxSite
import io.legado.app.help.tvbox.TvBoxPlatforms
import io.legado.app.model.webBook.PluginSourceDelegates
import io.legado.app.utils.FileUtilsBase
import io.legado.app.utils.GSON
import io.legado.app.utils.atomicWriteTempPath
import io.legado.app.utils.isAtomicWriteTempName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TVBox 宿主编排: 配置拉取/持久化/解析, spider jar 装载入口, 虚拟书源行同步。
 *
 * TVBox 取数委派经 [registerDelegate] 挂进 [PluginSourceDelegates] (与漫画/视频插件委派并列)。
 *
 * 平台差异 (目录/上下文/类加载器/引导脚本) 经 [TvBoxPlatforms] 注入:
 * Android 端 App.onCreate 注册 AndroidTvBoxHostPlatform, 桌面端 DesktopCore
 * 注册 DesktopTvBoxHostPlatform; 未注册端 init() 报错。
 *
 * 目录面统一 [AppFilesDirs]: Android=Context.filesDir, 桌面={dataRoot}/files ——
 * filesDir/tvbox/ 布局两端一致 (config.json / config_url.txt / sites.json)。
 */
object TvBoxManager {

    /** JS spider 装载器 (站点 api 含 .js; 与 JAR 装载器互斥, 各自缓存)。 */
    private val jsLoader = TvBoxJsSpiderLoader()

    /** 磁盘配置装载与写入的串行锁: setConfig/clear/setSiteAdded 与启动重载互斥。 */
    private val configLock = Mutex()

    @Volatile
    private var nodePrepared = false

    private val scope = CoroutineScope(SupervisorJob() + IoDispatcher)

    private val loadStarted = AtomicBoolean(false)

    @Volatile
    private var loadJob: Job? = null

    @Volatile
    var config: TvBoxConfig? = null
        private set

    /**
     * "未添加"站点集合的内存镜像 (磁盘真源是 filesDir/tvbox/sites.json)。
     * [sync] 与 [setSiteAdded] 都要读它, 故不每次走磁盘 I/O。
     */
    @Volatile
    private var disabledSitesCache: Set<String> = emptySet()

    @Volatile
    private var inited = false

    /**
     * 注册面 (同步): 平台上下文 + 取数委派挂载 —— 任何取数入口的前置, 必须同步完成。
     * 磁盘读与本地服务 bind 属冷启动 IO 面, 交给后台协程; [awaitLoaded] 标记装载完成。
     */
    fun init() {
        val platform = TvBoxPlatforms.get()
        Init.set(platform.appContext)
        inited = true
        registerDelegate()
        // TVBox 数据目录 (config.json / config_url.txt / sites.json) 没有别的清点方:
        // 整份写入被强杀留下的孤儿临时件在此既有初始化点上顺带回收
        deleteOrphanAtomicWriteTempFiles(tvBoxDir().path)
        if (loadStarted.compareAndSet(false, true)) {
            loadJob = scope.launch { configLock.withLock { loadPersistedConfig() } }
        }
    }

    /** 等待启动重载完成 (取数入口用它避免读到未被装载的中间态; 未调用 init 时立即返回)。 */
    suspend fun awaitLoaded() {
        loadJob?.join()
    }

    /** 重载磁盘配置 (备份恢复/云同步落盘后): 与启动装载同一条路径, 可等待。 */
    suspend fun reloadPersisted() = withContext(IoDispatcher) {
        awaitLoaded()
        configLock.withLock { loadPersistedConfig() }
    }

    private suspend fun loadPersistedConfig() {
        disabledSitesCache = readDisabledSites()
        val dir = tvBoxDir()
        val file = File(dir, "config.json")
        if (!file.isFile) return
        // 先起本地服务再解析配置: 配置里的 file:///proxy:// 协议头在解析期就要换成
        // 真实端口地址 (com.github.catvod.Proxy.getPort), 顺序颠倒会拿到 -1
        if (!TvBoxLocalProxy.start { proxyDispatch(it) }) return
        val baseUrl = File(dir, "config_url.txt").takeIf { it.isFile }?.readText()?.trim()
        runCatching {
            val parsed = TvBoxConfig.parse(file.readText(), baseUrl)
            AppDbProviders.get().runInTransactionSuspending {
                TvBoxPluginSources.sync(parsed, disabledSitesCache)
            }
            config = parsed
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("TVBox 配置重载失败", it)
        }
    }

    /**
     * 注册 TVBox 取数委派: `tvbox://` 行由 [TvBoxSourceDelegateImpl] 处理。与漫画/视频
     * 插件委派并列注册 (各实现身份互斥, 顺序无关), 重复调用幂等。
     */
    fun registerDelegate() {
        PluginSourceDelegates.register(TvBoxSourceDelegateImpl)
    }

    /** 设置配置 (json 原文), 持久化并同步虚拟书源行; [baseUrl] 用于相对路径解析。 */
    suspend fun setConfig(json: String, baseUrl: String? = null): TvBoxConfig = withContext(IoDispatcher) {
        configLock.withLock {
            startProxy()
            val parsed = TvBoxConfig.parse(json, baseUrl)
            commitConfig(json, parsed)
            TvBoxPlatforms.get().clearRuntimeSpiders()
            TvBoxPlatforms.get().clearNodeRuntime()
            nodePrepared = false
            parsed
        }
    }

    private fun startProxy() {
        check(TvBoxLocalProxy.start { proxyDispatch(it) }) {
            "TVBox 本地代理启动失败, 端口 9978-9998 均不可用, 配置无法导入"
        }
    }

    private suspend fun commitConfig(
        json: String,
        parsed: TvBoxConfig,
        accept: suspend () -> Unit = {},
    ) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val dir = tvBoxDir().apply { mkdirs() }
            val jsonFile = File(dir, "config.json")
            val urlFile = File(dir, "config_url.txt")
            val oldJson = jsonFile.takeIf { it.isFile }?.readText()
            val oldUrl = urlFile.takeIf { it.isFile }?.readText()
            try {
                AppDbProviders.get().runInTransactionSuspending {
                    writeTextAtomically(jsonFile, json)
                    writeTextAtomically(urlFile, parsed.baseUrl)
                    TvBoxPluginSources.sync(parsed, disabledSitesCache)
                    accept()
                }
                config = parsed
            } catch (error: Throwable) {
                for ((file, old) in listOf(jsonFile to oldJson, urlFile to oldUrl)) {
                    try {
                        if (old == null) deleteWithLeftovers(file) else writeTextAtomically(file, old)
                    } catch (restore: Throwable) {
                        if (restore !== error) error.addSuppressed(restore)
                    }
                }
                throw error
            }
        }
    }

    /** 从 URL 拉取配置；Node bundle 与普通 JSON 导入共用配置串行锁。 */
    suspend fun setConfigFromUrl(url: String): TvBoxConfig = withContext(IoDispatcher) {
        configLock.withLock { setConfigFromUrlLocked(url) }
    }

    private suspend fun setConfigFromUrlLocked(url: String): TvBoxConfig {
        val platform = TvBoxPlatforms.get()
        if (platform.isNodeConfig(url)) {
            CompatPacks.require(CompatModule.NODEJS)
            nodePrepared = false
            val pending = platform.loadNodeConfig(url)
            val candidate = try {
                startProxy()
                val parsed = TvBoxConfig.parse(pending.json, url)
                check(parsed.sites.isNotEmpty()) { "Node 配置未解析出站点: $url" }
                platform.clearRuntimeSpiders()
                commitConfig(pending.json, parsed) { platform.acceptNodeConfig(pending) }
                parsed
            } catch (e: Throwable) {
                try {
                    platform.failNodeConfig(pending)
                } catch (failure: Throwable) {
                    if (failure !== e) e.addSuppressed(failure)
                }
                throw e
            }
            nodePrepared = true
            return candidate
        }
        val json = com.github.catvod.net.OkHttp.string(url)
        check(json.isNotBlank()) { "TVBox 配置拉取为空: $url" }
        startProxy()
        val parsed = TvBoxConfig.parse(json, url)
        check(parsed.sites.isNotEmpty()) { "TVBox 配置未解析出站点: $url" }
        platform.clearRuntimeSpiders()
        nodePrepared = false
        platform.clearNodeRuntime()
        commitConfig(json, parsed)
        return parsed
    }

    fun siteOf(siteKey: String): TvBoxSite? = config?.sites?.firstOrNull { it.key == siteKey }

    /** /proxy 请求分发 (FongMi BaseLoader.proxy 同语义): 带 siteKey 按站点 key 找 Spider
     *  实例 (jar/JS 统一), 否则交 jar 自带静态 Proxy 方法 (do 值由 jar 自定义, 如 "bili")。 */
    fun proxyDispatch(params: Map<String, String>): Array<Any?>? {
        params["siteKey"]?.let { key ->
            TvBoxJarLoader.spiderBySiteKey(key)?.let { return it.proxy(params) }
            TvBoxPlatforms.get().runtimeSpiderBySiteKey(key)?.let { return it.proxy(params) }
            val cfg = config ?: return null
            val site = cfg.sites.firstOrNull { it.key == key } ?: return null
            if (site.isNodeSpider || site.isPySpider || !site.isJsSpider) return null
            return jsLoader.getSpider(site, cfg.baseUrl).proxy(params)
        }
        return TvBoxJarLoader.proxyDispatch(params)
    }

    /**
     * 站点"已添加"开关 (TVBox 管理页的开关): 决定是否落虚拟 BookSource 行,
     * 即该站点是否在书源界面显示。是否参与搜索由书源界面的 enabled 开关管理,
     * 此处刻意不写它 (责任边界分离)。
     *
     * [added] = false 记入关闭集合并删除该虚拟行 (关闭 == 删行);
     * [added] = true 从集合移除并按当前配置重建该行 (行已存在则不重复插)。
     */
    suspend fun setSiteAdded(siteKey: String, added: Boolean) = withContext(IoDispatcher) {
        check(inited) { "TvBoxManager.init 未调用" }
        configLock.withLock {
            val disabled = disabledSitesCache.toMutableSet()
            if (added) disabled.remove(siteKey) else disabled.add(siteKey)
            writeDisabledSites(disabled)
            disabledSitesCache = disabled.toSet()
            val dao = AppDbProviders.get().bookSourceDao
            val url = TvBoxSourceMapper.siteUrlOf(siteKey)
            if (!added) {
                dao.deleteIn(listOf(url))
                return@withLock
            }
            val cfg = config ?: return@withLock
            val site = cfg.sites.firstOrNull { it.key == siteKey } ?: return@withLock
            if (dao.getBookSource(url) == null) {
                dao.insert(TvBoxPluginSources.buildVirtualSource(site, cfg.spider))
            }
        }
    }

    /** 解析站点并取 Spider (jar 缺失/站点非 csp_ 时抛出, 委派层收敛为取数错误)。 */
    suspend fun spiderFor(siteKey: String): Pair<TvBoxSite, Spider> = withContext(IoDispatcher) {
        awaitLoaded()
        configLock.withLock {
            val current = config ?: error("TVBox 配置未加载")
            if (siteOf(siteKey)?.isNodeSpider == true && !nodePrepared &&
                TvBoxPlatforms.get().isNodeConfig(current.baseUrl)
            ) {
                setConfigFromUrlLocked(current.baseUrl)
            }
        }
        val cfg = config ?: error("TVBox 配置未加载")
        val site = siteOf(siteKey) ?: error("TVBox 站点不存在: $siteKey")
        spiderFor(site, cfg.spider)
    }

    /** 指定站点取 Spider (jar 规格由站点声明回退全局 spider; 多配置并存时用此重载)。 */
    suspend fun spiderFor(site: TvBoxSite, globalSpider: String): Pair<TvBoxSite, Spider> =
        withContext(IoDispatcher) {
            // Node、Python 和 JS 的判定必须在 URL 型 CMS 之前：相对 API 转成绝对 HTTP URL 后仍属 runtime。
            val runtime = TvBoxPlatforms.get()
            if (site.isNodeSpider) {
                CompatPacks.require(CompatModule.NODEJS)
                val spider = runInterruptible(IoDispatcher) {
                    runtime.newRuntimeSpider(CompatModule.NODEJS, site, config?.baseUrl.orEmpty())
                }
                spider.siteKey = site.key
                return@withContext site to spider
            }
            if (site.isPySpider) {
                CompatPacks.require(CompatModule.PYTHON)
                val spider = runInterruptible(IoDispatcher) {
                    runtime.newRuntimeSpider(CompatModule.PYTHON, site, config?.baseUrl.orEmpty())
                }
                spider.siteKey = site.key
                return@withContext site to spider
            }
            // JS Spider: api 指向 .js 模块 (FongMi BaseLoader.isJs 同语义), 无需 jar
            if (site.isJsSpider) {
                val spider = jsLoader.getSpider(site, config?.baseUrl.orEmpty())
                spider.siteKey = site.key
                return@withContext site to spider
            }
            // type=0/1 苹果 CMS 直连站: api 即接口根 URL, 无 jar, 走宿主侧 CmsSpider
            if (site.isCmsApi) {
                val spider = TvBoxCmsSpider(site)
                spider.siteKey = site.key
                spider.init(TvBoxPlatforms.get().appContext, site.ext)
                return@withContext site to spider
            }
            val jar = site.effectiveJar(globalSpider)
            check(jar.isNotBlank()) { "TVBox 站点缺 spider jar: ${site.key}" }
            val spider = TvBoxJarLoader.getSpider(site, jar)
                ?: error("TVBox 站点非 JAR Spider (api=${site.api}), 本轮不支持")
            site to spider
        }

    suspend fun clear() {
        configLock.withLock {
            TvBoxLocalProxy.stop()
            TvBoxJarLoader.clear()
            jsLoader.destroyAll()
            TvBoxPlatforms.get().clearRuntimeSpiders()
            TvBoxPlatforms.get().clearNodeRuntime()
            nodePrepared = false
            config = null
            // 关闭集合与配置同生命周期: 站点 key 只在所属配置里有意义, 换配置后旧 key 会误关
            // 新配置的同名站点, 故随配置一并清 (磁盘 sites.json 同时删)
            disabledSitesCache = emptySet()
            File(tvBoxDir(), "sites.json").delete()
            // 磁盘配置一并清除: 仅清内存会下次启动 init 重放 (removeSource 等调用方不再需要先 setConfig 兜底)
            deleteWithLeftovers(File(tvBoxDir(), "config.json"))
            deleteWithLeftovers(File(tvBoxDir(), "config_url.txt"))
        }
    }

    /**
     * 本次落盘的中间件: 目标名 + 随机唯一串 + 共享后缀, 落在目标同目录。
     *
     * 名字由共享契约 [io.legado.app.utils.atomicWriteTempPath] 生成 —— 桌面连击双击会起两个实例,
     * 两个实例各自的配置内容不同, 共用同一路径的中间件会互相截断, 其中一份半截内容会被整份换上目标
     * 并成为下次冷启动读到的配置; 时间戳类唯一串在同毫秒的两次落盘上会重名, 这里要的是两次落盘
     * 绝不共用同一份中间件。与目标名的对应关系靠"目标名 + '.'"前缀保留 (见 [deleteWithLeftovers])。
     */
    private fun tempFileFor(file: File): File =
        File(atomicWriteTempPath(file.path))

    /**
     * 配置落盘走临时文件 + 共享的原子替换 ([FileUtilsBase.replaceFileAtomically]): 半写文件会让
     * 下次冷启动解析失败而整体失效, 覆盖时旧配置在新配置整份就位后才消失, 任一步失败都保持已有配置
     * 可用。
     */
    private fun writeTextAtomically(file: File, text: String) {
        val tmp = tempFileFor(file)
        try {
            tmp.writeText(text)
            FileUtilsBase.replaceFileAtomically(tmp, file)
        } catch (e: IOException) {
            // 导入配置失败时用户看到的就是本模块这句文案; 共享实现报的是通用替换口径, 具体失败环节
            // (原文件被占用/原文件去向) 并入消息里。不挂 cause: 失败提示取异常链最深层消息。
            throw IOException("TVBox 配置落盘失败: ${file.path} (${e.message})")
        } finally {
            // 中间件名随机唯一: 中途失败残留的那份不会再有第二次落盘来覆盖, 只能由本次清掉
            tmp.delete()
        }
    }

    /**
     * 删除 [file] 连同它的落盘中间件, 避免清除后磁盘上仍留着一份可读的旧配置。
     *
     * 清理只做在删除出口: 落盘入口按目标名清理会把另一实例正在写的那份中间件删掉, 让对方的落盘
     * 白白失败。原子替换的备份件与另一目标的中间件都不在此列。
     */
    private fun deleteWithLeftovers(file: File) {
        FileUtilsBase.deleteWithReplaceBackup(file)
        val tempPrefix = "${file.name}."
        file.parentFile?.listFiles()?.forEach {
            if (it.name.startsWith(tempPrefix) && isAtomicWriteTempName(it.name)) it.delete()
        }
    }

    // ===== 站点"未添加"集合 (filesDir/tvbox/sites.json; 脏 JSON 退化为空集) =====

    internal fun tvBoxDir(): File = File(AppFilesDirs.get().filesDir, "tvbox")

    private fun readDisabledSites(): Set<String> {
        val file = File(tvBoxDir(), "sites.json")
        if (!file.isFile) return emptySet()
        return runCatching {
            GSON.decodeFromString(disabledSitesSerializer, file.readText())
        }.onFailure { AppLog.put("TVBox 站点关闭集合读取失败", it) }
            .getOrNull().orEmpty().toSet()
    }

    private fun writeDisabledSites(keys: Set<String>) {
        runCatching {
            val file = File(tvBoxDir(), "sites.json")
            file.parentFile?.mkdirs()
            // 半写 JSON 被读方当作脏数据退化为空集 (用户已关的站点静默恢复), 故整份落盘
            writeTextAtomically(file, GSON.encodeToString(disabledSitesSerializer, keys.toList()))
        }.onFailure { AppLog.put("TVBox 站点关闭集合写入失败", it) }
    }

    private val disabledSitesSerializer = ListSerializer(String.serializer())
}
