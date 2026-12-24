package io.legado.app.help.book

import com.fleeksoft.ksoup.Ksoup
import io.legado.app.constant.AppPattern
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.RuleBigDataProviders
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.help.deleteOrphanAtomicWriteTempFiles
import io.legado.app.model.ActiveReadBookRegistry
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.root.BookContentKey
import io.legado.app.utils.StringUtils
import io.legado.app.utils.stripInlineAnnotations
import io.legado.app.utils.concurrent.newConcurrentMap
import io.legado.app.utils.concurrent.newConcurrentSet
import io.legado.app.utils.onEachParallel
import io.legado.app.utils.postEvent
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext

/** 在线试读: 未入架且非本地书, 不得读写或清理书架上同址正式缓存。 */
internal val Book.isOnlineTrial: Boolean
    get() = isNotShelf && !isLocal

/**
 * BookHelp 跨平台编排逻辑 (shared commonMain)。
 *
 * 原 app 端 `BookHelp.kt` 中的平台无关编排逻辑 (`clearInvalidCache` 编排 /
 * `removeSameTitle` 算法) 下沉到本类, 供全平台复用。
 *
 * # 依赖注入
 * - [BookStorageProviders]: 章节缓存 I/O (`clearInvalidBookFolders` / `getChapterFiles`)
 * - [RuleBigDataProviders]: 书籍大变量数据清理 (`clearInvalidBookData`)
 * - [AppDbProviders]: 书架数据 (`allBookUrlsWithName`)
 * - [BookHelpProviders]: 平台专属清理 (`clearCacheExtra`)
 *
 * app 端 `BookHelp` 同名方法改为薄壳委托本类, 70+ 处消费方零改动。
 * 模式参考 [io.legado.app.model.CacheBookShared] / [io.legado.app.help.service.UpdateBookShared]。
 */
object BookHelpShared {
    /** 必须在书址锁内调用。临时阅读不能借用刚刚入架或其他来源的章节。 */
    suspend fun shelfChapter(book: Book, chapter: BookChapter): BookChapter? {
        if (book.isNotShelf || chapter.bookUrl != book.bookUrl) return null
        return AppDbProviders.get().bookChapterDao.getShelfChapters(
            book.bookUrl, book.origin, chapter.index, chapter.index,
        ).firstOrNull { it.url == chapter.url }
    }

    /** 章节缓存目录名 (对照 app 端 `BookHelp.cacheFolderName`)。 */
    const val cacheFolderName = "book_cache"

    /** 图片缓存子目录名 (对照 app 端 `BookHelp.cacheImageFolderName`)。 */
    const val cacheImageFolderName = "images"

    /** EPUB 缓存子目录名 (对照 app 端 `BookHelp.cacheEpubFolderName`)。 */
    const val cacheEpubFolderName = "epub"

    /** 漫画图片缓存总大小上限 512MB (对照 app 端 `BookHelp.clearInvalidCache`)。 */
    const val MANGA_CACHE_MAX_SIZE: Long = 512L * 1024 * 1024

    /** 歌词缓存后缀 (同一章节媒体旁以同基名存放)。 */
    private const val lyricSuffix = "lrc"

    /**
     * 章节媒体本体缓存后缀白名单: 音频 + 对外申报的视频格式 (m3u8 是清单, 不缓存)。
     *
     * 线上音视频书手动下载只缓存白名单内的单体媒体; 地址取不到后缀或不在此列都不缓存,
     * 后缀按实际地址后缀归一为小写 (缓存文件名与判定共用同一份小写口径)。
     */
    val chapterMediaSuffixes: List<String> =
        listOf("mp3", "m4a", "aac", "flac", "wav") +
            AppPattern.videoFileTypes.map { it.first }.filter { it != "m3u8" }

    /** 章节缓存 (媒体本体 + 歌词) 的后缀集合: 单章删除与目录迁移/孤儿清理共用同一份。 */
    val chapterCacheSuffixes: Set<String> = (chapterMediaSuffixes + lyricSuffix).toSet()

    /** 章节媒体/歌词缓存适用的书: 在架线上音视频书 (本地媒体引用源文件, 试读不读写正式媒体缓存)。 */
    fun isChapterMediaBook(book: Book): Boolean =
        !book.isNotShelf && !book.isLocal && (book.isAudio || book.isVideo)

