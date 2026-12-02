package io.legado.app.ui.book.source

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.image.BookImageLoaders
import io.legado.app.model.Debug
import io.legado.app.ui.compose.component.AppCheckbox
import io.legado.app.ui.compose.component.AppDropdownMenu
import io.legado.app.ui.compose.component.AppMenuCheckbox
import io.legado.app.ui.compose.component.AppSearchField
import io.legado.app.ui.compose.component.AppSwitch
import io.legado.app.ui.compose.component.AppTitleBar
import io.legado.app.ui.compose.component.OverflowMenu
import io.legado.app.ui.compose.component.RuleManageScaffold
import io.legado.app.ui.compose.component.SelectAction
import io.legado.app.ui.compose.component.SelectActionBar
import io.legado.app.ui.compose.component.dragSelectable
import io.legado.app.ui.compose.component.manageGridIndexMap
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.utils.toStringArray
import kotlinx.coroutines.flow.first
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add_book_source
import legado.ui.generated.resources.book_source
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.debug
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.disable_explore
import legado.ui.generated.resources.disabled
import legado.ui.generated.resources.disabled_explore
import legado.ui.generated.resources.edit
import legado.ui.generated.resources.empty
import legado.ui.generated.resources.enable_explore
import legado.ui.generated.resources.enabled
import legado.ui.generated.resources.enabled_explore
import legado.ui.generated.resources.group_manage
import legado.ui.generated.resources.group_sources_by_domain
import legado.ui.generated.resources.help
import legado.ui.generated.resources.ic_edit
import legado.ui.generated.resources.ic_groups
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.ic_sort
import legado.ui.generated.resources.import_local
import legado.ui.generated.resources.import_on_line
import legado.ui.generated.resources.is_enabled
import legado.ui.generated.resources.login
import legado.ui.generated.resources.menu_action_group
import legado.ui.generated.resources.more_menu
import legado.ui.generated.resources.need_login
import legado.ui.generated.resources.no_group
import legado.ui.generated.resources.search
import legado.ui.generated.resources.search_book_source
import legado.ui.generated.resources.show_source_icon
import legado.ui.generated.resources.sort
import legado.ui.generated.resources.sort_auto
import legado.ui.generated.resources.sort_by_lastUpdateTime
import legado.ui.generated.resources.sort_by_name
import legado.ui.generated.resources.sort_by_respondTime
import legado.ui.generated.resources.sort_by_url
import legado.ui.generated.resources.sort_desc
import legado.ui.generated.resources.sort_manual
import legado.ui.generated.resources.to_bottom
import legado.ui.generated.resources.to_top
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import sh.calvin.reorderable.ReorderableCollectionItemScope

/**
 * 书源列表 Screen (KMP 版, 替代 app 端 `io.legado.app.ui.book.source.manage.BookSourceScreen`)。
 *
 * 下沉改动:
 * - 去掉对 `BookSourceActivity` 的直接依赖, 改为通过 [BookSourceListState] + [BookSourceListCallbacks]
 *   传入状态与回调, 解耦 Composable 与 Android Activity
 * - 字符串资源 `stringResource(R.string.xxx)` → `stringResource(Res.string.xxx)` (key-based, 跨平台)
 * - 图标资源 `painterResource(R.drawable.xxx)` → `rememberPainter("xxx")` (key-based, 跨平台)
 * - 复用 shared/commonMain 已下沉的 16 个通用组件 (RuleManageScaffold / AppTitleBar /
 *   SelectActionBar / AppDropdownMenu / AppCheckbox / AppSwitch / AppMenuCheckbox /
 *   AppSearchField / OverflowMenu)
 *
 * UI 结构 (与 app 端一致):
 * - 顶部: AppTitleBar (返回 + 标题/搜索框 + 排序/分组/溢出菜单)
 * - 中部: RuleManageScaffold 的网格 (拖拽排序 + 按域名分组整行标题 + 单项 checkbox/switch/编辑/更多)
 * - 底部: SelectActionBar (全选/反选/删除/溢出批量操作) + 校验进度卡
 *
 * @param state      列表状态 (数据/选中/查询/排序/校验进度)
 * @param callbacks  事件回调 (查询/排序/选中/单项操作/批量操作/导航)
 * @param listState  外部传入的网格状态, 供 dragSelectable 边缘拖选复用
 * @param listModifier 施加于网格的 modifier (如 dragSelectable)
 */
