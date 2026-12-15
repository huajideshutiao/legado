package io.legado.app.ui.route

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.constant.AppConst
import io.legado.app.constant.PageAnim
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isRemoteVideo
import io.legado.app.help.book.isMediaDirBook
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.HelpVersion
import io.legado.app.help.config.LocalConfigKeys
import io.legado.app.help.config.LocalConfigProviders
import io.legado.app.help.config.LocalConfigShared
import io.legado.app.help.config.LocalReadConfigProviders
import io.legado.app.help.config.ReadBookConfigProviders
import io.legado.app.help.config.ReadBookConfigShared
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.service.ServiceLaunchers
import io.legado.app.help.toast.Toasters
import io.legado.app.model.ActiveReadBookRegistry
import io.legado.app.model.ReadBookPlatforms
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.bookmark.BookmarkDialog
import io.legado.app.ui.book.read.CharsetDialog
import io.legado.app.ui.book.read.ContentEditDialog
import io.legado.app.ui.book.read.DownloadDialog
import io.legado.app.ui.book.read.EffectiveReplacesDialog
import io.legado.app.ui.book.read.EffectiveReplacesScreenModel
import io.legado.app.ui.book.read.EffectiveReplacesUiEvent
import io.legado.app.ui.book.read.ImageStyleDialog
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.book.read.ReadBookViewModelShared
import io.legado.app.ui.book.read.ReadConfigChange
import io.legado.app.ui.book.read.ReadMenuAction
import io.legado.app.ui.book.read.ReadMenuController
import io.legado.app.data.entities.Bookmark
import io.legado.app.ui.book.manage.ShelfDeleteConfirmDialog
import io.legado.app.ui.book.manage.ShelfDeleteRequest
import io.legado.app.ui.book.manage.confirmShelfDelete
import io.legado.app.ui.book.manage.startShelfDelete
import io.legado.app.ui.book.read.ReaderDialogEvent
import io.legado.app.ui.book.read.ReaderPlatformProvider
import io.legado.app.ui.book.read.ReaderPlatformProviders
import io.legado.app.ui.book.read.ReaderScreen
import io.legado.app.ui.book.read.ReaderScreenModel
import io.legado.app.ui.book.read.ReaderScreenModelRegistry
import io.legado.app.ui.book.read.ReaderSystemBarAppearanceEffect
import io.legado.app.ui.book.read.ReaderUiActions
import io.legado.app.ui.book.read.ReaderUiState
import io.legado.app.ui.book.read.UnderlineNoteBubbleHost
import io.legado.app.ui.book.read.SimulatedReadingDialog
import io.legado.app.ui.book.read.config.AutoReadActions
import io.legado.app.ui.book.read.config.AutoReadController
import io.legado.app.ui.book.read.config.AutoReadPanelDialogHost
import io.legado.app.ui.book.read.config.ChineseConverterSelectorDialog
import io.legado.app.ui.book.read.config.ClickRegionalConfigDialogHost
import io.legado.app.ui.book.read.config.CustomPageKeyDialogHost
import io.legado.app.ui.book.read.config.ReadAloudDialog
import io.legado.app.ui.book.read.page.SelectionGeometry
import io.legado.app.ui.book.read.page.TITLE_SIZE_EXTRA_SP
import io.legado.app.ui.book.read.page.delegate.ScrollPageDelegateCompose
import io.legado.app.ui.book.read.page.entities.PageDirectionShared
import io.legado.app.ui.book.read.page.turnPage
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.platform.AppBackHandler
import io.legado.app.ui.compose.platform.AppShortcutHandler
import io.legado.app.ui.compose.platform.KeyRepeatPolicy
import io.legado.app.ui.compose.platform.LocalEventBusProvider
import io.legado.app.ui.compose.platform.PageTurnThrottle
import io.legado.app.ui.compose.platform.VolumeKeyPageTurnHandler
import io.legado.app.ui.compose.platform.performBack
import io.legado.app.ui.compose.platform.readerDirectionalKeys
import io.legado.app.ui.compose.platform.rememberCustomPageKeys
import io.legado.app.ui.reader.ReaderDictWord
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.OnRouteLifecycle
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.toRouteRef
import io.legado.app.ui.widget.dialog.HelpDialog
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add_to_bookshelf
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.chapter_pay
import legado.ui.generated.resources.chapter_jump_confirm
import legado.ui.generated.resources.chapter_jump_confirm_msg
import legado.ui.generated.resources.check_add_bookshelf
import legado.ui.generated.resources.cloud_progress_exceeds_current
import legado.ui.generated.resources.draw
import legado.ui.generated.resources.name
import legado.ui.generated.resources.no
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.read_aloud_pause
import legado.ui.generated.resources.restore_last_book_process
import legado.ui.generated.resources.sync_book_progress_t
import legado.ui.generated.resources.yes
import org.jetbrains.compose.resources.stringResource

/**
 * 小说阅读器 shared 路由入口。
 *
 * 通过 [ScreenModelStore] 复用 [ReaderScreenModel]，渲染 [ReaderScreen]。
 * [ReadMenuState] 等平台依赖经 [ReaderPlatformProviders] 注入；各端入口必须在进入路由前注册。
 *
 * 对照 [TocRoute] 的 ScreenModel + dispatch + Screen 组合模式。
 */