    /**
     * 媒体地址后缀命中白名单时返回归一为小写的缓存后缀; 其余 (含 m3u8 清单) 返回 null。
     *
     * 缓存文件名的后缀只能是这个小写值: 存在判定与单章删除都按它算文件名。
     */
    fun mediaCacheSuffix(suffix: String): String? =
        suffix.removePrefix(".").lowercase().takeIf { chapterMediaSuffixes.contains(it) }

    /** 章节媒体本体缓存文件名; 后缀不在白名单时返回 null (不缓存)。 */
    fun chapterMediaFileName(chapter: BookChapter, mediaSuffix: String): String? =
        mediaCacheSuffix(mediaSuffix)?.let { chapter.getFileName(it) }

    /**
     * 清除指定书籍的章节/图片缓存 (对照原版 `BookInfoViewModel.clearCache`)。
     *
     * 删缓存目录后, 若其中有同书址同来源的书正在阅读则丢弃它的内存章节 —— 只删盘不清内存的话,
     * 阅读页仍拿旧正文渲染 (原版 `if (ReadBook.book?.bookUrl == book.bookUrl)
     * ReadBook.clearTextChapter()`)。调用方负责 toast 与 IO 调度。
     *
     * 清理不取消在途正文装载; 在途装载在清理后完成会重新生成缓存。
     * 实际删除完成后经 [notifyCacheInvalidated] 发布事件, 供书架管理刷新。
     */
    fun clearBookCache(books: List<Book>) {
        val storage = BookStorageProviders.get()
        books.forEach { storage.clearCache(it) }
        notifyCacheInvalidated(books)
        val reading = ActiveReadBookRegistry.current ?: return
        val readingBook = reading.book.value ?: return
        if (books.any { it.bookUrl == readingBook.bookUrl && it.origin == readingBook.origin }) {
            reading.clearTextChapter()
        }
    }

    /**
     * 缓存计数失效通知 (单一事件通道): 实际删除缓存或缓存目录迁移完成后发布,
     * 载荷为 [books] 对应的完整 [BookContentKey] 集合, 供书架管理取消旧扫描并重扫。
     */
    fun notifyCacheInvalidated(books: List<Book>) {
        val keys: Set<BookContentKey> = books.mapTo(linkedSetOf()) {
            BookContentKey(it.bookUrl, it.origin)
        }
        postEvent(EventBus.BOOK_CACHE_INVALIDATED, keys)
    }

    /**
     * 清除无效缓存编排 (对照 app 端 `BookHelp.clearInvalidCache`)。
     *
     * 编排流程:
     * 1. 从书架获取有效书籍缓存文件夹名集合 + bookUrl 集合
     * 2. 委托 [BookStorageProviders.get].clearInvalidBookFolders 删除不在书架的缓存
     *    + 512MB 漫画缓存管理 (按最旧优先淘汰含图片子目录的文件夹)
     * 3. 委托 [RuleBigDataProviders.impl].clearInvalidBookData 清理不在书架的大变量数据
     * 4. 委托 [BookHelpProviders.get].clearCacheExtra 清理平台专属临时文件
     *    (app: `ArchiveUtils.TEMP_PATH` + `filesDir/share*.json`; 其他端 no-op)
     *
     * 清理和读写使用同一份缓存目录命名规则。
     */
    suspend fun clearInvalidCache() {
        withContext(IoDispatcher) {
            val appDb = AppDbProviders.get()
            val allBookFolderNames = appDb.bookDao.allBookUrlsWithName()

            val bookFolderNames = allBookFolderNames.mapTo(HashSet(allBookFolderNames.size)) {
                bookCacheFolder(it.name, it.bookUrl, it.origin, it.type)
            }
            val bookUrls = allBookFolderNames.mapTo(HashSet(allBookFolderNames.size)) { it.bookUrl }

            // 1 + 2: 删除不在书架的缓存 + 512MB 漫画缓存管理
            BookStorageProviders.get().clearInvalidBookFolders(
                validFolderNames = bookFolderNames,
                imageSubFolderName = cacheImageFolderName,
                maxSize = MANGA_CACHE_MAX_SIZE
            )

            // 3: 清理不在书架的大变量数据
            RuleBigDataProviders.impl?.clearInvalidBookData(bookUrls)

            // 4: 平台专属临时文件清理 (app 端 override 做 ArchiveUtils.TEMP_PATH + filesDir)
            BookHelpProviders.get().clearCacheExtra()
        }
    }

