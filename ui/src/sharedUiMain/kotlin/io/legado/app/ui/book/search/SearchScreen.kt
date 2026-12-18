package io.legado.app.ui.book.search

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.data.entities.BaseBook
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.model.webBook.ExploreOptionUiState
import io.legado.app.model.webBook.PluginFilterSession
import io.legado.app.model.webBook.SEARCH_LAYOUT_SOURCE_GROUP
import io.legado.app.model.webBook.SourceSearchGroup
import io.legado.app.ui.main.home.SectionCoverRow
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import io.legado.app.ui.main.home.SectionTitleRow
import io.legado.app.ui.book.manga.extension.PluginSearchFilterRow
import io.legado.app.ui.book.read.ReadMenuFab
import io.legado.app.ui.bookshelf.CoverRatioLayoutState
import io.legado.app.ui.bookshelf.CoverSlotRatio
import io.legado.app.ui.bookshelf.KindLabels
import io.legado.app.ui.bookshelf.LocalBookCoverSlot
import io.legado.app.ui.bookshelf.LocalCoverRatioLayout
import io.legado.app.ui.bookshelf.coverResourceKey
import io.legado.app.ui.root.LocalSharedCoverBinding
import io.legado.app.ui.root.rememberSharedCoverSourceBinding
import io.legado.app.ui.bookshelf.ShelfExploreListItem
import io.legado.app.ui.bookshelf.ShelfGridItem
import io.legado.app.ui.bookshelf.ShelfLastUpdateText
import io.legado.app.ui.bookshelf.ShelfListItem
import io.legado.app.ui.bookshelf.ShelfRowIcon
import io.legado.app.ui.bookshelf.ShelfVideoItem
import io.legado.app.ui.bookshelf.shelfCoverHeightDp
import io.legado.app.ui.bookshelf.UnreadBadge
import io.legado.app.ui.bookshelf.toCoverBook
import io.legado.app.ui.compose.component.AppFilletTextButton
import io.legado.app.ui.compose.component.ExploreOptionsRow
import io.legado.app.ui.compose.component.AppMenuCheckbox
import io.legado.app.ui.compose.component.AppSearchField
import io.legado.app.ui.compose.component.AppTitleBar
import io.legado.app.ui.compose.component.FastScrollLazyVerticalGrid
import io.legado.app.ui.compose.component.FastScrollLazyVerticalStaggeredGrid
import io.legado.app.ui.compose.component.listItemFocus
import io.legado.app.ui.compose.component.OverflowMenu
import io.legado.app.ui.compose.component.rememberResponsiveColumns
import io.legado.app.ui.compose.component.rememberResponsiveStaggeredGridColumns
import io.legado.app.ui.compose.platform.rememberNavigationBarPaddingValues
import io.legado.app.ui.compose.platform.rememberPainter
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.compose.theme.LocalEInk
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.ignoreError
import kotlinx.coroutines.flow.distinctUntilChanged
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.all_source
import legado.ui.generated.resources.book_source_manage
import legado.ui.generated.resources.bookshelf
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.clear
import legado.ui.generated.resources.intro_show_null
import legado.ui.generated.resources.log
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.precision_search
import legado.ui.generated.resources.search
import legado.ui.generated.resources.searchHistory
import legado.ui.generated.resources.search_book_key
import legado.ui.generated.resources.search_result_empty
import legado.ui.generated.resources.search_result_empty_close_precision
import legado.ui.generated.resources.search_result_empty_switch_all
import legado.ui.generated.resources.search_scope
import legado.ui.generated.resources.search_tags
import legado.ui.generated.resources.source_filter_rule
import legado.ui.generated.resources.stop
import org.jetbrains.compose.resources.stringResource

/**
 * 搜索界面导航回调 (KMP 版)。
 *
 * 原 app 端由 `SearchActivity` 直接 `startActivity<X>()` 跳转, 下沉后改为回调注入,
 * 由宿主 (app Activity / desktop 窗口) 实现具体跳转。
 */
interface SearchNavCallbacks {

    /** 返回 (标题栏返回箭头 / 系统返回手势)。 */
    fun onBack()

    /** 点击书籍 (补 notShelf type 后进详情, 宿主实现跳转); [sharedToken] = 被点封面自签的共享配对 token。 */
    fun onBookClick(book: BaseBook, longClick: Boolean = false, sharedToken: String? = null)

    /** 按源分类区块标题点击: 进单源搜索结果页 (发现 show 界面, 数据走 [source] 的搜索 url);
     *  [tagValues]/[tagNames] 为本次搜索的已选标签值与显示名。 */
    fun onSourceSectionClick(
        source: BookSource,
        keyword: String,
        tagValues: List<String?>,
        tagNames: List<String>,
    )

    /** 进入书源管理页。 */
    fun onManageBookSources()

    /** 弹出搜索范围对话框 (分组/书源选择)。 */
    fun onAlertSearchScope()

    /** 弹出书源过滤规则列表对话框。 */
    fun onShowSourceFilterRule()

    /** 弹出应用日志对话框。 */
    fun onShowAppLog()

    /**
     * 清空搜索历史 (宿主实现, 通常弹确认对话框)。
     *
     * 原 app 端 [SearchActivity.alertClearHistory] 弹 `R.string.sure_clear_search_history` 确认框,
     * 用户确认后调 `viewModel.clearHistory()`。下沉后由宿主决定是否弹确认。
     * 默认实现直接清空 (桌面端验证场景), app 端 override 弹确认框保留原交互。
     */
    fun onClearHistory()
}

/**
 * 默认空实现: 桌面端验证场景使用, 所有回调 no-op。
 * (app 端实现自己的 SearchNavCallbacks 跳转到对应 Activity)
 */
