package io.legado.app.ui.main.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.HomeSection
import io.legado.app.data.entities.PinnedExplore
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.data.entities.tagFilterSuffix
import io.legado.app.help.HomeTabHelpShared
import io.legado.app.help.PinnedExploreHelp
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.source.exploreKinds
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.compose.component.AppCheckbox
import io.legado.app.ui.compose.component.AppDialogScaffold
import io.legado.app.ui.compose.component.AppDialogSizes
import io.legado.app.ui.compose.component.AppPickDialog
import io.legado.app.ui.compose.component.AppRadioButton
import io.legado.app.ui.compose.component.AppTextButton
import io.legado.app.ui.compose.component.AppUnderlineTextField
import io.legado.app.ui.compose.component.FastScrollLazyColumn
import io.legado.app.ui.compose.component.rememberAppDialogSearchState
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.utils.postEvent
import io.legado.app.utils.randomUUIDString
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.current_selection
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.explore_empty
import legado.ui.generated.resources.home_add_section
import legado.ui.generated.resources.home_cover_video
import legado.ui.generated.resources.home_edit_section
import legado.ui.generated.resources.home_infinite_only_one
import legado.ui.generated.resources.home_no_favorite
import legado.ui.generated.resources.home_pick_favorite
import legado.ui.generated.resources.home_section_title
import legado.ui.generated.resources.home_select_category
import legado.ui.generated.resources.home_select_source
import legado.ui.generated.resources.home_source_no_explore
import legado.ui.generated.resources.home_style
import legado.ui.generated.resources.home_style_cover_row
import legado.ui.generated.resources.home_style_four_row
import legado.ui.generated.resources.home_style_infinite_grid
import legado.ui.generated.resources.home_style_rank_list
import legado.ui.generated.resources.home_title_empty
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.search
import org.jetbrains.compose.resources.stringResource

/**
 * 添加栏目流程从前置选择弹窗带入配置弹窗的初始选择 (仅 editing == null 时使用)。
 */
data class HomeSectionInitialSelection(
    val source: BookSource,
    val exploreUrl: String,
    val exploreName: String,
    val searchKey: String? = null,
    val tagValues: List<String?> = emptyList(),
    val tagNames: List<String> = emptyList(),
)

/** 加载主页栏目选择的收藏列表 */
internal suspend fun loadPinnedExplores(): List<PinnedExplore> =
    withContext(IoDispatcher) { PinnedExploreHelp.getPinnedExplores() }

/** 按书源地址查询书源 */
internal suspend fun findBookSource(sourceUrl: String): BookSource? =
    withContext(IoDispatcher) { AppDbProviders.get().bookSourceDao.getBookSource(sourceUrl) }

/** 加载已启用发现的全部书源分片 */
internal suspend fun loadEnabledExploreSources(): List<BookSourcePart> =
    withContext(IoDispatcher) { AppDbProviders.get().bookSourceDao.flowExplore(enabled = true).first() }

/** 解析书源的有效发现分类 (过滤无 url 项); 空结果时 toast [emptyHint] 并返回 null */
internal suspend fun resolveExploreKinds(source: BookSource, emptyHint: String): List<ExploreKind>? {
    val kinds = withContext(IoDispatcher) {
        runCatching { source.exploreKinds() }.getOrDefault(emptyList())
    }.filter { !it.url.isNullOrBlank() }
    if (kinds.isEmpty()) {
        Toasters.get().toast(emptyHint)
        return null
    }
    return kinds
}

/**
 * 主页展示项新增/编辑对话框，下沉自 app 端同名 DialogFragment (dialog_home_section_edit.xml)。
 * 三级联动：收藏 → 直接落 源+分类；书源 → 清空分类；分类 → 需先选书源。
 * [initial] 仅用于新增流程预填入口选择, 后续仍可按三项入口重新选择。
 */
