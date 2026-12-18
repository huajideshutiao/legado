@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package io.legado.app.ui.compose.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.PlatformInsets
import androidx.compose.ui.platform.PlatformWindowInsets
import androidx.compose.ui.unit.dp

internal val IosFixedBottomInset = 13.dp

/**
 * iOS 主窗口局部适配: 底部固定 13dp, 其余 insets 保持系统真实来源。
 *
 * CMP 1.13.0 起 WindowInsets 只读 [LocalPlatformWindowInsets] 一处,
 * 由 MainViewController 的 CompositionLocalProvider 提供本函数返回值即可覆盖全窗口;
 * 旧版 1.11.1 经 PlatformWindowInsetsProviderNode 的快捷 modifier 读取路径已移除。
 */
@Composable
internal fun rememberIosFixedBottomWindowInsets(): PlatformWindowInsets {
    val bottomPx = with(LocalDensity.current) { IosFixedBottomInset.roundToPx() }
    val platformWindowInsets = LocalPlatformWindowInsets.current
    return remember(platformWindowInsets, bottomPx) {
        IosFixedBottomWindowInsets(platformWindowInsets, bottomPx)
    }
}

/**
 * 包住原平台 insets: 仅把 navigationBars/systemBars 的 bottom 固定为 [fixedBottomPx],
 * 其余 sides 与其他 insets 均委托原对象。
 */
private class IosFixedBottomWindowInsets(
    private val base: PlatformWindowInsets,
    private val fixedBottomPx: Int,
) : PlatformWindowInsets by base {
    override val navigationBars: PlatformInsets
        get() = base.navigationBars.withFixedBottom()

    override val systemBars: PlatformInsets
        get() = base.systemBars.withFixedBottom()

    private fun PlatformInsets.withFixedBottom(): PlatformInsets {
        val source = this
        return PlatformInsets(
            getLeft = { source.left },
            getTop = { source.top },
            getRight = { source.right },
            getBottom = { fixedBottomPx },
        )
    }

    override fun excluding(safeInsets: Boolean, ime: Boolean): PlatformWindowInsets {
        if (!safeInsets && !ime) return this
        val excluded = base.excluding(safeInsets, ime)
        return if (safeInsets) excluded else IosFixedBottomWindowInsets(excluded, fixedBottomPx)
    }
}
