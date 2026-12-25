package io.legado.app.model.fileBook

import kotlinx.coroutines.Job

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.TocEmptyException
import kotlinx.coroutines.CancellationException
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isType
import io.legado.app.help.book.isVideo
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.fileBook.FileBook.analyzeNameAuthor
import io.legado.app.model.fileBook.FileBook.deleteBook
import io.legado.app.model.fileBook.FileBook.downloadRemoteBook
import io.legado.app.model.fileBook.FileBook.getChapterList
import io.legado.app.model.fileBook.FileBook.getContent
import io.legado.app.model.fileBook.FileBook.getCoverPath
import io.legado.app.model.fileBook.FileBook.getHandler
import io.legado.app.model.fileBook.FileBook.getImage
import io.legado.app.model.fileBook.FileBook.importFromArchive
import io.legado.app.model.fileBook.FileBook.importLocalFile
import io.legado.app.model.fileBook.FileBook.isBookFile
import io.legado.app.model.fileBook.FileBook.mergeBook
import io.legado.app.model.fileBook.FileBook.upBookInfo
import io.legado.app.utils.systemCurrentTimeMillis

/**
 * 书籍文件导入 目录正文解析
 * 支持在线文件(txt epub 压缩文件 本地文件
 *
 * # KMP 化说明
 *
 * 原 app 端 FileBook object 重 Android 依赖 (android.net.Uri / DocumentFile / FileDoc /
 * ArchiveUtils / AnalyzeUrl / WebDav / RemoteBook / GSON / BookHelp.formatBookAuthor /
 * appCtx / FileUtils 等), 本 commonMain 版仅保留纯逻辑:
 * - **纯逻辑 (本类直接实现)**: [isBookFile] / [getChapterList] / [getContent] /
 *   [upBookInfo] / [getImage] / [WebFile] / [clear]
 * - **平台专属 (委托 [FileBookProviders])**: [getHandler] / [importFromArchive] /
 *   [importLocalFile] / [deleteBook] / [saveBookFile] / [normalizeBookRef] /
 *   [getCoverPath] / [analyzeNameAuthor] / [getUrlSuffix]
 * - **跨端编排 (委托 [FileBookRemoteImportShared])**: [importRemoteBook] / [mergeBook] /
 *   [downloadRemoteBook] —— 四端共用一份判型/阈值/解包/落库/合并/远端下载, 各端只注入
 *   文件读写原语 (保存目录与引用形式), 不经 accessor 二次分发
 *
 * 原 Uri 参数/返回值改用 String (Uri.toString()); app 端 [io.legado.app.model.fileBook.FileBookAccessorImpl]
 * 内部 String↔Uri 转换, 行为与下沉前一致。app 端调用方通过扩展函数
 * (FileBookExtensions.kt) 保留原 Uri 重载签名, 调用方零改动。
 *
 * System.currentTimeMillis() → [systemCurrentTimeMillis] (expect/actual);
 * ContentProcessor.get(book) → [ContentProcessorProviders.get].getTitleReplaceRules(book);
 * appDb → [AppDbProviders.get] (仅 importBook 内部用, 已委托 accessor)。
 *
 * TextFile/EpubFile/CbzFile/PdfFileShared 下沉到同包, 引用路径不变。
 */
object FileBook : BaseFileBook {

    /** [getContent] 失败时的兜底文本前缀; 缓存写入方据此排除, 错误文本不得固化进章节缓存。 */
    const val CONTENT_ERROR_PREFIX = "获取本地书籍内容失败"

    private val accessor get() = FileBookProviders.get()

    /** 本地媒体/漫画目录书: 源是一整个目录, 章节/页面按目录引用现场列举。 */
    private fun Book.isMediaDir(): Boolean = isLocal && isType(BookType.mediaDir)

    fun Book.getHandler(): BaseFileBook =
        if (isMediaDir()) MediaDirFileBook else accessor.getHandler(this)

    fun isBookFile(fileName: String): Boolean = AppPattern.bookFileRegex.matches(fileName)

    // 注: Kotlin/Native 要求 override 与父声明的 @Throws 过滤器一致,
    // BaseFileBook.getChapterList 无 @Throws, 故此处不能单独标注 (仍会抛 TocEmptyException)。
    override fun getChapterList(book: Book): ArrayList<BookChapter> = getChapterList(book, null)

