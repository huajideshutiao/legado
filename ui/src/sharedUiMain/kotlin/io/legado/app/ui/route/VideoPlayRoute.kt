package io.legado.app.ui.route

import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalViewConfiguration
import io.legado.app.help.compat.CatVodPlaybackProviders
import io.legado.app.help.compat.CatVodPlaybackSnapshot
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.bookmark.BookmarkDialog
import io.legado.app.ui.book.manage.UnshelvedBookExitDialog
import io.legado.app.ui.book.manage.discardUnshelvedAndExit
import io.legado.app.ui.book.manage.exitRoute
import io.legado.app.ui.book.video.VideoPlayScreenModel
import io.legado.app.ui.book.video.VideoPlayerHostContainer
import io.legado.app.ui.book.video.VideoPlayerScreenContent
import io.legado.app.ui.compose.component.OverflowMenu
import io.legado.app.ui.compose.platform.AppBackHandler
import io.legado.app.ui.compose.platform.AppShortcutHandler
import io.legado.app.ui.compose.platform.MediaKeyLongPressState
import io.legado.app.ui.compose.platform.hasActiveBackLayer
import io.legado.app.ui.compose.platform.mediaPlaybackKeys
import io.legado.app.ui.compose.platform.rememberPainter
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.ImportStageDialog
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.OnRouteLifecycle
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.toRouteRef
import io.legado.app.utils.format
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.bookmark_add
import legado.ui.generated.resources.copy_play_url
import legado.ui.generated.resources.edit_book_source
import legado.ui.generated.resources.full_screen
import legado.ui.generated.resources.ic_refresh_black_24dp
import legado.ui.generated.resources.in_favorites
import legado.ui.generated.resources.log
import legado.ui.generated.resources.login
import legado.ui.generated.resources.out_favorites
import legado.ui.generated.resources.refresh
import legado.ui.generated.resources.review
import legado.ui.generated.resources.set_book_variable
import legado.ui.generated.resources.set_source_variable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * 视频播放页 shared 路由入口。
 * 通过 [ScreenModelStore] 复用 [VideoPlayScreenModel], 渲染 [VideoPlayerScreenContent]。
 *
 * 对照 app 端 [io.legado.app.ui.book.video.VideoPlayActivity]:
 * - onActivityCreated viewModel.initData → ShowBook 事件 + ScreenModel.shared.initData
 * - chapterListData/videoUrl/resolutions observe → ScreenModel state combine
 * - onBackPressedDispatcher 三级返回 (横屏→竖屏 / 全屏→退出全屏 / 否则 finish) →
 *   onBack 基于 state.isFullScreen 处理 (横竖屏属平台专属, 由 host 接入)
 * - onTitleClick → navigator.push(BookInfo)
 * - VideoTitleActions (refresh/shelf/overflowMenu) → titleActions slot 注入
 * - 菜单项 (fullScreen/login/copyPlayUrl/sourceVar/bookVar/editSource/review/bookmark/log) →
 *   ScreenModel 方法 (平台能力走 PlatformCapabilityProviders, 平台专属 Dialog 占位)
 *
 * 播放器渲染与横竖屏切换由当前平台的 VideoPlayPlatformProvider 提供。
 */
