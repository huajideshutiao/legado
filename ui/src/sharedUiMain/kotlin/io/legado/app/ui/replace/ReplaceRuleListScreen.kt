package io.legado.app.ui.replace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.ui.Modifier
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppDropdownMenu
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
import legado.ui.generated.resources.add_replace_rule
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.disable_selection
import legado.ui.generated.resources.draw
import legado.ui.generated.resources.enable_selection
import legado.ui.generated.resources.export_selection
import legado.ui.generated.resources.group_manage
import legado.ui.generated.resources.help
import legado.ui.generated.resources.ic_groups
import legado.ui.generated.resources.import_local
import legado.ui.generated.resources.import_on_line
import legado.ui.generated.resources.menu_action_group
import legado.ui.generated.resources.no_group
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.replace_purify
import legado.ui.generated.resources.replace_purify_search
import legado.ui.generated.resources.selection_to_bottom
import legado.ui.generated.resources.selection_to_top
import legado.ui.generated.resources.sure_del
import legado.ui.generated.resources.to_bottom
import legado.ui.generated.resources.to_top
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * 替换规则列表 Screen (KMP 版, commonMain 共享)。
 *
 * 对照 app 端 `ReplaceRuleActivity.Content` 下沉, 复用 shared/compose/component 的
 * `RuleManageScaffold` 骨架 + 16 个通用组件 (AppTitleBar/AppSearchField/AppDropdownMenu/
 * OverflowMenu/SelectActionBar/AppCheckbox/AppSwitch/dragSelectable 等):
 * - 数据/选中/查询状态由 [viewModel] 持有 (StateFlow), Compose 用 collectAsState 订阅
 * - 路由跳转全部用回调 (onBack/onAddRule/onEditRule/onImportLocal/onImportOnline/
 *   onHelp/onGroupManage/onExport), 不依赖 Activity/Intent
 * - 字符串走 [rememberString](key), app 端 getIdentifier 命中 R.string, desktop 返回 key 本身
 * - 图标走 [rememberPainter](key), app 端命中 R.drawable, desktop 未注册返回 Help 占位
 * - 删除确认用 [AppAlertDialog] (替代 app 端 alert 扩展, commonMain 无 android.app.AlertDialog 依赖)
 *
 * @param onExport 选中项导出回调, 宿主端交共享导出分发框 (上传 URL / 保存到文件)
 */
@Composable
fun ReplaceRuleListScreen(
    viewModel: ReplaceRuleListViewModel,
    onBack: () -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (Long) -> Unit,
    onImportLocal: () -> Unit,
    onImportOnline: () -> Unit,
    onHelp: () -> Unit,
    onGroupManage: () -> Unit,
    onExport: (List<ReplaceRule>) -> Unit,
) {
    val rules by viewModel.rules.collectAsState()
    val groups by viewModel.groups.collectAsState()
    val selected by viewModel.selected.collectAsState()
    val query by viewModel.query.collectAsState()
    val listState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    // 搜索框文本: 仅承载关键词语义, 分组筛选通过下拉单独触发并清空关键词
    var searchKey by remember { mutableStateOf("") }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val pendingDeleteRule = remember { mutableStateOf<ReplaceRule?>(null) }

    // 当 query 被下拉切到非 Keyword 时, 同步清空搜索框文本 (避免显示与实际查询不一致)
    LaunchedEffect(query) {
        if (query !is ReplaceQuery.Keyword) searchKey = ""
    }

    RuleManageScaffold(
        items = rules,
        itemKey = { it.id },
        onMove = { from, to ->
            // 即时交换 _rules state 供 UI 显示, 松手落库由 item 的 longPressDraggableHandle 触发
            viewModel.moveItem(from, to)
        },
        listState = listState,
        titleBar = {
            AppTitleBar(
                title = stringResource(Res.string.replace_purify),
                onBack = onBack,
                titleContent = {
                    AppSearchField(
                        value = searchKey,
                        onValueChange = { key ->
                            searchKey = key
                            viewModel.setQuery(
                                if (key.isBlank()) ReplaceQuery.All else ReplaceQuery.Keyword(key)
                            )
                        },
                        hint = stringResource(Res.string.replace_purify_search),
                    )
                },
                actions = { ReplaceRuleActions(viewModel, groups, onAddRule, onImportLocal, onImportOnline, onHelp, onGroupManage) },
            )
        },
        listModifier = Modifier.dragSelectable(
            listState = listState,
            autoScrollScope = scope,
            isSelected = { index -> rules.getOrNull(index)?.let { selected.contains(it.id) } ?: false },
            onSelectedChanged = { index, sel ->
                rules.getOrNull(index)?.let { viewModel.toggleSelected(it.id, sel) }
            },
        ),
        actionBar = {
            SelectActionBar(
                selectCount = selected.size,
                allCount = rules.size,
                onSelectAll = { viewModel.selectAll(it) },
                onRevertSelection = { viewModel.revertSelection() },
                mainActionText = stringResource(Res.string.delete),
                onMainAction = { showDeleteConfirm = true },
                actions = listOf(
                    SelectAction(stringResource(Res.string.enable_selection)) {
                        viewModel.enableSelection(true)
                    },
                    SelectAction(stringResource(Res.string.disable_selection)) {
                        viewModel.enableSelection(false)
                    },
                    SelectAction(stringResource(Res.string.selection_to_top)) {
                        viewModel.topSelect(viewModel.selection())
                    },
                    SelectAction(stringResource(Res.string.selection_to_bottom)) {
                        viewModel.bottomSelect(viewModel.selection())
                    },
                    SelectAction(stringResource(Res.string.export_selection)) {
                        onExport(viewModel.selection())
                    },
                ),
            )
        },
    ) { item ->
        ManageRuleItem(
            name = item.getDisplayNameGroup(),
            checked = selected.contains(item.id),
            enabled = item.isEnabled,
            menuItems = listOf(
                stringResource(Res.string.to_top) to { viewModel.toTop(item) },
                stringResource(Res.string.to_bottom) to { viewModel.toBottom(item) },
                stringResource(Res.string.delete) to { pendingDeleteRule.value = item },
            ),
            onToggleSelect = { viewModel.toggleSelected(item.id, it) },
            onToggleEnabled = { viewModel.update(item.copy(isEnabled = it)) },
            onEdit = { onEditRule(item.id) },
            onDragStopped = { viewModel.persistOrder() },
        )
    }

    // 批量删除确认
    if (showDeleteConfirm) {
        AppAlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = stringResource(Res.string.draw),
            message = stringResource(Res.string.sure_del),
            okButton = AlertButton(stringResource(Res.string.ok)) {
                viewModel.deleteSelection()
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
                viewModel.delete(rule)
            },
            cancelButton = AlertButton(stringResource(Res.string.cancel)) {},
        )
    }
}