/** 校验终态文案判定 (对照原版 BookSourceAdapter.finalMessageRegex, 提到文件级避免逐行逐帧新建)。 */
private val finalMessageRegex = Regex("成功|失败")

@Composable
fun BookSourceListScreen(
    state: BookSourceListState,
    callbacks: BookSourceListCallbacks,
    modifier: Modifier = Modifier,
    listState: LazyGridState = rememberLazyGridState(),
    listModifier: Modifier = Modifier,
) {
    val checkState by Debug.checkState.collectAsState()
    // 按域名分组时各 host 组首项 url 集合 (分组标题项由骨架插到这些项之前), 避免 item 内 O(n) 回查
    val headerUrls = remember(state.sources, state.groupSourcesByDomain) {
        if (!state.groupSourcesByDomain) emptySet()
        else buildSet {
            var lastHost: String? = null
            state.sources.forEach { part ->
                val host = callbacks.getSourceHost(part.bookSourceUrl)
                if (host != lastHost) {
                    add(part.bookSourceUrl)
                    lastHost = host
                }
            }
        }
    }
    // 行首图标的加载闸门: 滚动中不发起请求, 滑停后放行。
    // 读取走快照观察 (不在组合期读), 滚动起停不给每一行添重组
    val isScrollIdle = remember(listState) { { !listState.isScrollInProgress } }
    // 手动排序且未按域名分组时才允许拖拽 (对照原 itemTouchCallback.isCanDrag)
    val canDrag = state.sort == BookSourceSort.Default && !state.groupSourcesByDomain
    // 按域名分组: 分组标题占满整行 (对齐阅读记录页按日分组的分节形态), 不再画在条目内部;
    // remember 稳定引用: 否则每次重组重建条目表
    val headerOf = remember(state.groupSourcesByDomain, headerUrls, callbacks) {
        { part: BookSourcePart ->
            if (state.groupSourcesByDomain && headerUrls.contains(part.bookSourceUrl)) {
                callbacks.getSourceHost(part.bookSourceUrl)
            } else {
                ""
            }
        }
    }
    // 网格下标 → 数据下标 (分组标题占一个网格下标): 边缘拖选与列表项按数据下标回传
    val gridIndexMap = remember(state.sources, headerOf) {
        manageGridIndexMap(state.sources, headerOf)
    }
    // 数据下标 → 选中态查询 (item 内部回调也用数据下标, 不走网格下标)
    val isSelectedAt: (Int) -> Boolean = { index ->
        state.sources.getOrNull(index)?.let { state.selected.contains(it.bookSourceUrl) } ?: false
    }
    val onSelectedAt: (Int, Boolean) -> Unit = { index, sel ->
        state.sources.getOrNull(index)?.let { callbacks.onToggle(it, sel) }
    }
    RuleManageScaffold(
        items = state.sources,
        itemKey = { it.bookSourceUrl },
        onMove = { from, to -> callbacks.onMove(from, to) },
        modifier = modifier,
        listState = listState,
        listModifier = listModifier.then(
            // 网格下标 → 数据下标: 分组标题占一个网格下标, 直接拿网格下标会错位一行
            Modifier.dragSelectable(
                listState = listState,
                autoScrollScope = rememberCoroutineScope(),
                isSelected = { index ->
                    isSelectedAt(gridIndexMap.getOrNull(index) ?: index)
                },
                onSelectedChanged = { index, sel ->
                    val dataIndex = gridIndexMap.getOrNull(index) ?: index
                    if (dataIndex >= 0) onSelectedAt(dataIndex, sel)
                },
            )
        ),
        emptyText = stringResource(Res.string.empty),
        headerOf = headerOf,
        titleBar = {
            AppTitleBar(
                title = stringResource(Res.string.book_source),
                onBack = callbacks.onBack,
                titleContent = {
                    AppSearchField(
                        value = state.searchKey,
                        onValueChange = callbacks.onQueryChange,
                        hint = stringResource(Res.string.search_book_source),
                    )
                },
                actions = { BookSourceActions(state, callbacks) },
            )
        },
        actionBar = {
            Column {
                if (state.checkSourceVisible) {
                    CheckSourceProgress(
                        msg = state.checkSourceMsg.orEmpty(),
                        onCancel = callbacks.onCancelCheckSource,
                    )
                }
                SelectActionBar(
                    selectCount = state.selected.size,
                    allCount = state.sources.size,
                    onSelectAll = callbacks.onSelectAll,
                    onRevertSelection = callbacks.onRevertSelection,
                    mainActionText = stringResource(Res.string.delete),
                    onMainAction = callbacks.onDelSelection,
                    actions = callbacks.onSelectActions(),
                )
            }
        },
    ) { item ->
        BookSourceItem(
            sort = state.sort,
            callbacks = callbacks,
            item = item,
            checked = state.selected.contains(item.bookSourceUrl),
            iconUrl = item.bookSourceIcon.takeIf { state.showSourceIcon },
            showIcon = state.showSourceIcon,
            isScrollIdle = isScrollIdle,
            canDrag = canDrag,
            debugMsg = checkState.messages[item.bookSourceUrl].orEmpty(),
            isChecking = checkState.isChecking,
        )
    }
}

