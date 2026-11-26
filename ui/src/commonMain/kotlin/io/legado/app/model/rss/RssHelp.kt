package io.legado.app.model.rss

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.getUserAgent
import io.legado.app.help.book.addType
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.toggleBookshelfCore
import io.legado.app.help.book.BookHelpShared
import io.legado.app.model.analyzeRule.AnalyzeUrlFactories
import io.legado.app.model.chapter.resolveChapter
import io.legado.app.model.rss.RssHelp.clHtml
import io.legado.app.model.rss.RssHelp.loadRssContent
import io.legado.app.model.script.runScriptWithContext
import io.legado.app.ui.book.read.fetchChapterListFromSource
import io.legado.app.utils.NetworkUtils
import kotlinx.coroutines.currentCoroutineContext

/**
 * RSS 业务编排层 (shared commonMain, 供多端复用)。
 *
 * # 背景
 *
 * app 端无独立 RssSource / RssArticle 实体, RSS 源 = `Book(type |= BookType.rss)`,
 * RSS 文章 = [BookChapter] (章节列表即文章列表, 正文走 `BookSource.contentRule`)。
 * shared 端已有的 [io.legado.app.data.entities.OldRssSource] 仅用于旧 rssSources.json
 * 迁移, 非运行时实体, 故本模块不新建 RssSource / RssArticle 实体。
 *
 * 本类把 app 端 `ReadRssActivity` / `ReadRssViewModel` 的核心数据流编排下沉到 commonMain,
 * 让 Android / Desktop / iOS / 鸿蒙 复用同一逻辑。
 *
 * # 下沉范围
 *
 * - [loadRssContent]: 拉取正文 (对应 app 端 ReadRssViewModel.initData)
 *
 * # 不下沉项 (留各端 UI 层)
 *
 * - 正文渲染格式化: app 端 `clHtml` (包 HTML 给 WebView), 桌面端 `HtmlFormatter.format` (转纯文本)。
 *   各端渲染方式不同, 本类只返回原始 HTML body, 由调用方格式化。
 * - 浏览器打开外链: 桌面端 `java.awt.Desktop.browse`, app 端 `Intent/Uri`, 留各端 UI 层。
 * - TTS 朗读: app 端 `ReadRssViewModel.tts` 依赖 Android TextToSpeech, 留 app 端。
 *
 * # DAO 访问
 *
 * 走 [AppDbProviders.get()] 间接 (宿主启动时由 app/desktop 端注册 AppDbAccessorImpl),
 * 替代 app 端 `appDb.xxxDao` 单例, 行为与 app 端一致。
 */
object RssHelp {

    /** DAO 容器 (宿主启动时由 app/desktop 端注册 AppDbAccessorImpl)。 */
    private val appDb get() = AppDbProviders.get()

    /**
     * 读取本地缓存的文章列表 (联网失败时回退用)。
     *
     * @param book RSS 源对应的 Book, 按 [Book.bookUrl] 关联章节
     */
    suspend fun getCachedArticles(book: Book): List<BookChapter> =
        appDb.bookChapterDao.getChapterList(book.bookUrl)

    /**
     * 收藏 RSS 源 (对照 app 端 BaseReadViewModel.addToBookshelf):
     * order 置底 + 继承同名书阅读进度 + 清 notShelf 标记 + 目录入库。
     *
     * 上架落在四端共用的 [io.legado.app.help.book.toggleBookshelfCore], 不再另写一份。
     *
     * @param chapters 已装载的文章列表 (对照原 addToBookshelf 里的 chapterListData 落库);
     *   null/空 = 不写章节
     */
    suspend fun addToBookshelf(book: Book, chapters: List<BookChapter>? = null) {
        book.toggleBookshelfCore(inBookshelf = false, chapters = chapters)
    }

    /**
     * 取消收藏 (对照 app 端 BaseReadViewModel.delBook: 删章节 + 删书 + 标记 notShelf)。
     */
    suspend fun removeFromBookshelf(book: Book) {
        appDb.bookChapterDao.delByBook(book.bookUrl)
        appDb.bookDao.delete(book)
        book.addType(BookType.notShelf)
    }

    /**
     * 一次明确的文章加载动作 (页面接受用户操作时确定, 见
     * [io.legado.app.ui.rss.ReadRssViewModelShared.loadContent])。
     *
     * @param book 本篇所属订阅 (页面现行书快照)
     * @param chapter 用户选中的真实文章; null = 尚未确定, 由加载链按快照/本地库/回源回退解析
     * @param chapters 接受操作时的当前目录快照 (回退解析与下一章地址用它, 不另取旧目录响应)
     * @param refresh 手动刷新 (先清当前篇正文缓存再重新获取; 对照文本书当前章重载已有行为)
     * @param saveSelectionProgress 选篇进度保存回调 (是否真正落库由选篇自己的待保存事实决定;
     *   在解析出源/章之后、正文开始之前调用, 同选篇的刷新不再重复保存)
     * @param loadId 加载身份 (每次明确加载动作唯一, 平台 WebView 以它判定是否实际执行加载)
     */
    class RssLoadRequest(
        val book: Book,
        val chapter: BookChapter?,
        val chapters: List<BookChapter>,
        val refresh: Boolean,
        val saveSelectionProgress: (suspend (Book, BookChapter) -> Unit)?,
        val loadId: Long,
    )

