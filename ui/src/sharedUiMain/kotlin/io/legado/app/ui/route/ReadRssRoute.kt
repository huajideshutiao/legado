package io.legado.app.ui.route

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Entities
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.BookSource
import io.legado.app.help.RssToolbarActions
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.showSourceLogin
import io.legado.app.help.toast.Toasters
import io.legado.app.help.tts.OneShotTts
import io.legado.app.model.rss.RssHelp
import io.legado.app.model.script.runScriptWithContext
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.book.rss.ReadRssScreen
import io.legado.app.ui.book.rss.ReadRssScreenModel
import io.legado.app.ui.book.rss.ReadRssUiActions
import io.legado.app.ui.book.rss.ReadRssUiEvent
import io.legado.app.ui.browser.LocalWebViewSlot
import io.legado.app.ui.browser.WebViewCallbacks
import io.legado.app.ui.browser.WebViewConfig
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.root.OnRouteLifecycle
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.toRouteRef
import io.legado.app.ui.rss.ReadRssViewModelShared
import io.legado.app.ui.rss.RssJsActions
import io.legado.app.ui.rss.createRssJsBinding
import io.legado.app.utils.EscapeUtils
import io.legado.app.utils.isTrue
import io.legado.app.utils.textArray
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.chapter_list_empty
import legado.ui.generated.resources.draw
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.sure_del
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import io.legado.app.ui.rss.ReadRssUiState as SharedReadRssUiState

/**
 * RSS 阅读 shared 路由入口, 对照 app 端原 [io.legado.app.ui.book.rss.ReadRssActivity]。
 *
 * 与原版的对应关系:
 * - 正文/地址加载 → [ReadRssViewModelShared] (内部 [RssHelp.loadRssContent]), 两种形态都交
 *   [LocalWebViewSlot] 注入的平台 WebView, 图片/视频/webJs/Cookie/UA 与原版一致;
 * - 收藏/取消收藏 → [RssHelp.addToBookshelf] / [RssHelp.removeFromBookshelf] 真实落库,
 *   删除前按 `bookInfoDeleteAlert` 弹确认 (对照原版 menu_rss_star 分支), 删完 pop 回传 Deleted;
 * - 朗读 → 抓 WebView 的 outerHTML → Ksoup 取文本 → [OneShotTts] (对照原版 readAloud);
 * - 目录 → 弹 [io.legado.app.ui.route.TocDialogHost] (共享阅读页 TocContent); 原版无此入口,
 *   2026-10-09 用户拍板只做移动端页面外壳 (桌面 RSS 是独立窗口, 弹层会被遮挡)
 * - 跳转拦截 → 书源 `contentRule.shouldOverrideUrlLoading` JS, `java` 绑定含 searchBook/addBook
 *   (对照原版 RssJsExtensions);
 * - 标题跟随网页 title、视频全屏隐藏标题栏 → [WebViewCallbacks] 的对应回调。
 */