/**
 * 行首书源图标开关的默认档 (开关从未设过时的取值)。
 *
 * 声明与 [BookSourceListState.showSourceIcon] 同处: 状态默认值与持久化默认值只能有一份,
 * 否则「首次进入」与「清掉该偏好后进入」会分叉。
 */
const val ShowSourceIconDefault: Boolean = true

/**
 * 列表状态 (immutable)。host 端持有 mutableStateOf<BookSourceListState>, 修改时 copy出新实例。
 */
data class BookSourceListState(
    val sources: List<BookSourcePart> = emptyList(),
    val selected: Set<String> = emptySet(),
    val searchKey: String = "",
    val groups: List<String> = emptyList(),
    val sort: BookSourceSort = BookSourceSort.Default,
    val sortAscending: Boolean = true,
    val groupSourcesByDomain: Boolean = false,
    /** 行首图标位是否显示; 关闭时整格不渲染 (列表回到无图标的紧凑形态), 也不发起图片加载。 */
    val showSourceIcon: Boolean = ShowSourceIconDefault,
    val checkSourceMsg: String? = null,
    val checkSourceVisible: Boolean = false,
)

/**
 * 事件回调集合。host 端用 `remember { BookSourceListCallbacks(...) }` 持有稳定实例,
 * 避免 lambda 重组; 不用的回调用默认空实现。
 */
data class BookSourceListCallbacks(
    val onBack: () -> Unit = {},
    val onQueryChange: (String) -> Unit = {},
    val onSortChange: (BookSourceSort) -> Unit = {},
    val onToggleSortDesc: () -> Unit = {},
    val onToggleGroupByDomain: () -> Unit = {},
    val onToggleShowSourceIcon: () -> Unit = {},
    val onToggle: (BookSourcePart, Boolean) -> Unit = { _, _ -> },
    val onSelectAll: (Boolean) -> Unit = {},
    val onRevertSelection: () -> Unit = {},
    val onMove: (Int, Int) -> Unit = { _, _ -> },
    val onPersistOrder: () -> Unit = {},
    val onEdit: (BookSourcePart) -> Unit = {},
    val onEnable: (Boolean, BookSourcePart) -> Unit = { _, _ -> },
    val onEnableExplore: (Boolean, BookSourcePart) -> Unit = { _, _ -> },
    val onToTop: (BookSourcePart) -> Unit = {},
    val onToBottom: (BookSourcePart) -> Unit = {},
    val onSearchBook: (BookSourcePart) -> Unit = {},
    val onDebug: (BookSourcePart) -> Unit = {},
    val onLogin: (BookSourcePart) -> Unit = {},
    val onDel: (BookSourcePart) -> Unit = {},
    val onDelSelection: () -> Unit = {},
    val onCancelCheckSource: () -> Unit = {},
    val onAddBookSource: () -> Unit = {},
    val onImportLocal: () -> Unit = {},
    val onImportOnline: () -> Unit = {},
    val onGroupManage: () -> Unit = {},
    val onHelp: () -> Unit = {},
    val onSelectActions: () -> List<SelectAction> = { emptyList() },
    val getSourceHost: (String) -> String = { "#" },
)

