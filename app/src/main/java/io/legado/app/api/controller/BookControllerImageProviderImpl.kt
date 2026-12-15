package io.legado.app.api.controller

import legado.ui.generated.resources.Res
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import coil3.PlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Scale
import coil3.toBitmap
import io.legado.app.App
import io.legado.app.api.controller.BookControllerImageProviderImpl.getCover
import io.legado.app.api.controller.BookControllerImageProviderImpl.getImg
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.AppConfig
import io.legado.app.model.BookCover
import io.legado.app.model.ImageProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.seconds

/**
 * [ImageControllerProvider] 的 Android 实现。
 *
 * 原 app 端 `object BookController` 中 getCover/getImg 两个图片方法依赖
 * android.graphics.Bitmap + Glide (ImageLoader.loadBitmap) + ImageProvider,
 * 均为 Android-only, 无法下沉 commonMain。本实现把这些 Android 专属逻辑
 * 集中包装, 在 App.onCreate 经 [ImageControllerProviders.register] 注册,
 * 供 shared/commonMain 端 [BookController.getCover]/[getImg] 走 provider 间接调用。
 *
 * # 行为等价
 * - [getCover]: Coil3 execute(84x112, FILL) → 3s 超时 → 失败回退默认封面,
 *   与原 app 端 (Glide loadBitmap+centerCrop) 语义等价。
 * - [getImg]: 用本次请求的书籍与书源读取图片并返回 PNG 字节流。
 *
 * 注册时机: App.onCreate 经 [registerAndroidWebBookProviders]。
 * 模式参考 [io.legado.app.model.webBook.WebBookProvidersImpl]。
 */
object BookControllerImageProviderImpl : ImageControllerProvider {

    /**
     * 获取封面图片字节流 (PNG), 对应原 app 端 BookController.getCover。
     *
     * 流程: Coil3 execute(84x112, FILL) → 3s 超时 →
     * useDefaultCover/空路径/失败时回退默认封面 → 仍失败返回 null。
     */
    override fun getCover(coverPath: String?): ByteArray? {
        return try {
            runBlocking { withTimeout(3.seconds) { loadCoverForWeb(coverPath) } }
                .encodeToBytes()
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun loadCoverForWeb(path: String?): Bitmap {
        val loader = coil3.SingletonImageLoader.get(App.instance)
        val data: Any = if (AppConfig.useDefaultCover || path.isNullOrBlank()) {
            BookCover.newDefaultDrawable()
        } else {
            path
        }
        val request = ImageRequest.Builder(App.instance as PlatformContext)
            .data(data)
            .size(84, 112)
            .scale(Scale.FILL)
            .build()
        val result = loader.execute(request)
        return (result as? SuccessResult)?.image?.toBitmap()
            ?: BookCover.newDefaultDrawable().toBitmap()
    }

    override suspend fun getImg(book: Book, bookSource: BookSource?, src: String, width: Int): ByteArray {
        ImageProvider.cacheImage(book, src, bookSource)
        return ImageProvider.getImage(book, src, width).encodeToBytes()
    }

    /**
     * Bitmap 编码为 PNG 字节流, 供 web 出图 (原 app 端 BookController 私有扩展)。
     */
    private fun Bitmap.encodeToBytes(): ByteArray {
        val outputStream = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.PNG, 100, outputStream)
        return outputStream.toByteArray().also { outputStream.close() }
    }
    override fun defaultCoverBytes(): ByteArray? = runCatching {
        runBlocking { Res.readBytes("drawable/image_cover_default.jpg") }
    }.getOrNull()
}