@Composable
fun HomeSectionEditDialog(
    tabTitle: String,
    editing: HomeSection? = null,
    initial: HomeSectionInitialSelection? = null,
    onDismiss: () -> Unit,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()

    var title by remember(editing, initial) { mutableStateOf(editing?.title.orEmpty()) }
    var style by remember(editing, initial) {
        mutableStateOf(editing?.style ?: HomeSection.STYLE_COVER_ROW)
    }
    var coverVideo by remember(editing, initial) { mutableStateOf(editing?.coverVideo == true) }
    var selectedSource by remember(editing, initial) { mutableStateOf(initial?.source) }
    var selectedExploreUrl by remember(editing, initial) {
        mutableStateOf(editing?.exploreUrl ?: initial?.exploreUrl)
    }
    var selectedExploreName by remember(editing, initial) {
        mutableStateOf(editing?.exploreName ?: initial?.exploreName)
    }
    var selectedSearchKey by remember(editing, initial) {
        mutableStateOf(editing?.searchKey ?: initial?.searchKey)
    }
    var selectedSearchTagValues by remember(editing, initial) {
        mutableStateOf(editing?.tagValues ?: initial?.tagValues.orEmpty())
    }
    var selectedSearchTagNames by remember(editing, initial) {
        mutableStateOf(editing?.tagNames ?: initial?.tagNames.orEmpty())
    }
    var pinnedExplores by remember { mutableStateOf<List<PinnedExplore>>(emptyList()) }

    // 三个选择器各自的候选项 (非空即展示对应选择弹窗)
    var favoriteOptions by remember { mutableStateOf<List<PinnedExplore>?>(null) }
    var sourceOptions by remember { mutableStateOf<List<BookSourceLabel>?>(null) }
    var categoryOptions by remember { mutableStateOf<List<CategoryLabel>?>(null) }

    val titleEmptyText = stringResource(Res.string.home_title_empty)
    val selectSourceText = stringResource(Res.string.home_select_source)
    val selectCategoryText = stringResource(Res.string.home_select_category)
    val pickFavoriteText = stringResource(Res.string.home_pick_favorite)
    val noFavoriteText = stringResource(Res.string.home_no_favorite)
    val noExploreText = stringResource(Res.string.home_source_no_explore)
    val exploreEmptyText = stringResource(Res.string.explore_empty)
    val infiniteOnlyOneText = stringResource(Res.string.home_infinite_only_one)

    // 对照原版 loadData: 拉收藏列表 + 按 sourceUrl 回填已选书源
    LaunchedEffect(editing) {
        pinnedExplores = loadPinnedExplores()
        editing?.let { section ->
            selectedSource = findBookSource(section.sourceUrl)
        }
    }

    // 对照 refreshSelectionUI: 选到分类而标题仍空时用分类名补全
    LaunchedEffect(selectedExploreName) {
        if (title.isBlank() && !selectedExploreName.isNullOrBlank()) {
            title = selectedExploreName.orEmpty()
        }
    }

    val sourceName = selectedSource?.bookSourceName
    val resultText = when {
        sourceName == null -> ""
        selectedExploreName == null -> stringResource(Res.string.current_selection, sourceName)
        else -> stringResource(
            Res.string.current_selection,
            "$sourceName · ${selectedExploreName.orEmpty()}" +
                selectedSearchTagNames.tagFilterSuffix()
                    .ifEmpty { selectedSearchTagValues.tagFilterSuffix() },
        )
    }

    /** 对照原版 save(): 标题/书源/分类三项校验 + 瀑布网格唯一性校验 */
    fun save() {
        val trimmed = title.trim()
        if (trimmed.isBlank()) {
            Toasters.get().toast(titleEmptyText)
            return
        }
        val source = selectedSource ?: run {
            Toasters.get().toast(selectSourceText)
            return
        }
        val exploreUrl = selectedExploreUrl ?: run {
            Toasters.get().toast(selectCategoryText)
            return
        }
        val newSection = HomeSection(
            id = editing?.id ?: randomUUIDString(),
            title = trimmed,
            sourceUrl = source.bookSourceUrl,
            sourceName = source.bookSourceName,
            exploreUrl = exploreUrl,
            exploreName = selectedExploreName ?: trimmed,
            style = style,
            sortOrder = editing?.sortOrder ?: HomeTabHelpShared.getSections(tabTitle).size,
            coverVideo = coverVideo,
            searchKey = selectedSearchKey,
            tagValues = selectedSearchTagValues,
            tagNames = selectedSearchTagNames,
        )
        if (newSection.style == HomeSection.STYLE_INFINITE_GRID) {
            val existingInfinite = HomeTabHelpShared.getSections(tabTitle)
                .firstOrNull { it.style == HomeSection.STYLE_INFINITE_GRID }
            if (existingInfinite != null && existingInfinite.id != newSection.id) {
                Toasters.get().toast(infiniteOnlyOneText)
                return
            }
        }
        // 瀑布网格强制排到最后
        val finalSection = if (newSection.style == HomeSection.STYLE_INFINITE_GRID) {
            newSection.copy(sortOrder = Int.MAX_VALUE - 1)
        } else {
            newSection
        }
        scope.launch {
            withContext(IoDispatcher) {
                if (editing == null) HomeTabHelpShared.addSection(tabTitle, finalSection)
                else HomeTabHelpShared.updateSection(tabTitle, finalSection)
            }
            postEvent(
                EventBus.HOME_SECTION,
                HomeSectionEvent(
                    if (editing == null) HomeSectionEvent.ADD else HomeSectionEvent.UPDATE,
                    tabTitle,
                    finalSection,
                )
            )
            onDismiss()
        }
    }

    fun delete() {
        val section = editing ?: return
        scope.launch {
            withContext(IoDispatcher) {
                HomeTabHelpShared.removeSection(tabTitle, section.id)
            }
            postEvent(
                EventBus.HOME_SECTION,
                HomeSectionEvent(HomeSectionEvent.REMOVE, tabTitle, section)
            )
            onDismiss()
        }
    }

    /** 对照 pickSource: 拉启用发现的书源分片列表, 空则 toast */
    fun pickSource() {
        scope.launch {
            val parts = loadEnabledExploreSources()
            if (parts.isEmpty()) {
                Toasters.get().toast(exploreEmptyText)
                return@launch
            }
            sourceOptions = parts.map { BookSourceLabel(it.bookSourceUrl, it.bookSourceName) }
        }
    }

    /** 对照 pickCategory: 解析该书源的发现分类, 过滤掉无 url 的项 */
    fun pickCategory() {
        val source = selectedSource ?: run {
            Toasters.get().toast(selectSourceText)
            return
        }
        scope.launch {
            val kinds = resolveExploreKinds(source, noExploreText) ?: return@launch
            categoryOptions = kinds.map { CategoryLabel(it.title, it.url.orEmpty()) }
        }
    }

    fun pickFavorite() {
        if (pinnedExplores.isEmpty()) {
            Toasters.get().toast(noFavoriteText)
            return
        }
        favoriteOptions = pinnedExplores
    }

    AppDialogScaffold(
        onDismissRequest = onDismiss,
        title = stringResource(
            if (editing != null) Res.string.home_edit_section
            else Res.string.home_add_section
        ),
        properties = AppDialogSizes.properties(),
        contentPadding = PaddingValues(0.dp),
        bottomBar = {
            if (editing != null) {
                AppTextButton(text = stringResource(Res.string.delete)) { delete() }
            }
            Spacer(Modifier.weight(1f))
            AppTextButton(
                text = stringResource(Res.string.cancel),
                color = colors.secondaryText,
                onClick = onDismiss,
            )
            AppTextButton(text = stringResource(Res.string.ok)) { save() }
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                // 底不留白: 底栏槽自身已给 8dp, 正文再给一份会叠成 16dp
                .padding(
                    start = DesignTokens.spacingDefault,
                    top = DesignTokens.spacingDefault,
                    end = DesignTokens.spacingDefault,
                ),
        ) {
            AppUnderlineTextField(
                value = title,
                onValueChange = { title = it },
                label = stringResource(Res.string.home_section_title),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            // 结果显示区 (对照 tv_result: 48dp 高, 未选时显示 hint)
            Box(
                Modifier.fillMaxWidth().height(DesignTokens.viewHeightXl),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = resultText.ifEmpty { selectSourceText },
                    color = if (resultText.isEmpty()) {
                        colors.secondaryText
                    } else {
                        colors.primaryText
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 操作按钮区 (对照三个 TextView: 收藏 / 书源 / 分类)
            Row(Modifier.fillMaxWidth()) {
                PickEntry(pickFavoriteText, true) { pickFavorite() }
                PickEntry(selectSourceText, true) { pickSource() }
                PickEntry(selectCategoryText, selectedSource != null) { pickCategory() }
            }
            Text(
                text = stringResource(Res.string.home_style),
                color = colors.accent,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = DesignTokens.spacingDefault),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StyleRadio(
                    stringResource(Res.string.home_style_cover_row),
                    style == HomeSection.STYLE_COVER_ROW,
                ) { style = HomeSection.STYLE_COVER_ROW }
                StyleRadio(
                    stringResource(Res.string.home_style_rank_list),
                    style == HomeSection.STYLE_RANK_LIST,
                ) { style = HomeSection.STYLE_RANK_LIST }
                StyleRadio(
                    stringResource(Res.string.home_style_four_row),
                    style == HomeSection.STYLE_FOUR_ROW,
                ) { style = HomeSection.STYLE_FOUR_ROW }
                StyleRadio(
                    stringResource(Res.string.home_style_infinite_grid),
                    style == HomeSection.STYLE_INFINITE_GRID,
                ) { style = HomeSection.STYLE_INFINITE_GRID }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = DesignTokens.spacingDefault)
                    .clickable { coverVideo = !coverVideo },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppCheckbox(checked = coverVideo, onCheckedChange = { coverVideo = it })
                Text(
                    text = stringResource(Res.string.home_cover_video),
                    color = colors.primaryText,
                )
            }
        }
    }

    // ─── 三个选择弹窗 (对照原版泛型 searchPick: 搜索框 + 列表) ─────────
    favoriteOptions?.let { options ->
        HomeSearchPickDialog(
            title = pickFavoriteText,
            items = options,
            label = { "${it.sourceName} · ${it.categoryName}${it.tagSuffix()}" },
            onDismiss = { favoriteOptions = null },
        ) { fav ->
            favoriteOptions = null
            scope.launch {
                val source = findBookSource(fav.sourceUrl)
                if (source == null) {
                    Toasters.get().toast(noExploreText)
                    return@launch
                }
                selectedSource = source
                selectedExploreUrl = fav.categoryUrl
                selectedExploreName = fav.categoryName
                selectedSearchKey = fav.searchKey
                selectedSearchTagValues = fav.tagValues
                selectedSearchTagNames = fav.tagNames
            }
        }
    }
    sourceOptions?.let { options ->
        HomeSearchPickDialog(
            title = selectSourceText,
            items = options,
            label = { it.name },
            onDismiss = { sourceOptions = null },
        ) { part ->
            sourceOptions = null
            scope.launch {
                val source = findBookSource(part.url) ?: return@launch
                selectedSource = source
                // 换源后分类必须重选 (对照原版 pickSource 清空 exploreUrl/Name)
                selectedExploreUrl = null
                selectedExploreName = null
                selectedSearchKey = null
                selectedSearchTagValues = emptyList()
                selectedSearchTagNames = emptyList()
            }
        }
    }
    categoryOptions?.let { options ->
        HomeSearchPickDialog(
            title = selectCategoryText,
            items = options,
            label = { it.title },
            onDismiss = { categoryOptions = null },
        ) { kind ->
            categoryOptions = null
            selectedExploreUrl = kind.url
            selectedExploreName = kind.title
            selectedSearchKey = null
            selectedSearchTagValues = emptyList()
            selectedSearchTagNames = emptyList()
        }
    }
}

/** 书源选择项 (只需 url + 名称, 避免把 BookSourcePart 整行带进 UI 状态) */
private data class BookSourceLabel(val url: String, val name: String)

/** 分类选择项 (对照 ExploreKind 的 title + 非空 url) */
private data class CategoryLabel(val title: String, val url: String)

/** 操作入口文本 (对照 tv_pick_*: 48dp 高, 未选书源时"选择分类"置灰不可点) */
@Composable
private fun PickEntry(text: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = AppTheme.colors
    Box(
        Modifier
            .height(DesignTokens.viewHeightXl)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = DesignTokens.spacingDefault),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (enabled) colors.primaryText else colors.secondaryText,
            fontSize = 14.sp,
            maxLines = 1,
        )
    }
}

