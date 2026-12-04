package io.legado.app.ui.book.info

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.nodes.TextNode
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.isMediaDirBook
import io.legado.app.help.book.isWebFile
import io.legado.app.ui.compose.component.AppDropdownMenu
import io.legado.app.ui.compose.component.AppFilletTextButton
import io.legado.app.ui.compose.component.AppMenuCheckbox
import io.legado.app.ui.compose.component.listItemFocus
import io.legado.app.ui.compose.component.PullToRefreshDefaults
import io.legado.app.ui.compose.component.filletChipPaddingH
import io.legado.app.ui.compose.component.filletChipPaddingV
import io.legado.app.ui.compose.component.pullToRefresh
import io.legado.app.ui.compose.component.rememberPullToRefreshState
import io.legado.app.ui.compose.platform.rememberColor
import io.legado.app.ui.compose.platform.rememberPainter
import io.legado.app.ui.compose.platform.rememberString
import io.legado.app.ui.compose.platform.platformStatusBarHeight
import io.legado.app.ui.compose.platform.platformStatusBarPadding
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.reader.ReaderImageActionMenu
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.splitNotBlank
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.allow_update
import legado.ui.generated.resources.author
import legado.ui.generated.resources.book_info
import legado.ui.generated.resources.book_name
import legado.ui.generated.resources.clear_cache
import legado.ui.generated.resources.copy_book_url
import legado.ui.generated.resources.copy_toc_url
import legado.ui.generated.resources.download_to_local
import legado.ui.generated.resources.edit
import legado.ui.generated.resources.ic_arrow_back
import legado.ui.generated.resources.ic_book_last
import legado.ui.generated.resources.ic_edit
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.ic_share
import legado.ui.generated.resources.loading
import legado.ui.generated.resources.log
import legado.ui.generated.resources.login
import legado.ui.generated.resources.more_menu
import legado.ui.generated.resources.other
import legado.ui.generated.resources.read_dur_progress
import legado.ui.generated.resources.reading
import legado.ui.generated.resources.review
import legado.ui.generated.resources.set_book_variable
import legado.ui.generated.resources.set_source_variable
import legado.ui.generated.resources.share
import legado.ui.generated.resources.split_long_chapter
import legado.ui.generated.resources.to_top
import legado.ui.generated.resources.upload_to_remote
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/*
 * 下沉所需资源 key 清单 (供 ResourceProvider 各平台 actual 补全)
 *
 * Painter key (drawable):
 *   - ic_arrow_back     (返回箭头)
 *   - ic_edit           (编辑)
 *   - ic_share          (分享)
 *   - ic_more_vert      (更多菜单, 已存在)
 *   - ic_book_last      (最新章节图标, 已存在)
 *   - ic_web_outline    (来源图标)
 *   - ic_groups         (分组图标)
 *   - ic_folder_open    (目录图标)
 *   - ic_author         (作者图标, 已存在)
 *
 * String key (string):
 *   - book_info / edit / share / more_menu (已存在) / bg_image
 *   - upload_to_remote / download_to_local / to_top / login / review
 *   - set_source_variable / set_book_variable / copy_book_url / copy_toc_url
 *   - allow_update / split_long_chapter (已存在) / clear_cache / log (已存在)
 *   - book_name / author / loading / read_dur_progress / other
 *   - remove_from_bookshelf / add_to_bookshelf / reading
 *
 * Color key (color):
 *   - primaryText (已存在) / secondaryText (已存在) / tv_text_summary (已存在)
 *   - btn_bg (已存在) / arco_fill_3 / bottomBackground
 *   (注: bottomBackground 已通过 AppTheme.colors.bottomBackground 暴露, 不需要 rememberColor)
 *
 * L3 不可下沉项 (保留 app 端, 通过 slot 注入):
 *   - BlurCoverBg: 位图管线模糊 (StackBlur), 压暗与渐变蒙版绘制期叠加, Compose Image 渲染
 *     → blurCoverBgSlot: @Composable (Modifier) -> Unit
 *   - InfoCover 中的封面渲染 (原 app 端 ShelfCover)
 *     → coverSlot: @Composable (Book?, Modifier) -> Unit (现默认 SharedBookCover)
 */
/**
 * 书籍详情页展示状态。
 *
 * app 端 [BookInfoActivity] 在 `Content()` 内将自己的 `var` 状态字段打包为本数据类传入;
 * 桌面端/iOS 端可同样构造本类复用 [BookInfoScreen]。
 *
 * 字段语义对照原 `BookInfoActivity` 同名字段:
 * - [book] / [bookTick] / [coverTick] / [inBookshelf] / [groupName] /
 *   [tocText] / [lastedTitle] / [wordCountText]: 与 Activity 同名字段一一对应
 * - [refreshing]: 刷新中标志, 只驱动下拉指示器。**非**原版 upLoading 的等价物 ——
 *   原版 `upLoading(true)` 只改 `tvToc` 文案 (archive BookInfoActivity:523-535),
 *   下拉指示器在 `setOnRefreshListener` 开头就 `isRefreshing = false` (:616-619), 从不表达刷新中
 * - [isLandscape] / [useDevFeat] / [isDarkTheme] / [isEInkMode]: 由路由层计算后传入
 *   (useDevFeat = bookInfoHorizontalLayout && !isVideo && !isLandscape;
 *   isEInkMode 时模糊封面背景与取色均跳过, 回退主题文字色)
 * - [menuState]: 溢出菜单显隐控制状态 (对照原 onMenuOpened 内联求值)
 */
