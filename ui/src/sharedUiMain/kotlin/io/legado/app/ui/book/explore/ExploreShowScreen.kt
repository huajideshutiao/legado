package io.legado.app.ui.book.explore

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.model.webBook.PluginFilterSession
import io.legado.app.ui.bookshelf.BookshelfBadge
import io.legado.app.ui.bookshelf.CoverSlotRatio
import io.legado.app.ui.bookshelf.KindLabels
import io.legado.app.ui.bookshelf.LocalCoverRatioLayout
import io.legado.app.ui.bookshelf.ShelfExploreListItem
import io.legado.app.ui.bookshelf.ShelfGridItem
import io.legado.app.ui.bookshelf.coverResourceKey
import io.legado.app.ui.bookshelf.shelfCoverHeightDp
import io.legado.app.ui.bookshelf.toCoverBook
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.root.LocalSharedCoverBinding
import io.legado.app.ui.root.rememberSharedCoverSourceBinding
import io.legado.app.ui.compose.component.AppTitleBar
import io.legado.app.ui.compose.component.FastScrollLazyVerticalGrid
import io.legado.app.ui.compose.component.FastScrollLazyVerticalStaggeredGrid
import io.legado.app.ui.compose.component.PullToRefreshDefaults
import io.legado.app.ui.compose.component.listItemFocus
import io.legado.app.ui.compose.component.OverflowMenu
import io.legado.app.ui.compose.component.pullToRefresh
import io.legado.app.ui.compose.component.rememberPullToRefreshState
import io.legado.app.ui.compose.component.rememberResponsiveColumns
import io.legado.app.ui.compose.component.rememberResponsiveStaggeredGridColumns
import io.legado.app.ui.compose.platform.rememberPainter
import io.legado.app.ui.compose.theme.AppTheme
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.explore_cols
import legado.ui.generated.resources.ic_star
import legado.ui.generated.resources.ic_star_border
import legado.ui.generated.resources.in_favorites
import legado.ui.generated.resources.intro_show_null
import legado.ui.generated.resources.login
import legado.ui.generated.resources.out_favorites
import legado.ui.generated.resources.source_filter_rule
import legado.ui.generated.resources.switchLayout
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/*
 * 下沉所需资源 key 清单 (供 ResourceProvider 各平台 actual 补全)
 *
 * Painter key (drawable):
 *   - ic_layout_list     列表布局图标
 *   - ic_layout_video    视频布局图标
 *   - ic_author          作者图标 (已存在, 复用 BookshelfComposablesShared)
 *   - ic_book_last       最新章节图标 (已存在, 复用 BookshelfComposablesShared)
 *   - ic_bookmark        网格 tier 书架徽标
 *
 * String key (string):
 *   - discovery          发现页标题
 *   - in_favorites       已收藏 (收藏菜单项文案)
 *   - out_favorites      未收藏 (收藏菜单项文案)
 *   - switchLayout       布局切换 contentDescription
 *   - login              书源登录菜单项 (书源带登录入口时显示)
 *   - source_filter_rule 源过滤规则菜单
 *   - bottom_line        到底文案
 *   - empty              空文案
 *   - error_load_msg     错误加载文案 (带 %s 格式参数, "点击查看详情")
 *   - intro_show_null    简介为空时回退文案 (替 trimIntro 的 context.getString)
 *
 * L3 不可下沉项 (保留 app 端, 通过 slot 注入):
 *   - 封面渲染 (原 app 端 ShelfCover)
 *     → coverSlot: @Composable (book, inBookshelf, coverRatio, modifier) -> Unit
 *     (现各端统一默认 SharedBookCover)
 *   - AndroidView { LinearLayout + setUpExploreOptions(viewModel.exploreOptions) }
 *     → optionsRowSlot: @Composable () -> Unit (读当前参数快照 + 调 actions.onExploreOptionChanged)
 *   - AndroidView { ItemExploreVideoBinding } (视频卡 ViewBinding)
 *     → videoItemSlot: @Composable (book, inBookshelf, onClick, onLongClick) -> Unit
 *
 *   注: AppConfig.bookshelfCoverHeight 已在 shared AppConfigAccessor 暴露, 直接读。
 *
 * Color 复用:
 *   - md_green_600 (#43A047, 书架内绿点) → 内联 Color(0xFF43A047), 复刻 R.color.md_green_600
 */

