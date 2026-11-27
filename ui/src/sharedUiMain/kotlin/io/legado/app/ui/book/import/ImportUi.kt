package io.legado.app.ui.book.import

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.constant.AppConst
import io.legado.app.constant.dateFormat
import io.legado.app.ui.compose.component.AppCheckbox
import io.legado.app.ui.compose.component.AppMenuCheckbox
import io.legado.app.ui.compose.component.FastScrollLazyVerticalGrid
import io.legado.app.ui.compose.component.rememberResponsiveColumns
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.compose.theme.LocalEInk
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.ConvertUtils
import io.legado.app.model.fileBook.LocalMediaDirType
import io.legado.app.ui.root.ImportStageHost
import org.jetbrains.compose.resources.getString
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.ic_book_has
import legado.ui.generated.resources.ic_folder
import legado.ui.generated.resources.ic_folder_open
import legado.ui.generated.resources.import_media_dir
import legado.ui.generated.resources.explore_style_video
import legado.ui.generated.resources.audio
import legado.ui.generated.resources.book_type_comic
import org.jetbrains.compose.resources.painterResource

/*
 * 下沉所需资源 key 清单 (供 ResourceProvider 各平台 actual 补全)
 *
 * Painter key (drawable):
 *   - ic_folder_open     (上级目录/选择目录图标)
 *   - ic_folder          (子目录图标)
 *   - ic_book_has        (已上架图标)
 *
 * String key (string):
 *   - (ImportUi.kt 内部不直接取 string, 文案由调用方 ImportBookScreen / RemoteBookScreen 传入)
 *
 * L3 不可下沉项: 无 (本文件全为纯 Compose + 共享组件)
 */

// ImportFileItem 接口已下沉 commonMain (ui/book/import/ImportFileItem.kt), 供 RemoteBook (commonMain)
// 实现该接口。sharedUiMain 经 dependsOn(commonMain) 可见本接口, 此处仅保留 Composable 实现。

/**
 * 导入家族(本地/远程)共享骨架：标题栏 + 面包屑 + 2dp 进度条 + 列表 + 底部批量栏。
 * 对照 activity_recycler_with_action_bar 布局结构。
 *
 * 列表按容器可用宽度自动分列 (与发现页/目录界面同款 rememberResponsiveColumns(1):
 * 400dp→1 列, 640dp→2 列, 1000dp→3 列…), 窄屏(≤400dp)单列渲染与原来完全一致。
 */
@Composable
fun ImportScaffold(
    path: String?,
    loading: Boolean,
    emptyVisible: Boolean,
    emptyText: String,
    titleBar: @Composable () -> Unit,
    actionBar: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    listContent: LazyGridScope.() -> Unit,
) {
    val colors = AppTheme.colors
    Column(modifier.fillMaxSize()) {
        titleBar()
        if (path != null) {
            Text(
                text = path,
                color = colors.secondaryText,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DesignTokens.spacingLg, vertical = DesignTokens.spacingDefault),
            )
        }
        ImportRefreshBar(loading)
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            FastScrollLazyVerticalGrid(
                columns = rememberResponsiveColumns(1),
                modifier = Modifier.fillMaxSize(),
            ) {
                listContent()
            }
            if (emptyVisible) {
                Text(
                    text = emptyText,
                    color = colors.secondaryText,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(DesignTokens.spacingLg),
                )
            }
        }
        actionBar()
    }
}

/** 对照 RefreshProgressBar：常驻 2dp 占位，加载中走动画(E-Ink 静态色条)。 */
@Composable
fun ImportRefreshBar(loading: Boolean, modifier: Modifier = Modifier) {
    val colors = AppTheme.colors
    when {
        !loading -> Spacer(modifier.height(2.dp))
        LocalEInk.current -> Box(
            modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(colors.accent),
        )

        else -> LinearProgressIndicator(
            color = colors.accent,
            backgroundColor = Color.Transparent,
            modifier = modifier
                .fillMaxWidth()
                .height(2.dp),
        )
    }
}

