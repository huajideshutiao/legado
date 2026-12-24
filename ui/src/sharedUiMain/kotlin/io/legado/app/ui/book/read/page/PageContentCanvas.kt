package io.legado.app.ui.book.read.page

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.legado.app.help.image.ReaderImageCache
import io.legado.app.ui.book.read.page.TextLayoutCache.Companion.COLUMN_BATCH
import io.legado.app.ui.book.read.page.TextLayoutCache.Companion.build
import io.legado.app.ui.book.read.page.entities.TextLayoutCacheHandle
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.entities.column.BaseColumn
import io.legado.app.ui.book.read.page.entities.column.ImageColumn
import io.legado.app.ui.book.read.page.entities.column.InlineStyle
import io.legado.app.ui.book.read.page.entities.column.ReviewColumn
import io.legado.app.ui.book.read.page.entities.column.TextColumn
import io.legado.app.ui.book.read.page.overlay.HighlightOverlay
import io.legado.app.ui.book.read.page.overlay.HighlightLineStyle
import io.legado.app.ui.book.read.page.overlay.PageOverlayProjector
import io.legado.app.ui.book.read.page.overlay.SearchHighlightOverlay
import io.legado.app.ui.book.read.page.overlay.TTSHighlightOverlay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.yield
import legado.ui.generated.resources.Res
import org.jetbrains.compose.resources.decodeToImageBitmap

/**
 * KMP 版阅读内容绘制 Canvas：用 Compose Multiplatform Canvas API 替代
 * app 端 `ContentTextView.onDraw` → `TextPage.draw` → `TextLine.draw` → `TextColumn.draw`
 * 的 Android Canvas 自绘链路。
 *
 * 数据模型（[TextPage] / [io.legado.app.ui.book.read.page.entities.TextLine] /
 * [BaseColumn] 子类）已下沉 commonMain，本 Composable 仅消费数据绘制，不依赖任何平台 View/Canvas。
 *
 * 绘制顺序与 app 端一致：
 * 1. 遍历 `textPage.lines`，每行 `line.lineTop` 作为 y 偏移（drawText topLeft.y = lineBase - baselineOffset）
 * 2. 遍历 `line.columns`，按 [BaseColumn] 实际类型分发：
 *    - [TextColumn]: drawText(charData)（选中/搜索高亮底色由 [drawOverlayLayers] 独立叠加）
 *    - [ImageColumn]: drawImage(渲染位持有的位图 / 正文图片表命中, srcSize, dstSize)
 *    - [ReviewColumn]: drawCircle + drawText(countText)
 * 3. 朗读/搜索下划线（E-Ink）与 `ReadBookConfig.underline` 下划线：drawLine
 *
 * 样式取值由 [ReaderDrawStyle] 统一从 `ReadBookConfigShared` 读出（对应 app 端
 * `TextStyleProvider.upStyle` 的 titlePaint/contentPaint/reviewPaint）。
 *
 * 文字位置口径：与 app 端 `ColumnRender.drawTextColumn` 一致，x = column.start + letterSpacingHalf
 * + column.drawOffsetX（标点挤压裁左半的字形偏移，app 端无此机制），
 * y = line.lineBase - baselineOffset（drawText 的 topLeft 是文本框左上角，需把行基线折算回框顶）。
 * letterSpacingHalf 仅 API35+ 补偿；KMP 版统一补偿以保持视觉一致。
 *
 * @param drawTick 页内容原地变更版本号（段评气泡就地补丁等）：变更时强制本 Canvas 重绘
 *   （纯重绘零 measure；对照 [ReaderImageCache.version] 的读值订阅模式）
 * @param selection 页内文字选择状态：绘制块内读 [PageSelectionState.tick] 建立快照订阅，
 *   拖拽扩选只失效本 Canvas 重绘、不触发任何重组；高亮走 Overlay 投影层绘制
 * @param ttsHighlight 朗读高亮位置（章节 + 章内字符位置，null = 无高亮）：声明式参数，
 *   绘制期折算成本页高亮行区间。选区与搜索命中的变更只经 draw 阶段快照通知、组合期读不到，
 *   所以那两类高亮仍由 [drawOverlayLayers] 在绘制期直接投影真实状态
 * @param pagePos 页在选区页空间中的相对位置（0=当前页 / 1=下一页 / 2=下下页 / -1=上一页不参与）
 */
@Composable
fun PageContentCanvas(
    textPage: TextPage,
    modifier: Modifier = Modifier,
    style: ReaderDrawStyle = rememberReaderDrawStyle(),
    onClick: (TextColumn?) -> Unit = {},
    drawTick: Int = 0,
    selection: PageSelectionState? = null,
    ttsHighlight: TTSHighlightOverlay? = null,
    searchHighlight: SearchHighlightOverlay? = null,
    chapterHighlights: List<HighlightOverlay> = emptyList(),
    pagePos: Int = 0,
) {
    val textMeasurer: TextMeasurer = rememberReaderTextMeasurer()
    // 2026-08 回退: 曾加整页录制缓存 (pageLayer.record + drawLayer), 但 record 在 Canvas
    // onDraw (CanvasDrawScope) 内调用会与外层 scope 的 fontScale 委托互相递归 →
    // StackOverflowError (CanvasDrawScope.getFontScale ↔ LayoutNodeDrawScope.getFontScale),
    // 阅读页白屏。改为安全方案: 组合阶段按字符/字素享元缓存 TextLayoutResult (相同字符+样式 measure 一次),
    // 每帧绘制走 drawText(layoutResult, topLeft = Offset(x, y)) 零 measure (官方 API, 无 scope 环)。
    // 缓存挂 TextPage 实例 (render 侧 lazy 注入, 取或建挂载): 页实例/样式/密度匹配
    // 才复用——换页/配置变更才重缓存, 翻页前 prewarm 产物直接命中 (见 PageLayoutPrewarm)。
    // 朗读/搜索高亮颜色不参与 measure (颜色不改变几何), 由绘制期 drawText(layoutResult,
    // color=...) 覆盖: 高亮变化只经 drawTick 触发纯重绘 (零 measure), 不再每词全页
    // 重新 measure (~300 列/页)。
    val density = LocalDensity.current
    val layoutCache = remember(textPage, style, density) {
        ensureTextLayoutCache(textPage, textMeasurer, style, density)
    }

    val failedImage = rememberImageErrorPlaceholder()
    // 本页的图片引用: 本渲染位持有当前可见的每一张图 (含来自字节表的), 字节表只是复用池。
    // 生命周期 = 本页在本渲染窗口内的可见期, 页切走/槽销毁/会话变化即重新同步。
    val pageImages = rememberRenderedPageImages()
    LaunchedEffect(textPage, ReaderImageCache.sessionToken) {
        syncRenderedImages(visibleImageSources(listOf(textPage), contentOffset = 0f), pageImages)
    }

    Canvas(modifier = modifier) {
        // 读位图就绪计数建立快照订阅：图片异步加载完成后本页自动重绘（值本身不参与绘制）
        if (ReaderImageCache.version < 0) return@Canvas
        // 段评气泡就地补丁等原地变更（不在 data class 相等性内，StateFlow 去重不重发）：
        // 消费 drawTick 使本绘制块在版本自增后重新执行（值本身不参与绘制；
        // 布局缓存 key 不含 drawTick——本块是纯重绘）
        if (drawTick < 0) return@Canvas
        // 文字选择起止变化：draw 阶段读 tick 建立订阅，只重绘不重组（拖拽热路径）
        if (selection != null && selection.tick < 0) return@Canvas
        // 读本页图片状态建立快照订阅: 新图就绪只重绘本页
        val images = pageImages
        drawPageContent(
            textPage = textPage,
            style = style,
            layoutCache = layoutCache,
            failedImage = failedImage,
            selection = selection,
            ttsHighlight = ttsHighlight,
            searchHighlight = searchHighlight,
            chapterHighlights = chapterHighlights,
            pagePos = pagePos,
            renderedImages = { src -> ReaderImageCache.renderKey(src)?.let { images[it] } },
        )
    }
}