// ---- 私有 Composable (对照 app 端 BookSourceScreen.kt 同名函数) ----

@Composable
private fun BookSourceActions(state: BookSourceListState, callbacks: BookSourceListCallbacks) {
    val colors = AppTheme.colors
    var showSort by remember { mutableStateOf(false) }
    var showGroup by remember { mutableStateOf(false) }
    // 预取字面串, 供菜单项点击回调 (lambda) 中使用 (rememberString 是 @Composable, 不能在 lambda 里调)
    val strSortDesc = stringResource(Res.string.sort_desc)
    val strSortManual = stringResource(Res.string.sort_manual)
    val strSortAuto = stringResource(Res.string.sort_auto)
    val strSortByName = stringResource(Res.string.sort_by_name)
    val strSortByUrl = stringResource(Res.string.sort_by_url)
    val strSortByLastUpdate = stringResource(Res.string.sort_by_lastUpdateTime)
    val strSortByRespond = stringResource(Res.string.sort_by_respondTime)
    val strIsEnabled = stringResource(Res.string.is_enabled)
    val strEnabled = stringResource(Res.string.enabled)
    val strDisabled = stringResource(Res.string.disabled)
    val strNeedLogin = stringResource(Res.string.need_login)
    val strNoGroup = stringResource(Res.string.no_group)
    val strEnabledExplore = stringResource(Res.string.enabled_explore)
    val strDisabledExplore = stringResource(Res.string.disabled_explore)
    val strGroupManage = stringResource(Res.string.group_manage)
    val strAddBookSource = stringResource(Res.string.add_book_source)
    val strImportLocal = stringResource(Res.string.import_local)
    val strImportOnline = stringResource(Res.string.import_on_line)
    val strGroupSourcesByDomain = stringResource(Res.string.group_sources_by_domain)
    val strShowSourceIcon = stringResource(Res.string.show_source_icon)
    val strHelp = stringResource(Res.string.help)

    // 排序菜单 (降序开关 + 单选各排序方式 + 按域名分组开关)
    Box {
        IconButton(onClick = { showSort = true }) {
            Icon(
                painter = painterResource(Res.drawable.ic_sort),
                contentDescription = stringResource(Res.string.sort),
                tint = colors.primaryText,
            )
        }
        AppDropdownMenu(expanded = showSort, onDismissRequest = { showSort = false }) {
            CheckDropdownItem(
                text = strSortDesc,
                checked = !state.sortAscending,
            ) { callbacks.onToggleSortDesc() }
            SortItem(strSortManual, BookSourceSort.Default, state.sort) { callbacks.onSortChange(it); showSort = false }
            SortItem(strSortAuto, BookSourceSort.Weight, state.sort) { callbacks.onSortChange(it); showSort = false }
            SortItem(strSortByName, BookSourceSort.Name, state.sort) { callbacks.onSortChange(it); showSort = false }
            SortItem(strSortByUrl, BookSourceSort.Url, state.sort) { callbacks.onSortChange(it); showSort = false }
            SortItem(strSortByLastUpdate, BookSourceSort.Update, state.sort) { callbacks.onSortChange(it); showSort = false }
            SortItem(strSortByRespond, BookSourceSort.Respond, state.sort) { callbacks.onSortChange(it); showSort = false }
            SortItem(strIsEnabled, BookSourceSort.Enable, state.sort) { callbacks.onSortChange(it); showSort = false }
        }
    }
    // 分组筛选菜单
    Box {
        IconButton(onClick = { showGroup = true }) {
            Icon(
                painter = painterResource(Res.drawable.ic_groups),
                contentDescription = stringResource(Res.string.menu_action_group),
                tint = colors.primaryText,
            )
        }
        AppDropdownMenu(expanded = showGroup, onDismissRequest = { showGroup = false }) {
            MenuItem(strGroupManage) { showGroup = false; callbacks.onGroupManage() }
            MenuItem(strEnabled) { showGroup = false; callbacks.onQueryChange(strEnabled) }
            MenuItem(strDisabled) { showGroup = false; callbacks.onQueryChange(strDisabled) }
            MenuItem(strNeedLogin) { showGroup = false; callbacks.onQueryChange(strNeedLogin) }
            MenuItem(strNoGroup) { showGroup = false; callbacks.onQueryChange(strNoGroup) }
            MenuItem(strEnabledExplore) { showGroup = false; callbacks.onQueryChange(strEnabledExplore) }
            MenuItem(strDisabledExplore) { showGroup = false; callbacks.onQueryChange(strDisabledExplore) }
            state.groups.forEach { group ->
                MenuItem(group) { showGroup = false; callbacks.onQueryChange("group:$group") }
            }
        }
    }
    OverflowMenu { dismiss ->
        MenuItem(strAddBookSource) { dismiss(); callbacks.onAddBookSource() }
        MenuItem(strImportLocal) { dismiss(); callbacks.onImportLocal() }
        MenuItem(strImportOnline) { dismiss(); callbacks.onImportOnline() }
        CheckDropdownItem(
            text = strGroupSourcesByDomain,
            checked = state.groupSourcesByDomain,
        ) { dismiss(); callbacks.onToggleGroupByDomain() }
        CheckDropdownItem(
            text = strShowSourceIcon,
            checked = state.showSourceIcon,
        ) { dismiss(); callbacks.onToggleShowSourceIcon() }
        MenuItem(strHelp) { dismiss(); callbacks.onHelp() }
    }
}

