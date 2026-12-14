package io.legado.app.ui.book.rss

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionState
import io.legado.app.model.session.BookSessionStore
import io.legado.app.ui.browser.WebViewConfig
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.screenModelScope
import io.legado.app.ui.rss.ReadRssViewModelShared
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * RSS 阅读 UI 状态 (immutable)。
 *
 * [webConfig] 是交给平台 WebView 的加载配置: 有正文规则时是 clHtml 包装后的 HTML
 * (`html` 非空 → loadDataWithBaseURL), 没有正文规则时是 AnalyzeUrl 解析出的地址 + 请求头
 * (`html` 为空 → loadUrl)。两种都由 WebView 渲染, 图片/视频/webJs 才和原版一致。
 *
 * 其余字段对照 app 端 ReadRssActivity 同名状态。
 */
data class ReadRssUiState(
    val currArticle: BookChapter? = null,
    /** 本次成功结果实际用的书源 (webJs 注入/跳转拦截同份使用; 失败保留上次成功值) */
    val source: BookSource? = null,
    val pageTitle: String? = null,
    val starVisible: Boolean = false,
    val inShelf: Boolean = false,
    val ttsPlaying: Boolean = false,
    val hasLogin: Boolean = false,
    val videoFullScreen: Boolean = false,
    val webConfig: WebViewConfig? = null,
    val error: String? = null,
)

/**
 * RSS 阅读 shared ScreenModel: 托管 [ReadRssUiState]。
 * 实际抓取 (RssHelp/WebBook/AnalyzeUrl) 走 [io.legado.app.ui.rss.ReadRssViewModelShared],
 * 选篇、待保存进度和正文状态与页面同寿命，重建组合不重新解析或保存原文章。
 *
 * 同时是本页书籍会话的 owner: 换书/新意图经 [acceptRoute] 同一 owner 重绑目标, 页面被压栈
 * (目录/详情/换源) 期间保持会话, 最后离开导航栈 ([onCleared]) 时才释放。
 */
class ReadRssScreenModel(initialBook: BookRef, initialSelection: ChapterSelection? = null) : ScreenModel {

    private val scope = screenModelScope("订阅阅读", mainDispatcher)
    val shared = ReadRssViewModelShared(scope)

    /** 本页持有的书籍会话 (持有期间引用稳定, 换源后 state 与调用跟随目标)。 */
    var session: BookSession = BookSessionStore.bind(this, initialBook)
        private set

    private val _state = MutableStateFlow(ReadRssUiState())
    val state: StateFlow<ReadRssUiState> = _state.asStateFlow()
    private var contentJob: Job? = null
    private var pendingSelection = initialSelection

    init {
        openContent()
    }

    /** 真实新意图才重绑。页面重建保留原来的目录等待、选篇和正文请求。 */
    fun acceptRoute(ref: BookRef, selection: ChapterSelection?): BookSession {
        val next = BookSessionStore.bind(this, ref)
        if (next === session && selection != null) {
            selectTocChapter(selection)
        } else {
            session = next
            pendingSelection = selection
            openContent()
        }
        return next
    }

    fun selectTocChapter(selection: ChapterSelection) {
        val current = session.state.value
        if (selection.bookKey != current.key || selection.chapterUrl.isEmpty()) return
        if (shared.selectionKey == null) {
            pendingSelection = selection
            if (contentJob?.isActive != true) openContent()
            return
        }
        val chapter = current.chapters.firstOrNull { it.url == selection.chapterUrl } ?: return
        shared.loadContent(current.book, chapter, current.chapters, saveProgress = true)
    }

    fun refresh() {
        if (!shared.refresh() && contentJob?.isActive != true) openContent()
    }

    private fun resetPage(current: BookSessionState) {
        _state.value = ReadRssUiState(
            pageTitle = current.book.name,
            starVisible = true,
            inShelf = current.inBookshelf,
            hasLogin = current.source?.hasLogin() == true,
        )
    }

