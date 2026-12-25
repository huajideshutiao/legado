package io.legado.app.model.fileBook

import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.exception.EmptyFileException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isVideo
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.AlphanumComparator
import io.legado.app.utils.File
import kotlin.coroutines.cancellation.CancellationException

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
 *   (压缩包分支内不再自己查条目名, 判据由注入的 [archiveHasBookFile] 回答; 选书 filter 放行前
 *   按条目将要落盘的文件名做写前判重, 见 [bookEntryFilter]);
 * - 其余 (含压缩包但内无书籍文件) → 按普通文件导入。
 *
 * # 平台差异 (注入, 不在共享层写分支)
 * - [archiveHasBookFile]: 本端解包原语能否在本压缩包里找到书籍文件。本端没有该格式的解包器时
 *   由本端实现直接抛明确异常 (iOS/鸿蒙无 libarchive, 除 zip 外的压缩包格式如此), 共享层不按端判断;
 * - [ref] / [storedRef] / [fileName] / [size] / [lastModified]: 各端文件抽象 (Android FileDoc /
 *   桌面 java.io.File / native kotlin.io.File) 取值不同, 由调用方取好传入。
 *
 * 写盘只经注入的 [accessor] (saveBookFile / importFromArchive), 共享层不直接碰文件: iOS/鸿蒙的
 * 授权在 accessor 的叶子 I/O 原语内逐步取用/协调 (不再由外层整个包裹 [importLocalFile] 调用,
 * 避免与落盘/新书读取的协调嵌套)。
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
        val book = Book(
            bookUrl = dirRef,
            name = name,
            author = "",
            originName = name,
            latestChapterTime = systemCurrentTimeMillis(),
            origin = dirRef,
            type = type,
        )
        // 封面按目录引用派生到固定缓存路径: 先写封面再拒绝会覆盖书架里那本书的封面
        // 或留下无记录引用的封面文件
        FileBookRemoteImportShared.requireNoDuplicateShelfBook(book)
        if (dirType == LocalMediaDirType.comic) {
            // 漫画目录没有侧车封面: 排序第一张图当显示封面 (正文里仍是第一页)
            writeFirstPageCover(book, accessor)
        } else {
            MediaDirFileBook.firstImportMediaRef(book)?.let {
                FileBookRemoteImportShared.upMediaDirCover(book, it)
            }
        }
        return FileBookRemoteImportShared.importBook(book)
    }

    /** 排序第一张图当显示封面; 根目录没图时透入名称序第一个子目录 (与目录书页序同口径)。 */
    private fun writeFirstPageCover(book: Book, accessor: FileBookAccessor) {
        val first = firstPageRef(accessor, book.bookUrl) ?: return
        val coverPath = accessor.getCoverPath(book.bookUrl)
        val written = try {
            val outFile = File(resolveStoredLocalPath(coverPath))
            val bitmapProvider = BitmapProviders.get()
            val input = accessor.openLocalFileRef(first) ?: return
            bitmapProvider.decodeStreamAndCompressToJpeg(input, outFile, 90)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("写入目录书封面失败\n${e.message}", e)
            false
        }
        if (written) book.coverUrl = coverPath
    }

    private fun firstPageRef(accessor: FileBookAccessor, dirRef: String): String? {
        val children = accessor.listDirChildren(dirRef) ?: return null
        children.filter {
            !it.isDir && !it.name.startsWith(".") && AppPattern.imgFileRegex.matches(it.name)
        }.minWithOrNull(compareBy(AlphanumComparator) { it.name })?.let { return it.ref }
        for (dir in children.filter { it.isDir && !it.name.startsWith(".") }
                     .sortedWith(compareBy(AlphanumComparator) { it.name })) {
            firstPageRef(accessor, dir.ref)?.let { return it }
        }
        return null
    }

    /**
     * 压缩包选书 filter: 放行判据不变 (只收书籍文件), 放行前按**该条目将要落盘的文件名**做写前判重
     * (各端 `saveBookFile` 用条目路径末段; [FileUtilsCommon.getName] 同时处理 `/` 与 `\`)。
     * 拒绝时还没写出/覆盖任何书籍文件, 且不按外层压缩包名判 —— 含书压缩包按真实条目身份。
     *
     * 另用本请求私有的已放行目标引用挡住"同一压缩包内两条条目落到同一个书文件": 后到条目直接
     * 不放行, 不覆盖前一条刚落盘的书; 目标引用构造不出 (如 SAF 目标不存在) 时不做超出精确范围的猜测
     * (那一段由逐条写盘钩子 [archiveSaveHook] 按保存 API 实际返回的目标引用跟踪)。
     */
    private fun bookEntryFilter(parent: Job?): (String) -> Boolean {
        val acceptedTargets = HashSet<String>()
        return { entryName ->
            val isBookFile = FileBook.isBookFile(entryName)
            if (isBookFile) {
                val saveName = FileUtilsCommon.getName(entryName)
                val targetRef = runBlocking(parent ?: EmptyCoroutineContext) {
                    FileBookRemoteImportShared.requireNoDuplicateBeforeSave(saveName)
                }
                if (targetRef != null && !acceptedTargets.add(targetRef)) {
                    AppLog.put("压缩包内多个条目落到同一书文件, 已跳过: $saveName")
                    false
                } else {
                    true
                }
            } else {
                false
            }
        }
    }

    /**
     * 归档逐条写盘钩子 (仅本地导入): 记录本请求已经写出的目标**【稳定身份】** (SAF 用
     * authority+documentId 归一同文档的 tree/非 tree URI 形态); 下一条解析到同一目标时写前拒绝,
     * 不覆盖。命中判断不依赖前一条是否已落库, 也不按文件名/显示名的近似。
     */
    private fun archiveSaveHook(parent: Job?): FileBookAccessor.ArchiveSaveHook =
        object : FileBookAccessor.ArchiveSaveHook {
            private val savedIdentities = HashSet<String>()

            override fun beforeSave(saveFileName: String, targetRef: String?) {
                if (targetRef != null &&
                    FileBookProviders.get().bookRefIdentity(targetRef) in savedIdentities
                ) {
                    throw FileBookRemoteImportShared.duplicateShelfBookException(saveFileName)
                }
                runBlocking(parent ?: EmptyCoroutineContext) {
                    FileBookRemoteImportShared.requireNoDuplicateBeforeSave(saveFileName, targetRef)
                }
            }

            override fun afterSave(saveFileName: String, savedRef: String) {
                savedIdentities.add(FileBookProviders.get().bookRefIdentity(savedRef))
            }
        }

    private fun localFileType(fileName: String): Int = when {
        fileName.endsWith(".cbz", true) -> BookType.image or BookType.local
        AppPattern.videoFileRegex.matches(fileName) -> BookType.video or BookType.local
        AppPattern.localAudioFileRegex.matches(fileName) -> BookType.audio or BookType.local
        else -> BookType.text or BookType.local
    }

    private fun buildLocalBook(
        accessor: FileBookAccessor,
        fileName: String,
        lastModified: Long,
        storedRef: String,
        type: Int,
    ): Book {
        val (name, author) = accessor.analyzeNameAuthor(fileName)
        return Book(
            bookUrl = storedRef,
            name = name,
            author = author,
            originName = fileName,
            latestChapterTime = lastModified,
            origin = storedRef,
            type = type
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
        val type = localFileType(fileName)
        if (type == (BookType.text or BookType.local) &&
            AppPattern.archiveFileRegex.matches(fileName) && archiveHasBookFile(ref)
        ) {
            // 逐条写盘钩子 (仅实际本地导入传入): 同一包内两条目解析到同一落盘目标时
            // (如 SAF 的目标 doc 由上一轮 saveBookFile 刚建出), 后一条在覆盖前按实际目标引用拒绝
            return accessor.importFromArchive(
                ref, null, parent, bookEntryFilter(parent), archiveSaveHook(parent),
            ).firstOrNull()
                ?: throw NoStackTraceException(appString(AppStringKey.unsupport_archivefile_entry))
        }
        val book = buildLocalBook(accessor, fileName, lastModified, storedRef, type)
        // 音视频书导入时取一次封面 (内嵌封面优先, 视频无内嵌取首帧); 取不到留空,
        // 界面按默认封面显示, 不阻断导入
        if (book.isVideo || book.isAudio) {
            // 封面按书籍地址派生到固定缓存路径: 先取图再拒绝会覆盖书架里那本书的封面
            // 或留下无记录引用的封面文件
            FileBookRemoteImportShared.requireNoDuplicateShelfBook(book)
            FileBook.upMediaCover(book)
        }
        return FileBookRemoteImportShared.importBook(book)
    }

    /**
     * 以未入架临时书打开本地文件: 先只读核对同书址是否已在书架, 已在架直接返回在架原书
     * (不覆写封面、不建临时书); 否则构造内存 Book (不写库), 退出时由调用方决定加入书架或丢弃。
     */
    suspend fun openTemporaryLocalFile(
        accessor: FileBookAccessor,
        fileName: String,
        size: Long,
        lastModified: Long,
        storedRef: String,
    ): Book {
        if (size == 0L) throw EmptyFileException("Unexpected empty File")
        AppDbProviders.get().bookDao.getBook(storedRef)
            ?.takeUnless { it.isNotShelf }
            ?.let { return it }
        val book = buildLocalBook(
            accessor, fileName, lastModified, storedRef,
            localFileType(fileName) or BookType.notShelf,
        )
        if (book.isVideo || book.isAudio) FileBook.upMediaCover(book)
        FileBook.upBookInfo(book)
        return book
    }
}