/**
 * 文件/目录行，对照 item_import_book：左侧 52dp 槽(目录图标/已上架图标/复选框)，
 * 右侧书名 + 文件简介(类型标签/大小/日期)。复选框不可点，整行点击切换。
 * 行高不固定且无上下留白：常态由 52dp 槽决定，内容更高(大字体)时随内容撑开。
 */
@Composable
fun ImportFileRow(
    name: String,
    isDir: Boolean,
    isUpDir: Boolean,
    checkable: Boolean,
    checked: Boolean,
    onBookShelf: Boolean,
    tag: String,
    size: Long,
    lastModified: Long,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onLongClick = onLongClick, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp)) {
            when {
                isUpDir -> RowIcon(
                    painterResource(Res.drawable.ic_folder_open),
                    Modifier.align(Alignment.Center)
                )

                isDir && onBookShelf -> RowIcon(
                    painterResource(Res.drawable.ic_book_has),
                    Modifier.align(Alignment.Center)
                )

                isDir -> RowIcon(
                    painterResource(Res.drawable.ic_folder),
                    Modifier.align(Alignment.Center)
                )
                checkable -> AppCheckbox(
                    checked = checked,
                    onCheckedChange = null,
                    modifier = Modifier.align(Alignment.Center),
                )

                onBookShelf -> RowIcon(
                    painterResource(Res.drawable.ic_book_has),
                    Modifier.align(Alignment.Center)
                )
            }
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = DesignTokens.spacingXs, end = DesignTokens.spacingLg),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = name,
                color = colors.primaryText,
                fontSize = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!isDir && !isUpDir) {
                Row(
                    Modifier.padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 类型标签复刻 AccentBgTextView：accent 底 4dp 圆角，字色随 accent 亮度
                    Text(
                        text = tag,
                        color = if (ColorUtils.isColorLight(colors.accent.toArgb())) Color.Black else Color.White,
                        fontSize = 14.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .widthIn(max = 50.dp)
                            .clip(DesignTokens.shapeSm)
                            .background(colors.accent)
                            .padding(horizontal = DesignTokens.spacingXs),
                    )
                    // 服务端未给大小时 (size < 0) 不显示大小, 避免误报 0B
                    if (size >= 0) {
                        Text(
                            text = ConvertUtils.formatFileSize(size),
                            color = colors.secondaryText,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(start = DesignTokens.spacingLg),
                        )
                    }
                    // 服务端未给修改时间时 (0) 不显示, 避免写死成 1970
                    if (lastModified > 0) {
                        Text(
                            text = AppConst.dateFormat.format(lastModified),
                            color = colors.secondaryText,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(start = DesignTokens.spacingLg),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RowIcon(painter: Painter, modifier: Modifier) {
    Icon(
        painter = painter,
        contentDescription = null,
        tint = AppTheme.colors.primaryText,
        modifier = modifier.size(24.dp),
    )
}

/** 排序单选菜单项：勾标记 accent 显隐。 */
@Composable
fun ImportSortItem(text: String, checked: Boolean, onClick: () -> Unit) {
    val colors = AppTheme.colors
    DropdownMenuItem(
        onClick = onClick,
    ) {
        Text(text, color = colors.primaryText)
        Spacer(Modifier.weight(1f))
        AppMenuCheckbox(checked = checked)
    }
}

@Composable
fun ImportMenuItem(text: String, onClick: () -> Unit) {
    DropdownMenuItem(
        onClick = onClick,
    ) {
        Text(text, color = AppTheme.colors.primaryText)
    }
}

/**
 * 目录书内容类型三选一 (本地导入页的“导入媒体目录”与远程书籍页的目录导入两个渠道共用)。
 *
 * @return 选定的类型; 用户取消返回 null
 */
internal suspend fun chooseMediaDirType(stages: ImportStageHost): LocalMediaDirType? {
    val selected = stages.choose(
        getString(Res.string.import_media_dir),
        listOf(
            getString(Res.string.explore_style_video),
            getString(Res.string.audio),
            getString(Res.string.book_type_comic),
        ),
    ) ?: return null
    return when (selected) {
        0 -> LocalMediaDirType.video
        1 -> LocalMediaDirType.audio
        else -> LocalMediaDirType.comic
    }
}
