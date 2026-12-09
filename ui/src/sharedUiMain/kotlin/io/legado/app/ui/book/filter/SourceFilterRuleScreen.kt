package io.legado.app.ui.book.filter

import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.legado.app.data.entities.SourceFilterRule
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppSearchField
import io.legado.app.ui.compose.component.AppTitleBar
import io.legado.app.ui.compose.component.ManageRuleItem
import io.legado.app.ui.compose.component.OverflowMenu
import io.legado.app.ui.compose.component.RuleManageScaffold
import io.legado.app.ui.compose.component.SelectAction
import io.legado.app.ui.compose.component.SelectActionBar
import io.legado.app.ui.compose.component.dragSelectable
import io.legado.app.ui.compose.theme.AppTheme
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.disable_selection
import legado.ui.generated.resources.draw
import legado.ui.generated.resources.enable_selection
import legado.ui.generated.resources.export_selection
import legado.ui.generated.resources.help
import legado.ui.generated.resources.ic_add
import legado.ui.generated.resources.import_local
import legado.ui.generated.resources.import_on_line
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.search
import legado.ui.generated.resources.selection_to_bottom
import legado.ui.generated.resources.selection_to_top
import legado.ui.generated.resources.source_filter_rule
import legado.ui.generated.resources.sure_del
import legado.ui.generated.resources.to_bottom
import legado.ui.generated.resources.to_top
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * 筛选规则管理页状态。页面复用 [RuleManageScaffold] 与 [SelectActionBar]，
 * 通过 [SourceFilterRuleUiActions] 处理交互，批量与单条删除使用 [AppAlertDialog] 确认。
 */
data class SourceFilterRuleUiState(
    val rules: List<SourceFilterRule> = emptyList(),
    val selected: Set<String> = emptySet(),
    val searchKey: String = "",
)

/**
 * 筛选规则管理页交互，由路由桥接状态更新、数据操作与弹窗。
 * [onDeleteSelection]、[onDeleteRule] 仅在用户确认删除后调用。
 */
interface SourceFilterRuleUiActions {
    /** 返回上一页 */
    fun onBack()

    /** 搜索框输入回调, 宿主据此更新 searchKey state 并重启数据流订阅 */
    fun onSearchKeyChange(key: String)

    /** 列表项勾选/取消勾选 */
    fun onToggleSelected(item: SourceFilterRule, checked: Boolean)

    /** 全选/取消全选 */
    fun onSelectAll(all: Boolean)

    /** 反选 */
    fun onRevertSelection()

    /** 拖拽换位 (即时 state 交换由调用方负责) */
    fun onMoveItem(from: Int, to: Int)

    /** 松手落库, 持久化当前顺序 */
    fun onPersistOrder()

    /** 批量删除选中项 (确认对话框 OK 后调用) */
    fun onDeleteSelection()

    /** 单条删除 (确认对话框 OK 后调用) */
    fun onDeleteRule(rule: SourceFilterRule)

    /** 启用选中项 */
    fun onEnableSelection()

    /** 禁用选中项 */
    fun onDisableSelection()

    /** 置顶选中项 */
    fun onTopSelect()

    /** 置底选中项 */
    fun onBottomSelect()

    /** 导出选中项 (宿主端负责文件保存) */
    fun onExportSelection()

    /** 编辑规则 */
    fun onEditRule(rule: SourceFilterRule)

    /** 单项置顶 */
    fun onToTop(rule: SourceFilterRule)

    /** 单项置底 */
    fun onToBottom(rule: SourceFilterRule)

    /** 单项启用开关切换 */
    fun onToggleEnabled(rule: SourceFilterRule, enabled: Boolean)

    /** 新增规则 (弹出编辑对话框) */
    fun onAddRule()

    /** 本地导入 */
    fun onImportLocal()

    /** 在线导入 */
    fun onImportOnline()

    /** 打开筛选规则帮助 */
    fun onHelp()
}