    /**
     * 删除不在 [validFolderNames] 中的书籍缓存目录 + 漫画缓存超量淘汰
     * (对照 app 端 `BookHelp.clearInvalidBookFolders`, 原三端平行实现统一下沉至此)。
     *
     * [rootPath] 为书籍缓存根目录 (book_cache), 三端 BookStorage 各自传自己的 rootPath。
     * 算法与 app 版一致: 失效目录并发删除 (EBUSY 兜底走 [FileUtilsCommon.delete]),
     * 有效目录按最后修改时间由旧到新淘汰含 [imageSubFolderName] 子目录的漫画缓存,
     * 直到总大小收敛到 [maxSize] 以内。
     */
    suspend fun clearInvalidBookFolders(
        rootPath: String,
        validFolderNames: Set<String>,
        imageSubFolderName: String,
        maxSize: Long
    ) {
        withContext(IoDispatcher) {
            val bookDirs = FileUtilsCommon.listSubDirs(rootPath)
            coroutineScope {
                bookDirs.forEach { dir ->
                    if (!validFolderNames.contains(FileUtilsCommon.getName(dir))) {
                        launch { FileUtilsCommon.delete(dir, deleteRootDir = true) }
                    }
                }
            }
            // 失效目录已删, 重列即有效集 (与 app 版"列一次复用"结果等价);
            // 删除失败 (EBUSY 等) 时失效目录仍可能残留, 传在架书集合让 evictMangaCache 只统计有效目录
            evictMangaCache(rootPath, imageSubFolderName, maxSize, validFolderNames)
        }
    }

    /**
     * 漫画缓存超量淘汰 (对照 app 端 `BookHelp.evictMangaCache`, 不删失效书目录)。
     *
     * 总大小按 [rootPath] 下目录统计, 但只有含 [imageSubFolderName] 子目录的漫画缓存
     * 参与淘汰, 按最后修改时间由旧到新删除直到总大小收敛到 [maxSize] 以内。
     * 统计并发 8 路 (与 app 版 onEachParallel(8) 一致); 同一趟顺带回收章节/图片目录里的
     * 孤儿临时件 (整份写入被强杀留下的, 名字契约见 [io.legado.app.utils.ATOMIC_WRITE_TEMP_SUFFIX]),
     * 它们既不计入大小也不受淘汰管理, 不回收就永久占空间。
     *
     * [validFolderNames] 非空时只统计在架书目录 (与原版 `cacheFiles.filter { bookFolderNames.contains(it.name) }`
     * 对齐): 调用方先删失效目录, 但 FileUtilsCommon.delete 失败 (EBUSY 等) 时失效目录仍在,
     * 若不按在架书过滤会被计入 512MB 总量, 可能优先淘汰在架漫画。
     * 默认 emptySet() 保持"统计全部目录"的旧行为 (供暂未传参的调用方)。
     */
    suspend fun evictMangaCache(
        rootPath: String,
        imageSubFolderName: String,
        maxSize: Long,
        validFolderNames: Set<String> = emptySet(),
    ) {
        withContext(IoDispatcher) {
            val bookDirs = FileUtilsCommon.listSubDirs(rootPath)
                .filter { validFolderNames.isEmpty() || validFolderNames.contains(FileUtilsCommon.getName(it)) }
            if (bookDirs.isEmpty()) return@withContext
            val folderSizes = newConcurrentMap<String, Long>()
            val mangaFolders = newConcurrentSet<String>()
            bookDirs.asFlow().onEachParallel(8) { dir ->
                folderSizes[dir] = FileUtilsCommon.getDirSize(dir)
                // 启动清点已在走这个目录, 孤儿临时件顺带回收, 不另起任务 (正在写的那份刚创建, 不受影响)
                deleteOrphanAtomicWriteTempFiles(dir)
                if (FileUtilsCommon.exist(FileUtilsCommon.getPath(dir, imageSubFolderName))) {
                    mangaFolders.add(dir)
                }
            }.collect()

            var totalSize = folderSizes.values.sum()
            if (totalSize <= maxSize) return@withContext
            for (dir in bookDirs.sortedBy { FileUtilsCommon.lastModified(it) }) {
                if (mangaFolders.contains(dir)) {
                    val size = folderSizes[dir] ?: 0L
                    FileUtilsCommon.delete(dir, deleteRootDir = true)
                    totalSize -= size
                    if (totalSize <= maxSize) break
                }
            }
        }
    }