object NoOpSearchNavCallbacks : SearchNavCallbacks {
    override fun onBack() {}
    override fun onBookClick(book: BaseBook, longClick: Boolean, sharedToken: String?) {}
    override fun onSourceSectionClick(
        source: BookSource,
        keyword: String,
        tagValues: List<String?>,
        tagNames: List<String>,
    ) {}
    override fun onManageBookSources() {}
    override fun onAlertSearchScope() {}
    override fun onShowSourceFilterRule() {}
    override fun onShowAppLog() {}
    // 桌面端验证场景: 清空历史 no-op (原 shared InputHelp 直接 viewModel.clearHistory()
    // 的行为改由宿主决定, app 端 override 弹确认框保留原交互)
    override fun onClearHistory() {}
}

/**
 * 搜索界面 Composable (KMP 版)。
 *
 * 下沉自 app 端 `SearchScreen(activity: SearchActivity)`, 替换:
 * - `SearchActivity` 持有状态 → [viewModel] StateFlow 收集 (collectAsState)
 * - `activity.startActivity<X>` → [navCallbacks] 接口回调
 * - `stringResource(R.string.xxx)` → [rememberString]("xxx") (Android actual 动态查 R.string, 桌面返回 key)
 * - `painterResource(R.drawable.xxx)` → [rememberPainter]("xxx")
 * - `colorResource(R.color.xxx)` → [AppTheme.colors] 语义色
 * - `WindowInsets.navigationBars.asPaddingValues()` → `rememberNavigationBarPaddingValues()` (跨平台导航栏 padding)
 * - `ShelfCover` (原 app 专属) → [coverSlot] / [shelfCoverSlot] 注入, 未传时取 [LocalBookCoverSlot]
 * - `KindLabels` / `UnreadBadge` (app 专属) → 复用书架 shared 版同名组件
 * - `binding.llFilter.setUpExploreOptions` (单源搜索选项 chip) → [ExploreOptionsRow]
 *   (与发现页参数行共用同一实现)
 * - `VideoExploreShowAdapter` / `ItemExploreVideoBinding.bindVideoCard` (视频卡) →
 *   书架 shared 版同名组件 [ShelfVideoItem]
 *
 * @param viewModel KMP 版 [SearchViewModel]
 * @param navCallbacks 路由回调, 默认 [NoOpSearchNavCallbacks]
 * @param coverSlot 搜索结果封面注入 (list/grid 两档条目共用)。null 时取
 *   [LocalBookCoverSlot] (默认 SharedBookCover, 各端统一), 与书架/发现同源。
 *   coverRatio 供各端选封面比例 (对照 CoverSlotRatio)
 * @param shelfCoverSlot 输入帮助区书架命中项封面注入, 契约同 [coverSlot] (条目类型为 Book)
 */
