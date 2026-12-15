package io.legado.app.api.controller

import io.legado.app.api.ReturnData
import io.legado.app.api.controller.BookController.getImg
import io.legado.app.api.controller.ReadBookStateProviders.getOrNull
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.readSnapshot
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.getRealBookSort
import io.legado.app.data.entities.sortedByBookSort
import io.legado.app.exception.InvalidBooksDirException
import io.legado.app.help.CacheManager
import io.legado.app.help.JsExtensionsPlatform
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.addType
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.removeType
import io.legado.app.help.book.toggleBookshelfCore
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.fileBook.FileBookProviders
import io.legado.app.model.session.BookSessionState
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.toJsonElement
import io.legado.app.utils.isSecurityException
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.collections.getOrNull
import kotlin.concurrent.Volatile
import kotlin.text.getOrNull

/**
 * 书籍 Web 接口 (shared commonMain 下沉版)。
 *
 * 原 app 端实现 13 个方法, 其中 11 个纯业务方法下沉本文件, 2 个图片方法
 * (getCover/getImg) 依赖 android.graphics.Bitmap + Glide/ImageProvider (Android-only),
 * 通过 [ImageControllerProvider] 接口注入, 由 app 端注册 actual 实现, shared 端仅做委托。
 *
 * 下沉模式参考 [BookSourceController]:
 * - `appDb.bookDao` / `appDb.bookGroupDao` / `appDb.bookChapterDao` / `appDb.bookSourceDao`
 *   → `AppDbProviders.get().bookDao` 等 (DAO 已下沉 commonMain)
 * - `AppConfig.bookshelfSort` → `AppConfigProviders.get().bookshelfSort`
 * - 目录复用书籍会话，正文由 [BookHelpShared] 按书源和章址读取。
 * - `ContentProcessor.get(name, origin).getContent(..., includeTitle = false)`
 *   → `ContentProcessorProviders.get().getContent(book, chapter, content, includeTitle, useReplace)`
 *   (ContentProcessorAccessor 新增 includeTitle 重载, 由各平台 actual 透传)
 * - 仅正式书的进度需要上传，试读进度跟随会话。
 * - `FileBook.getChapterList` / `FileBook.importLocalFile` → 直接调用 (object FileBook 已下沉)
 * - `FileBook.saveBookFile(File(fileData).inputStream(), fileName)`
 *   → `FileBookProviders.get().saveBookFileFromPath(fileData, fileName)`
 *   (FileBookAccessor 新增 saveBookFileFromPath 重载, commonMain 无法直接 File.inputStream())
 * - `CacheManager.put/delete/get` → 直接调用 (已下沉)
 * - 书架排序 → 复用 `sortedByBookSort` / `BookGroup.getRealBookSort` (已下沉 commonMain)
 * - Web 收藏与清理按书址、来源和在架身份核对，进度由共享阅读实例接收。
 *
 * 消费方 import 不变。
 */
object BookController {

    /** 不同 HTTP 请求复用同一个绑定。收藏或取消时只释放 Web 的持有关系。 */
    private data class WebPreview(val key: BookContentKey)

    private fun preview(key: BookContentKey): BookSessionState? =
        BookSessionStore.current(WebPreview(key))?.current?.takeIf {
            it.key == key && it.ready && !it.inBookshelf
        }

    /*
    * 分组号及名称
     */
    suspend fun groups(): ReturnData {
        val returnData = ReturnData()
        return returnData.setData(AppDbProviders.get().bookGroupDao.all())
    }

    /**
     * 通过group id获取书籍
     *
     * 空分组返回空数组而非 setErrorMsg: 「这个分组一本书都没有」不是错误, 报错会让 web 端
     * 弹红色 toast 并停在上一个分组的列表上 (原 app 端返回 "未找到", 前端只好去 includes 匹配文案)。
     */
    suspend fun getBooks(parameters: Map<String, List<String>>): ReturnData {
        val groupId = parameters["groupId"]?.firstOrNull()?.toLong()
        val appDb = AppDbProviders.get()
        val bookshelfSort = AppConfigProviders.get().bookshelfSort
        val books = if (groupId == null) {
            appDb.bookDao.all().filterNot { (it.type and BookType.notShelf) > 0 }
        } else {
            appDb.bookDao.flowByGroup(groupId).first()
        }
        val bookSort = if (groupId == null) {
            bookshelfSort
        } else {
            appDb.bookGroupDao.getByID(groupId)?.getRealBookSort(bookshelfSort) ?: bookshelfSort
        }
        return ReturnData().setData(books.sortedByBookSort(bookSort))
    }