    /**
     * 是否去除重复标题 (对照 app 端 `BookHelp.removeSameTitle`)。
     *
     * 算法: `.nr` 标记文件存在 = 禁用去除重复标题, 故返回 `!exists`。
     * 存在性走 [BookStorage.hasCacheFile] 直查文件系统, 与 app 端原版
     * `!File(path).exists()` 一致, 不依赖 getChapterFiles 的目录列举过滤
     * (它仍短路在线试读与本地音视频书, 会把已禁用去重误判为需去重)。
     */
    fun removeSameTitle(book: Book, chapter: BookChapter): Boolean {
        return !BookStorageProviders.get().hasCacheFile(book, chapter.getFileName("nr"))
    }

    /**
     * 进程级"去重标题缓存"注册表 (key: bookName+bookOrigin → 该书 ContentProcessorShared.removeSameTitleCache)。
     *
     * 判据 [ContentProcessorShared.getContent] 读的是实例内 removeSameTitleCache, 而实例由各端
     * [ContentProcessorAccessor] 私有缓存 (native 强引用 map 永不失效), BookHelpShared 无公共
     * API 直接访问; 各端 accessor 缓存实例后调用 [registerRemoveSameTitleCache] 注册,
     * [setRemoveSameTitleMarker] 翻转标记时据此同步内存缓存。
     */
    private val removeSameTitleCacheRegistry = newConcurrentMap<String, MutableSet<String>>()

    /**
     * 注册书籍的去重标题缓存 (由各端 ContentProcessorAccessor 在缓存 ContentProcessorShared 实例后调用)。
     *
     * @param bookName 书名 (ContentProcessorShared 的 bookName)
     * @param bookOrigin 书源 (ContentProcessorShared 的 bookOrigin)
     * @param cache 该书 ContentProcessorShared 实例的 removeSameTitleCache 引用
     */
    fun registerRemoveSameTitleCache(bookName: String, bookOrigin: String, cache: MutableSet<String>) {
        removeSameTitleCacheRegistry[bookName + bookOrigin] = cache
    }

    /**
     * 写入 / 删除 `.nr` 标记文件 + 同步内存去重缓存 (对照 app 端 `BookHelp.setRemoveSameTitle`)。
     *
     * 去重开启 = 删除标记文件; 关闭 = 创建空标记文件。
     * 原版 BookHelp.setRemoveSameTitle 除写标记文件外还同步 ContentProcessor.removeSameTitleCache
     * (add/remove fileName); KMP 下沉时只保留文件部分, 判据读的是内存 Set, 不同步则已缓存实例
     * (尤其 native 强引用 map) 永不感知新状态, 翻转后桌面/iOS/鸿蒙不生效。经
     * [registerRemoveSameTitleCache] 注册的实例缓存在这里同步; 未注册时降级为仅写文件。
     */
    fun setRemoveSameTitleMarker(book: Book, chapter: BookChapter, removeSameTitle: Boolean) {
        val storage = BookStorageProviders.get()
        val fileName = chapter.getFileName("nr")
        if (removeSameTitle) {
            storage.deleteCacheFile(book, fileName)
        } else {
            storage.createCacheFile(book, fileName)
        }
        // 同步内存去重缓存 (对照 app 端 BookHelp.setRemoveSameTitle 的 cache.remove/add)
        removeSameTitleCacheRegistry[book.name + book.origin]?.let { cache ->
            if (removeSameTitle) cache.remove(fileName) else cache.add(fileName)
        }
    }