/** 书架内绿点颜色 (复刻 R.color.md_green_600 = #43A047, Material Green 600) */
private val InBookshelfDotColor = Color(0xFF43A047)

/** 触底预加载阈值 (倒数第 N 项可见时触发下一页加载) */
private const val PRELOAD_THRESHOLD = 5

/**
 * 触底预加载的**重判信号** (只决定"何时再判一次", 不参与判据本身)。
 *
 * 分两种形态, 不能合并成一个"滚动位置 + 内容规模"的键:
 *
 * - [Scrolled]: 列表可继续前滚时只认滚动位置。对照 archive 只在 `onScrolled` 里判
 *   (`findLastVisibleItemPosition() >= lm.itemCount - 2`): 新页 append 改变内容规模时
 *   不重复判定, 否则视口停在末几项会"不滚动也连拉多页"。
 * - [Resized]: 列表已无法前滚 (整页被一次性显示完) 时滚动位置恒为 (0, 0), 键永不变化,
 *   改用内容规模——每拉回一页就再判一次, 直到书源到底。
 *
 * 只取滚动位置时, 宽屏/大屏一次性显示完整页 → 键恒为 (0, 0) → snapshotFlow 不发射
 * → 下一页永远不加载 (原版在同样场景也不触发, 但它只在手机窄屏跑, 桌面端天生宽屏);
 * 只取内容规模时, 窄屏又会因每页 append 而重复判定。两者必须分开。
 */
private sealed interface ExplorePreloadSignal {
    data class Scrolled(
        val firstVisibleItemIndex: Int,
        val firstVisibleItemScrollOffset: Int,
    ) : ExplorePreloadSignal

    data class Resized(val totalItemsCount: Int) : ExplorePreloadSignal
}

/**
 * 发现结果页展示状态 (KMP 共享)。
 *
 * app 端 `ExploreShowActivity` 在 `Content()` 内将自己的 `mutableStateOf` 字段打包为
 * 本 data class 传入; 桌面/iOS 端可同样构造本类复用 [ExploreShowScreen]。
 *
 * 字段语义对照 app 端原 `ExploreShowActivity` 同名字段:
 * - [title] / [books] / [exploreStyle] / [isFavorite] / [footerLoading] / [footerText]:
 *   与 Activity 同名字段一一对应
 * - [canLogin]: 书源带登录入口 (对照原 hasLoginUrl), 菜单"书源登录"显隐
 * - [bookshelfVersion]: 书架增删时递增驱动重组刷新绿点/徽标
 * - [scrollTopEpoch]: 标题栏点击回顶信号, >0 时触发列表 animateScrollToItem(0)
 * - [pluginFilterSource]: 插件源筛选入口目标 (非插件源为 null), 驱动 [PluginExploreFilterRow]
 */
data class ExploreShowUiState(
    val title: String,
    val books: List<SearchBook>,
    val exploreStyle: Int,
    val isFavorite: Boolean,
    /**
     * 书源是否带登录入口 (对照原 hasLoginUrl: loginUrl/loginUi 非空)。
     * 控制菜单"书源登录"项的显隐 (常隐)。
     */
    val canLogin: Boolean,
    val bookshelfVersion: Int,
    val scrollTopEpoch: Int,
    val footerLoading: Boolean,
    val footerText: String?,
    val pluginFilterSource: PluginFilterSource? = null,
    /** 筛选分类页的会话筛选实例 (漫画 [io.legado.app.model.webBook.MangaFilterSession] /
     * 视频 [io.legado.app.model.webBook.AnimeFilterSession], 随页面销毁)。 */
    val pluginExploreFilters: PluginFilterSession? = null,
)

/**
 * 插件源筛选入口目标 (仅"筛选"分类页推送): 源 url 供取筛选会话, 源名供 chip 文案。
 */
