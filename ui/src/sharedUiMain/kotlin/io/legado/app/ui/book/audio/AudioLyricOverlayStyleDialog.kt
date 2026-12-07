package io.legado.app.ui.book.audio

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.legado.app.ui.compose.component.AppDialogScaffold
import io.legado.app.ui.compose.component.AppDialogSizes
import io.legado.app.ui.compose.platform.rememberString

/**
 * 歌词外观设置对话框 (Android 透明 Activity / iOS / 鸿蒙共用)。
 *
 * 画中画窗口尺寸由系统决定时隐藏宽度; 系统歌词组件自绘整段歌词时隐藏样式与下一句开关。
 * 平台能力决定这两组控件, 不按端硬编码。
 */
@Composable
fun AudioLyricOverlayStyleDialog(
    onDismissRequest: () -> Unit,
    showWidth: Boolean = true,
    showVisualStyle: Boolean = true,
    note: String? = null,
) {
    AppDialogScaffold(
        onDismissRequest = onDismissRequest,
        title = rememberString("audio_lyric_overlay_style"),
        properties = AppDialogSizes.properties(),
        content = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                AudioLyricOverlayStylePanel(
                    showWidth = showWidth,
                    showVisualStyle = showVisualStyle,
                    note = note,
                )
            }
        },
    )
}
