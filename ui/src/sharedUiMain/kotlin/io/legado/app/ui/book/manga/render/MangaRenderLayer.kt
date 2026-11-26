package io.legado.app.ui.book.manga.render

import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.legado.app.ui.book.manga.entities.BaseMangaPage
import io.legado.app.ui.book.manga.entities.MangaPage
import io.legado.app.ui.book.manga.entities.ReaderLoading
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 漫画阅读底色, 对照 app 端 activity_manga.xml `@color/book_ant_10` */
val MangaReaderBackground = Color(0xFF141414)

/**
 * 漫画渲染层：手势容器(原 WebtoonFrame) + LazyColumn/LazyRow 图片流(原 RecyclerView)。
 * 缩放平移经 graphicsLayer 块读取，不触发重组；居中页/停稳/预加载全走 snapshotFlow，
 * 不经重组链。
 *
 * 图片单元格由 [pageCell] 平台注入：app 端为 MangaCoilImage(Coil3 + GIF 播完翻页),
 * 其他端为 MangaReaderScreenContent 的 imageSlot 单元格。
 */
@Composable
fun MangaRenderLayer(
    state: MangaRenderState,
    modifier: Modifier = Modifier,
    pageCell: @Composable LazyItemScope.(item: MangaPage, index: Int) -> Unit,
    /** 列表末尾 footer (对照原版 RecyclerView 的 LoadMoreView footer item) */
    footer: (@Composable LazyItemScope.() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    state.scope = scope
    state.decaySpec = remember(density) { splineBasedDecay(density) }
    val horizontal = state.horizontal
    // 横向对齐原 PagerSnapHelper：整页归位且单次手势最多翻一页；纵向为普通衰减 fling
    val fling = if (horizontal) {
        rememberSinglePageSnapFlingBehavior(state.listState)
    } else {
        ScrollableDefaults.flingBehavior()
    }
    state.flingBehavior = fling

    LaunchedEffect(state) {
        // 居中页变化(原 onScrolled + findCenterViewPosition)
        launch {
            // 上次上报时的 items 引用 + 下标。
            // 原版 onScrolled 只在"真的滚动"时回调; snapshotFlow 观察的是 layoutInfo,
            // items 重建后的重新布局同样会触发 —— 而 LazyList 会按 key 把视口锚回同一张图,
            // 切章后那张图属于旧章, 上报出去就是 moveToPrev/NextChapter(章节被弹回),
            // 弹回又触发重建→重锚→再上报, 一次点击能循环好几轮。
            // 故 items 引用变化的那一次带 reanchored=true 上报: 调用方据此只同步页码、不跨章,
            //  让"跨章"信号恢复"仅代表滚动"的原版语义。
            // (不能靠"定位未生效"标记门控 —— 那标记在 LaunchedEffect 里置位,
            //  桌面端同一帧 layout 先于 effect 执行, 上报比置位更早)
            var reportedItems: List<BaseMangaPage>? = null
            var reportedCenter = -1
            snapshotFlow {
                // 布局与 items 可能分帧更新: 中心条目的 key 必须与当前 items 在相同 index 上
                // 一致, 否则是 items 重建窗口内的过期布局 —— 返回 -1 抑制, 防错位条目误触发
                // 跨章/进度回退 (重建完成后下一帧布局与 items 对齐, 自然恢复上报)
                val li = state.listState.layoutInfo
                val items = state.items
                val center = (li.viewportStartOffset + li.viewportEndOffset) / 2
                val info = li.visibleItemsInfo.firstOrNull {
                    center >= it.offset && center < it.offset + it.size
                }
                if (info != null && items.getOrNull(info.index)?.listKey() == info.key) {
                    items to info.index
                } else {
                    items to -1
                }
            }
                .distinctUntilChanged()
                .collect { (items, index) ->
                    if (index == -1) return@collect
                    // items 刚换过 ⇒ 本次是 key 重锚: 仍要上报 (页码信息有效, 跨章后页脚
                    // 靠它归零), 但带 reanchored=true 让调用方不据此跨章
                    val reanchored = reportedItems !== items
                    if (!reanchored && index == reportedCenter) return@collect
                    reportedItems = items
                    reportedCenter = index
                    state.onCenterItemChanged(index, reanchored)
                }
        }
        // 滚动停稳(原 SCROLL_STATE_IDLE)：装填当前页 GIF
        launch {
            snapshotFlow { state.listState.isScrollInProgress }
                .collect { if (!it) state.onScrollIdle() }
        }
        // 可见区间驱动预加载(原 RecyclerViewPreloader, 经 preloadExecutor 注入)
        launch {
            snapshotFlow {
                val info = state.listState.layoutInfo.visibleItemsInfo
                // 批次归属/代际一并进 key: 换书/换源后首尾 index 可能完全没变, 只按区间去重
                // 会让同坐标页对新书源的预载被永久跳过
                Triple(
                    info.firstOrNull()?.index ?: -1,
                    info.lastOrNull()?.index ?: -1,
                    state.contentBookUrl to state.contentGeneration,
                )
            }
                .distinctUntilChanged()
                // 批次身份只用于去重, 方法内部读同一份字段作归属判定
                .collect { (first, last, _) -> state.onVisibleRangeChanged(first, last) }
        }
    }

    // 定位请求：keyed 于请求对象，保证在携带新 items 的组合应用后才执行 scrollToItem
    val pendingScroll = state.pendingScroll
    LaunchedEffect(pendingScroll) {
        if (pendingScroll != null) {
            // 生效一刻才解析 (解析器内核对归属与代际): 登记后可能换书/换批, 旧目标不得
            // 跨批次操作新列表; 解析不出则丢弃本次登记且不回执, 由消费方等下一轮重新登记
            val index = pendingScroll.resolve()
            if (index == null) {
                state.pendingScroll = null
                return@LaunchedEffect
            }
            val items = state.items
            val max = (items.size - 1).coerceAtLeast(0)
            state.listState.scrollToItem(index.coerceIn(0, max))
            if (state.items !== items) {
                // 挂起滚动期间换批 (前章插入/换代): 本次定位作用于已失效快照, 不回执,
                // 请求保留待消费方按新批次重新登记
                state.pendingScroll = null
                return@LaunchedEffect
            }
            // 滚动已生效且快照未变: 置空并回执 (onApplied), 消费方据此清空请求
            state.pendingScroll = null
            pendingScroll.onApplied?.invoke()
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .background(MangaReaderBackground)
            .onSizeChanged(state::onContainerSize)
            .pointerInput(state) { webtoonGestures(state) }
            .pointerInput(state) { mangaMouseDragGestures(state) }
            .pointerInput(state) {
                detectTapGestures(
                    onTap = { state.onSingleTap(it) },
                    onDoubleTap = { state.onDoubleTap(it) },
                    onLongPress = {
                        if (state.onLongTap()) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                    },
                )
            }
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = state.scale
                    scaleY = state.scale
                    translationX = state.transX
                    translationY = state.transY
                }
        ) {
            if (horizontal) {
                LazyRow(
                    state = state.listState,
                    flingBehavior = fling,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    mangaItems(state, footer, pageCell)
                }
            } else {
                LazyColumn(
                    state = state.listState,
                    flingBehavior = fling,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    mangaItems(state, footer, pageCell)
                }
            }
        }
    }
}

