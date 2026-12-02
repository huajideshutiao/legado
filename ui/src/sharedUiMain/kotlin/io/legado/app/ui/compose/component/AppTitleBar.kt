package io.legado.app.ui.compose.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.ui.compose.platform.platformStatusBarPadding
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.compose.theme.LocalEInk
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.back
import legado.ui.generated.resources.clear
import legado.ui.generated.resources.delete_tag
import legado.ui.generated.resources.ic_arrow_back
import legado.ui.generated.resources.ic_baseline_close
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.ic_search
import legado.ui.generated.resources.more_menu
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Compose 版顶部标题栏，复刻 View TitleBar 视觉：
 * 背景取值(EInk 白底+底部分割线 / 有壁纸透明 / 否则 backgroundColor)、
 * 标题 20sp、返回箭头、右侧菜单区、状态栏沉浸 padding。
 *
 * @param titleContent 覆盖标题区(如搜索框)；为空则显示 [title] 文本。
 * @param subtitle 标题下方小字 (对照原 TitleBar.subtitle, 如 WebView 页的书源名); 空则不显示。
 */
@Composable
fun AppTitleBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    titleContent: (@Composable RowScope.() -> Unit)? = null,
    /** 标题区点击 (非空时标题可点); 对照原阅读页/视频页点标题进详情。
     *  必须排在 [actions] 之前: 尾随 lambda 绑定最后一个参数, 排在最后会把既有
     *  `AppTitleBar(...) { ... }` 调用点的 lambda 改绑到本参数。 */
    onTitleClick: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = AppTheme.colors
    val eInk = LocalEInk.current
    Box(
        // 不涂背景, 颜色由页面容器/壁纸层统一管; 背景先铺满 (含状态栏区) 的职责同层移交,
        // 内容推到状态栏之下; eInk 不避让
        modifier
            .fillMaxWidth()
            .then(if (eInk) Modifier else Modifier.platformStatusBarPadding()),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = DesignTokens.viewHeightMax),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    painter = painterResource(Res.drawable.ic_arrow_back),
                    contentDescription = stringResource(Res.string.back),
                    tint = colors.primaryText,
                )
            }
            // 标题容器: 给了标题点击且未用自定义标题槽时整栏高可点 (对照原版 Toolbar
            // 整体可点), 无按压反馈, 与阅读/漫画/音频/视频页顶栏手感一致
            Row(
                Modifier
                    .weight(1f)
                    .then(
                        if (onTitleClick != null && titleContent == null) {
                            Modifier
                                .heightIn(min = DesignTokens.viewHeightMax)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = onTitleClick,
                                )
                        } else {
                            Modifier
                        }
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (titleContent != null) {
                    titleContent()
                } else if (subtitle.isNullOrBlank()) {
                    Text(
                        text = title,
                        color = colors.primaryText,
                        fontSize = 20.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Column {
                        Text(
                            text = title,
                            color = colors.primaryText,
                            fontSize = 20.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subtitle,
                            color = colors.secondaryText,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            actions()
        }
        if (eInk) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(colors.secondaryText.copy(alpha = 0.4f))
                    .align(Alignment.BottomStart),
            )
        }
    }
}

/**
 * 复刻 view_search：圆角描边(bg_searchview: transparent10 填充/描边 + 8dp 圆角) + 搜索图标 + 输入框，
 * 供 TitleBar 的 titleContent 槽承载搜索语义(替代 SearchView)。
 *
 * @param textFieldModifier 挂在内部输入框上(focusRequester/onFocusChanged)。
 * @param onSearch 非空时启用 IME 搜索键并回调(对齐 onQueryTextSubmit)。
 */
