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
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.HomeSection
import io.legado.app.data.entities.PinnedExplore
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
import io.legado.app.ui.compose.component.AppSearchField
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
import legado.ui.generated.resources.add
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.close
import legado.ui.generated.resources.current_selection
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.explore_empty
import legado.ui.generated.resources.home_add_change
import legado.ui.generated.resources.home_add_configure
import legado.ui.generated.resources.home_add_pick_favorite
import legado.ui.generated.resources.home_add_pick_source
import legado.ui.generated.resources.home_add_previous
import legado.ui.generated.resources.home_add_section
import legado.ui.generated.resources.home_add_target_group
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
import legado.ui.generated.resources.home_style_infinite_grid_note
import legado.ui.generated.resources.home_style_infinite_grid_unavailable
import legado.ui.generated.resources.home_style_rank_list
import legado.ui.generated.resources.home_title_empty
import legado.ui.generated.resources.ic_baseline_close
import legado.ui.generated.resources.ic_search
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.search
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * 主页栏目编辑与新增主体。
 *
 * editing 非空: 原编辑布局与三个搜索选择弹窗，不强迫重新选源，保存走 update。
 * editing 为空: 新创建任务，在同一对话框内按步骤选择内容/收藏/书源/分类/配置，保存走 add；
 * 返回上一步、更换或切回内容层丢弃后续输入，取消与系统关闭不写数据。
 */