/** 样式单选项 (对照 rg_style 内 RadioButton) */
@Composable
private fun StyleRadio(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.clickable(onClick = onClick).padding(end = DesignTokens.spacingDefault),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppRadioButton(selected = selected, onClick = onClick)
        Text(text = text, color = AppTheme.colors.primaryText)
    }
}

/**
 * 通用搜索选择弹窗，下沉自原版私有泛型 `searchPick`：
 * 搜索框在顶栏内 (放大镜进搜索态, 退出叉退搜索态) 即时按 label 模糊过滤，
 * 列表撑满正文区，点击回调后关闭。添加栏目流程复用同一弹窗。
 */
@Composable
internal fun <T> HomeSearchPickDialog(
    title: String,
    items: List<T>,
    label: (T) -> String,
    onDismiss: () -> Unit,
    onPick: (T) -> Unit,
) {
    val colors = AppTheme.colors
    val searchState = rememberAppDialogSearchState()
    val query = searchState.query
    val shown = remember(items, query) {
        if (query.isEmpty()) items else items.filter { label(it).contains(query, true) }
    }
    AppPickDialog(
        onDismissRequest = onDismiss,
        title = title,
        searchState = searchState,
        searchHint = stringResource(Res.string.search),
        properties = AppDialogSizes.properties(),
        bottomBar = {
            AppTextButton(
                text = stringResource(Res.string.cancel),
                color = colors.secondaryText,
                onClick = onDismiss,
            )
        },
    ) {
        FastScrollLazyColumn(
            state = rememberLazyListState(),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(top = DesignTokens.spacingDefault),
        ) {
            items(shown) { item ->
                Text(
                    text = label(item),
                    color = colors.primaryText,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(item) }
                        // 本弹窗正文列不带统一内边距, 8dp 由各子项自带 (与顶栏同值)
                        .padding(horizontal = DesignTokens.spacingDefault, vertical = DesignTokens.spacingMd),
                )
            }
        }
    }
}