@Composable
fun SearchScreen(
    viewModel: SearchViewModel,
    navCallbacks: SearchNavCallbacks = NoOpSearchNavCallbacks,
    modifier: Modifier = Modifier,
    coverSlot: (@Composable (SearchBook, Modifier, CoverSlotRatio) -> Unit)? = null,
    shelfCoverSlot: (@Composable (Book, Modifier, CoverSlotRatio, Int) -> Unit)? = null,
) {
    val colors = AppTheme.colors

    // 封面 slot: 显式传入优先, 否则取 CompositionLocal (对照 BookshelfScreen / ExploreShowRoute)
    val bookCoverSlot = LocalBookCoverSlot.current
    val resolvedShelfCoverSlot = shelfCoverSlot ?: bookCoverSlot
    // 默认 lambda 只建一次: 每次重组换实例, 会让结果列表所有可见条目一起重组
    // (参照书架 BookshelfScreen.kt 的 bookCoverSlot 透传注释)
    val resolvedCoverSlot: @Composable (SearchBook, Modifier, CoverSlotRatio) -> Unit =
        remember(coverSlot, bookCoverSlot, viewModel) {
            coverSlot ?: { book, coverModifier, coverRatio ->
                // SearchBook → Book 适配 LocalBookCoverSlot 签名 (同 ExploreShowRoute);
                // 渲染时就按书架态打 notShelf 标记, 非书架书的封面才不会落进持久缓存区
                val inShelf = viewModel.isInBookShelf(book)
                bookCoverSlot(
                    remember(book, inShelf) { book.toCoverBook(inShelf) },
                    coverModifier,
                    coverRatio,
                    0,
                )
            }
        }

    // 收集 UI 状态
    val query by viewModel.query.collectAsState()
    val inputHelpVisible by viewModel.inputHelpVisible.collectAsState()
    val historyKeys by viewModel.historyKeys.collectAsState()
    val selectedTags by viewModel.selectedTags.collectAsState()
    val tagSuggestions by viewModel.tagSuggestions.collectAsState()
    val bookshelfBooks by viewModel.bookshelfBooks.collectAsState()
    val resultBooks by viewModel.searchBooks.collectAsState(initial = emptyList())
    val searchGroups by viewModel.searchGroups.collectAsState(initial = emptyList<SourceSearchGroup>())
    val isSearching by viewModel.isSearching.collectAsState()
    val hasMore by viewModel.hasMore.collectAsState()
    val focusEpoch by viewModel.focusEpoch.collectAsState()
    val scopeVersion by viewModel.scopeVersion.collectAsState()
    val bookshelfVersion by viewModel.bookshelfVersion.collectAsState()
    val precisionSearch by viewModel.precisionSearch.collectAsState()
    val manualStopped by viewModel.manualStopped.collectAsState()

    // 封面比例布局状态: 互斥的帮助区与结果区共用一份, 两者切换不丢已确定的 AUTO 比例。
    // 活跃集合 = 搜索结果 ∪ 按源分类各组结果 ∪ 书架命中区, 随结果集增删收敛
    // (新关键词重搜时搜索结果身份全部清出, 书架命中区仍在页内则保留);
    // 持有者在页面组合内, 页面离开组合即整体丢弃
    val coverRatioState = remember { CoverRatioLayoutState() }
    val activeCoverResources = remember(resultBooks, searchGroups, bookshelfBooks, bookshelfVersion) {
        buildSet {
            resultBooks.forEach { add(it.coverResourceKey(viewModel.isInBookShelf(it))) }
            searchGroups.forEach { group ->
                group.books.forEach { add(it.coverResourceKey(viewModel.isInBookShelf(it))) }
            }
            bookshelfBooks.forEach { add(it.coverResourceKey()) }
        }
    }
    SideEffect { coverRatioState.updateActiveResources(activeCoverResources) }

    // 输入帮助区两个列表的滚动状态: 滚动中失焦不收帮助区 (对照原版 isScrollingHelp)
    val shelfHelpGridState = rememberLazyGridState()
    val historyHelpScrollState = rememberScrollState()
    val focusManager = LocalFocusManager.current
    // 输入框当前是否持有焦点: 删标签时据此决定立即重搜还是等提交
    var fieldFocused by remember { mutableStateOf(false) }

    // 搜索框焦点变化 (对照原版 setOnQueryTextFocusChangeListener):
    // 搜索中, 或"失焦且结果非空且关键词非空且帮助列表未滚动"时收起输入帮助, 其余显示
    val onFieldFocusChange: (Boolean) -> Unit = { focused ->
        fieldFocused = focused
        val hasResult = resultBooks.isNotEmpty() || searchGroups.isNotEmpty()
        val hideHelp = isSearching || (
            !focused && hasResult && query.isNotBlank() &&
                !shelfHelpGridState.isScrollInProgress &&
                !historyHelpScrollState.isScrollInProgress
            )
        viewModel.showInputHelp(!hideHelp)
    }

    // 开始拖动帮助列表就收键盘并清焦点 (对照原版两个帮助列表 SCROLL_STATE_DRAGGING → clearFocus):
    // 手指要滑列表时输入法挡着没法滑
    LaunchedEffect(shelfHelpGridState, historyHelpScrollState) {
        snapshotFlow {
            shelfHelpGridState.isScrollInProgress || historyHelpScrollState.isScrollInProgress
        }.collect { scrolling -> if (scrolling) focusManager.clearFocus() }
    }

    val sourceOptionsMap by viewModel.sourceSearchOptionsFlow.collectAsState()
    val pluginFiltersVersion by viewModel.pluginFiltersVersion.collectAsState()
    // 本轮搜索源快照: 单源聚簇顶部筛选入口据此取源 (多源聚簇不展示筛选)
    val searchSources by viewModel.searchSources.collectAsState()

    // 搜索布局: 低 3 位=列数 (0/1 单列; 2..6 N 列网格), bit 4 (0x10)=视频标志,
    // bit 5 (0x20)=按源分类 (结果区按源分区块; 视频位在区块内生效)。列数位在按源分类下
    // 不参与渲染, 但仍随布局写回保存 —— 对话框据此记住上次聚簇列数, 切回聚簇不再丢成单列。
    val searchStyle = AppConfigProviders.get().searchLayout
    val isSourceGroupLayout = searchStyle and SEARCH_LAYOUT_SOURCE_GROUP != 0
    val styleCols = if (isSourceGroupLayout) 0 else BookSource.exploreStyleCols(searchStyle)
    val styleIsVideo = BookSource.exploreStyleIsVideo(searchStyle)
    val spanCount = if (styleCols <= 1) 1 else styleCols

    // 搜索结果为空时弹出"切换全部/关闭精准"对话框 (对齐原 searchFinishLiveData.observe)
    var pendingEmptyScope by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        viewModel.searchFinishEmpty.collect { isEmpty ->
            pendingEmptyScope = isEmpty && !viewModel.searchScope.isAll()
        }
    }
    if (pendingEmptyScope) {
        SearchEmptyAlertDialog(
            scopeDisplay = viewModel.searchScope.display,
            precision = precisionSearch,
            onSwitchAll = {
                pendingEmptyScope = false
                viewModel.onSearchEmptyConfirmSwitchAll()
            },
            onDisablePrecision = {
                pendingEmptyScope = false
                viewModel.onSearchEmptyConfirmDisablePrecision()
            },
            onDismiss = { pendingEmptyScope = false },
        )
    }

    Column(
        modifier
            .fillMaxSize()
    ) {
        AppTitleBar(
            title = "",
            onBack = navCallbacks::onBack,
            titleContent = {
                SearchField(
                    query = query,
                    onQueryChange = viewModel::onQueryChange,
                    // 提交先清焦点 (对照原版 onQueryTextSubmit 的 clearFocus), 焦点离开后按焦点规则收起帮助区
                    onQuerySubmit = {
                        focusManager.clearFocus()
                        viewModel.onQuerySubmit()
                    },
                    tags = selectedTags.map { it.display },
                    onRemoveTag = { index ->
                        selectedTags.getOrNull(index)?.let { tag ->
                            viewModel.removeTag(tag, fieldFocused)
                        }
                    },
                    onBackspaceTag = {
                        selectedTags.lastOrNull()?.let { tag ->
                            viewModel.removeTag(tag, fieldFocused)
                        }
                    },
                    focusEpoch = focusEpoch,
                    onFocusChange = onFieldFocusChange,
                    modifier = Modifier.weight(1f),
                )
            },
            actions = {
                SearchActions(
                    viewModel = viewModel,
                    navCallbacks = navCallbacks,
                    scopeVersion = scopeVersion,
                    precisionSearch = precisionSearch,
                )
            },
        )
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            Column(Modifier.fillMaxSize()) {
                // 输入帮助区与结果区互斥, 只由焦点规则驱动 (对照原版 visibleInputHelp)
                if (inputHelpVisible) {
                    CompositionLocalProvider(LocalCoverRatioLayout provides coverRatioState) {
                        InputHelp(
                            viewModel = viewModel,
                            navCallbacks = navCallbacks,
                            bookshelfBooks = bookshelfBooks,
                            historyKeys = historyKeys,
                            tagSuggestions = tagSuggestions,
                            onTagClick = { tag ->
                                viewModel.selectTag(tag)
                            },
                            spanCount = spanCount,
                            styleIsVideo = styleIsVideo,
                            styleCols = styleCols,
                            bookshelfVersion = bookshelfVersion,
                            shelfCoverSlot = resolvedShelfCoverSlot,
                            shelfGridState = shelfHelpGridState,
                            historyScrollState = historyHelpScrollState,
                            onHistoryClick = { word ->
                                focusManager.clearFocus()
                                viewModel.searchHistory(word)
                            },
                        )
                    }
                } else {
                    // 聚簇布局顶部选项行 (单源搜索): 按源分类布局下选项在各源区块内显示, 不重复
                    if (!isSourceGroupLayout) {
                        val topSource = searchSources.singleOrNull()
                        val topOptions = remember(sourceOptionsMap, topSource) {
                            topSource?.let { source ->
                                sourceOptionsMap[source.bookSourceUrl].orEmpty()
                            }.orEmpty()
                        }
                        if (topSource != null) {
                            ExploreOptionsRow(
                                options = topOptions,
                                ownerKey = topSource.bookSourceUrl to viewModel.searchKey,
                                onSelect = { name, value ->
                                    if (viewModel.selectSourceOption(
                                            topSource.bookSourceUrl, name, value
                                        )
                                    ) {
                                        viewModel.restartSourceSearch(topSource)
                                    }
                                },
                                onMultiSelect = { name, values ->
                                    if (viewModel.selectSourceOptions(
                                            topSource.bookSourceUrl, name, values
                                        )
                                    ) {
                                        viewModel.restartSourceSearch(topSource)
                                    }
                                },
                                onReset = { name ->
                                    if (viewModel.resetSourceOption(topSource.bookSourceUrl, name)) {
                                        viewModel.restartSourceSearch(topSource)
                                    }
                                },
                            )
                        }
                    }
                    // 插件源筛选入口: 仅聚簇布局且本轮只有一个源时在顶部; 多源聚簇不展示
                    // (按源分类布局下入口在各源区块内)。会话实例由本页 VM 持有, 随页面销毁即丢。
                    if (!isSourceGroupLayout) {
                        PluginSearchFilterRow(
                            source = searchSources.singleOrNull(),
                            sessionVersion = pluginFiltersVersion,
                            getSession = viewModel::getPluginFilterSession,
                            onFiltersChanged = { source -> viewModel.restartSourceSearch(source) },
                            onResetFilters = { source -> viewModel.resetSourceFilters(source) },
                            onEditingChanged = { url, editing ->
                                if (editing) viewModel.pauseSourcePagination(url)
                                else viewModel.resumeSourcePagination(url)
                            },
                        )
                    }
                    CompositionLocalProvider(LocalCoverRatioLayout provides coverRatioState) {
                        ResultArea(
                            viewModel = viewModel,
                            navCallbacks = navCallbacks,
                            books = resultBooks,
                            groups = searchGroups,
                            sourceOptions = sourceOptionsMap,
                            searchSources = searchSources,
                            getPluginFilterSession = viewModel::getPluginFilterSession,
                            isSourceGroupLayout = isSourceGroupLayout,
                            spanCount = spanCount,
                            styleIsVideo = styleIsVideo,
                            styleCols = styleCols,
                            bookshelfVersion = bookshelfVersion,
                            pluginFiltersVersion = pluginFiltersVersion,
                            coverSlot = resolvedCoverSlot,
                        )
                    }
                }
            }
            RefreshBar(isSearching, Modifier.align(Alignment.TopStart))
            StartStopFab(
                // 对照 searchFinally: 手动停止后按钮隐藏, 不显示"继续搜索"
                visible = isSearching ||
                    (!manualStopped && hasMore && viewModel.hasSearchCondition),
                showStop = isSearching,
                onClick = viewModel::onFabClick,
                // 对照原版 fbStartStop.applyNavigationBarMargin(true): 按钮在导航栏上方
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(rememberNavigationBarPaddingValues()),
            )
        }
    }
}

