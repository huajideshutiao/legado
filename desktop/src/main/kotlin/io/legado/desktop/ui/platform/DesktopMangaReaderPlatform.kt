package io.legado.desktop.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.glide.progress.ProgressManager
import io.legado.app.help.image.mangaPageProgressKey
import io.legado.app.ui.book.manga.MangaReaderScreenModel
import io.legado.app.ui.book.manga.config.MangaColorFilterConfig
import io.legado.app.ui.book.manga.entities.MangaCellState
import io.legado.app.ui.book.manga.render.MangaSkiaImage
import io.legado.app.ui.book.manga.render.mangaProgressText
import io.legado.app.ui.book.manga.render.preloadMangaImage
import io.legado.app.ui.book.manga.saveCachedMangaImage
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.desktop.help.DesktopBattery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * desktop 端 [MangaReaderScreenModel.Platform] 实现。
 *
 * 对照 app 端 [io.legado.app.ui.book.manga.AndroidMangaReaderPlatform]:
 * - 漫画配置读写: 不经本接口, 由 [MangaReaderScreenModel] 统一直读/直写 [PreferenceProviders] 同 key
 * - flowImages: 不覆写, 用接口默认实现 (ChapterContentParserShared.extractImages, 与 app 端 BookHelp.flowImages 同一提取器)
 * - Image: 走 Skia 三端共用的 [MangaSkiaImage] (Skia Codec 解码 + GIF/动画 WebP + 调色),
 *   本端只负责把 [ProgressManager] 的下载进度接到转圈环心;
 *   **不是 Coil3 链路** —— coil-gif 无 jvm/ios 变体, 动图只能自己解, 见 [MangaSkiaImage] 注释
 * - getBatteryLevel: Windows 经 kernel32 (JNA) / macOS 经 `pmset -g batt` /
 *   Linux 经 sysfs BAT/capacity 读真实电量, 无电池/失败回落 100 (信息条恒显示电量)
 * - saveImage: 本地缓存 → 本地书 FileBook → 按书源下载, 写入 destPath
 */
object DesktopMangaReaderPlatform : MangaReaderScreenModel.Platform {

    // Windows 经 kernel32 GetSystemPowerStatus 读真实电量; 无电池/失败回落 100 (信息条恒显示)
    override fun getBatteryLevel(): Int = DesktopBattery.getBatteryLevel()

    @Composable
    override fun Image(
        url: String,
        modifier: Modifier,
        horizontal: Boolean,
        book: Book?,
        source: BookSource?,
        colorFilterConfig: MangaColorFilterConfig,
        grayEnabled: Boolean,
        onLoadState: (MangaCellState) -> Unit,
        retryTick: Int,
        onProgress: (String) -> Unit,
    ) {
        val currentOnProgress by rememberUpdatedState(onProgress)
        // 重试时重新注册: 注册会把该地址的累计已读量清零, 否则上次失败前的已读量会把
        // 本次的进度全部压下去 (只在超过旧值时才更新)
        val progressKey = mangaPageProgressKey(book, url)
        DisposableEffect(progressKey, retryTick) {
            val remove = ProgressManager.addListener(progressKey) { _, _, bytesRead, totalBytes ->
                currentOnProgress(mangaProgressText(bytesRead, totalBytes))
            }
            onDispose { remove() }
        }
        MangaSkiaImage(
            url = url,
            modifier = modifier,
            horizontal = horizontal,
            book = book,
            source = source,
            colorFilterConfig = colorFilterConfig,
            grayEnabled = grayEnabled,
            onLoadState = onLoadState,
            retryTick = retryTick,
        )
    }

    /**
     * 保存图片到本端落点: 与图像查看器长按保存同一入口 ([FilePickerService.saveImageToUser],
     * 桌面端为"记住的图片目录直接写, 没记住先选一次")。
     *
     * 取字节只读图片缓存/本地书内嵌图 (见 shared [saveCachedMangaImage]), 与阅读页同一条读取口径。
     */
    override suspend fun saveImage(
        url: String,
        book: Book?,
        source: BookSource?,
    ): Boolean? = withContext(Dispatchers.IO) {
        saveCachedMangaImage(url, book) { name, bytes ->
            PlatformServiceProviders.get().files.saveImageToUser(name, bytes)
        }
    }

    /** 预载: 下载解密写入磁盘缓存 + 顺带解码进 DecodedBitmapCache (与显示端同链路同 key) */
    override suspend fun preloadImage(url: String, book: Book, source: BookSource?) {
        preloadMangaImage(url, book, source)
    }

}