/**
 * 渲染窗口内的正文图持有: 只保留当前可见的图。
 *
 * 字节表 (BodyImageStore) 是复用池, 会被缩容/其他消费者驱逐; 正在显示的图必须由渲染位
 * 自己拿一份引用, 不论它是否在表里。图离开可见区即从持有里移除, 未完成的加载随之取消。
 */
@Composable
fun rememberRenderedPageImages(): SnapshotStateMap<String, ImageBitmap> =
    remember { mutableStateMapOf() }

/**
 * 当前实际可见的图片源: 逐页按页内相对偏移用 [TextLine.isVisible] 判可见行,
 * 只扫渲染窗口内的这几页, 不扫整章。
 *
 * 判据与 [io.legado.app.ui.book.read.page.delegate.ScrollPageDelegateCompose.curVisiblePage]
 * 同一套 (相对偏移 = 滚动偏移 + 前面页高累加)。
 *
 * @param contentOffset 滚动偏移 (恒 ≤ 0), 分页槽传 0
 */
fun visibleImageSources(
    pages: List<TextPage?>,
    contentOffset: Float,
): Set<String> {
    val sources = LinkedHashSet<String>()
    var rel = contentOffset
    for (page in pages) {
        if (page == null) continue
        for (line in page.lines) {
            if (!line.isVisible(rel)) continue
            for (column in line.columns) {
                if (column is ImageColumn && column.src.isNotBlank()) sources.add(column.src)
            }
        }
        rel += page.height
    }
    return sources
}

/**
 * 可见图片集合的订阅源: 页数据换代与真实滚动偏移都是依赖。
 *
 * 读 [renderVersion] 而不是只读页对象: 分页数据是普通字段, 只有它是快照状态 ——
 * 外部换页/重排且偏移仍为 0 时, 不读它就不会重算, 新页图片永远不请求、旧持有也不释放。
 * 两个依赖同源共同订阅, 不是用偏移替代换代信号。
 */
fun visibleImageSourceFlow(
    renderVersion: () -> Int,
    pages: () -> List<TextPage?>,
    contentOffset: () -> Float,
): Flow<Set<String>> = snapshotFlow {
    renderVersion().let { }
    visibleImageSources(pages(), contentOffset())
}

/**
 * 把 [sources] (当前可见图) 的引用同步到 [into]。
 *
 * 会话身份只在缓存内部捕获一次并贯穿 wanted 键、实际加载与发布核验,
 * 因此不会出现「旧键装新书的图」或「失效键留新图」。
 * 集合变化时先解除离开项的引用, 再为仍可见的每个源取一份自己的引用(含缓存命中);
 * 各图并行加载, 单张失败不阻塞其余可见图。
 */
suspend fun syncRenderedImages(
    sources: Set<String>,
    into: SnapshotStateMap<String, ImageBitmap>,
) = ReaderImageCache.syncVisible(sources, into)

/**
 * 字符/字素 TextLayoutResult 享元缓存（组合阶段构建, 相同字符+样式只 measure 一次/页）。
 *
 * 原实现每帧对每列 drawText(textMeasurer, ...) 全量 measure（~300 列/页 × 60fps 翻页动画）；
 * 后续改为逐列缓存；现进一步升级为基于“字符/字素簇 + 文字样式（isTitle）”的享元模式（Flyweight Pattern）复用。
 * 对正文中大量重复出现的相同汉字/标点（如“的”、“了”、“，”、“。”等），在相同样式下共享同一个
 * TextLayoutResult / ColumnLayout 实例。
 *
 * 每帧绘制走 [DrawScope.drawText] 的 layoutResult 重载（零 measure, 通过 topLeft 平移坐标重放 glyph）。
 * 基线折算/字间距补偿量一并缓存（统一口径）。
 *
 * 实例挂载在 [TextPage.textLayoutCache]（commonMain 接口句柄）上跨组合存续：
 * 命中且 [matches]（页实例/样式/密度）直接复用，换页/配置变更才重建；
 * 朗读/搜索高亮颜色不参与 measure (颜色不改变几何), 由绘制期
 * drawText(layoutResult, color=...) 覆盖, 高亮变化经 drawTick 纯重绘零 measure;
 * 选区高亮是绘制期投影出来的覆盖矩形，不参与缓存。
 *
 * miss 时（就地重排版等异常路径）按需 measure 补入，保证不出现缺字。
 */