@Composable
private fun SortItem(
    text: String,
    value: BookSourceSort,
    current: BookSourceSort,
    onClick: (BookSourceSort) -> Unit,
) {
    val colors = AppTheme.colors
    DropdownMenuItem(onClick = { onClick(value) }) {
        Text(text, color = colors.primaryText)
        Spacer(Modifier.width(DesignTokens.spacingMd))
        AppMenuCheckbox(checked = current == value)
    }
}

@Composable
private fun CheckDropdownItem(text: String, checked: Boolean, onClick: () -> Unit) {
    val colors = AppTheme.colors
    DropdownMenuItem(onClick = onClick) {
        Text(text, color = colors.primaryText)
        Spacer(Modifier.width(DesignTokens.spacingMd))
        AppMenuCheckbox(checked = checked)
    }
}

@Composable
private fun MenuItem(text: String, onClick: () -> Unit) {
    DropdownMenuItem(onClick = onClick) {
        Text(text, color = AppTheme.colors.primaryText)
    }
}

@Composable
private fun ReorderableCollectionItemScope.BookSourceItem(
    // 只收本行真正用到的稳定字段, 不收整个 state / checkState:
    // BookSourceListState 持有 List/Set (Compose 视为不稳定) 会让本行永不 skip;
    // checkState 每次 publishCheckState 换新身份, 收整个对象等于校验期每条 Debug.log
    // 都让全部可见行重组 (原版是 300ms 节流 + 只刷选中区间)
    sort: BookSourceSort,
    callbacks: BookSourceListCallbacks,
    item: BookSourcePart,
    checked: Boolean,
    /** 行首图标地址 (开关关闭时传 null)。 */
    iconUrl: String?,
    /** 行首图标位是否占位; 关闭时整格不渲染, 列表回到无图标的紧凑形态。 */
    showIcon: Boolean,
    isScrollIdle: () -> Boolean,
    canDrag: Boolean,
    debugMsg: String,
    isChecking: Boolean,
) {
    val colors = AppTheme.colors
    var showMenu by remember { mutableStateOf(false) }
    // 插件虚拟源 (漫画/视频/TVBox): 菜单/选中/拖拽/编辑按普通源处理, 登录直达归属扩展自带设置
    val isFinalMessage = debugMsg.contains(finalMessageRegex)
    val showProgress = isChecking && debugMsg.isNotEmpty() && !isFinalMessage
    // 对照原版 upCheckSourceMessage: 校验已停止而本源没有终态文案时强制补终态
    // (被"取消校验"掐掉或没排到的源, 否则永久停在最后一条中间态文案);
    // updateFinalMessage 内部以 debugTimeMap/debugMessageMap 有条目为前提, 未参与校验的源 no-op
    LaunchedEffect(item.bookSourceUrl, isChecking, isFinalMessage) {
        if (!isChecking && !isFinalMessage) {
            Debug.updateFinalMessage(item.bookSourceUrl, "校验失败")
        }
    }
    // 预取单项菜单文案
    val strToTop = stringResource(Res.string.to_top)
    val strToBottom = stringResource(Res.string.to_bottom)
    val strLogin = stringResource(Res.string.login)
    val strSearch = stringResource(Res.string.search)
    val strDebug = stringResource(Res.string.debug)
    val strDelete = stringResource(Res.string.delete)
    val strEnableExplore = stringResource(Res.string.enable_explore)
    val strDisableExplore = stringResource(Res.string.disable_explore)
    val strEdit = stringResource(Res.string.edit)
    val strMoreMenu = stringResource(Res.string.more_menu)

    Column(
        Modifier
            .fillMaxWidth()
            .longPressDraggableHandle(
                enabled = canDrag,
                onDragStopped = { callbacks.onPersistOrder() },
            )
            .padding(vertical = DesignTokens.spacingXs),
    ) {
        // 按压整行触发切换选中, 子按钮 (Switch/Edit/More) 自身消费点击不冒泡
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { callbacks.onToggle(item, !checked) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppCheckbox(
                checked = checked,
                onCheckedChange = { callbacks.onToggle(item, it) },
            )
            if (showIcon) {
                BookSourceIcon(
                    url = iconUrl,
                    name = item.bookSourceName,
                    isScrollIdle = isScrollIdle,
                )
                Spacer(Modifier.width(DesignTokens.spacingDefault))
            }
            Box(Modifier.weight(1f)) {
                Text(
                    text = item.getDisPlayNameGroup(),
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            AppSwitch(
                checked = item.enabled,
                onCheckedChange = { callbacks.onEnable(it, item) },
            )
            Spacer(Modifier.width(DesignTokens.spacingDefault))
            IconButton(onClick = { callbacks.onEdit(item) }) {
                Icon(
                    painter = painterResource(Res.drawable.ic_edit),
                    contentDescription = strEdit,
                    tint = colors.primaryText,
                )
            }
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_more_vert),
                        contentDescription = strMoreMenu,
                        tint = colors.primaryText,
                        modifier = Modifier.size(24.dp),
                    )
                }
                // 发现入口开关状态点: 绿=启用/红=禁用, 无发现地址不显示 (对照 iv_explore 约束 iv_menu_more 右上角)
                if (item.hasExploreUrl) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = DesignTokens.spacingXs)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (item.enabledExplore) Color(0xFF43A047) else Color(0xFFE53935)),
                    )
                }
                BookSourceItemMenu(
                    sort = sort,
                    item = item,
                    expanded = showMenu,
                    onDismiss = { showMenu = false },
                    callbacks = callbacks,
                    strToTop = strToTop,
                    strToBottom = strToBottom,
                    strLogin = strLogin,
                    strSearch = strSearch,
                    strDebug = strDebug,
                    strDelete = strDelete,
                    strEnableExplore = strEnableExplore,
                    strDisableExplore = strDisableExplore,
                )
            }
        }
        // 校验进度文案 + 转圈 (对照 iv_debug_text/iv_progressBar)
        if (debugMsg.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = debugMsg,
                    color = colors.secondaryText,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (showProgress) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun BookSourceItemMenu(
    sort: BookSourceSort,
    item: BookSourcePart,
    expanded: Boolean,
    onDismiss: () -> Unit,
    callbacks: BookSourceListCallbacks,
    strToTop: String,
    strToBottom: String,
    strLogin: String,
    strSearch: String,
    strDebug: String,
    strDelete: String,
    strEnableExplore: String,
    strDisableExplore: String,
) {
    val colors = AppTheme.colors
    AppDropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        // 登录可见性回归原版机制 (hasLoginUrl); 虚拟行由同步逻辑把可配置扩展包名写进 loginUrl,
        // 登录动作直达扩展设置
        if (sort == BookSourceSort.Default) {
            DropdownMenuItem(onClick = { onDismiss(); callbacks.onToTop(item) }) {
                Text(strToTop, color = colors.primaryText)
            }
            DropdownMenuItem(onClick = { onDismiss(); callbacks.onToBottom(item) }) {
                Text(strToBottom, color = colors.primaryText)
            }
        }
        if (item.hasLoginUrl) {
            DropdownMenuItem(onClick = { onDismiss(); callbacks.onLogin(item) }) {
                Text(strLogin, color = colors.primaryText)
            }
        }
        DropdownMenuItem(onClick = { onDismiss(); callbacks.onSearchBook(item) }) {
            Text(strSearch, color = colors.primaryText)
        }
        DropdownMenuItem(onClick = { onDismiss(); callbacks.onDebug(item) }) {
            Text(strDebug, color = colors.primaryText)
        }
        DropdownMenuItem(onClick = { onDismiss(); callbacks.onDel(item) }) {
            Text(strDelete, color = colors.primaryText)
        }
        if (item.hasExploreUrl) {
            val txt = if (item.enabledExplore) strDisableExplore else strEnableExplore
            DropdownMenuItem(onClick = { onDismiss(); callbacks.onEnableExplore(!item.enabledExplore, item) }) {
                Text(txt, color = colors.primaryText)
            }
        }
    }
}

