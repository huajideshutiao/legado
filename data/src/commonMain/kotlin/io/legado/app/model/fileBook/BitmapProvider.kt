package io.legado.app.model.fileBook

import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import kotlin.concurrent.Volatile

/**
 * Bitmap 解码压缩跨平台接口 (commonMain)。
 *
 * 供 [CbzFile.extractCover] / EpubFile 封面提取等场景使用, 解耦对
 * `android.graphics.BitmapFactory` / `android.graphics.Bitmap` 的直接依赖。
 *
 * # 实现注册
 * 四端统一注册 `ui` 模块 sharedUiMain 的 `SharedBitmapProvider`:
 * 经 `decodeBytesSampled` 栅格采样解码 / `decodeSvgFallback` SVG 矢量兜底渲染后
 * 编码为 JPEG 整份落盘 (Android 用 `Bitmap.compress`, JVM/iOS/鸿蒙用 Skia `Image.encodeToData`)。
 *
 * 模式参考 [io.legado.app.help.book.BookHelpProviders] /
 * [io.legado.app.help.book.BookStorageProviders]。
 */
interface BitmapProvider {

    /**
     * 从 [input] 读取字节并压缩为 JPEG 写入 [outFile]; 流由本方法读完并关闭。
     *
     * @param input 图片字节输入流, 所有权随调用移交
     * @param outFile 目标 JPEG 文件 (实现内部负责创建父目录)
     * @param quality JPEG 压缩质量 (0-100, 与 Bitmap.compress 一致)
     * @return true 写入成功; false 格式无法解码或转换 (可继续尝试下一候选)
     * @throws Exception 文件写入失败等原样传播
     */
    fun decodeStreamAndCompressToJpeg(input: InputStream, outFile: File, quality: Int): Boolean

    /** 同 [decodeStreamAndCompressToJpeg], 直接处理已有字节。 */
    fun decodeBytesAndCompressToJpeg(bytes: ByteArray, outFile: File, quality: Int): Boolean
}

/**
 * [BitmapProvider] provider 容器。宿主启动早期注册一次。
 *
 * shared 内访问点用 `BitmapProviders.get().decodeStreamAndCompressToJpeg(...)`
 * 统一经四端共享的 `SharedBitmapProvider` 解码并转码 JPEG 落盘。
 */
object BitmapProviders {
    @Volatile
    private var impl: BitmapProvider? = null

    /** 宿主启动早期注册一次 (任何 CbzFile/EpubFile 封面提取调用之前)。 */
    fun register(impl: BitmapProvider) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): BitmapProvider = impl ?: error("BitmapProviders not registered")
}