@Composable
fun VideoPlayRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.VideoPlay
    // 路由持有书籍对象，按路由身份固定初始化参数；直投目标没有书籍。
    val book = remember(route) { route.book?.asBook() }

    val screenModel = screenModelStore.getOrCreateTyped(entry) { VideoPlayScreenModel() }
    // 宿主重建后保留的模型按当前平台实例重绑 (旧界面的播放器/窗口入口不得沿用)
    LaunchedEffect(screenModel) { screenModel.rebindHost() }
    val state by screenModel.state.collectAsState()
    // 画面显示比例 (宽/高): 竖屏视频的播放区按 1:1 (见 VideoPlayerScreenContent)
    val videoAspectRatio by screenModel.videoAspectRatio.collectAsState()
    val scope = rememberCoroutineScope()

    // 按完整播放目标接纳内容 (单页复用后同一模型换目标): 同一本书/同一媒体输入不重装,
    // 同书新章/位置走轻量定位, 另一书/来源变化/直投↔书/地址或请求头或 mime 变化走完整交接。
    // 键里不带 Book 对象: Book 是可变实体, 同一本书加载后字段会变 (会误触发重装)。
    suspend fun accept(r: AppRoute.VideoPlay) {
        screenModel.acceptRouteTarget(
            target = r.playTarget,
            chapterIndex = r.chapterIndex,
            chapterPos = r.chapterPos,
            tocSelection = r.tocSelection,
        )
    }
    // 首次按自身参数执行; 之后每次复用导航都执行 (对照 onNewIntent), 参数相同的再次选择
    // 不能因为值相等被丢掉
    LaunchedEffect(Unit) {
        // 已接纳过目标的模型 = 宿主重建 (配置变化等) 复用的同一实例: 路由快照里的定位
        // 可能早已用过, 再执行一次会把用户后来切到的章拉回旧书签。新页面首帧没有目标,
        // 仍按路由参数接纳; 真正的新请求由复用导航通道送达
        if (!screenModel.hasAcceptedRouteTarget) accept(route)
        navigator.newIntentsFor(entry.id).collect { intent ->
            (intent as? AppRoute.VideoPlay)?.let { accept(it) }
        }
    }

    // 冷恢复种子跟随当前已接纳书籍 (含换源等引擎内部转绑后的独立快照); 不产生新导航。
    LaunchedEffect(entry.id) {
        screenModel.acceptedBookRef.collect { ref ->
            if (ref != null) navigator.updateBookRef(entry.id, ref)
        }
    }

    // 计时 + 落库上传 (对照 app onResume/onPause; onCleared 兜底释放播放器)。
    // 挂本页 Lifecycle 的可见期 (RESUMED): 压栈 (目录/详情/换源) 与退到后台都按 onPause 收尾,
    // 否则阅读计时在别的页面继续累计
    OnRouteLifecycle(
        minState = Lifecycle.State.RESUMED,
        onEnter = { screenModel.onResume() },
        onLeave = { screenModel.onPause() },
    )

    // 订阅子页结果回填 (对照 Activity bookInfoResult/sourceEditResult)
    LaunchedEffect(Unit) {
        navigator.resultsFor(entry.id).collect { result ->
            when (result.key) {
                RouteResults.CHANGE_SOURCE -> {
                    // 换源回传新 source + book + toc: 迁移落库并冻结新源身份后按外部章节装载
                    (result.payload as? RouteResultPayload.ChangeSource)?.let { cs ->
                        scope.launch {
                            try {
                                screenModel.changeSource(cs.source, cs.book, cs.toc)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                AppLog.put("换源失败\n${e.message}", e)
                                screenModel.shared.reportPlayError("换源失败: ${e.message}")
                            }
                        }
                    }
                }

                RouteResults.BOOK_SOURCE_EDIT -> {
                    // 书源编辑后直接采用回传的已保存对象 (不再按 origin 查库, 不再整页重初始化)
                    val source =
                        (result.payload as? RouteResultPayload.BookSourceEdit)?.source
                            ?: return@collect
                    screenModel.shared.upBookSource(source)
                }

                RouteResults.BOOK_INFO -> {
                    // 详情删除结果透传 (对照原版 bookInfoResult 的 RESULT_DELETED 分支,
                    // 与 ReaderRoute / MangaReaderRoute 同口径); 普通返回的元数据由
                    // acceptedBookRef 与 Session 观察统一同步。
                    if (result.payload is RouteResultPayload.Deleted) {
                        navigator.pop(RouteResultPayload.Deleted)
                    }
                }
            }
        }
    }

    // 系统级全屏真实态 (桌面为窗口实际全屏, 其他端 null → 页面意图): 退栈链必须按真实态分流,
    // 否则 ESC 退过窗口全屏后页面仍自认为全屏、多吞一次返回
    val systemFullScreen = screenModel.platform?.rememberSystemFullScreen()
        ?: state.isSystemFullScreen
    // 画中画真实态 (支持的端): 小窗内标题栏/选集网格同全屏一样整体隐藏, 只留画面;
    // 进入请求期同样按小窗渲染 —— 系统过渡动画拿到的那一帧不能还挂着标题栏与选集网格
    val pipEntering by screenModel.pipEntering.collectAsState()
    val pipState = screenModel.platform?.rememberIsInPictureInPicture(screenModel.controller)
    val isPip = pipState == true || pipEntering

    // 返回栈由导航器统一管理; 对照 Activity onBackPressedDispatcher 返回逻辑
    // (系统级全屏与窗口内全屏互斥: 当前是哪种全屏就退哪种, 退全屏后下次 ESC 才 pop)
    // 未入架书退出确认复用阅读页同一套: 同一开关、同一组文案、同样的入架/退出动作。
    // 判定只有这一份: 标题栏返回钮与系统返回键/ESC/手势共用 (两套判定会漂移)
    var showAddToShelfConfirm by remember { mutableStateOf(false) }
    var unshelvedExitBusy by remember { mutableStateOf(false) }
    val backAction: () -> Unit = {
        if (!unshelvedExitBusy) {
            val s = screenModel.state.value
            val curBook = screenModel.shared.curBook
            when {
                systemFullScreen -> screenModel.setSystemFullScreen(false)
                s.isFullScreen -> screenModel.setFullScreen(false)
                !s.isDirect && curBook != null && curBook.isNotShelf ->
                    if (AppConfigProviders.get().showAddToShelfAlert) {
                        showAddToShelfConfirm = true
                    } else {
                        unshelvedExitBusy = true
                        curBook.sessionCopy().discardUnshelvedAndExit(
                            navigator = navigator,
                            onFinished = { unshelvedExitBusy = false },
                        )
                    }

                else -> exitRoute(navigator)
            }
        }
    }
    val onBack: () -> Unit = backAction
    // 两种全屏互斥, 同时只可能有一种激活; 非栈顶不拦截 (栈内页面全程留在 Composition)
    val backStack by navigator.backStack.collectAsState()
    val isTopEntry = backStack.lastOrNull()?.id == entry.id
    val playbackOwner = remember(entry.id) { Any() }
    SideEffect {
        if (navigator.backStack.value.lastOrNull()?.id == entry.id) {
            screenModel.platform?.bindCurrentVideo(screenModel.controller)
        }
    }
    DisposableEffect(screenModel, playbackOwner, isTopEntry) {
        if (isTopEntry) {
            CatVodPlaybackProviders.register(playbackOwner) {
                if (navigator.backStack.value.lastOrNull()?.id != entry.id) return@register null
                val controller = screenModel.controller ?: return@register null
                if (screenModel.platform?.isPlaceholderController(controller) == true) return@register null
                val shared = screenModel.shared
                val identity = shared.playbackIdentity ?: return@register null
                if (identity.key.isEmpty()) return@register null
                val (position, duration) = controller.playbackPositionFor(identity) ?: return@register null
                if (shared.playbackIdentity !== identity || screenModel.controller !== controller ||
                    navigator.backStack.value.lastOrNull()?.id != entry.id
                ) return@register null
                CatVodPlaybackSnapshot(
                    title = identity.title,
                    episodeName = identity.episodeName,
                    url = identity.url,
                    key = identity.key,
                    position = position,
                    duration = duration,
                )
            }
        }
        onDispose { CatVodPlaybackProviders.unregister(playbackOwner) }
    }

    // 自动小窗 (openVideoPlayer isFloat=true): saveable「初始意图已接纳」事实在武装时记一次,
    // 进程重建后已接纳即不再武装 (不补开旧意图), 重开页面 = 新路由实例 = 新事实;
    // 同址重开的 true 请求不受该事实限制, 由 LegadoApp 的 openVideoPlayer 入口再武装。
    var autoPipInitialAccepted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(screenModel, route.isFloat) {
        if (route.isFloat && !autoPipInitialAccepted) {
            autoPipInitialAccepted = true
            screenModel.armAutoPictureInPicture(route.playTarget)
        }
    }
    val currentPipState by rememberUpdatedState(pipState)
    val currentStartable by rememberUpdatedState(
        screenModel.platform?.rememberPictureInPictureStartable(screenModel.controller)
    )

    // 自动小窗触发: 参与小窗的平台, 真实装源 + 平台必需前提齐备后, 走与手动钮同一条进入
    // 序列。等待只绑在当前待发目标上 (换目标/页面销毁即取消), 消费即清空; 已在系统小窗时
    // 请求即达成, 不调用进入 (用户关窗后无新 true 不补开)。媒体就绪取当前控制器自己的
    // 播放态流: 缓冲/未就绪时判 false 后, READY 会再发一次让它继续 (不再读 StateFlow.value
    // 的瞬时快照); 画面比例不设门槛 (纯音频/未知分辨率由 Android buildPipParams 按 16:9
    // 收敛, 手动路径同款)。
    val pendingAutoPipTarget by rememberUpdatedState(screenModel.autoPipRequestTarget)
    val pipController = screenModel.controller
    if (screenModel.platform?.participatesInPictureInPicture == true && pipController != null) {
        LaunchedEffect(screenModel, pendingAutoPipTarget, pipController) {
            if (pendingAutoPipTarget == null) return@LaunchedEffect
            combine(
                pipController.playback,
                snapshotFlow {
                    // 待发必须归属当前已接纳内容 (按冻结内容身份比对, 不看路由快照其它字段),
                    // 且本页仍是栈顶; 未在窗时还要求请求期未结束且平台当前可起。
                    val ownedAndTop = screenModel.autoPipRequestTarget != null &&
                        screenModel.isAutoPipRequestOwnedByAccepted() &&
                        backStack.lastOrNull()?.id == entry.id
                    val inPictureInPicture = currentPipState == true
                    val startable = !pipEntering && (currentStartable ?: true)
                    Triple(ownedAndTop, inPictureInPicture, startable)
                },
            ) { playing, gates ->
                val (owned, inPictureInPicture, startable) = gates
                // 媒体就绪: 本代输入已发布且播放器不处于未就绪/缓冲
                val mediaReady = !playing.idle && !playing.isBuffering &&
                    screenModel.shared.hasCurrentInput
                if (owned && (inPictureInPicture || (startable && mediaReady))) gates else null
            }.filterNotNull().collect { (_, inPictureInPicture, _) ->
                if (screenModel.consumeAutoPictureInPictureRequest(inPictureInPicture)) {
                    if (!inPictureInPicture) {
                        screenModel.enterPictureInPicture(scope) {
                            navigator.backStack.value.lastOrNull()?.id == entry.id &&
                                screenModel.isAcceptedMediaReady()
                        }
                    }
                }
            }
        }
    }
    AppBackHandler(enabled = isTopEntry) { backAction() }

    // 视频页键盘快捷键 (方向键/空格): 走共享 AppShortcutHandler 快捷键栈分发。
    // 与音频页 AudioPlayRoute 同类问题一并收拢 (2026-08 用户实测: 原 handleMediaKeys
    // 依赖 Compose 焦点链, 桌面端未持焦时按键可能完全无响应) —— 快捷键栈在
    // 桌面 Window onKeyEvent (Main.kt) / Android Activity dispatchKeyEvent
    // (BaseComposeActivity) 层无条件收键, 不依赖 Compose 焦点。
    // 键位 (对照原 handleMediaKeys 语义):
    //   ←/→ = seek ∓10s (← TRIGGER 按住连续后退; → 短按松开 seek +10s / 长按 当前倍速×2
    //   松手恢复, 长短按由 MediaKeyLongPressState 判定, 恢复原 handleMediaKeys 完整语义)
    //   ↑/↓ = 上/下一章; Space = 播放/暂停
    // 媒体键 preemptive=true 捕获阶段抢占: 与 Compose 焦点系统单一所有者 (点 ⋯ 后按空格
    // 不再弹菜单+暂停双触发); 弹层打开时 hasActiveBackLayer() 让位 (弹层方向键导航优先)。
    // Esc 由统一路由 (全屏优先退全屏) / handleBackKey 处理, 不在此注册。
    val keyLongPress = remember { MediaKeyLongPressState() }
    // 长按前倍速 (界面内临时捕获): 长按激活时记录, 松手恢复, 不覆盖用户已设倍速
    val prePressSpeed = remember { mutableStateOf(1f) }
    // 长短按阈值取平台 ViewConfiguration (与全应用 clickable 键盘长按手感一致)
    val longPressTimeoutMs = LocalViewConfiguration.current.longPressTimeoutMillis
    AppShortcutHandler(
        shortcuts = mediaPlaybackKeys,
        // 媒体键捕获阶段抢占 (preemptive=true), 弹层打开时让位 (菜单/对话框方向键导航优先);
        // 锁定态一并让位: 上一版 locked 只屏蔽鼠标手势, 空格/方向键仍能暂停、seek、
        // 切章、改倍速 —— 锁屏形同未锁
        enabled = { isTopEntry && !hasActiveBackLayer() && !screenModel.isLocked() },
        onKeyUp = { shortcut ->
            // 右方向键: 长按松开恢复倍速 / 窗口内松开执行短按 seek +10s (KeyUp 判定)
            if (shortcut.key == Key.DirectionRight) {
                keyLongPress.onRelease(
                    onShortPress = { screenModel.onSeekDelta(10_000L) },
                    onLongPressRelease = {
                        screenModel.onSpeedChange(prePressSpeed.value)
                        screenModel.onGestureText(null)
                    },
                )
            }
        },
    ) { shortcut ->
        when (shortcut.key) {
            Key.Spacebar -> screenModel.onPlayPause()
            Key.DirectionLeft -> screenModel.onSeekDelta(-10_000L)
            Key.DirectionRight -> keyLongPress.onPress(scope, longPressTimeoutMs) {
                // 长按激活: 记录长按前倍速, 切 当前倍速×2 (对齐手势长按语义, 见 VideoGestureController.onLongPress)
                // 倍速从控制器快照现取: 上一版读 UiState.playbackSpeed, 而除 app 外三端
                // 从不回灌该字段 → 永远读到 1f, 松手就把用户自设倍速抹成 1X
                prePressSpeed.value = screenModel.currentSpeed()
                val boosted = prePressSpeed.value * 2f
                screenModel.onSpeedChange(boosted)
                screenModel.onGestureText("%.1fX".format(boosted))
            }
            Key.DirectionUp -> screenModel.onPrevChapter()
            Key.DirectionDown -> screenModel.onNextChapter()
        }
    }

    // 对照 Activity onTitleClick: bookInfoResult.launch(IntentData.book=…) + **player?.pause()**。
    // 原版进详情前显式暂停播放器, 下沉时只留了 push → 声音一直播到详情页后面。
    // 只补这一个入口: 原版 onPause() 本身不暂停 (只结束计时 + saveRead + uploadProgress),
    // 所以“退后台继续出声”是原版行为, 不在这里改。
    val onTitleClick: () -> Unit = {
        // 直投无书: 没有详情页可去 (入口在直投态已不渲染, 这里只堆兼其他路径误调)。
        // 取引擎当前书而非路由旧快照: 换源后 bookUrl/origin 已随 Session 变更。
        val currentBook = screenModel.shared.curBook ?: book
        if (currentBook != null) {
            screenModel.onPausePlayback()
            navigator.push(
                AppRoute.BookInfo(currentBook.toRouteRef()),
                resultKey = RouteResults.BOOK_INFO,
            )
        }
    }
    // 对照 Activity editSource: sourceEditResult.launch
    val onEditSource: () -> Unit = {
        screenModel.shared.curBookSource?.let {
            navigator.push(
                AppRoute.BookSourceEdit(it.bookSourceUrl),
                resultKey = RouteResults.BOOK_SOURCE_EDIT,
            )
        }
    }
    // 对照 Activity openReview: viewModel.openCommentDialog → ReviewListDialog(book, chapter, 0)
    val onOpenReview: () -> Unit = {
        if (book != null) {
            val chapter = state.chapters.getOrNull(state.curChapterIndex)
            PlatformCapabilityProviders.get().showReviewListDialog(book, chapter, 0)
        }
    }

    // 平台对话框状态 (对照 TocRoute showLogDialog/editingBookmark)
    var showLogDialog by remember { mutableStateOf(false) }

    // 选集字数显示 (对照 app VideoChapterItem 读 AppConfig.tocCountWords)
    val countWords = remember { AppConfigProviders.get().tocCountWords }

    VideoPlayerScreenContent(
        bookName = state.bookName,
        curChapterIndex = state.curChapterIndex,
        videoAspectRatio = videoAspectRatio,
        onBack = onBack,
        onPrevChapter = screenModel::onPrevChapter,
        onNextChapter = screenModel::onNextChapter,
        videoRenderSlot = { modifier ->
            val controller = screenModel.controller
            val platform = screenModel.platform
            if (controller != null && platform != null) {
                VideoPlayerHostContainer(platform, controller, screenModel, modifier) {
                    navigator.backStack.value.lastOrNull()?.id == entry.id
                }
            }
        },
        onTitleClick = onTitleClick,
        // 系统级全屏与画中画同样隐藏标题栏与选集网格 (两者视觉上都需要视频占满)
        isFullScreen = state.isFullScreen || systemFullScreen || isPip,
        chapters = state.chapters,
        displayTitles = state.displayTitles,
        countWords = countWords,
        onOpenChapter = screenModel::onOpenChapter,
        titleActions = {
            // 对照 app VideoTitleActions: refresh + shelf + OverflowMenu
            // (直投态不渲染刷新与上架: 没有章节可重新解析, 也没有一本书可上架)
            if (!state.isDirect) {
                IconButton(onClick = screenModel::onRefreshChapter) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_refresh_black_24dp),
                        contentDescription = stringResource(Res.string.refresh),
                        tint = AppTheme.colors.primaryText,
                    )
                }
                IconButton(onClick = { screenModel.onToggleShelf() }) {
                    Icon(
                        painter = rememberPainter(
                            if (state.inShelf) "ic_star" else "ic_star_border"
                        ),
                        contentDescription = stringResource(
                            if (state.inShelf) Res.string.in_favorites else Res.string.out_favorites
                        ),
                        tint = AppTheme.colors.primaryText,
                    )
                }
            }
            VideoOverflowMenu(
                isDirect = state.isDirect,
                hasLogin = screenModel.shared.curBookSource?.hasLogin() == true,
                hasReview = !screenModel.shared.curBookSource?.reviewRule?.reviewUrl.isNullOrBlank(),
                // 右上角菜单"全屏" = 窗口内全屏 (隐藏顶栏/选集网格, 对照 Activity toggleFullScreen);
                // 右下角按钮 = 系统级全屏 (onToggleSystemFullScreen, 覆盖任务栏) —— 用户拍板两者行为区分
                onFullScreen = screenModel::onToggleFullScreen,
                onLogin = screenModel::onShowLogin,
                onCopyPlayUrl = screenModel::onCopyPlayUrl,
                onSourceVariable = screenModel::onShowSourceVariable,
                onBookVariable = screenModel::onShowBookVariable,
                onEditSource = onEditSource,
                onReview = onOpenReview,
                onAddBookmark = screenModel::onAddBookmark,
                onAppLog = { showLogDialog = true },
            )
        },
    )

    // 导入链用户选择阶段 (webFile 书点"上架"时的下载导入): 阶段归模型, 本组合只呈现
    ImportStageDialog(screenModel.importStages)

    // 未入架书退出确认 (与阅读页同一套文案与开关): 确定=复用 onToggleShelf 入架留页, 取消=丢弃并退出
    if (showAddToShelfConfirm) {
        screenModel.shared.curBook?.let { curBook ->
            UnshelvedBookExitDialog(
                bookName = curBook.name,
                busy = unshelvedExitBusy,
                onDismissRequest = { showAddToShelfConfirm = false },
                onAddToShelf = {
                    unshelvedExitBusy = true
                    screenModel.onToggleShelf { ok ->
                        unshelvedExitBusy = false
                        if (ok) showAddToShelfConfirm = false
                    }
                },
                onCancelExit = {
                    unshelvedExitBusy = true
                    curBook.sessionCopy().discardUnshelvedAndExit(
                        navigator = navigator,
                        onBeforeExit = { showAddToShelfConfirm = false },
                        onFinished = { unshelvedExitBusy = false },
                    )
                },
            )
        }
    }

    // 日志对话框 (对照 TocRoute AppLogDialog)
    if (showLogDialog) {
        AppLogDialog(onDismiss = { showLogDialog = false })
    }

    // 书签编辑对话框 (对照 TocRoute BookmarkDialog + app addBookmark)
    state.pendingBookmark?.let { bookmark ->
        BookmarkDialog(
            bookmark = bookmark,
            showDelete = false,
            onConfirm = { updated ->
                scope.launch {
                    runCatching { AppDbProviders.get().bookmarkDao.insert(updated) }
                        .onFailure { AppLog.put("保存书签出错\n${it.message}", it) }
                }
                screenModel.clearPendingBookmark()
            },
            onDismiss = { screenModel.clearPendingBookmark() },
        )
    }
}