@Composable
fun ReaderRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.Reader
    val provider = requireNotNull(ReaderPlatformProviders.getOrNull()) {
        "ReaderPlatformProvider must be registered before opening ReaderRoute"
    }

    // 平台绑定 (随宿主重建更换): provider 是当前注册实例, navigator 是当前导航器
    val menuControllerFactory: (ReaderScreenModel) -> ReadMenuController = { model ->
        provider.createMenuController(navigator, model)
    }
    val getBatteryLevel: () -> Int = { provider.getBatteryLevel() }
    // 搜索菜单"结果"按钮 → 打开全文搜索页 (对照原版 openSearchActivity:
    // 携带当前书/索引/结果列表, 免重搜; 列表仅首条 query 匹配时携带)
    val onOpenSearch: (ReaderScreenModel, Book, String?) -> Unit = { model, book, word ->
        // 带 resultKey 接收选中结果回写 (对齐 iOS/OHOS provider, 2026-08-06 修复漏接)
        navigator.push(
            AppRoute.SearchContent(
                index = model.searchResultIndex,
                word = word ?: model.searchContentQuery,
                initialResults = model.searchResultList?.takeIf { list ->
                    list.firstOrNull()?.query == model.searchContentQuery
                },
                book = book.toRouteRef(),
            ),
            resultKey = RouteResults.SEARCH_CONTENT,
        )
    }

    val screenModel = screenModelStore.getOrCreateTyped(entry) {
        // 电量/搜索入口由 acceptBinding 随宿主绑定注入, 模型构造期不需要 (也不再保留副本)
        ReaderScreenModel()
    }

    // 菜单控制器: **纯构造** (工厂只建对象, 不起订阅); UI 记着它并直接渲染
    val menuController = remember(screenModel, provider, navigator) {
        menuControllerFactory(screenModel)
    }

    // 接纳/激活/释放都在**已提交组合**的 Effect 里, 按绑定身份成对:
    // - 成功提交后: 模型接纳这条绑定 (provider/navigator/控制器/电量/搜索闭包),
    //   平台据此激活本窗口的 UI 绑定/订阅 (Android 的 activeMenuState 与页面变化订阅);
    // - 组合被放弃或换绑 (onDispose): 先让 provider 收回**这条**绑定的副作用, 再让模型放掉闭包。
    //   旧 provider 的释放只按 controller 身份定位, 不会经模型去拿新控制器。
    DisposableEffect(screenModel, provider, navigator, menuController) {
        screenModel.acceptBinding(
            provider = provider,
            navigator = navigator,
            controller = menuController,
            getBatteryLevel = getBatteryLevel,
            onOpenSearch = onOpenSearch,
        )
        provider.activateMenuController(screenModel, menuController)
        onDispose {
            provider.releaseMenuController(screenModel, menuController)
            screenModel.releaseBinding(provider, navigator, menuController)
        }
    }

    // 页面级副作用统一挂本页 Lifecycle, 不再挂组合存亡 (两者在单 Activity 架构下不是同一件事):
    //
    // ① 在栈内期间 (STARTED): 进页注册/退页释放, 对照原版 Activity onCreate/onDestroy。
    //    原先挂在 DisposableEffect 上, 判据是组合存亡 —— 转场期间被移出渲染列表、或宿主状态
    //    导致重新组合时, 副作用会跟着启停, 与本页实际是否在栈无关
    OnRouteLifecycle(
        minState = Lifecycle.State.STARTED,
        onEnter = {
            provider.onEnter(screenModel)
            // 注册为当前阅读屏 (鸿蒙 napi 回调/非 Compose 宿主取 screenModel 用)
            ReaderScreenModelRegistry.attach(screenModel)
        },
        onLeave = {
            ReaderDictWord.dismiss()
            ReaderScreenModelRegistry.detach(screenModel)
            provider.onExit(screenModel)
        },
    )

    // ② 可见期间 (RESUMED): 对照原版 Activity onResume/onPause。
    //    被压栈或退到后台即挂起: 先挂起自动翻页, 再做计时/落库/取消预下载。
    //    desktop/iOS/OHOS 的路由压栈与退后台不会销毁 ScreenModel, 因此只停可复用控制器,
    //    不调用 provider.onExit/dispose; 再次可见后恢复自动翻页, 页面与开关都不丢。
    //    Android 已由 Activity lifecycle observer 执行 autoPageStop/自动备份, 这里不重复触发平台副作用。
    OnRouteLifecycle(
        minState = Lifecycle.State.RESUMED,
        onEnter = {
            screenModel.onResume()
            if (AppConst.JS_PLATFORM != "android") {
                provider.autoPageResume(screenModel)
            }
        },
        onLeave = {
            if (AppConst.JS_PLATFORM != "android") {
                provider.autoPagePause(screenModel)
            }
            screenModel.onPause()
        },
    )

    // ③ 系统栏外观 (对照原版 BaseReadBookActivity.upSystemUiVisibility 的图标明暗分支与
    //    ReadBookActivity.upNavigationBarColor): 菜单/搜索菜单/底部弹层显隐与系统栏配置变更
    //    都会重算, 离开可见期恢复非阅读页规则。
    ReaderSystemBarAppearanceEffect(screenModel)

    // region 排版参数注入（对照原版 ContentTextView.onSizeChanged → ChapterProvider.upViewSize
    // + TextStyleProvider.upStyle）
    val density = LocalDensity.current
    val readBookConfig = LocalReadConfigProviders.current.readBookConfig
    // 排版视口单一来源：正文区（PageViewComposable 内 weight(1f) 布局占位子节点）实测尺寸，
    // 经 onTextAreaMeasured 上报。该正文区已被系统栏 inset + 页眉/页脚约束，实测值即原版
    // contentTextView.onSizeChanged 拿到的尺寸——同一布局系统同帧测量，与渲染严格同源，
    // 不再由「窗口高 − insets − 页眉 − 页脚」拼差值（各来源到达帧不同会造成配置多跳重排）。
    // null = 首帧尚未测量：保持当前排版不更新（布局依赖顺序——测量回调后重排收敛）。
    var textAreaSize by remember { mutableStateOf<IntSize?>(null) }
    // 配置变更即时触发：读回新配置后由 VM 比对，参数没变不重排
    var configVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        ReadBookEvents.configChange.collect { changes ->
            if (changes.any { it in relayoutChanges }) configVersion++
            // 正文处理参数变更 (简繁转换/替换规则/对齐等): 丢弃已处理正文重跑正文处理链
            // (对照原版 UP_CONFIG_LOAD_CONTENT → ReadBook.loadContent(resetPageOffset = false))
            if (ReadConfigChange.LOAD_CONTENT in changes) {
                screenModel.viewModel.reloadProcessedContent()
            }
        }
    }
    // 正文区实测尺寸 / 阅读配置变化 → 以新视口重排（VM 内部对高度-only 变化去抖，
    // 宽度变化即时，见 ReadBookViewModelShared.updateLayoutConfig）
    LaunchedEffect(
        screenModel, textAreaSize, configVersion, density, readBookConfig,
    ) {
        val textArea = textAreaSize ?: return@LaunchedEffect
        screenModel.viewModel.updateLayoutConfig(
            buildLayoutConfig(
                textArea, density, readBookConfig, screenModel.viewModel.pageAnim
            )
        )
    }
    // endregion

    // 目标与定位一起交模型: 换内容/同内容新定位/同内容无定位由模型按内容身份分类,
    // 定位统一在目标会话目录提交后才按章址施加 (未就绪时只暂存最新一次)。
    // textAreaSize 首次可用后才交: 首排必用实测视口 (杜绝默认视口先排版再整章重排);
    // 门槛按可用性做 key, 窗口 resize 只改尺寸本身, 不重发目标/定位。
    val textAreaReady = textAreaSize != null
    suspend fun accept(r: AppRoute.Reader) {
        screenModel.acceptRouteContent(
            ref = r.book,
            chapterIndex = r.chapterIndex,
            chapterPos = r.chapterPos,
            tocSelection = r.tocSelection,
        )
    }
    // 首次已接纳过的模型不重放: 只在本模型第一次组合完成时交初始路由, 之后只消费真实复用
    // 导航 (进程重建后 @Transient 目录选章自然丢弃, 不重放上次点击)。
    LaunchedEffect(textAreaReady, screenModel) {
        if (!textAreaReady) return@LaunchedEffect
        if (!screenModel.hasAcceptedRouteContent) accept(route)
        navigator.newIntentsFor(entry.id).collect { intent ->
            (intent as? AppRoute.Reader)?.let { accept(it) }
        }
    }

    // 换源/本地书重新定位后书籍身份变化: 更新本 entry 的冷恢复种子 (保持转场/entryId,
    // 不发新导航)。只按内容身份变化触发, 元数据/进度变化不重写种子。
    var seededBookKey by remember(entry.id) { mutableStateOf<BookContentKey?>(null) }
    LaunchedEffect(screenModel, entry.id) {
        screenModel.viewModel.book.collect { book ->
            if (book == null) return@collect
            val key = BookContentKey(book.bookUrl, book.origin)
            if (key == seededBookKey) return@collect
            seededBookKey = key
            // 种子用副本: 引擎工作副本会继续被进度/配置改写, 不能让路由快照与它别名
            navigator.updateBookRef(entry.id, book.sessionCopy().toRouteRef())
        }
    }

    // 界面状态按**当前菜单控制器实例**建立: 绑定换了就是新的一份, 不回用旧宿主的菜单状态
    val state = remember(screenModel, menuController) {
        ReaderUiState(
            viewModel = screenModel.viewModel,
            menuState = menuController.state,
            searchMenuState = screenModel.searchMenuState,
            selection = screenModel.selection,
            batteryLevel = screenModel.batteryLevel,
            clockText = screenModel.clockText,
        )
    }

    // actions 闭包捕获本次组合的控制器: 换绑后必须重建, 不能沿用旧宿主那份
    val actions = remember(navigator, screenModel, menuController) {
        object : ReaderUiActions {
            // 点击动作 0（默认中心区域）：显示菜单
            // 菜单显示时 ReadMenuOverlay 的 bg Box 拦截触摸调 onBgClick 收起，不经过本回调
            override fun onPageClick() {
                screenModel.showMenu()
            }

            override fun onImageLongPress(src: String, x: Float, y: Float) {
                provider.onImageLongPress(screenModel, src, x, y)
            }

            override fun onTextSelection(text: String, geometry: SelectionGeometry) {
                // 弹菜单事件链内同帧直传几何快照, 平台侧构造菜单请求 (批注气泡锚定用
                // 快照文字区域, 不从已变化/清空的选区反算)
                provider.onTextSelected(screenModel, text, geometry)
            }

            override fun onUnderlineTap(bookmark: Bookmark, anchor: Rect) {
                screenModel.onUnderlineTap(bookmark, anchor)
            }

            // 点按取消选择等手势分支：同步关平台浮动菜单（对照原版 ACTION_DOWN →
            // textActionMenu.dismiss 同步语义；事件链异步兜底仍保留，见下方
            // selectionDismissed 收集）
            override fun onDismissTextActionMenu() {
                provider.dismissTextActionMenu(screenModel)
            }

            // 非翻页类点击动作，对照 app 端 ReadView.click 走 callBack 的分支
            // 5/6 朗读上下段，已通过 provider 接入（对照 app 端 ReadAloud.prevParagraph/nextParagraph）
            override fun onPageAction(action: Int) {
                val menu = menuController.state
                when (action) {
                    5 -> provider.readAloudControls(navigator, screenModel)?.prevParagraph()
                    6 -> provider.readAloudControls(navigator, screenModel)?.nextParagraph()
                    7 -> menu.onTopMenuAction(ReadMenuAction.ADD_BOOKMARK)
                    9 -> menu.clickReplaceRule()
                    10 -> menu.clickCatalog()
                    11 -> menu.clickSearch()
                    13 -> menu.clickReadAloud()
                }
            }

            override fun onBack() {
                // 统一返回链: 先关顶层覆盖物 (阅读菜单/对话框/Popup) 再出栈,
                // 对齐原版 BACK 语义 (桌面端 Backspace/兜底 ESC 均经此链)
                performBack(navigator)
            }
        }
    }

    val scope = rememberCoroutineScope()

    // 阅读页取焦点：Compose 全应用无活动焦点节点时按键根本不进节点树
    // (FocusOwnerImpl.dispatchKeyEvent 取不到 KeyInput 节点直接 return false)，
    // 故本页在栈顶时（含从目录/换源返回后）都要重新请求
    val keyFocusRequester = remember { FocusRequester() }
    LaunchedEffect(entry.id) {
        navigator.backStack.collect { stack ->
            if (stack.lastOrNull()?.id == entry.id) {
                runCatching { keyFocusRequester.requestFocus() }
            }
        }
    }
    // 菜单按钮是 clickable，非触摸输入模式下点击会夺焦；收起菜单后要把焦点收回。
    // 批注气泡是可聚焦浮层 (要收按键与输入法)，它弹出期间活动窗口失焦，收起气泡同样要把焦点收回。
    // 一并订阅窗口焦点: 失焦期间请求的焦点可能被随后的失焦事件再清一次，回到前台时再收一次兜底。
    // 用 snapshotFlow 而非直接读 isVisible，避免整页跟着菜单动画重组
    val windowInfo = LocalWindowInfo.current
    LaunchedEffect(screenModel, menuController) {
        snapshotFlow {
            Triple(
                windowInfo.isWindowFocused,
                menuController.state.isVisible,
                screenModel.underlineBubble != null,
            )
        }.collect { (_, visible, bubbleVisible) ->
            if (!visible && !bubbleVisible) runCatching { keyFocusRequester.requestFocus() }
        }
    }

    // region 阅读页快捷键 (对照 app 端 ReadBookKeyHandler.onKeyDown)
    // 栈内页面全部留在组合中, 故非栈顶时必须失效, 否则目录/换源等子页里按方向键会翻背景的书;
    // 翻页键在菜单可见时不响应 (避免菜单滚动被阅读页消费)
    // 栈顶判定改为响应式: collectAsState 订阅 backStack, 栈变化驱动重组刷新下方消费点;
    // 旧写法 lambda 读 .value 不订阅 StateFlow, AppBackHandler 的 enabled 会停在过期值
    val backStack by navigator.backStack.collectAsState()
    val isTopEntry = backStack.lastOrNull()?.id == entry.id
    // 未入架书退出确认（对照原版 BaseReadActivity.finish：弹"加入书架"确认框，
    // 确定=入架后留在阅读界面不退出；取消=删除临时书后退出；关闭提示=留在阅读界面，
    // 书保持临时态，下次返回再弹框；退出后才由 onDestroy 路径兜底删除临时书）。
    // 返回键统一走 performBack → dispatchBackKey 分发到本拦截器，覆盖 ESC/系统返回/菜单返回按钮。
    //
    // 返回键拦截链 (对照原版 ReadBookActivity.onBackPressedDispatcher 五段链：
    // ③全文搜索段 → ①恢复跳转前进度 → ②朗读暂停 → ④自动翻页停止 → finish(未入架弹框/出栈)。
    // 用单个 handler + body 内按原版顺序逐段判定：lastBookProgress /
    // confirmRestoreProcess / 朗读态(平台静态字段) 均非响应式，放 enabled 会在组合期求值停在
    // 过期值；body 在按键时刻执行必然读到最新值，故 enabled 只做响应式栈顶判定。
    // 弹框/toast 文案在组合期预取 (onBack 非 @Composable 不能 stringResource)。
    val readAloudPauseText = stringResource(Res.string.read_aloud_pause)
    val currentBook by screenModel.viewModel.book.collectAsState()
    // 取消入架时的移出确认 (可删源本地书带勾选, 与详情页下架共用同一套)
    var shelfDeleteRequest by remember { mutableStateOf<ShelfDeleteRequest?>(null) }
    // 取消入架: 本地书先按需选是否删源文件再移出; 网文/远端视频书/目录书没有可删的本地源文件, 只移出记录
    val removeFromShelfAndExit: (Book) -> Unit = { target ->
        if (target.isLocal && !target.isRemoteVideo && !target.isMediaDirBook) {
            shelfDeleteRequest = startShelfDelete(target) { navigator.pop() }
        } else {
            screenModel.viewModel.removeFromBookshelf { navigator.pop() }
        }
    }
    AppBackHandler(enabled = isTopEntry) {
        // ⓪ 选区/图片菜单显示中: 返回键先取消选择 + 同步关平台浮动菜单, 不退出阅读页
        // (对照原版 textActionMenu 显示时 BACK 先 dismiss 菜单)。此前缺这一段, BACK 直接
        // navigator.pop() 整页出栈, 鸿蒙 ArkTS 叠层菜单要等退场动画结束 onDispose→onExit
        // 才被隐藏, 表现为"返回后动画播完菜单才关"。同步直调平台关菜单的理由同
        // onDismissTextActionMenu (isActive 下降沿 → selectionDismissed 事件链兜底仍在);
        // 判定口径与 ReadViewComposable 手势层一致 (isActive || imageMenuShowing)。
        if (screenModel.selection.isActive || screenModel.selection.imageMenuShowing) {
            provider.dismissTextActionMenu(screenModel)
            screenModel.selection.cancel()
            return@AppBackHandler
        }
        // ③ 全文搜索段 (原版五段链第一段: 搜索态 → 退出搜索态 + 恢复进入搜索前的进度)
        if (screenModel.isShowingSearchResult) {
            screenModel.exitSearchMenu()
            screenModel.restoreLastBookProcess()
            return@AppBackHandler
        }
        // ① 恢复跳转前进度 (原版: lastBookProgress != null && confirmRestoreProcess != false)
        if (screenModel.lastBookProgress != null && screenModel.confirmRestoreProcess != false) {
            screenModel.restoreLastBookProcess()
            return@AppBackHandler
        }
        // ② 朗读暂停 (原版: BaseReadAloudService.isPlay() = isRun && !pause, 暂停态不重复触发)
        val readBookPlatform = ReadBookPlatforms.get()
        if (readBookPlatform.isReadAloudRun && !readBookPlatform.isReadAloudPause) {
            readBookPlatform.pauseReadAloud()
            Toasters.get().toast(readAloudPauseText)
            return@AppBackHandler
        }
        // ④ 自动翻页停止 (原版: isAutoPage → autoPageStop)
        if (menuController.state.autoPage) {
            provider.autoPageStop(screenModel)
            return@AppBackHandler
        }
        // 未入架书退出确认 (原版 finish 的"加入书架"确认框，语义见上方注释)
        if (currentBook?.isNotShelf == true && AppConfigProviders.get().showAddToShelfAlert) {
            screenModel.postDialogEvent(ReaderDialogEvent.AddToShelfConfirm)
        } else {
            navigator.pop()
        }
    }
    // 方向键 (用户拍板 2026-08): 阅读键盘只保留方向键, PageUp/PageDown/Space 不再绑定;
    // 键位随翻页方向自适应——左右翻页模式 ←/→=翻页、↑/↓=章节切换;
    // 上下滚动模式 ↑/↓=翻页、←/→=章节切换 (原版 ReadBookKeyHandler 的 prevKeys/nextKeys
    // 含 ↑↓ 翻页, 用户拍板改为章节切换)。
    // 翻页去抖 (对照原版 ReadBookKeyHandler.keyPageDebounce: wait/maxWait=200ms、leading):
    // 方向键/自定义键/音量键共用同一个 pageTurnThrottle 窗口 (对照原版各键共用
    // nextPageDebounce/prevPageDebounce 实例), 按住连发另由 AppShortcuts 的按住过滤兜底;
    // 动画中按键由 delegate abortAnim 打断重翻 (对照原版 keyTurnPage → nextPageByAnim →
    // abortAnim 语义)。章节切换保留独立去抖, 防快速连按误触连切章。
    val pageTurnThrottle = remember { PageTurnThrottle() }
    val chapterTurnThrottle = remember { PageTurnThrottle() }
    AppShortcutHandler(
        shortcuts = readerDirectionalKeys,
        enabled = { isTopEntry && !menuController.state.isVisible },
    ) { shortcut ->
        // 分发时读当前翻页方向 (scroll=上下滚动, 其余=左右翻页), 不依赖重组
        val isScroll = screenModel.viewModel.isScrollPageAnim
        when (shortcut.key) {
            Key.DirectionLeft, Key.DirectionRight -> {
                val prev = shortcut.key == Key.DirectionLeft
                if (isScroll) {
                    // 上下滚动模式: ←/→ = 章节切换 (用户拍板)
                    // 方向键切章统一落到新章第一页: toLast=false 章首 + resetOffset=true
                    // 归零滚动偏移 (滚动模式下滑窗预载命中时默认保留偏移, 视觉上会延续
                    // 上一章滚动位置; 菜单/自动切章等入口保持原语义不动)
                    chapterTurnThrottle.tryTurn {
                        if (prev) {
                            screenModel.viewModel.moveToPrevChapter(
                                toLast = false, resetOffset = true
                            )
                        } else {
                            screenModel.viewModel.moveToNextChapter(resetOffset = true)
                        }
                    }
                } else {
                    // turnPage 内部优先走 pageDelegate.keyTurnPage(带动画), 无委托时直接位移页码
                    pageTurnThrottle.tryTurn {
                        screenModel.viewModel.turnPage(
                            if (prev) PageDirectionShared.PREV else PageDirectionShared.NEXT
                        )
                    }
                }
            }

            Key.DirectionUp, Key.DirectionDown -> {
                val up = shortcut.key == Key.DirectionUp
                if (isScroll) {
                    // 滚动模式: ↑/↓ = 小步滚动 (用户拍板: 一次整页难受),
                    // 1/3 视口 + 动画 (scrollByAnimated: 页内动画, 越界同步折算跨页)
                    pageTurnThrottle.tryTurn {
                        val pageH =
                            (screenModel.viewModel.curTextPage.value?.visibleHeight ?: 0).toFloat()
                        if (pageH > 0f) {
                            (screenModel.viewModel.pageDelegate as? ScrollPageDelegateCompose)
                                ?.scrollByAnimated(if (up) pageH / 3f else -pageH / 3f)
                        } else {
                            screenModel.viewModel.turnPage(
                                if (up) PageDirectionShared.PREV else PageDirectionShared.NEXT
                            )
                        }
                    }
                } else {
                    // 左右翻页模式: ↑/↓ = 章节切换 (用户拍板)
                    // 同滚动模式方向键切章: toLast=false + resetOffset=true, 新章从第一页开始
                    chapterTurnThrottle.tryTurn {
                        if (up) {
                            screenModel.viewModel.moveToPrevChapter(
                                toLast = false, resetOffset = true
                            )
                        } else {
                            screenModel.viewModel.moveToNextChapter(resetOffset = true)
                        }
                    }
                }
            }
        }
    }
    // 音量键翻页 (对照原版 ReadBookKeyHandler VOLUME_UP/DOWN 分支; 2026-08 用户拍板:
    // 恒生效不提供开关, 已移除 AppConfig.volumeKeyPage 配置读取, 始终拦截音量键翻页)
    // 长按策略 (2026-08 用户拍板): 与漫画页一致——TRIGGER 连翻 + 200ms 节流,
    // 接线收敛在共享 VolumeKeyPageTurnHandler (单击翻页 / 长按连翻节流 / 抬起消费)
    VolumeKeyPageTurnHandler(
        enabled = { isTopEntry && !menuController.state.isVisible },
        throttle = pageTurnThrottle,
    ) { volumeUp ->
        screenModel.viewModel.turnPage(
            if (volumeUp) PageDirectionShared.PREV else PageDirectionShared.NEXT
        )
    }
    // 自定义翻页键 (对照原版 ReadBookKeyHandler.onKeyDown 的 isPrevKey/isNextKey 最先判定,
    // 2026-08 键盘迁移时消费端被砍, 现恢复)。注册在方向键/音量键之后 → 快捷键栈顶优先,
    // 复刻原版"自定义键先于内置键判定"的覆盖语义 (如把 ← 绑成翻页可覆盖方向键默认行为)。
    // FILTER = 原版 event.repeatCount > 0 忽略; 菜单可见时不响应 (原版 menuLayoutIsVisible 守卫);
    // 翻页走与方向键/音量键共用的 pageTurnThrottle (对照原版 handleKeyPage → keyPageDebounce)。
    // 每次重组现读偏好 (对照原版每次按键现读 SharedPreferences), PageKeyDialog 确认后立即生效。
    val customPageKeys = rememberCustomPageKeys(KeyRepeatPolicy.FILTER)
    if (!customPageKeys.isEmpty()) {
        AppShortcutHandler(
            shortcuts = customPageKeys.shortcuts,
            enabled = { isTopEntry && !menuController.state.isVisible },
        ) { shortcut ->
            pageTurnThrottle.tryTurn {
                screenModel.viewModel.turnPage(
                    if (customPageKeys.isPrev(shortcut.key)) PageDirectionShared.PREV
                    else PageDirectionShared.NEXT
                )
            }
        }
    }
    // endregion

    // pointerInput(Unit) 长驻协程不随重组重启, 栈顶判定经 State 间接读拿最新值
    // (同 ReadViewComposable latestXxx 惯例)
    val latestIsTopEntry by rememberUpdatedState(isTopEntry)
    // 鼠标滚轮翻页: 仅上下滚动模式消费为连续滚动 (scrollBy: 行级滚动 + 页边界折算,
    // 滚过页底自动切页, 与拖拽滚动同一套折算互不干扰), 左右翻页模式不消费 (保持拖拽翻页);
    // 菜单可见时不消费, 让位菜单内列表滚动 (判定口径同 ReaderScreen 的 menuVisible:
    // 主菜单或搜索菜单根容器任一可见即让位); 非栈顶不消费, 对齐上方快捷键 enabled 守卫
    // (目录/换源等子页半透明区域滚轮会命中下层阅读页)。
    ReaderScreen(
        state = state,
        actions = actions,
        // 按控制器重启: 换绑后不能沿用旧捕获里的菜单状态 (旧宿主的控制器)
        modifier = Modifier.pointerInput(menuController) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type != PointerEventType.Scroll) continue
                    val change = event.changes.firstOrNull() ?: continue
                    val delta = change.scrollDelta.y
                    if (delta == 0f) continue
                    if (!latestIsTopEntry || menuController.state.isVisible ||
                        screenModel.searchMenuState.rootVisible
                    ) {
                        continue
                    }
                    val scrollDelegate =
                        screenModel.viewModel.pageDelegate as? ScrollPageDelegateCompose
                    if (scrollDelegate != null) {
                        // CMP 的 scrollDelta 是格数 (preciseWheelRotation 直接透传,
                        // Windows 一格 = 1.0, 非像素) —— 按像素假设倍率会全部失效;
                        // 一格 = 视口 1/4 (4 格滚一页, 用户实测拍板的速度), 高精度滚轮
                        // (preciseWheelRotation 小数) 自然细分; 方向 -delta 用户实测确认
                        val viewportH =
                            (screenModel.viewModel.curTextPage.value?.visibleHeight ?: 0).toFloat()
                        scrollDelegate.scrollBy(
                            if (viewportH > 0f) -delta * viewportH / 4f else -delta * 300f
                        )
                        change.consume()
                    }
                }
            }
        },
        focusRequester = keyFocusRequester,
        onTextAreaMeasured = { textAreaSize = it },
    )

    // 批注气泡 (轻点命中批注区域弹出; 长按菜单创建后也自动弹出; 编辑/换色/换样式/删除直接落 DAO, 回显经 flow 自动刷新)
    UnderlineNoteBubbleHost(
        state = screenModel.underlineBubble,
        onDismiss = { screenModel.dismissUnderlineBubble() },
        onNoteConfirm = { content -> screenModel.saveUnderlineNote(content) },
        onColorChange = { color -> screenModel.changeUnderlineColor(color) },
        onLineStyleChange = { lineStyle -> screenModel.changeUnderlineLineStyle(lineStyle) },
        onDelete = { screenModel.deleteUnderline() },
    )

    // region ReadBookEvents 订阅 (对照 app 端 ReadBookActivity.observeLiveBus 的 ReadBookEvents 收集)
    val eventBus = LocalEventBusProvider.current
    LaunchedEffect(screenModel, eventBus, menuController) {
        // 主题模式切换/重建 (对照 app 端 EventBus.RECREATE): 菜单只有日/夜图标与主题相关,
        // 其余状态由 AppTheme 换色时的整树重组自然重读
        launch { eventBus.recreateEvent.collect { menuController.state.upNightTheme() } }
        // 菜单/顶栏重建 (对照 app 端 actionBarChange → readMenu.reset())
        launch { ReadBookEvents.actionBarChange.collect { menuController.state.reset() } }
        // 进度条刷新 (对照 app 端 seekBarChange → readMenu.upSeekBar())
        launch { ReadBookEvents.seekBarChange.collect { menuController.state.upSeekBar() } }
        // 屏幕超时设置变更 (对照 app 端 keepLightChange → upScreenTimeOut)
        launch { ReadBookEvents.keepLightChange.collect { provider.onKeepLightChange(screenModel) } }
        // 菜单数据刷新 (对照 app 端 menuRefresh → upMenuView())
        launch { ReadBookEvents.menuRefresh.collect { menuController.state.refresh() } }
        // 请求重载目录 (对照 app 端 loadChapterList → viewModel.loadChapterList(book))
        launch {
            ReadBookEvents.loadChapterList.collect { book ->
                screenModel.viewModel.loadChapterList(book, charset = book.charset)
            }
        }
        // 页内选区已消失 → 平台收起浮动文本操作菜单 (对照旧 onCancelSelect → textActionMenu.dismiss;
        // 事件源: ReadViewComposable 观察 selection.isActive 下降沿, 见 PageSelectionState.cancel)
        launch {
            ReadBookEvents.selectionDismissed.collect {
                provider.onTextSelectionDismissed(screenModel)
            }
        }
    }
    // endregion

    // 本地书文件无权限/缺失 → 弹选目录对话框重新定位文件 (对照 app 端 BaseReadBookActivity
    // 的 permissionDenialLiveData 观察者 → selectBookFolderResult)。
    // 请求带唯一身份与书籍归属: 初态无请求 (不弹框); 同一时刻只允许一个选择器,
    // 结果按请求 id 采用 (旧结果不覆盖同书的新请求, 也不落到换书后的新书)。
    LaunchedEffect(screenModel) {
        screenModel.viewModel.permissionDenialState.collect { request ->
            if (request == null) return@collect
            // 同一时刻只允许一个选择器; 过期请求 (换书/被同 code 的新失败取代) 不弹框。
            // 选择结果由 VM 按请求 id 采用, 过期结果不覆盖同书的新请求
            val resolution = screenModel.viewModel.awaitPermissionDenialResolution(request.id)
                ?: return@collect
            val book = screenModel.viewModel.acceptPermissionDenial(request.id)
                ?: return@collect
            if (resolution.dirUri == null) {
                Toasters.get().toast("没有权限访问")
            } else {
                screenModel.relocateLocalBook(book, resolution.dirUri)
            }
        }
    }

    // 阅读页首启引导 (对照原版 BaseReadBookActivity.onActivityCreated:
    // `if (!LocalConfig.readHelpVersionIsLast) { if (isTv) showCustomPageKeyConfig() else showClickRegionalConfig() }`)
    // 版本标记由 isLastVersion 在判定时写入 (与原版同一时机: 每次进阅读页判定, 首启写标记后不再弹)
    var showReadHelpGuide by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val local = LocalConfigProviders.get()
        val isLastHelp = LocalConfigShared.isLastVersion(
            lastVersion = HelpVersion.readHelp,
            versionKey = LocalConfigKeys.readHelpVersion,
            firstOpenKey = LocalConfigKeys.firstRead,
            getInt = local::getInt,
            getBoolean = local::getBoolean,
            putInt = local::putInt,
        )
        if (!isLastHelp) showReadHelpGuide = true
    }

    // 首启引导: 电视形态配翻页按键, 其余配点击区域 (对照 app 端 isTv 分支)。
    // 不占对话框槽位: 引导与启动期的其它对话框可各自独立显示, 互不顶掉
    if (showReadHelpGuide) {
        if (PlatformCapabilityProviders.get().isTelevision()) {
            CustomPageKeyDialogHost(onDismiss = { showReadHelpGuide = false })
        } else {
            ClickRegionalConfigDialogHost(onDismiss = { showReadHelpGuide = false })
        }
    }

    // 云进度同步确认对话框 (对照 app 端 ReadBookActivity.sureNewProgress)
    var syncProgress by remember { mutableStateOf<BookProgress?>(null) }
    LaunchedEffect(screenModel) {
        ReadBookEvents.newProgressConfirm.collect { progress ->
            syncProgress = progress
        }
    }
    syncProgress?.let { progress ->
        AppAlertDialog(
            onDismissRequest = {
                screenModel.viewModel.dismissSyncProgress()
                syncProgress = null
            },
            title = stringResource(Res.string.sync_book_progress_t),
            message = stringResource(Res.string.cloud_progress_exceeds_current),
            okButton = AlertButton(stringResource(Res.string.ok)) {
                screenModel.viewModel.confirmSyncProgress(progress)
                syncProgress = null
            },
            cancelButton = AlertButton(stringResource(Res.string.no)) {
                screenModel.viewModel.dismissSyncProgress()
                syncProgress = null
            },
        )
    }

    // region 路由结果订阅 (目录跳转/换源/书源编辑/书籍信息)

    LaunchedEffect(screenModel, entry.id) {
        navigator.resultsFor(entry.id).collect { result ->
            when (result.key) {
                RouteResults.CHANGE_SOURCE -> {
                    val payload =
                        result.payload as? RouteResultPayload.ChangeSource ?: return@collect
                    // 必须走 changeTo 完成迁移+落库, 只 initBook 会丢目录并在书架残留旧书
                    screenModel.changeTo(payload.source, payload.book, payload.toc)
                }

                RouteResults.BOOK_SOURCE_EDIT -> {
                    // 对照原版 ReadBookActivity.sourceEditActivity: 仅 resultCode==RESULT_OK
                    // (真正保存) 才回调; BookSourceEditRoute 退出未保存时 pop 不带 payload,
                    // 此处忽略, 避免误触发书源引用刷新/菜单重绘
                    val source =
                        (result.payload as? RouteResultPayload.BookSourceEdit)?.source
                            ?: return@collect
                    // 换源弹窗也能编辑候选书源，只有当前书源的回执可更新阅读器。
                    if (source.bookSourceUrl != screenModel.currentBook?.origin) return@collect
                    screenModel.viewModel.upBookSource(source)
                    menuController.state.refresh()
                }

                RouteResults.REPLACE_EDIT -> screenModel.viewModel.replaceRuleChanged()

                RouteResults.BOOK_INFO -> when (result.payload) {
                    is RouteResultPayload.Deleted -> navigator.pop()
                    is RouteResultPayload.Ok -> navigator.pop(RouteResultPayload.Deleted)
                    // 书籍详情正常返回 (未删书): 补载缺失章节 (对照原版
                    // bookInfoActivity 回调 else 分支 → ReadBook.loadOrUpContent)
                    else -> screenModel.viewModel.loadOrUpContent()
                }

                RouteResults.CHANGE_CHAPTER_SOURCE -> {
                    val payload = result.payload as? RouteResultPayload.ChangeChapterContent
                        ?: return@collect
                    val book = screenModel.currentBook ?: return@collect
                    val chapter = screenModel.currentChapter ?: withContext(IoDispatcher) {
                        AppDbProviders.get().bookChapterDao.getChapter(
                            book.bookUrl,
                            screenModel.viewModel.durChapterIndex.value,
                        )
                    } ?: return@collect
                    scope.launch {
                        runCatching {
                            BookStorageProviders.get().saveText(book, chapter, payload.content)
                        }
                        screenModel.viewModel.refreshCurrentChapter()
                    }
                }

                RouteResults.SEARCH_CONTENT -> {
                    val payload = result.payload as? RouteResultPayload.SearchContent
                        ?: return@collect
                    // 对照原版 searchContentActivity 回调 (ReadBookActivity:170-186)：
                    // 从选中结果取 query 回写缓存, 灌结果列表, 进搜索态 (置标志 + 存进度
                    // 快照 + skipToSearch + 弹搜索菜单)
                    val searchResult = payload.searchResults.getOrNull(payload.searchResultIndex)
                        ?: return@collect
                    screenModel.searchContentQuery = searchResult.query
                    screenModel.searchResultList = payload.searchResults
                    screenModel.searchResultIndex = payload.searchResultIndex
                    screenModel.onSearchContentResult(searchResult)
                }
            }
        }
    }
    // endregion

    // region 对话框渲染 (书签/正文编辑/日志, 由 AndroidReaderMenuState 触发)
    val dialogSlot by screenModel.dialogSlot.collectAsState()
    // 谁进谁出: 面板切走时新对话框立即组合, 旧面板保持组合一个出场时长 (期间面板按
    // dismissed 播滑出, 到点自动移除), 对照原版对话框 dismiss 滑出 + 新旧并行的观感。
    // 父层变换对独立窗口无视觉, 进出淡入淡出仅作组合驻留计时, 时长与面板滑出同源。
    // 槽值带本轮打开代次: 离场判定与关闭都按它比对, 与关闭赛跑的那一轮不会互伤。
    val dialogExitMillis = remember {
        PlatformCapabilityProviders.get().dialogTransitionSpec.exitDurationMillis
    }
    AnimatedContent(
        targetState = dialogSlot,
        transitionSpec = {
            fadeIn(tween(dialogExitMillis)) togetherWith fadeOut(tween(dialogExitMillis))
        },
        label = "readerDialogEvent",
    ) { panel ->
        // null = 无对话框, 仅作旧面板的退场目标
        if (panel == null) return@AnimatedContent
        // 关闭本面板: 只清本轮代次, 退出动画期间槽里换成别轮打开时不误清
        val closeDialog = { screenModel.clearDialogEvent(panel.token) }
        when (val event = panel.event) {
        is ReaderDialogEvent.RestoreProcessConfirm -> {
            // 返回键恢复跳转前进度确认 (对照原版 restoreLastBookProcess 的 alert：
            // 是=恢复跳转前进度并以后总是恢复；否/点外部关闭=放弃快照并以后不再询问)
            AppAlertDialog(
                onDismissRequest = {
                    screenModel.clearLastBookProgress()
                    screenModel.confirmRestoreProcess = false
                    closeDialog()
                },
                title = stringResource(Res.string.draw),
                message = stringResource(Res.string.restore_last_book_process),
                okButton = AlertButton(stringResource(Res.string.yes)) {
                    screenModel.confirmRestoreProcess = true
                    screenModel.restoreLastBookProgress()
                    closeDialog()
                },
                cancelButton = AlertButton(stringResource(Res.string.no)) {
                    screenModel.clearLastBookProgress()
                    screenModel.confirmRestoreProcess = false
                    closeDialog()
                },
            )
        }

        is ReaderDialogEvent.ChapterPay -> {
            // 章节购买确认 (对照原版 ReadBookActivity.payAction 的 alert 确认)
            val book = screenModel.currentBook
            val chapter = screenModel.currentChapter
            if (book == null || chapter == null) {
                closeDialog()
            } else {
                AppAlertDialog(
                    onDismissRequest = { closeDialog() },
                    title = stringResource(Res.string.chapter_pay),
                    message = chapter.title,
                    okButton = AlertButton(stringResource(Res.string.ok)) {
                        closeDialog()
                        screenModel.payChapter { url ->
                            // 2026-08-06: 打开方式与 onChapterViewClick 一致, 走平台 openWebView
                            // (桌面端=独立窗口, 移动端=原 WebViewRoute 路由)
                            PlatformCapabilityProviders.get().openWebView(
                                url, book.origin, book.originName
                            )
                        }
                    },
                    cancelButton = AlertButton(stringResource(Res.string.cancel)) {
                        closeDialog()
                    },
                )
            }
        }

        is ReaderDialogEvent.AddToShelfConfirm -> {
            // 未入架书退出确认 (对照原版 BaseReadActivity.finish 的 alert：
            // 确定=入架后不退出留在阅读界面；取消=删除后退出；点外部关闭留在阅读页)
            val book = screenModel.currentBook
            if (book == null) {
                closeDialog()
            } else {
                AppAlertDialog(
                    onDismissRequest = { closeDialog() },
                    title = stringResource(Res.string.add_to_bookshelf),
                    message = stringResource(Res.string.check_add_bookshelf, book.name),
                    okButton = AlertButton(stringResource(Res.string.ok)) {
                        // 入架成功后才关弹框：toggleBookshelfCore 原地清掉 book.type 的 notShelf 位，
                        // 关弹框触发重组使 AppBackHandler.enabled 重求值为 false，下次返回直接退出不再弹框
                        screenModel.viewModel.addToBookshelf {
                            closeDialog()
                        }
                    },
                    cancelButton = AlertButton(stringResource(Res.string.cancel)) {
                        closeDialog()
                        removeFromShelfAndExit(book)
                    },
                )
            }
        }

        is ReaderDialogEvent.AddBookmark -> {
            BookmarkDialog(
                bookmark = event.bookmark,
                showDelete = false,
                onConfirm = { updated ->
                    scope.launch {
                        runCatching {
                            AppDbProviders.get().bookmarkDao.insert(updated)
                        }
                    }
                    closeDialog()
                },
                onDismiss = { closeDialog() },
            )
        }

        is ReaderDialogEvent.EditContent -> {
            val chapter = screenModel.currentChapter
            ContentEditDialog(
                chapterName = chapter?.title ?: "",
                // 正文由 contentLoader 异步加载当前章节全文 (对照原版 ContentEditViewModel.initContent);
                // 传空占位, 加载中由对话框内转圈覆盖 —— 不再用当前页文本 (curTextPage) 当整章正文
                content = "",
                contentLoader = { reset -> screenModel.loadChapterFullText(reset) },
                onSubmit = { edited ->
                    val book = screenModel.viewModel.book.value
                    if (book != null && chapter != null) {
                        scope.launch {
                            // 缓存写入是同步文件 IO, 切 IO 线程 (对照原版 save() 在 Coroutine.async 中执行)
                            runCatching {
                                withContext(IoDispatcher) {
                                    BookStorageProviders.get().saveText(book, chapter, edited)
                                }

                            }
                            // 保存后从缓存重载当前章 (对照原版 save() → ReadBook.loadContent:
                            // 不清缓存, 阅读器直接显示编辑后的正文; 不能用 refreshCurrentChapter,
                            // 它会 delContent 删掉刚保存的内容再重新下载)。keepScrollOffset 保留滚动偏移
                            screenModel.viewModel.loadChapter(
                                screenModel.viewModel.durChapterIndex.value,
                                keepScrollOffset = true,
                            )
                        }
                    }
                    closeDialog()
                },
                onDismiss = { closeDialog() },
                // 重置: 正文重拉完成后刷新阅读器 (对照原版 menu_reset 回调里 ReadBook.loadContent:
                // 此时新缓存已就绪, loadChapter 从缓存装载, 不重复下载; keepScrollOffset 保留滚动偏移)
                onReset = {
                    screenModel.viewModel.loadChapter(
                        screenModel.viewModel.durChapterIndex.value,
                        keepScrollOffset = true,
                    )
                },
                // 标题栏点击改章节标题 (对照原版 ContentEditDialog.editTitle: 落库 + 重载)
                onRenameChapter = { newTitle ->
                    val index = screenModel.viewModel.durChapterIndex.value
                    screenModel.viewModel.renameChapter(index, newTitle)
                },
            )
        }

        is ReaderDialogEvent.Log -> {
            AppLogDialog(onDismiss = { closeDialog() })
        }

        // 首启阅读菜单帮助 (对照原版 ReadBookActivity.showHelp: TextDialog 读
        // assets 的 web/help/md/readMenuHelp.md; 本文档已随其它帮助文档下沉 composeResources)
        is ReaderDialogEvent.ReadMenuHelp -> {
            HelpDialog("readMenuHelp") { closeDialog() }
        }

        // 更多设置 (对照原版 设置按钮 → MoreConfigDialog 底部弹窗)
        is ReaderDialogEvent.MoreConfig -> {
            MoreConfigDialogHost(
                onDismiss = { closeDialog() },
            )
        }

        // 界面/样式设置 (对照原版 界面按钮 → ReadStyleDialog 底部弹窗; 子配置在弹窗内叠层)
        is ReaderDialogEvent.ReadStyle -> {
            ReadStyleDialogHost(
                onDismiss = { closeDialog() },
            )
        }

        // 起效的替换规则 (对照原版 替换按钮 → EffectiveReplacesDialog)
        is ReaderDialogEvent.EffectiveReplaces -> {
            val replacesModel = remember {
                EffectiveReplacesScreenModel(
                    getEffectiveReplaceRules = {
                        // 取活动阅读实例：app 端 ReadBook 单例与阅读页不是同一个实例
                        ActiveReadBookRegistry.current?.curTextChapter?.value
                            ?.effectiveReplaceRules ?: emptyList()
                    },
                )
            }
            LaunchedEffect(Unit) {
                replacesModel.dispatch(EffectiveReplacesUiEvent.Init)
            }
            val replacesState by replacesModel.state.collectAsState()
            var showChineseConverter by remember { mutableStateOf(false) }
            val currentBook = screenModel.currentBook
            if (currentBook != null) {
                EffectiveReplacesDialog(
                    book = currentBook,
                    items = replacesState.items,
                    onAddRule = {
                        navigator.push(
                            AppRoute.ReplaceEdit(),
                            resultKey = RouteResults.REPLACE_EDIT
                        )
                        closeDialog()
                    },
                    onItemClick = { rule ->
                        if (rule === replacesModel.chineseConvert) {
                            showChineseConverter = true
                        } else {
                            navigator.push(
                                AppRoute.ReplaceEdit(rule.id),
                                resultKey = RouteResults.REPLACE_EDIT
                            )
                            closeDialog()
                        }
                    },
                    onManageAll = {
                        navigator.push(
                            AppRoute.ReplaceRule,
                            resultKey = RouteResults.REPLACE_EDIT
                        )
                        closeDialog()
                    },
                    onDismiss = { closeDialog() },
                )
            }
            // 繁简转换选择器 (对照 EffectiveReplacesDialog)
            if (showChineseConverter) {
                ChineseConverterSelectorDialog(
                    currentType = AppConfigProviders.get().chineseConverterType,
                    onChanged = {
                        replacesModel.dispatch(EffectiveReplacesUiEvent.Init)
                        // 正文处理参数变更走 LOAD_CONTENT 重新处理正文 (对照原版
                        // EffectiveReplacesDialog 选择后 replaceRuleChanged → loadContent)
                        ReadBookEvents.postConfig(ReadConfigChange.LOAD_CONTENT)
                    },
                    onDismiss = { showChineseConverter = false },
                )
            }
        }

        // 朗读设置 (对照原版 朗读面板设置按钮 → ReadAloudConfigDialog)
        is ReaderDialogEvent.ReadAloudConfig -> {
            ReadAloudConfigDialogHost(
                onDismiss = { closeDialog() },
            )
        }

        // 朗读控制面板 (对照原版 ReadMenu 朗读按钮长按 → ReadAloudDialog);
        // 退出中的面板 (代次已不是当前轮次) 读到 dismissed 即播滑出
        is ReaderDialogEvent.ReadAloud -> {
            AloudPanelContent(
                provider = provider,
                navigator = navigator,
                screenModel = screenModel,
                menuController = menuController,
                onDismiss = closeDialog,
                dismissed = panel.token != dialogSlot?.token,
            )
        }

        // 自动翻页控制面板 (对照原版 自动翻页运行时点屏幕 → AutoReadDialog: 速度滑条 + 目录/主菜单/停止/设置);
        // dismissed 同上由 AnimatedContent 驱动
        is ReaderDialogEvent.AutoRead -> {
            // 自动翻页自行结束 (如翻到全书末尾, app 端 pager.onEnd → stopAutoPage) 时收起面板
            // (对照原版 autoPageStop → dismissDialogFragment(AutoReadDialog))
            val autoPageActive = menuController.state.autoPage
            LaunchedEffect(autoPageActive) {
                if (!autoPageActive) closeDialog()
            }
            AutoReadPanelDialogHost(
                controller = object : AutoReadController {
                    // 对照原版 ReadBookConfig.autoReadSpeed (共享配置, 各端同一存储)
                    override var autoReadSpeed: Int
                        get() = ReadBookConfigProviders.get().autoReadSpeed
                        set(value) {
                            ReadBookConfigProviders.get().autoReadSpeed = value.coerceAtLeast(1)
                        }
                },
                actions = object : AutoReadActions {
                    // 目录按钮 → TocDialog (对照原版 callBack.openChapterList); 面板由驻留层自动离场
                    override fun openChapterList() {
                        screenModel.postDialogEvent(ReaderDialogEvent.Toc)
                    }

                    // 主菜单按钮 → 强制弹常规菜单 (对照原版 callBack.showMenuBar, 不走 autoPage 重定向;
                    // 面板收起由内容侧带动画 requestDismiss 驱动, 完成后经 onDismiss 清事件)
                    override fun showMenuBar() {
                        menuController.showMenu()
                    }

                    // 停止自动翻页 (对照原版 callBack.autoPageStop); 面板由上方 autoPageActive
                    // 联动清事件后走离场动画
                    override fun autoPageStop() {
                        provider.autoPageStop(screenModel)
                    }

                    // 设置按钮 → 界面设置; 面板由驻留层自动离场 (原版这里开 showPageAnimConfig
                    // 选择器, 但该选择器回调忽略索引、不写动画值，选完无效; 翻页动画的实际入口就是界面设置)
                    override fun showReadStyle() {
                        screenModel.postDialogEvent(ReaderDialogEvent.ReadStyle)
                    }

                    // 滑条抬手 → 同步 TTS 语速 (对照原版 upTtsSpeechRate)
                    override fun upTtsSpeechRate() {
                        provider.upTtsSpeechRate(screenModel)
                    }
                },
                dismissed = panel.token != dialogSlot?.token,
                onDismiss = closeDialog,
            )
        }

        // 目录 (对照原版 目录按钮 → TocDialog 全高底部弹窗; 选章节直接跳阅读)
        is ReaderDialogEvent.Toc -> {
            val book = screenModel.currentBook
            if (book != null) {
                TocDialogHost(
                    book = book,
                    navigator = navigator,
                    // 点击时只取章址，真正定位时再按会话最新目录解析。
                    onOpenChapter = { chapter, index, pos, chapters ->
                        closeDialog()
                        screenModel.openChapterFromToc(chapters, index, pos, chapter?.url)
                    },
                    onTocRegexChanged = { _, _ ->
                        // TXT 目录规则已由会话解析一次并提交; 阅读页仅重排 (目录变化由
                        // 会话 state 观察对齐活动章并更新滑窗), 不再二次重拉目录
                        screenModel.viewModel.onTocRuleApplied()
                    },
                    onDismiss = { closeDialog() },
                )
            } else {
                LaunchedEffect(screenModel) { closeDialog() }
            }
        }

        // 整书换源 (对照原版 换源按钮 → ChangeBookSourceDialog 全高底部弹窗)
        is ReaderDialogEvent.ChangeSource -> {
            val book = screenModel.currentBook
            if (book != null) {
                ChangeSourceDialogHost(
                    book = book,
                    onSourceChanged = { source, newBook, toc ->
                        closeDialog()
                        screenModel.changeTo(source, newBook, toc)
                    },
                    onEditSource = { origin ->
                        navigator.push(
                            AppRoute.BookSourceEdit(origin),
                            RouteResults.BOOK_SOURCE_EDIT
                        )
                    },
                    onBookSourceManage = { navigator.push(AppRoute.BookSourceManage) },
                    onDismiss = { closeDialog() },
                )
            } else {
                LaunchedEffect(screenModel) { closeDialog() }
            }
        }

        // 章节换源 (对照原版 换源图标长按 → ChangeChapterSourceDialog 全高底部弹窗)
        is ReaderDialogEvent.ChangeChapterSource -> {
            val book = screenModel.currentBook
            val chapter = screenModel.currentChapter
            if (book != null && chapter != null) {
                ChangeChapterSourceDialogHost(
                    book = book,
                    chapterIndex = chapter.index,
                    chapterTitle = chapter.title,
                    onChapterChanged = { content ->
                        closeDialog()
                        // 对照 RouteResults.CHANGE_CHAPTER_SOURCE: 落库 + 刷新当前章
                        scope.launch {
                            runCatching {
                                BookStorageProviders.get().saveText(book, chapter, content)
                            }
                            screenModel.viewModel.refreshCurrentChapter()
                        }
                    },
                    onSourceChanged = { source, newBook, toc ->
                        closeDialog()
                        screenModel.changeTo(source, newBook, toc)
                    },
                    onEditSource = { origin ->
                        navigator.push(
                            AppRoute.BookSourceEdit(origin),
                            RouteResults.BOOK_SOURCE_EDIT
                        )
                    },
                    onBookSourceManage = { navigator.push(AppRoute.BookSourceManage) },
                    onDismiss = { closeDialog() },
                )
            } else {
                LaunchedEffect(screenModel) { closeDialog() }
            }
        }

        // 模拟追读配置 (对照原版 menu_simulated_reading → showSimulatedReading)
        is ReaderDialogEvent.SimulatedReading -> {
            val book = screenModel.currentBook
            if (book != null) {
                val draft = remember(book.bookUrl, book.origin) { book.sessionCopy() }
                SimulatedReadingDialog(
                    book = draft,
                    onApply = {
                        closeDialog()
                        scope.launch {
                            val saved = screenModel.saveReadConfig(draft) { config ->
                                config.startDate = draft.config.startDate
                                config.readSimulating = draft.config.readSimulating
                                config.startChapter = draft.config.startChapter
                                config.dailyChapters = draft.config.dailyChapters
                            } ?: return@launch
                            screenModel.initBook(saved, screenModel.viewModel.durChapterIndex.value)
                        }
                    },
                    onDismiss = { closeDialog() },
                )
            } else {
                LaunchedEffect(screenModel) { closeDialog() }
            }
        }

        // 图片样式选择器 (对照原版 menu_image_style: 单选后落库 + 发配置事件 + 重载当前章)
        is ReaderDialogEvent.ImageStyle -> {
            val book = screenModel.currentBook
            if (book != null) {
                ImageStyleDialog(
                    book = book,
                    onApply = { imageStyle ->
                        closeDialog()
                        scope.launch {
                            screenModel.saveReadConfig(book) { it.imageStyle = imageStyle } ?: return@launch
                            screenModel.currentBook?.config?.imageStyle = imageStyle
                            // 图片样式影响 `ReadBook.pageAnim()` 的滚动→覆盖降级：切入 SINGLE 会降级，
                            // 从 SINGLE 切出会恢复滚动，两个方向都得重建翻页委托。原版只在
                            // `imageStyle == SINGLE` 时调 upPageAnim，切出时委托会停在覆盖不回滚动，此处不对齐。
                            ReadBookEvents.postConfig(ReadConfigChange.PAGE_ANIM)
                            // 对照原版 menu_image_style → ReadBook.loadContent(false): 保偏移
                            screenModel.viewModel.loadChapter(
                                screenModel.viewModel.durChapterIndex.value,
                                keepScrollOffset = true,
                            )
                        }
                    },
                    onDismiss = { closeDialog() },
                )
            } else {
                LaunchedEffect(screenModel) { closeDialog() }
            }
        }

        // 离线缓存 (对照原版 menu_download → showDownloadDialog → CacheBook.start)
        is ReaderDialogEvent.Download -> {
            val book = screenModel.currentBook
            if (book != null) {
                DownloadDialog(
                    book = book,
                    onApply = { start, end ->
                        closeDialog()
                        // 对话框给出的是章节号, 下标从 0 起 (start-1/end-1); 结束章节的 clamp
                        // 由缓存服务负责 (CacheBookService.addDownloadData / 各端启动器)
                        ServiceLaunchers.get()
                            .startCacheBookService(book.bookUrl, start - 1, end - 1, book.origin)
                    },
                    onDismiss = { closeDialog() },
                )
            } else {
                LaunchedEffect(screenModel) { closeDialog() }
            }
        }

        // 文本编码选择器 (对照原版 menu_set_charset → showCharsetConfig → ReadBook.setCharset)
        is ReaderDialogEvent.SetCharset -> {
            val book = screenModel.currentBook
            if (book != null) {
                CharsetDialog(
                    book = book,
                    onApply = { charset ->
                        closeDialog()
                        screenModel.viewModel.setCharset(charset)
                    },
                    onDismiss = { closeDialog() },
                )
            } else {
                LaunchedEffect(screenModel) { closeDialog() }
            }
        }

        // 章节跳转确认 (对照原版 ReadMenu onStopTrackingTouch "chapter" 分支首次拖动的 alert:
        // 确定=记住选择并存跳转前快照后跳章, 取消/关闭=复位进度条不跳)
        is ReaderDialogEvent.ChapterJumpConfirm -> {
            AppAlertDialog(
                onDismissRequest = {
                    closeDialog()
                    menuController.state.upSeekBar()
                },
                title = stringResource(Res.string.chapter_jump_confirm),
                message = stringResource(Res.string.chapter_jump_confirm_msg),
                okButton = AlertButton(stringResource(Res.string.yes)) {
                    screenModel.confirmChapterJump(event.progress, panel.token)
                },
                cancelButton = AlertButton(stringResource(Res.string.no)) {
                    closeDialog()
                    menuController.state.upSeekBar()
                },
            )
        }

        }
    }
    // endregion

    // 移出书架确认框 (可删源本地书带"删除源文件"勾选)
    ShelfDeleteConfirmDialog(
        request = shelfDeleteRequest,
        onConfirm = { target, deleteOriginal ->
            shelfDeleteRequest = null
            // 勾选值已定: 交平台移出记录 + 按勾选删源文件, 完成后退出阅读页
            confirmShelfDelete(target, deleteOriginal) { navigator.pop() }
        },
        onDismiss = { shelfDeleteRequest = null },
    )
}

