@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package io.legado.app.ui.compose.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.PlatformInsets
import androidx.compose.ui.platform.PlatformWindowInsets
import androidx.compose.ui.platform.PlatformWindowInsetsProviderNode
import androidx.compose.ui.unit.dp

internal val IosFixedBottomInset = 13.dp

/**
 * iOS 主窗口局部适配: 底部固定 13dp, 其余 insets 保持系统真实来源。
 *
 * CMP 1.11.1 的 WindowInsets 有两条独立读取路径, 必须同时覆盖:
 * - 显式 getter (WindowInsets.skiko.kt) 读 [LocalPlatformWindowInsets];
 * - navigationBarsPadding 等快捷 modifier (WindowInsetsPadding.skiko.kt) 经
 *   [PlatformWindowInsetsProviderNode] 读取祖先 provider, 根 provider 由 RootNodeOwner
 *   直接取 platformContext.windowInsets。
 * 升级 CMP 时需按这两个来源复核。
 */
@Composable
internal fun rememberIosFixedBottomWindowInsets(): PlatformWindowInsets {
    val bottomPx = with(LocalDensity.current) { IosFixedBottomInset.roundToPx() }
    val platformWindowInsets = LocalPlatformWindowInsets.current
    return remember(platformWindowInsets, bottomPx) {
        IosFixedBottomWindowInsets(platformWindowInsets, bottomPx)
    }
}

internal fun Modifier.iosFixedBottomWindowInsetsProvider(insets: PlatformWindowInsets): Modifier =
    this then IosFixedBottomWindowInsetsProviderElement(insets)

private data class IosFixedBottomWindowInsetsProviderElement(
    val insets: PlatformWindowInsets,
) : ModifierNodeElement<IosFixedBottomWindowInsetsProviderNode>() {
    override fun create(): IosFixedBottomWindowInsetsProviderNode =
        IosFixedBottomWindowInsetsProviderNode(insets)

    override fun update(node: IosFixedBottomWindowInsetsProviderNode) {
        node.update(insets)
    }
}

private class IosFixedBottomWindowInsetsProviderNode(
    private var insets: PlatformWindowInsets,
) : PlatformWindowInsetsProviderNode(insets) {
    override fun calculatePlatformInsets(ancestorWindowInsets: PlatformWindowInsets): PlatformWindowInsets =
        insets

    fun update(insets: PlatformWindowInsets) {
        if (this.insets !== insets) {
            this.insets = insets
            windowInsetsInvalidated()
        }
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