    /**
     * 该书去重内存缓存是否已含该章文件名 (对照 app 端 `ContentProcessor.removeSameTitleCache.contains`)。
     * 实例未入注册表时按未缓存处理。
     */
    fun isRemoveSameTitleCached(book: Book, chapter: BookChapter): Boolean =
        removeSameTitleCacheRegistry[book.name + book.origin]
            ?.contains(chapter.getFileName("nr")) == true

    /** 解析和分页在锁外完成。标题和正文只提交给原来的正式章节。 */
    suspend fun saveContentIfCurrentSource(
        bookSource: BookSource,
        book: Book,
        chapter: BookChapter,
        content: String,
        originalTitle: String,
        needSave: Boolean,
    ) {
        if (book.isNotShelf || bookSource.bookSourceUrl != book.origin) return
        if (!needSave && chapter.title == originalTitle) return
        BookSessionStore.withCatalogWrite(book.bookUrl) {
            val current = shelfChapter(book, chapter) ?: return@withCatalogWrite
            currentCoroutineContext().ensureActive()
            if (current.title == originalTitle && chapter.title != originalTitle) {
                AppDbProviders.get().bookChapterDao.upTitle(book.bookUrl, current.url, chapter.title)
                current.title = chapter.title
            }
            if (needSave) {
                BookHelpProviders.get().saveContent(bookSource, book, current, content)
            }
        }
    }

    /** 正文落盘后的既有保存通知；调用方持书址锁时不得调用。 */
    fun notifyContentSaved(book: Book, chapter: BookChapter) {
        val storage = BookStorageProviders.get()
        if (storage.hasContent(book, chapter)) postEvent(EventBus.SAVE_CONTENT, Pair(book, chapter))
    }

    /** 保存章节正文并通知阅读页 (对照 app 端 `BookHelp.saveContent`)。 */
    fun saveContent(book: Book, chapter: BookChapter, content: String) {
        BookStorageProviders.get().saveText(book, chapter, content)
        notifyContentSaved(book, chapter)
    }

    /**
     * 读取章节正文 (对照 app 端 `BookHelp.getContent`)。
     *
     * 委托已注册存储的 [BookStorage.getContent] 统一读取。
     */
    fun getContent(book: Book, chapter: BookChapter): String? =
        BookStorageProviders.get().getContent(book, chapter)

    /** Web 和 RSS 共用。试读直接解析，正式章刷新只在书址锁内清理已确认的缓存。 */
    suspend fun getContentAwait(
        bookSource: BookSource?,
        book: Book,
        chapter: BookChapter,
        refresh: Boolean = false,
        nextUrlProvider: suspend () -> String? = { null },
    ): String {
        return withContext(IoDispatcher) {
            if (book.isLocal) return@withContext getContent(book, chapter) ?: error("无法读取本地章节")
            val cached = if (book.isNotShelf) {
                null
            } else {
                BookSessionStore.withCatalogWrite(book.bookUrl) {
                    val current = checkNotNull(shelfChapter(book, chapter)) { "书籍来源或章节已变更" }
                    if (refresh) {
                        if (current.resourceUrl != null) {
                            AppDbProviders.get().bookChapterDao.upResourceUrl(
                                book.bookUrl, current.url, null, book.origin,
                            )
                        }
                        BookStorageProviders.get().delContent(book, current)
                        null
                    } else {
                        getContent(book, current)
                    }
                }
            }
            if (cached != null) return@withContext cached
            if (refresh) {
                chapter.resourceUrl = null
                book.tocHtml = null
            }
            WebBook.getContentAwait(
                bookSource = checkNotNull(bookSource) { "书源不存在" },
                book = book,
                bookChapter = chapter,
                nextChapterUrl = nextUrlProvider(),
            )
        }
    }