    /**
     * 获取封面
     *
     * 依赖 android.graphics.Bitmap + Glide (ImageLoader.loadBitmap), 通过
     * [ImageControllerProvider] 注入由 app 端 actual 实现, 本方法仅做参数解析与委托。
     *
     * 原版失败时回退默认封面并 setData 成功 (web 端封面加载失败也能显示默认图);
     * 默认封面位图经 [ImageControllerProvider.defaultCoverBytes] 取内置兜底封面字节。
     */
    suspend fun getCover(parameters: Map<String, List<String>>): ReturnData {
        val returnData = ReturnData()
        val coverPath = parameters["path"]?.firstOrNull()
        val bytes = ImageControllerProviders.get().getCover(coverPath)
        if (bytes != null) {
            returnData.setData(bytes)
        } else {
            // 原版 BookController.getCover 失败时回退默认封面 (对照 archive:76-95, 失败分支
            // 试 defaultCoverBitmap/内置图后 setData 成功); 默认封面字节经 provider 注入
            // (composeResources 归 :ui, 见 ImageControllerProvider.defaultCoverBytes)
            val defaultBytes = try {
                ImageControllerProviders.get().defaultCoverBytes()
            } catch (e: Exception) {
                null
            }
            if (defaultBytes != null) {
                returnData.setData(defaultBytes)
            } else {
                returnData.setErrorMsg("getCover error")
            }
        }
        return returnData
    }

