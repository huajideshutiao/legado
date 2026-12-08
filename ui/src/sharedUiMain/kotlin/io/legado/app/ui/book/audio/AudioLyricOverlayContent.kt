package io.legado.app.ui.book.audio

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.constant.EventBus
import io.legado.app.constant.Status
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.audio.AudioLyricOverlay
import io.legado.app.model.audio.LyricOverlayStyle
import io.legado.app.model.audio.LyricOverlayDisplayMode
import io.legado.app.model.audio.nextLineText
import io.legado.app.model.audio.resolve
import io.legado.app.ui.compose.component.AppDialogSurface
import io.legado.app.ui.compose.component.AppDropdownField
import io.legado.app.ui.compose.component.AppSlider
import io.legado.app.ui.compose.component.AppSwitchRow
import io.legado.app.ui.compose.component.DialogTitleBar
import io.legado.app.ui.compose.platform.rememberPainter
import io.legado.app.ui.compose.platform.rememberString
import io.legado.app.ui.compose.preference.ColorPickerDialog
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.utils.FlowBus
import kotlinx.coroutines.flow.collect

/**
 * 桌面歌词浮窗内容 (Android 悬浮窗 / 桌面独立窗口共用)。
 *
 * 计时只有 [rememberLrcIndex] 一份: 暂停停当前行, 恢复按引擎位置重锚, 隐藏由宿主
 * 卸载组合实现"停推进"。文本排版交给 Compose 的现成行布局 (长句在可用宽度内折行)。
 *
 * 三种显示模式只解析歌词条目的 `LrcLine.text`: 原文和翻译直接用完整文本 (与歌词控件同一份),
 * 只显示原文取 `\n` 前第一段, 优先显示翻译取 `\n` 后全部内容并在缺译文时回原文. 空串照常占一行.
 * 开启下一句时次行显示下一句按同一模式解析的文本; 当前行未开始或末句时不显示次行,
 * 有时间的空白歌词仍占次行.
 * 时间轴存在时不显示"暂无同步歌词".
 *
 * @param onClose 关闭浮窗 (只关浮窗, 不动播放会话)
 * @param onOpenStyle 打开歌词外观设置 (由宿主决定设置卡片的窗口承载)
 * @param dragModifier 宿主注入的拖动手势 (Android 更新窗口坐标 / 桌面沿用标题栏拖动)
 * @param modifier 宿主注入的外框 (桌面按内容测量高度用 fillMaxWidth)
 */
@Composable
fun AudioLyricOverlayContent(
    onClose: () -> Unit,
    onOpenStyle: () -> Unit,
    dragModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
) {
    val style by AudioLyricOverlay.style.collectAsState()
    val lrc by AudioPlayShared.durLrc.collectAsState()
    var status by remember { mutableStateOf(AudioPlayShared.status) }
    var speed by remember { mutableStateOf(AudioPlayShared.playSpeed) }
    var chapterTitle by remember { mutableStateOf(AudioPlayShared.durChapter?.title) }
    LaunchedEffect(Unit) {
        FlowBus.withSticky(EventBus.AUDIO_STATE).collect { value ->
            if (value is Int) status = value
        }
    }
    LaunchedEffect(Unit) {
        FlowBus.withSticky(EventBus.AUDIO_SPEED).collect { value ->
            if (value is Float) speed = value
        }
    }
    LaunchedEffect(Unit) {
        FlowBus.withSticky(EventBus.AUDIO_SUB_TITLE).collect { value ->
            if (value is String) chapterTitle = value
        }
    }
    val index = rememberLrcIndex(
        lrcData = lrc,
        isPlaying = status == Status.PLAY,
        playSpeed = speed,
    )
    val line = lrc?.lines?.getOrNull(index)
    val text = style.displayMode.resolve(line?.text)
    val hasTimeline = lrc?.hasTimeline == true
    val title = chapterTitle?.takeIf { it.isNotBlank() } ?: AudioPlayShared.book?.name.orEmpty()
    val noSyncText = rememberString("audio_lyric_overlay_no_sync")
    val lines = if (hasTimeline) {
        listOfNotNull(text, lrc.nextLineText(style, index))
    } else {
        if (title.isBlank()) listOf(noSyncText) else listOf(title, noSyncText)
    }
    val textColor = Color(style.textColorArgb)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(dragModifier)
            .background(
                color = Color.Black.copy(alpha = style.backgroundAlphaPercent / 100f),
                shape = RoundedCornerShape(8.dp),
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = OverlayIconButtonSize),
            verticalArrangement = Arrangement.Center,
        ) {
            lines.forEachIndexed { lineIndex, text ->
                BasicText(
                    text = text,
                    style = TextStyle(
                        color = if (lineIndex == 0) textColor else textColor.copy(alpha = 0.7f),
                        fontSize = style.fontSizeSp.sp,
                        fontWeight = if (lineIndex == 0) FontWeight.SemiBold else FontWeight.Normal,
                        textAlign = TextAlign.Start,
                    ),
                )
            }
        }
        Column(
            modifier = Modifier.align(Alignment.TopEnd),
            horizontalAlignment = Alignment.End,
        ) {
            OverlayIconButton(
                iconKey = "ic_baseline_close",
                description = rememberString("close"),
                tint = textColor,
                onClick = onClose,
            )
            OverlayIconButton(
                iconKey = "ic_cfg_theme",
                description = rememberString("audio_lyric_overlay_style"),
                tint = textColor,
                onClick = onOpenStyle,
            )
        }
    }
}

/** 浮窗右上角竖排图标按钮: 关闭在上, 外观在下 (主题默认控件高度; 点击区不向拖动区域外扩张)。 */
private val OverlayIconButtonSize: Dp = DesignTokens.viewHeightDefault