internal class TextLayoutCache(
    internal val contentCharLayouts: HashMap<String, ColumnLayout>,
    internal val titleCharLayouts: HashMap<String, ColumnLayout>,
    internal val reviewLayouts: HashMap<String, ColumnLayout>,
    internal val rubyLayouts: HashMap<String, TextLayoutResult>,
    private val styledLayouts: ArrayList<StyledLayoutCache>,
    private val contrastColors: HashMap<Long, Int>,
    private val textMeasurer: TextMeasurer,
    private val style: ReaderDrawStyle,
    private val density: Density,
    internal val contentBaseline: Float,
    private val titleBaseline: Float,
    internal val rubyBaseline: Float,
    private val contentSpacingHalf: Float,
    private val titleSpacingHalf: Float,
) : TextLayoutCacheHandle {

    override fun invalidate() {
        // 清空并允许按需重建（miss 补入路径自动重建）
        contentCharLayouts.clear()
        titleCharLayouts.clear()
        reviewLayouts.clear()
        rubyLayouts.clear()
        styledLayouts.clear()
        contrastColors.clear()
    }

    override fun recycle() {
        contentCharLayouts.clear()
        titleCharLayouts.clear()
        reviewLayouts.clear()
        rubyLayouts.clear()
        styledLayouts.clear()
        contrastColors.clear()
    }

    /** 构建时的样式/密度快照是否与当前一致（一致才可复用） */
    fun matches(style: ReaderDrawStyle, density: Density): Boolean =
        this.style == style && this.density == density

    fun textLayout(column: TextColumn): ColumnLayout? {
        val isTitle = column.textLine.isTitle
        val inline = column.style
        if (isTitle || inline == null || !inline.bold && !inline.italic && inline.scale == 1f) {
            val map = if (isTitle) titleCharLayouts else contentCharLayouts
            return map[column.charData] ?: measureText(column.charData, isTitle)
        }
        val entry = styledCacheFor(inline, isTitle)
        return entry.layouts[column.charData] ?: measureStyled(column.charData, inline, isTitle, entry)
    }

    internal fun prepareText(column: TextColumn): Boolean {
        val isTitle = column.textLine.isTitle
        val inline = column.style
        if (isTitle || inline == null || !inline.bold && !inline.italic && inline.scale == 1f) {
            val map = if (isTitle) titleCharLayouts else contentCharLayouts
            if (map.containsKey(column.charData)) return false
            measureText(column.charData, isTitle)
            return true
        }
        val entry = styledCacheFor(inline, isTitle)
        if (entry.layouts.containsKey(column.charData)) return false
        measureStyled(column.charData, inline, isTitle, entry)
        return true
    }

    internal fun measureText(charData: String, isTitle: Boolean): ColumnLayout {
        val layout = textMeasurer.measure(
            charData,
            if (isTitle) style.titleStyle else style.contentStyle,
        )
        val columnLayout = ColumnLayout(
            layout = layout,
            baselineOffset = if (isTitle) titleBaseline else contentBaseline,
            letterSpacingHalf = if (isTitle) titleSpacingHalf else contentSpacingHalf,
        )
        if (isTitle) {
            titleCharLayouts[charData] = columnLayout
        } else {
            contentCharLayouts[charData] = columnLayout
        }
        return columnLayout
    }

    private fun styledCacheFor(inline: InlineStyle, isTitle: Boolean): StyledLayoutCache {
        for (entry in styledLayouts) {
            if (entry.isTitle == isTitle && entry.bold == inline.bold &&
                entry.italic == inline.italic && entry.scale == inline.scale
            ) {
                return entry
            }
        }
        val base = if (isTitle) style.titleStyle else style.contentStyle
        val textStyle = style.styleFor(base, inline)
        val baseline = textMeasurer.measure("水", textStyle).getLineBaseline(0)
        val spacingHalf = with(density) {
            textStyle.fontSize.toPx() * style.letterSpacingEm * 0.5f
        }
        val entry = StyledLayoutCache(
            bold = inline.bold,
            italic = inline.italic,
            scale = inline.scale,
            isTitle = isTitle,
            baselineOffset = baseline,
            letterSpacingHalf = spacingHalf,
        )
        styledLayouts.add(entry)
        return entry
    }

    private fun measureStyled(
        charData: String,
        inline: InlineStyle,
        isTitle: Boolean,
        entry: StyledLayoutCache,
    ): ColumnLayout {
        val base = if (isTitle) style.titleStyle else style.contentStyle
        val layout = textMeasurer.measure(charData, style.styleFor(base, inline))
        val columnLayout = ColumnLayout(
            layout = layout,
            baselineOffset = entry.baselineOffset,
            letterSpacingHalf = entry.letterSpacingHalf,
        )
        entry.layouts[charData] = columnLayout
        return columnLayout
    }

    fun resolveContrastColor(sourceRgb: Int): Int {
        val source = sourceRgb and 0xFFFFFF
        val background = style.bgColor.toArgb() and 0xFFFFFF
        val key = (source.toLong() shl 24) or background.toLong()
        return contrastColors[key] ?: ensureContrast(source, background).also {
            contrastColors[key] = it
        }
    }

    fun reviewLayout(column: ReviewColumn): ColumnLayout? {
        val countText = column.countText
        val cached = reviewLayouts[countText]
        if (cached != null) return cached
        return measureReview(column)
    }

    internal fun measureReview(column: ReviewColumn): ColumnLayout {
        val countText = column.countText
        val lineStyle = if (column.textLine.isTitle) style.titleStyle else style.contentStyle
        val countTextStyle = lineStyle.copy(
            color = style.reviewColor,
            fontSize = style.reviewTextSize,
        )
        val countLayout = textMeasurer.measure(countText, countTextStyle)
        val columnLayout = ColumnLayout(
            layout = countLayout,
            baselineOffset = countLayout.getLineBaseline(0),
            letterSpacingHalf = 0f,
        )
        reviewLayouts[countText] = columnLayout
        return columnLayout
    }

    fun measureRuby(text: String): TextLayoutResult {
        val cached = rubyLayouts[text]
        if (cached != null) return cached
        val layout = textMeasurer.measure(text, style.rubyStyle)
        rubyLayouts[text] = layout
        return layout
    }

    /** 测量失败图片的 alt 说明；无法绘制时返回 null。 */
    fun measureAlt(text: String, maxWidthPx: Int, maxHeightPx: Int): TextLayoutResult? {
        val altStyle = style.contentStyle.copy(
            fontSize = style.contentStyle.fontSize * 0.85f,
            color = style.textColor.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
        )
        val layout = textMeasurer.measure(
            text = text,
            style = altStyle,
            overflow = TextOverflow.Ellipsis,
            constraints = Constraints(
                maxWidth = maxWidthPx.coerceAtLeast(1),
                maxHeight = maxHeightPx.coerceAtLeast(1),
            ),
        )
        if (layout.lineCount == 0 || layout.getLineBottom(0) > maxHeightPx) return null
        return layout
    }

    companion object {
        /** 增量预热每批实际 measure 的字符数（批间 yield 让出主线程） */
        private const val COLUMN_BATCH = 64

        /** 构建期预测量: baseline 折算 + letterSpacing 像素补偿（每套样式各测一次） */
        private class BaselineValues(
            val contentBaseline: Float,
            val titleBaseline: Float,
            val rubyBaseline: Float,
            val contentSpacingHalf: Float,
            val titleSpacingHalf: Float,
        ) {
            companion object {
                fun measure(
                    textMeasurer: TextMeasurer,
                    style: ReaderDrawStyle,
                    density: Density,
                ): BaselineValues {
                    // baseline 折算（每套样式各测一次）: drawText 的 topLeft 是文本框左上角,
                    // 行基线 lineBase 需减去首行 baseline 偏移得到框顶 y (与 app 端 drawText(x, lineBase) 不同)
                    val contentBaseline = textMeasurer.measure("水", style.contentStyle).getLineBaseline(0)
                    val titleBaseline = textMeasurer.measure("水", style.titleStyle).getLineBaseline(0)
                    val rubyBaseline = textMeasurer.measure("水", style.rubyStyle).getLineBaseline(0)
                    // letterSpacing 是 em（字号倍数），折算像素补偿量：fontSizePx * em * 0.5
                    // （组合阶段无 DrawScope.toPx, 用传入密度换算）
                    val contentSpacingHalf = with(density) {
                        style.contentStyle.fontSize.toPx() * style.letterSpacingEm * 0.5f
                    }
                    val titleSpacingHalf = with(density) {
                        style.titleStyle.fontSize.toPx() * style.letterSpacingEm * 0.5f
                    }
                    return BaselineValues(
                        contentBaseline,
                        titleBaseline,
                        rubyBaseline,
                        contentSpacingHalf,
                        titleSpacingHalf,
                    )
                }
            }
        }

        fun build(
            textPage: TextPage,
            textMeasurer: TextMeasurer,
            style: ReaderDrawStyle,
            density: Density,
        ): TextLayoutCache {
            val values = BaselineValues.measure(textMeasurer, style, density)
            val cache = TextLayoutCache(
                contentCharLayouts = HashMap(),
                titleCharLayouts = HashMap(),
                reviewLayouts = HashMap(),
                rubyLayouts = HashMap(),
                styledLayouts = ArrayList(),
                contrastColors = HashMap(),
                textMeasurer = textMeasurer,
                style = style,
                density = density,
                contentBaseline = values.contentBaseline,
                titleBaseline = values.titleBaseline,
                rubyBaseline = values.rubyBaseline,
                contentSpacingHalf = values.contentSpacingHalf,
                titleSpacingHalf = values.titleSpacingHalf,
            )
            fillAll(textPage, cache)
            return cache
        }

        /**
         * 增量构建（预热用）：与 [build] 同一享元 measure 实现（textLayout/reviewLayout
         * 的享元补入路径），每 [COLUMN_BATCH] 个实际新测字符 yield() 一次让出主线程——
         * 不阻塞首帧、不跨线程 measure（Compose TextMeasurer 无文档线程安全保证）。
         */
        suspend fun buildIncremental(
            textPage: TextPage,
            textMeasurer: TextMeasurer,
            style: ReaderDrawStyle,
            density: Density,
        ): TextLayoutCache {
            val values = BaselineValues.measure(textMeasurer, style, density)
            val cache = TextLayoutCache(
                contentCharLayouts = HashMap(),
                titleCharLayouts = HashMap(),
                reviewLayouts = HashMap(),
                rubyLayouts = HashMap(),
                styledLayouts = ArrayList(),
                contrastColors = HashMap(),
                textMeasurer = textMeasurer,
                style = style,
                density = density,
                contentBaseline = values.contentBaseline,
                titleBaseline = values.titleBaseline,
                rubyBaseline = values.rubyBaseline,
                contentSpacingHalf = values.contentSpacingHalf,
                titleSpacingHalf = values.titleSpacingHalf,
            )
            var measured = 0
            for (lineIndex in textPage.lines.indices) {
                val textLine = textPage.lines[lineIndex]
                val columns = textLine.columns
                for (columnIndex in columns.indices) {
                    val column = columns[columnIndex]
                    when (column) {
                        is TextColumn -> {
                            if (cache.prepareText(column)) {
                                if (++measured % COLUMN_BATCH == 0) yield()
                            }
                        }
                        is ReviewColumn -> {
                            if (!cache.reviewLayouts.containsKey(column.countText)) {
                                cache.measureReview(column)
                                if (++measured % COLUMN_BATCH == 0) yield()
                            }
                        }
                        else -> Unit // ButtonColumn 等暂无绘制
                    }
                }
                for (ruby in textLine.rubies) {
                    if (!cache.rubyLayouts.containsKey(ruby.text)) {
                        cache.measureRuby(ruby.text)
                        if (++measured % COLUMN_BATCH == 0) yield()
                    }
                }
            }
            return cache
        }

        private fun fillAll(textPage: TextPage, cache: TextLayoutCache) {
            for (lineIndex in textPage.lines.indices) {
                val textLine = textPage.lines[lineIndex]
                val columns = textLine.columns
                for (columnIndex in columns.indices) {
                    val column = columns[columnIndex]
                    when (column) {
                        is TextColumn -> {
                            cache.prepareText(column)
                        }
                        is ReviewColumn -> {
                            if (!cache.reviewLayouts.containsKey(column.countText)) {
                                cache.measureReview(column)
                            }
                        }
                        else -> Unit // ButtonColumn 等暂无绘制
                    }
                }
                for (ruby in textLine.rubies) {
                    if (!cache.rubyLayouts.containsKey(ruby.text)) {
                        cache.measureRuby(ruby.text)
                    }
                }
            }
        }
    }
}