    private fun openContent() {
        contentJob?.cancel()
        shared.cancelLoading()
        val target = session
        resetPage(target.state.value)
        contentJob = scope.launch {
            val initial = try {
                target.awaitLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("装载 RSS 书籍失败\n${e.message}", e)
                val snapshot = target.state.value
                // 已有目录仍可选篇，订阅简介不依赖目录。其余失败等显式刷新。
                if (snapshot.chapters.isEmpty() &&
                    (snapshot.book.originName != "RSS" || snapshot.book.intro.isNullOrBlank())
                ) {
                    dispatch(ReadRssUiEvent.LoadError(e.message ?: "加载失败", null))
                    return@launch
                }
                snapshot
            }
            loadArticle(initial, pendingSelection)
            pendingSelection = null
            target.state.collect { current ->
                if (current.key != shared.selectionKey && current.ready) {
                    shared.cancelLoading()
                    resetPage(current)
                    loadArticle(current, null)
                } else {
                    shared.updateSelection(current.book, current.chapters)
                }
            }
        }
    }

    private fun loadArticle(current: BookSessionState, selection: ChapterSelection?) {
        val selected = selection?.takeIf { it.bookKey == current.key && it.chapterUrl.isNotEmpty() }
            ?.let { target -> current.chapters.firstOrNull { it.url == target.chapterUrl } }
        shared.loadContent(
            current.book,
            selected ?: current.chapters.getOrNull(current.book.durChapterIndex),
            current.chapters,
            saveProgress = selected != null,
        )
    }

    override fun onCleared() {
        scope.cancel()
        BookSessionStore.release(this)
    }

    fun dispatch(event: ReadRssUiEvent) {
        when (event) {
            is ReadRssUiEvent.TitleChanged -> _state.update { it.copy(pageTitle = event.title) }
            is ReadRssUiEvent.StarMenuUpdated -> _state.update {
                it.copy(
                    starVisible = event.starVisible,
                    inShelf = event.inShelf,
                    hasLogin = event.hasLogin
                )
            }

            is ReadRssUiEvent.TtsStateChanged -> _state.update { it.copy(ttsPlaying = event.playing) }
            is ReadRssUiEvent.VideoFullScreenChanged -> _state.update {
                it.copy(videoFullScreen = event.fullScreen)
            }
            // 正文/地址就绪: 填 webConfig 与本次书源, 清 error; 文章归属本次请求 (无章时清空)
            is ReadRssUiEvent.WebContentReady -> _state.update {
                it.copy(
                    webConfig = event.config,
                    source = event.source,
                    error = null,
                    currArticle = event.chapter,
                )
            }
            // 加载失败: 清 webConfig 显示错误文本; 文章归属本次请求; 书源保留上次成功值
            is ReadRssUiEvent.LoadError -> _state.update {
                it.copy(
                    webConfig = null,
                    error = event.message,
                    currArticle = event.chapter,
                )
            }
        }
    }
}

sealed interface ReadRssUiEvent {
    data class TitleChanged(val title: String?) : ReadRssUiEvent
    data class StarMenuUpdated(
        val starVisible: Boolean,
        val inShelf: Boolean,
        val hasLogin: Boolean
    ) : ReadRssUiEvent

    data class TtsStateChanged(val playing: Boolean) : ReadRssUiEvent
    data class VideoFullScreenChanged(val fullScreen: Boolean) : ReadRssUiEvent

    /** 正文 HTML 或无规则地址就绪, 交平台 WebView 加载 */
    data class WebContentReady(
        val config: WebViewConfig,
        val chapter: BookChapter?,
        /** 本次成功结果实际用的书源 (webJs 注入/跳转拦截同份使用) */
        val source: BookSource?,
    ) : ReadRssUiEvent

    /** 加载失败 */
    data class LoadError(val message: String, val chapter: BookChapter?) : ReadRssUiEvent
}

/**
 * RSS 阅读页平台相关回调契约。
 * 路由实现, 桥接收藏/分享/朗读/浏览器打开等。
 */
interface ReadRssUiActions {
    fun onRefresh()

    /** 目录: 弹 [io.legado.app.ui.route.TocDialogHost] (文章列表)。 */
    fun onToc()

    fun onToggleStar()

    /** 标题栏点击: 进当前书/文章的详情页 (对照本仓文本阅读菜单顶栏与视频播放页顶栏)。 */
    fun onOpenBookInfo()

    fun onShare()
    fun onReadAloud()
    fun onOpenInBrowser()
    fun onLogin()
    fun onBack()
}
