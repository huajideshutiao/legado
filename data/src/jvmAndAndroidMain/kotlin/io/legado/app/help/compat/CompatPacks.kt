package io.legado.app.help.compat

import io.legado.app.constant.AppLog
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.writeTextAtomically
import io.legado.app.utils.FileUtilsBase
import io.legado.app.utils.atomicWriteTempPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** 平台只负责校验包的内容、准备原生资源以及创建加载器。 */
interface CompatPackPlatform {
    val target: String
    val suffix: String
    val parentClassLoader: ClassLoader
    val readOnlyArchive: Boolean get() = false
    fun prepare(module: CompatModule, archive: File, directory: File)
    fun newClassLoader(module: CompatModule, archive: File, directory: File): ClassLoader
}

/** Release 是资产索引；本地只持有经过 SHA-256 校验的代际目录，更新在重启后生效。 */
object CompatPacks : CompatPackService {
    const val REPOSITORY = "huajideshutiao/legado"
    const val RELEASE_TAG = "compat-pack"
    private val digestPattern = Regex("[0-9a-f]{64}")
    private val locks = CompatModule.entries.associateWith { Mutex() }
    private val loaded = ConcurrentHashMap<CompatModule, ClassLoader>()
    private val active = ConcurrentHashMap<CompatModule, String>()
    private lateinit var platform: CompatPackPlatform
    private val client by lazy { OkHttpClient() }
    private val _packs = MutableStateFlow(CompatModule.entries.map(::CompatPackItem))
    override val packs: StateFlow<List<CompatPackItem>> = _packs.asStateFlow()
    private val _requested = MutableStateFlow<CompatModule?>(null)
    override val requested: StateFlow<CompatModule?> = _requested.asStateFlow()

    fun register(platform: CompatPackPlatform, cleanObsolete: Boolean = true) {
        this.platform = platform
        CompatPackServices.register(this)
        for (module in CompatModule.entries) {
            val digest = pointer(module).takeIf { it.isFile }?.readText()?.trim()
            if (digest != null) {
                require(digestPattern.matches(digest)) { "兼容包记录损坏: ${module.title}" }
                check(archive(module, digest).isFile) { "兼容包文件缺失: ${module.title}" }
                active[module] = digest
            }
            update(module) { copy(installed = digest != null) }
            if (cleanObsolete) {
                moduleRoot(module).listFiles()?.filter { it.isDirectory && it.name != digest }
                    ?.forEach { it.deleteRecursively() }
            }
        }
    }

    fun isActive(module: CompatModule): Boolean = active.containsKey(module)

    val target: String get() = platform.target

    override fun dismissRequest() {
        _requested.value = null
    }

    fun request(module: CompatModule) {
        _requested.value = module
    }

    fun require(module: CompatModule) {
        if (active[module] == null) {
            request(module)
            val installed = pointer(module).isFile
            error(
                if (installed) "${module.title} 兼容包已安装，重启应用后生效"
                else "请安装 ${module.title} 兼容包并重启应用",
            )
        }
    }

    fun directory(module: CompatModule): File {
        require(module)
        return File(moduleRoot(module), active.getValue(module))
    }

    fun archive(module: CompatModule): File = File(directory(module), "runtime.${platform.suffix}")

    @Synchronized
    fun classLoader(module: CompatModule): ClassLoader = loaded.getOrPut(module) {
        val dir = directory(module)
        platform.newClassLoader(module, archive(module), dir)
    }

    /**
     * js.eval 引擎随 Python/Node 包分发；两个都装时取枚举中靠前的那一个。
     */
    fun engineClassLoader(): ClassLoader {
        val module = CompatModule.entries.firstOrNull { active.containsKey(it) }
            ?: error("请安装 Python 或 Node.js 兼容包并重启应用")
        return classLoader(module)
    }