/**
 * 行首图标位: 图标按此方框等比填满并裁剪, 字段留空与取不到/非图片时回退书源名首字占位。
 *
 * 方框边长取行高 (行内勾选框交互区 48dp), 占位与图标同框同圆角, 两类行不会一行高一行矮;
 * 加载中沿用占位显示, 不空一块也不闪;
 * 滚动中的行不发起请求 (等 [isScrollIdle] 转真再取), 滚出视口的行随组合释放取消加载。
 */
@Composable
private fun BookSourceIcon(
    url: String?,
    name: String,
    isScrollIdle: () -> Boolean,
) {
    val colors = AppTheme.colors
    val loader = remember { BookImageLoaders.getOrNull() }
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    val sizePx = with(LocalDensity.current) { DesignTokens.viewHeightXl.roundToPx() }
    val firstChar = remember(name) { name.toStringArray().firstOrNull().orEmpty() }
    LaunchedEffect(url, loader, sizePx, isScrollIdle) {
        if (url.isNullOrBlank() || loader == null) return@LaunchedEffect
        snapshotFlow(isScrollIdle).first { it }
        bitmap = loader.loadImageOrNull(url, null, sizePx, sizePx)
    }
    Box(
        Modifier
            .size(DesignTokens.viewHeightXl)
            .clip(DesignTokens.shapeDefault)
            .background(colors.fillet),
        contentAlignment = Alignment.Center,
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = firstChar,
                color = colors.secondaryText,
                fontSize = 18.sp,
                maxLines = 1,
            )
        }
    }
}

/** 底部校验进度卡 (对照 view_check_source_progress: card_background + 转圈 + 文案 + 取消)。 */
@Composable
private fun CheckSourceProgress(msg: String, onCancel: () -> Unit) {
    val colors = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = DesignTokens.spacingMd, vertical = DesignTokens.spacingDefault)
            .clip(DesignTokens.shapeDefault)
            .background(colors.bottomBackground)
            .border(DesignTokens.strokeHairline, colors.secondaryText.copy(alpha = 0.2f), DesignTokens.shapeDefault)
            .padding(horizontal = DesignTokens.spacingLg, vertical = DesignTokens.spacingMd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.spacingDefault),
    ) {
        CircularProgressIndicator(
            color = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = msg,
            color = colors.primaryText,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(Res.string.cancel),
            color = colors.accent,
            fontSize = 14.sp,
            modifier = Modifier.clickable { onCancel() },
        )
    }
}