@Composable
fun AppSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    textFieldModifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null,
    /** 已选搜索标签: 以特殊块显示在输入框内, 不进入文本值。 */
    tags: List<String> = emptyList(),
    onRemoveTag: (Int) -> Unit = {},
    /** 物理键盘退格删除最后一个标签; 软键盘不产生可拦截事件。 */
    onBackspaceTag: () -> Unit = {},
) {
    val colors = AppTheme.colors
    // transparent10: light #10000000 / dark #10ffffff
    val fillStroke = if (colors.isDark) Color(0x10ffffff) else Color(0x10000000)
    Row(
        modifier
            .fillMaxWidth()
            .padding(end = DesignTokens.spacingDefault)
            .height(DesignTokens.viewHeightDefault)
            .clip(DesignTokens.shapeDefault)
            .border(DesignTokens.strokeHairline, fillStroke, DesignTokens.shapeDefault)
            .background(fillStroke)
            .padding(horizontal = DesignTokens.spacingDefault),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(Res.drawable.ic_search),
            contentDescription = null,
            tint = colors.secondaryText,
            modifier = Modifier.size(18.dp),
        )
        Row(
            Modifier
                .weight(1f)
                .padding(start = DesignTokens.spacingDefault),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (tags.isNotEmpty()) {
                Row(
                    Modifier
                        .weight(1f, fill = false)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tags.forEachIndexed { index, tag ->
                        SearchTagChip(tag) { onRemoveTag(index) }
                    }
                }
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && tags.isEmpty()) {
                    Text(hint, color = colors.secondaryText, fontSize = 14.sp, maxLines = 1)
                }
                // 保留 BasicTextField: 外层 Row 已自绘圆角描边/背景/搜索图标/清除按钮,
                // AppTextField 自带下划线/浮动 label 语义不符
                val state = rememberSyncedTextFieldState(value, onValueChange)
                BasicTextField(
                    state = state,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    textStyle = TextStyle(color = colors.primaryText, fontSize = 16.sp),
                    cursorBrush = SolidColor(colors.accent),
                    keyboardOptions = if (onSearch != null) {
                        KeyboardOptions(imeAction = ImeAction.Search)
                    } else {
                        KeyboardOptions.Default
                    },
                    // 新版 onKeyboardAction 不区分 ImeAction (仅给 performDefaultAction);
                    // 字段已配置 imeAction=Search, 触发即等价旧 onSearch 回调
                    onKeyboardAction = if (onSearch != null) {
                        { onSearch() }
                    } else {
                        null
                    },
                    modifier = textFieldModifier
                        .fillMaxWidth()
                        .singleLineVerticalKeyGuard(true)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown &&
                                event.key == Key.Backspace &&
                                value.isEmpty() && tags.isNotEmpty()
                            ) {
                                onBackspaceTag()
                                true
                            } else false
                        },
                )
            }
        }
        if (value.isNotEmpty()) {
            IconButton(onClick = { onValueChange("") }, modifier = Modifier.size(24.dp)) {
                Icon(
                    painter = painterResource(Res.drawable.ic_baseline_close),
                    contentDescription = stringResource(Res.string.clear),
                    tint = colors.secondaryText,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** 输入框内的已选标签块: 显示名 + 删除按钮, 点击不改变输入文本。 */
@Composable
private fun SearchTagChip(text: String, onRemove: () -> Unit) {
    val colors = AppTheme.colors
    val fill = if (colors.isDark) Color(0x20ffffff) else Color(0x14000000)
    Row(
        Modifier
            .padding(end = 4.dp)
            .clip(DesignTokens.shapeDefault)
            .background(fill)
            .padding(start = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            color = colors.primaryText,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 120.dp),
        )
        Icon(
            painter = painterResource(Res.drawable.ic_baseline_close),
            contentDescription = stringResource(Res.string.delete_tag, text),
            tint = colors.secondaryText,
            modifier = Modifier
                .size(18.dp)
                .clip(DesignTokens.shapeDefault)
                .clickable(onClick = onRemove),
        )
    }
}

/** TitleBar 溢出菜单：竖点图标 + 展开的 DropdownMenu，项由调用方填充。
 *
 *  @param onExpandedChange 展开/收起状态回调 (供调用方感知弹层遮挡, 如桌面端 airspace 窗口)
 */
@Composable
fun OverflowMenu(
    modifier: Modifier = Modifier,
    onExpandedChange: (Boolean) -> Unit = {},
    content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
) {
    val colors = AppTheme.colors
    var expanded by remember { mutableStateOf(false) }
    // 只保留手动回调, 不挂 LaunchedEffect(expanded): 否则每次开合回调两次且首帧误报 false
    Box(modifier) {
        IconButton(onClick = {
            expanded = true
            onExpandedChange(true)
        }) {
            Icon(
                painter = painterResource(Res.drawable.ic_more_vert),
                contentDescription = stringResource(Res.string.more_menu),
                tint = colors.primaryText,
            )
        }
        AppDropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                expanded = false
                onExpandedChange(false)
            },
        ) {
            content {
                expanded = false
                onExpandedChange(false)
            }
        }
    }
}