@Composable
fun HomeSectionEditDialog(
    tabTitle: String,
    editing: HomeSection? = null,
    onDismiss: () -> Unit,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    val searchState = rememberAppDialogSearchState()
    val focusRequester = remember { FocusRequester() }
    val isAdd = editing == null

    var title by remember(editing) { mutableStateOf(editing?.title.orEmpty()) }
    var style by remember(editing) {
        mutableStateOf(editing?.style ?: HomeSection.STYLE_COVER_ROW)
    }
    var coverVideo by remember(editing) { mutableStateOf(editing?.coverVideo == true) }
    var selectedSource by remember(editing) { mutableStateOf<BookSource?>(null) }
    var selectedExploreUrl by remember(editing) { mutableStateOf(editing?.exploreUrl) }
    var selectedExploreName by remember(editing) { mutableStateOf(editing?.exploreName) }
    var selectedSearchKey by remember(editing) { mutableStateOf(editing?.searchKey) }
    var selectedSearchTagValues by remember(editing) { mutableStateOf(editing?.tagValues.orEmpty()) }
    var selectedSearchTagNames by remember(editing) { mutableStateOf(editing?.tagNames.orEmpty()) }
    var pinnedExplores by remember { mutableStateOf<List<PinnedExplore>>(emptyList()) }

    // 候选项列表: 编辑时非空弹搜索选择对话框, 新增时作为同容器内当前步骤列表数据
    var favoriteOptions by remember { mutableStateOf<List<PinnedExplore>?>(null) }
    var sourceOptions by remember { mutableStateOf<List<BookSourceLabel>?>(null) }
    var categoryOptions by remember { mutableStateOf<List<CategoryLabel>?>(null) }

    // 新增任务步骤与进行中的异步选择 (编辑流程不使用)
    var step by remember { mutableStateOf(AddSectionStep.CONTENT) }
    var pickingFavorite by remember { mutableStateOf<PinnedExplore?>(null) }
    var pendingSourceUrl by remember { mutableStateOf<String?>(null) }
    var configBackStep by remember { mutableStateOf(AddSectionStep.FAVORITES) }

    val titleEmptyText = stringResource(Res.string.home_title_empty)
    val selectSourceText = stringResource(Res.string.home_select_source)
    val selectCategoryText = stringResource(Res.string.home_select_category)
    val pickFavoriteText = stringResource(Res.string.home_pick_favorite)
    val noFavoriteText = stringResource(Res.string.home_no_favorite)
    val noExploreText = stringResource(Res.string.home_source_no_explore)
    val exploreEmptyText = stringResource(Res.string.explore_empty)
    val infiniteOnlyOneText = stringResource(Res.string.home_infinite_only_one)
    val searchHint = stringResource(Res.string.search)
    val favoriteLabel: (PinnedExplore) -> String = {
        "${it.sourceName} · ${it.categoryName}${it.tagSuffix()}"
    }

    fun clearConfigInput() {
        title = ""
        style = HomeSection.STYLE_COVER_ROW
        coverVideo = false
    }

    fun clearContentSelection() {
        selectedSource = null
        selectedExploreUrl = null
        selectedExploreName = null
        selectedSearchKey = null
        selectedSearchTagValues = emptyList()
        selectedSearchTagNames = emptyList()
    }

    fun clearCategorySelection() {
        selectedExploreUrl = null
        selectedExploreName = null
        selectedSearchKey = null
        selectedSearchTagValues = emptyList()
        selectedSearchTagNames = emptyList()
    }

    fun goToStep(target: AddSectionStep) {
        searchState.exit()
        pickingFavorite = null
        pendingSourceUrl = null
        if (target == AddSectionStep.CONTENT) {
            clearConfigInput()
            clearContentSelection()
        }
        step = target
    }

    fun enterConfig(backStep: AddSectionStep) {
        configBackStep = backStep
        title = selectedExploreName.orEmpty()
        style = HomeSection.STYLE_COVER_ROW
        coverVideo = false
        goToStep(AddSectionStep.CONFIG)
    }

    fun goBack() {
        when (step) {
            AddSectionStep.CONTENT -> onDismiss()
            AddSectionStep.FAVORITES, AddSectionStep.SOURCES ->
                goToStep(AddSectionStep.CONTENT)
            AddSectionStep.CATEGORIES -> {
                clearConfigInput()
                clearCategorySelection()
                goToStep(AddSectionStep.SOURCES)
            }
            AddSectionStep.CONFIG -> {
                clearConfigInput()
                if (configBackStep == AddSectionStep.FAVORITES) {
                    clearContentSelection()
                    goToStep(AddSectionStep.FAVORITES)
                } else {
                    clearCategorySelection()
                    goToStep(AddSectionStep.CATEGORIES)
                }
            }
        }
    }

    fun applySource(source: BookSource) {
        selectedSource = source
        selectedExploreUrl = null
        selectedExploreName = null
        selectedSearchKey = null
        selectedSearchTagValues = emptyList()
        selectedSearchTagNames = emptyList()
    }

    fun applyCategory(kind: CategoryLabel) {
        selectedExploreUrl = kind.url
        selectedExploreName = kind.title
        selectedSearchKey = null
        selectedSearchTagValues = emptyList()
        selectedSearchTagNames = emptyList()
    }

    suspend fun loadSourceOptions(): Boolean {
        val parts = withContext(IoDispatcher) {
            AppDbProviders.get().bookSourceDao.flowExplore(enabled = true).first()
        }
        if (parts.isEmpty()) {
            Toasters.get().toast(exploreEmptyText)
            return false
        }
        sourceOptions = parts.map { BookSourceLabel(it.bookSourceUrl, it.bookSourceName) }
        return true
    }

    suspend fun loadCategoryOptions(source: BookSource): Boolean {
        val kinds = withContext(IoDispatcher) {
            runCatching { source.exploreKinds() }.getOrDefault(emptyList())
        }.filter { !it.url.isNullOrBlank() }
        if (kinds.isEmpty()) {
            Toasters.get().toast(noExploreText)
            return false
        }
        categoryOptions = kinds.map { CategoryLabel(it.title, it.url.orEmpty()) }
        return true
    }

    suspend fun applyFavorite(favorite: PinnedExplore): Boolean {
        val source = withContext(IoDispatcher) {
            AppDbProviders.get().bookSourceDao.getBookSource(favorite.sourceUrl)
        }
        if (source == null) {
            Toasters.get().toast(noExploreText)
            return false
        }
        selectedSource = source
        selectedExploreUrl = favorite.categoryUrl
        selectedExploreName = favorite.categoryName
        selectedSearchKey = favorite.searchKey
        selectedSearchTagValues = favorite.tagValues
        selectedSearchTagNames = favorite.tagNames
        return true
    }

    /** 对照原版 save(): 标题/书源/分类三项校验 + 瀑布网格唯一性校验 (编辑与新增共用) */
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
        scope.launch { loadSourceOptions() }
    }

    /** 对照 pickCategory: 解析该书源的发现分类, 过滤掉无 url 的项 */
    fun pickCategory() {
        val source = selectedSource ?: run {
            Toasters.get().toast(selectSourceText)
            return
        }
        scope.launch { loadCategoryOptions(source) }
    }

    fun pickFavorite() {
        if (pinnedExplores.isEmpty()) {
            Toasters.get().toast(noFavoriteText)
            return
        }
        favoriteOptions = pinnedExplores
    }

    fun pickSourceOption(item: BookSourceLabel) {
        clearContentSelection()
        categoryOptions = null
        goToStep(AddSectionStep.CATEGORIES)
        pendingSourceUrl = item.url
    }

    // 编辑初始化 / 新增当前步骤候选列表加载: 共用同一套 DAO 读取
    LaunchedEffect(editing, step) {
        val editSection = editing
        if (editSection == null && step == AddSectionStep.SOURCES) {
            sourceOptions = null
            if (!loadSourceOptions()) goToStep(AddSectionStep.CONTENT)
            return@LaunchedEffect
        }
        if (editSection != null || step == AddSectionStep.FAVORITES) {
            if (editSection == null) favoriteOptions = null
            pinnedExplores = withContext(IoDispatcher) { PinnedExploreHelp.getPinnedExplores() }
        }
        if (editSection != null) {
            selectedSource = withContext(IoDispatcher) {
                AppDbProviders.get().bookSourceDao.getBookSource(editSection.sourceUrl)
            }
        } else if (step == AddSectionStep.FAVORITES) {
            if (pinnedExplores.isEmpty()) {
                Toasters.get().toast(noFavoriteText)
                goToStep(AddSectionStep.CONTENT)
            } else {
                favoriteOptions = pinnedExplores
            }
        }
    }

    // 对照 refreshSelectionUI: 选到分类而标题仍空时用分类名补全
    LaunchedEffect(selectedExploreName) {
        if (title.isBlank() && !selectedExploreName.isNullOrBlank()) {
            title = selectedExploreName.orEmpty()
        }
    }

    LaunchedEffect(pickingFavorite) {
        val favorite = pickingFavorite ?: return@LaunchedEffect
        if (!applyFavorite(favorite)) {
            pickingFavorite = null
            return@LaunchedEffect
        }
        enterConfig(AddSectionStep.FAVORITES)
    }

    LaunchedEffect(pendingSourceUrl) {
        val url = pendingSourceUrl ?: return@LaunchedEffect
        val source = withContext(IoDispatcher) {
            AppDbProviders.get().bookSourceDao.getBookSource(url)
        }
        if (source == null) {
            pendingSourceUrl = null
            goToStep(AddSectionStep.SOURCES)
            return@LaunchedEffect
        }
        if (!loadCategoryOptions(source)) {
            pendingSourceUrl = null
            goToStep(AddSectionStep.SOURCES)
            return@LaunchedEffect
        }
        applySource(source)
        pendingSourceUrl = null
    }

    val hasInfinite = remember(tabTitle, editing, step) {
        editing == null && step == AddSectionStep.CONFIG &&
            HomeTabHelpShared.getSections(tabTitle)
                .any { it.style == HomeSection.STYLE_INFINITE_GRID }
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
    val isListStep = isAdd && (
        step == AddSectionStep.FAVORITES ||
            step == AddSectionStep.SOURCES ||
            step == AddSectionStep.CATEGORIES
        )
    val stepTitle = if (!isAdd) {
        stringResource(Res.string.home_edit_section)
    } else {
        when (step) {
            AddSectionStep.CONTENT -> stringResource(Res.string.home_add_section)
            AddSectionStep.FAVORITES -> stringResource(Res.string.home_add_pick_favorite)
            AddSectionStep.SOURCES -> selectSourceText
            AddSectionStep.CATEGORIES -> selectCategoryText
            AddSectionStep.CONFIG -> stringResource(Res.string.home_add_configure)
        }
    }
    val onBackAction: () -> Unit = {
        if (isAdd && step != AddSectionStep.CONTENT) goBack() else onDismiss()
    }

    AppDialogScaffold(
        onDismissRequest = onDismiss,
        title = stepTitle,
        onBack = onBackAction,
        titleContent = if (isListStep && searchState.active) {
            {
                AppSearchField(
                    value = searchState.query,
                    onValueChange = searchState::onQueryChange,
                    hint = searchHint,
                    modifier = Modifier.weight(1f),
                    textFieldModifier = Modifier.focusRequester(focusRequester),
                )
                LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }
            }
        } else {
            null
        },
        titleActions = {
            if (isListStep) {
                if (searchState.active) {
                    IconButton(onClick = searchState::exit) {
                        Icon(
                            painter = painterResource(Res.drawable.ic_baseline_close),
                            contentDescription = stringResource(Res.string.close),
                            tint = colors.primaryText,
                        )
                    }
                } else {
                    IconButton(onClick = searchState::enter) {
                        Icon(
                            painter = painterResource(Res.drawable.ic_search),
                            contentDescription = searchHint,
                            tint = colors.primaryText,
                        )
                    }
                }
            }
        },
        bottomBar = {
            if (isAdd) {
                AppTextButton(
                    text = stringResource(Res.string.cancel),
                    color = colors.secondaryText,
                    onClick = onDismiss,
                )
                Spacer(Modifier.weight(1f))
                if (step != AddSectionStep.CONTENT) {
                    AppTextButton(
                        text = stringResource(Res.string.home_add_previous),
                        onClick = { goBack() },
                    )
                }
                if (step == AddSectionStep.CONFIG) {
                    AppTextButton(
                        text = stringResource(Res.string.add),
                        onClick = { save() },
                    )
                }
            } else {
                AppTextButton(text = stringResource(Res.string.delete)) { delete() }
                Spacer(Modifier.weight(1f))
                AppTextButton(
                    text = stringResource(Res.string.cancel),
                    color = colors.secondaryText,
                    onClick = onDismiss,
                )
                AppTextButton(text = stringResource(Res.string.ok)) { save() }
            }
        },
        contentPadding = PaddingValues(0.dp),
        fullHeight = isAdd,
        properties = AppDialogSizes.properties(),
    ) {
        if (!isAdd || step == AddSectionStep.CONFIG) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = isAdd)
                    .verticalScroll(rememberScrollState())
                    // 底不留白: 底栏槽自身已给 8dp, 正文再给一份会叠成 16dp
                    .padding(
                        start = DesignTokens.spacingDefault,
                        top = DesignTokens.spacingDefault,
                        end = DesignTokens.spacingDefault,
                    ),
            ) {
                if (isAdd) {
                    Text(
                        text = stringResource(Res.string.home_add_target_group, tabTitle),
                        color = colors.primaryText,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(top = DesignTokens.spacingDefault),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = resultText,
                            color = colors.primaryText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        AppTextButton(
                            text = stringResource(Res.string.home_add_change),
                            onClick = { goToStep(AddSectionStep.CONTENT) },
                        )
                    }
                }
                AppUnderlineTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = stringResource(Res.string.home_section_title),
                    singleLine = true,
                    modifier = if (isAdd) {
                        Modifier.fillMaxWidth().padding(top = DesignTokens.spacingDefault)
                    } else {
                        Modifier.fillMaxWidth()
                    },
                )
                if (!isAdd) {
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
                        text = if (isAdd) {
                            if (hasInfinite) {
                                stringResource(Res.string.home_style_infinite_grid_unavailable)
                            } else {
                                stringResource(Res.string.home_style_infinite_grid_note)
                            }
                        } else {
                            stringResource(Res.string.home_style_infinite_grid)
                        },
                        selected = style == HomeSection.STYLE_INFINITE_GRID,
                        enabled = !hasInfinite,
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
        } else {
            when (step) {
                AddSectionStep.CONTENT -> {
                    Column(
                        Modifier.fillMaxWidth().weight(1f).padding(top = DesignTokens.spacingDefault),
                    ) {
                        AddChoiceRow(stringResource(Res.string.home_add_pick_favorite)) {
                            goToStep(AddSectionStep.FAVORITES)
                        }
                        AddChoiceRow(stringResource(Res.string.home_add_pick_source)) {
                            goToStep(AddSectionStep.SOURCES)
                        }
                    }
                }
                AddSectionStep.FAVORITES -> {
                    HomePickList(
                        entries = favoriteOptions.orEmpty(),
                        query = searchState.query,
                        label = favoriteLabel,
                        modifier = Modifier.weight(1f),
                    ) { favorite -> pickingFavorite = favorite }
                }
                AddSectionStep.SOURCES -> {
                    HomePickList(
                        entries = sourceOptions.orEmpty(),
                        query = searchState.query,
                        label = { it.name },
                        modifier = Modifier.weight(1f),
                    ) { item -> pickSourceOption(item) }
                }
                AddSectionStep.CATEGORIES -> {
                    HomePickList(
                        entries = categoryOptions.orEmpty(),
                        query = searchState.query,
                        label = { it.title },
                        modifier = Modifier.weight(1f),
                    ) { kind ->
                        applyCategory(kind)
                        enterConfig(AddSectionStep.CATEGORIES)
                    }
                }
                AddSectionStep.CONFIG -> Unit
            }
        }
    }

    // 编辑流程独有的三个搜索选择弹窗; 新增步骤使用同一容器的列表内容, 不叠弹窗
    if (editing != null) {
        favoriteOptions?.let { options ->
            HomeSearchPickDialog(
                title = pickFavoriteText,
                items = options,
                label = favoriteLabel,
                onDismiss = { favoriteOptions = null },
            ) { fav ->
                favoriteOptions = null
                scope.launch { applyFavorite(fav) }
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
                    val source = withContext(IoDispatcher) {
                        AppDbProviders.get().bookSourceDao.getBookSource(part.url)
                    } ?: return@launch
                    // 换源后分类必须重选 (对照原版 pickSource 清空 exploreUrl/Name)
                    applySource(source)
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
                applyCategory(kind)
            }
        }
    }
}