    /**
     * 拉取 RSS 文章正文 (一次 [RssLoadRequest] 的完整处理)。
     *
     * 分支 (对照 app 端 ReadRssViewModel.initData):
     * 1. `book.originName == "RSS" && !book.intro.isNullOrBlank()` → 直接返回 intro (RSS 源简介),
     *    baseUrl 取 `book.tocUrl` (与原版一致, 不解析绝对地址)
     * 2. `source.contentRule.content` 为空 → [RssContentResult.Url]: 无正文规则, 走 AnalyzeUrl
     *    解析出真实地址 + 请求头交 WebView `loadUrl(url, headerMap)`
     * 3. 否则共享数据层获取入口 ([BookHelpShared.getContentAwait]): 缓存命中就显示;
     *    未命中按既有 WebBook 规则解析并落盘
     *
     * 手动刷新 ([RssLoadRequest.refresh]): 请求副本上清先前目录响应, 正文缓存清理与
     * 重新获取由共享获取入口完成; 普通读取保留既有详情/目录响应复用。
     *
     * 本次加载只取一份 [BookSource]: 解析、包装、UA/header 都用它, 结果经
     * [RssContentResult.source] 供页面 webJs 注入与跳转拦截。
     *
     * 返回的 [RssContentResult.Content.html] 已经过 [clHtml] 包装 (webJs 脚本或图片/视频自适应样式),
     * 调用方直接交 WebView `loadDataWithBaseURL(baseUrl, html, ...)` 即可, 与原版渲染一致。
     *
     * 失败时返回 [RssContentResult.Error] (内部已记录 [AppLog]), 不会抛异常, 调用方无需 try-catch。
     */
    suspend fun loadRssContent(request: RssLoadRequest): RssContentResult {
        // 已解析出的章节随失败终态带回
        var knownChapter: BookChapter? = null
        return try {
            val book = request.book
            // 强刷清请求副本的先前目录响应
            if (request.refresh) {
                book.tocHtml = ""
            }
            val source = appDb.bookSourceDao.getBookSource(book.origin)
                ?: throw IllegalStateException("未找到书源 (origin=${book.origin})")
            val intro = book.intro
            // 对照 ReadRssViewModel.initData: originName=="RSS" && intro 非空 → 直接显示 intro
            if (book.originName == "RSS" && !intro.isNullOrBlank()) {
                return RssContentResult.Content(
                    html = clHtml(source, intro),
                    baseUrl = book.tocUrl,
                    userAgent = readUserAgent(source),
                    chapter = null,
                    source = source,
                )
            }
            // 未确定的文章按目录快照 → 本地库 → 回源拉取解析 (书架书落库);
            // 当次目录快照同时服务目标解析与下一章地址
            var currentChapters = request.chapters
            val chapter = request.chapter
                ?: resolveChapter(book, book.durChapterIndex, request.chapters)
                ?: fetchChapterListFromSource(
                    book,
                    source,
                    runPerJs = !book.isNotShelf,
                ).also { currentChapters = it }.getOrNull(book.durChapterIndex)
                ?: throw IllegalStateException("未找到章节 (index=${book.durChapterIndex})")
            knownChapter = chapter
            // 选篇进度: 解析出源/章之后、正文开始之前落库 (由选篇持有一次性事实)
            request.saveSelectionProgress?.invoke(book, chapter)
            // 对照 ReadRssViewModel.initData: baseUrl 按是否 RSS 源在书源地址与目录地址间二选一
            val baseUrl = if (book.originName == "RSS") source.bookSourceUrl else book.tocUrl
            if (source.contentRule.content.isNullOrBlank()) {
                // 无正文规则: 原版走 AnalyzeUrl(hasLoginHeader=false) 后 loadUrl(url, headerMap)
                val analyzeUrl = AnalyzeUrlFactories.create(
                    rawUrl = chapter.url,
                    baseUrl = baseUrl,
                    source = source,
                    coroutineContext = currentCoroutineContext(),
                    hasLoginHeader = false,
                )
                return RssContentResult.Url(
                    url = analyzeUrl.url,
                    headerMap = analyzeUrl.headerMap.toMap(),
                    userAgent = analyzeUrl.getUserAgent(),
                    chapter = chapter,
                    source = source,
                )
            }
            // 共享数据层获取入口 (缓存命中即显示; 未命中/刷新按既有规则解析并落盘);
            // 下一章地址由当次目录快照提供
            val content = BookHelpShared.getContentAwait(
                source, book, chapter, request.refresh,
                nextUrlProvider = { nextChapterUrlFor(book, source, chapter, currentChapters) },
            )
            return RssContentResult.Content(
                html = clHtml(source, content),
                baseUrl = NetworkUtils.getAbsoluteURL(baseUrl, chapter.url),
                userAgent = readUserAgent(source),
                chapter = chapter,
                source = source,
            )
        } catch (e: Throwable) {
            // 协程取消需向上抛出, 不被 catch 吞掉
            if (e is kotlinx.coroutines.CancellationException) throw e
            AppLog.put("RSS 正文加载失败\n${e.message}", e)
            RssContentResult.Error(e.message ?: "加载正文失败", knownChapter)
        }
    }

