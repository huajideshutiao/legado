package io.legado.app.ui.book.rss

import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionStore
import io.legado.app.ui.browser.WebViewConfig
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ScreenModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
    val isLoading: Boolean = false,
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
 * 本类只承接 UI 状态与事件。
 *
 * 同时是本页书籍会话的 owner: 换书/新意图经 [acceptRoute] 同一 owner 重绑目标, 页面被压栈
 * (目录/详情/换源) 期间保持会话, 最后离开导航栈 ([onCleared]) 时才释放。
 */
class ReadRssScreenModel(initialBook: BookRef) : ScreenModel {

    /** 本页持有的书籍会话 (持有期间引用稳定, 换源后 state 与调用跟随目标)。 */
    var session: BookSession = BookSessionStore.bind(this, initialBook)
        private set

    /** 已完成首次接纳的会话 (组合重建不重放随路由冻结的目录选篇)。 */
    var acceptedSession: BookSession? = null
        internal set

    /** 真实新意图: 同一 owner 重绑目标 (同书返回同一会话), 供单例页复用调用。 */
    fun acceptRoute(ref: BookRef): BookSession =
        BookSessionStore.bind(this, ref).also { session = it }

    override fun onCleared() {
        BookSessionStore.release(this)
    }

    private val _state = MutableStateFlow(ReadRssUiState())
    val state: StateFlow<ReadRssUiState> = _state.asStateFlow()

    fun dispatch(event: ReadRssUiEvent) {
        when (event) {
            ReadRssUiEvent.Load -> _state.update { it.copy(isLoading = true) }
            ReadRssUiEvent.LoadFinished -> _state.update { it.copy(isLoading = false) }
            ReadRssUiEvent.BookSwitched -> _state.value = ReadRssUiState()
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
                    isLoading = false,
                    currArticle = event.chapter,
                )
            }
            // 加载失败: 清 webConfig 显示错误文本; 文章归属本次请求; 书源保留上次成功值
            is ReadRssUiEvent.LoadError -> _state.update {
                it.copy(
                    webConfig = null,
                    error = event.message,
                    isLoading = false,
                    currArticle = event.chapter,
                )
            }
        }
    }
}

sealed interface ReadRssUiEvent {
    data object Load : ReadRssUiEvent
    data object LoadFinished : ReadRssUiEvent

    /** 换书重置: 清上本书的正文/文章/书源/错误, 回到加载态 */
    data object BookSwitched : ReadRssUiEvent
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
