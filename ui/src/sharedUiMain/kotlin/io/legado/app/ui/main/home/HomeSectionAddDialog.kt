package io.legado.app.ui.main.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.PinnedExplore
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.compose.component.AppSelectorDialog
import kotlinx.coroutines.launch
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.home_add_pick_explore
import legado.ui.generated.resources.home_add_section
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
    val scope = rememberCoroutineScope()

    val addSectionText = stringResource(Res.string.home_add_section)
    val pickFavoriteText = stringResource(Res.string.home_pick_favorite)
    val pickExploreText = stringResource(Res.string.home_add_pick_explore)
    val selectSourceText = stringResource(Res.string.home_select_source)
    val selectCategoryText = stringResource(Res.string.home_select_category)
    val noExploreText = stringResource(Res.string.home_source_no_explore)

    // 进入列表选择层时拉取候选项 (收藏 / 启用发现的源列表)
    LaunchedEffect(stage) {
        when (stage) {
            AddSectionStage.FAVORITE -> {
                favorites = loadPinnedExplores()
            }
            AddSectionStage.SOURCE -> {
                sources = loadEnabledExploreSources()
            }
            else -> Unit
        }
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
            HomeSearchPickDialog(
                title = pickFavoriteText,
                items = favorites.orEmpty(),
                label = { "${it.sourceName} · ${it.categoryName}${it.tagSuffix()}" },
                onDismiss = { stage = AddSectionStage.CHOICE },
            ) { fav ->
                scope.launch {
                    val source = findBookSource(fav.sourceUrl)
                    if (source == null) {
                        Toasters.get().toast(noExploreText)
                        return@launch
                    }
                    initial = HomeSectionInitialSelection(
                        source = source,
                        exploreUrl = fav.categoryUrl,
                        exploreName = fav.categoryName,
                        searchKey = fav.searchKey,
                        tagValues = fav.tagValues,
                        tagNames = fav.tagNames,
                    )
                    stage = AddSectionStage.CONFIG
                }
            }
        }
        AddSectionStage.SOURCE -> {
            HomeSearchPickDialog(
                title = selectSourceText,
                items = sources.orEmpty(),
                label = { it.bookSourceName },
                onDismiss = { stage = AddSectionStage.CHOICE },
            ) { part ->
                scope.launch {
                    val source = findBookSource(part.bookSourceUrl) ?: return@launch
                    val kinds = resolveExploreKinds(source, noExploreText) ?: return@launch
                    pickedSource = source
                    categories = kinds
                    stage = AddSectionStage.CATEGORY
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
