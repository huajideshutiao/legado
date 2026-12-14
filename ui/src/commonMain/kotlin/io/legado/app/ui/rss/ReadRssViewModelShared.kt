package io.legado.app.ui.rss

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.rss.RssContentResult
import io.legado.app.model.rss.RssHelp.RssLoadRequest
import io.legado.app.model.rss.RssHelp.loadRssContent
import io.legado.app.ui.root.BookContentKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * RSS 文章阅读 ViewModel 共享核心 (KMP 版, commonMain)。
 *
 * 对照 app 端 [io.legado.app.ui.book.rss.ReadRssViewModel] 的 `initData` / `loadContent` / `refresh`,
 * 数据源与三态分支 (intro / contentRule / 无规则) 一致, 加载编排委托 [loadRssContent]。
 *
 * # 选篇与加载动作分开寿命
 *
 * - **选篇** ([RssSelection]): 页面接受一次选篇时固定书/章/当次目录快照与"是否保存进度",
 *   同一目标的刷新复用同一个选篇对象 (不产生新选篇), 选择另一篇才换对象;
 * - **加载动作** ([RssLoadAction]): 普通/刷新两种, 每次一个 [RssLoadRequest] (含新的 `loadId`)。
 *
 * 调度用同一条 [requests] 流: 外层按选篇 `collectLatest`, 内层按该选篇的加载动作
 * `collectLatest`; 新选篇取消旧选篇 (并等已进入的本地进度保存完成), 新加载动作只取消
 * 前一次正文加载。
 *
 * # 选篇进度
 *
 * 选篇的进度保存只发生一次: 事实 ([RssSelection.progressPending]) 属于选篇而不是某次加载,
 * 正文刷新的取消不丢它; 实际落库在 [loadRssContent] 解析出源/章之后、正文开始之前,
 * 成功才在很小的不可取消段清掉事实, 之后的同选篇刷新不再保存。
 *
 * # 状态
 *
 * 用 [StateFlow] 暴露 [ReadRssUiState], 宿主用 `collectAsState` 订阅:
 * - [ReadRssUiState.Loading]: 居中转圈
 * - [ReadRssUiState.Content]: 正文 HTML (已 clHtml 包装) + baseUrl + UA + 本次书源, 交平台 WebView
 *   `loadDataWithBaseURL` 渲染 (图片/视频/webJs 均由 WebView 负责, 与原版一致)
 * - [ReadRssUiState.Url]: 无正文规则, 交平台 WebView `loadUrl(url, headerMap)`
 * - [ReadRssUiState.Error]: 加载失败
 *
 * # 不下沉项 (留各端 UI 层)
 *
 * - WebView 容器本身 (经 `LocalWebViewSlot` 平台注入)
 * - 浏览器打开外链 / 分享 (经 `PlatformCapabilities`)
 *
 * @param scope 调用方提供的协程作用域
 */