data class BookInfoUiState(
    val book: Book?,
    val bookTick: Int,
    val coverTick: Int,
    /** 正在刷新 (下拉/菜单/F5/事件触发): 只驱动指示器, 不清已有文案 (与"未加载完"分开) */
    val refreshing: Boolean,
    val inBookshelf: Boolean,
    val groupName: String,
    val tocText: String?,
    val lastedTitle: String,
    val wordCountText: String?,
    val isLandscape: Boolean,
    val useDevFeat: Boolean,
    val isDarkTheme: Boolean,
    val isEInkMode: Boolean = false,
    val menuState: BookInfoMenuState,
)

/** 溢出菜单项显隐控制 (对照原 onMenuOpened 内联求值的可见性条件) */
data class BookInfoMenuState(
    val isLocal: Boolean,              // book?.origin == BookType.localTag
    val isWebDav: Boolean,             // book?.origin?.startsWith(BookType.webDavTag)
    val hasSource: Boolean,            // vm.curBookSource != null
    val sourceHasLogin: Boolean,       // vm.curBookSource?.hasLogin() == true
    val sourceHasReviewRule: Boolean,  // vm.curBookSource?.reviewRule?.reviewUrl 非空
    val canUpdate: Boolean,            // book?.canUpdate ?: true
    val isLocalTxt: Boolean,           // book?.isLocalTxt == true
    val splitLongChapter: Boolean,     // book?.config.splitLongChapter
    val bookUrl: String?,              // book?.bookUrl (用于复制)
    val tocUrl: String?,               // book?.tocUrl  (用于复制)
)

/**
 * 书籍详情页用户交互回调。
 *
 * app 端 [BookInfoActivity] 实现本接口 (已有同名方法直接 `override`);
 * 桌面端/iOS 端可自行实现本接口接入各自平台行为。
 *
 * 设计:返回式回调,无 Android Context 依赖。所有需要 Android 专属 API 的动作
 * (如 [onShowLog] 调 showDialogFragment、[onCopyBookUrl] 调 sendToClip)
 * 由 app 端实现内部桥接到 Activity。
 */
interface BookInfoUiActions {
    fun onBack()
    fun onEdit()
    fun onShare()
    fun onRefresh()
    fun onUploadBook()
    fun onDownloadToLocal()
    fun onTopBook()
    fun onLogin()
    fun onOpenCommentDialog()
    fun onSetSourceVariable()
    fun onSetBookVariable()
    fun onCopyBookUrl()
    fun onCopyTocUrl()
    fun onToggleCanUpdate()
    fun onToggleSplitLongChapter()
    fun onClearCache()
    fun onShowLog()
    fun onNameClick()
    fun onCoverClick()
    fun onCoverLongClick()
    fun onOriginClick()
    fun onOriginLongClick()
    fun onTocClick()
    fun onGroupClick()
    fun onShelfClick()
    fun onReadClick()
    /** 作者搜索 (submit=false 表示长按探索) */
    fun onSearchAuthor(author: String, submit: Boolean)
    /** 分类标签搜索 (submit=false 表示长按探索) */
    fun onSearchKind(kind: String, submit: Boolean)
    /** 简介内 <button onclick="..."> 动作派发 */
    fun onDispatchIntroAction(action: String)
    /** 简介内 <img src="..."> 点击查看大图 */
    fun onShowPhoto(src: String)
}

/**
 * [BookInfoUiActions] 的 CompositionLocal, 供深层 Composable (NameText/InfoCover)
 * 直接取用, 避免层层透传 actions 参数。
 *
 * 由 [BookInfoScreen] 顶层 provides, 子树所有 Composable 可通过
 * [LocalBookInfoActions.current] 取到 actions 实例。
 */
val LocalBookInfoActions = compositionLocalOf<BookInfoUiActions> {
    error("BookInfoUiActions not provided, wrap content in BookInfoScreen")
}

