package io.legado.app.ui.compose.component

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.snapFlingBehavior
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * 嵌套 pager 同一手势的交接信息。
 *
 * 按下/抬手时记录本 pager 是否有活跃滚动会话，不冻结抬手页位置。
 * 子级让出的拖动是否让本 pager 真正移动、移动了多少，在真正开始 fling 时用
 * `currentPage + currentPageOffsetFraction` 与按下位置的差读取，保证读到已应用的位移。
 *
 * `isScrollInProgress` 的公共契约覆盖本 pager 自己的拖动、惯性和程序滚动。本 pager 自己
 * 拖动时，Scrollable 的 UserInput 会话到抬手 Initial pass 仍在进行，抬手边界必为 true；
 * 抬手边界为 false 才能排除自身拖动。按下时也记录一次，任一为 true 都不进入子级适配。
 * 这里不使用它正向判定自身拖动，只把它作为“无自身滚动会话”的负向闸门。
 */
class PagerGestureRange {

    private var downPage = 0
    private var downFraction = 0f
    private var downPageCount = 0
    private var rangeValid = false
    private val pointerActive = mutableStateOf(false)
    private var generation = 0
    private var previousGeneration = 0
    private var pagerScrollActiveAtDown = false
    private var pagerScrollActiveAtUp = false

    internal fun onDown(state: PagerState): Int {
        downPage = state.currentPage
        downFraction = state.currentPageOffsetFraction
        downPageCount = state.pageCount
        rangeValid = false
        pointerActive.value = true
        previousGeneration = generation
        generation++
        pagerScrollActiveAtDown = state.isScrollInProgress
        pagerScrollActiveAtUp = false
        return generation
    }

    internal fun onUp(state: PagerState) {
        pagerScrollActiveAtUp = state.isScrollInProgress
        rangeValid = downPageCount == state.pageCount
        pointerActive.value = false
    }

    /** 指针观察协程取消时，只失效仍属于该代次的活跃状态，不按正常抬手计入距离。 */
    internal fun onPointerInputCancel(generation: Int) {
        if (generation != this.generation) return
        pointerActive.value = false
        rangeValid = false
    }

    internal fun clearStaleRange() {
        if (!pointerActive.value) rangeValid = false
    }

    /** 新按下已开始、旧交接 fling 仍在启动时，fling 归属上一手势。 */
    internal fun flingGeneration(): Int =
        if (pointerActive.value) previousGeneration else generation

    internal fun gestureGeneration(): Int = generation

    internal fun isPointerActive(): Boolean = pointerActive.value

    internal fun onFlingFinished(flingGeneration: Int) {
        if (flingGeneration == generation) rangeValid = false
    }

    /** 子级剩余拖动（按下/抬手边界均无本 pager 自身滚动会话），且页数未变。 */
    internal fun isChildHandoff(state: PagerState): Boolean =
        rangeValid &&
            !pagerScrollActiveAtDown &&
            !pagerScrollActiveAtUp &&
            downPageCount == state.pageCount

    /** fling 开始时本 pager 从按下后实际移动的页数；无有效手势或页数变化时返回 null。 */
    internal fun actualNetPages(state: PagerState): Float? {
        if (!rangeValid || downPageCount != state.pageCount) return null
        return (state.currentPage + state.currentPageOffsetFraction) - (downPage + downFraction)
    }

    /**
     * 子级低速拖动在 fling 开始时相对当前页的收尾位移（页数）。
     *
     * 库的 [PagerDefaults.flingBehavior] 用的是内部 `upDownDifference`（整段手指位移），
     * 子级真正让给本 pager 的剩余位移没有公共入口传入，因此这里用按下位置与 fling 开始时
     * 已应用位置之差替代它，并按库的判界语义收尾：
     * - 位移严格大于半页才跨过当前整数页界，恰好半页留在原界；
     * - 位移达到库的 positional threshold 时，按位移方向的相邻界收尾；
     * - 更小位移（含净位移为零但仍有页内偏移）选择离当前页位置最近的界；
     * - 已精确落在页上时不额外跨页（库在该位置的 lower/upper bound 都是当前页）；
     * - 跨页距离按实际位移计算，不把整段拖动限制在一页（`atMost(1)` 只约束释放后的
     *   fling 惯性目标，不约束手指已经拖过的距离）。
     *
     * [positionThresholdPx] 由调用点按库的默认 positional threshold 传入，方法内再按当前
     * 页步长换算。
     */
    internal fun childLowTargetPages(
        state: PagerState,
        positionThresholdPx: Float,
    ): Float? {
        val net = actualNetPages(state) ?: return null
        val position = state.currentPage + state.currentPageOffsetFraction
        // 当前确实落在页锚点时，库的两个 bound 都是当前页，不需要动画。
        if (abs(state.currentPageOffsetFraction) < 1e-4f) return 0f
        val layoutInfo = state.layoutInfo
        val pageStep = (layoutInfo.pageSize + layoutInfo.pageSpacing).toFloat()
        if (pageStep <= 0f) return 0f
        val positionThresholdPages = min(positionThresholdPx, pageStep / 2f) / pageStep
        val lowerPage = floor(position)
        val upperPage = lowerPage + 1f
        val netFraction = abs(net) - floor(abs(net))
        val targetPage = when {
            abs(net) < positionThresholdPages ->
                if (position - lowerPage < 0.5f) lowerPage else upperPage
            net > 0f ->
                if (netFraction > 0.5f) upperPage else lowerPage
            else ->
                if (netFraction > 0.5f) lowerPage else upperPage
        }
        return targetPage - position
    }
}