/** 字符/字素享元缓存项: 布局结果 + 绘制辅助量 (享元模式共享实例)。 */
internal class ColumnLayout(
    val layout: TextLayoutResult,
    val baselineOffset: Float,
    val letterSpacingHalf: Float,
)

internal class StyledLayoutCache(
    val bold: Boolean,
    val italic: Boolean,
    val scale: Float,
    val isTitle: Boolean,
    val baselineOffset: Float,
    val letterSpacingHalf: Float,
) {
    val layouts = HashMap<String, ColumnLayout>()
}

/**
 * 取或建页的逐列 TextLayoutResult 缓存（组合期调用；与 [PageContentCanvas] 的
 * remember 挂载同一挂载点 [TextPage.textLayoutCache]）。
 *
 * 滚动模式单画布三页连排（[ScrollPageView]）在组合期对快照三页调用本函数：
 * 预热窗口内页直接命中，窗口外 miss 时同步全量构建兜底（正常路径由
 * PageLayoutPrewarmEffect 覆盖，仅章装载完成与预热之间的竞态间隙触发）。
 */
internal fun ensureTextLayoutCache(
    textPage: TextPage,
    textMeasurer: TextMeasurer,
    style: ReaderDrawStyle,
    density: Density,
): TextLayoutCache {
    val cached = textPage.textLayoutCache
    if (cached is TextLayoutCache && cached.matches(style, density)) {
        return cached
    }
    return TextLayoutCache.build(textPage, textMeasurer, style, density).also {
        textPage.textLayoutCache = it
    }
}