/**
 * 顶部右侧操作区: 分组筛选下拉 (分组管理/未分组/各分组) + 溢出菜单
 * (新增/本地导入/在线导入/帮助)。
 *
 * 注: 分组筛选用 ic_groups 图标, desktop jvmMain 未注册该 key 会 fallback 到 Help 占位图标,
 * app 端 getIdentifier 命中 R.drawable.ic_groups 正常显示。
 */
@Composable
private fun ReplaceRuleActions(
    viewModel: ReplaceRuleListViewModel,
    groups: List<String>,
    onAddRule: () -> Unit,
    onImportLocal: () -> Unit,
    onImportOnline: () -> Unit,
    onHelp: () -> Unit,
    onGroupManage: () -> Unit,
) {
    val colors = AppTheme.colors
    var showGroup by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { showGroup = true }) {
            Icon(
                painter = painterResource(Res.drawable.ic_groups),
                contentDescription = stringResource(Res.string.menu_action_group),
                tint = colors.primaryText,
            )
        }
        AppDropdownMenu(expanded = showGroup, onDismissRequest = { showGroup = false }) {
            DropdownMenuItem(
                onClick = { showGroup = false; onGroupManage() },
            ) {
                Text(stringResource(Res.string.group_manage), color = colors.primaryText)
            }
            DropdownMenuItem(
                onClick = {
                    showGroup = false
                    viewModel.setQuery(ReplaceQuery.NoGroup)
                },
            ) {
                Text(stringResource(Res.string.no_group), color = colors.primaryText)
            }
            groups.forEach { group ->
                DropdownMenuItem(
                    onClick = {
                        showGroup = false
                        viewModel.setQuery(ReplaceQuery.Group(group))
                    },
                ) {
                    Text(group, color = colors.primaryText)
                }
            }
        }
    }
    OverflowMenu { dismiss ->
        DropdownMenuItem(
            onClick = {
                dismiss()
                onAddRule()
            },
        ) {
            Text(stringResource(Res.string.add_replace_rule), color = colors.primaryText)
        }
        DropdownMenuItem(
            onClick = {
                dismiss()
                onImportLocal()
            },
        ) {
            Text(stringResource(Res.string.import_local), color = colors.primaryText)
        }
        DropdownMenuItem(
            onClick = {
                dismiss()
                onImportOnline()
            },
        ) {
            Text(stringResource(Res.string.import_on_line), color = colors.primaryText)
        }
        DropdownMenuItem(
            onClick = {
                dismiss()
                onHelp()
            },
        ) {
            Text(stringResource(Res.string.help), color = colors.primaryText)
        }
    }
}