    /** 已接纳的快照包括“书源已删除”的 null，只有没有会话时才另查。 */
    /** 图片使用本次请求对应的书和书源，平台只负责下载和解码。 */
    suspend fun getImg(parameters: Map<String, List<String>>): ReturnData {
        val returnData = ReturnData()
        val bookUrl = parameters["url"]?.firstOrNull()
            ?: return returnData.setErrorMsg("bookUrl为空")
        val src = parameters["path"]?.firstOrNull()
            ?: return returnData.setErrorMsg("图片链接为空")
        val width = parameters["width"]?.firstOrNull()?.toIntOrNull() ?: 640
        val origin = parameters["origin"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        val db = AppDbProviders.get()
        val stored = db.bookDao.getBook(bookUrl)?.takeIf { !it.isNotShelf }
        if (stored != null && origin != null && stored.origin != origin) {
            return returnData.setErrorMsg("书籍或来源已变更")
        }
        val key = origin?.let { BookContentKey(bookUrl, it) }
        val state = key?.let(::preview)
        val book = stored
            ?: state?.book?.sessionCopy() ?: return returnData.setErrorMsg("书籍或来源已变更")
        val bytes = try {
            ImageControllerProviders.get().getImg(book, SourceHelp.sourceFor(book), src, width)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return returnData.setErrorMsg(e.message ?: "获取图片失败")
        }
        return if (bytes != null) {
            returnData.setData(bytes)
        } else {
            returnData.setErrorMsg("getImg error")
        }
    }

    suspend fun refreshToc(parameters: Map<String, List<String>>): ReturnData =
        loadWebCatalog(parameters, refresh = true)

    suspend fun getChapterList(parameters: Map<String, List<String>>): ReturnData =
        loadWebCatalog(parameters, refresh = false)

    private suspend fun loadWebCatalog(parameters: Map<String, List<String>>, refresh: Boolean): ReturnData {
        val bookUrl = parameters["url"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return ReturnData().setErrorMsg("参数url不能为空，请指定书籍地址")
        val origin = parameters["origin"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        return try {
            val db = AppDbProviders.get()
            val stored = db.bookDao.getBook(bookUrl)?.takeIf { !it.isNotShelf }
            check(stored == null || origin == null || stored.origin == origin) {
                "同书址已属于另一来源，请显式换源"
            }
            val book = stored ?: run {
                val source = if (origin == null) resolveSourceByUniqueLongestPrefix(bookUrl).getOrThrow()
                else checkNotNull(db.bookSourceDao.getBookSource(origin)) { "未找到对应书源，请换源" }
                Book(
                    bookUrl = bookUrl,
                    origin = source.bookSourceUrl,
                    originName = parameters["originName"]?.firstOrNull() ?: source.bookSourceName,
                    name = parameters["name"]?.firstOrNull().orEmpty(),
                    author = parameters["author"]?.firstOrNull().orEmpty(),
                    tocUrl = parameters["tocUrl"]?.firstOrNull().orEmpty(),
                    type = parameters["type"]?.firstOrNull()?.toIntOrNull() ?: BookType.text,
                    coverUrl = parameters["coverUrl"]?.firstOrNull(),
                    intro = parameters["intro"]?.firstOrNull(),
                    kind = parameters["kind"]?.firstOrNull(),
                    wordCount = parameters["wordCount"]?.firstOrNull(),
                    variable = parameters["variable"]?.firstOrNull(),
                ).apply { addType(BookType.notShelf) }
            }
            val ref = BookRef.Stored(book)
            val key = BookContentKey(bookUrl, book.origin)
            val chapters = BookSessionStore.withBook(ref) { session ->
                when {
                    !refresh -> session.awaitLoaded()
                    session.current.ready -> session.refreshToc(runPreUpdateJs = false)
                    else -> session.refreshBook(runPreUpdateJs = false, forceMediaDirReload = true)
                }
                val state = session.current
                check(state.key == key && state.ready && state.chapters.isNotEmpty()) {
                    "书籍或来源已变更，请重新加载目录"
                }
                if (!state.inBookshelf) BookSessionStore.bind(WebPreview(key), ref)
                state.chapters
            }
            ReturnData().setData(chapters)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ReturnData().setErrorMsg(e.message ?: "加载目录失败")
        }
    }

    private suspend fun resolveSourceByUniqueLongestPrefix(bookUrl: String): Result<BookSource> {
        val matches = AppDbProviders.get().bookSourceDao.all()
            .filter { it.bookSourceUrl.isNotEmpty() && bookUrl.startsWith(it.bookSourceUrl) }
        if (matches.isEmpty()) return Result.failure(IllegalStateException("无法根据书籍地址确定书源，请传 origin"))
        val longest = matches.maxOf { it.bookSourceUrl.length }
        val best = matches.filter { it.bookSourceUrl.length == longest }
        return if (best.size == 1) Result.success(best.single())
        else Result.failure(IllegalStateException("书籍地址匹配到多个同长度书源，请明确传 origin"))
    }

    /** 已知章址时，旧序号只作定位提示。没有章址的请求才按序号读取。 */
    private fun BookSessionState.chapter(index: Int, url: String?): BookChapter? {
        val atIndex = chapters.getOrNull(index)
        return if (url == null || atIndex?.url == url) atIndex else chapters.firstOrNull { it.url == url }
    }

    private fun BookSessionState.nextChapterUrl(url: String): String? {
        val index = chapters.indexOfFirst { it.url == url }
        return if (index >= 0) chapters.getOrNull(index + 1)?.url else null
    }

    suspend fun getBookContent(parameters: Map<String, List<String>>): ReturnData {
        val bookUrl = parameters["url"]?.firstOrNull()
        val index = parameters["index"]?.firstOrNull()?.toIntOrNull()
        val returnData = ReturnData()
        if (bookUrl.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url不能为空，请指定书籍地址")
        }
        if (index == null) {
            return returnData.setErrorMsg("参数index不能为空, 请指定目录序号")
        }
        val db = AppDbProviders.get()
        val requestedOrigin = parameters["origin"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        val chapterUrl = parameters["chapterUrl"]?.firstOrNull()
        val key = requestedOrigin?.let { BookContentKey(bookUrl, it) }
        val trial = key?.let(::preview)
        val (book, chapter) = db.readSnapshot {
            val current = bookDao.getBook(bookUrl)?.takeIf { !it.isNotShelf }
            if (current == null) {
                return@readSnapshot trial?.chapter(index, chapterUrl)?.let {
                    trial.book.sessionCopy() to it.copy()
                }
            }
            if (requestedOrigin != null && current.origin != requestedOrigin) {
                return@readSnapshot null
            }
            val selected = if (chapterUrl != null) bookChapterDao.getChapterByUrl(bookUrl, chapterUrl)
            else bookChapterDao.getChapter(bookUrl, index)
            selected?.let { current to it }
        } ?: return returnData.setErrorMsg("书籍或章节已变更，请重新加载目录")
        val refresh = parameters["refresh"]?.firstOrNull()?.toBoolean() == true ||
            parameters["reParse"]?.firstOrNull()?.toBoolean() == true
        val bookSource = SourceHelp.sourceFor(book)
        try {
            val content = BookHelpShared.getContentAwait(bookSource, book, chapter, refresh) {
                if (book.isNotShelf) key?.let(::preview)?.nextChapterUrl(chapter.url) else null
            }
            val processed = ContentProcessorProviders.get().getContent(
                book, chapter, content, includeTitle = false, useReplace = true,
            ).toString()
            val current = if (book.isNotShelf) {
                key?.let(::preview)?.chapter(chapter.index, chapter.url) != null && db.readSnapshot {
                    val row = bookDao.getBook(bookUrl)
                    row == null || row.isNotShelf
                }
            } else db.readSnapshot {
                val row = bookDao.getBook(bookUrl)
                row != null && !row.isNotShelf && row.origin == book.origin &&
                    bookChapterDao.getChapterByUrl(bookUrl, chapter.url) != null
            }
            if (!current) return returnData.setErrorMsg("书籍或章节已变更，请重新加载目录")
            returnData.setData(transformProxyImagesIfNeeded(processed, book, bookSource))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            returnData.setErrorMsg(e.stackTraceStr)
        }
        return returnData
    }

    private val imgTagRegex = Regex("""<img[^>]*\ssrc=['"]([^'"]*(?:['"][^>]+\})?)['"][^>]*>""", RegexOption.IGNORE_CASE)
    private val mdImgRegex = Regex("""(!\[[^\]]*\]\()([^\)\s]+)(\))""")
    private val legadoUrlParamRegex = Regex(""",\s*\{""")

    /**
     * 在输出给 Web 前端前，动态转换需要解密或中转的图片为相对代理路径 `/image?path=...&url=...&origin=...`。
     * 底层数据库和文件缓存仍保持纯净原始文本，不污染持久化缓存。
     */
    private fun transformProxyImagesIfNeeded(
        content: String,
        book: Book,
        bookSource: BookSource?,
    ): String {
        if (content.isBlank()) return content

        val hasImageDecode = !bookSource?.contentRule?.imageDecode.isNullOrBlank()
        val hasLegadoUrl = content.contains(",{") || content.contains(", {")

        if (!hasImageDecode && !hasLegadoUrl) {
            return content
        }

        val encodedOrigin = JsExtensionsPlatform.urlEncode(book.origin, "UTF-8")
        fun toProxyUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.startsWith("/image?") ||
                trimmed.startsWith("data:") ||
                trimmed.startsWith("blob:")
            ) {
                return trimmed
            }
            val isLegado = legadoUrlParamRegex.containsMatchIn(trimmed)
            if (!hasImageDecode && !isLegado) {
                return trimmed
            }
            val encodedPath = JsExtensionsPlatform.urlEncode(trimmed, "UTF-8")
            val encodedUrl = JsExtensionsPlatform.urlEncode(book.bookUrl, "UTF-8")
            return "/image?path=$encodedPath&url=$encodedUrl&origin=$encodedOrigin"
        }

        // 1. 处理 HTML <img ... src="..."> 标签
        var result = imgTagRegex.replace(content) { matchResult ->
            val fullTag = matchResult.value
            val src = matchResult.groupValues[1]
            val proxySrc = toProxyUrl(src)
            if (proxySrc != src) {
                fullTag.replace(src, proxySrc)
            } else {
                fullTag
            }
        }

        // 2. 处理 Markdown ![alt](url) 语法
        result = mdImgRegex.replace(result) { matchResult ->
            val prefix = matchResult.groupValues[1]
            val src = matchResult.groupValues[2]
            val suffix = matchResult.groupValues[3]
            val proxySrc = toProxyUrl(src)
            "$prefix$proxySrc$suffix"
        }

        // 3. 处理漫画纯图片 URL 行
        result = result.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            if (isImageOrHttpLine(trimmed)) {
                toProxyUrl(trimmed)
            } else {
                line
            }
        }

        return result
    }

    private fun isImageOrHttpLine(line: String): Boolean {
        if (line.isBlank()) return false
        if (line.startsWith("/image?")) return false
        if (line.startsWith("http://", ignoreCase = true) ||
            line.startsWith("https://", ignoreCase = true) ||
            line.startsWith("//")
        ) {
            return true
        }
        val clean = line.substringBefore(",{").trim()
        return clean.endsWith(".jpg", ignoreCase = true) ||
               clean.endsWith(".jpeg", ignoreCase = true) ||
               clean.endsWith(".png", ignoreCase = true) ||
               clean.endsWith(".gif", ignoreCase = true) ||
               clean.endsWith(".webp", ignoreCase = true) ||
               clean.endsWith(".bmp", ignoreCase = true) ||
               clean.endsWith(".avif", ignoreCase = true)
    }

    /** 收藏一次性保存已接纳的书、目录和试读位置。其他分组的正式书不受页面快照影响。 */
    suspend fun saveBook(postData: String?): ReturnData {
        val book = GSON.fromJsonObject<Book>(postData).getOrNull()
            ?: return ReturnData().setErrorMsg("格式不对")
        val key = BookContentKey(book.bookUrl, book.origin)
        val db = AppDbProviders.get()
        val outcome = try {
            BookSessionStore.withCatalogWrite(book.bookUrl) {
                val trial = preview(key)
                val trialChapters = trial?.chapters
                val saved = db.runInTransactionSuspending {
                    val existing = db.bookDao.getBook(book.bookUrl)
                    check(existing == null || existing.isNotShelf || existing.origin == book.origin) {
                        "同书址已属于另一来源"
                    }
                    if (existing != null && !existing.isNotShelf) return@runInTransactionSuspending null
                    val candidate = trial?.book?.sessionCopy() ?: book
                    BookChapterLoader.checkShelfName(book.bookUrl, candidate)
                    candidate.removeType(BookType.notShelf)
                    if (existing == null) db.bookDao.insert(candidate) else db.bookDao.update(candidate)
                    if (trialChapters != null) {
                        if (existing != null) db.bookChapterDao.delByBook(book.bookUrl)
                        if (trialChapters.isNotEmpty()) {
                            db.bookChapterDao.insert(*trialChapters.toTypedArray())
                        }
                    }
                    candidate
                }
                saved to (if (saved != null) trialChapters else null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ReturnData().setErrorMsg(e.message ?: "放入书架失败")
        }
        val savedBook = outcome.first
        if (savedBook != null) BookSessionStore.shelfChanged(savedBook, outcome.second, true)
        BookSessionStore.release(WebPreview(key))
        if (savedBook != null) ChapterProgressStore.uploadAwait(savedBook.bookUrl)
        return ReturnData().setData("")
    }

    /** 取消试读只放开网页持有的会话，即使此时应用已经收藏了该书。 */
    suspend fun deleteBook(postData: String?): ReturnData {
        val input = GSON.fromJsonObject<JsonObject>(postData).getOrNull()
            ?: return ReturnData().setErrorMsg("格式不对")
        val book = runCatching { GSON.decodeFromJsonElement<Book>(input) }.getOrNull()
            ?: return ReturnData().setErrorMsg("格式不对")
        val owner = WebPreview(BookContentKey(book.bookUrl, book.origin))
        if ((input["isSeachBook"] as? JsonPrimitive)?.booleanOrNull == true || book.isNotShelf) {
            BookSessionStore.release(owner)
            return ReturnData().setData("")
        }
        if (book.toggleBookshelfCore(inBookshelf = true) == false) {
            return ReturnData().setErrorMsg("书籍已移除或归属已改变")
        }
        BookSessionStore.release(owner)
        ReadBookStateProviders.getOrNull()?.clearCurrentBook(book)
        return ReturnData().setData("")
    }

    private data class AcceptedProgress(
        val book: Book,
        val progress: BookProgress,
        val chapterUrl: String,
        val fresh: Boolean,
    )

    private fun acceptedProgressData(
        progress: BookProgress,
        bookUrl: String,
        origin: String,
        chapterUrl: String,
    ): JsonObject = JsonObject(
        progress.toJsonElement().jsonObject + mapOf(
            "bookUrl" to JsonPrimitive(bookUrl),
            "origin" to JsonPrimitive(origin),
            "chapterUrl" to JsonPrimitive(chapterUrl),
        )
    )

    /** Web 请求先提交进度，较旧 durChapterTime 不覆盖已接纳进度。 */
    suspend fun saveBookProgress(postData: String?): ReturnData {
        val input = GSON.fromJsonObject<JsonObject>(postData).getOrNull()
            ?: return ReturnData().setErrorMsg("格式不对")
        val progress = runCatching { GSON.decodeFromJsonElement<BookProgress>(input) }
            .getOrNull() ?: return ReturnData().setErrorMsg("格式不对")
        fun field(key: String) = (input[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val bookUrl = field("bookUrl")
        val origin = field("origin")
        val chapterUrl = field("chapterUrl")
        if (bookUrl.isNullOrBlank() || origin.isNullOrBlank() || chapterUrl.isNullOrBlank()) {
            return ReturnData().setErrorMsg("缺少书址、书源或章址，请刷新网页")
        }
        val db = AppDbProviders.get()
        val key = BookContentKey(bookUrl, origin)
        val outcome = BookSessionStore.withCatalogWrite(bookUrl) {
            val trial = preview(key)
            val formal = db.bookDao.getBook(bookUrl)?.takeIf { !it.isNotShelf }
            if (trial != null && formal == null) {
                val chapter = trial.chapter(progress.durChapterIndex, chapterUrl)
                    ?: return@withCatalogWrite null
                val current = trial.book
                if (progress.durChapterTime < current.durChapterTime) {
                    val currentChapter = trial.chapters.firstOrNull { it.index == current.durChapterIndex }
                    return@withCatalogWrite AcceptedProgress(
                        current,
                        BookProgress(current),
                        currentChapter?.url ?: chapterUrl,
                        false,
                    )
                }
                val book = current.sessionCopy().apply {
                    durChapterIndex = chapter.index
                    durChapterTitle = chapter.title
                    durChapterPos = progress.durChapterPos
                    durChapterTime = progress.durChapterTime
                }
                return@withCatalogWrite AcceptedProgress(book, BookProgress(book), chapter.url, true)
            }
            db.runInTransactionSuspending {
                val book = db.bookDao.getBook(bookUrl)?.takeIf { !it.isNotShelf }
                    ?: return@runInTransactionSuspending null
                if (book.origin != origin) return@runInTransactionSuspending null
                val chapter = db.bookChapterDao.getChapterByUrl(bookUrl, chapterUrl)
                    ?: return@runInTransactionSuspending null
                if (progress.durChapterTime < book.durChapterTime) {
                    val currentChapter = db.bookChapterDao.getChapter(bookUrl, book.durChapterIndex)
                    return@runInTransactionSuspending AcceptedProgress(
                        book,
                        BookProgress(book),
                        currentChapter?.url ?: chapterUrl,
                        false,
                    )
                }
                db.bookDao.patchSyncedProgress(
                    bookUrl = bookUrl,
                    origin = origin,
                    index = chapter.index,
                    pos = progress.durChapterPos,
                    title = chapter.title,
                    time = progress.durChapterTime,
                    syncTime = book.syncTime,
                )
                AcceptedProgress(
                    book,
                    progress.copy(
                        name = book.name,
                        author = book.author,
                        durChapterIndex = chapter.index,
                        durChapterTitle = chapter.title,
                    ),
                    chapterUrl,
                    true,
                )
            }
        } ?: return ReturnData().setErrorMsg("书籍或章节已变更，请重新加载目录")
        if (outcome.fresh) {
            if (outcome.book.isNotShelf) {
                BookSessionStore.publishProgress(outcome.book, outcome.chapterUrl)
            } else {
                ChapterProgressStore.uploadAwait(outcome.book.bookUrl)
            }
        }
        ReadBookStateProviders.getOrNull()?.setWebBookProgress(outcome.book, outcome.progress)
        return ReturnData().setData(
            acceptedProgressData(outcome.progress, bookUrl, origin, outcome.chapterUrl)
        )
    }

    /**
     * 添加本地书籍 (网页"上传本地书籍" / WiFi 传书)。
     *
     * 失败原因直接写进响应体: 请求来自浏览器, 可能不在同一台设备上, 看不到应用的任何界面 ——
     * 响应体里的文字就是用户能拿到的全部信息, 必须直接说清去哪儿做什么。
     */
    fun addLocalBook(
        parameters: Map<String, List<String>>,
        files: Map<String, String>
    ): ReturnData {
        val returnData = ReturnData()
        val fileName = parameters["fileName"]?.firstOrNull()
            ?: return returnData.setErrorMsg("fileName 不能为空")
        val fileData = files["fileData"]
            ?: return returnData.setErrorMsg("fileData 不能为空")
        // 保存通道自身的两种不可用状态分别给可执行原因 (内部异常文字等于没说);
        // 导入阶段的异常仍按写盘失败口径归为一句
        val uri = kotlin.runCatching {
            // FileBook.saveBookFile(File(fileData).inputStream(), fileName) →
            // FileBookProviders.get().saveBookFileFromPath (commonMain 无法直接 File.inputStream())
            FileBookProviders.get().saveBookFileFromPath(fileData, fileName)
        }.getOrElse { e ->
            return returnData.setErrorMsg(
                when {
                    e is InvalidBooksDirException ->
                        "没有设置书籍保存位置，无法上传：请在装有本应用的设备上进入「其它设置 - 书籍保存位置」选定目录后重新上传"

                    e is UnsupportedOperationException ->
                        "本端不支持网页上传本地书籍：请在装有本应用的设备上导入本地书"

                    e.isSecurityException() -> "需重新设置书籍保存位置!"
                    else -> "保存书籍错误\n${e.message}"
                }
            )
        }
        kotlin.runCatching {
            FileBook.importLocalFile(uri)
        }.onFailure {
            return when {
                it.isSecurityException() -> returnData.setErrorMsg("需重新设置书籍保存位置!")
                else -> returnData.setErrorMsg("保存书籍错误\n${it.message}")
            }
        }
        return returnData.setData(true)
    }

    /**
     * 保存web阅读界面配置
     */
    fun saveWebReadConfig(postData: String?): ReturnData {
        val returnData = ReturnData()
        postData?.let {
            CacheManager.put("webReadConfig", postData)
        } ?: CacheManager.delete("webReadConfig")
        return returnData.setData("")
    }

    /**
     * 获取web阅读界面配置
     */
    fun getWebReadConfig(): ReturnData {
        val returnData = ReturnData()
        val data = CacheManager.get("webReadConfig")
            ?: return returnData.setErrorMsg("没有配置")
        return returnData.setData(data)
    }

}

/**
 * 图片 Web 接口跨平台 provider 契约 (getCover/getImg)。
 *
 * 原 app 端 BookController.getCover/getImg 依赖 android.graphics.Bitmap + Glide
 * (ImageLoader.loadBitmap) + ImageProvider, 均为 Android-only, 无法下沉 commonMain。
 * 本接口将这些 Android 专属实现抽象为 commonMain 可用的方法签名, 由 app 端
 * [io.legado.app.api.controller.BookControllerImageProviderImpl] 包装原 app 端逻辑,
 * 在 App.onCreate 经 [ImageControllerProviders.register] 注册。
 *
 * 模式参考 [io.legado.app.data.AppDbProviders] / [io.legado.app.help.book.BookHelpProviders]。
 */
interface ImageControllerProvider {

    /**
     * 获取封面图片字节流 (PNG), 对应原 app 端 BookController.getCover。
     *
     * @param coverPath 封面路径/URL (parameters["path"])
     * @return 图片字节流, null 表示获取失败 (调用方 setErrorMsg)
     */
    fun getCover(coverPath: String?): ByteArray?

    /** 书籍与书源由共享层按同一来源解析，平台不得再按书址覆盖。 */
    suspend fun getImg(book: Book, bookSource: BookSource?, src: String, width: Int): ByteArray?

    /**
     * 默认封面位图字节流 (内置兜底封面)。
     *
     * 原 BookController.getCover 直接经 composeResources 的 Res.readBytes 取内置封面;
     * 切分后 composeResources 归 :ui, :data 不引 compose, 故改为经本 provider 注入,
     * 由持有资源的宿主 (app/desktop) 实现, 未提供时返回 null (调用方 setErrorMsg)。
     */
    fun defaultCoverBytes(): ByteArray? = null
}

/**
 * [ImageControllerProvider] provider 容器。宿主启动早期注册一次。
 *
 * shared 内访问点用 `ImageControllerProviders.get().getCover(...)` 替代
 * 原 app 端 `BookController.getCover(...)` 内的 Glide 逻辑, 行为完全一致,
 * 仅多一层 provider 间接。
 */
object ImageControllerProviders {
    @Volatile
    private var impl: ImageControllerProvider? = null

    /** 宿主启动早期注册一次 (任何 BookController.getCover/getImg 调用之前)。 */
    fun register(impl: ImageControllerProvider) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): ImageControllerProvider = impl ?: error("ImageControllerProviders not registered")
}