    /** 仅路由可选包拥有的名字；Source/Spider/模型/网络等宿主类型始终由宿主定义。 */
    val extensionClassLoader: ClassLoader by lazy {
        object : ClassLoader(platform.parentClassLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name.startsWith("app.cash.quickjs.")) engineClassLoader().loadClass(name)
                else super.loadClass(name, resolve)
        }
    }

    override suspend fun install(module: CompatModule) = withContext(IoDispatcher) {
        locks.getValue(module).withLock {
            update(module) { copy(downloading = true, downloaded = 0, total = 0, error = null) }
            var temporary: File? = null
            var generation: File? = null
            var committed = false
            try {
                val name = "compat-${module.id}-${platform.target}.${platform.suffix}"
                val request = Request.Builder()
                    .url("https://api.github.com/repos/$REPOSITORY/releases/tags/$RELEASE_TAG")
                    .header("Accept", "application/vnd.github+json").build()
                val metadata = client.newCall(request).read { response ->
                    check(response.isSuccessful) { "兼容包信息读取失败: HTTP ${response.code}" }
                    JSONObject(response.body.string()).also {
                        check(it.getString("tag_name") == RELEASE_TAG && it.optBoolean("prerelease")) {
                            "兼容包发布标记不符合预期"
                        }
                    }
                }
                val assets = metadata.getJSONArray("assets")
                val asset = (0 until assets.length()).asSequence().map { assets.getJSONObject(it) }
                    .singleOrNull { it.getString("name") == name }
                    ?: error("尚未发布当前平台的 ${module.title} 兼容包 (${platform.target})")
                val digest = asset.getString("digest").removePrefix("sha256:")
                require(digestPattern.matches(digest)) { "兼容包缺少 GitHub SHA-256 摘要" }
                val url = asset.getString("browser_download_url")
                require(url == "https://github.com/$REPOSITORY/releases/download/$RELEASE_TAG/$name") {
                    "兼容包下载地址不属于指定发布"
                }
                val total = asset.getLong("size")
                require(total > 0) { "兼容包长度无效" }
                val dir = File(moduleRoot(module), digest).apply { mkdirs() }
                generation = dir
                val target = archive(module, digest)
                val tmp = File(atomicWriteTempPath(target.path))
                temporary = tmp
                val hash = MessageDigest.getInstance("SHA-256")
                val context = currentCoroutineContext()
                client.newCall(Request.Builder().url(url).build()).read { response ->
                    check(response.isSuccessful) { "兼容包下载失败: HTTP ${response.code}" }
                    FileOutputStream(tmp).use { output ->
                        response.body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var downloaded = 0L
                            while (true) {
                                context.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                downloaded += count
                                check(downloaded <= total) { "兼容包长度与发布记录不符" }
                                hash.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                update(module) { copy(downloaded = downloaded, total = total) }
                            }
                            check(downloaded == total) { "兼容包下载不完整" }
                        }
                    }
                }
                check(hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } == digest) {
                    "兼容包 SHA-256 校验失败"
                }
                if (platform.readOnlyArchive) check(tmp.setReadOnly()) { "无法保护动态代码文件" }
                // 相同摘要目录不得覆盖当前进程或待重启安装在使用的文件。
                if (!target.isFile) {
                    FileUtilsBase.replaceFileAtomically(tmp, target)
                    platform.prepare(module, target, dir)
                }
                currentCoroutineContext().ensureActive()
                check(writeTextAtomically(pointer(module).path, digest)) { "兼容包安装记录保存失败" }
                committed = true
                update(module) {
                    copy(installed = true, downloading = false, restartRequired = active[module] != digest)
                }
                dismissRequest()
            } catch (e: Exception) {
                if (e is CancellationException) {
                    update(module) { copy(downloading = false) }
                    throw e
                }
                AppLog.put("${module.title} 兼容包安装失败", e)
                update(module) { copy(downloading = false, error = e.message ?: e.javaClass.simpleName) }
            } finally {
                temporary?.delete()
                val dir = generation
                val installed = pointer(module).takeIf { it.isFile }?.readText()?.trim()
                if (!committed && dir != null && dir.name != active[module] && dir.name != installed) {
                    dir.deleteRecursively()
                }
            }
        }
    }

    override suspend fun remove(module: CompatModule) = withContext(IoDispatcher) {
        locks.getValue(module).withLock {
            check(!pointer(module).exists() || pointer(module).delete()) { "无法移除兼容包记录" }
            // 当前进程的加载器和原生库继续使用旧目录；下一次注册再回收。
            update(module) { copy(installed = false, restartRequired = active[module] != null, error = null) }
        }
    }

    fun restartRequired(module: CompatModule): Boolean =
        pointer(module).takeIf { it.isFile }?.readText()?.trim() != active[module]

    private suspend fun <T> Call.read(block: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use(block) })
                }
            })
        }

    private fun root(): File = File(AppFilesDirs.get().filesDir, "compat")
    private fun moduleRoot(module: CompatModule): File = File(root(), module.id)
    private fun pointer(module: CompatModule): File = File(root(), "${module.id}.sha256")
    private fun archive(module: CompatModule, digest: String): File =
        File(moduleRoot(module), "$digest/runtime.${platform.suffix}")

    private inline fun update(module: CompatModule, transform: CompatPackItem.() -> CompatPackItem) {
        _packs.update { items -> items.map { if (it.module == module) it.transform() else it } }
    }
}