/**
 * 单页内容绘制主体：与 app 端 `TextPageRender.drawPage` → `TextLine.draw` 对应。
 *
 * 采用分层绘制架构：
 * 1. 基础不可变文字/图片/段评层：[drawBasePageContent]（朗读高亮只在此层换文字色）
 * 2. Overlay 叠加层（选区、批注/关键词、搜索高亮）：[drawOverlayLayers]
 *
 * @param offsetY 整页垂直平移量（px）：滚动模式单画布三页连排用，对照原版
 *   `drawPage(canvas, relativeOffset)` 的页间偏移；0 时不套 translate 零开销
 * @param selection 当前选区状态机（可选，用于动态拖拽划选的 Overlay 投影）
 * @param ttsHighlight 朗读高亮位置（null = 无高亮），绘制期折算成本页高亮行区间
 * @param pagePos 页面在视口中的相对位置索引（滚动模式 0/1/2，默认 0）
 */
internal fun DrawScope.drawPageContent(
    textPage: TextPage,
    style: ReaderDrawStyle,
    layoutCache: TextLayoutCache,
    failedImage: ImageBitmap?,
    offsetY: Float = 0f,
    selection: PageSelectionState? = null,
    ttsHighlight: TTSHighlightOverlay? = null,
    searchHighlight: SearchHighlightOverlay? = null,
    chapterHighlights: List<HighlightOverlay> = emptyList(),
    pagePos: Int = 0,
    renderedImages: (String) -> ImageBitmap? = { null },
) {
    if (offsetY == 0f) {
        drawPageContentInner(
            textPage,
            style,
            layoutCache,
            failedImage,
            selection,
            ttsHighlight,
            searchHighlight,
            chapterHighlights,
            pagePos,
            renderedImages,
        )
    } else {
        translate(left = 0f, top = offsetY) {
            drawPageContentInner(
                textPage,
                style,
                layoutCache,
                failedImage,
                selection,
                ttsHighlight,
                searchHighlight,
                chapterHighlights,
                pagePos,
                renderedImages,
            )
        }
    }
}

/**
 * [drawPageContent] 的零平移主体。
 *
 * @param renderedImages 本渲染位实际持有的图（超出字节预算的图不存缓存, 由当前可见
 *   渲染位持有到离开可见区）
 */
private fun DrawScope.drawPageContentInner(
    textPage: TextPage,
    style: ReaderDrawStyle,
    layoutCache: TextLayoutCache,
    failedImage: ImageBitmap?,
    selection: PageSelectionState? = null,
    ttsHighlight: TTSHighlightOverlay? = null,
    searchHighlight: SearchHighlightOverlay? = null,
    chapterHighlights: List<HighlightOverlay> = emptyList(),
    pagePos: Int = 0,
    renderedImages: (String) -> ImageBitmap? = { null },
) {
    // 1. 基础不可变内容层（文字、图片、段评气泡、基础下划线、朗读/搜索高亮文字色）
    val ttsLines = ttsHighlight?.let { PageOverlayProjector.projectTTS(textPage, it) } ?: IntRange.EMPTY
    drawBasePageContent(
        textPage,
        style,
        layoutCache,
        failedImage,
        ttsLines,
        searchHighlight,
        chapterHighlights,
        renderedImages,
    )

    // 2. 独立叠加绘制层（Overlay 几何投影高亮）
    drawOverlayLayers(textPage, style, selection, searchHighlight, chapterHighlights, pagePos)
}

/**
 * 绘制基础排版内容（文字、图片、段评与静态排版下划线）。
 * 该层为纯粹的排版快照渲染，不包含任何动态选区或高亮背景色块。
 *
 * @param ttsLines 朗读高亮行索引闭区间（[IntRange.EMPTY] = 本页无朗读高亮）：
 *   命中行只换文字色，不画任何矩形（对照 app 端 isReadAloud 行标志的视觉）
 * @param chapterHighlights 批注/关键词命中区间：E-Ink 下本层承担其"字形色 + 行底下划线"
 *   （低 alpha 色块在灰阶屏不可读），由 [drawOverlayLayers] 跳过色块绘制
 */
