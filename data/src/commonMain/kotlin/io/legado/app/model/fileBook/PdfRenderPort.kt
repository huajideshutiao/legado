package io.legado.app.model.fileBook

import io.legado.app.data.entities.Book
import io.legado.app.utils.InputStream
import kotlin.concurrent.Volatile

/**
 * PDF 渲染后端跨平台端口: 打开/关闭文档、按页渲染为 JPEG 字节、页图缓存与封面路径解析。
 *
 * 编排骨架 ([PdfFileShared] / PdfBookFile) 经 [PdfRenderProviders] 取本端口实现;
 * 宽度选择 (屏幕宽)、白底、JPEG 质量 90、渲染互斥均由实现内部决定, 骨架不感知。
 * app 端 `android.graphics.pdf.PdfRenderer` / 桌面端 Apache PDFBox / iOS、鸿蒙端各自实现,
 * 宿主启动早期注册一次 (对齐 AndroidPdfRenderPort / DesktopPdfRenderPort 的注册时序)。
 */
interface PdfRenderPort {

    /**
     * 打开 [book] 对应的 PDF 文档; 已打开时先关旧文档再开新文档。
     * 成功返回 [Result.success], 失败返回携带原始异常的 [Result.failure]。
     *
     * 实现自行解析本地可读路径: app 端走 LocalBookLocators, iOS/鸿蒙端复用
     * NativeFileBookAccessor 同一授权/定位机制 (LocalBookLocators 与各端叶子授权),
     * bookUrl 书籍身份不变。
     *
     * 锁配合: 骨架在自己的全局锁内调端口 (含 [pageCount]/[renderPageJpegBytes]);
     * 实现内部互斥为单向 (骨架 → 端口), 端口锁内不得回调骨架/阅读层, 否则死锁。
     */
    fun openDocument(book: Book): Result<Unit>

    /** 关闭文档 (幂等)。 */
    fun closeDocument()

    /** 文档页数 (未打开时返回 0)。 */
    fun pageCount(): Int

    /**
     * 渲染第 [index] 页为 JPEG 字节 (质量 90, 白底, 宽度取本端屏幕宽)。
     * 页码越界/渲染失败返回 null。实现内部负责渲染互斥。
     */
    fun renderPageJpegBytes(index: Int): ByteArray?

    /** 读第 [index] 页的磁盘缓存；缓存键须包含页码与渲染宽度，未命中返回 null。 */
    fun readCachedPage(book: Book, index: Int): InputStream?

    /** 写第 [index] 页的缓存图；与 [readCachedPage] 同键规则，宽度须对应本次实际渲染。 */
    fun writeCachedPage(book: Book, index: Int, bytes: ByteArray)

    /**
     * [book] 封面文件的本地路径 ([book].coverUrl 为落库引用, 由实现解析); 未设置封面时为 null。
     *
     * 只交引用解析: 封面"已存在就不重烘焙"与整份落盘都在骨架 [PdfFileShared] 一处做。
     */
    fun coverFilePath(book: Book): String?
}

/**
 * [PdfRenderPort] provider 容器。宿主启动早期注册一次。
 */
object PdfRenderProviders {
    @Volatile
    private var impl: PdfRenderPort? = null

    /** 宿主启动早期注册一次 (任何 PDF 书解析之前)。 */
    fun register(impl: PdfRenderPort) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): PdfRenderPort = impl ?: error("PdfRenderProviders not registered")
}