@Composable
fun ReadRssRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.ReadRss
    val screenModel = screenModelStore.getOrCreateTyped(entry) { ReadRssScreenModel(route.book) }
    val state by screenModel.state.collectAsState()

    // 订阅 Session: 现行书/源/目录/在架态只读自本页会话 (owner=页面模型)。
    // 首次组合取模型已接纳的会话; 组合重建不按可能过期的路由快照重绑目标,
    // 真实新意图经 newIntentsFor 重绑并重装; 页面最后出栈时随模型释放。
    // 不再持有页面自己的书/目录副本, 也不再经 IntentData 固定槽交接。
    var session by remember { mutableStateOf(screenModel.session) }
    val sessionState by session.state.collectAsState()
    val readingBook = sessionState.book
    val source = sessionState.source
    val chapters = sessionState.chapters
    val inShelf = sessionState.inBookshelf

    val scope = rememberCoroutineScope()
    val shared = remember { ReadRssViewModelShared(scope) }
    val tts = remember { OneShotTts() }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // 冷恢复种子只在内容身份变化时更新 (元数据/进度变化不重写, 恢复时由会话重新装载)
    var seededBookKey by remember(entry.id) { mutableStateOf<BookContentKey?>(null) }
    // 随路由/新意图冻结的目录选篇: 交本会话首次接纳时消费一次 (组合重建不重放)
    var pendingTocSelection by remember { mutableStateOf<ChapterSelection?>(null) }
    // 目录弹窗开关 (目录按钮 → 全高底部弹窗, 同阅读页)
    var showTocDialog by remember { mutableStateOf(false) }
    // WebView 事件桥: 标题/全屏/跳转拦截/朗读取文
    val callbacks = remember { WebViewCallbacks() }

    // 2026-08-07 桌面端 RSS 直开窗: 平台声明直开独立窗口时跳过页面外壳渲染,
    // 内容就绪后经 openRssReader 开窗, 收藏/朗读/分享/登录移入窗口工具栏
    val desktopDirect = PlatformCapabilityProviders.get().rssDirectWindow
    // 窗口工具栏动作容器: 按 entry.id 稳定 (同路由同窗口), 动作实现经 rememberUpdatedState 读最新回调
    lateinit var rssActions: RssToolbarActions
    // 页面外壳: 桌面端初始不渲染 (避免中转界面); 平台未处理时回退外壳
    var showShell by remember { mutableStateOf(!desktopDirect) }
    var rssWindowOpened by remember { mutableStateOf(false) }

    // 首装失败后保留错误，下一次显式刷新才重试。订阅简介不依赖目录。
    // ensureLoaded=false = 会话已成功换源 (key 变), 只切换实际内容, 不重新拉取/不再迁移。
    suspend fun acceptContent(
        target: BookSession,
        ensureLoaded: Boolean,
        tocSelection: ChapterSelection? = null,
    ) {
        // 撤销在途加载与旧终态 (旧结果不写页面)
        shared.cancelLoading()
        screenModel.dispatch(ReadRssUiEvent.BookSwitched)
        screenModel.dispatch(ReadRssUiEvent.TitleChanged(target.state.value.book.name))
        if (ensureLoaded) {
            try {
                target.awaitLoaded()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("装载 RSS 书籍失败\n${e.message}", e)
                val snapshot = target.state.value
                if (snapshot.chapters.isEmpty() &&
                    (snapshot.book.originName != "RSS" || snapshot.book.intro.isNullOrBlank())
                ) {
                    screenModel.dispatch(ReadRssUiEvent.LoadError(e.message ?: "加载失败", null))
                    return
                }
            }
        }
        // 初始化完成后读最新已接纳态 (装载期间的状态变更以它为准); 完整目录只取这一份
        val accepted = target.state.value
        screenModel.dispatch(ReadRssUiEvent.TitleChanged(accepted.book.name))
        screenModel.dispatch(
            ReadRssUiEvent.StarMenuUpdated(
                starVisible = true,
                inShelf = accepted.inBookshelf,
                hasLogin = accepted.source?.hasLogin() == true,
            )
        )
        // 冻结目录选篇: 真实书键 + 章址在已接纳目录里定位; 失效拒绝, 不回退旧序号
        val selected = tocSelection
            ?.takeIf { it.bookKey == accepted.key && it.chapterUrl.isNotEmpty() }
            ?.let { sel -> accepted.chapters.firstOrNull { it.url == sel.chapterUrl } }
        shared.loadContent(
            book = accepted.book,
            chapter = selected ?: accepted.chapters.getOrNull(accepted.book.durChapterIndex),
            chapters = accepted.chapters,
            saveProgress = selected != null,
        )
    }

    /**
     * 目录弹窗选篇 (无整页重置): 按冻结书键+章址在本会话完整目录里定位,
     * 失效目标直接拒绝 (不回退旧序号), 命中后交既有 RSS 正文保存。
     */
    suspend fun selectTocChapter(target: BookSession, selection: ChapterSelection) {
        if (selection.chapterUrl.isEmpty()) return
        // 完整会话目录只取一次
        val snapshot = try {
            target.awaitLoaded()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("读取订阅目录失败\n${e.message}", e, true)
            return
        }
        if (target !== screenModel.session || selection.bookKey != snapshot.key) return
        val chapter = snapshot.chapters.firstOrNull { it.url == selection.chapterUrl } ?: return
        shared.loadContent(
            book = snapshot.book,
            chapter = chapter,
            chapters = snapshot.chapters,
            saveProgress = true,
        )
    }

    // 首装/重装与会话后续变化: 成功换源 (key 变) 只切换内容; 元数据/目录更新只同步
    // 选篇解析上下文并保留实际文章位置。
    LaunchedEffect(session) {
        // 本会话首次接纳: 消费随路由/意图冻结的目录选篇; 组合重建不重放已消费的选篇
        val frozen = if (screenModel.acceptedSession !== session) {
            val selection = pendingTocSelection
                ?: if (screenModel.acceptedSession == null) route.tocSelection else null
            screenModel.acceptedSession = session
            selection
        } else {
            null
        }
        pendingTocSelection = null
        acceptContent(session, ensureLoaded = true, tocSelection = frozen)
        var acceptedKey = session.state.value.key
        session.state.collect { s ->
            if (s.key != acceptedKey) {
                acceptedKey = s.key
                acceptContent(session, ensureLoaded = false)
            } else {
                shared.updateSelection(s.book, s.chapters)
            }
        }
    }

    // 真实新意图 (单例页复用): 同一 owner 重绑目标后重装; 组合重建不重放已接纳的路由参数。
    LaunchedEffect(session) {
        navigator.newIntentsFor(entry.id).collect { intent ->
            val r = intent as? AppRoute.ReadRss ?: return@collect
            val next = screenModel.acceptRoute(r.book)
            if (next !== session) {
                // 换目标会话: 记下本意图冻结的目录选篇, 交会话首次接纳效果重装
                pendingTocSelection = r.tocSelection
                session = next
            } else if (r.tocSelection != null) {
                r.tocSelection?.let { selectTocChapter(next, it) }
            } else {
                // 同书真实重复导航: 重装当前目标
                acceptContent(next, ensureLoaded = true)
            }
        }
    }

    // 正文/地址加载结果 → 页面 WebView 配置 (三态同原版)
    LaunchedEffect(shared) {
        shared.state.collect { s ->
            when (s) {
                SharedReadRssUiState.Loading ->
                    screenModel.dispatch(ReadRssUiEvent.Load)

                is SharedReadRssUiState.Content -> {
                    screenModel.dispatch(
                        ReadRssUiEvent.WebContentReady(
                            config = WebViewConfig(
                                url = s.baseUrl,
                                html = s.html,
                                headerMap = s.userAgent
                                    ?.let { mapOf(AppConst.UA_NAME to it) } ?: emptyMap(),
                                loadId = s.loadId,
                            ),
                            chapter = s.chapter,
                            source = s.source,
                        )
                    )
                }

                is SharedReadRssUiState.Url -> {
                    screenModel.dispatch(
                        ReadRssUiEvent.WebContentReady(
                            config = WebViewConfig(url = s.url, headerMap = s.headerMap, loadId = s.loadId),
                            chapter = s.chapter,
                            source = s.source,
                        )
                    )
                }

                is SharedReadRssUiState.Error ->
                    screenModel.dispatch(ReadRssUiEvent.LoadError(s.message, s.chapter))
            }
        }
    }

    // 订阅会话态: 冷恢复种子跟随已接纳的内容身份 (换源/导入后更新, 不发新导航);
    // 在架/书源变化 → 星标菜单; 书名变化 → 标题回退值 (网页 title 到达后不覆盖)。
    // 在架/收藏由 Room 统一观察经会话态到达, 本页不再自行整行查库。
    LaunchedEffect(session) {
        var handledName = ""
        session.state.collect { s ->
            if (s.key != seededBookKey) {
                seededBookKey = s.key
                // 种子用副本: 会话工作副本会被后续进度/配置继续改写
                navigator.updateBookRef(entry.id, s.book.sessionCopy().toRouteRef())
            }
            screenModel.dispatch(
                ReadRssUiEvent.StarMenuUpdated(
                    starVisible = true,
                    inShelf = s.inBookshelf,
                    hasLogin = s.source?.hasLogin() == true,
                )
            )
            if (s.book.name != handledName) {
                handledName = s.book.name
                screenModel.dispatch(ReadRssUiEvent.TitleChanged(s.book.name))
            }
        }
    }

    // 朗读状态 → 菜单文案 (对照原版 upTtsMenu)
    LaunchedEffect(tts) {
        tts.setStateListener { playing ->
            screenModel.dispatch(ReadRssUiEvent.TtsStateChanged(playing))
        }
    }

    // WebView 回调接线: 标题跟随 / 全屏 / 跳转拦截。
    // 拦截与 onPageFinished 用本次结果同份书源; 菜单/登录预载用装载对账的 source。
    LaunchedEffect(Unit) {
        callbacks.onReceivedTitle = { title ->
            // 原版: 网页 title 非空且不等于 url 时才用它, 否则回退书名
            if (!title.isNullOrBlank() && !title.startsWith("http")) {
                screenModel.dispatch(ReadRssUiEvent.TitleChanged(title))
            }
        }
        callbacks.onFullScreenChanged = { full ->
            screenModel.dispatch(ReadRssUiEvent.VideoFullScreenChanged(full))
        }
        callbacks.shouldOverrideUrl = { url -> interceptUrl(url, state.source, scope) }
        // 对照 ReadRssActivity.onPageFinished: 每次网页加载完成后执行源注入脚本, 正文分支与
        // 直接加载网址分支都执行。正文分支内联的那次执行发生在正文 DOM 解析之前, 删广告/
        // 改样式/定尺寸这类依赖 DOM 的脚本要等这条通路才生效。
        callbacks.onPageFinished = {
            val js = state.source?.contentRule?.webJs
            if (!js.isNullOrBlank()) {
                callbacks.host?.evaluateJavascript(js) { }
            }
        }
    }

    // 详情页结果回传: 在详情页里把本书删掉后返回, 本页不能留在已删除的书上;
    // 上架/下架/改名由会话 (在架由 Room 统一观察) 通知, 星标/书名经上面的会话态订阅跟随。
    LaunchedEffect(Unit) {
        navigator.resultsFor(entry.id).collect { result ->
            if (result.key != RouteResults.BOOK_INFO) return@collect
            if (result.payload is RouteResultPayload.Deleted) {
                navigator.pop(RouteResultPayload.Deleted)
            }
        }
    }

    fun removeFromShelf() {
        scope.launch {
            runCatching {
                // 传可写副本: 不改会话只读的书籍状态 (删库/标记由共享下架核心完成)
                withContext(IoDispatcher) { RssHelp.removeFromBookshelf(readingBook.sessionCopy()) }
            }
                .onSuccess {
                    // 同步窗口工具栏星图标 (桌面端直开窗)
                    rssActions.starred = false
                    rssActions.onStarChanged?.invoke(false)
                    navigator.pop(RouteResultPayload.Deleted)
                }
                .onFailure { Toasters.get().toast(it.message ?: "删除失败") }
        }
    }

    /**
     * 打开目录弹窗 (目录按钮 + 桌面窗口工具栏目录钮共用)。
     *
     * 目录由目标会话提供 (已装载/回源), 不再写 IntentData 固定槽; 弹窗内反转/规则应用
     * 由会话目录提交, 关闭时无需丢弃页面缓存。
     */
    fun openToc() {
        scope.launch {
            // 取页面现行会话 (点击/弹窗前可能刚重绑目标)
            val target = screenModel.session
            val list = try {
                target.ensureChapterList()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("读取目录失败\n${e.message}", e)
                emptyList()
            }
            if (list.isEmpty()) {
                Toasters.get().toast(getString(Res.string.chapter_list_empty))
                return@launch
            }
            showTocDialog = true
        }
    }

    /**
     * 收藏/取消收藏 (页面外壳与窗口工具栏共用, 对照原版 menu_rss_star 分支)。
     * @param confirmDelete 删除收藏前是否弹确认框: 页面外壳路径保留 (原版语义),
     *   窗口工具栏路径跳过 (桌面端确认框弹在主窗口, RSS 窗口在前台会被遮挡, 2026-08-07)
     */
    fun toggleStar(confirmDelete: Boolean = true) {
        if (inShelf) {
            val alert = confirmDelete && PreferenceProviders.get()
                .getBoolean(PreferKey.bookInfoDeleteAlert, true)
            if (alert) showDeleteConfirm = true else removeFromShelf()
        } else {
            scope.launch {
                runCatching {
                    withContext(IoDispatcher) {
                        // 上架时把已装载目录一并落库; 传可写副本, 不改会话只读书籍状态
                        RssHelp.addToBookshelf(readingBook.sessionCopy(), chapters)
                    }
                }
                    .onSuccess {
                        // 同步窗口工具栏星图标 (桌面端直开窗); 在架态由会话/Room 通知
                        rssActions.starred = true
                        rssActions.onStarChanged?.invoke(true)
                    }
                    .onFailure { Toasters.get().toast(it.message ?: "收藏失败") }
            }
        }
    }

    /**
     * 刷新当前文章 (页面外壳刷新钮与桌面窗口工具栏刷新钮共用)。
     *
     * 加载失败/未就绪: 重新提交加载链; 简介与无正文规则: 真实刷新当前网页;
     * 成功规则正文: 清当前篇正文缓存后重新获取解析。
     */
    fun refreshCurrent() {
        val config = state.webConfig
        // 请求身份由共享 VM 持有: 网页加载身份与当前已接受动作不一致 (选篇在途/失败/未就绪)
        // 时提交当前选篇的新刷新动作; 不再用页面状态里的文章拼加载参数。
        if (config == null || config.loadId != shared.acceptedLoadId) {
            if (!shared.refresh()) scope.launch { acceptContent(screenModel.session, ensureLoaded = true) }
            return
        }
        val article = state.currArticle
        when {
            (article == null || config.html == null) && desktopDirect -> rssActions.onWebViewReload?.invoke()
            article == null || config.html == null -> callbacks.host?.reload()
            else -> shared.refresh()
        }
    }

    // 窗口动作实现集 (每重组重建): 稳定容器经它读当前回调与数据
    val windowActionImpls = rememberUpdatedState(
        RssWindowActionImpls(
            refresh = { refreshCurrent() },
            toggleStar = { toggleStar(confirmDelete = false) },
            readAloud = { htmlProvider ->
                scope.launch {
                    // 朗读中再点 = 停止 (对照原版 readAloud 分支)
                    if (tts.isSpeaking) {
                        tts.stop()
                    } else {
                        val html = htmlProvider()
                        if (!html.isNullOrBlank()) {
                            tts.speak(Ksoup.parse(html).textArray().joinToString("\n"))
                        }
                    }
                }
            },
            share = {
                val url = state.currArticle?.url ?: readingBook.tocUrl
                PlatformCapabilityProviders.get().shareText(url)
            },
            login = { showSourceLogin(readingBook.origin, source) },
        )
    )
    // 窗口工具栏动作 (2026-08-07): 刷新/收藏/朗读/分享/登录, 经 openRssReader 注入窗口。
    // 目录不在此列 (2026-10-09 用户拍板): 弹层在主窗口, 会被 RSS 独立窗口遮挡;
    // 目录入口只在移动端的页面外壳。
    // 动作容器按 entry.id 稳定 (同路由原窗口随 entry 存活); 平台 UI 线程回调经
    // scope.launch 归队主线程再碰 Compose 状态, onReadAloud 已自行 launch。
    rssActions = remember(entry.id) {
        RssToolbarActions(
            starred = inShelf,
            onStarToggle = { scope.launch { windowActionImpls.value.toggleStar() } },
            onRefresh = { scope.launch { windowActionImpls.value.refresh() } },
            onReadAloud = { htmlProvider -> windowActionImpls.value.readAloud(htmlProvider) },
            onShare = { scope.launch { windowActionImpls.value.share() } },
            onLogin = { scope.launch { windowActionImpls.value.login() } },
        )
    }

    // 工具栏星图标跟随收藏态: 窗口持有的是首次组合那个对象 (重建会丢失平台挂的 onStarChanged),
    // 所以同步字段而不重建对象。
    LaunchedEffect(inShelf) {
        rssActions.starred = inShelf
        rssActions.onStarChanged?.invoke(inShelf)
    }

    val actions = object : ReadRssUiActions {
        override fun onBack() {
            navigator.pop()
        }

        // 刷新: intro 与无正文规则对照原版 menu_rss_refresh 的 finish() → webView.reload();
        // 有正文规则按文本书当前章重载已有行为: 清当前篇正文缓存重新获取
        override fun onRefresh() {
            refreshCurrent()
        }

        // 目录: 弹文章列表 (弹窗内部共享阅读页 TocContent)
        override fun onToc() {
            openToc()
        }

        override fun onToggleStar() {
            toggleStar()
        }

        // 顶栏点击进详情 (对照本仓文本阅读菜单顶栏、视频播放页顶栏; 原版 RSS 阅读页无此入口)
        override fun onOpenBookInfo() {
            navigator.push(
                // 进详情页传可写副本, 不改会话只读的书籍状态
                AppRoute.BookInfo(readingBook.sessionCopy().toRouteRef()),
                resultKey = RouteResults.BOOK_INFO,
            )
        }

        // 分享: 优先当前文章地址, 回退 tocUrl (对照原版 menu_share_it)
        override fun onShare() {
            val url = state.currArticle?.url ?: readingBook.tocUrl
            PlatformCapabilityProviders.get().shareText(url)
        }

        // 朗读: 抓 WebView 当前 DOM 文本交 TTS (对照原版 readAloud)
        override fun onReadAloud() {
            if (tts.isSpeaking) {
                tts.stop()
                return
            }
            val host = callbacks.host
            if (host == null) {
                Toasters.get().toast("当前平台暂不支持：朗读")
                return
            }
            host.evaluateJavascript("document.documentElement.outerHTML") { raw ->
                val html = EscapeUtils.unescapeJson(raw.orEmpty()).replace("^\"|\"$".toRegex(), "")
                if (html.isBlank()) return@evaluateJavascript
                tts.speak(Ksoup.parse(html).textArray().joinToString("\n"))
            }
        }

        override fun onOpenInBrowser() {
            val url = state.currArticle?.url ?: readingBook.tocUrl
            PlatformCapabilityProviders.get().openExternalUrl(url)
        }

        override fun onLogin() {
            // 统一登录入口: URL 登录桌面端直开登录窗口 (2026-08-07); 表单登录弹 Overlay
            // (源按 book.origin 查库, 已加载的 source 直接参与短路判断)
            showSourceLogin(readingBook.origin, source)
        }
    }

    // 桌面端: 内容就绪后直开 RSS 窗口 (2026-08-07 用户拍板: 去外壳, 功能入窗口工具栏);
    // 窗口已开时后续每次明确加载结果更新原窗口; webConfig 身份相同不重复加载。
    LaunchedEffect(state.webConfig) {
        val config = state.webConfig ?: return@LaunchedEffect
        if (!desktopDirect) return@LaunchedEffect
        val js = state.source?.contentRule?.webJs
        if (!rssWindowOpened) {
            val opened = PlatformCapabilityProviders.get().openRssReader(
                book = readingBook,
                chapter = state.currArticle,
                url = config.url,
                html = config.html,
                headerMap = config.headerMap,
                actions = rssActions,
                js = js,
            )
            if (opened) {
                rssWindowOpened = true
            } else {
                // 平台未处理 (不应发生): 回退页面外壳
                showShell = true
            }
        } else {
            PlatformCapabilityProviders.get().updateRssReader(
                book = readingBook,
                actions = rssActions,
                url = config.url,
                html = config.html,
                headerMap = config.headerMap,
                js = js,
            )
        }
    }

    // 桌面端无外壳: 加载失败 toast, 并经窗口更新通路承载本次失败 (安全转义正文, 无源脚本);
    // 移动端由外壳 ContentArea 显示错误文本。
    LaunchedEffect(state.error) {
        val error = state.error ?: return@LaunchedEffect
        Toasters.get().toast(error)
        if (desktopDirect && rssWindowOpened) {
            val url = state.currArticle?.url ?: readingBook.tocUrl
            PlatformCapabilityProviders.get().updateRssReader(
                book = readingBook,
                actions = rssActions,
                url = url,
                html = errorDocumentHtml(error),
                headerMap = emptyMap(),
                js = null,
            )
        }
    }

    // 路由出栈 → 关闭 RSS 窗口 (桌面端直开窗, onDetach 由平台实现挂接; 移动端为 no-op)。
    // 挂"在栈期间" (STARTED): 被压栈不关窗, 对照原版 Activity 存活
    OnRouteLifecycle(onLeave = { rssActions.onDetach?.invoke() })

    if (showShell) {
        ReadRssScreen(
            state = state,
            actions = actions,
            platformWebViewSlot = { config ->
                LocalWebViewSlot.current(config, Modifier.fillMaxSize(), callbacks)
            },
        )
    }

    // 目录弹窗 (全高底部弹窗, 与阅读页/音频页同一份 TocContent; 选篇同上)
    if (showTocDialog) {
        TocDialogHost(
            book = readingBook,
            navigator = navigator,
            onOpenChapter = { chapter, _, _, _ ->
                showTocDialog = false
                // 弹窗同样在点击时冻结书键与章址; 失效目标拒绝, 不回退旧序号
                val bookKey = BookContentKey(readingBook.bookUrl, readingBook.origin)
                val chapterUrl = chapter?.url
                if (!chapterUrl.isNullOrEmpty()) {
                    scope.launch {
                        selectTocChapter(
                            screenModel.session,
                            ChapterSelection(bookKey, chapterUrl, 0),
                        )
                    }
                }
            },
            onDismiss = { showTocDialog = false },
        )
    }

    // 取消收藏二次确认 (对照原版 AppConfig.bookInfoDeleteAlert 分支)
    if (showDeleteConfirm) {
        AppAlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = stringResource(Res.string.draw),
            message = stringResource(Res.string.sure_del),
            okButton = AlertButton(stringResource(Res.string.ok)) { removeFromShelf() },
            cancelButton = AlertButton(stringResource(Res.string.cancel)) {},
        )
    }
}

