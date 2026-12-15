package io.legado.app.api.controller

import io.legado.app.api.ReturnData
import io.legado.app.api.controller.BookController.getImg
import io.legado.app.api.controller.ReadBookStateProviders.getOrNull
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.readSnapshot
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.getRealBookSort
import io.legado.app.data.entities.sortedByBookSort
import io.legado.app.exception.InvalidBooksDirException
import io.legado.app.help.CacheManager
import io.legado.app.help.JsExtensionsPlatform
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.BookHelpProviders
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.addType
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.removeType
import io.legado.app.help.book.toggleBookshelfCore
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.fileBook.FileBookProviders
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.isSecurityException
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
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
 * - `BookHelp.getContent` → `BookHelpProviders.get().getContent`
 * - `ContentProcessor.get(name, origin).getContent(..., includeTitle = false)`
 *   → `ContentProcessorProviders.get().getContent(book, chapter, content, includeTitle, useReplace)`
 *   (ContentProcessorAccessor 新增 includeTitle 重载, 由各平台 actual 透传)
 * - Web 进度提交后由 [ChapterProgressStore] 读取最新记录并上传。
 * - `FileBook.getChapterList` / `FileBook.importLocalFile` → 直接调用 (object FileBook 已下沉)
 * - `FileBook.saveBookFile(File(fileData).inputStream(), fileName)`
 *   → `FileBookProviders.get().saveBookFileFromPath(fileData, fileName)`
 *   (FileBookAccessor 新增 saveBookFileFromPath 重载, commonMain 无法直接 File.inputStream())
 * - `WebBook.getBookInfoAwait` / `getContentAwait` → 直接调用 (已下沉);
 *   目录拉取与提交统一走 [BookChapterLoader] (fetchCatalog / commitCatalog)
 * - `CacheManager.put/delete/get` → 直接调用 (已下沉)
 * - 书架排序 → 复用 `sortedByBookSort` / `BookGroup.getRealBookSort` (已下沉 commonMain)
 * - Web 收藏与清理按书址、来源和在架身份核对，进度由共享阅读实例接收。
 *
 * 消费方 import 不变。
 */
object BookController {

    /** 目录/书源切换串行化，防止同一 bookUrl 的并发请求交叉覆盖 Book 与 chapters。 */
    private val catalogMutationMutex = Mutex()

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

    /**
     * 获取正文图片
     *
     * 依赖 android.graphics.Bitmap + ImageProvider, 通过 [ImageControllerProvider]
     * 注入由 app 端 actual 实现 (内部缓存 book/bookSource 状态, 与原 app 端 getImg 一致)。
     */
    suspend fun getImg(parameters: Map<String, List<String>>): ReturnData {
        val returnData = ReturnData()
        val bookUrl = parameters["url"]?.firstOrNull()
            ?: return returnData.setErrorMsg("bookUrl为空")
        val src = parameters["path"]?.firstOrNull()
            ?: return returnData.setErrorMsg("图片链接为空")
        val width = parameters["width"]?.firstOrNull()?.toInt() ?: 640
        // provider 接口无法区分"查无此书"与"取图失败", 这里按原版口径先校验一次;
        // 与原版一样只在 bookUrl 变化时查库, 稳态无额外查询。
        if (lastImgBookUrl != bookUrl) {
            AppDbProviders.get().bookDao.getBook(bookUrl)
                ?: return returnData.setErrorMsg("bookUrl不对")
            lastImgBookUrl = bookUrl
        }
        val bytes = ImageControllerProviders.get().getImg(bookUrl, src, width)
        return if (bytes != null) {
            returnData.setData(bytes)
        } else {
            returnData.setErrorMsg("getImg error")
        }
    }

    /** [getImg] 上次校验通过的 bookUrl (对齐原版 BookController 的 bookUrl 缓存, 避免每张图查库)。 */
    private var lastImgBookUrl: String = ""