// ===== 搜索框 =====

@Composable
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onQuerySubmit: () -> Unit,
    tags: List<String>,
    onRemoveTag: (Int) -> Unit,
    onBackspaceTag: () -> Unit,
    focusEpoch: Int,
    onFocusChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(Unit) {
        onDispose {
            // 离开搜索框时清焦点收键盘
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }
    // receiptIntent 无 key 时请求焦点
    LaunchedEffect(focusEpoch) {
        if (focusEpoch > 0) ignoreError { focusRequester.requestFocus() }
    }
    AppSearchField(
        value = query,
        onValueChange = onQueryChange,
        hint = stringResource(Res.string.search_book_key),
        onSearch = onQuerySubmit,
        tags = tags,
        onRemoveTag = onRemoveTag,
        onBackspaceTag = onBackspaceTag,
        modifier = modifier,
        textFieldModifier = Modifier
            .focusRequester(focusRequester)
            .onFocusChanged { onFocusChange(it.isFocused) },
    )
}

// ===== 菜单 (对齐 book_search.xml + onMenuOpened 动态范围组) =====

@Composable
private fun SearchActions(
    viewModel: SearchViewModel,
    navCallbacks: SearchNavCallbacks,
    scopeVersion: Int,
    precisionSearch: Boolean,
) {
    OverflowMenu { dismiss ->
        // 触发重组读取最新 scope
        @Suppress("UNUSED_EXPRESSION") scopeVersion
        val scope = viewModel.searchScope
        val names = if (scope.isSource()) {
            scope.displayNames.take(1)
        } else {
            scope.displayNames
        }
        // 顺序: 书源管理置顶, 其后精准搜索, 搜索范围入口, 当前范围项与全部书源, 筛选规则, 日志收尾
        TextMenuItem(stringResource(Res.string.book_source_manage)) {
            dismiss(); navCallbacks.onManageBookSources()
        }
        CheckMenuItem(stringResource(Res.string.precision_search), precisionSearch) {
            dismiss(); viewModel.togglePrecisionSearch()
        }
        TextMenuItem(stringResource(Res.string.search_scope)) {
            dismiss(); navCallbacks.onAlertSearchScope()
        }
        names.forEach { name ->
            CheckMenuItem(name, checked = true) { dismiss(); viewModel.removeScopeName(name) }
        }
        CheckMenuItem(stringResource(Res.string.all_source), checked = names.isEmpty()) {
            dismiss(); viewModel.selectScopeAll()
        }
        TextMenuItem(stringResource(Res.string.source_filter_rule)) {
            dismiss(); navCallbacks.onShowSourceFilterRule()
        }
        TextMenuItem(stringResource(Res.string.log)) { dismiss(); navCallbacks.onShowAppLog() }
    }
}