/**
 * 视频页溢出菜单 (对照 app 端 VideoTitleActions 中的 OverflowMenu)。
 */
@Composable
private fun VideoOverflowMenu(
    isDirect: Boolean,
    hasLogin: Boolean,
    hasReview: Boolean,
    onFullScreen: () -> Unit,
    onLogin: () -> Unit,
    onCopyPlayUrl: () -> Unit,
    onSourceVariable: () -> Unit,
    onBookVariable: () -> Unit,
    onEditSource: () -> Unit,
    onReview: () -> Unit,
    onAddBookmark: () -> Unit,
    onAppLog: () -> Unit,
) {
    OverflowMenu { dismiss ->
        VideoMenuItem(Res.string.full_screen) { dismiss(); onFullScreen() }
        // 直投态只留与“一条地址”相容的动作: 全屏 / 复制地址 / 日志。
        // 登录、源/书变量、编辑书源、书评、添加书签全部依赖书与书源, 一并隐去。
        if (!isDirect) {
            if (hasLogin) {
                VideoMenuItem(Res.string.login) { dismiss(); onLogin() }
            }
            VideoMenuItem(Res.string.copy_play_url) { dismiss(); onCopyPlayUrl() }
            VideoMenuItem(Res.string.set_source_variable) { dismiss(); onSourceVariable() }
            VideoMenuItem(Res.string.set_book_variable) { dismiss(); onBookVariable() }
            VideoMenuItem(Res.string.edit_book_source) { dismiss(); onEditSource() }
            if (hasReview) {
                VideoMenuItem(Res.string.review) { dismiss(); onReview() }
            }
            VideoMenuItem(Res.string.bookmark_add) { dismiss(); onAddBookmark() }
        } else {
            VideoMenuItem(Res.string.copy_play_url) { dismiss(); onCopyPlayUrl() }
        }
        VideoMenuItem(Res.string.log) { dismiss(); onAppLog() }
    }
}

@Composable
private fun VideoMenuItem(text: StringResource, onClick: () -> Unit) {
    DropdownMenuItem(onClick = onClick) {
        Text(stringResource(text), color = AppTheme.colors.primaryText)
    }
}