    override fun getChapterList(book: Book, charset: String?): ArrayList<BookChapter> {
        // 音视频书的一集就是它自己的文件: 没有可解析的文本/压缩包结构, 不得交文件解析器
        // (目录书按目录引用列举章节, 不落单文件特例)
        val chapters = if (book.isLocal && (book.isVideo || book.isAudio) && !book.isMediaDir()) {
            arrayListOf(BookChapter(url = book.bookUrl, title = book.name, bookUrl = book.bookUrl))
        } else {
            book.getHandler().getChapterList(book, charset)
        }
        if (chapters.isEmpty()) {
            throw TocEmptyException(appString(AppStringKey.chapter_list_empty))
        }
        // 去重按 url 判身份 (BookChapter 已改结构相等, LinkedHashSet 会漏折叠同 url 的重复章节)
        val list = ArrayList(chapters.distinctBy { it.url })
        if (book.readConfig?.reverseToc == true) {
            list.reverse()
        }
        val replaceRules = ContentProcessorProviders.get().getTitleReplaceRules(book)
        val useReplaceRule = book.getUseReplaceRule()
        list.forEachIndexed { index, bookChapter ->
            bookChapter.index = index
            if (bookChapter.title.isEmpty()) {
                bookChapter.title = "无标题章节"
            }
        }
        book.durChapterTitle = list.getOrElse(book.durChapterIndex) { list.last() }
            .getDisplayTitle(replaceRules, useReplaceRule)
        book.latestChapterTitle = list.last().getDisplayTitle(replaceRules, useReplaceRule)
        book.totalChapterNum = list.size
        book.latestChapterTime = systemCurrentTimeMillis()
        return list
    }

    override fun getContent(book: Book, chapter: BookChapter): String? {
        // 音视频书的章节地址即播放地址 (解析由播放侧归一; 目录书走目录解析, 卷章无正文)
        if (book.isLocal && (book.isVideo || book.isAudio) && !book.isMediaDir()) return chapter.url
        return try {
            book.getHandler().getContent(book, chapter)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "$CONTENT_ERROR_PREFIX\n${e.message}".also { AppLog.put(it, e) }
        }
    }

    override fun upBookInfo(book: Book) = book.getHandler().upBookInfo(book)
    override fun getImage(book: Book, href: String) = book.getHandler().getImage(book, href)

    /* 导入压缩包内的书籍 */
    fun importFromArchive(
        archiveFileUri: String, saveFileName: String? = null, filter: ((String) -> Boolean)? = null
    ): List<Book> = accessor.importFromArchive(archiveFileUri, saveFileName, filter)

    fun importFromArchiveWithParent(
        archiveFileUri: String,
        saveFileName: String?,
        parent: Job?,
        filter: ((String) -> Boolean)?,
    ): List<Book> = accessor.importFromArchive(archiveFileUri, saveFileName, parent, filter)

    fun importLocalFile(uriStr: String, parent: Job? = null): Book =
        accessor.importLocalFile(uriStr, parent)

    /** 以未入架临时书打开本地文件 (已在架则直接返回在架原书, 否则不写库)。 */
    suspend fun openTemporaryLocalFile(uriStr: String, parent: Job? = null): Book =
        accessor.openTemporaryLocalFile(uriStr, parent)

    /** 确认入架前按需持久化临时源 (可持久源零拷贝原样返回)。 */
    suspend fun persistTransientBookIfNeeded(book: Book, parent: Job? = null): Book =
        accessor.persistTransientBookIfNeeded(book, parent)

    /** 释放临时书关联的暂存副本或进程内临时读许可。 */
    fun releaseTransientBook(book: Book) =
        accessor.releaseTransientBook(book)

    /** 导入本地媒体/漫画目录 (目录引用即 bookUrl, 不复制媒体文件)。 */
    suspend fun importLocalMediaDir(
        dirRef: String,
        dirType: LocalMediaDirType,
    ): Book = FileBookLocalImportShared.importLocalMediaDir(dirRef, dirType)

    fun deleteBook(book: Book, deleteOriginal: Boolean) =
        accessor.deleteBook(book, deleteOriginal)

    //文件类书源 合并在线书籍信息 在线 > 本地
    suspend fun mergeBook(localBook: Book, onLineBook: Book?): Book =
        FileBookRemoteImportShared.mergeBook(localBook, onLineBook)

    /**
     * 下载 book 对应的远程文件并更新 Book。
     *
     * 原先包在 `runBlockingInScope(EmptyCoroutineContext)` 里: 自建作用域, 下载 Job 与发起它的请求
     * 无父子关系, 页面退出/请求撤销都停不下来 (调用方外层套页面 scope 也没用)。
     * 现在本方法就是挂起函数, 直接复用共享层的挂起实现, 取消/失败/成功都随本请求贯通。
     *
     * 只有"返回 InputStream 的同步叶子" (见 [FileBookAccessor.getBookInputStream] 的文件失效回退)
     * 需要阻塞等待, 由各端自己在叶子内带真实父门阻塞, 不在这里造第二条无父通道。
     */
    suspend fun downloadRemoteBook(book: Book): Boolean =
        FileBookRemoteImportShared.downloadRemoteBook(book)