private enum class AddSectionStep {
    CONTENT, FAVORITES, SOURCES, CATEGORIES, CONFIG
}

private data class BookSourceLabel(val url: String, val name: String)

private data class CategoryLabel(val title: String, val url: String)

/** 内容第一层路径入口: 整行可点击, 无搜索 */
@Composable
private fun AddChoiceRow(text: String, onClick: () -> Unit) {
    val colors = AppTheme.colors
    Box(
        Modifier
            .fillMaxWidth()
            .height(DesignTokens.viewHeightXl)
            .clickable(onClick = onClick)
            .padding(horizontal = DesignTokens.spacingDefault),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            color = colors.primaryText,
            fontSize = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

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

/** 样式单选项 (对照 rg_style 内 RadioButton); enabled = false 时不可选并置灰 */
@Composable
private fun StyleRadio(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    Row(
        Modifier
            .clickable(enabled = enabled, onClick = onClick)
            .padding(end = DesignTokens.spacingDefault),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppRadioButton(
            selected = selected,
            onClick = if (enabled) onClick else null,
            enabled = enabled,
        )
        Text(
            text = text,
            color = if (enabled) colors.primaryText else colors.secondaryText,
        )
    }
}

/**
 * 通用搜索选择弹窗，下沉自原版私有泛型 `searchPick`：
 * 搜索框在顶栏内 (放大镜进搜索态, 退出叉退搜索态) 即时按 label 模糊过滤，
 * 列表撑满正文区，点击回调后关闭。
 */
@Composable
private fun <T> HomeSearchPickDialog(
    title: String,
    items: List<T>,
    label: (T) -> String,
    onDismiss: () -> Unit,
    onPick: (T) -> Unit,
) {
    val colors = AppTheme.colors
    val searchState = rememberAppDialogSearchState()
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
        HomePickList(
            entries = items,
            query = searchState.query,
            label = label,
            modifier = Modifier.weight(1f),
            onPick = onPick,
        )
    }
}

/** 选项列表内容 (搜索选择弹窗与新增任务内列表共用), 按 label 忽略大小写过滤 */
@Composable
private fun <T> HomePickList(
    entries: List<T>,
    query: String,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    onPick: (T) -> Unit,
) {
    val colors = AppTheme.colors
    val shown = remember(entries, query) {
        if (query.isEmpty()) entries else entries.filter { label(it).contains(query, true) }
    }
    FastScrollLazyColumn(
        state = rememberLazyListState(),
        modifier = modifier
            .fillMaxWidth()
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