data class PluginFilterSource(
    val sourceUrl: String,
    val sourceName: String,
)

/**
 * 发现结果页用户交互回调 (KMP 共享)。
 *
 * app 端 `ExploreShowActivity` 实现本接口 (已有同名方法直接 `override` 别名桥接);
 * 桌面/iOS 端可自行实现接入各自平台行为。
 *
 * 设计: 返回式回调, 无 Android Context 依赖。所有需要 Android 专属 API 的动作
 * (如 [onBookClick] 跳详情/视频播放、[onShowColumnPicker] 弹 numberPicker)
 * 由 app 端实现内部桥接到 Activity。
 */
interface ExploreShowUiActions {
    /** 返回 (标题栏返回箭头 / 系统返回手势) */
    fun onBack()

    /** 标题栏点击 (对照原 toolbar 点击回顶) */
    fun onTitleClick()

    /** 菜单 - 切换收藏/取消收藏 (原标题栏星标按钮移入菜单) */
    fun onToggleFavorite()

    /** 下拉/F5 刷新列表 (清空 books + 重拉第一页, 对照 registerRefreshHandler 语义) */
    fun onRefresh()

    /** 菜单 - 书源登录 (宿主弹登录 Overlay; 仅 canLogin 时菜单显示) */
    fun onLogin()

    /** 切换布局 (list/grid/video) */
    fun onSwitchLayout()

    /** 长按布局图标弹列数选择 */
    fun onShowColumnPicker()

    /** 溢出菜单 - 显示源过滤规则 */
    fun onShowSourceFilterRule()

    /** footer 点击 (错误时弹详情与复制, 否则触发加载下一页) */
    fun onFooterClick()

    /** 触底预加载 (末项进入倒数第 [PRELOAD_THRESHOLD] 项时触发) */
    fun onScrollToBottom()

    /** 书籍点击/长按 (补 notShelf type 后进详情, 宿主实现跳转); [sharedToken] = 被点封面自签的配对 token */
    fun onBookClick(book: SearchBook, longClick: Boolean, sharedToken: String?)

    /** 查询书籍是否在书架 (绿点/徽标渲染用) */
    fun isInBookshelf(book: SearchBook): Boolean

    /** 参数 chip 变化 (宿主清空 books + 重新 explore) */
    fun onExploreOptionChanged()

    /**
     * 筛选重置 (入口行"重置"): 宿主换新默认会话实例、同步 UiState 并重载第 1 页, 仍停留筛选面。
     */
    fun onPluginFiltersReset() {}

    /** 筛选面板打开/关闭: 编辑期间暂停翻页, 关闭未改动时恢复。 */
    fun onPluginFilterEditingChanged(editing: Boolean) {}
}

/**
 * 发现结果页 Composable (KMP 版, 下沉自 app 端 ExploreShowScreen.kt)。
 *
 * 标题栏 (收藏/布局切换/溢出) + 参数 chip 行 + 下拉刷新结果列表 + 触底加载 footer。
 * 三 tier 条目与 SearchScreen 同构 (对照 item_bookshelf_list/grid、item_explore_video)。
 *
 * @param state 展示状态
 * @param actions 交互回调
 * @param optionsRowSlot 参数 chip 行 (L3: AndroidView + LinearLayout + setUpExploreOptions)
 *   - 内部读当前参数快照 + 调 actions.onExploreOptionChanged
 * @param videoItemSlot 视频卡 (L3: ItemExploreVideoBinding ViewBinding)
 *   - 调用方传入 (book, inBookshelf, onClick, onLongClick)
 * @param coverSlot 封面 (默认 SharedBookCover)
 *   - 调用方传入 (book, inBookshelf, coverRatio, modifier) 已含尺寸约束
 */