/**
 * 书籍详情页(对照 activity_book_info.xml / layout-land 变体)：
 * 竖屏=模糊封面背景+纵向头部(bookInfoHorizontalLayout 时横向)，横屏=左右分栏。
 *
 * 下沉自 app 端原 `BookInfoScreen(activity: BookInfoActivity)`，将 `BookInfoActivity`
 * 直接依赖拆为 [state] (展示状态) + [actions] (交互回调) + 两个 slot (模糊背景由平台注入,
 * 封面渲染委托 `LocalBookCoverSlot`)，去除 Android `Context` / `AppConfig` / `activity` 依赖。
 *
 * 视觉/布局/动画/手势/状态管理对照 app 端原版 (简介图未出图时的占位属本仓新增, 原版无占位)。
 *
 * @param blurCoverBgSlot 模糊封面背景 (位图模糊 + 绘制期压暗/渐变蒙版, L3)
 *   - 调用方传入 modifier 已经包含尺寸约束 (fillMaxSize / fillMaxWidth+height(300.dp))
 *   - slot 内部自行从 state 读 coverTick/book/isEInkMode 等判断是否加载
 * @param coverSlot 书籍封面 (默认 SharedBookCover)
 *   - 调用方传入的 modifier 已包含 height(144.dp)/clip/background/clickable
 *   - slot 内部自行从 state 读 coverTick/inBookshelf 等
 * @param onBlurCoverPaintedChange 模糊封面背景是否已绘制: 由本页面按 slot 的绘制事实上报,
 *   路由层据此定页顶状态栏图标明暗
 */
@Composable
fun BookInfoScreen(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    blurCoverBgSlot: @Composable (Modifier, Boolean) -> Unit,
    coverSlot: @Composable (Book?, Modifier) -> Unit,
    /**
     * 模糊封面背景是否已绘制。页面按它定状态栏图标明暗 (原版该分支页顶是深色封面背景,
     * 图标必须用浅色), 故由路由层据本回调下发给窗口。
     */
    onBlurCoverPaintedChange: (Boolean) -> Unit,
) {
    // 注: 本层不读 tick —— 本函数是否重组由调用方对 [state] 参数的比较决定, 体内再读一次
    // tick 无法反向影响该比较 (旧实现的 `state.bookTick` 顶读是死代码, 已删);
    // book 原地可变时的强制重组靠 tick 进入 [BookInfoUiState] 使新旧不等

    // 取色来自平台 slot 上报的已加载封面位图 (共用同一次加载, 不另发请求, 见 [LocalCoverLoaded]):
    // 换书或切横竖时先清空采样, 避免沿用上一份结论。
    // E-Ink 与竖向分支下 slot 不加载封面, 回调不会触发, 采样自然为空
    val cover = state.book?.getDisplayCover()
    var coverRegions by remember(cover, state.isLandscape) { mutableStateOf<CoverRegions?>(null) }
    val onCoverLoaded: (ImageBitmap) -> Unit = remember(state.isLandscape) {
        { loaded -> coverRegions = sampleCoverRegions(loaded, state.isLandscape) }
    }
    // 模糊背景是否已绘制: 宿主与平台 slot 共用同一份可变状态, 由 slot 按自身绘制条件在组合期写回。
    // 键含“由哪个分支承载模糊背景”: 切竖/横屏与主题模式时模糊背景会重新测量重载, 重画出来之前
    // 不得沿用上一分支的结论。
    val blurPainted = remember(
        cover,
        state.isLandscape,
        state.useDevFeat,
        state.isEInkMode,
    ) { mutableStateOf(false) }
    val blurredCoverPainted = blurPainted.value
    LaunchedEffect(blurredCoverPainted) { onBlurCoverPaintedChange(blurredCoverPainted) }
    // 取色产物只在模糊背景确实画出后才对外提供: 未画出时头部文字压的是页面底色, 封面取色不适用
    val palette = if (blurredCoverPainted) {
        deriveBookCoverPalette(coverRegions, AppTheme.colors.background, state.isLandscape)
    } else {
        null
    }
    // 对齐原版 applyDevFeatLayout: 模糊封面背景可见时顶栏取亮色文字 (取到色则按色), 否则随主题
    val titleColor = when {
        blurredCoverPainted -> palette?.topBarFg ?: Color.White
        else -> AppTheme.colors.primaryText
    }
    // 菜单生命周期绑本页: 返回/旋转等任何摘除路径都要关掉它, 否则浮层会留在下一屏
    DisposableEffect(Unit) {
        onDispose { ReaderImageActionMenu.dismiss() }
    }
    CompositionLocalProvider(
        LocalBookInfoActions provides actions,
        LocalBookCoverPalette provides palette,
        LocalBlurCoverPainted provides blurPainted,
        LocalCoverLoaded provides onCoverLoaded,
    ) {
        Box(
            Modifier
                .fillMaxSize()
                // 尺寸变化后锚点坐标失效 (桌面缩放/分屏): 直接关菜单, 重新长按即可
                // (dismiss 幂等, 菜单未开时写入 null 不产生变化通知)
                .onSizeChanged { ReaderImageActionMenu.dismiss() },
        ) {
            if (state.isLandscape) {
                LandscapeLayout(
                    state, actions, titleColor,
                    blurCoverBgSlot, coverSlot,
                )
            } else {
                PortraitLayout(
                    state, actions, titleColor,
                    blurCoverBgSlot, coverSlot,
                )
            }
            // 图片长按菜单的取消入口: 阅读页由页内手势层负责点卡外关闭, 详情页没有该层,
            // 故菜单显示期间铺一层拦截 —— 点空白处只关菜单, 不触发页面动作。
            // 代价: 菜单开着时本页不可滚动/不可下拉刷新, 与阅读页"手势继续"不同 (对齐原版
            // 浮动 ActionMode 吞外部触摸并关闭的行为)。
            if (ReaderImageActionMenu.request != null) {
                Box(
                    Modifier
                        .matchParentSize()
                        .pointerInput(Unit) {
                            detectTapGestures { ReaderImageActionMenu.dismiss() }
                        },
                )
            }
        }
    }
}