private fun LazyListScope.mangaItems(
    state: MangaRenderState,
    footer: (@Composable LazyItemScope.() -> Unit)?,
    pageCell: @Composable LazyItemScope.(item: MangaPage, index: Int) -> Unit,
) {
    val list = state.items
    items(
        count = list.size,
        key = { i -> list[i].listKey() },
        contentType = { i -> if (list[i] is MangaPage) 1 else 0 },
    ) { i ->
        when (val item = list[i]) {
            is MangaPage -> pageCell(item, i)
            is ReaderLoading -> ReaderLoadingCell(item)
        }
    }
    // 原版 LoadMoreView footer: 列表末尾条目, 滚动到底可见; key 与 listKey 前缀不冲突
    if (footer != null) {
        item(key = "loadMoreFooter", contentType = { 2 }) { footer() }
    }
}

/** 章节转场占位(原 PageMoreViewHolder)：卷首占整页，其余 96dp 条 */
@Composable
private fun LazyItemScope.ReaderLoadingCell(item: ReaderLoading) {
    val heightModifier = if (item.isVolume) {
        Modifier.fillParentMaxHeight()
    } else {
        Modifier.height(96.dp)
    }
    Box(
        Modifier
            .fillParentMaxWidth()
            .then(heightModifier)
            .background(MangaReaderBackground),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = item.mMessage.orEmpty(),
            color = Color.White,
            fontWeight = FontWeight.Bold,
        )
    }
}