@Composable
fun ExploreShowScreen(
    state: ExploreShowUiState,
    actions: ExploreShowUiActions,
    optionsRowSlot: @Composable () -> Unit,
    videoItemSlot: @Composable (
        book: SearchBook,
        inBookshelf: Boolean,
        onClick: () -> Unit,
        onLongClick: () -> Unit,
    ) -> Unit,
    coverSlot: @Composable (
        book: SearchBook,
        inBookshelf: Boolean,
        coverRatio: CoverSlotRatio,
        modifier: Modifier,
    ) -> Unit,
) {
    // 封面比例布局状态: 持有者在路由层 (ScreenModel 内部状态, 与结果集同寿命),
    // 活跃集合随发现结果增删在此层提交, 先于条目级生效
    val coverRatioState = LocalCoverRatioLayout.current
    val activeCoverResources = remember(state.books, state.bookshelfVersion) {
        state.books.mapTo(HashSet()) { it.coverResourceKey(actions.isInBookshelf(it)) }
    }
    SideEffect { coverRatioState?.updateActiveResources(activeCoverResources) }
    val pullState = rememberPullToRefreshState()
    val isRefreshing = state.books.isEmpty() && state.footerLoading
    Column(Modifier.fillMaxSize()) {
        AppTitleBar(
            title = state.title,
            onBack = actions::onBack,
            // 对齐原 toolbar 点击回顶
            modifier = Modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { actions.onTitleClick() },
            actions = { ExploreActions(state, actions) },
        )
        optionsRowSlot()
        // 插件源筛选面板 (仅"筛选"分类页; 会话实例挂 VM 随页面销毁, 不持久化)
        PluginExploreFilterRow(
            target = state.pluginFilterSource,
            filters = state.pluginExploreFilters,
            onFiltersApplied = actions::onExploreOptionChanged,
            onResetFilters = actions::onPluginFiltersReset,
            onEditingChanged = actions::onPluginFilterEditingChanged,
        )
        Box(Modifier.weight(1f)) {
            ResultArea(
                state, actions, videoItemSlot, coverSlot,
                Modifier.fillMaxSize().pullToRefresh(isRefreshing, pullState, onRefresh = actions::onRefresh),
            )
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = isRefreshing,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
}

// ===== 菜单 (对齐 explore_bar.xml) =====

@Composable
private fun ExploreActions(state: ExploreShowUiState, actions: ExploreShowUiActions) {
    val colors = AppTheme.colors
    // 收藏: 常显星标按钮 (对齐原版 menu_star: ic_star/ic_star_border, 文案随状态切 in/out_favorites)
    IconButton(onClick = actions::onToggleFavorite) {
        Icon(
            painter = painterResource(
                if (state.isFavorite) Res.drawable.ic_star else Res.drawable.ic_star_border
            ),
            contentDescription = stringResource(
                if (state.isFavorite) Res.string.in_favorites else Res.string.out_favorites
            ),
            tint = colors.primaryText,
        )
    }
    OverflowMenu { dismiss ->
        // 布局切换移入溢出菜单 (原常显图标按钮, 单击切换布局)
        DropdownMenuItem(
            onClick = { dismiss(); actions.onSwitchLayout() },
        ) {
            Text(stringResource(Res.string.switchLayout), color = colors.primaryText)
        }
        // 列数选择: 原布局切换长按入口 (对齐原 iconItemOnLongClick), 独立成项保留功能
        DropdownMenuItem(
            onClick = { dismiss(); actions.onShowColumnPicker() },
        ) {
            Text(stringResource(Res.string.explore_cols), color = colors.primaryText)
        }
        // 书源登录: 常隐, 仅书源带登录入口 (loginUrl/loginUi 非空, 对照原 hasLoginUrl) 时显示
        if (state.canLogin) {
            DropdownMenuItem(
                onClick = { dismiss(); actions.onLogin() },
            ) {
                Text(stringResource(Res.string.login), color = colors.primaryText)
            }
        }
        DropdownMenuItem(
            onClick = { dismiss(); actions.onShowSourceFilterRule() },
        ) {
            Text(stringResource(Res.string.source_filter_rule), color = colors.primaryText)
        }
    }
}

// ===== 结果列表: tier 选择对齐原 initAdapter 的 exploreStyle 魔数 =====

@Composable
private fun ResultArea(
    state: ExploreShowUiState,
    actions: ExploreShowUiActions,
    videoItemSlot: @Composable (
        book: SearchBook,
        inBookshelf: Boolean,
        onClick: () -> Unit,
        onLongClick: () -> Unit,
    ) -> Unit,
    coverSlot: @Composable (
        book: SearchBook,
        inBookshelf: Boolean,
        coverRatio: CoverSlotRatio,
        modifier: Modifier,
    ) -> Unit,
    modifier: Modifier,
) {
    val books = state.books
    @Suppress("UNUSED_EXPRESSION") state.bookshelfVersion // 书架增删时重组刷新绿点/徽标
    val style = state.exploreStyle
    val isVideo = BookSource.exploreStyleIsVideo(style)
    val cols = BookSource.exploreStyleCols(style)
    val spanCount = if (cols <= 1) 1 else cols
    val isVideoStaggered = isVideo && cols >= 2
    val navPad = WindowInsets.navigationBars.asPaddingValues()
    val gridState = rememberLazyGridState()
    val staggeredGridState = rememberLazyStaggeredGridState()
    LaunchedEffect(state.scrollTopEpoch) {
        if (state.scrollTopEpoch > 0) {
            if (isVideoStaggered) staggeredGridState.animateScrollToItem(0)
            else gridState.animateScrollToItem(0)
        }
    }
    // 触底预加载: 判据统一为"末项 (含 footer) 进入倒数第 PRELOAD_THRESHOLD 项"。
    // 宽屏整页一次性显示完时末项必然可见, 该判据天然成立, 无需另开"填不满就续拉"的分支。
    // 重判信号分可前滚/不可前滚两种形态 (理由见 [ExplorePreloadSignal]);
    // 重复触发由 ExploreShowScreenModel.footerHasMore / footerLoading 与 VM 的
    // "去重后无增长即到底"兜底拦住, 不会无限连拉。
    LaunchedEffect(gridState, staggeredGridState, isVideoStaggered) {
        if (isVideoStaggered) {
            snapshotFlow {
                if (staggeredGridState.canScrollForward) {
                    ExplorePreloadSignal.Scrolled(
                        firstVisibleItemIndex = staggeredGridState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = staggeredGridState.firstVisibleItemScrollOffset,
                    )
                } else {
                    ExplorePreloadSignal.Resized(staggeredGridState.layoutInfo.totalItemsCount)
                }
            }.collect {
                val layout = staggeredGridState.layoutInfo
                if (layout.totalItemsCount <= 0) return@collect
                val last = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
                if (last >= layout.totalItemsCount - PRELOAD_THRESHOLD) {
                    actions.onScrollToBottom()
                }
            }
        } else {
            snapshotFlow {
                if (gridState.canScrollForward) {
                    ExplorePreloadSignal.Scrolled(
                        firstVisibleItemIndex = gridState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = gridState.firstVisibleItemScrollOffset,
                    )
                } else {
                    ExplorePreloadSignal.Resized(gridState.layoutInfo.totalItemsCount)
                }
            }.collect {
                val layout = gridState.layoutInfo
                if (layout.totalItemsCount <= 0) return@collect
                val last = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
                if (last >= layout.totalItemsCount - PRELOAD_THRESHOLD) {
                    actions.onScrollToBottom()
                }
            }
        }
    }
    if (isVideoStaggered) {
        FastScrollLazyVerticalStaggeredGrid(
            columns = rememberResponsiveStaggeredGridColumns(spanCount),
            state = staggeredGridState,
            modifier = modifier.fillMaxWidth(),
            contentPadding = navPad,
        ) {
            items(books, key = { it.bookUrl }, contentType = { "exploreBook" }) { book ->
                val binding = rememberSharedCoverSourceBinding(book.bookUrl, "explore-result")
                CompositionLocalProvider(LocalSharedCoverBinding provides binding) {
                    videoItemSlot(
                        book,
                        actions.isInBookshelf(book),
                        { actions.onBookClick(book, false, binding.pageToken) },
                        { actions.onBookClick(book, true, binding.pageToken) },
                    )
                }
            }
            item(span = StaggeredGridItemSpan.FullLine) { LoadMoreFooter(state, actions) }
        }
    } else {
        FastScrollLazyVerticalGrid(
            columns = rememberResponsiveColumns(spanCount),
            state = gridState,
            modifier = modifier.fillMaxWidth(),
            contentPadding = navPad,
        ) {
            items(books, key = { it.bookUrl }, contentType = { "exploreBook" }) { book ->
                // 共享配对身份按条目下发: 被点的封面就是出发端 (token 由页面+区块+条目派生,
                // 点击时交给导航),
                // 因此同屏重复的封面 (同书/同 URL) 也不会互相抢正身
                val binding = rememberSharedCoverSourceBinding(book.bookUrl, "explore-result")
                CompositionLocalProvider(LocalSharedCoverBinding provides binding) {
                    when {
                        isVideo && cols >= 1 -> videoItemSlot(
                            book,
                            actions.isInBookshelf(book),
                            { actions.onBookClick(book, false, binding.pageToken) },
                            { actions.onBookClick(book, true, binding.pageToken) },
                        )

                        spanCount == 1 -> {
                            val isVideoStyle = cols == 0 && isVideo
                            ShelfExploreListItem(
                                book = book,
                                isVideoStyle = isVideoStyle,
                                inBookshelf = actions.isInBookshelf(book),
                                onClick = { actions.onBookClick(book, false, binding.pageToken) },
                                onLongClick = { actions.onBookClick(book, true, binding.pageToken) },
                                coverSlot = { modifier ->
                                    coverSlot(
                                        book,
                                        actions.isInBookshelf(book),
                                        // 列表条目恒固定比例 (对照原版 bindListCard isVideoStyle ? VIDEO : NOVEL)
                                        if (isVideoStyle) CoverSlotRatio.VIDEO else CoverSlotRatio.NOVEL,
                                        modifier,
                                    )
                                },
                            )
                        }

                        else -> {
                            val displayBook = remember(book, actions.isInBookshelf(book)) {
                                book.toCoverBook(actions.isInBookshelf(book))
                            }
                            ShelfGridItem(
                                book = displayBook,
                                coverReloadTick = 0,
                                refreshingUrls = emptySet(),
                                onClick = { actions.onBookClick(book, false, binding.pageToken) },
                                onLongClick = { actions.onBookClick(book, true, binding.pageToken) },
                                inBookshelf = actions.isInBookshelf(book),
                                coverSlot = { b, modifier, coverRatio, _ ->
                                    coverSlot(book, actions.isInBookshelf(book), coverRatio, modifier)
                                },
                            )
                        }
                    }
                }
            }
            // footer 不设 key: 首屏仅 footer 可见时, keyed 锚定会让视口跟随 footer 被顶到列表末尾;
            // 无 key 走位置锚定, 数据到达后停在顶部 (对齐 RecyclerView)
            item(span = { GridItemSpan(maxLineSpan) }) { LoadMoreFooter(state, actions) }
        }
    }
}

/** 对照 LoadMoreView 三态: 加载转圈 / 到底文案 / 错误点击看详情与复制 */
@Composable
private fun LoadMoreFooter(state: ExploreShowUiState, actions: ExploreShowUiActions) {
    val colors = AppTheme.colors
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable { actions.onFooterClick() },
        contentAlignment = Alignment.Center,
    ) {
        if (state.footerLoading) {
            CircularProgressIndicator(
                color = colors.accent,
                modifier = Modifier
                    .padding(DesignTokens.spacingDefault)
                    .size(36.dp),
            )
        } else {
            state.footerText?.let {
                Text(
                    // 复刻 XML singleLine 语义: 渲染为空格单行, 而非 maxLines=1 的截断
                    text = it.replace("\n", " "),
                    color = colors.secondaryText,
                    fontSize = 14.sp,
                    maxLines = 1,
                    modifier = Modifier.padding(DesignTokens.spacingMd),
                )
            }
        }
    }
}