@Composable
fun SourceFilterRuleScreen(
    state: SourceFilterRuleUiState,
    actions: SourceFilterRuleUiActions,
) {
    val rules = state.rules
    val selected = state.selected
    val listState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    // 批量删除与单条删除的确认状态由本页面持有
    var showDeleteSelectionConfirm by remember { mutableStateOf(false) }
    val pendingDeleteRule = remember { mutableStateOf<SourceFilterRule?>(null) }

    RuleManageScaffold(
        items = rules,
        itemKey = { it.id },
        onMove = { from, to -> actions.onMoveItem(from, to) },
        listState = listState,
        titleBar = {
            AppTitleBar(
                title = stringResource(Res.string.source_filter_rule),
                onBack = { actions.onBack() },
                titleContent = {
                    AppSearchField(
                        value = state.searchKey,
                        onValueChange = { actions.onSearchKeyChange(it) },
                        hint = stringResource(Res.string.search),
                    )
                },
                actions = { SourceFilterRuleActions(actions) },
            )
        },
        listModifier = Modifier.dragSelectable(
            listState = listState,
            autoScrollScope = scope,
            isSelected = { index -> rules.getOrNull(index)?.let { selected.contains(it.id) } ?: false },
            onSelectedChanged = { index, sel ->
                rules.getOrNull(index)?.let { actions.onToggleSelected(it, sel) }
            },
        ),
        actionBar = {
            SelectActionBar(
                selectCount = selected.size,
                allCount = rules.size,
                onSelectAll = { actions.onSelectAll(it) },
                onRevertSelection = { actions.onRevertSelection() },
                mainActionText = stringResource(Res.string.delete),
                onMainAction = { showDeleteSelectionConfirm = true },
                actions = listOf(
                    SelectAction(stringResource(Res.string.enable_selection)) {
                        actions.onEnableSelection()
                    },
                    SelectAction(stringResource(Res.string.disable_selection)) {
                        actions.onDisableSelection()
                    },
                    SelectAction(stringResource(Res.string.selection_to_top)) {
                        actions.onTopSelect()
                    },
                    SelectAction(stringResource(Res.string.selection_to_bottom)) {
                        actions.onBottomSelect()
                    },
                    SelectAction(stringResource(Res.string.export_selection)) {
                        actions.onExportSelection()
                    },
                ),
            )
        },
    ) { item ->
        ManageRuleItem(
            name = item.name.ifEmpty { item.pattern },
            checked = selected.contains(item.id),
            enabled = item.enabled,
            menuItems = listOf(
                stringResource(Res.string.to_top) to { actions.onToTop(item) },
                stringResource(Res.string.to_bottom) to { actions.onToBottom(item) },
                stringResource(Res.string.delete) to { pendingDeleteRule.value = item },
            ),
            onToggleSelect = { actions.onToggleSelected(item, it) },
            onToggleEnabled = { actions.onToggleEnabled(item, it) },
            onEdit = { actions.onEditRule(item) },
            onDragStopped = { actions.onPersistOrder() },
        )
    }

    // 批量删除确认
    if (showDeleteSelectionConfirm) {
        AppAlertDialog(
            onDismissRequest = { showDeleteSelectionConfirm = false },
            title = stringResource(Res.string.draw),
            message = stringResource(Res.string.sure_del),
            okButton = AlertButton(stringResource(Res.string.ok)) {
                actions.onDeleteSelection()
            },
            cancelButton = AlertButton(stringResource(Res.string.cancel)) {},
        )
    }
    // 单条删除确认
    pendingDeleteRule.value?.let { rule ->
        AppAlertDialog(
            onDismissRequest = { pendingDeleteRule.value = null },
            title = stringResource(Res.string.draw),
            message = stringResource(Res.string.sure_del) + "\n" + rule.name,
            okButton = AlertButton(stringResource(Res.string.ok)) {
                actions.onDeleteRule(rule)
            },
            cancelButton = AlertButton(stringResource(Res.string.cancel)) {},
        )
    }
}

/** 顶部右侧操作区: 新增按钮 + 溢出菜单 (本地导入/在线导入/帮助)。 */
@Composable
private fun SourceFilterRuleActions(actions: SourceFilterRuleUiActions) {
    val colors = AppTheme.colors
    IconButton(onClick = { actions.onAddRule() }) {
        Icon(
            painter = painterResource(Res.drawable.ic_add),
            contentDescription = stringResource(Res.string.add),
            tint = colors.primaryText,
        )
    }
    OverflowMenu { dismiss ->
        DropdownMenuItem(onClick = {
            dismiss()
            actions.onImportLocal()
        }) {
            Text(stringResource(Res.string.import_local), color = colors.primaryText)
        }
        DropdownMenuItem(onClick = {
            dismiss()
            actions.onImportOnline()
        }) {
            Text(stringResource(Res.string.import_on_line), color = colors.primaryText)
        }
        DropdownMenuItem(onClick = {
            dismiss()
            actions.onHelp()
        }) {
            Text(stringResource(Res.string.help), color = colors.primaryText)
        }
    }
}

