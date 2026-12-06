package io.legado.app.help.image

import coil3.Extras
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.getExtra
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.size.Size
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.model.manga.MangaModel

/** 只对漫画页请求生效的标记 (封面等仍走 Coil 自带解码器)。 */
private val mangaPageExtra = Extras.Key(default = false)

/**
 * 漫画页在 Coil3 内存缓存里的信封 (android / desktop / iOS; 鸿蒙无 coil3 变体走自绘链路)。
 *
 * [draw] 故意空实现: 本类只当缓存条目, 绘制由漫画图片槽自己做 (直接画 [decoded] 里的位图)。
 * Coil 的 painter 通道画不了动图 —— 跨平台 `coil3.Image` 没有失效回调, 非 Android 端
 * `ImagePainter.onDraw` 只调一次 [draw] 就停住 (这也是 coil-gif 只发 Android 变体的原因)。
 *
 * [shareable] = true 是诚实的: 帧位图不可变, 播放状态在
 * `MangaAnimatedImageRenderer` 里, 不在本对象内, 所以可安全进缓存被多处取用。
 */
internal class MangaPageImage(val decoded: DecodedImageResult) : coil3.Image {

    private val firstFrame = when (decoded) {
        is DecodedImageResult.Static -> decoded.bitmap
        is DecodedImageResult.Animated -> decoded.frames.frames.firstOrNull()
    }

    private val frameCount = when (decoded) {
        is DecodedImageResult.Static -> 1
        is DecodedImageResult.Animated -> decoded.frames.frameCount
    }

    override val width: Int get() = firstFrame?.width ?: -1

    override val height: Int get() = firstFrame?.height ?: -1

    /** 供 Coil 内存缓存算预算: 全部帧的像素字节。 */
    override val size: Long =
        4L * frameCount * (firstFrame?.width ?: 0) * (firstFrame?.height ?: 0)

    override val shareable: Boolean get() = true

    override fun draw(canvas: coil3.Canvas) = Unit
}

/**
 * 漫画页解码器: 复用共享解码面 [decodeImageAuto] (动静图合流, 原生尺寸),
 * 结果包成 [MangaPageImage] 交给 Coil 缓存。
 */
internal class MangaPageDecoder(private val result: SourceFetchResult) : Decoder {

    override suspend fun decode(): DecodeResult? {
        val bytes = result.source.use { it.source().readByteArray() }
        if (bytes.isEmpty()) return null
        val decoded = decodeImageAuto(bytes) ?: return null
        return DecodeResult(image = MangaPageImage(decoded), isSampled = false)
    }

    class Factory : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? = if (options.getExtra(mangaPageExtra)) MangaPageDecoder(result) else null
    }
}

/** 漫画页请求 (原尺寸不缩放; 预载与显示必须同 key 才命中同一条内存缓存)。 */
private fun mangaPageRequest(
    context: PlatformContext,
    url: String,
    book: Book,
    source: BookSource?,
): ImageRequest.Builder = ImageRequest.Builder(context)
    .data(MangaModel(url, book, source))
    .memoryCacheKey(mangaPageCacheKey(book, url, source))
    .size(Size.ORIGINAL)
    .apply { extras[mangaPageExtra] = true }

/** 同步窥视内存缓存: 命中则组合首帧就能直接出图, 不经 Loading 态。 */
internal fun ImageLoader.peekMangaPage(
    url: String,
    book: Book,
    source: BookSource?,
): DecodedImageResult? {
    val key = MemoryCache.Key(mangaPageCacheKey(book, url, source))
    return (memoryCache?.get(key)?.image as? MangaPageImage)?.decoded
}

/**
 * 取一页漫画 (Coil3: 内存缓存 → 磁盘缓存 → [MangaModelFetcher] 取字节 → [MangaPageDecoder] 解码)。
 *
 * @param skipMemoryCache "重新加载" 用: 跳过内存缓存读取 (仍写回)
 */
internal suspend fun ImageLoader.loadMangaPage(
    context: PlatformContext,
    url: String,
    book: Book,
    source: BookSource?,
    skipMemoryCache: Boolean,
): DecodedImageResult? {
    val request = mangaPageRequest(context, url, book, source)
        .memoryCachePolicy(if (skipMemoryCache) CachePolicy.WRITE_ONLY else CachePolicy.ENABLED)
        .build()
    return (execute(request) as? SuccessResult)?.let { (it.image as? MangaPageImage)?.decoded }
}

/**
 * 预载一页漫画 (对齐 app 端 `AndroidMangaReaderPlatform.preloadImage`):
 * 内存缓存读开启, 已在缓存的页直接命中返回; 未命中才取数解码并写缓存, 结果丢弃;
 * 翻到该页时 [loadMangaPage] 直接命中, 不再现场解码。
 */
internal suspend fun ImageLoader.preloadMangaPage(
    context: PlatformContext,
    url: String,
    book: Book,
    source: BookSource?,
) {
    val request = mangaPageRequest(context, url, book, source)
        .memoryCachePolicy(CachePolicy.ENABLED)
        .build()
    execute(request)
}