/**
 * 子级 raw 交接的停稳门控：交接期间对外保持交接前的停稳页，直到指针离开、当前滚动
 * 会话结束且页面回到锚点；取消的 fling、程序滚动和后续用户手势按同一条件释放。
 */
class PagerHandoffSettledState(private val state: PagerState) {

    private val active = mutableStateOf(false)
    private val lastSettledPage = mutableStateOf(state.currentPage)
    private var activeGeneration = 0

    val settledPage: Int
        get() = if (active.value) lastSettledPage.value else state.settledPage

    /** 在 raw 位移应用前记录基准；新手势开始接手时同步校正最后停稳页。 */
    internal fun baseBeforeHandoff(generation: Int): Int {
        if (!state.isScrollInProgress &&
            abs(state.currentPageOffsetFraction) < 1e-4f &&
            state.pageCount > 0 &&
            state.currentPage in 0 until state.pageCount &&
            (!active.value || generation != activeGeneration)
        ) {
            lastSettledPage.value = state.currentPage
        }
        return lastSettledPage.value
    }

    internal fun beginHandoff(basePage: Int, generation: Int) {
        if (!active.value) {
            lastSettledPage.value = basePage
            activeGeneration = generation
            active.value = true
        } else if (generation != activeGeneration) {
            activeGeneration = generation
        }
    }

    internal fun observe(
        scrolling: Boolean,
        pointerActive: Boolean,
        page: Int,
        pageOffsetFraction: Float,
        pageCount: Int,
        pageSize: Int,
    ) {
        if (pageCount <= 0 || pageSize <= 0 || page !in 0 until pageCount) return
        if (!active.value) {
            if (!scrolling && abs(pageOffsetFraction) < 1e-4f) {
                lastSettledPage.value = page
            }
            return
        }
        if (pointerActive || scrolling || abs(pageOffsetFraction) >= 1e-4f) return
        lastSettledPage.value = page
        active.value = false
    }
}

private data class PagerSettledSnapshot(
    val scrolling: Boolean,
    val pointerActive: Boolean,
    val page: Int,
    val pageOffsetFraction: Float,
    val pageCount: Int,
    val pageSize: Int,
)

/**
 * 让停稳页在真实 raw 交接期间保持原页，交接后的滚动真正回到页锚点时发布。
 */
@Composable
fun rememberPagerHandoffSettledState(
    state: PagerState,
    gestureRange: PagerGestureRange,
): PagerHandoffSettledState {
    val settledState = remember(state, gestureRange) {
        PagerHandoffSettledState(state)
    }
    LaunchedEffect(settledState) {
        snapshotFlow {
            PagerSettledSnapshot(
                scrolling = state.isScrollInProgress,
                pointerActive = gestureRange.isPointerActive(),
                page = state.currentPage,
                pageOffsetFraction = state.currentPageOffsetFraction,
                pageCount = state.pageCount,
                pageSize = state.layoutInfo.pageSize,
            )
        }.collect { snapshot ->
            settledState.observe(
                scrolling = snapshot.scrolling,
                pointerActive = snapshot.pointerActive,
                page = snapshot.page,
                pageOffsetFraction = snapshot.pageOffsetFraction,
                pageCount = snapshot.pageCount,
                pageSize = snapshot.pageSize,
            )
        }
    }
    return settledState
}

/**
 * 观察每次手势的起止位置。挂在 pager 外层的 modifier 上，覆盖 pager 及其所有子级手势；
 * Initial pass 只读取不消费，不改变手势归属。
 */