/**
 * 朗读控制面板渲染。
 *
 * @param onDismiss 关闭本轮面板 (代次由调用方绑定)
 * @param dismissed true = 本实例已不是当前轮次 (AnimatedContent 退出中), 面板据此播滑出动画,
 *   到点随转场结束自动卸载
 */
@Composable
private fun AloudPanelContent(
    provider: ReaderPlatformProvider,
    navigator: AppNavigator,
    screenModel: ReaderScreenModel,
    /** 本组合当前渲染的菜单控制器 (宿主重绑后是新的一份; 面板按它弹主菜单, 不沿用旧捕获)。 */
    menuController: ReadMenuController,
    onDismiss: () -> Unit,
    dismissed: Boolean,
) {
    val controls = remember(provider, navigator, screenModel) {
        provider.readAloudControls(navigator, screenModel)
    }
    if (controls == null) {
        // 该端无朗读实现: 直接销事件, 避免卡住后续对话框
        LaunchedEffect(screenModel) { onDismiss() }
        return
    }
    // 朗读态/定时走事件流重组 (对照 app 端 ReadAloudDialog 的 aloudState/readAloudDs 订阅)
    var playing by remember { mutableStateOf(controls.isPlaying) }
    var timer by remember { mutableIntStateOf(controls.timerMinute) }
    LaunchedEffect(controls) {
        ReadBookEvents.aloudState.collect { playing = controls.isPlaying }
    }
    LaunchedEffect(controls) {
        ReadBookEvents.readAloudDs.collect { timer = it }
    }
    ReadAloudDialog(
        isPlaying = playing,
        initialTimer = timer,
        initialSpeechRate = controls.speechRate,
        initialFollowSys = controls.followSys,
        onPlayPause = { controls.playPause() },
        onStop = { controls.stop() },
        onPrev = { controls.prevChapter() },
        onNext = { controls.nextChapter() },
        onPrevParagraph = { controls.prevParagraph() },
        onNextParagraph = { controls.nextParagraph() },
        onSetTimer = { controls.setTimer(it) },
        // 面板回调是展示倍率, 还原成原版 ttsSpeechRate 口径 (rate*10-5)
        onAdjustSpeed = { controls.setSpeechRate((it * 10f).toInt() - 5) },
        onFollowSysChange = { controls.setFollowSys(it) },
        onOpenChapterList = { controls.openChapterList() },
        // 主菜单 → 强制弹常规菜单 (对照原版 callBack.showMenuBar, 不走朗读重定向);
        // 面板收起由内容侧带动画 requestDismiss 驱动, 完成后经 onDismiss 清事件
        onShowMenuBar = { menuController.showMenu() },
    // 面板自身记着的是本次组合的 controller (来自参数), 不读模型当前绑定
        onBackstage = { controls.toBackstage() },
        onOpenSettings = { controls.openSettings() },
        dismissed = dismissed,
        onDismiss = onDismiss,
    )
}

