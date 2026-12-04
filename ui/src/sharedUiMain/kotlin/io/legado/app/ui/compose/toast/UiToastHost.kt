package io.legado.app.ui.compose.toast

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 窗口内 Toast 消息。
 *
 * 不用 data class: 等值只按实例身份算, 每次投递即一次新的显示会话。
 * 否则前一条仍在显示时重复投递同文案同长短, [UiToasts.current] 会按等值合并
 * 丢掉后一条 (不重组、不重置计时), 表现为提示没反应。
 */
class UiToastMsg(
    val text: String,
    val long: Boolean,
)

/**
 * 窗口内 Toast 请求队列 (单槽)。
 *
 * 供桌面端 (Toaster 链路经 `DesktopTrayNotifier.uiSender`) 与 iOS 端 `IosToaster` 统一收口,
 * 由各端宿主在 Compose 根挂 [UiToastHost] 呈现。
 *
 * 呈现 = 窗口内底部 toast (app 端 Toast 语义): 深色半透明胶囊 + 白字, 自动消失, 不拦截点击。
 * 不走模态弹窗: iOS 无系统 toast 组件, 曾用 UIAlertController 代替, 每条都要用户点"确定",
 * 打断当前操作且期间后续提示只能落日志。
 */
object UiToasts {

    private val _current = MutableStateFlow<UiToastMsg?>(null)
    val current: StateFlow<UiToastMsg?> = _current.asStateFlow()

    fun show(msg: String, long: Boolean) {
        _current.value = UiToastMsg(msg, long)
    }

    fun dismiss() {
        _current.value = null
    }
}

/** 退场淡出时长; 淡出跑完才清空单槽, 否则动画会被中途掐断。 */
private const val TOAST_EXIT_MILLIS = 200

/**
 * 窗口内 Toast 宿主, 由各端宿主挂在 Compose 根容器顶层 (与主内容处于同一根 Box, 排在最后)。
 *
 * 采用 Compose 顶层 Overlay 呈现: 位于最外层 Box 顶层 (Z-Order 天然最高),
 * 锚定窗口底部居中 (48dp safe padding), 点击事件天然穿透到底层页面。
 * 当前由桌面端与 iOS 端挂载 (Android 用系统 `Toast`, 鸿蒙用 `promptAction.showToast`)。
 * 外观对齐 Android 原版 Toast 标准语义 (高对比度深色半透明胶囊 + 白色文本)。
 */
@Composable
fun UiToastHost(
    modifier: Modifier = Modifier,
) {
    val msg by UiToasts.current.collectAsState()
    // 委托属性无法 smart cast, 局部捕获
    val current = msg

    if (current != null) {
        // 首帧 false→true 入场动画仅在消息切换时触发一次, 避免重组中反复篡改 targetState
        val visibleState = remember(current) {
            MutableTransitionState(false).apply { targetState = true }
        }
        LaunchedEffect(current) {
            delay(if (current.long) 3500L else 2500L)
            visibleState.targetState = false
            delay(TOAST_EXIT_MILLIS.toLong())
            UiToasts.dismiss()
        }
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(bottom = 48.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            AnimatedVisibility(
                visibleState = visibleState,
                enter = fadeIn(),
                exit = fadeOut(tween(TOAST_EXIT_MILLIS)),
            ) {
                val corner = 8.dp
                val shadowOffset = 2.dp
                Text(
                    text = current.text,
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier
                        // 阴影自绘在 bounds 内, 与淡入淡出动画同步
                        .drawBehind {
                            val dy = shadowOffset.toPx()
                            drawRoundRect(
                                color = Color.Black.copy(alpha = 0.36f),
                                topLeft = Offset(0f, dy),
                                size = size.copy(height = size.height - dy),
                                cornerRadius = CornerRadius(corner.toPx()),
                            )
                        }
                        .padding(bottom = shadowOffset)
                        .background(Color(0xE6212121), RoundedCornerShape(corner))
                        .padding(horizontal = DesignTokens.spacingLg, vertical = 10.dp),
                )
            }
        }
    }
}