@Composable
private fun PortraitLayout(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    titleColor: Color,
    blurCoverBgSlot: @Composable (Modifier, Boolean) -> Unit,
    coverSlot: @Composable (Book?, Modifier) -> Unit,
) {
    val pullState = rememberPullToRefreshState()
    val isRefreshing = state.refreshing
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .pullToRefresh(
                    isRefreshing = isRefreshing,
                    state = pullState,
                    onRefresh = { actions.onRefresh() },
                ),
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                Box(Modifier.fillMaxWidth()) {
                    if (!state.useDevFeat) {
                        blurCoverBgSlot(
                            Modifier
                                .fillMaxWidth()
                                .height(300.dp),
                            false,
                        )
                    }
                    Column(Modifier.fillMaxWidth()) {
                        Spacer(Modifier.height(platformStatusBarHeight()))
                        Spacer(Modifier.height(56.dp)) // actionBarSize
                        if (state.useDevFeat) TopSectionHorizontal(state, coverSlot)
                        else TopSectionVertical(state, coverSlot, land = false)
                        ActionsRow(state, actions, Modifier.padding(horizontal = DesignTokens.spacingDefault))
                        KindsSection(state, actions, Modifier.padding(horizontal = DesignTokens.spacingDefault))
                        IntroSection(
                            state, actions,
                            Modifier.padding(start = DesignTokens.spacingLg, end = DesignTokens.spacingDefault, bottom = DesignTokens.spacingDefault),
                        )
                        // 底部按钮悬浮，滚动内容留出等高空间(原 scrollView bottom padding)
                        Spacer(Modifier.height(64.dp))
                        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                    }
                }
            }
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = isRefreshing,
                modifier = Modifier.align(Alignment.TopCenter),
                color = AppTheme.colors.accent,
            )
        }
        InfoTitleBar(state, actions, titleColor, Modifier.align(Alignment.TopCenter))
        BottomButtons(state, actions, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun LandscapeLayout(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    titleColor: Color,
    blurCoverBgSlot: @Composable (Modifier, Boolean) -> Unit,
    coverSlot: @Composable (Book?, Modifier) -> Unit,
) {
    Row(Modifier.fillMaxSize()) {
        // 左半:模糊背景铺满 + 标题栏 + 居中头部
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            blurCoverBgSlot(Modifier.matchParentSize(), true)
            Column(Modifier.fillMaxSize()) {
                InfoTitleBar(state, actions, titleColor, Modifier)
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.Center,
                ) {
                    TopSectionVertical(state, coverSlot, land = true)
                }
            }
        }
        // 右半:下拉刷新 + 动作行/分类/简介 + 底部按钮
        val pullState = rememberPullToRefreshState()
        val isRefreshing = state.refreshing
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pullToRefresh(
                        isRefreshing = isRefreshing,
                        state = pullState,
                        onRefresh = { actions.onRefresh() },
                    ),
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = DesignTokens.spacingDefault),
                ) {
                    Spacer(Modifier.height(platformStatusBarHeight()))
                    ActionsRow(state, actions, Modifier)
                    KindsSection(state, actions, Modifier)
                    IntroSection(state, actions, Modifier.padding(start = DesignTokens.spacingDefault, bottom = DesignTokens.spacingDefault))
                    Spacer(Modifier.height(64.dp))
                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                }
                PullToRefreshDefaults.Indicator(
                    state = pullState,
                    isRefreshing = isRefreshing,
                    modifier = Modifier.align(Alignment.TopCenter),
                    color = AppTheme.colors.accent,
                )
            }
            BottomButtons(state, actions, Modifier.align(Alignment.BottomCenter))
        }
    }
}

// ---- 标题栏(透明背景悬浮，menu 对照 R.menu.book_info) ----