    /**
     * 在线 TXT 章节字数统计并写库 (对照 app 端 `BookHelp.saveText` 后半段)。
     *
     * 用 [runBlockingInScope]: Room KMP 禁止非 suspend 查询, 而调用方 saveText
     * 不能改 suspend (BookStorage 同步接口); 全部调用方均在 IO 协程内。
     */
    fun upWordCount(book: Book, chapter: BookChapter, content: String) {
        if (!book.isOnLineTxt || !AppConfigProviders.get().tocCountWords) return
        val wordCount = StringUtils.wordCountFormat(content.stripInlineAnnotations().length)
        chapter.wordCount = wordCount
        runBlockingInScope(EmptyCoroutineContext) {
            AppDbProviders.get().bookChapterDao.upWordCount(
                chapter.bookUrl, chapter.url, wordCount, book.origin,
            )
        }
    }

    /** 阅读时按需统计本地 EPUB 章节的可见文本字数并更新目录。 */
    suspend fun upEpubWordCount(book: Book, chapter: BookChapter, content: String) {
        if (!book.isEpub || chapter.isVolume || !AppConfigProviders.get().tocCountWords) return
        if (content.startsWith(FileBook.CONTENT_ERROR_PREFIX) || !chapter.wordCount.isNullOrEmpty()) return
        val wordCount = StringUtils.wordCountFormat(
            Ksoup.parse(content.stripInlineAnnotations()).text().length
        )
        chapter.wordCount = wordCount
        BookSessionStore.withCatalogWrite(book.bookUrl) {
            AppDbProviders.get().bookChapterDao.upWordCount(
                chapter.bookUrl, chapter.url, wordCount, book.origin,
            )
            BookSessionStore.publishChapterWordCount(book, chapter, wordCount)
        }
    }

    /** hasContent 前置分支: 本地 txt / 卷宗章节直接视为已缓存, 不查文件 (对照 app 端 BookHelp.hasContent)。 */
    fun shouldSkipHasContent(book: Book, bookChapter: BookChapter): Boolean =
        book.isLocalTxt ||
            (bookChapter.isVolume && bookChapter.url.startsWith(bookChapter.title))

    /**
     * getChapterFiles 前置分支: 在线试读以及本地音视频书无章节缓存文件。
     *
     * 本地 txt 不短路, 需列出 `.nr` 等缓存文件供 upRemoveSameTitle 收集去重标记;
     * 正式在架线上音视频书不短路: 章节媒体/歌词缓存就在缓存目录顶层 (目录刷新时需要
     * 列出它们做迁移与孤儿清理)。
     */
    fun shouldSkipChapterFiles(book: Book): Boolean =
        book.isOnlineTrial || (book.isLocal && book.isMediaBook)

    /**
     * 章节媒体本体已缓存 (白名单后缀 + 同章节 base name); 歌词单独不算已缓存。
     *
     * 只对在架线上音视频书生效, 其他书恒为 false (正文缓存判定不受影响)。
     * 委托已注册存储的 [BookStorage.hasChapterMediaCache] 统一探测。
     */
    fun hasChapterMediaCache(book: Book, chapter: BookChapter): Boolean =
        BookStorageProviders.get().hasChapterMediaCache(book, chapter)

    /** 删除单章缓存: 正文 + (在架线上音视频书) 媒体本体与歌词; 在线试读不删正式缓存, 源文件/封面不在此列。 */
    fun delChapterCache(book: Book, chapter: BookChapter) {
        if (book.isOnlineTrial) return
        val storage = BookStorageProviders.get()
        storage.deleteCacheFile(book, chapter.getFileName())
        if (!isChapterMediaBook(book)) return
        chapterCacheSuffixes.forEach { storage.deleteCacheFile(book, chapter.getFileName(it)) }
    }

    /** updateCacheFolder 前置比较: getFolderNameNoCache 相同则无需重命名 (对照 app 端 BookHelp.updateCacheFolder)。 */
    fun shouldUpdateCacheFolder(oldBook: Book, newBook: Book): Boolean =
        oldBook.getFolderNameNoCache() != newBook.getFolderNameNoCache()

    /**
     * 格式化作者 (对照 app 端 `BookHelp.formatBookAuthor`)。
     *
     * 原实现在 [BookHelpLogic] (jvmAndAndroidMain), 因 [BookNameAuthorAnalyzer] 下沉
     * commonMain 需复用, 移到本类; BookHelpLogic 同名方法改为委托。
     */
    fun formatBookAuthor(author: String): String {
        return author
            .replace(AppPattern.authorRegex, "")
            .trim()
    }
}
