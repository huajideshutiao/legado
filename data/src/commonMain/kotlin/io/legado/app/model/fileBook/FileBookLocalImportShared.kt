package io.legado.app.model.fileBook

import kotlinx.coroutines.Job

import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.exception.EmptyFileException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.utils.systemCurrentTimeMillis

/**
 * 本地目录书的内容类型 (选择目录后由用户选定)。
 */
enum class LocalMediaDirType {
    /** 音视频目录: 一级子目录为卷, 媒体文件为章节 */
    video,
    audio,

    /** 漫画目录: 一级子目录为章节, 其中图片为页 */
    comic,
}

/**
 * 本地文件导入的判型 → 构造 Book → 落库 (四端唯一一份, 对应原 `FileBook.importLocalFile(FileDoc)`).
 *
 * 判型 (与各端逐字一致的那几条):
 * - `.cbz` → 图片书;
 * - 视频 ([AppPattern.videoFileRegex]) / 音频 ([AppPattern.audioFileRegex]) → 视频书 / 音频书
 *   (一集就是文件本身, 章址=书址, 见 [FileBook.getChapterList]);
 * - 压缩包 (zip/rar/7z/...) 内含书籍文件 → 交 [FileBookAccessor.importFromArchive] 解包导入该书
 *   (压缩包分支内不再自己查条目名, 判据由注入的 [archiveHasBookFile] 回答);
 * - 其余 (含压缩包但内无书籍文件) → 按普通文件导入。
 *
 * # 平台差异 (注入, 不在共享层写分支)
 * - [archiveHasBookFile]: 本端解包原语能否在本压缩包里找到书籍文件。本端没有该格式的解包器时
 *   由本端实现直接抛明确异常 (iOS/鸿蒙无 libarchive, 除 zip 外的压缩包格式如此), 共享层不按端判断;
 * - [ref] / [storedRef] / [fileName] / [size] / [lastModified]: 各端文件抽象 (Android FileDoc /
 *   桌面 java.io.File / native kotlin.io.File) 取值不同, 由调用方取好传入。
 *
 * 写盘只经注入的 [accessor] (saveBookFile / importFromArchive), 共享层不直接碰文件: iOS/鸿蒙的
 * 授权装饰器包住整个 [importLocalFile] 调用, 探测与解包都发生在租约有效期内。
 */
object FileBookLocalImportShared {

    /**
     * 导入本地目录为媒体/漫画目录书 (直接引用目录, 不复制媒体文件)。
     *
     * 目录引用本身就是书籍地址 ([Book.bookUrl]): Android 为 SAF 树 URI (持久授权),
     * iOS/鸿蒙/桌面为绝对路径 (前两端的 BookTree 目录授权由目录选择入口登记);
     * 章节/页面在每次目录遍历时现场列举, 不落盘副本。
     *
     * @param dirRef 用户选定的目录引用
     * @param dirType 目录内容类型 (视频/音频/漫画)
     */
    suspend fun importLocalMediaDir(
        dirRef: String,
        dirType: LocalMediaDirType,
    ): Book {
        val accessor = FileBookProviders.get()
        val name = accessor.dirDisplayName(dirRef)?.takeIf { it.isNotBlank() }
            ?: throw NoStackTraceException("无法读取目录: $dirRef")
        val type = when (dirType) {
            LocalMediaDirType.video -> BookType.video or BookType.local or BookType.mediaDir
            LocalMediaDirType.audio -> BookType.audio or BookType.local or BookType.mediaDir
            LocalMediaDirType.comic -> BookType.image or BookType.local or BookType.mediaDir
        }
        return FileBookRemoteImportShared.importBook(
            Book(
                bookUrl = dirRef,
                name = name,
                author = "",
                originName = name,
                latestChapterTime = systemCurrentTimeMillis(),
                order = AppDbProviders.get().bookDao.minOrder() - 1,
                origin = dirRef,
                type = type,
            )
        )
    }

    /**
     * @param accessor 平台文件原语 (条目名不可读时由其实现报错)
     * @param ref 平台文件引用原样 (压缩包解包走它)
     * @param fileName 文件名 (含后缀, 判型与书名作者分析都用它)
     * @param size 文件字节数 (0 视作空文件, 与各端原判据一致)
     * @param lastModified 文件最后修改时间
     * @param storedRef 落库存储引用 (bookUrl 与 origin 同值)
     * @param archiveHasBookFile 压缩包内是否含书籍文件; 本端无该格式解包器时抛明确异常
     */
    suspend fun importLocalFile(
        accessor: FileBookAccessor,
        ref: String,
        fileName: String,
        size: Long,
        lastModified: Long,
        storedRef: String,
        archiveHasBookFile: (String) -> Boolean,
        parent: kotlinx.coroutines.Job? = null,
    ): Book {
        if (size == 0L) throw EmptyFileException("Unexpected empty File")
        val (name, author) = accessor.analyzeNameAuthor(fileName)
        var type = BookType.text or BookType.local
        when {
            fileName.endsWith(".cbz", true) -> type = BookType.image or BookType.local
            AppPattern.videoFileRegex.matches(fileName) -> type = BookType.video or BookType.local
            AppPattern.audioFileRegex.matches(fileName) -> type = BookType.audio or BookType.local
            AppPattern.archiveFileRegex.matches(fileName) -> {
                if (archiveHasBookFile(ref)) {
                    return accessor.importFromArchive(ref, null, parent) {
                        FileBook.isBookFile(it)
                    }.firstOrNull()
                        ?: throw NoStackTraceException(appString(AppStringKey.unsupport_archivefile_entry))
                }
            }
        }
        return FileBookRemoteImportShared.importBook(
            Book(
                bookUrl = storedRef,
                name = name,
                author = author,
                originName = fileName,
                latestChapterTime = lastModified,
                order = AppDbProviders.get().bookDao.minOrder() - 1,
                origin = storedRef,
                type = type
            )
        )
    }
}
