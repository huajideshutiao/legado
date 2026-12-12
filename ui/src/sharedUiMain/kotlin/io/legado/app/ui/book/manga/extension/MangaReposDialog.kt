package io.legado.app.ui.book.manga.extension

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppDialogScaffold
import io.legado.app.ui.compose.component.AppDialogSizes
import io.legado.app.ui.compose.component.AppTextField
import io.legado.app.ui.compose.theme.AppTheme
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.confirm
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.ic_add
import legado.ui.generated.resources.manga_extension_add_repo
import legado.ui.generated.resources.manga_extension_repo_url
import legado.ui.generated.resources.manga_extension_repos
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** 危险动作色 (删除, 与 MangaExtensionScreen NSFW 角标同源 Arco danger)。 */
private val DangerColor = Color(0xFFF53F3F)

/**
 * 插件仓库管理对话框 (插件管理页标题栏六边形图标入口): 仓库列表 + 删除确认 + 添加弹窗
 * (名称与签名指纹由仓库索引元数据带回)。
 *
 * 仓库地址完整换行显示 (不截断); 添加输入框允许多行 (长地址一眼看全)。
 */
@Composable
fun MangaReposDialog(
    repos: List<MangaRepoItem>,
    onAddRepo: (String) -> Unit,
    onRemoveRepo: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = AppTheme.colors
    val titleRepos = stringResource(Res.string.manga_extension_repos)
    val addText = stringResource(Res.string.add)
    val addRepoText = stringResource(Res.string.manga_extension_add_repo)
    val repoUrlText = stringResource(Res.string.manga_extension_repo_url)
    val deleteText = stringResource(Res.string.delete)
    val confirmText = stringResource(Res.string.confirm)
    val cancelText = stringResource(Res.string.cancel)

    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDeleteUrl by remember { mutableStateOf<String?>(null) }

    AppDialogScaffold(
        onDismissRequest = onDismiss,
        title = titleRepos,
        titleActions = {
            IconButton(onClick = { showAddDialog = true }) {
                Icon(
                    painter = painterResource(Res.drawable.ic_add),
                    contentDescription = addText,
                    tint = colors.primaryText,
                )
            }
        },
        contentPadding = PaddingValues(0.dp),
    ) {
        LazyColumn(Modifier.heightIn(max = AppDialogSizes.textAreaMaxHeight())) {
            items(repos, key = { it.indexUrl }) { repo ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { pendingDeleteUrl = repo.indexUrl }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = repo.name,
                            fontSize = 15.sp,
                            color = colors.primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = repo.indexUrl,
                            fontSize = 12.sp,
                            color = colors.secondaryText,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { pendingDeleteUrl = repo.indexUrl }) {
                        Text(deleteText, color = DangerColor)
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var urlText by remember { mutableStateOf("") }
        val focusRequester = remember { FocusRequester() }
        AppAlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = addRepoText,
            content = {
                AppTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    label = repoUrlText,
                    placeholder = "https://",
                    maxLines = 3,
                    focusRequester = focusRequester,
                    modifier = Modifier.fillMaxWidth(),
                )
                LaunchedEffect(Unit) { focusRequester.requestFocus() }
            },
            okButton = AlertButton(
                text = confirmText,
                enabled = urlText.isNotBlank(),
                onClick = {
                    onAddRepo(urlText.trim())
                    showAddDialog = false
                },
            ),
            cancelButton = AlertButton(text = cancelText) { showAddDialog = false },
        )
    }

    pendingDeleteUrl?.let { indexUrl ->
        AppAlertDialog(
            onDismissRequest = { pendingDeleteUrl = null },
            title = deleteText,
            message = indexUrl,
            okButton = AlertButton(text = deleteText) {
                onRemoveRepo(indexUrl)
            },
            cancelButton = AlertButton(text = cancelText) { pendingDeleteUrl = null },
        )
    }
}
