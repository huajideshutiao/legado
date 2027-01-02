// PredictiveBackHandler 的弃用诊断也出现在 import 处。
@file:Suppress("DEPRECATION")

package io.legado.app.ui.compose.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.backhandler.BackEventCompat
import androidx.compose.ui.backhandler.PredictiveBackHandler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

// iOS 仅由根层接管边缘手势，页面拦截由统一返回链在手势完成时处理。
@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit

@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun PlatformPredictiveBackHandler(
    enabled: Boolean,
    onGesture: suspend (gesture: Flow<Float>) -> Boolean,
    onBackClick: () -> Unit,
) {
    val currentOnGesture by rememberUpdatedState(onGesture)
    // CMP 按 onBack 实例注册处理器，重组时换实例会中断手势。
    // iOS 识别失败也会以空流完成，不能像 Android 一样将 false 当成按键返回。
    @Suppress("RETURN_VALUE_NOT_USED_COERCION")
    val gestureHandler: suspend (Flow<BackEventCompat>) -> Unit = remember {
        { progress -> currentOnGesture(progress.map { it.progress }) }
    }
    PredictiveBackHandler(enabled = enabled, onBack = gestureHandler)
}