/**
 * 触发重排的配置事件：原版这些分支都落到 `ChapterProvider.upStyle/upLayout` +
 * `ReadBook.loadContent(resetPageOffset = false)`。
 * SYSTEM_UI（隐藏状态栏/导航栏切换）：页眉按 headerMode=0 联动显隐、排版视口随
 * 系统栏 inset 与页眉高度变化，必须同步重算（原版由 [0,2] 双事件中的 STYLE 分支
 * upStyle 驱动占位 View 显隐后布局变化触发；本地事件已拆分为 SYSTEM_UI 单独语义，
 * 故在此补上，避免沉浸切换后排版视口仍按旧页眉高度预留）。
 * PAGE_ANIM：双页判定依赖生效翻页动画（滚动模式永单页），对照原版 `ReadView.upPageAnim`
 * 内部直接调 `ChapterProvider.upLayout()`；且图片样式切换会改变 `ReadBook.pageAnim()`
 * 的降级结果，同样需重算双页。
 */
private val relayoutChanges = setOf(
    ReadConfigChange.SYSTEM_UI,
    ReadConfigChange.STYLE,
    ReadConfigChange.CHAPTER_STYLE,
    ReadConfigChange.CHAPTER_LAYOUT,
    ReadConfigChange.LOAD_CONTENT,
    ReadConfigChange.PAGE_ANIM,
)