private fun DrawScope.drawBasePageContent(
    textPage: TextPage,
    style: ReaderDrawStyle,
    layoutCache: TextLayoutCache,
    failedImage: ImageBitmap?,
    ttsLines: IntRange,
    searchHighlight: SearchHighlightOverlay?,
    chapterHighlights: List<HighlightOverlay>,
    renderedImages: (String) -> ImageBitmap?,
) {
    // 基线折算/字间距补偿/字符享元 TextLayoutResult 均已在 [TextLayoutCache] 构建时缓存,
    // 每帧只重放绘制 (drawText(layoutResult, topLeft = Offset(x, y)) 零 measure)。
    val underlineWidth = 1.dp.toPx()
    val bodyTextHeight = textPage.contentPaintTextHeight
    val inlineLineWidth = style.contentStyle.fontSize.toPx() / 16f
    for (lineIndex in textPage.lines.indices) {
        val textLine = textPage.lines[lineIndex]
        val isReadAloud = lineIndex in ttsLines
        val lineTop = textLine.lineTop
        val lineBase = textLine.lineBase
        val lineHeight = textLine.lineBottom - textLine.lineTop
        val descent = lineTop + textLine.extraTop + bodyTextHeight - lineBase
        val underlineY = lineBase + descent * 0.5f
        val strikeY = lineTop + textLine.extraTop + bodyTextHeight / 2f
        var underlineStart = 0f
        var underlineEnd = 0f
        var underlineColor: Color? = null
        var underlineShift = 0f
        var strikeStart = 0f
        var strikeEnd = 0f
        var strikeColor: Color? = null
        var strikeShift = 0f
        fun flushUnderline() {
            val color = underlineColor ?: return
            drawLineUnderline(
                underlineStart, underlineEnd, underlineY + underlineShift, color, inlineLineWidth,
            )
            underlineColor = null
        }
        fun flushStrike() {
            val color = strikeColor ?: return
            drawLineUnderline(strikeStart, strikeEnd, strikeY + strikeShift, color, inlineLineWidth)
            strikeColor = null
        }
        var columnChapterOffset = 0
        for (columnIndex in textLine.columns.indices) {
            val column = textLine.columns[columnIndex]
            when (column) {
                is TextColumn -> {
                    val cached = layoutCache.textLayout(column)
                    if (cached != null) {
                        val columnStart = textLine.chapterPosition + columnChapterOffset
                        val columnEnd = columnStart + column.charData.length
                        val isSearchHit = searchHighlight?.let {
                            PageOverlayProjector.isSearchRangeHit(
                                textPage = textPage,
                                highlight = it,
                                start = columnStart,
                                endExclusive = columnEnd,
                            )
                        } == true
                        // E-Ink: 低 alpha 色块在灰阶屏对比度差, 命中列复用搜索命中的字形色策略
                        val isEInkHighlightHit = style.isEInk && chapterHighlights.any {
                            it.chapterIndex == textPage.chapterIndex &&
                                columnStart < it.endExclusive && columnEnd > it.start
                        }
                        val inline = column.style
                        val textColor = if (isReadAloud || isSearchHit || isEInkHighlightHit) {
                            style.accentColor
                        } else {
                            val rgb = inline?.color
                            if (rgb == null) {
                                style.textColor
                            } else {
                                Color(layoutCache.resolveContrastColor(rgb) or 0xFF000000.toInt())
                            }
                        }
                        val baselineShift = when (inline?.script) {
                            1 -> -0.35f * bodyTextHeight
                            2 -> 0.25f * bodyTextHeight
                            else -> 0f
                        }
                        drawTextColumn(
                            column = column,
                            layout = cached,
                            textColor = textColor,
                            lineBase = lineBase + baselineShift,
                        )
                        if (inline?.underline == true) {
                            if (underlineColor == null) {
                                underlineStart = column.start
                                underlineEnd = column.end
                                underlineColor = textColor
                                underlineShift = baselineShift
                            } else if (underlineColor == textColor && underlineShift == baselineShift) {
                                underlineEnd = column.end
                            } else {
                                flushUnderline()
                                underlineStart = column.start
                                underlineEnd = column.end
                                underlineColor = textColor
                                underlineShift = baselineShift
                            }
                        } else {
                            flushUnderline()
                        }
                        if (inline?.strike == true) {
                            if (strikeColor == null) {
                                strikeStart = column.start
                                strikeEnd = column.end
                                strikeColor = textColor
                                strikeShift = baselineShift
                            } else if (strikeColor == textColor && strikeShift == baselineShift) {
                                strikeEnd = column.end
                            } else {
                                flushStrike()
                                strikeStart = column.start
                                strikeEnd = column.end
                                strikeColor = textColor
                                strikeShift = baselineShift
                            }
                        } else {
                            flushStrike()
                        }
                    } else {
                        flushUnderline()
                        flushStrike()
                    }
                }
                is ImageColumn -> {
                    flushUnderline()
                    flushStrike()
                    drawImageColumn(
                        column = column,
                        lineTop = lineTop,
                        lineHeight = lineHeight,
                        failedImage = failedImage,
                        renderedImage = renderedImages(column.src),
                        style = style,
                        layoutCache = layoutCache,
                    )
                }
                is ReviewColumn -> {
                    flushUnderline()
                    flushStrike()
                    drawReviewColumn(
                        column = column,
                        layout = layoutCache.reviewLayout(column),
                        reviewColor = style.reviewColor,
                        lineTop = lineTop,
                        lineHeight = lineHeight,
                    )
                }
                else -> {
                    flushUnderline()
                    flushStrike()
                }
            }
            columnChapterOffset += if (column is TextColumn) column.charData.length else 1
        }
        flushUnderline()
        flushStrike()
        val hasSearchResult = searchHighlight?.let {
            PageOverlayProjector.isSearchRangeHit(
                textPage = textPage,
                highlight = it,
                start = textLine.chapterPosition,
                endExclusive = textLine.chapterPosition + textLine.charSize,
            )
        } == true
        // E-Ink: 关键词/批注命中行与朗读/搜索命中同款行底下划线 (与 app 端
        // TextLine.drawTextLine 的 isEInkMode 分支一致); 命中列字形色取
        // style.accentColor, E-Ink 主题下与正文同色 (读的是下划线这个可见信号)
        val hasHighlightResult = style.isEInk && chapterHighlights.any {
            it.chapterIndex == textPage.chapterIndex &&
                textLine.chapterPosition < it.endExclusive &&
                textLine.chapterPosition + textLine.charSize > it.start
        }
        if (textLine.rubies.isNotEmpty()) {
            val rubyColor = if (isReadAloud || hasSearchResult || hasHighlightResult) {
                style.accentColor
            } else {
                style.textColor
            }
            for (ruby in textLine.rubies) {
                val layout = layoutCache.measureRuby(ruby.text)
                val width = layout.size.width.toFloat()
                val x = (ruby.start + ruby.end - width) / 2f
                val y = lineTop
                if (x >= size.width || y >= size.height) continue
                drawText(layout, topLeft = Offset(x, y), color = rubyColor)
            }
        }
        if (style.isEInk && (isReadAloud || hasSearchResult || hasHighlightResult)) {
            drawLineUnderline(
                textLine.lineStart + textLine.indentWidth, textLine.lineEnd,
                lineTop + lineHeight - underlineWidth, style.textColor, underlineWidth,
            )
        }
        // 配置项下划线（与 app 端 ReadBookConfig.underline → drawUnderline 一致，图片行不画）
        if (style.underline && !textLine.isImage) {
            drawLineUnderline(
                textLine.lineStart + textLine.indentWidth, textLine.lineEnd,
                lineTop + lineHeight - underlineWidth, style.textColor, underlineWidth
            )
        }
    }
}

/** 波浪线：固定波长/振幅的二次贝塞尔拟合正弦，线色取高亮色不透明档 */
private fun DrawScope.drawWavyLine(
    left: Float,
    right: Float,
    bottom: Float,
    color: Color,
    lineWidth: Float,
) {
    if (right <= left) return
    val wavelength = 12f
    val amplitude = 3f
    val path = Path()
    path.moveTo(left, bottom)
    var x = left
    var dir = 1f
    while (x < right) {
        val mid = minOf(x + wavelength / 2f, right)
        val end = minOf(x + wavelength, right)
        path.quadraticTo(mid, bottom + dir * amplitude, end, bottom)
        x = end
        dir = -dir
    }
    drawPath(path, color, style = Stroke(width = lineWidth))
}

/**
 * 绘制 Overlay 叠加层（全部几何都由 [PageOverlayProjector] 投影，本层只负责涂色）：
 * 1. 批注回显与关键词命中（chapterHighlights）
 * 2. 排版产物自带的搜索命中标记（选区取消后仍留在搜索态的高亮）
 * 3. [PageSelectionState] 交互选区（长按划选、手柄拖拽、搜索跳转选区）
 *
 * 绘制序即层序：选区最后绘制，覆盖在关键词/批注/搜索之上（提交信息声明的"选区最上"）。
 * E-Ink 下关键词/批注不画色块（灰阶屏对比度差），其字形色与行底下划线由
 * [drawBasePageContent] 承担。
 */