@Composable
private fun InfoTitleBar(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    contentColor: Color,
    modifier: Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .platformStatusBarPadding()
            .height(DesignTokens.viewHeightMax),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { actions.onBack() }) {
            Icon(painterResource(Res.drawable.ic_arrow_back), null, tint = contentColor)
        }
        Text(
            text = stringResource(Res.string.book_info),
            color = contentColor,
            fontSize = 20.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (state.inBookshelf) {
            IconButton(onClick = { actions.onEdit() }) {
                Icon(
                    painterResource(Res.drawable.ic_edit),
                    stringResource(Res.string.edit),
                    tint = contentColor,
                )
            }
        }
        IconButton(onClick = { actions.onShare() }) {
            Icon(
                painterResource(Res.drawable.ic_share),
                stringResource(Res.string.share),
                tint = contentColor,
            )
        }
        InfoOverflowMenu(state, actions, contentColor)
    }
}

@Composable
private fun InfoOverflowMenu(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    tint: Color,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                painterResource(Res.drawable.ic_more_vert),
                stringResource(Res.string.more_menu),
                tint = tint,
            )
        }
        AppDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            // 展开时求值可见性,对照 onMenuOpened
            val menu = state.menuState
            val dismiss = { expanded = false }
            // 刷新: 等价下拉刷新 (onRefresh), 无下拉手势的端 (如桌面) 走此入口
            MenuItem(rememberString("refresh")) { dismiss(); actions.onRefresh() }
            // 目录书的源是一整个目录 (远端目录书更是远程引用): 没有可上传/下载的单文件
            val mediaDirBook = state.book?.isMediaDirBook == true
            if (menu.isLocal && state.book?.isVideo != true && !mediaDirBook) {
                MenuItem(stringResource(Res.string.upload_to_remote)) {
                    dismiss(); actions.onUploadBook()
                }
            }
            if (menu.isWebDav && state.book?.isVideo != true && !mediaDirBook) {
                MenuItem(stringResource(Res.string.download_to_local)) {
                    dismiss(); actions.onDownloadToLocal()
                }
            }
            MenuItem(stringResource(Res.string.to_top)) { dismiss(); actions.onTopBook() }
            if (menu.sourceHasLogin) {
                MenuItem(stringResource(Res.string.login)) { dismiss(); actions.onLogin() }
            }
            if (menu.sourceHasReviewRule) {
                MenuItem(stringResource(Res.string.review)) {
                    dismiss(); actions.onOpenCommentDialog()
                }
            }
            if (menu.hasSource) {
                MenuItem(stringResource(Res.string.set_source_variable)) {
                    dismiss(); actions.onSetSourceVariable()
                }
                MenuItem(stringResource(Res.string.set_book_variable)) {
                    dismiss(); actions.onSetBookVariable()
                }
            }
            MenuItem(stringResource(Res.string.copy_book_url)) {
                dismiss(); menu.bookUrl?.let { actions.onCopyBookUrl() }
            }
            MenuItem(stringResource(Res.string.copy_toc_url)) {
                dismiss(); menu.tocUrl?.let { actions.onCopyTocUrl() }
            }
            if (menu.hasSource) {
                CheckMenuItem(stringResource(Res.string.allow_update), menu.canUpdate) {
                    dismiss(); actions.onToggleCanUpdate()
                }
            }
            if (menu.isLocalTxt) {
                CheckMenuItem(
                    stringResource(Res.string.split_long_chapter),
                    menu.splitLongChapter,
                ) {
                    dismiss(); actions.onToggleSplitLongChapter()
                }
            }
            MenuItem(stringResource(Res.string.clear_cache)) { dismiss(); actions.onClearCache() }
            MenuItem(stringResource(Res.string.log)) {
                dismiss(); actions.onShowLog()
            }
        }
    }
}

@Composable
private fun MenuItem(text: String, onClick: () -> Unit) {
    DropdownMenuItem(
        onClick = onClick,
    ) {
        Text(text, color = AppTheme.colors.primaryText)
    }
}

@Composable
private fun CheckMenuItem(text: String, checked: Boolean, onClick: () -> Unit) {
    val colors = AppTheme.colors
    DropdownMenuItem(
        onClick = onClick,
    ) {
        Text(text, color = colors.primaryText)
        Spacer(Modifier.width(DesignTokens.spacingMd))
        AppMenuCheckbox(checked = checked)
    }
}

// ---- 头部(封面+书名/字数/最新章) ----

@Composable
private fun TopSectionVertical(
    state: BookInfoUiState,
    coverSlot: @Composable (Book?, Modifier) -> Unit,
    land: Boolean,
) {
    Column(Modifier.fillMaxWidth()) {
        InfoCover(
            state, coverSlot,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(DesignTokens.spacingDefault),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = if (land) DesignTokens.spacingLg else DesignTokens.spacingDefault)
                .padding(bottom = if (land) DesignTokens.spacingDefault else 0.dp),
        ) {
            NameText(state, TextAlign.Center, if (land) 3 else Int.MAX_VALUE)
            WordCountText(state, TextAlign.Center)
            LastedRow(
                state,
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(vertical = if (land) 3.dp else DesignTokens.spacingXs),
            )
        }
    }
}

