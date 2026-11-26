package io.legado.app.help.book

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.storage.DataStorageProviders
import io.legado.app.help.writeTextAtomically
import io.legado.app.utils.File
import kotlinx.coroutines.runBlocking
import okio.IOException

/**
 * [BookStorage] iOS/鸿蒙 (Native target) 共用真实实现 (基于 [kotlin.io.File])。
 *
 * # 共用原因
 * iOS 与鸿蒙两端 BookStorage 主体逻辑完全一致 (章节缓存 I/O: saveText/getContent/hasContent/
 * delContent/clearCache/updateCacheFolder/clearInvalidCache), 仅 iOS 端原用 NSFileManager + NSData,
 * 鸿蒙端用 kotlin.io.File; Kotlin/Native 在 iOS/linuxArm64 (鸿蒙) 上均支持 [kotlin.io.File],
 * 故统一改为 [kotlin.io.File] 实现下沉到 nativeMain 共用,
 * iOS/鸿蒙宿主启动链各调一次 [registerNativeBookStorage]。
 *
 * # 目录结构
 * - rootPath: `{AppFilesDirs.filesDir}/book_cache/` (沙盒 / 用户工作目录下持久化)
 * - 单本书缓存: `book_cache/{bookFolderName}/`
 * - 章节文件: `book_cache/{bookFolderName}/{chapterFileName}`
 *   (chapterFileName 由 [BookChapter.getFileName] 派生, 形如 `00001-abc123.nb`)
 *
 * # 行为清单
 * - [saveText]: [File.mkdirs] + [io.legado.app.help.writeTextAtomically] (同目录临时件 + 改名
 *   就位; 阅读页与写入并发整读同一章节文件, 不能让读方拿到半截正文)
 * - [getContent]: [File.readText] (UTF-8) + 空字符串视为无内容
 * - [hasContent]: [File.exists]
 * - [delContent]/[clearCache]: [File.deleteRecursively] (递归删除整本书缓存目录)
 * - [getChapterFiles]: [File.listFiles] + 过滤普通文件 (排除子目录)
 * - [updateCacheFolder]: [File.renameTo] 查返回值, 失败时原目录原地不动并如实记日志
 * - [clearInvalidCache]/[clearInvalidBookFolders]: 委托 [BookHelpShared] 统一编排
 *   (遍历 + 累计大小 + 按修改时间淘汰, 三端共用)
 *
 * 模式参考 [io.legado.app.help.book.JvmBookStorage] / [io.legado.app.help.config.AppConfigProviders]。
 */