private fun DrawScope.drawOverlayLayers(
    textPage: TextPage,
    style: ReaderDrawStyle,
    selection: PageSelectionState? = null,
    searchHighlight: SearchHighlightOverlay? = null,
    chapterHighlights: List<HighlightOverlay> = emptyList(),
    pagePos: Int = 0,
) {
    // 1. 批注回显与关键词命中：外部章内区间，每页独立求交，跨页/分行自然覆盖；
    //    上色画背景色块，线条样式取同色不透明实/波浪/删除线；置于搜索命中之前绘制，
    //    搜索样式优先
    if (chapterHighlights.isNotEmpty() && !style.isEInk) {
        val lineWidth = 1.dp.toPx()
        for (highlight in chapterHighlights) {
            if (highlight.chapterIndex != textPage.chapterIndex) continue
            // 上色: 半透明色块; 线: 所选色不透明档, 不上色时取主题 accent (与 E-Ink 命中信号同源)
            val blockColor = highlight.color?.let(::Color)
            val lineColor = highlight.color?.let { Color(it).copy(alpha = 1f) } ?: style.accentColor
            PageOverlayProjector.projectHighlight(textPage, highlight) { l, t, r, b, lineIndex ->
                blockColor?.let {
                    drawRect(color = it, topLeft = Offset(l, t), size = Size(r - l, b - t))
                }
                when (highlight.lineStyle) {
                    HighlightLineStyle.UNDERLINE -> drawLine(
                        color = lineColor,
                        start = Offset(l, b - lineWidth / 2f),
                        end = Offset(r, b - lineWidth / 2f),
                        strokeWidth = lineWidth,
                    )

                    HighlightLineStyle.WAVY -> drawWavyLine(l, r, b - lineWidth, lineColor, lineWidth)

                    HighlightLineStyle.STRIKETHROUGH -> drawLine(
                        color = lineColor,
                        start = Offset(l, (t + b) / 2f),
                        end = Offset(r, (t + b) / 2f),
                        strokeWidth = lineWidth,
                    )
                }
            }
        }
    }

    // 2. 搜索命中是外部章内区间；每页独立求交，跨页结果自然覆盖所有涉及页面
    if (searchHighlight != null) {
        val searchColor = style.searchColor
        PageOverlayProjector.projectSearchResult(textPage, searchHighlight) { l, t, r, b, _ ->
            drawRect(color = searchColor, topLeft = Offset(l, t), size = Size(r - l, b - t))
        }
    }

    // 3. 绘制手势选择状态机投影（拖拽热路径：边投影边画，零 List/矩形对象分配）；
    //    最后绘制 = 最上层，选中含关键词/批注的正文时选区底色不被其覆盖
    if (selection != null && selection.isActive) {
        val selectedColor = style.selectedColor
        PageOverlayProjector.projectSelectionState(textPage, selection, pagePos) { l, t, r, b, _ ->
            drawRect(color = selectedColor, topLeft = Offset(l, t), size = Size(r - l, b - t))
        }
    }
}

/**
 * 把 [PageSelectionState] 的当前选区投影到 [pagePos] 页并逐个 emit 高亮矩形。
 *
 * 留在 sharedUiMain（而非 projector 本体）：[PageSelectionState] 不在 commonMain；
 * 本函数只做"页维度门控 + 行列钳制"，几何算法走 [PageOverlayProjector.projectSelection]。
 */
inline fun PageOverlayProjector.projectSelectionState(
    textPage: TextPage,
    selectionState: PageSelectionState,
    pagePos: Int = 0,
    emit: (left: Float, top: Float, right: Float, bottom: Float, lineIndex: Int) -> Unit,
) {
    if (!selectionState.isActive || !selectionState.start.isValid || !selectionState.end.isValid) return
    val lines = textPage.lines
    if (lines.isEmpty()) return
    val s = selectionState.start
    val e = selectionState.end
    val forward = s.compareTo(e) <= 0
    val start = if (forward) s else e
    val end = if (forward) e else s
    if (pagePos < start.pagePos || pagePos > end.pagePos) return

    val onStartPage = pagePos == start.pagePos
    val onEndPage = pagePos == end.pagePos
    projectSelection(
        textPage = textPage,
        startLineIndex = if (onStartPage) start.lineIndex.coerceIn(0, lines.lastIndex) else 0,
        startColIndex = if (onStartPage) start.columnIndex else 0,
        endLineIndex = if (onEndPage) end.lineIndex.coerceIn(0, lines.lastIndex) else lines.lastIndex,
        // 非终点页：整行选中（列上界由 projectSelection 按各行 lastIndex 钳制）
        endColIndex = if (onEndPage) end.columnIndex else Int.MAX_VALUE,
        emit = emit,
    )
}

private fun DrawScope.drawLineUnderline(
    startX: Float,
    endX: Float,
    y: Float,
    color: Color,
    strokeWidth: Float,
) {
    drawLine(
        color = color,
        start = Offset(startX, y),
        end = Offset(endX, y),
        strokeWidth = strokeWidth,
    )
}

/**
 * 绘制文字列：对应 app 端 `ColumnRender.drawTextColumn` 的文字绘制部分。
 *
 * 文字位置：x = column.start + letterSpacingHalf（API35+ 补偿口径）+ column.drawOffsetX
 * （标点挤压裁左半的字形左移量，未挤压为 0），
 * y = lineBase - baselineOffset（drawText topLeft 是文本框左上角，lineBase 折算回框顶）。
 *
 * 选中高亮与搜索背景已解耦至 [drawOverlayLayers] 独立绘制（按列盒，不跟随字形偏移）。
 */
private fun DrawScope.drawTextColumn(
    column: TextColumn,
    layout: ColumnLayout,
    textColor: Color,
    lineBase: Float,
) {
    val x = column.start + layout.letterSpacingHalf + column.drawOffsetX
    val y = lineBase - layout.baselineOffset
    // 越界保护 (对照原版 Android Canvas.drawText: 越界不绘制也不崩):
    // drawText(layoutResult) 内部用 `scopeSize - topLeft` 算文本约束, topLeft 超出画布时
    // 约束为负直接抛 IllegalArgumentException (maxWidth must be >= minWidth)。
    // 窗口 resize / 翻页动画期间旧排版数据可能暂时超出画布, 完全越界时跳过, 部分可见时正常画。
    if (x >= size.width || y >= size.height) return
    // 缓存布局零 measure 重放; 朗读/搜索高亮色在绘制期覆盖 (官方 drawText 重载:
    // 颜色不参与布局, 只改 paint.color 重放 glyph)。高亮变化零 measure 纯重绘,
    // 视觉与原"颜色固化进布局"一致 (同判定同色值)
    drawText(layout.layout, topLeft = Offset(x, y), color = textColor)
}