fun Modifier.pagerGestureRange(state: PagerState, range: PagerGestureRange): Modifier =
    pointerInput(state, range) {
        var pointerGeneration: Int? = null
        try {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val generation = range.onDown(state)
                pointerGeneration = generation
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.all { it.changedToUp() }) {
                        range.onUp(state)
                        pointerGeneration = null
                        break
                    }
                }
            }
        } finally {
            pointerGeneration?.let { generation ->
                range.onPointerInputCancel(generation)
            }
        }
    }

/**
 * 同轴嵌套 pager 的交接连接。
 *
 * onPreScroll / onPostScroll 原样委托给库默认连接：拖动尾量继续冒泡，SideEffect 尾量仍按
 * 库的取消契约处理。onPostFling 本层不认领速度，x/y 都原样交给父层，由父层同时轴
 * Scrollable 和真正有能力的外层消费；不额外吞非横轴 y，也不用 isScrollInProgress 决定
 * 是否吞速度。子级 UserInput 剩余 x 在本 pager 实际承接前记录停稳基准并开始门控，
 * 释放由指针、当前滚动会话和页锚点几何共同决定。
 */
@Composable
fun rememberPagerHandoffNestedScrollConnection(
    state: PagerState,
    gestureRange: PagerGestureRange? = null,
    settledState: PagerHandoffSettledState? = null,
): NestedScrollConnection {
    val default = PagerDefaults.pageNestedScrollConnection(
        state = state,
        orientation = Orientation.Horizontal,
    )
    return remember(state, default, gestureRange, settledState) {
        PagerHandoffNestedScrollConnection(state, gestureRange, settledState, default)
    }
}

private class PagerHandoffNestedScrollConnection(
    private val state: PagerState,
    private val gestureRange: PagerGestureRange?,
    private val settledState: PagerHandoffSettledState?,
    private val delegate: NestedScrollConnection,
) : NestedScrollConnection {

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput) gestureRange?.clearStaleRange()
        val settled = settledState
        val gestureGeneration = gestureRange?.gestureGeneration()
        val basePage = if (source == NestedScrollSource.UserInput && gestureGeneration != null) {
            settled?.baseBeforeHandoff(gestureGeneration)
        } else null
        val consumedByDefault = delegate.onPreScroll(available, source)
        if (source == NestedScrollSource.UserInput &&
            consumedByDefault.x != 0f &&
            !state.isScrollInProgress &&
            gestureRange != null &&
            gestureRange.isPointerActive() &&
            settled != null &&
            basePage != null &&
            gestureGeneration != null
        ) {
            settled.beginHandoff(basePage, gestureGeneration)
        }
        return consumedByDefault
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        val settled = settledState
        val gestureGeneration = gestureRange?.gestureGeneration()
        val basePage = if (source == NestedScrollSource.UserInput && gestureGeneration != null) {
            settled?.baseBeforeHandoff(gestureGeneration)
        } else null
        val consumedByDefault = delegate.onPostScroll(consumed, available, source)
        if (source == NestedScrollSource.UserInput &&
            available.x != 0f &&
            !state.isScrollInProgress &&
            gestureRange != null &&
            gestureRange.isPointerActive() &&
            settled != null &&
            basePage != null &&
            gestureGeneration != null
        ) {
            settled.beginHandoff(basePage, gestureGeneration)
        }
        return consumedByDefault
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        // onPostFling 返回本层消费量；本层不认领速度，x/y 都留给父层按轴向消费。
        return Velocity.Zero
    }
}

/**
 * 边界让速：只处理方向已到本 pager 尽头的情况，其余全部交给库 [TargetedFlingBehavior]。
 * 拖动尾量由嵌套滚动冒泡，抬手速度在这里原样交给外层，同一手势可续接。
 */
@Composable
fun rememberPagerEdgeFlingBehavior(
    state: PagerState,
    delegate: TargetedFlingBehavior,
): TargetedFlingBehavior = remember(state, delegate) {
    PagerEdgePassFlingBehavior(state, delegate)
}

private class PagerEdgePassFlingBehavior(
    private val state: PagerState,
    private val delegate: TargetedFlingBehavior,
) : TargetedFlingBehavior {

    override suspend fun ScrollScope.performFling(
        initialVelocity: Float,
        onRemainingDistanceUpdated: (Float) -> Unit,
    ): Float {
        if (initialVelocity > 0f && !state.canScrollForward) return initialVelocity
        if (initialVelocity < 0f && !state.canScrollBackward) return initialVelocity
        return with(delegate) {
            performFling(initialVelocity, onRemainingDistanceUpdated)
        }
    }
}

/**
 * 子级剩余拖动在父 pager 上真正移动了多少距离，库的 [PagerDefaults.flingBehavior] 没有公共
 * 入口可传入（其 provider 读取内部的 `PagerState.upDownDifference`，是整段手指位移）。
 * 这里只在“子级让出的拖动 + 低速”这一条真实交接路径上补一个最小页级目标，复用库的
 * [snapFlingBehavior] 动画，不复刻布局边界/contentPadding/可见页几何。
 */
