package io.legado.app.ui.route

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.Bookmark
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.toast.Toasters
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.book.bookmark.BookmarkDialog
import io.legado.app.ui.book.manage.UnshelvedBookExitDialog
import io.legado.app.ui.book.manage.addUnshelvedToShelf
import io.legado.app.ui.book.manage.discardUnshelvedAndExit
import io.legado.app.ui.book.manage.exitRoute
import io.legado.app.ui.book.manga.MangaReaderScreenContent
import io.legado.app.ui.book.manga.MangaReaderScreenModel
import io.legado.app.ui.book.manga.MangaReaderUiEvent
import io.legado.app.ui.book.manga.config.MangaColorFilterDialog
import io.legado.app.ui.book.manga.config.MangaFooterSettingDialog
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.book.read.config.ClickRegionalConfigDialogHost
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.platform.AppBackHandler
import io.legado.app.ui.dialog.NumberPickerDialog
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.OnRouteLifecycle
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.SystemBarsPolicy
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.contentKey
import io.legado.app.ui.root.toRouteRef
import kotlinx.coroutines.launch
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.cloud_progress_exceeds_current
import legado.ui.generated.resources.no
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.pre_download
import legado.ui.generated.resources.setting_manga_auto_page_speed
import legado.ui.generated.resources.sync_book_progress_t
import legado.ui.generated.resources.unlimited
import org.jetbrains.compose.resources.stringResource

/**
 * 漫画阅读页 shared 路由入口。
 * 通过 [ScreenModelStore] 复用 [MangaReaderScreenModel], 渲染 [MangaReaderScreenContent]。
 *
 * 对照 app 端 [io.legado.app.ui.book.manga.ReadMangaActivity]:
 * - onActivityCreated viewModel.initData → Init 事件
 * - Content LaunchedEffect 监听换源回填
 * - MangaMenuAction.ADD_BOOKMARK → buildBookmark + BookmarkDialog
 * - onLongTap → saveImage (平台文件选择器 + 平台 saveImage)
 * - MangaMenuAction.HORIZONTAL_SCROLL → toggleHorizontal
 * - 目录: 窄屏 TocDialogHost 弹窗 (对照原版 push Toc 带 resultKey → OpenChapter 事件); 换源 push 带 resultKey 回填源
 */