class NativeBookStorage(
    override val rootPath: String = defaultRootPath()
) : BookStorage {

    override fun getFolderName(book: Book): String = book.getFolderName()

    override fun getChapterFiles(book: Book): List<String> {
        val bookDir = resolveBookDir(book)
        val dir = File(bookDir)
        if (!dir.exists()) return emptyList()
        // listFiles 返回目录下所有项的 File 对象 (含子目录), 过滤出普通文件
        val files = dir.listFiles() ?: return emptyList()
        return files.filter { it.isFile }.map { it.name }
    }

    override fun getCacheDirectory(book: Book): String = resolveBookDir(book)

    override fun getCacheFileUri(book: Book, fileName: String): String =
        "file://${resolveCacheFile(book, fileName)}"

    override fun renameCacheFile(book: Book, oldFileName: String, newFileName: String): Boolean {
        val oldFile = File(resolveCacheFile(book, oldFileName))
        if (!oldFile.isFile) return false
        val newFile = File(resolveCacheFile(book, newFileName))
        // 目标已存在不得覆盖 (okio atomicMove 是 POSIX rename, 会替换目标)
        if (newFile.exists()) return false
        return oldFile.renameTo(newFile)
    }

    override fun hasCacheFile(book: Book, fileName: String): Boolean {
        return File(resolveCacheFile(book, fileName)).exists()
    }

    override fun readCacheFile(book: Book, fileName: String): String? {
        val file = File(resolveCacheFile(book, fileName))
        // 不存在 = null 未命中; 真实读取错误原样抛出, 不吞成未命中
        if (!file.exists()) return null
        return file.readText()
    }

    override fun createCacheFile(book: Book, fileName: String) {
        val file = File(resolveCacheFile(book, fileName))
        if (file.exists()) return
        file.parentFile?.mkdirs()
        file.writeText("")
    }

    override fun deleteCacheFile(book: Book, fileName: String) {
        val file = File(resolveCacheFile(book, fileName))
        if (file.exists()) {
            file.delete()
        }
    }

    override fun saveText(book: Book, chapter: BookChapter, text: String) {
        if (text.isEmpty()) return
        val path = resolveChapterFile(book, chapter)
        // 整份落盘 (同目录临时件 + 改名就位): 阅读页会与本次写入并发整读同一章节文件,
        // 直接 writeText 会在写完前把文件截断, 并发读方拿到的是半截正文
        if (!writeTextAtomically(path, text)) {
            throw IOException("章节正文写入失败: $path")
        }
    }

    override fun getContent(book: Book, chapter: BookChapter): String? {
        val file = File(resolveChapterFile(book, chapter))
        // 不存在 = null 未命中; 真实读取错误原样抛出, 不吞成未命中
        if (!file.exists()) return null
        return file.readText().ifEmpty { null }
    }

    override fun delContent(book: Book) {
        val bookDir = File(resolveBookDir(book))
        if (bookDir.exists()) {
            // 递归删除整本书缓存目录
            bookDir.deleteRecursively()
        }
    }

    override fun delContent(book: Book, chapter: BookChapter) {
        // 删除单个章节缓存 (正文 + 线上音视频书的媒体本体与歌词)
        BookHelpShared.delChapterCache(book, chapter)
    }

    override fun hasContent(book: Book, chapter: BookChapter): Boolean {
        return File(resolveChapterFile(book, chapter)).exists() ||
            BookHelpShared.hasChapterMediaCache(book, chapter)
    }

    override fun clearCache() {
        val root = File(rootPath)
        if (root.exists()) {
            root.deleteRecursively()
        }
    }

    override fun clearCache(book: Book) {
        delContent(book)
    }

    override fun updateCacheFolder(oldBook: Book, newBook: Book) {
        val oldName = oldBook.getFolderNameNoCache()
        val newName = newBook.getFolderNameNoCache()
        if (oldName == newName) return
        val oldDir = File("$rootPath/$oldName")
        if (!oldDir.exists()) return
        val newDir = File("$rootPath/$newName")
        newDir.parentFile?.mkdirs()
        // renameTo 在目标已存在时按平台语义替换; 返回值必须查: 该名字下已有残留目录时改名
        // 失败, 旧目录原地不动; 静默当成成功会让缓存目录没跟着书走 (章节全部重下,
        // 旧目录留成待淘汰的死缓存)
        if (!oldDir.renameTo(newDir)) {
            AppLog.put("章节缓存目录改名失败, 原目录未动: ${oldDir.path} → ${newDir.path}")
        }
    }

    override fun clearInvalidCache(maxSize: Long) {
        // 漫画缓存淘汰统一走共享编排
        runBlocking {
            BookHelpShared.evictMangaCache(rootPath, BookHelpShared.cacheImageFolderName, maxSize)
        }
    }

    override fun clearInvalidBookFolders(
        validFolderNames: Set<String>,
        imageSubFolderName: String,
        maxSize: Long
    ) {
        // 无效书籍缓存目录清理统一走共享编排
        runBlocking {
            BookHelpShared.clearInvalidBookFolders(
                rootPath, validFolderNames, imageSubFolderName, maxSize
            )
        }
    }

    /**
     * 解析章节缓存文件路径: `{rootPath}/{bookFolderName}/{chapterFileName}`。
     */
    private fun resolveChapterFile(book: Book, chapter: BookChapter): String {
        return "${resolveBookDir(book)}/${chapter.getFileName()}"
    }

    private fun resolveBookDir(book: Book): String {
        return "$rootPath/${getFolderName(book)}"
    }

    /** 解析书籍缓存目录下任意文件路径 (`.nr` 标记等)。 */
    private fun resolveCacheFile(book: Book, fileName: String): String {
        return "${resolveBookDir(book)}/$fileName"
    }

    companion object {
        /**
         * 默认章节缓存根路径, 取 [DataStorageProviders] 的 `chapterCacheDir`
         * (= `{AppFilesDirs.filesDir}/book_cache`), 保证与其他存储路径单一事实源。
         */
        fun defaultRootPath(): String {
            return DataStorageProviders.get().chapterCacheDir
        }
    }
}

/**
 * 注册 [NativeBookStorage] 到 [BookStorageProviders]
 * (iOS / 鸿蒙共用, 宿主启动早期调用, 在 AppFilesDirs 就绪之后)。
 */
fun registerNativeBookStorage() {
    BookStorageProviders.register(NativeBookStorage())
}