/**
 * 窗口视口 + [ReadBookConfigShared] → 排版参数，逐字段对照原版
 * `ChapterProvider.upLayout`（padding dp→px）与 `TextStyleProvider.upStyle`（字号 / 间距）。
 *
 * 正文视口单一来源：正文区布局占位子节点（PageViewComposable weight(1f) Box）实测尺寸，
 * 该子节点已被系统栏 inset + 页眉/页脚约束（对照原版 contentTextView 被 vwStatusBar +
 * llHeader + llFooter + vwNavigationBar 挤小后的实际尺寸）——与渲染同一布局系统同帧测量，
 * 不再拼差值。padding 只含正文自身内边距。
 *
 * @param pageAnim 生效翻页动画（`ReadBook.pageAnim()`，已含单页图片样式的滚动→覆盖降级）。
 *        双页判定必须用降级后的值，与原版 `ChapterProvider.upLayout` 读 `ReadBook.pageAnim()`
 *        同口径；读 `config.pageAnim` 原始值会在单图模式下错误禁掉双页。
 */
private fun buildLayoutConfig(
    textArea: IntSize,
    density: Density,
    config: ReadBookConfigShared,
    @PageAnim.Anim pageAnim: Int,
): ReadBookViewModelShared.LayoutConfig = with(density) {
    val textSizePx = config.textSize.sp.toPx()
    // 平板/横屏双页（对照原版 ChapterProvider.upLayout 的 doublePageHorizontal 分支）：
    // "0"=全域单页 "1"=全域双页 "2"=横向双页(宽>高, 滚动动画除外) "3"=平板/横屏双页(宽>高或平板)
    val doublePage = when (AppConfigProviders.get().doublePageHorizontal) {
        "1" -> true
        "2" -> textArea.width > textArea.height && pageAnim != PageAnim.scrollPageAnim
        "3" -> (textArea.width > textArea.height ||
            PlatformCapabilityProviders.get().isTablet()) &&
            pageAnim != PageAnim.scrollPageAnim
        else -> false
    }
    ReadBookViewModelShared.LayoutConfig(
        // 正文区实测宽高：即原版 contentTextView.onSizeChanged 的 w/h（系统栏避让与
        // 页眉/页脚扣除已由布局系统完成，排版视口与渲染严格同源）
        viewWidth = textArea.width,
        viewHeight = textArea.height,
        doublePage = doublePage,
        paddingLeft = config.paddingLeft.dp.roundToPx(),
        // 正文区顶部即页眉底边（布局占位子节点把正文约束在页眉/页脚之间），
        // paddingTop 只含正文自身内边距，不含页眉高度
        paddingTop = config.paddingTop.dp.roundToPx(),
        paddingRight = config.paddingRight.dp.roundToPx(),
        paddingBottom = config.paddingBottom.dp.roundToPx(),
        textSizePx = textSizePx,
        // 标题字号 = 正文 + titleSize + 固定"略大"增量（与绘制侧 ReaderDrawStyle.titleStyle 同口径）
        titleSizePx = (config.textSize + config.titleSize + TITLE_SIZE_EXTRA_SP).sp.toPx(),
        // 字重档位：度量侧经 LayoutConfig.contentWeight/titleWeight 取与绘制侧同一面字重
        textBold = config.textBold,
        // 原版 Paint.letterSpacing 是字号倍数，排版面按 px 消费
        letterSpacingPx = config.letterSpacing * textSizePx,
        lineSpacingExtra = config.lineSpacingExtra / 10f,
        paragraphSpacing = config.paragraphSpacing,
        titleTopSpacing = config.titleTopSpacing.dp.roundToPx(),
        titleBottomSpacing = config.titleBottomSpacing.dp.roundToPx(),
        // 末页底部留白: 原版为 20dp
        endPadding = 20.dp.roundToPx(),
        paragraphIndent = config.paragraphIndent,
        textFullJustify = config.textFullJustify,
        textBottomJustify = config.textBottomJustify,
        hangFirstPunctuation = config.hangFirstPunctuation,
        titleMode = config.titleMode,
        // 度量侧字体与 ReaderDrawStyle 的 loadReaderFontFamily 同一路径，避免度量/绘制不同字体
        textFontPath = config.textFont,
    )
}