/**
 * 绘制图片列：对应 app 端 `ColumnRender.drawImageColumn`。
 *
 * 位图取自 [ReaderImageCache]，
 * 被 LRU 淘汰时由本渲染位在组合阶段经单飞重新取图，新图进表后自增 version 触发重绘。
 * 超出字节预算的图不进表, 由本渲染位（组合内的持有）自己持有, 随页/槽离开即释放;
 * 多个同时可见的图各持各的，不会互相顶掉。
 *
 * 未取到图时不铺底色；取图失败（含空 src）优先在框内绘制 alt 说明，
 * 无法绘制说明或无说明时绘制 image_loading_error 错误图
 * （对照 app 端 ImageProvider 的 errorBitmap，按原图占位矩形等比居中）。
 *
 * 缩放比例：保持原图宽高比，按 containerW/containerH 中较小者缩放，
 * 居中放置（与 app 端 `ImageDrawCache.updateDrawCache` 算法一致）。
 */
private fun DrawScope.drawImageColumn(
    column: ImageColumn,
    lineTop: Float,
    lineHeight: Float,
    failedImage: ImageBitmap?,
    renderedImage: ImageBitmap?,
    style: ReaderDrawStyle,
    layoutCache: TextLayoutCache,
) {
    val containerW = column.end - column.start
    val containerH = lineHeight
    val src = column.src
    // 先取本渲染位实际持有的图（超出字节预算、未进缓存的由它持有）
    val bitmap = renderedImage ?: if (src.isBlank()) null else ReaderImageCache.peek(src)
    if (bitmap == null) {
        val failed = src.isBlank() || ReaderImageCache.isFailed(src)
        drawImagePlaceholder(
            column.start, lineTop, containerW, containerH, failed, failedImage,
            column.alt, style, layoutCache,
        )
        return
    }
    val bW = bitmap.width.toFloat()
    val bH = bitmap.height.toFloat()
    if (bW <= 0f || bH <= 0f) return
    val drawScale = (containerW / bW).coerceAtMost(containerH / bH)
    val finalW = bW * drawScale
    val finalH = bH * drawScale
    val offsetX = (containerW - finalW) / 2f
    val offsetY = (containerH - finalH) / 2f
    drawImage(
        image = bitmap,
        dstOffset = IntOffset(
            x = (column.start + offsetX).toInt(),
            y = (lineTop + offsetY).toInt(),
        ),
        dstSize = IntSize(
            width = finalW.toInt().coerceAtLeast(1),
            height = finalH.toInt().coerceAtLeast(1),
        ),
    )
}

/** 图片占位：未取到图时不铺底色；失败时优先画 alt 说明，无法绘制或无说明则画错误图。 */
private fun DrawScope.drawImagePlaceholder(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    failed: Boolean,
    errorImage: ImageBitmap?,
    alt: String,
    style: ReaderDrawStyle,
    layoutCache: TextLayoutCache,
) {
    if (width <= 0f || height <= 0f) return
    if (!failed) return
    val trimmedAlt = alt.trim()
    val altLayout = if (trimmedAlt.isEmpty()) null else {
        layoutCache.measureAlt(trimmedAlt, (width - 8f).toInt(), height.toInt())
    }
    if (altLayout != null) {
        val altW = altLayout.size.width.toFloat()
        val altH = altLayout.size.height.toFloat()
        val x = left + (width - altW) / 2f
        val y = top + ((height - altH) / 2f).coerceAtLeast(0f)
        clipRect(left = left, top = top, right = left + width, bottom = top + height) {
            drawText(altLayout, topLeft = Offset(x, y), color = style.textColor.copy(alpha = 0.7f))
        }
        return
    }
    val image = errorImage ?: return
    val scale = (width / image.width).coerceAtMost(height / image.height)
    val drawW = image.width * scale
    val drawH = image.height * scale
    drawImage(
        image = image,
        dstOffset = IntOffset(
            x = (left + (width - drawW) / 2f).toInt(),
            y = (top + (height - drawH) / 2f).toInt(),
        ),
        dstSize = IntSize(
            width = drawW.toInt().coerceAtLeast(1),
            height = drawH.toInt().coerceAtLeast(1),
        ),
    )
}

/**
 * 绘制段评气泡：对应 app 端 `ColumnRender.drawReviewColumn`。
 *
 * 简化版：用 drawCircle 画外圈（与 app 端 ReviewIcon 椭圆形状近似），
 * 居中绘制 count 文字。app 端精确的胶囊气泡 + 数字字号缓存留待后续下沉。
 * 颜色/字号取 [ReaderDrawStyle]（对应 app 端 reviewPaint = 正文色 60% + 0.45 倍字号）。
 */
private fun DrawScope.drawReviewColumn(
    column: ReviewColumn,
    layout: ColumnLayout?,
    reviewColor: Color,
    lineTop: Float,
    lineHeight: Float,
) {
    if (column.count <= 0) return
    val containerW = column.end - column.start
    val radius = minOf(containerW, lineHeight) * 0.45f
    val centerX = column.start + containerW / 2f
    val centerY = lineTop + lineHeight / 2f
    drawCircle(
        color = reviewColor.copy(alpha = reviewColor.alpha * 0.33f),
        radius = radius,
        center = Offset(centerX, centerY),
    )
    drawCircle(
        color = reviewColor,
        radius = radius,
        center = Offset(centerX, centerY),
        style = Stroke(width = 1.5f),
    )
    // 数字居中绘制：drawText topLeft 是文本框左上角,
    // 用缓存 layout 的实际宽高折算到圆心使文字视觉居中 (TextLayoutCache.build 已 measure)
    val layout = layout ?: return
    val textWidth = layout.layout.size.width.toFloat()
    val textHeight = layout.layout.size.height.toFloat()
    val countTopLeft = Offset(
        centerX - textWidth / 2f,
        centerY - textHeight / 2f,
    )
    // 越界保护：同 [drawTextColumn]，约束为负会抛异常（resize/翻页动画期间旧排版可能越界）
    if (countTopLeft.x >= size.width || countTopLeft.y >= size.height) return
    // 缓存布局零 measure 重放
    drawText(layout.layout, topLeft = countTopLeft)
}

/**
 * 正文图失败占位位图: 组合期解码一次并缓存。
 *
 * Canvas 的绘制期不能加载资源, 每帧解码又是纯浪费; 解码完成后重组触发重绘, 失败图才画得出来。
 */
@Composable
internal fun rememberImageErrorPlaceholder(): ImageBitmap? =
    produceState<ImageBitmap?>(null) {
        value = runCatching {
            Res.readBytes("drawable/image_loading_error.png").decodeToImageBitmap()
        }.getOrNull()
    }.value
