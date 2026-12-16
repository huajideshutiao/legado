package io.legado.app.ui.main.home

import androidx.compose.runtime.Composable

/**
 * 主页栏目新增入口：复用 [HomeSectionEditDialog] 的新建步骤主体 (editing 为空)，
 * 不另起壳体、字段状态或保存生命周期。
 */
@Composable
fun HomeSectionAddDialog(
    tabTitle: String,
    onDismiss: () -> Unit,
) {
    HomeSectionEditDialog(tabTitle = tabTitle, editing = null, onDismiss = onDismiss)
}