private class PagerChildLowSnapLayoutInfoProvider(
    private val state: PagerState,
    private val gestureRange: PagerGestureRange,
    private val density: Density,
) : SnapLayoutInfoProvider {

    override fun calculateApproachOffset(velocity: Float, decayOffset: Float): Float = 0f

    override fun calculateSnapOffset(velocity: Float): Float {
        val layoutInfo = state.layoutInfo
        val pageStep = (layoutInfo.pageSize + layoutInfo.pageSpacing).toFloat()
        if (pageStep <= 0f) return 0f
        val positionThresholdPx = with(density) { PagerPositionThreshold.toPx() }
        val targetPages = gestureRange.childLowTargetPages(state, positionThresholdPx)
            ?: return 0f
        return targetPages * pageStep
    }
}

/**
 * 自身手势和子级高速度交接完全走库默认 fling；只有子级低速剩余拖动走最小页级适配。
 * 方向尽头仍原样让速。所有收尾动画由库的 snap/spring/decay 执行。
 */
@Composable
fun rememberPagerHandoffFlingBehavior(
    state: PagerState,
    gestureRange: PagerGestureRange,
): TargetedFlingBehavior {
    val default = PagerDefaults.flingBehavior(state = state)
    val density = LocalDensity.current
    val minFlingPx = with(density) { DefaultFlingVelocity.toPx() }
    val decay = rememberSplineBasedDecay<Float>()
    val snapSpec: AnimationSpec<Float> = remember {
        spring(
            stiffness = Spring.StiffnessMediumLow,
            visibilityThreshold = Int.VisibilityThreshold.toFloat(),
        )
    }
    return remember(
        state,
        gestureRange,
        default,
        density,
        minFlingPx,
        decay,
        snapSpec,
    ) {
        val childLow = snapFlingBehavior(
            snapLayoutInfoProvider =
                PagerChildLowSnapLayoutInfoProvider(state, gestureRange, density),
            decayAnimationSpec = decay,
            snapAnimationSpec = snapSpec,
        )
        val positionThresholdPx = with(density) { PagerPositionThreshold.toPx() }
        PagerHandoffFlingBehavior(
            state,
            gestureRange,
            default,
            childLow,
            minFlingPx,
            positionThresholdPx,
        )
    }
}

private class PagerHandoffFlingBehavior(
    private val state: PagerState,
    private val gestureRange: PagerGestureRange,
    private val default: TargetedFlingBehavior,
    private val childLow: TargetedFlingBehavior,
    private val minFlingPx: Float,
    private val positionThresholdPx: Float,
) : TargetedFlingBehavior {

    override suspend fun ScrollScope.performFling(
        initialVelocity: Float,
        onRemainingDistanceUpdated: (Float) -> Unit,
    ): Float {
        val gestureGeneration = gestureRange.flingGeneration()
        try {
            val net = gestureRange.actualNetPages(state)
            val childLowSelected =
                gestureRange.isChildHandoff(state) && abs(initialVelocity) < minFlingPx
            val childLowTarget =
                if (childLowSelected) {
                    gestureRange.childLowTargetPages(state, positionThresholdPx)
                } else null
            val forward =
                when {
                    initialVelocity > 0f -> true
                    initialVelocity < 0f -> false
                    net != null && net > 1e-4f -> true
                    net != null && net < -1e-4f -> false
                    else -> null
                }
            val edgeForward =
                if (childLowTarget != null && abs(childLowTarget) > 1e-4f) childLowTarget > 0f
                else forward
            return if (childLowSelected && abs(childLowTarget ?: 0f) < 1e-4f) {
                // 目标就是当前页锚点：无需补吸附，也不退回基于整段手指位移的默认吸附。
                initialVelocity
            } else if (edgeForward == true && !state.canScrollForward) {
                initialVelocity
            } else if (edgeForward == false && !state.canScrollBackward) {
                initialVelocity
            } else {
                with(if (childLowSelected) childLow else default) {
                    performFling(initialVelocity, onRemainingDistanceUpdated)
                }
            }
        } finally {
            gestureRange.onFlingFinished(gestureGeneration)
        }
    }
}

/** 库的默认基础 fling 判定速度（400dp/s，SnapFlingBehavior.MinFlingVelocityDp）。 */
private val DefaultFlingVelocity = 400.dp

/** 库 PagerState 内部 DefaultPositionThreshold 的同值镜像（公共 API 不暴露该常量）。 */
private val PagerPositionThreshold = 56.dp