    /**
     * 更新目录
     */
    suspend fun refreshToc(parameters: Map<String, List<String>>): ReturnData =
        catalogMutationMutex.withLock {
            val returnData = ReturnData()
            try {
                val bookUrl = parameters["url"]?.firstOrNull()
                    ?: return@withLock returnData.setErrorMsg("参数url不能为空，请指定书籍地址")
                val bookDao = AppDbProviders.get().bookDao
                val oldBook = bookDao.getBook(bookUrl)
                val requestedOrigin =
                    parameters["origin"]?.firstOrNull()?.takeIf { it.isNotBlank() }
                if (oldBook != null && !oldBook.isNotShelf && requestedOrigin != null &&
                    oldBook.origin != requestedOrigin
                ) return@withLock returnData.setErrorMsg("同书址已属于另一来源，请先换源")
                val source = when {
                    oldBook?.isLocal == true -> null
                    requestedOrigin != null -> AppDbProviders.get().bookSourceDao.getBookSource(
                        requestedOrigin
                    )

                    oldBook != null -> AppDbProviders.get().bookSourceDao.getBookSource(oldBook.origin)
                    else -> resolveSourceByUniqueLongestPrefix(bookUrl).getOrElse {
                        return@withLock returnData.setErrorMsg(it.message ?: "无法唯一确定书源")
                    }
                }
                if (oldBook?.isLocal != true && source == null) {
                    return@withLock returnData.setErrorMsg("未找到对应书源,请换源")
                }

                val sourceChanged =
                    oldBook != null && source != null && oldBook.origin != source.bookSourceUrl
                val book = if (oldBook == null) {
                    Book(
                        bookUrl = bookUrl,
                        origin = source!!.bookSourceUrl,
                        originName = parameters["originName"]?.firstOrNull()
                            ?: source.bookSourceName,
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
                } else if (sourceChanged) {
                    val previous = oldBook
                    previous.copy(
                        origin = source.bookSourceUrl,
                        originName = parameters["originName"]?.firstOrNull()
                            ?: source.bookSourceName,
                        tocUrl = parameters["tocUrl"]?.firstOrNull().orEmpty(),
                        coverUrl = parameters["coverUrl"]?.firstOrNull() ?: previous.coverUrl,
                        intro = parameters["intro"]?.firstOrNull() ?: previous.intro,
                        kind = parameters["kind"]?.firstOrNull() ?: previous.kind,
                        wordCount = parameters["wordCount"]?.firstOrNull() ?: previous.wordCount,
                        variable = parameters["variable"]?.firstOrNull() ?: previous.variable,
                    )
                } else {
                    oldBook
                }

                val oldBookSnapshot = oldBook?.copy() ?: book.copy()
                var updateInfo = oldBook == null || sourceChanged
                if (source != null && book.tocUrl.isBlank()) {
                    WebBook.getBookInfoAwait(source, book)
                    // Web API 以请求 url 为稳定主键；书源详情规则不得在本次请求中悄然换主键。
                    book.bookUrl = bookUrl
                    updateInfo = true
                }
                val toc = BookChapterLoader.fetchCatalog(book, source)

                // Web 目录/临时记录统一交 commitCatalog: 事务内合并旧记录最新字段并按章址
                // 对齐进度; allowTemporary 支持尚未入架记录新建, 已入架沿用实际归属。
                val committed = BookChapterLoader.commitCatalog(
                    oldBook = oldBookSnapshot,
                    book = book,
                    chapters = toc,
                    updateInfo = updateInfo,
                    source = source,
                    allowTemporary = true,
                )
                // 指定来源变更的旧缓存只在统一提交成功后清理
                if (sourceChanged) BookStorageProviders.get().delContent(oldBook)
                return@withLock returnData.setData(committed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock returnData.setErrorMsg(e.message ?: "refresh toc error")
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

    /**
     * 获取目录
     */
    suspend fun getChapterList(parameters: Map<String, List<String>>): ReturnData {
        val bookUrl = parameters["url"]?.firstOrNull()
        val returnData = ReturnData()
        if (bookUrl.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url不能为空，请指定书籍地址")
        }
        val requestedOrigin = parameters["origin"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        val cached = catalogMutationMutex.withLock {
            AppDbProviders.get().readSnapshot {
                val book = bookDao.getBook(bookUrl)
                if (book == null || (requestedOrigin != null && book.origin != requestedOrigin)) null
                else bookChapterDao.getChapterList(bookUrl).takeIf { it.isNotEmpty() }
            }
        }
        return if (cached != null) returnData.setData(cached) else refreshToc(parameters)
    }

    /**
     * 获取正文
     */
    suspend fun getBookContent(parameters: Map<String, List<String>>): ReturnData =
        catalogMutationMutex.withLock { getBookContentLocked(parameters) }

    private suspend fun getBookContentLocked(parameters: Map<String, List<String>>): ReturnData {
        val bookUrl = parameters["url"]?.firstOrNull()
        val index = parameters["index"]?.firstOrNull()?.toInt()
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
        val (book, chapter) = db.readSnapshot {
            val current = bookDao.getBook(bookUrl) ?: return@readSnapshot null
            if (requestedOrigin != null && current.origin != requestedOrigin) return@readSnapshot null
            val selected = if (chapterUrl != null) bookChapterDao.getChapterByUrl(bookUrl, chapterUrl)
            else bookChapterDao.getChapter(bookUrl, index)
            selected?.let { current to it }
        } ?: return returnData.setErrorMsg("书籍或章节已变更，请重新加载目录")
        val refresh = parameters["refresh"]?.firstOrNull()?.toBoolean() == true ||
            parameters["reParse"]?.firstOrNull()?.toBoolean() == true
        if (refresh) {
            chapter.resourceUrl = null
            db.bookChapterDao.upResourceUrl(book.bookUrl, chapter.url, null, book.origin)
            BookStorageProviders.get().delContent(book, chapter)
        }
        var content: String? = if (refresh) null else BookHelpProviders.get().getContent(book, chapter)
        if (content == null && book.isLocal) {
            // 本地书 (txt/epub/cbz) 正文不经书源: 经 FileBook 处理器从原文件按章节
            // start/end 切读 (缓存层 BookStorage 只存网书缓存, 本地书无缓存条目)
            content = runCatching {
                FileBookProviders.get().getHandler(book).getContent(book, chapter)
            }.getOrElse { null }
        }
        if (content != null) {
            content = ContentProcessorProviders.get().getContent(
                book, chapter, content, includeTitle = false, useReplace = true
            ).toString()
            val bookSource = if (!book.isLocal) {
                AppDbProviders.get().bookSourceDao.getBookSource(book.origin)
            } else null
            return returnData.setData(transformProxyImagesIfNeeded(content, book, bookSource))
        }
        val bookSource = AppDbProviders.get().bookSourceDao.getBookSource(book.origin)
            ?: return returnData.setErrorMsg("未找到书源")
        try {
            content = WebBook.getContentAwait(bookSource, book, chapter).let {
                ContentProcessorProviders.get().getContent(
                    book, chapter, it, includeTitle = false, useReplace = true
                ).toString()
            }
            returnData.setData(transformProxyImagesIfNeeded(content, book, bookSource))
        } catch (e: Exception) {
            returnData.setErrorMsg(e.stackTraceStr)
        }
        return returnData
    }

    private val imgTagRegex = Regex("""<img[^>]*\ssrc=['"]([^'"]*(?:['"][^>]+\})?)['"][^>]*>""", RegexOption.IGNORE_CASE)
    private val mdImgRegex = Regex("""(!\[[^\]]*\]\()([^\)\s]+)(\))""")
    private val legadoUrlParamRegex = Regex(""",\s*\{""")

    /**
     * 在输出给 Web 前端前，动态转换需要解密或中转的图片为相对代理路径 `/image?path=...&url=...`。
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
            return "/image?path=$encodedPath&url=$encodedUrl"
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

    /** 搜索对象可能只带部分字段，目录、进度及阅读配置沿用已抓取的临时记录。 */
    private fun Book.mergeSearchInfo(book: Book) = copy(
        name = book.name.ifBlank { name },
        author = book.author.ifBlank { author },
        originName = book.originName.ifBlank { originName },
        tocUrl = book.tocUrl.ifBlank { tocUrl },
        kind = book.kind ?: kind,
        coverUrl = book.coverUrl ?: coverUrl,
        intro = book.intro ?: intro,
        wordCount = book.wordCount ?: wordCount,
        variable = book.variable ?: variable,
        latestChapterTitle = book.latestChapterTitle ?: latestChapterTitle,
        originOrder = book.originOrder.takeIf { it != 0 } ?: originOrder,
    )

    /** 同一本书可能已从其他分组入架，搜索页快照不得覆盖正式记录。 */
    suspend fun saveBook(postData: String?): ReturnData {
        val book = GSON.fromJsonObject<Book>(postData).getOrNull()
            ?: return ReturnData().setErrorMsg("格式不对")
        val db = AppDbProviders.get()
        val accepted = try {
            BookSessionStore.withCatalogWrite(book.bookUrl) {
                val saved = db.runInTransactionSuspending {
                    val existing = db.bookDao.getBook(book.bookUrl)
                    check(existing == null || book.origin.isBlank() || existing.origin == book.origin) {
                        "同书址已属于另一来源"
                    }
                    if (existing != null && !existing.isNotShelf) return@runInTransactionSuspending null
                    val candidate = existing?.mergeSearchInfo(book) ?: book
                    BookChapterLoader.checkShelfName(book.bookUrl, candidate)
                    candidate.removeType(BookType.notShelf)
                    if (existing == null) db.bookDao.insert(candidate) else db.bookDao.update(candidate)
                    candidate
                }
                if (saved != null) BookSessionStore.shelfChanged(saved, null, true)
                saved
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ReturnData().setErrorMsg(e.message ?: "放入书架失败")
        }
        if (accepted != null) ChapterProgressStore.uploadAwait(accepted.bookUrl)
        return ReturnData().setData("")
    }

    /** 取消试读只清临时记录。页面打开后已入架、换源或下架时不清理其他目标。 */
    suspend fun deleteBook(postData: String?): ReturnData {
        val input = GSON.fromJsonObject<JsonObject>(postData).getOrNull()
            ?: return ReturnData().setErrorMsg("格式不对")
        val book = runCatching { GSON.decodeFromJsonElement<Book>(input) }.getOrNull()
            ?: return ReturnData().setErrorMsg("格式不对")
        if ((input["isSeachBook"] as? JsonPrimitive)?.booleanOrNull == true) book.addType(BookType.notShelf)
        if (book.toggleBookshelfCore(inBookshelf = true) == false) {
            return ReturnData().setErrorMsg("书籍已移除或归属已改变")
        }
        if (!book.isNotShelf) ReadBookStateProviders.getOrNull()?.clearCurrentBook(book)
        return ReturnData().setData("")
    }

    /** Web 请求先提交进度。后到的翻页可立即写入，旧上传返回时只更新同步时间。 */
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
        val (saved, accepted) = db.runInTransactionSuspending {
            val book = db.bookDao.getBook(bookUrl) ?: return@runInTransactionSuspending null
            if (book.origin != origin || book.name != progress.name || book.author != progress.author) {
                return@runInTransactionSuspending null
            }
            val chapter = db.bookChapterDao.getChapterByUrl(bookUrl, chapterUrl)
                ?: return@runInTransactionSuspending null
            db.bookDao.patchSyncedProgress(
                bookUrl = bookUrl,
                origin = origin,
                index = chapter.index,
                pos = progress.durChapterPos,
                title = chapter.title,
                time = progress.durChapterTime,
                syncTime = book.syncTime,
            )
            book to progress.copy(durChapterIndex = chapter.index, durChapterTitle = chapter.title)
        } ?: return ReturnData().setErrorMsg("书籍或章节已变更，请重新加载目录")
        ReadBookStateProviders.getOrNull()?.setWebBookProgress(saved, accepted)
        if (!saved.isNotShelf) ChapterProgressStore.uploadAwait(saved.bookUrl)
        return ReturnData().setData("")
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
 *
 * app 端实现内部持有原 BookController 的实例状态 (book/bookSource/bookUrl/defaultCoverBitmap),
 * 行为与原 app 端 getCover/getImg 完全一致。
 */
interface ImageControllerProvider {

    /**
     * 获取封面图片字节流 (PNG), 对应原 app 端 BookController.getCover。
     *
     * @param coverPath 封面路径/URL (parameters["path"])
     * @return 图片字节流, null 表示获取失败 (调用方 setErrorMsg)
     */
    fun getCover(coverPath: String?): ByteArray?

    /**
     * 获取正文图片字节流 (PNG), 对应原 app 端 BookController.getImg。
     *
     * 实现内部按 bookUrl 缓存 book/bookSource (与原 app 端 getImg 的 this.book/this.bookSource 一致),
     * 避免重复查库。
     *
     * @param bookUrl 书籍 url (parameters["url"])
     * @param src 图片链接 (parameters["path"])
     * @param width 宽度 (parameters["width"], 默认 640)
     * @return 图片字节流, null 表示获取失败 (调用方 setErrorMsg)
     */
    fun getImg(bookUrl: String, src: String, width: Int): ByteArray?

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
