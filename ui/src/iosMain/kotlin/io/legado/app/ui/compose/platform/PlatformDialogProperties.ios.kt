package io.legado.app.ui.compose.platform

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable

/**
 * iOS 底部弹层 actual: ime ∪ 固定 13dp 底部避让 (不读系统 navigationBars 实际底部安全区)。
 * IME 仍取系统当前值, 键盘弹起时与固定 13dp 逐边取 max。
 */
@Composable
actual fun bottomSheetBottomInsets(): WindowInsets =
    WindowInsets.ime.union(WindowInsets(bottom = IosFixedBottomInset))
