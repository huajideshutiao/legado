package io.legado.app.ui.compose.platform

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable

/**
 * 鸿蒙弹层 actual: ime ∪ navigationBars (逐边 max), 底边避让导航栏安全区。
 */
@Composable
actual fun bottomSheetBottomInsets(): WindowInsets =
    WindowInsets.ime.union(WindowInsets.navigationBars)