/**
 * 失败终态的错误正文 (文本经 HTML 转义后拼入, 无脚本/无样式依赖; 窗口承载用)。
 */
private fun errorDocumentHtml(message: String): String {
    val escaped = Entities.escape(message)
    return """
        <!DOCTYPE html>
        <html>
        <head><meta charset="utf-8"></head>
        <body>
            <p>$escaped</p>
        </body>
        </html>
    """.trimIndent()
}

/**
 * 窗口工具栏动作实现集 (每重组重建): 稳定的窗口动作容器 (按 entry.id remember 的
 * RssToolbarActions) 经 rememberUpdatedState 持有本实现集, 调用时读到最新回调/数据。
 */
private class RssWindowActionImpls(
    val refresh: () -> Unit,
    val toggleStar: () -> Unit,
    val readAloud: (suspend () -> String?) -> Unit,
    val share: () -> Unit,
    val login: () -> Unit,
)

/**
 * 书源 `contentRule.shouldOverrideUrlLoading` 跳转拦截 (对照原版 CustomWebViewClient.interceptUrl)。
 *
 * 返回 true = 已被 JS 处理, WebView 不再加载。jsbridge scheme 一律放行 (原版同)。
 * JS 在 WebView 线程同步执行, 与原版一致 (原版也是在 shouldOverrideUrlLoading 里同步跑)。
 */
private fun interceptUrl(
    url: String,
    source: BookSource?,
    scope: kotlinx.coroutines.CoroutineScope,
): Boolean {
    val js = source?.contentRule?.shouldOverrideUrlLoading
    if (source != null && !js.isNullOrBlank()) {
        val result = runCatching {
            runScriptWithContext(scope.coroutineContext) {
                source.evalJS(js) {
                    put("java", createRssJsBinding(source, RssJsActions(scope)))
                    put("url", url)
                }.toString()
            }
        }.onFailure {
            AppLog.put("${source.getTag()}: url跳转拦截js出错", it)
        }.getOrNull()
        if (result.isTrue()) return true
    }
    // jsbridge 交回 WebView 自己处理; 其余非 http scheme 由平台 slot 决定 (原版走 shouldOverrideUrl)
    return false
}