@Composable
fun MangaReaderRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.MangaReader
    // asBook() 对搜索书每次新建实例, remember(route) 让同一路由内保持同一份
    val book = remember(route) { route.book.asBook() }

    val screenModel = screenModelStore.getOrCreateTyped(entry) { MangaReaderScreenModel() }
    val state by screenModel.state.collectAsState()
    val batteryLevel by screenModel.batteryLevel.collectAsState()
    val systemTime by screenModel.systemTime.collectAsState()
    // 栈顶判定改为响应式: collectAsState 订阅 backStack, 栈变化触发重组刷新 lambda 捕获值
    val backStack by navigator.backStack.collectAsState()
    val isTopEntry = backStack.lastOrNull()?.id == entry.id
    val scope = rememberCoroutineScope()

    // 目标与定位一起交模型: 换书/同书新定位/同书目录选章由引擎按冻结内容键与
    // Session 完整目录分类; 目录选章只传本条章址, 不把路由旧序号当权威。
    suspend fun accept(r: AppRoute.MangaReader) {
        screenModel.acceptRouteContent(
            book = r.book,
            key = r.book.contentKey,
            chapterIndex = r.chapterIndex,
            chapterPos = r.chapterPos,
            tocSelection = r.tocSelection?.takeIf { it.bookKey == r.book.contentKey },
        )
    }
    // 首次按自身参数执行; 宿主重建已接纳过本目标的模型不重放旧定位。
    // 之后每次复用导航都执行 —— 复用导航参数可能与上次完全相同
    // (如反转目录后再选同一序号), 按参数值做键会静默丢掉这次选择
    LaunchedEffect(Unit) {
        if (!screenModel.hasAcceptedRouteContent) accept(route)
        navigator.newIntentsFor(entry.id).collect { intent ->
            (intent as? AppRoute.MangaReader)?.let { accept(it) }
        }
    }

    // 冷恢复种子跟随当前已接纳书籍 (含换源/目录提交后的独立快照); 不产生新导航/转场。
    LaunchedEffect(entry.id) {
        screenModel.acceptedBookRef.collect { ref ->
            if (ref != null) navigator.updateBookRef(entry.id, ref)
        }
    }

    // 订阅子页结果回填 (对照 ReadMangaActivity.Content LaunchedEffect + VideoPlayRoute)
    LaunchedEffect(Unit) {
        navigator.resultsFor(entry.id).collect { result ->
            when (result.key) {
                RouteResults.CHANGE_SOURCE -> {
                    // 换源回传新 source + book + toc: 必须走 changeTo 完成迁移+落库,
                    // 只 initMangaData 会丢目录并在书架残留旧书
                    (result.payload as? RouteResultPayload.ChangeSource)?.let { cs ->
                        screenModel.dispatch(
                            MangaReaderUiEvent.ChangeSource(cs.source, cs.book, cs.toc)
                        )
                    }
                }

                RouteResults.BOOK_INFO -> when (result.payload) {
                    // 书籍详情返回: 删书透传退出, 未删补载缺失章节 (对照原版
                    // ReadMangaActivity.bookInfoActivity 回调: RESULT_OK → setResult(DELETED)+finish,
                    // else → loadOrUpContent)
                    is RouteResultPayload.Deleted -> navigator.pop()
                    is RouteResultPayload.Ok -> navigator.pop(RouteResultPayload.Deleted)
                    else -> screenModel.loadOrUpContent()
                }
            }
        }
    }

    // 阅读计时 + 离开时落库/上传进度/取消预下载 (对照 app 端 onResume ReadTimeRecorder.start /
    // onPause ReadTimeRecorder.end + saveRead + uploadProgress + cancelPreDownloadTask)。
    // 挂本页 Lifecycle 的可见期 (RESUMED): 压栈 (顶栏进详情/换源) 与退到后台都按 onPause 收尾,
    // 否则计时继续走、预下载继续把正文写回刚清掉的缓存目录
    OnRouteLifecycle(
        minState = Lifecycle.State.RESUMED,
        onEnter = { screenModel.onEnter() },
        onLeave = { screenModel.onLeave() },
    )

    // 云进度同步确认对话框 (对照 app 端 ReadMangaActivity.sureNewProgress)
    var syncProgress by remember { mutableStateOf<BookProgress?>(null) }
    LaunchedEffect(screenModel) {
        ReadBookEvents.newProgressConfirm.collect { progress ->
            syncProgress = progress
        }
    }
    syncProgress?.let { progress ->
        AppAlertDialog(
            onDismissRequest = {
                screenModel.dismissSyncProgress()
                syncProgress = null
            },
            title = stringResource(Res.string.sync_book_progress_t),
            message = stringResource(Res.string.cloud_progress_exceeds_current),
            okButton = AlertButton(stringResource(Res.string.ok)) {
                screenModel.confirmSyncProgress(progress)
                syncProgress = null
            },
            cancelButton = AlertButton(stringResource(Res.string.no)) {
                screenModel.dismissSyncProgress()
                syncProgress = null
            },
        )
    }

    // 返回栈由导航器统一管理; 目录派发独立 BookRef 快照 + resultKey
    var showAddToShelfDialog by remember { mutableStateOf(false) }
    var unshelvedExitBusy by remember { mutableStateOf(false) }
    val onBack: () -> Unit = {
        if (!unshelvedExitBusy) {
            val exitBook = screenModel.currentBook ?: book
            when {
                !exitBook.isNotShelf -> exitRoute(navigator)
                !AppConfigProviders.get().showAddToShelfAlert -> {
                    unshelvedExitBusy = true
                    exitBook.sessionCopy().discardUnshelvedAndExit(
                        navigator = navigator,
                        onFinished = { unshelvedExitBusy = false },
                    )
                }
                else -> showAddToShelfDialog = true
            }
        }
    }
    AppBackHandler(enabled = isTopEntry) { onBack() }
    // 目录弹窗显示开关 (窄屏目录入口, 对照阅读页 ReaderDialogEvent.Toc → TocDialogHost)
    var showTocDialog by remember { mutableStateOf(false) }
    val onOpenToc: () -> Unit = {
        showTocDialog = true
    }
    // 顶栏标题点击进书籍详情 (对照 app 端 MangaMenu toolbar click → openBookInfoActivity;
    // 带 resultKey 接收删书透传/返回回执)
    val onOpenBookInfo: () -> Unit = {
        navigator.push(
            AppRoute.BookInfo((screenModel.currentBook ?: book).toRouteRef()),
            resultKey = RouteResults.BOOK_INFO,
        )
    }

    // 书签编辑对话框状态 (对照 VideoPlayRoute pendingBookmark)
    var editingBookmark by remember { mutableStateOf<Bookmark?>(null) }
    // 颜色滤镜对话框 (对照 app 端 showDialogFragment<MangaColorFilterDialog>)
    var showColorFilterDialog by remember { mutableStateOf(false) }
    // 页脚配置对话框 (对照 app 端 showDialogFragment<MangaFooterSettingDialog>)
    var showFooterConfigDialog by remember { mutableStateOf(false) }
    // 预下载数量 / 自动翻页速度 数字选择框 (对照 app 端 showNumberPickerDialog)
    var showPreDownloadDialog by remember { mutableStateOf(false) }
    var showAutoPageSpeedDialog by remember { mutableStateOf(false) }
    // 点击区域配置 (对照 app 端 showDialogFragment<ClickActionConfigDialog>)
    var showClickRegionDialog by remember { mutableStateOf(false) }

    // 本批内容固定的书/书源: 取图/预载/长按保存都用它。state 在异步 lambda 内读到的是活值,
    // 必须先取进局部再捕获 —— 换源后 currentBook/currentSource 已是新书源, 旧批图片不能拿它
    // 去取图/写缓存/保存 (I2 同源错误)
    val contentBook = state.contentBook
    val contentSource = state.contentSource

    MangaReaderScreenContent(
        bookName = state.bookName,
        chapterTitle = state.chapterTitle,
        items = state.items,
        curFinish = state.curFinish,
        book = contentBook,
        bookSource = contentSource,
        curChapterIndex = state.curChapterIndex,
        chapterSize = state.chapterSize,
        horizontal = state.horizontal,
        autoPageSpeed = state.autoPageSpeed,
        loadState = state.loadState,
        prevLoadState = state.prevLoadState,
        nextLoadState = state.nextLoadState,
        positionRequest = state.positionRequest,
        contentEpoch = state.contentEpoch,
        contentBookUrl = state.contentBookUrl,
        contentGeneration = state.contentGeneration,
        batteryLevel = batteryLevel,
        systemTime = systemTime,
        currentPage = state.currentPage,
        pageCount = state.pageCount,
        progressPercent = state.progressPercent,
        centerPage = state.centerPage,
        colorFilterConfig = state.colorFilterConfig,
        grayEnabled = state.grayEnabled,
        footerConfig = state.footerConfig,
        hideMangaTitle = state.hideMangaTitle,
        disablePageAnim = state.disablePageAnim,
        gifAutoNext = state.gifAutoNext,
        preDownloadNum = state.preDownloadNum,
        hasReview = state.hasReview,
        clickActionConfig = state.clickActionConfig,
        onBack = onBack,
        // 键盘快捷键仅栈顶路由响应 (对照小说阅读端 isTopEntry, 目录/详情等子页在栈顶时不翻背景的书)
        isTopEntry = { isTopEntry },
        // 菜单显隐 → 系统栏显隐 (对照原版 ReadMangaActivity.upSystemUiVisibility(menuIsVisible)
        // → toggleSystemBar: 菜单显示恢复状态栏/导航栏, 菜单隐藏沉浸式全屏)
        onMenuVisibleChange = { visible ->
            PlatformServiceProviders.get().window.setSystemBars(
                if (visible) SystemBarsPolicy.Default else SystemBarsPolicy.Hidden
            )
        },
        onPrevChapter = { screenModel.dispatch(MangaReaderUiEvent.PrevChapter) },
        onNextChapter = { screenModel.dispatch(MangaReaderUiEvent.NextChapter) },
        onCenterItemChanged = { item, reanchored, owner ->
            screenModel.onCenterItemChanged(item, reanchored, owner)
        },
        onPositionRequestConsumed = { request -> screenModel.onPositionRequestConsumed(request) },
        onSeekToPage = { index, owner ->
            screenModel.seekToPage(index, owner)
        },
        isOwnerCurrent = { screenModel.isOwnerCurrent(it) },
        onRetry = { screenModel.dispatch(MangaReaderUiEvent.Retry) },
        onRetryAdjacent = { screenModel.loadOrUpContent() },
        onRefresh = { screenModel.dispatch(MangaReaderUiEvent.Refresh) },
        onOpenToc = onOpenToc,
        onOpenBookInfo = onOpenBookInfo,
        onAddBookmark = {
            screenModel.buildBookmark()?.let { editingBookmark = it }
        },
        onSaveImage = { url ->
            scope.launch {
                runCatching {
                    when (screenModel.platformRenderer?.saveImage(
                        url, contentBook, contentSource
                    )) {
                        true -> Toasters.get().toast("保存成功")
                        false -> Toasters.get().toast("保存失败")
                        null -> Unit
                    }
                }.onFailure {
                    AppLog.put("保存图片出错\n${it.message}", it)
                    Toasters.get().toast("保存失败")
                }
            }
        },
        onToggleHorizontal = { screenModel.toggleHorizontal() },
        onToggleHideTitle = { screenModel.toggleHideTitle() },
        onToggleDisablePageAnim = { screenModel.toggleDisablePageAnim() },
        onToggleGifAutoNext = { screenModel.toggleGifAutoNext() },
        onOpenColorFilter = { showColorFilterDialog = true },
        onOpenFooterConfig = { showFooterConfigDialog = true },
        onOpenPreDownloadNum = { showPreDownloadDialog = true },
        onOpenAutoPageSpeed = { showAutoPageSpeedDialog = true },
        onOpenClickRegionConfig = { showClickRegionDialog = true },
        onOpenReview = {
            // 对照 Activity openReview: viewModel.openCommentDialog → ReviewListDialog(book, chapter, 0)
            val chapter = screenModel.currentChapter
            PlatformCapabilityProviders.get().showReviewListDialog(book, chapter, 0)
        },
        preloadImage = screenModel.preloadImage,
        imageSlot = { url, modifier, horizontal, colorFilterConfig, grayEnabled, onLoadState, retryTick, onProgress ->
            screenModel.platformRenderer?.Image(
                url = url,
                modifier = modifier,
                horizontal = horizontal,
                book = contentBook,
                source = contentSource,
                colorFilterConfig = colorFilterConfig,
                grayEnabled = grayEnabled,
                onLoadState = onLoadState,
                retryTick = retryTick,
                onProgress = onProgress,
            )
        },
    )

    // 书签编辑对话框 (对照 VideoPlayRoute BookmarkDialog + app addBookmark)
    editingBookmark?.let { bookmark ->
        BookmarkDialog(
            bookmark = bookmark,
            showDelete = false,
            onConfirm = { updated ->
                scope.launch {
                    runCatching { AppDbProviders.get().bookmarkDao.insert(updated) }
                        .onFailure { AppLog.put("保存书签出错\n${it.message}", it) }
                }
                editingBookmark = null
            },
            onDismiss = { editingBookmark = null },
        )
    }

    // 颜色滤镜对话框 (对照 app 端 MangaColorFilterDialog)
    if (showColorFilterDialog) {
        MangaColorFilterDialog(
            config = state.colorFilterConfig,
            grayEnabled = state.grayEnabled,
            onColorFilterChange = { screenModel.updateColorFilter(it) },
            onGrayChange = { screenModel.updateGray(it) },
            onDismiss = { showColorFilterDialog = false },
        )
    }

    // 页脚配置对话框 (对照 app 端 MangaFooterSettingDialog)
    if (showFooterConfigDialog) {
        MangaFooterSettingDialog(
            config = state.footerConfig,
            onConfigChange = { screenModel.updateFooterConfig(it) },
            onDismiss = { showFooterConfigDialog = false },
        )
    }

    // 页级图片预载数量: 0 不限制, 1..30 有限窗口; 选到 0 时标题标示不限制。
    if (showPreDownloadDialog) {
        var picked by remember { mutableStateOf(state.preDownloadNum) }
        NumberPickerDialog(
            title = stringResource(Res.string.pre_download) +
                if (picked == 0) " · " + stringResource(Res.string.unlimited) else "",
            value = picked,
            range = 0..30,
            onValueChange = { picked = it },
            onConfirm = {
                screenModel.setPreDownloadNum(it)
                showPreDownloadDialog = false
            },
            onDismiss = { showPreDownloadDialog = false },
        )
    }

    // 自动翻页速度 (对照 app 端 showNumberPickerDialog(min=1, max=9999))
    if (showAutoPageSpeedDialog) {
        NumberPickerDialog(
            title = stringResource(Res.string.setting_manga_auto_page_speed),
            value = state.autoPageSpeed,
            range = 1..9999,
            onConfirm = {
                screenModel.setAutoPageSpeed(it)
                showAutoPageSpeedDialog = false
            },
            onDismiss = { showAutoPageSpeedDialog = false },
        )
    }

    // 点击区域配置 (对照 app 端 ReadMangaActivity 菜单 → showDialogFragment<ClickActionConfigDialog>,
    // 即时写入; 对话框销毁时的九宫格校验在宿主内做, 同原版 AppConfig.detectClickArea)
    if (showClickRegionDialog) {
        ClickRegionalConfigDialogHost(
            config = state.clickActionConfig,
            onConfigChange = { screenModel.updateClickActionConfig(it) },
            onDismiss = {
                showClickRegionDialog = false
                // 校验可能改写 MC, 漫画点击动作读 state 快照, 需跟上
                screenModel.refreshClickActionConfig()
            },
        )
    }

    // 目录弹窗 (对照阅读页 ReaderDialogEvent.Toc → TocDialogHost 全高底部弹窗;
    // 选章经 OpenChapter 事件处理, 关闭由宿主回调处理)
    if (showTocDialog) {
        TocDialogHost(
            // 必须用阅读器现行书籍, 不能用路由快照 book: 换源后 currentBook 换了 bookUrl,
            // 旧 url 的行已被删, 目录按旧 url 查库只会空白; 进度类字段也停在进入时的值
            book = screenModel.currentBook ?: book,
            navigator = navigator,
            // 反转/重排会让弹窗目录重新编号: 只把点击时冻结的章址交引擎, chapters 参数
            // 仅供本次点击解析 (不能当权威目录写回; 权威目录来自目标 Session)。
            onOpenChapter = { chapter, index, pos, chapters ->
                val chapterUrl = chapter?.url
                    ?: chapters.firstOrNull { it.index == index }?.url
                if (!chapterUrl.isNullOrEmpty()) {
                    showTocDialog = false
                    screenModel.selectTocChapter(chapterUrl, pos)
                }
            },
            onDismiss = { showTocDialog = false },
        )
    }

    if (showAddToShelfDialog) {
        val dialogBook = screenModel.currentBook ?: book
        UnshelvedBookExitDialog(
            bookName = dialogBook.name,
            busy = unshelvedExitBusy,
            onDismissRequest = { showAddToShelfDialog = false },
            onAddToShelf = {
                unshelvedExitBusy = true
                dialogBook.sessionCopy().addUnshelvedToShelf(scope) { ok ->
                    unshelvedExitBusy = false
                    if (ok) showAddToShelfDialog = false
                }
            },
            onCancelExit = {
                unshelvedExitBusy = true
                dialogBook.sessionCopy().discardUnshelvedAndExit(
                    navigator = navigator,
                    onBeforeExit = { showAddToShelfDialog = false },
                    onFinished = { unshelvedExitBusy = false },
                )
            },
        )
    }
}
