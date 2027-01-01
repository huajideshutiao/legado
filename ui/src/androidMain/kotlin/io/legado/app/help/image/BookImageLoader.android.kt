package io.legado.app.help.image

import android.content.Context
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.NetworkFetcher
import coil3.network.okhttp.asNetworkClient
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Precision
import coil3.size.Scale
import coil3.memory.MemoryCache
import coil3.toBitmap
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.config.resolveImagePath
import io.legado.app.help.http.OkHttpClientProviders
import io.legado.app.model.coverBakedCacheDir
import io.legado.app.model.coverOriginalDir
import io.legado.app.model.stackBlurBaked
import io.legado.app.model.manga.MangaModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.buffer
import java.io.File

/**
 * [BookImageLoader] 的 Android Coil3 实现。
 *
 * - ImageLoader 用 Coil3 + OkHttp 网络后端 (手搜 NetworkFetcher.Factory; 网络链 ImageGuard→SourceHeader→OkHttp),
 *   OkHttpClient 走项目共享 [OkHttpClientProviders] (继承 CookieJar/限流/Cronet)。
 * - 书源防盗链 header + header 规则 JS 改写后的 url: 在网络层自动解析注入 (对齐原版 Glide
 *   「磁盘命中不进 loadData」: 消费点 [loadImage] / AsyncImage 只传 sourceOrigin,
 *   内存/磁盘命中零查源, 只有真发请求时跑 IO 线程解析一次)。
 * - 成功结果转 [ImageBitmap] 回调 (Image.toBitmap → Bitmap.asImageBitmap)。
 *
 * 注册: app 端 App.onCreate 调用 [registerAndroidBookImageLoader]。
 */
