package io.legado.app.ui.book.bookmark

// I18N KEYS (need to register in ResourceProvider.jvm.kt):
//   "bookmark_content" to "内容",
//   "bookmark_note" to "备注内容"

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.data.entities.Bookmark
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppUnderlineTextField
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.bookmark
import legado.ui.generated.resources.bookmark_content
import legado.ui.generated.resources.bookmark_note
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.ok
import org.jetbrains.compose.resources.stringResource

/**
 * 书签编辑对话框 (KMP 共享, app + desktop 复用)。
 *
 * 对应 app 端 `io.legado.app.ui.book.bookmark.BookmarkDialog`, 但去掉对
 * 原命令式对话框基类(已删除) / Bundle / GSON / appDb 的依赖, 改为纯 @Composable + 回调形式:
 * - 展示章节名 (只读), 编辑书签原文 (bookText) 和备注内容 (content)
 * - 编辑态 (showDelete=true) 露出删除按钮, 调用 [onDelete]
 * - 确认时把修改后的 bookmark (新实例) 通过 [onConfirm] 回传, 调用方负责入库
 *
 * @param bookmark 待编辑的书签 (不被修改, 确认时以 copy 回传)
 * @param showDelete 是否显示删除按钮 (编辑态传 true, 新建态传 false)
 * @param onConfirm 用户点击确定, 参数为更新后的 bookmark
 * @param onDismiss 用户取消 (返回键 / 点击对话框外部 / 取消按钮)
 * @param onDelete 可选的删除回调 (showDelete=true 且非 null 时显示删除按钮)
 */
@Composable
fun BookmarkDialog(
    bookmark: Bookmark,
    showDelete: Boolean = false,
    onConfirm: (Bookmark) -> Unit,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val colors = AppTheme.colors
    val titleText = stringResource(Res.string.bookmark)
    val contentLabel = stringResource(Res.string.bookmark_content)
    val noteLabel = stringResource(Res.string.bookmark_note)
    val deleteText = stringResource(Res.string.delete)
    val cancelText = stringResource(Res.string.cancel)
    val okText = stringResource(Res.string.ok)

    var bookText by remember { mutableStateOf(bookmark.bookText) }
    var content by remember { mutableStateOf(bookmark.content) }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = titleText,
        okButton = AlertButton(
            text = okText,
            dismissOnClick = false,
            onClick = {
                // 回传新实例: 原地改字段后引用不变, 调用方 state 判定未变不重组
                onConfirm(bookmark.copy(bookText = bookText, content = content))
            },
        ),
        cancelButton = AlertButton(text = cancelText),
        neutralButton = if (showDelete && onDelete != null) {
            AlertButton(text = deleteText, dismissOnClick = false, onClick = onDelete)
        } else null,
        content = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = DesignTokens.spacingDefault),
            ) {
                // 章节名 (只读展示, 对齐 app 端原版)
                Text(
                    text = bookmark.chapterName,
                    color = colors.primaryText,
                    fontSize = 16.sp,
                )

                // 可滚动编辑区: 原文 + 备注
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    AppUnderlineTextField(
                        value = bookText,
                        onValueChange = { bookText = it },
                        label = contentLabel,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppUnderlineTextField(
                        value = content,
                        onValueChange = { content = it },
                        label = noteLabel,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
    )
}
