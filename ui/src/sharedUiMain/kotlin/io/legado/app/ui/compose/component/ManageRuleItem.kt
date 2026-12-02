package io.legado.app.ui.compose.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.edit
import legado.ui.generated.resources.ic_edit
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.more_menu
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import sh.calvin.reorderable.ReorderableCollectionItemScope

/**
 * 规则管理列表条目: 勾选框 + 名称 + 启用开关 + 编辑 + 更多菜单。
 *
 * 对照原版 `item_manage_rule.xml`: txt 目录规则、字典规则、替换规则、
 * 书源过滤规则共用同一布局, 内边距水平 [DesignTokens.spacingXs]、
 * 垂直 [DesignTokens.spacingXs]。
 *
 * @param menuItems 更多菜单项 (文案 + 动作), 由调用方按各自可执行的操作集合提供;
 *   点击任一项后菜单自动收起
 * @param extraText 名称下方的补充文案 (目录规则的示例正则), 为空时不占行
 */
@Composable
fun ReorderableCollectionItemScope.ManageRuleItem(
    name: String,
    checked: Boolean,
    enabled: Boolean,
    menuItems: List<Pair<String, () -> Unit>>,
    onToggleSelect: (Boolean) -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDragStopped: () -> Unit,
    modifier: Modifier = Modifier,
    extraText: String? = null,
) {
    val colors = AppTheme.colors
    var showMenu by remember { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .longPressDraggableHandle(onDragStopped = onDragStopped)
            .padding(horizontal = DesignTokens.spacingXs, vertical = DesignTokens.spacingXs),
    ) {
        // 按压整行触发切换选中, 子按钮 (Switch/Edit/More) 自身消费点击不冒泡
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { onToggleSelect(!checked) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppCheckbox(checked = checked, onCheckedChange = onToggleSelect)
            Text(
                text = name,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            AppSwitch(checked = enabled, onCheckedChange = onToggleEnabled)
            Spacer(Modifier.width(DesignTokens.spacingDefault))
            IconButton(onClick = onEdit) {
                Icon(
                    painter = painterResource(Res.drawable.ic_edit),
                    contentDescription = stringResource(Res.string.edit),
                    tint = colors.primaryText,
                )
            }
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_more_vert),
                        contentDescription = stringResource(Res.string.more_menu),
                        tint = colors.primaryText,
                        modifier = Modifier.size(24.dp),
                    )
                }
                AppDropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    menuItems.forEach { (label, action) ->
                        DropdownMenuItem(
                            onClick = {
                                showMenu = false
                                action()
                            },
                        ) {
                            Text(label, color = colors.primaryText)
                        }
                    }
                }
            }
        }
        if (!extraText.isNullOrEmpty()) {
            Text(
                text = extraText,
                color = colors.secondaryText,
                fontSize = 12.sp,
                modifier = Modifier.padding(start = DesignTokens.spacingDefault),
            )
        }
    }
}