@Composable
private fun TextMenuItem(text: String, onClick: () -> Unit) {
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
        // 固定间距而非 weight: weight 让整行参与测量, 菜单项多时每项都多算一遍
        Text(text, color = colors.primaryText)
        Spacer(Modifier.width(DesignTokens.spacingMd))
        AppMenuCheckbox(checked = checked)
    }
}

// ===== 输入帮助: 书架命中区与历史词互斥 =====

/** 标签建议量超过该值时改用懒加载列表; 仅决定布局方式, 不截断标签。 */
private const val TAG_LAZY_THRESHOLD = 32

/** 懒加载列表每块的标签数: 控制单次组合量, 同时保留 FlowRow 的自然宽度。 */
private const val TAG_LAZY_CHUNK = 16

@Composable
private fun TagSuggestionChip(tag: SearchTagItem, onClick: (SearchTagItem) -> Unit) {
    AppFilletTextButton(
        text = tag.display,
        onClick = { onClick(tag) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.InputHelp(
    viewModel: SearchViewModel,
    navCallbacks: SearchNavCallbacks,
    bookshelfBooks: List<io.legado.app.data.entities.Book>,
    historyKeys: List<SearchKeyword>,
    tagSuggestions: List<SearchTagItem>,
    onTagClick: (SearchTagItem) -> Unit,
    spanCount: Int,
    styleIsVideo: Boolean,
    styleCols: Int,
    bookshelfVersion: Int,
    shelfCoverSlot: @Composable (Book, Modifier, CoverSlotRatio, Int) -> Unit,
    shelfGridState: LazyGridState,
    historyScrollState: ScrollState,
    onHistoryClick: (String) -> Unit,
) {
    val colors = AppTheme.colors
    val navPad = rememberNavigationBarPaddingValues()
    // 3 参 → 4 参适配 (补 coverReloadTick, 本区恒 0); remember 保实例稳定, 条目才能跳过重组
    val tickedShelfCoverSlot: @Composable (Book, Modifier, CoverSlotRatio, Int) -> Unit =
        remember(shelfCoverSlot) {
            { book, modifier, coverRatio, tick ->
                shelfCoverSlot(
                    book,
                    modifier,
                    coverRatio,
                    tick
                )
            }
        }
    if (tagSuggestions.isNotEmpty()) {
        Text(
            text = stringResource(Res.string.search_tags),
            color = colors.primaryText,
            fontSize = 14.sp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(DesignTokens.spacingDefault),
        )
        if (tagSuggestions.size <= TAG_LAZY_THRESHOLD) {
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 160.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = DesignTokens.spacingDefault),
            ) {
                tagSuggestions.forEach { tag ->
                    TagSuggestionChip(tag, onTagClick)
                }
            }
        } else {
            // 大词表按固定条数分块交给 LazyColumn 虚拟化, 只组合可见块; 不截断任何标签。
            val chunkCount = (tagSuggestions.size + TAG_LAZY_CHUNK - 1) / TAG_LAZY_CHUNK
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .padding(horizontal = DesignTokens.spacingDefault),
            ) {
                items(count = chunkCount) { chunkIndex ->
                    val from = chunkIndex * TAG_LAZY_CHUNK
                    val to = minOf(from + TAG_LAZY_CHUNK, tagSuggestions.size)
                    FlowRow(Modifier.fillMaxWidth()) {
                        for (index in from until to) {
                            TagSuggestionChip(tagSuggestions[index], onTagClick)
                        }
                    }
                }
            }
        }
    }
    if (bookshelfBooks.isNotEmpty()) {
        Text(
            text = stringResource(Res.string.bookshelf),
            color = colors.primaryText,
            fontSize = 14.sp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(DesignTokens.spacingDefault),
        )
        // 宽屏按参考宽度自动加列: 行/卡片样式 item 在网格格内自适应 (对齐书架 LIST 档 /
        // 阅读记录页 / 发现页 rememberResponsiveColumns 行为), 不再分 LazyColumn 单列分支
        LazyVerticalGrid(
            columns = rememberResponsiveColumns(spanCount),
            state = shelfGridState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            items(bookshelfBooks, key = { it.bookUrl }) { book ->
                // 共享配对身份按条目下发 (被点的封面 = 出发端, token 由页面+区块+条目派生)
                val binding = rememberSharedCoverSourceBinding(book.bookUrl, "search-shelf")
                CompositionLocalProvider(LocalSharedCoverBinding provides binding) {
                    when {
                        // 视频网格卡 (cols>=1 且视频, 对照 ExploreShow 视频卡分支)
                        styleIsVideo && styleCols >= 1 -> ShelfVideoItem(
                            book = book,
                            coverReloadTick = bookshelfVersion,
                            onClick = {
                                navCallbacks.onBookClick(book, sharedToken = binding.pageToken)
                            },
                            onLongClick = {
                                navCallbacks.onBookClick(book, true, binding.pageToken)
                            },
                            coverSlot = tickedShelfCoverSlot,
                        )

                        // 单列行 (cols 0/1; 宽屏经 rememberResponsiveColumns(1) 自动加列, 行内布局不变)
                        spanCount == 1 -> ShelfListItem(
                            book = book,
                            isVideoStyle = styleCols == 0 && styleIsVideo,
                            coverReloadTick = bookshelfVersion,
                            refreshingUrls = emptySet(),
                            showLastUpdateTime = true,
                            showKindIntro = true,
                            onClick = {
                                navCallbacks.onBookClick(book, sharedToken = binding.pageToken)
                            },
                            onLongClick = {
                                navCallbacks.onBookClick(book, true, binding.pageToken)
                            },
                            // 对照原版 BookAdapter: kind/intro/更新时间恒显(不受书架配置门控),
                            // flHasNew.gone() 故不画未读徽标
                            forceShowKind = true,
                            forceShowIntro = true,
                            forceShowUpdateTime = true,
                            hideUnread = true,
                            coverSlot = tickedShelfCoverSlot,
                            lastUpdateTextSlot = {
                                ShelfLastUpdateText(
                                    book.durChapterTime,
                                    remember { mutableIntStateOf(0) },
                                )
                            },
                        )

                        // 多列网格卡 (cols>=2 非视频)
                        else -> ShelfGridItem(
                            book = book,
                            coverReloadTick = bookshelfVersion,
                            refreshingUrls = emptySet(),
                            onClick = {
                                navCallbacks.onBookClick(book, sharedToken = binding.pageToken)
                            },
                            onLongClick = {
                                navCallbacks.onBookClick(book, true, binding.pageToken)
                            },
                            coverSlot = tickedShelfCoverSlot,
                        )
                    }
                }
            }
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(Res.string.searchHistory),
                color = colors.primaryText,
                fontSize = 14.sp,
                modifier = Modifier
                    .weight(1f)
                    .padding(DesignTokens.spacingDefault),
            )
            if (historyKeys.isNotEmpty()) {
                Text(
                    text = stringResource(Res.string.clear),
                    color = colors.primaryText,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clickable { navCallbacks.onClearHistory() }
                        .padding(DesignTokens.spacingDefault),
                )
            }
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(historyScrollState)
                .padding(horizontal = DesignTokens.spacingDefault)
                .padding(navPad),
        ) {
            FlowRow(Modifier.fillMaxWidth()) {
                historyKeys.forEach { keyword ->
                    AppFilletTextButton(
                        text = keyword.word,
                        onLongClick = { viewModel.deleteHistory(keyword) },
                        onClick = { onHistoryClick(keyword.word) },
                    )
                }
            }
        }
    }
}

