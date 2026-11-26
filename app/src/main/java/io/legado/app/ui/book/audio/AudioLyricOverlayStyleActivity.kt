package io.legado.app.ui.book.audio

import androidx.compose.runtime.Composable
import io.legado.app.base.BaseComposeActivity
import io.legado.app.constant.Theme

/**
 * 桌面歌词浮窗外观设置的 Activity 宿主。
 *
 * 悬浮窗入口在 Service 里, 普通应用对话框需要 Activity 窗口令牌; 点击入口时以新任务启动本页,
 * 对话框的外点关闭/系统返回/输入焦点/键盘交给标准对话框与 Activity 处理。
 */
class AudioLyricOverlayStyleActivity : BaseComposeActivity(
    theme = Theme.Transparent,
    imageBg = false,
) {
    @Composable
    override fun Content() {
        AudioLyricOverlayStyleDialog(
            onDismissRequest = { finish() },
        )
    }
}