class ReadRssViewModelShared(
    private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow<ReadRssUiState>(ReadRssUiState.Loading)

    /** 正文 UI 状态, 宿主 collectAsState 订阅。 */
    val state: StateFlow<ReadRssUiState> = _state.asStateFlow()

    /**
     * 一次选篇: 固定书键/书快照/章/目录快照与是否保存进度; 同目标刷新复用同一对象。
     *
     * 书与目录可被会话的元数据/目录更新原地同步 ([updateSelection]), 不重新接受选篇;
     * 换书/换源由路由撤销后重新接受。
     */
    private class RssSelection(
        val bookKey: BookContentKey,
        var book: Book,
        var chapter: BookChapter?,
        var chapters: List<BookChapter>,
        saveProgress: Boolean,
    ) {
        /** 本选篇尚未落库的进度保存事实 (落库/发布成功后清)。未入架书由共享选篇提交只发布内存。 */
        var progressPending: Boolean = saveProgress

        /** 本选篇的加载动作; 新动作取消前一次正文加载。 */
        val actions = MutableStateFlow<RssLoadAction?>(null)
    }

    /** 一次明确加载动作: 普通/刷新 + 平台 WebView 的加载身份。 */
    private class RssLoadAction(val refresh: Boolean, val loadId: Long)

    /** 最近一次已接受加载动作的身份 (UI 以它判定网页结果是否属于当前请求)。 */
    var acceptedLoadId: Long = 0L
        private set

    /** 当前选篇 (最近一次接受, 引用比较)。 */
    private val requests = MutableStateFlow<RssSelection?>(null)

    /** 加载身份计数 (每次明确加载动作一个新值)。 */
    private var loadCounter = 0L

    init {
        scope.launch {
            // 新选篇取消旧选篇 (并等旧块真正结束, 含已进入的本地进度保存)
            requests.collectLatest { selection ->
                if (selection == null) return@collectLatest
                // 选篇级进度保存: 待保存事实在选篇上, 与某次正文加载的取消无关;
                // 是否还需保存到真正落库时再读当前事实 (同选篇刷新不重复保存)
                val saveSelectionProgress: suspend (Book, BookChapter) -> Unit = { book, chapter ->
                    withContext(NonCancellable) {
                        if (selection.progressPending) {
                            withContext(IoDispatcher) {
                                // 共享选篇提交按章址定位并落库 (未入架只发布内存到会话), 失败抛出
                                if (chapter.url.isNotEmpty()) {
                                    ChapterProgressStore.writeSelection(book, chapter.url, 0)
                                }
                            }
                            // 只在真正落库/发布成功后清掉事实; 失败/取消保持待保存
                            selection.progressPending = false
                        }
                    }
                }
                // 同一选篇: 普通/刷新都只取消前一次正文加载
                selection.actions.collectLatest { action ->
                    if (action == null) return@collectLatest
                    _state.value = ReadRssUiState.Loading
                    val request = RssLoadRequest(
                        book = selection.book.copy().apply {
                            infoHtml = selection.book.infoHtml
                            tocHtml = selection.book.tocHtml
                            readConfig = selection.book.readConfig?.copy()
                        },
                        chapter = selection.chapter?.copy(),
                        chapters = selection.chapters.map { it.copy() },
                        refresh = action.refresh,
                        saveSelectionProgress = saveSelectionProgress,
                        loadId = action.loadId,
                    )
                    // IO 块产出结果, 可整体取消
                    val result = withContext(IoDispatcher) { loadRssContent(request) }
                    // 只提交仍有效选篇与其当前动作的终态
                    if (requests.value === selection && selection.actions.value === action) {
                        _state.value = when (result) {
                            is RssContentResult.Content -> ReadRssUiState.Content(
                                html = result.html,
                                baseUrl = result.baseUrl,
                                userAgent = result.userAgent,
                                chapter = result.chapter,
                                source = result.source,
                                loadId = action.loadId,
                            )

                            is RssContentResult.Url -> ReadRssUiState.Url(
                                url = result.url,
                                headerMap = result.headerMap,
                                userAgent = result.userAgent,
                                chapter = result.chapter,
                                source = result.source,
                                loadId = action.loadId,
                            )

                            is RssContentResult.Error -> ReadRssUiState.Error(
                                message = result.message,
                                chapter = result.chapter,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * 接受一次选篇并开始加载 (书/章/目录按当次副本隔离, 加载身份随终态交回)。
     *
     * @param saveProgress 本次选篇是否落库阅读进度 (目录选篇为 true, 打开/刷新为 false)
     */
    fun loadContent(
        book: Book,
        chapter: BookChapter?,
        chapters: List<BookChapter>,
        saveProgress: Boolean,
    ) {
        val selection = RssSelection(
            bookKey = BookContentKey(book.bookUrl, book.origin),
            book = book,
            chapter = chapter,
            chapters = chapters,
            saveProgress = saveProgress,
        )
        requests.value = selection
        submitAction(selection, refresh = false)
    }

    /**
     * 会话已接纳的元数据/目录更新 (不含换源重启): 只同步当前选篇的解析上下文,
     * 保留实际文章位置, 不重发加载动作。监听只对正在接纳的书生效。
     */
    fun updateSelection(book: Book, chapters: List<BookChapter>) {
        val selection = requests.value ?: return
        if (selection.bookKey != BookContentKey(book.bookUrl, book.origin)) return
        // 会话发布的书只读, 选篇只拿引用作下一请求的元数据 (不逐次拷贝实体/目录)
        selection.book = book
        if (selection.chapters !== chapters) {
            selection.chapters = chapters
            // 目录可能被反转/应用规则: 已选章按章址重新定位; 已知章址失效时保留原选篇章,
            // 不能换成别的章 (刷新仍按原址请求正文)
            val url = selection.chapter?.url
            if (!url.isNullOrEmpty()) {
                chapters.firstOrNull { it.url == url }?.let { selection.chapter = it }
            }
        }
    }

    /**
     * 刷新当前选篇 (页面刷新钮唯一入口): 取当前选篇提交新的刷新动作。
     *
     * @return false = 当前没有已接受的选篇 (无可刷新目标)
     */
    fun refresh(): Boolean {
        val selection = requests.value ?: return false
        submitAction(selection, refresh = true)
        return true
    }

    private fun submitAction(selection: RssSelection, refresh: Boolean) {
        val action = RssLoadAction(refresh = refresh, loadId = ++loadCounter)
        acceptedLoadId = action.loadId
        selection.actions.value = action
    }

    /** 撤销在途加载与旧终态 (换书时调), 页面回到加载态。 */
    fun cancelLoading() {
        requests.value = null
        _state.value = ReadRssUiState.Loading
    }
}

/**
 * RSS 正文阅读 UI 状态。
 *
 * [chapter] 在各态中供 UI 显示标题 + "浏览器打开" 按钮; [source] 是本次加载实际用的书源,
 * 页面的 webJs 注入/跳转拦截用同一份。简介分支只带书源不带章节; Loading 与 Error 不带书源。
 */
sealed class ReadRssUiState {

    abstract val chapter: BookChapter?

    /** 本次加载实际使用的书源 (仅 Loading 与 Error 为 null) */
    abstract val source: BookSource?

    /** 加载中 (居中转圈)。 */
    data object Loading : ReadRssUiState() {
        override val chapter: BookChapter? get() = null
        override val source: BookSource? get() = null
    }

    /** 正文 HTML (已 clHtml 包装), 交 WebView loadDataWithBaseURL。 */
    data class Content(
        val html: String,
        val baseUrl: String,
        val userAgent: String?,
        override val chapter: BookChapter?,
        override val source: BookSource?,
        /** 本次加载的身份 (平台 WebView 加载判据) */
        val loadId: Long,
    ) : ReadRssUiState()

    /** 无正文规则: 交 WebView loadUrl(url, headerMap)。 */
    data class Url(
        val url: String,
        val headerMap: Map<String, String>,
        val userAgent: String?,
        override val chapter: BookChapter,
        override val source: BookSource?,
        /** 本次加载的身份 (平台 WebView 加载判据) */
        val loadId: Long,
    ) : ReadRssUiState()

    /** 加载失败 (message 供 UI 显示; chapter 为本次已知章节, 未解析出章时为 null)。 */
    data class Error(
        val message: String,
        override val chapter: BookChapter?,
    ) : ReadRssUiState() {
        override val source: BookSource? get() = null
    }
}