// ===== 结果列表 =====

@Composable
private fun ColumnScope.ResultArea(
    viewModel: SearchViewModel,
    navCallbacks: SearchNavCallbacks,
    books: List<SearchBook>,
    groups: List<SourceSearchGroup>,
    sourceOptions: Map<String, List<ExploreOptionUiState>>,
    searchSources: List<BookSource>,
    getPluginFilterSession: (String) -> PluginFilterSession?,
    isSourceGroupLayout: Boolean,
    spanCount: Int,
    styleIsVideo: Boolean,
    styleCols: Int,
    bookshelfVersion: Int,
    pluginFiltersVersion: Int,
    coverSlot: @Composable (SearchBook, Modifier, CoverSlotRatio) -> Unit,
) {
    @Suppress("UNUSED_EXPRESSION") bookshelfVersion // 书架增删时重组刷新绿点
    if (isSourceGroupLayout) {
        SourceGroupResultArea(
            viewModel,
            navCallbacks,
            groups,
            sourceOptions,
            searchSources,
            getPluginFilterSession,
            styleIsVideo,
            pluginFiltersVersion,
            bookshelfVersion,
            coverSlot,
        )
        return
    }
    // 统一响应式网格: 列数 0/1 走行样式 item, 宽屏经 rememberResponsiveColumns(1) 自动加列
    // (对齐书架 LIST 档 / 阅读记录页 / 发现页), 不再分 LazyColumn 单列分支
    val isVideoStaggered = styleIsVideo && styleCols >= 2
    val state = rememberLazyGridState()
    val staggeredState = rememberLazyStaggeredGridState()
    // 新批次插到头部时回顶 (对齐原 AdapterDataObserver 的 positionStart==0);
    // 仅列表停在顶部时才回顶, 滚动中不打断 (对照书架 ShelfBooksContent 的 firstKey 守卫)
    val firstKey = books.firstOrNull()?.let { "${it.name}|${it.author}" }
    LaunchedEffect(firstKey) {
        if (firstKey != null) {
            if (isVideoStaggered) {
                if (staggeredState.firstVisibleItemIndex <= 1) staggeredState.scrollToItem(0)
            } else {
                if (state.firstVisibleItemIndex <= 1) state.scrollToItem(0)
            }
        }
    }
    // 触底续搜 (对齐原 canScrollVertically(1)==false -> scrollToBottom)
    LaunchedEffect(state, staggeredState, isVideoStaggered) {
        if (isVideoStaggered) {
            snapshotFlow { staggeredState.layoutInfo.totalItemsCount to staggeredState.canScrollForward }
                .distinctUntilChanged()
                .collect { (count, forward) ->
                    if (count > 0 && !forward) viewModel.scrollToBottom()
                }
        } else {
            snapshotFlow { state.layoutInfo.totalItemsCount to state.canScrollForward }
                .distinctUntilChanged()
                .collect { (count, forward) ->
                    if (count > 0 && !forward) viewModel.scrollToBottom()
                }
        }
    }
    if (isVideoStaggered) {
        FastScrollLazyVerticalStaggeredGrid(
            columns = rememberResponsiveStaggeredGridColumns(spanCount),
            state = staggeredState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            items(
                books,
                key = { it.origin to it.bookUrl },
                contentType = { "searchBook" }) { book ->
                val binding = rememberSharedCoverSourceBinding(book.bookUrl, "search-result")
                CompositionLocalProvider(LocalSharedCoverBinding provides binding) {
                    val displayBook = remember(book) { book.toBook() }
                    val cover: @Composable (Book, Modifier, CoverSlotRatio, Int) -> Unit =
                        { _, modifier, coverRatio, _ ->
                            coverSlot(book, modifier, coverRatio)
                        }
                    ShelfVideoItem(
                        book = displayBook,
                        coverReloadTick = 0,
                        onClick = {
                            navCallbacks.onBookClick(book, sharedToken = binding.pageToken)
                        },
                        onLongClick = {
                            navCallbacks.onBookClick(book, true, binding.pageToken)
                        },
                        inBookshelf = viewModel.isInBookShelf(book),
                        coverSlot = cover,
                    )
                }
            }
        }
    } else {
        FastScrollLazyVerticalGrid(
            columns = rememberResponsiveColumns(spanCount),
            state = state,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            items(
                books,
                key = { it.origin to it.bookUrl },
                contentType = { "searchBook" }) { book ->
                // 共享配对身份按条目下发 (被点的封面 = 出发端, token 由页面+区块+条目派生)
                val binding = rememberSharedCoverSourceBinding(book.bookUrl, "search-result")
                CompositionLocalProvider(LocalSharedCoverBinding provides binding) {
                    when {
                        // 视频网格卡 (cols>=1 且视频, 对照 ExploreShow 视频卡分支)
                        styleIsVideo && styleCols >= 1 -> {
                            val displayBook = remember(book) { book.toBook() }
                            val cover: @Composable (Book, Modifier, CoverSlotRatio, Int) -> Unit =
                                { _, modifier, coverRatio, _ ->
                                    coverSlot(book, modifier, coverRatio)
                                }
                            ShelfVideoItem(
                                book = displayBook,
                                coverReloadTick = 0,
                                onClick = {
                                    navCallbacks.onBookClick(book, sharedToken = binding.pageToken)
                                },
                                onLongClick = {
                                    navCallbacks.onBookClick(book, true, binding.pageToken)
                                },
                                // 书架命中标记 (对照原 VideoExploreShowAdapter 的 isInBookshelf)
                                inBookshelf = viewModel.isInBookShelf(book),
                                coverSlot = cover,
                            )
                        }

                        // 单列行 (cols 0/1; 宽屏经 rememberResponsiveColumns(1) 自动加列, 行内布局不变)
                        spanCount == 1 -> {
                            val isVideoStyle = styleCols == 0 && styleIsVideo
                            ShelfExploreListItem(
                                book = book,
                                isVideoStyle = isVideoStyle,
                                inBookshelf = viewModel.isInBookShelf(book),
                                showShelfDot = true,
                                originCount = book.origins.size,
                                intro = book.intro,
                                onClick = {
                                    navCallbacks.onBookClick(book, sharedToken = binding.pageToken)
                                },
                                onLongClick = {
                                    navCallbacks.onBookClick(book, true, binding.pageToken)
                                },
                                coverSlot = { modifier ->
                                    // 列表条目恒固定比例 (对照原版 bindListCard isVideoStyle ? VIDEO : NOVEL)
                                    coverSlot(book, modifier, if (isVideoStyle) CoverSlotRatio.VIDEO else CoverSlotRatio.NOVEL)
                                },
                            )
                        }

                        // 多列网格卡 (cols>=2 非视频)
                        else -> {
                            val displayBook = remember(book) { book.toBook() }
                            val cover: @Composable (Book, Modifier, CoverSlotRatio, Int) -> Unit =
                                { _, modifier, coverRatio, _ ->
                                    coverSlot(book, modifier, coverRatio)
                                }
                            ShelfGridItem(
                                book = displayBook,
                                coverReloadTick = 0,
                                refreshingUrls = emptySet(),
                                onClick = {
                                    navCallbacks.onBookClick(book, sharedToken = binding.pageToken)
                                },
                                onLongClick = {
                                    navCallbacks.onBookClick(book, true, binding.pageToken)
                                },
                                // 书架命中标记 (对照原 GridExploreShowAdapter 的 isInBookshelf)
                                inBookshelf = viewModel.isInBookShelf(book),
                                coverSlot = cover,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ===== 结果区 (按源分类布局) =====

/** 按源分类区块的渲染数据: 有结果用结果组, 无结果但可配置的源也要保留控制入口。 */
private data class SourceSectionState(
    val source: BookSource,
    val books: List<SearchBook>,
)

@Composable
private fun ColumnScope.SourceGroupResultArea(
    viewModel: SearchViewModel,
    navCallbacks: SearchNavCallbacks,
    groups: List<SourceSearchGroup>,
    sourceOptions: Map<String, List<ExploreOptionUiState>>,
    searchSources: List<BookSource>,
    getPluginFilterSession: (String) -> PluginFilterSession?,
    styleIsVideo: Boolean,
    pluginFiltersVersion: Int,
    bookshelfVersion: Int,
    coverSlot: @Composable (SearchBook, Modifier, CoverSlotRatio) -> Unit,
) {
    @Suppress("UNUSED_EXPRESSION") bookshelfVersion // 书架增删时重组刷新书架标记
    val state = rememberLazyListState()
    // 触底续搜 (同聚簇分支: 对齐原 canScrollVertically(1)==false -> scrollToBottom)
    LaunchedEffect(state) {
        snapshotFlow { state.layoutInfo.totalItemsCount to state.canScrollForward }
            .distinctUntilChanged()
            .collect { (count, forward) ->
                if (count > 0 && !forward) viewModel.scrollToBottom()
            }
    }
    val sections = remember(groups, searchSources, sourceOptions, pluginFiltersVersion) {
        val grouped = groups.map { SourceSectionState(it.source, it.books) }
        val withGroup = groups.mapTo(HashSet()) { it.source.bookSourceUrl }
        // 零结果源只在仍有可配置入口时保留区块; 无可配置能力的普通零结果源不铺空占位
        val configurable = searchSources.filter { source ->
            source.bookSourceUrl !in withGroup && (
                sourceOptions[source.bookSourceUrl]?.isNotEmpty() == true ||
                    getPluginFilterSession(source.bookSourceUrl)?.isEmpty == false
                )
        }
        grouped + configurable.map { SourceSectionState(it, emptyList()) }
    }
    LazyColumn(
        state = state,
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
    ) {
        items(sections, key = { it.source.bookSourceUrl }) { section ->
            SourceSection(
                viewModel,
                navCallbacks,
                section,
                sourceOptions[section.source.bookSourceUrl].orEmpty(),
                styleIsVideo,
                pluginFiltersVersion,
                coverSlot,
            )
        }
    }
}

@Composable
private fun SourceSection(
    viewModel: SearchViewModel,
    navCallbacks: SearchNavCallbacks,
    section: SourceSectionState,
    options: List<ExploreOptionUiState>,
    styleIsVideo: Boolean,
    pluginFiltersVersion: Int,
    coverSlot: @Composable (SearchBook, Modifier, CoverSlotRatio) -> Unit,
) {
    val source = section.source
    // 区块留白对照主页展示项 (SectionHolder.root: top default=8 / bottom xs=4)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = DesignTokens.spacingDefault, bottom = DesignTokens.spacingXs),
    ) {
        SectionTitleRow(source.bookSourceName) {
            // 标签与关键词同取当前轮次快照: 即所点区块的搜索条件
            navCallbacks.onSourceSectionClick(
                source, viewModel.searchKey, viewModel.searchTagValues, viewModel.searchTagNames
            )
        }
        // 插件源筛选入口 (仅插件源声明了筛选器时一行): 紧跟源标题, 在参数选项行之上
        PluginSearchFilterRow(
            source = source,
            sessionVersion = pluginFiltersVersion,
            getSession = viewModel::getPluginFilterSession,
            onFiltersChanged = { viewModel.restartSourceSearch(it) },
            onResetFilters = { viewModel.resetSourceFilters(it) },
            onEditingChanged = { url, editing ->
                if (editing) viewModel.pauseSourcePagination(url)
                else viewModel.resumeSourcePagination(url)
            },
        )
        // 该源搜索 url 声明的可配置项 chip 行 (无声明为零行): 点选只重搜该源
        ExploreOptionsRow(
            options = options,
            ownerKey = source.bookSourceUrl to viewModel.searchKey,
            onSelect = { name, value ->
                if (viewModel.selectSourceOption(source.bookSourceUrl, name, value)) {
                    viewModel.restartSourceSearch(source)
                }
            },
            onMultiSelect = { name, values ->
                if (viewModel.selectSourceOptions(source.bookSourceUrl, name, values)) {
                    viewModel.restartSourceSearch(source)
                }
            },
            onReset = { name ->
                if (viewModel.resetSourceOption(source.bookSourceUrl, name)) {
                    viewModel.restartSourceSearch(source)
                }
            },
        )
        // 横向行: 视频位跟搜索布局 (同 home 区块视频封面卡); 封面渲染走与聚簇模式
        // 同款 coverSlot (书架命中分流缓存区); 书架标记按搜索结果语义显示 (同聚簇模式)
        SectionCoverRow(
            books = section.books,
            onBookClick = { book, token -> navCallbacks.onBookClick(book, sharedToken = token) },
            onBookLongClick = { book, token -> navCallbacks.onBookClick(book, true, token) },
            isVideoStyle = styleIsVideo,
            blockId = "search-source-${source.bookSourceUrl}",
            coverSlot = coverSlot,
            inBookshelf = viewModel::isInBookShelf,
        )
    }
}

// ===== 进度条与启停按钮 =====

@Composable
private fun RefreshBar(visible: Boolean, modifier: Modifier) {
    if (!visible) return
    val colors = AppTheme.colors
    if (LocalEInk.current) {
        Box(
            modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(colors.accent),
        )
    } else {
        LinearProgressIndicator(
            color = colors.accent,
            backgroundColor = Color.Transparent,
            modifier = modifier
                .fillMaxWidth()
                .height(2.dp),
        )
    }
}

@Composable
private fun StartStopFab(
    visible: Boolean,
    showStop: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    if (!visible) return
    val colors = AppTheme.colors
    val tint = if (ColorUtils.isColorLight(colors.accent.toArgb())) Color.Black else Color.White
    // 尺寸/背景/按压指示复用阅读菜单的 mini FAB (40dp 圆); 按钮在原版未设 focusable,
    // 故不参与方向键焦点搜索
    ReadMenuFab(
        iconKey = if (showStop) "ic_stop_black_24dp" else "ic_play_24dp",
        contentDescription = stringResource(Res.string.stop),
        bg = colors.accent,
        tint = tint,
        modifier = modifier,
        focusable = false,
        onClick = onClick,
    )
}

// ===== 搜索结果为空对话框 (对齐原 observeLiveBus searchFinishLiveData) =====

@Composable
private fun SearchEmptyAlertDialog(
    scopeDisplay: String,
    precision: Boolean,
    onSwitchAll: () -> Unit,
    onDisablePrecision: () -> Unit,
    onDismiss: () -> Unit,
) {
    val message = if (precision) {
        stringResource(Res.string.search_result_empty_close_precision, scopeDisplay)
    } else {
        stringResource(Res.string.search_result_empty_switch_all, scopeDisplay)
    }
    io.legado.app.ui.compose.component.AppAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.search_result_empty),
        message = message,
        okButton = io.legado.app.ui.compose.component.AlertButton(
            text = stringResource(Res.string.ok),
            onClick = if (precision) onDisablePrecision else onSwitchAll,
        ),
        cancelButton = io.legado.app.ui.compose.component.AlertButton(
            text = stringResource(Res.string.cancel),
            onClick = null,
        ),
    )
}
