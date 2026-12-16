package io.legado.app.ui.compose.platform

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity

/**
 * [rememberMandatoryGestureBottomPx] 的 iOS actual: 底部阅读手势禁区取系统真实的
 * [WindowInsets.mandatorySystemGestures], 不读主窗口被固定 13dp 覆盖的 navigationBars。
 */
@Composable
actual fun rememberMandatoryGestureBottomPx(): Int =
    WindowInsets.mandatorySystemGestures.getBottom(LocalDensity.current)