@Composable
private fun TopSectionHorizontal(
    state: BookInfoUiState,
    coverSlot: @Composable (Book?, Modifier) -> Unit,
) {
    Row(Modifier.fillMaxWidth()) {
        InfoCover(state, coverSlot, modifier = Modifier.padding(DesignTokens.spacingDefault))
        Column(
            Modifier
                .weight(1f)
                .padding(end = DesignTokens.spacingDefault),
        ) {
            NameText(state, TextAlign.Start, Int.MAX_VALUE)
            WordCountText(state, TextAlign.Start)
            LastedRow(state, Modifier.padding(vertical = DesignTokens.spacingXs))
        }
    }
}

@Composable
private fun NameText(state: BookInfoUiState, align: TextAlign, maxLines: Int) {
    val actions = LocalBookInfoActions.current
    Text(
        text = state.book?.name ?: stringResource(Res.string.book_name),
        // 封面取色生效时按共享亮暗判定映射 primaryText 昼夜对, 否则随主题
        color = LocalBookCoverPalette.current?.nameFg ?: AppTheme.colors.primaryText,
        fontSize = 20.sp,
        textAlign = align,
        maxLines = maxLines,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { actions.onNameClick() },
    )
}

@Composable
private fun WordCountText(state: BookInfoUiState, align: TextAlign) {
    val text = state.wordCountText ?: return
    Text(
        text = text,
        color = LocalBookCoverPalette.current?.wordCountFg ?: AppTheme.colors.secondaryText,
        fontSize = 14.sp,
        textAlign = align,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun LastedRow(state: BookInfoUiState, modifier: Modifier) {
    val iconSize = with(LocalDensity.current) { 18.sp.toDp() }
    // summaryText 刻意不随昼夜, 取色两态同值; 未取到色时对齐原版固定淡灰
    val summaryColor = LocalBookCoverPalette.current?.lastedFg
        ?: rememberColor("tv_text_summary")
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(Res.drawable.ic_book_last),
            stringResource(Res.string.read_dur_progress),
            tint = summaryColor,
            modifier = Modifier
                .size(iconSize)
                .padding(end = 2.dp),
        )
        Text(
            text = state.lastedTitle,
            color = summaryColor,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun InfoCover(
    state: BookInfoUiState,
    coverSlot: @Composable (Book?, Modifier) -> Unit,
    modifier: Modifier,
) {
    val actions = LocalBookInfoActions.current
    val book = state.book
    // 对照原 View 版 onMeasure: 高固定 144dp, 宽按比例反推 (视频 16:9, 小说 3:4)
    val coverRatio = if (book?.isVideo == true) 16f / 9f else 3f / 4f
    // align/padding 留在父节点: 共享端点由 SharedBookCover 统一挂在它收到的链首,
    // 与封面同一 LayoutNode 的 padding 会被算进共享元素的起止盒 (起手矩形比可见封面大 8dp)
    Box(modifier) {
        coverSlot(
            book,
            Modifier
                .height(144.dp)
                .aspectRatio(coverRatio, matchHeightConstraintsFirst = true)
                .clip(DesignTokens.shapeSm)
                .listItemFocus()
                .combinedClickable(
                    onClick = { actions.onCoverClick() },
                    onLongClick = { actions.onCoverLongClick() },
                )
        )
    }
}

// ---- 动作行(作者/来源/分组/目录) ----

@Composable
private fun ActionsRow(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    modifier: Modifier,
) {
    val book = state.book
    Row(modifier.fillMaxWidth()) {
        AuthorActionCell(state, actions, Modifier.weight(1f))
        ActionCell(
            iconKey = "ic_web_outline",
            text = book?.originName.orEmpty(),
            modifier = Modifier.weight(1f),
            onClick = { actions.onOriginClick() },
            onLongClick = { actions.onOriginLongClick() },
        )
        ActionCell(
            iconKey = "ic_groups",
            text = state.groupName,
            modifier = Modifier.weight(1f),
            onClick = { actions.onGroupClick() },
        )
        if (book?.isWebFile != true) {
            ActionCell(
                iconKey = "ic_folder_open",
                text = state.tocText ?: stringResource(Res.string.loading),
                modifier = Modifier.weight(1f),
                onClick = { actions.onTocClick() },
            )
        }
    }
}

@Composable
private fun AuthorActionCell(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    modifier: Modifier,
) {
    var authorMenu by remember { mutableStateOf<List<String>>(emptyList()) }
    Box(modifier) {
        ActionCell(
            iconKey = "ic_author",
            text = state.book?.getRealAuthor() ?: stringResource(Res.string.author),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val book = state.book
                val authors = book?.author?.splitNotBlank("\n") ?: return@ActionCell
                when {
                    authors.isEmpty() -> Unit
                    authors.size == 1 -> actions.onSearchAuthor(authors[0], true)
                    else -> authorMenu = authors.toList()
                }
            },
            onLongClick = {
                state.book?.getRealAuthor()?.let { actions.onSearchAuthor(it, false) }
            },
        )
        AppDropdownMenu(
            expanded = authorMenu.isNotEmpty(),
            onDismissRequest = { authorMenu = emptyList() },
        ) {
            authorMenu.forEach { author ->
                MenuItem(author.split("::")[0]) {
                    authorMenu = emptyList()
                    actions.onSearchAuthor(author, true)
                }
            }
        }
    }
}

@Composable
private fun ActionCell(
    iconKey: String,
    text: String,
    modifier: Modifier,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    // 对齐原版 tv_text_summary #909090 固定淡灰 (不随主题); secondaryText 偏深
    val summary = AppTheme.colors.summaryText
    // 两行最小高度, 复刻原 XML lines=2 + gravity=center 的文本垂直居中
    val twoLineHeight = with(LocalDensity.current) { (14.sp * 1.5f * 2).toDp() }
    Column(
        modifier
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = DesignTokens.spacingXs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(rememberPainter(iconKey), null, tint = summary, modifier = Modifier.size(24.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp)
                .heightIn(min = twoLineHeight),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                color = summary,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---- 分类标签(对照 bindKinds: 组名前缀 + FlexboxLayout 换行) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KindsSection(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    modifier: Modifier,
) {
    val otherLabel = stringResource(Res.string.other)
    val groups = remember(state.bookTick) {
        buildKindGroups(state.book?.kind, otherLabel)
    }
    if (groups.isEmpty()) return
    Column(modifier.padding(bottom = DesignTokens.spacingDefault)) {
        groups.forEach { (groupName, items) ->
            FlowRow(Modifier.fillMaxWidth()) {
                if (groups.size > 1 || groupName != otherLabel) {
                    // 组名 label: 加粗 + 0.8 透明, 不可点
                    AppFilletTextButton(
                        text = groupName,
                        alpha = 0.8f,
                        bold = true,
                    )
                }
                items.forEach { (value, fullKind) ->
                    if (value.isNotEmpty()) {
                        AppFilletTextButton(
                            text = value,
                            onClick = { actions.onSearchKind(fullKind, true) },
                            onLongClick = { actions.onSearchKind(value, false) },
                        )
                    }
                }
            }
        }
    }
}

/** kind 解析: `组:值` 归组，其余入"其它"; fullKind 保留原串供 :: 探索跳转 */
private fun buildKindGroups(
    kind: String?,
    otherLabel: String,
): List<Pair<String, List<Pair<String, String>>>> {
    val kinds = kind?.splitNotBlank(",", "\n") ?: return emptyList()
    val groups = linkedMapOf<String, MutableList<Pair<String, String>>>()
    kinds.forEach { k ->
        val tagContent = k.substringBefore("::").trim()
        val groupSplit = tagContent.split(":", limit = 2)
        if (groupSplit.size > 1 && groupSplit.all { it.isNotBlank() }) {
            groups.getOrPut(groupSplit[0].trim()) { mutableListOf() }
                .add(groupSplit[1].trim() to k)
        } else if (tagContent.isNotBlank()) {
            groups.getOrPut(otherLabel) { mutableListOf() }.add(tagContent to k)
        }
    }
    return groups.map { (k, v) -> k to v.toList() }
}

// ---- 简介(可选中; <button>=胶囊动作、<img>=整宽图, 对照 setIntroWithActions) ----

private sealed interface IntroChunk
private class PlainChunk(val text: String) : IntroChunk
private class ButtonChunk(val label: String, val action: String) : IntroChunk

private sealed interface IntroPart
private class IntroTextPart(val chunks: List<IntroChunk>) : IntroPart
private class IntroImagePart(val src: String, val onclick: String? = null) : IntroPart

@Composable
private fun IntroSection(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    modifier: Modifier,
) {
    val intro = state.book?.getDisplayIntro()
    // 原版对空简介直接置空文本 (不留占位标题), 这里同样不渲染整段
    if (intro.isNullOrBlank()) return
    if (!intro.contains('<')) {
        SelectionContainer(modifier.fillMaxWidth()) {
            Text(
                text = intro,
                color = AppTheme.colors.secondaryText,
                fontSize = 14.sp,
            )
        }
        return
    }
    val parts = remember(intro) { parseIntro(intro) }
    SelectionContainer(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            parts.forEach { part ->
                when (part) {
                    is IntroTextPart -> IntroRichText(part) { actions.onDispatchIntroAction(it) }
                    is IntroImagePart -> {
                        // 源站自定义 onclick: 与 button 同通道执行 evalJS; 无则查看大图
                        if (!part.onclick.isNullOrBlank()) {
                            SharedIntroImage(part.src) { actions.onDispatchIntroAction(part.onclick) }
                        } else {
                            SharedIntroImage(part.src) { actions.onShowPhoto(part.src) }
                        }
                    }
                }
            }
        }
    }
}

private fun parseIntro(intro: String): List<IntroPart> {
    val parts = mutableListOf<IntroPart>()
    val chunks = mutableListOf<IntroChunk>()
    fun flush() {
        if (chunks.isNotEmpty()) {
            parts.add(IntroTextPart(chunks.toList()))
            chunks.clear()
        }
    }

    fun walk(parent: Element) {
        for (node in parent.childNodes()) {
            when (node) {
                is TextNode -> chunks.add(PlainChunk(node.getWholeText()))
                is Element -> when (node.tagName().lowercase()) {
                    "button" -> {
                        val label = node.text()
                        if (label.isNotBlank()) {
                            chunks.add(ButtonChunk(label, node.attr("onclick")))
                        }
                    }

                    "img" -> {
                        val src = node.absUrl("src").ifEmpty { node.attr("src") }
                        if (src.isNotBlank()) {
                            flush()
                            // 提取源站自定义 onclick (intro 经 formatKeepRichTags 处理, 属性原样保留),
                            // 点击时优先执行 (与 button 同通道), 否则查看大图
                            val onclick = node.attr("onclick").takeIf { it.isNotBlank() }
                            parts.add(IntroImagePart(src, onclick))
                        }
                    }

                    else -> walk(node)
                }
            }
        }
    }
    walk(Ksoup.parseBodyFragment(intro).body())
    flush()
    return parts
}

@Composable
private fun IntroRichText(part: IntroTextPart, onAction: (String) -> Unit) {
    val secondary = AppTheme.colors.secondaryText
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val text = buildAnnotatedString {
        part.chunks.forEachIndexed { i, chunk ->
            when (chunk) {
                is PlainChunk -> append(chunk.text)
                is ButtonChunk -> appendInlineContent("btn$i", chunk.label)
            }
        }
    }
    // 行内胶囊: 有意偏离原版 IntroButtonSpan(14×10), 与分类标签 item_fillet_text 视觉统一;
    // 占位尺寸 = 文本 + 胶囊内边距×2 (取组件里的基础值), 背景/按压/文字统一走 AppFilletTextButton
    val inline = mutableMapOf<String, InlineTextContent>()
    part.chunks.forEachIndexed { i, chunk ->
        if (chunk !is ButtonChunk) return@forEachIndexed
        val layout = textMeasurer.measure(AnnotatedString(chunk.label), TextStyle(fontSize = 14.sp))
        val w = with(density) { (layout.size.width + (filletChipPaddingH * 2).toPx()).toSp() }
        val h = with(density) { (layout.size.height + (filletChipPaddingV * 2).toPx()).toSp() }
        inline["btn$i"] = InlineTextContent(
            Placeholder(w, h, PlaceholderVerticalAlign.TextCenter),
        ) {
            DisableSelection {
                AppFilletTextButton(
                    text = chunk.label,
                    modifier = Modifier.fillMaxSize(),
                    onClick = { onAction(chunk.action) },
                )
            }
        }
    }
    Text(
        text = text,
        color = secondary,
        fontSize = 14.sp,
        inlineContent = inline,
        modifier = Modifier.fillMaxWidth(),
    )
}

// ---- 底部按钮(对照 ArcoButton tintBottom / Primary.Large) ----

@Composable
private fun BottomButtons(
    state: BookInfoUiState,
    actions: BookInfoUiActions,
    modifier: Modifier,
) {
    val colors = AppTheme.colors
    val bottomBg = colors.bottomBackground
    val shelfText = if (ColorUtils.isColorLight(bottomBg.toArgb())) Color(0xDE000000)
    else Color.White
    Row(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = DesignTokens.spacingLg),
    ) {
        ArcoSolidButton(
            text = rememberString(
                if (state.inBookshelf) "remove_from_bookshelf"
                else "add_to_bookshelf"
            ),
            bg = bottomBg,
            textColor = shelfText,
            modifier = Modifier
                .weight(1f)
                .padding(start = DesignTokens.spacingLg, end = DesignTokens.spacingLg),
        ) { actions.onShelfClick() }
        ArcoSolidButton(
            text = stringResource(Res.string.reading),
            bg = colors.accent,
            textColor = if (ColorUtils.isColorLight(AppTheme.colors.accent.toArgb())) Color.Black else Color.White,
            modifier = Modifier
                .weight(1f)
                .padding(end = DesignTokens.spacingLg),
        ) { actions.onReadClick() }
    }
}

@Composable
private fun ArcoSolidButton(
    text: String,
    bg: Color,
    textColor: Color,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val realBg = if (pressed) Color(ColorUtils.darkenColor(bg.toArgb())) else bg
    Box(
        modifier
            .height(DesignTokens.viewHeightXl)
            .clip(DesignTokens.shapeDefault)
            .background(realBg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = textColor, fontSize = 14.sp, maxLines = 1)
    }
}