@Composable
private fun OverlayIconButton(
    iconKey: String,
    description: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(OverlayIconButtonSize)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = rememberPainter(iconKey),
            contentDescription = description,
            modifier = Modifier.size(14.dp),
            colorFilter = ColorFilter.tint(tint),
            contentScale = ContentScale.Fit,
        )
    }
}

/** 桌面外观设置窗口的卡片内容: 与 Android 对话框同一套标题栏 + 面板, 尺寸由宿主窗口给定。 */
@Composable
fun AudioLyricOverlayStyleCard(onClose: () -> Unit) {
    AppDialogSurface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            DialogTitleBar(
                title = rememberString("audio_lyric_overlay_style"),
                onBack = onClose,
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(DesignTokens.spacingDefault),
            ) {
                AudioLyricOverlayStylePanel()
            }
        }
    }
}

/** 歌词外观控件: 显示内容/下一句/宽度/字号/背景不透明度/文字颜色, 改动即时作用于浮窗。 */
@Composable
internal fun AudioLyricOverlayStylePanel(
    showWidth: Boolean = true,
    showVisualStyle: Boolean = true,
    note: String? = null,
) {
    val style by AudioLyricOverlay.style.collectAsState()
    var showColorDialog by remember { mutableStateOf(false) }
    val apply: (LyricOverlayStyle) -> Unit = { next ->
        AudioLyricOverlay.updateStyle { _ -> next }
    }
    Column(Modifier.fillMaxWidth()) {
        AppDropdownField(
            options = listOf(
                rememberString("audio_lyric_overlay_bilingual"),
                rememberString("audio_lyric_overlay_original_only"),
                rememberString("audio_lyric_overlay_translation_preferred"),
            ),
            selectedIndex = when (style.displayMode) {
                LyricOverlayDisplayMode.BILINGUAL -> 0
                LyricOverlayDisplayMode.ORIGINAL_ONLY -> 1
                LyricOverlayDisplayMode.TRANSLATION_PREFERRED -> 2
            },
            onSelect = { index ->
                val mode = when (index) {
                    0 -> LyricOverlayDisplayMode.BILINGUAL
                    1 -> LyricOverlayDisplayMode.ORIGINAL_ONLY
                    else -> LyricOverlayDisplayMode.TRANSLATION_PREFERRED
                }
                apply(style.copy(displayMode = mode))
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(DesignTokens.spacingDefault),
            label = rememberString("audio_lyric_overlay_text_mode"),
            labelFontSize = 15.sp,
        )
        if (showVisualStyle) {
            AppSwitchRow(
                label = rememberString("audio_lyric_overlay_show_next_line"),
                checked = style.showNextLine,
                onCheckedChange = { apply(style.copy(showNextLine = it)) },
            )
        }
        if (showWidth) {
            LyricOverlaySlider(
                label = { rememberString("audio_lyric_overlay_width", it) },
                value = style.widthDp,
                min = LyricOverlayStyle.MIN_WIDTH_DP,
                max = LyricOverlayStyle.MAX_WIDTH_DP,
                onValueChangeFinished = { apply(style.copy(widthDp = it)) },
            )
        }
        if (showVisualStyle) {
            LyricOverlaySlider(
                label = { rememberString("audio_lyric_overlay_font_size", it) },
                value = style.fontSizeSp,
                min = LyricOverlayStyle.MIN_FONT_SIZE_SP,
                max = LyricOverlayStyle.MAX_FONT_SIZE_SP,
                onValueChangeFinished = { apply(style.copy(fontSizeSp = it)) },
            )
            LyricOverlaySlider(
                label = { rememberString("audio_lyric_overlay_background_alpha", it) },
                value = style.backgroundAlphaPercent,
                min = LyricOverlayStyle.MIN_BACKGROUND_ALPHA_PERCENT,
                max = 100,
                onValueChangeFinished = { apply(style.copy(backgroundAlphaPercent = it)) },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        showColorDialog = true
                    }
                    .padding(DesignTokens.spacingDefault),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = rememberString("audio_lyric_overlay_text_color"),
                    color = AppTheme.colors.primaryText,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color(style.textColorArgb))
                        .border(DesignTokens.strokeThin, AppTheme.colors.secondaryText, CircleShape),
                )
            }
        }
        if (note != null) {
            Text(
                text = note,
                color = AppTheme.colors.secondaryText,
                modifier = Modifier.padding(DesignTokens.spacingDefault),
            )
        }
    }
    if (showVisualStyle && showColorDialog) {
        ColorPickerDialog(
            initColor = style.textColorArgb,
            title = rememberString("audio_lyric_overlay_text_color"),
            onDismissRequest = { showColorDialog = false },
            onConfirm = { picked ->
                apply(style.copy(textColorArgb = picked))
                showColorDialog = false
            },
            showAlphaSlider = false,
        )
    }
}

@Composable
private fun LyricOverlaySlider(
    label: @Composable (Int) -> String,
    value: Int,
    min: Int,
    max: Int,
    onValueChangeFinished: (Int) -> Unit,
) {
    var dragValue by remember(value) { mutableStateOf<Int?>(null) }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = DesignTokens.spacingDefault),
    ) {
        Text(
            text = label(dragValue ?: value),
            color = AppTheme.colors.primaryText,
            fontSize = 15.sp,
        )
        AppSlider(
            value = value,
            min = min,
            max = max,
            onValueChange = { dragValue = it },
            onValueChangeFinished = {
                dragValue = null
                onValueChangeFinished(it)
            },
        )
    }
}