    /** 书源 header 里的 UA (对照 `runScriptWithContext { source.getHeaderMap().getUserAgent() }`)。
     *  协程取消原样向上抛, 其余解析失败返回 null。 */
    private suspend fun readUserAgent(source: BookSource): String? =
        try {
            runScriptWithContext { source.getHeaderMap().getUserAgent() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }

    /**
     * 下一章原始地址 (供分页正文解析): 当次列表 → 本地目录 → 同一 source 回源拉取;
     * 仅缓存未命中/强刷时调用, 末章或取不到返回 null。
     */
    private suspend fun nextChapterUrlFor(
        book: Book,
        source: BookSource,
        chapter: BookChapter,
        currentChapters: List<BookChapter>,
    ): String? {
        val chaptersForNext = if (currentChapters.isNotEmpty()) {
            currentChapters
        } else {
            val stored = appDb.bookChapterDao.getChapterList(book.bookUrl)
            if (stored.isNotEmpty()) {
                stored
            } else {
                fetchChapterListFromSource(book, source, runPerJs = !book.isNotShelf)
            }
        }
        return chaptersForNext.getOrNull(chapter.index + 1)?.url
    }

    /**
     * 正文 HTML 包装 (逐行对照 app 端 ReadRssViewModel.clHtml)。
     *
     * 书源配了 webJs 就把它塞进 `<script>`, 否则给一段图片/视频自适应宽度的样式。
     */
    fun clHtml(source: BookSource?, content: String): String {
        val webJs = source?.contentRule?.webJs
        return if (!webJs.isNullOrEmpty()) {
            """
                <script>
                    $webJs
                </script>
                $content
            """.trimIndent()
        } else {
            """
                <style>
                    img{max-width:100% !important; width:auto; height:auto;}
                    video{object-fit:fill; max-width:100% !important; width:auto; height:auto;}
                    body{word-wrap:break-word; height:auto;max-width: 100%; width:auto;}
                </style>
                $content
            """.trimIndent()
        }
    }
}

/**
 * RSS 正文加载结果 (三态 sealed class)。
 *
 * 供 UI 层 `when` 穷尽分支渲染:
 * - [Content]: 正文 HTML (已 clHtml 包装), WebView `loadDataWithBaseURL(baseUrl, html, ...)`
 * - [Url]: 无正文规则, WebView 直接 loadUrl(url, headerMap)
 * - [Error]: 加载失败, [Error.message] 供 UI 显示
 *
 * [chapter] 供 UI 显示标题 + "浏览器打开"; [source] 是本次加载实际用的书源,
 * 页面的 webJs 注入/跳转拦截必须用同一份。
 * chapter 在简介或尚未定位文章的失败结果中为 null; source 仅 Error 分支为 null。
 */
sealed class RssContentResult {
    /** 关联的章节 (简介或尚未定位文章的失败结果为 null) */
    abstract val chapter: BookChapter?

    /** 本次加载实际使用的书源 (仅 Error 分支为 null) */
    abstract val source: BookSource?

    /** 正文 HTML (已 clHtml 包装), 交 WebView loadDataWithBaseURL */
    data class Content(
        val html: String,
        val baseUrl: String,
        val userAgent: String?,
        override val chapter: BookChapter?,
        override val source: BookSource?,
    ) : RssContentResult()

    /** 无正文规则: WebView 直接 loadUrl(url, headerMap) */
    data class Url(
        val url: String,
        val headerMap: Map<String, String>,
        val userAgent: String?,
        override val chapter: BookChapter,
        override val source: BookSource?,
    ) : RssContentResult()

    /** 加载失败 (message 供 UI 显示; chapter 可能为 null) */
    data class Error(val message: String, override val chapter: BookChapter?) : RssContentResult() {
        override val source: BookSource? get() = null
    }
}