    /**
     * 导入远程书籍 (对应原 `FileBook.importRemoteBook`)。
     *
     * 原 RemoteBook 参数拍平为 name/path/size/lastModify 基本类型
     * (RemoteBook 依赖 appDb 构造, 未下沉 commonMain)。
     * app 端扩展 [io.legado.app.model.fileBook.FileBookExtensions.importRemoteBook]
     * 保留原 RemoteBook 重载签名, 调用方零改动。
     */
    suspend fun importRemoteBook(
        webDav: WebDav,
        serverID: Long?,
        name: String,
        path: String,
        size: Long,
        lastModify: Long,
        downloadFile: Boolean = false
    ): Book = FileBookRemoteImportShared.importRemoteBook(
        webDav, serverID, name, path, size, lastModify, downloadFile
    )

    /**
     * 列出书架书对应的压缩包里的书文件 (只读中央目录, 不下载整包)。
     *
     * @param archiveSize 包字节数 (取目录列表已带的大小): 中央目录定位靠文件尾, 缺它只能从
     *   文件头找 EOCD, 远程包必然找不到
     * @return null = 包打不开 (定位不到/容器不支持/读取失败), 空列表 = 包能开但没有书文件
     */
    suspend fun listArchiveBookFiles(
        book: Book,
        archiveSize: Long,
    ): List<FileBookRemoteImportShared.ArchiveBookFile>? =
        FileBookRemoteImportShared.listArchiveBookFiles(book, archiveSize)

    /**
     * 取出书架书对应的压缩包里的指定条目字节 (按区间只取该条目), 返回前容器已关闭。
     *
     * 供“点开压缩包选读包内另一本”使用; 取不到包或条目时返回 null。
     *
     * @param archiveSize 包字节数 (取目录列表已带的大小)
     */
    suspend fun materializeArchiveEntry(
        book: Book,
        entryName: String,
        archiveSize: Long,
    ): FileBookRemoteImportShared.MaterializedEntry? =
        FileBookRemoteImportShared.materializeArchiveEntry(book, entryName, archiveSize)

    /** 把已物化的包内条目落盘并导入落库 (保存位置类失败时调用方可只重做这一步)。 */
    suspend fun saveArchiveEntry(
        entry: FileBookRemoteImportShared.MaterializedEntry,
    ): Book = FileBookRemoteImportShared.saveArchiveEntry(entry)

    fun getCoverPath(bookUrl: String): String = accessor.getCoverPath(bookUrl)

    /**
     * 生成媒体书 (音频/视频) 封面: 内嵌封面优先, 视频无内嵌时取首帧。
     *
     * 封面落既有封面缓存 (与 cbz/epub 同一路径规则), 成功后书籍封面字段指向该缓存;
     * 取不到图返回 false 且不改书籍状态, 界面照旧回落默认封面。
     */
    fun upMediaCover(book: Book): Boolean {
        val coverUrl = getCoverPath(book.bookUrl)
        return try {
            val extracted = accessor.extractMediaCover(
                book.bookUrl, resolveStoredLocalPath(coverUrl)
            )
            if (extracted) book.coverUrl = coverUrl
            extracted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 取封面失败只影响封面, 不阻断导入 (授权失效等情形同样按无封面处理)
            false
        }
    }

    /**
     * 从文件分析书籍必要信息（书名 作者等）。
     *
     * 纯逻辑已下沉 [BookNameAuthorAnalyzer], 各端 accessor 仅负责传入平台配置
     * (app: `AppConfig.bookImportFileName`; 其余端读同一偏好键 [io.legado.app.constant.PreferKey.bookImportFileName])。
     */
    fun analyzeNameAuthor(fileName: String): Pair<String, String> =
        accessor.analyzeNameAuthor(fileName)

    data class WebFile(
        val url: String,
        val name: String,
    ) {
        override fun toString(): String = name

        // 原 app 端为构造期赋值 (val suffix = UrlUtil.getSuffix(name)), 保持一次性计算语义
        val suffix: String = FileBookProviders.get().getUrlSuffix(name)

        val isSupported: Boolean = AppPattern.bookFileRegex.matches(name)

        val isSupportDecompress: Boolean = AppPattern.archiveFileRegex.matches(name)

    }

}
