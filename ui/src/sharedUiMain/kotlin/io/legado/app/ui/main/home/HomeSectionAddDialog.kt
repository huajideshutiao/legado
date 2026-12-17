package io.legado.app.ui.main.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.PinnedExplore
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.help.PinnedExploreHelp
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.source.exploreKinds
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.compose.component.AppSelectorDialog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.explore_empty
import legado.ui.generated.resources.home_add_pick_explore
import legado.ui.generated.resources.home_add_section
import legado.ui.generated.resources.home_no_favorite
import legado.ui.generated.resources.home_pick_favorite
import legado.ui.generated.resources.home_select_category
import legado.ui.generated.resources.home_select_source
import legado.ui.generated.resources.home_source_no_explore
import org.jetbrains.compose.resources.stringResource

private enum class AddSectionStage {
    CHOICE, FAVORITE, SOURCE, CATEGORY, CONFIG
}

/**
 * 添加栏目流程: 首层用选择对话框选内容来源, 逐层复用原有搜索选择弹窗,
 * 最后打开原 [HomeSectionEditDialog] 配置; 各层取消/返回退回上一层。
 */
@Composable
fun HomeSectionAddDialog(
    tabTitle: String,
    onDismiss: () -> Unit,
) {
    var stage by remember { mutableStateOf(AddSectionStage.CHOICE) }
    var favorites by remember { mutableStateOf<List<PinnedExplore>?>(null) }
    var sources by remember { mutableStateOf<List<BookSourcePart>?>(null) }
    var categories by remember { mutableStateOf<List<ExploreKind>?>(null) }
    var pickedSource by remember { mutableStateOf<BookSource?>(null) }
    var initial by remember { mutableStateOf<HomeSectionInitialSelection?>(null) }
    var favoriteRequest by remember { mutableStateOf<PinnedExplore?>(null) }
    var sourceRequest by remember { mutableStateOf<BookSourcePart?>(null) }

    val addSectionText = stringResource(Res.string.home_add_section)
    val pickFavoriteText = stringResource(Res.string.home_pick_favorite)
    val pickExploreText = stringResource(Res.string.home_add_pick_explore)
    val selectSourceText = stringResource(Res.string.home_select_source)
    val selectCategoryText = stringResource(Res.string.home_select_category)
    val noFavoriteText = stringResource(Res.string.home_no_favorite)
    val exploreEmptyText = stringResource(Res.string.explore_empty)
    val noExploreText = stringResource(Res.string.home_source_no_explore)

    // 进入列表选择层时拉取候选项 (收藏 / 启用发现的源列表), 空则回首层并 toast
    LaunchedEffect(stage) {
        when (stage) {
            AddSectionStage.FAVORITE -> {
                val list = withContext(IoDispatcher) { PinnedExploreHelp.getPinnedExplores() }
                if (list.isEmpty()) {
                    Toasters.get().toast(noFavoriteText)
                    stage = AddSectionStage.CHOICE
                } else {
                    favorites = list
                }
            }
            AddSectionStage.SOURCE -> {
                val parts = withContext(IoDispatcher) {
                    AppDbProviders.get().bookSourceDao.flowExplore(enabled = true).first()
                }
                if (parts.isEmpty()) {
                    Toasters.get().toast(exploreEmptyText)
                    stage = AddSectionStage.CHOICE
                } else {
                    sources = parts
                }
            }
            else -> Unit
        }
    }

    // 收藏选中后取书源并带入配置弹窗 (对照原编辑弹窗的收藏选择回调)
    LaunchedEffect(favoriteRequest) {
        val fav = favoriteRequest ?: return@LaunchedEffect
        val source = withContext(IoDispatcher) {
            AppDbProviders.get().bookSourceDao.getBookSource(fav.sourceUrl)
        }
        if (source == null) {
            Toasters.get().toast(noExploreText)
            favoriteRequest = null
            return@LaunchedEffect
        }
        initial = HomeSectionInitialSelection(
            source = source,
            exploreUrl = fav.categoryUrl,
            exploreName = fav.categoryName,
            searchKey = fav.searchKey,
            tagValues = fav.tagValues,
            tagNames = fav.tagNames,
        )
        favoriteRequest = null
        stage = AddSectionStage.CONFIG
    }

    // 书源选中后解析发现分类, 空则 toast; 非空进入分类选择层 (对照原编辑弹窗的书源/分类回调)
    LaunchedEffect(sourceRequest) {
        val part = sourceRequest ?: return@LaunchedEffect
        val source = withContext(IoDispatcher) {
            AppDbProviders.get().bookSourceDao.getBookSource(part.bookSourceUrl)
        }
        if (source == null) {
            sourceRequest = null
            return@LaunchedEffect
        }
        val kinds = withContext(IoDispatcher) {
            runCatching { source.exploreKinds() }.getOrDefault(emptyList())
        }.filter { !it.url.isNullOrBlank() }
        if (kinds.isEmpty()) {
            Toasters.get().toast(noExploreText)
            sourceRequest = null
            return@LaunchedEffect
        }
        pickedSource = source
        categories = kinds
        sourceRequest = null
        stage = AddSectionStage.CATEGORY
    }

    when (stage) {
        AddSectionStage.CHOICE -> {
            AppSelectorDialog(
                onDismissRequest = {
                    if (stage == AddSectionStage.CHOICE) onDismiss()
                },
                title = addSectionText,
                items = listOf(pickFavoriteText, pickExploreText),
                onItemSelected = { index ->
                    stage = if (index == 0) {
                        AddSectionStage.FAVORITE
                    } else {
                        AddSectionStage.SOURCE
                    }
                },
            )
        }
        AddSectionStage.FAVORITE -> {
            favorites?.let { list ->
                HomeSearchPickDialog(
                    title = pickFavoriteText,
                    items = list,
                    label = { "${it.sourceName} · ${it.categoryName}${it.tagSuffix()}" },
                    onDismiss = {
                        favoriteRequest = null
                        stage = AddSectionStage.CHOICE
                    },
                ) { fav ->
                    if (favoriteRequest == null) favoriteRequest = fav
                }
            }
        }
        AddSectionStage.SOURCE -> {
            sources?.let { list ->
                HomeSearchPickDialog(
                    title = selectSourceText,
                    items = list,
                    label = { it.bookSourceName },
                    onDismiss = {
                        sourceRequest = null
                        stage = AddSectionStage.CHOICE
                    },
                ) { part ->
                    if (sourceRequest == null) sourceRequest = part
                }
            }
        }
        AddSectionStage.CATEGORY -> {
            val kinds = categories
            val source = pickedSource
            if (kinds != null && source != null) {
                HomeSearchPickDialog(
                    title = selectCategoryText,
                    items = kinds,
                    label = { it.title },
                    onDismiss = { stage = AddSectionStage.SOURCE },
                ) { kind ->
                    initial = HomeSectionInitialSelection(
                        source = source,
                        exploreUrl = kind.url.orEmpty(),
                        exploreName = kind.title,
                    )
                    stage = AddSectionStage.CONFIG
                }
            }
        }
        AddSectionStage.CONFIG -> {
            initial?.let { selection ->
                HomeSectionEditDialog(
                    tabTitle = tabTitle,
                    editing = null,
                    initial = selection,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}