class AndroidBookImageLoader(
    private val context: Context
) : BookImageLoader {

    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val imageLoader: ImageLoader by lazy { androidBookImageLoader(context) }

    /** 本加载器真实请求所用的内存缓存 (封面复用与请求共用同一份)。 */
    internal val requestMemoryCache: MemoryCache? get() = imageLoader.memoryCache


    override fun peekRegisteredCoverByUrl(url: String): ImageBitmap? =
        currentCoverReuseStore()?.let { CoverReuseEntry.peekByUrl(it, url) }

    override fun peekRegisteredCover(url: String, origin: String?, persistent: Boolean?): ImageBitmap? =
        currentCoverReuseStore()?.let { CoverReuseEntry.peekQualified(it, url, origin, persistent) }

    override fun clearRegisteredCovers() {
        currentCoverReuseStore()?.clearCoverEntries()
    }

    override fun clearMemoryCache() {
        existingAndroidBookImageLoader()?.memoryCache?.clear()
    }

    override fun loadImage(
        url: String,
        sourceOrigin: String?,
        onSuccess: (ImageBitmap) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        coroutineScope.launch {
            try {
                onSuccess(
                    loadImageOrNull(url, sourceOrigin) ?: error("Coil3 加载失败: $url")
                )
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    override suspend fun loadImageOrNull(
        url: String,
        sourceOrigin: String?,
        widthPx: Int,
        heightPx: Int,
    ): ImageBitmap? = execute(url, sourceOrigin, widthPx, heightPx, persistent = false)

    override suspend fun loadCoverOrNull(
        url: String,
        sourceOrigin: String?,
        widthPx: Int,
        heightPx: Int,
    ): ImageBitmap? = execute(url, sourceOrigin, widthPx, heightPx, persistent = true)

    override suspend fun loadCoverForReuseOrNull(
        url: String,
        sourceOrigin: String?,
        widthPx: Int,
        heightPx: Int,
        persistent: Boolean,
    ): ImageBitmap? {
        coverReuseStoreForWrite(context)
        return execute(url, sourceOrigin, widthPx, heightPx, persistent, coverReuse = true)
    }

    /**
     * Android 12 (API 31) 以下框架的模糊修饰符无效, 在加载后一次性算好模糊。
     *
     * 先转成软件位图: Coil3 在安卓 8+ 默认给 HARDWARE 位图, 像素读回必须先整图拷贝。
     */
    override fun blurForBackground(bitmap: ImageBitmap, radiusPx: Int): ImageBitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return null
        return runCatching {
            val source = bitmap.asAndroidBitmap()
            val software = source.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            if (software == null) {
                null
            } else {
                try {
                    software.stackBlurBaked(radiusPx).asImageBitmap()
                } finally {
                    if (software !== source) software.recycle()
                }
            }
        }.getOrNull()
    }

    /**
     * 仅读 Coil3 磁盘缓存字节（不触发网络/解码）：先查封面解密 key（"coverDecode:$url"），
     * 再查网络 fetcher 默认 key（裸 url）；MultiDiskCache 临时/covers 双区自动兜底。
     */
    override suspend fun loadDiskCachedBytes(
        url: String,
        sourceOrigin: String?,
    ): ByteArray? =
        BookImageLoadDedup.singleFlight("diskCached\u0000$url\u0000${sourceOrigin ?: ""}") {
            val diskCache = imageLoader.diskCache ?: return@singleFlight null
            for (key in listOf("coverDecode:$url", url)) {
                val snapshot = diskCache.openSnapshot(key) ?: continue
                snapshot.use { snapshot ->
                    val bytes = FileSystem.SYSTEM.source(snapshot.data).buffer().readByteArray()
                    if (bytes.isNotEmpty()) return@singleFlight bytes
                }
            }
            null
        }

    /**
     * 手动封面图集引用 → 展示路径: 本地图集文件 (covers/... 相对引用或 customImg/covers
     * 绝对路径) 优先读缓存烘焙产物, 按目标尺寸比例推断 novel/video (先精确 ratio, 再试另一个);
     * 产物缺失/非图集文件 (网络 URL/其他本地路径) 原样返回。
     */
    private fun resolveCoverBakedForDisplay(url: String, widthPx: Int, heightPx: Int): String {
        val abs = resolveImagePath(url) ?: return url
        if (!abs.startsWith(coverOriginalDir())) return url
        if (!FileUtilsCommon.exist(abs)) return abs
        val sep = if (abs.contains('\\')) '\\' else '/'
        val name = abs.substringAfterLast(sep)
        val stem = name.substringBeforeLast('.', name)
        val tag =
            if (widthPx > 0 && heightPx > 0 && widthPx * 9 > heightPx * 16) "video" else "novel"
        for (t in if (tag == "video") listOf("video", "novel") else listOf("novel", "video")) {
            val baked = FileUtilsCommon.getPath(coverBakedCacheDir(), "${stem}_$t.webp")
            if (FileUtilsCommon.exist(baked)) return baked
        }
        return abs
    }

    /** [persistent] 为 true 时改写 diskCacheKey, 由 [MultiDiskCache] 分流到封面持久区。
     * 同 URL 并发请求经 [BookImageLoadDedup] 单飞去重 (I6)。 */
    private suspend fun execute(
        url: String,
        sourceOrigin: String?,
        widthPx: Int,
        heightPx: Int,
        persistent: Boolean,
        coverReuse: Boolean = false,
    ): ImageBitmap? =
        BookImageLoadDedup.singleFlight(
            "${url}\u0000${sourceOrigin ?: ""}\u0000${widthPx}x$heightPx\u0000$persistent\u0000$coverReuse\u0000${coverReuse && sourceOrigin == null}"
        ) {
            // 手动封面 (图集引用) 优先读缓存烘焙产物, 减轻大图原图解码
            val displayUrl = resolveCoverBakedForDisplay(url, widthPx, heightPx)
            val request = ImageRequest.Builder(context)
                .data(displayUrl)
                .sourceOrigin(sourceOrigin)
                .apply {
                    if (coverReuse) {
                        CoverReuseCacheKey.extras(url, sourceOrigin, persistent)
                            .forEach { (key, value) -> memoryCacheKeyExtra(key, value) }
                    }
                    if (persistent) {
                        diskCacheKey(coverDiskCacheKey(url))
                    }
                    // 按显示尺寸降采样; FILL 对齐消费端 ContentScale.Crop, INEXACT 允许复用更大的内存缓存项
                    if (widthPx > 0 && heightPx > 0) {
                        size(widthPx, heightPx)
                        scale(Scale.FILL)
                        precision(Precision.INEXACT)
                    }
                }
                .build()
            val result = imageLoader.execute(request) as? SuccessResult ?: return@singleFlight null
            val bitmap = result.image.toBitmap().asImageBitmap()
            if (coverReuse) {
                CoverReuseEntry.recordQualified(
                    coverReuseStoreForWrite(context), url, sourceOrigin, persistent, bitmap,
                    result.memoryCacheKey?.let { CoilCoverSlot(it, result.image) },
                )
            }
            bitmap
        }

}

/**
 * Android 端共享 Coil3 ImageLoader 单例入口 (对照 iOS `iosCoilImageLoader` /
 * 桌面 `jvmBookImageLoader`): [AndroidBookImageLoader] 与 app 端 SingletonImageLoader.Factory
 * 必须共用同一实例 —— 同目录两个 DiskCache 各写一份 journal, 会互相驱逐对方的条目。
 *
 * 惰性构建 (首次取用才装配, 不把 OkHttp 初始化提前到 App.onCreate); 一律用 applicationContext,
 * 避免首次 `SingletonImageLoader.get(activity)` 把 Activity 引用留在进程级 loader 里。
 */
@Volatile
private var sharedImageLoader: ImageLoader? = null
private val sharedImageLoaderLock = Any()

fun androidBookImageLoader(context: Context): ImageLoader =
    sharedImageLoader ?: synchronized(sharedImageLoaderLock) {
        sharedImageLoader ?: buildBookImageLoader(context.applicationContext).also {
            sharedImageLoader = it
        }
    }

/**
 * 读取已建立的请求单例指针 (封面缓存取用所需): 只读现指针, 不建库、不取 Context。
 *
 * 与 [BookImageLoaders] 是否注册无关: 通过 [androidBookImageLoader] 或
 * SingletonImageLoader.Factory 建立的都是这一个实例。
 */
internal fun existingAndroidBookImageLoader(): ImageLoader? = sharedImageLoader

/**
 * 安卓宿主启动早期注册 [BookImageLoader] 的 actual 实现。
 *
 * 调用时机: App.onCreate, 在任何 Composable 图片加载之前。
 *
 * @param context 任意 Context (推荐传 `appCtx`), 内部只用做 ApplicationContext。
 */
fun registerAndroidBookImageLoader(context: Context) {
    BookImageLoaders.register(AndroidBookImageLoader(context.applicationContext))
}

/**
 * 构建共享 Coil3 ImageLoader (网络层注入防盗链 header/URL + 共享 OkHttpClient),
 * 供 [AndroidBookImageLoader] 和 app 端 [coil3.SingletonImageLoader.Factory] 共用。
 *
 * app 端 AsyncImage 默认走 SingletonImageLoader, 需在 App.onCreate 设置 Factory 返回此 loader,
 * 让不显式传 imageLoader 的 AsyncImage 也有防盗链 header 注入。
 *
 * 不要直接调用: 唯一入口是 [androidBookImageLoader] (同目录 DiskCache 只能有一个实例)。
 *
 * [additionalComponents] 必须在这里追加到同一个注册表；对返回的 loader 调
 * `newBuilder().components { ... }` 会替换已有注册表，导致封面解密等基础组件失效。
 *
 * diskCache 走双区 [buildImageDiskCache]: 书架封面落 `filesDir/covers` (与原版 Glide
 * `MultiDiskCacheFactory` 同址), 其余图片落 `cacheDir/image_cache`。
 *
 * [ExperimentalCoilApi] 来自 `MangaModelFetcher.Factory()` (Coil3 把自定义 Fetcher 工厂
 * 标成实验 API; 桌面端同链路的 [buildBookImageLoader] 已是同一写法)。
 */
@OptIn(ExperimentalCoilApi::class)
internal fun buildBookImageLoader(
    context: Context,
    additionalComponents: ComponentRegistry.Builder.() -> Unit = {},
): ImageLoader {
    return ImageLoader.Builder(context)
        .components {
            // 防盗链 header + URL 重写 + 解密 + 网络层守卫: 书源 header 与 header 规则 JS
            // 改写后的 url 由 [SourceHeaderNetworkClient] 在 Coil3 磁盘查询之后注入 (内存/磁盘命中
            // 零查源, 对齐原版 Glide 「磁盘命中不进 loadData」); 响应返回后由 [SourceHeaderNetworkClient]
            // 原地解密并交付明文 (对齐原版 Glide OkHttpStreamFetcher 响应解密与 DiskCacheStrategy.DATA
            // 写入解密后字节的语义); failUrls 由 [ImageGuardNetworkClient] 包在最外层按原始 url 拦截
            add(
                // 守卫网络客户端: failUrls 跳过 + 非 2xx 拉黑必须真正
                // 接进网络链路 (裸 callFactory 时两道守卫失效)
                NetworkFetcher.Factory(
                    networkClient = {
                        ImageGuardNetworkClient(
                            SourceHeaderNetworkClient(
                                // 只在实际建网络客户端时取共享实例: 纯缓存用途不初始化网络
                                OkHttpClientProviders.get().okHttpClient.asNetworkClient(),
                                ::resolveSourceRequest,
                                keepCookieJarMarker = true,
                            )
                        )
                    },
                )
            )
            // 漫画页: 经 BookHelp 缓存 + AnalyzeUrl 下载 + 解密取字节 (裸 url 走不通防盗链/解密站点)
            add(MangaModelKeyer(), MangaModel::class)
            add(MangaModelFetcher.Factory())
            // GIF: API 28+ 用 AnimatedImageDecoder(还支持 animated WebP/HEIF), 低版本用 GifDecoder(Movie)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                add(AnimatedImageDecoder.Factory())
            } else {
                add(GifDecoder.Factory())
            }
            additionalComponents()
        }
        .memoryCache { buildCoverMemoryCache(context) }
        .diskCache {
            buildImageDiskCache(File(context.cacheDir, "image_cache").absolutePath)
        }
        .build()
}
