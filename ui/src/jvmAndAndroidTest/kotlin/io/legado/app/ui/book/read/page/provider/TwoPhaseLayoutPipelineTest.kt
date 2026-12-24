package io.legado.app.ui.book.read.page.provider

import io.legado.app.data.entities.Book
import io.legado.app.ui.book.read.page.entities.column.ImageColumn
import io.legado.app.ui.book.read.page.entities.column.TextColumn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 固定字宽度量器（纯 JVM fake）：ASCII 半宽、其余全宽，字高固定。
 * 排版金样全靠它把「测量」这一变量钉死，断言才能写成手推出来的整数。
 */
internal class FixedWidthMeasurer(
    override val textSizePx: Float = 10f,
    override val letterSpacingPx: Float = 0f,
    override val descent: Float = 2f,
    override val ascent: Float = -8f,
    override val leading: Float = 0f,
) : TextMeasurer {

    override fun measureGlyphWidths(text: String, widths: FloatArray) {
        val last = minOf(text.length, widths.size) - 1
        for (i in 0..last) widths[i] = widthOf(text[i])
    }

    override fun measureWidth(text: String): Float {
        var sum = 0f
        for (c in text) sum += widthOf(c)
        return sum
    }

    private fun widthOf(c: Char): Float = if (c.code < 128) textSizePx / 2f else textSizePx
}

/**
 * 两阶段排版管线金样：Phase 1（[ParagraphLayoutEngine.layoutParagraph]）与
 * Phase 2（[PaginationEngine.paginate]）的等价性与分页边界。
 *
 * 固定字宽 10px / 可视宽 100px ⇒ 一行恰好 10 个全角字；字高 10px。
 */
class TwoPhaseLayoutPipelineTest {

    private val measurer = FixedWidthMeasurer()

    /** 10 个互不相同的全角字，拼接后每 10 字一行，便于手推断行位置。 */
    private val group = "甲乙丙丁戊己庚辛壬癸"

    private fun bodyParagraph(
        text: String,
        cache: ParagraphLayoutCache? = null,
        paragraphNum: Int = 1,
        indent: String = "",
        indentCharWidth: Float = 0f,
        visibleWidth: Int = 100,
        hangFirstPunctuation: Boolean = false,
    ) = ParagraphLayoutEngine.layoutParagraph(
        text = text,
        measurer = measurer,
        visibleWidth = visibleWidth,
        paragraphIndent = indent,
        indentCharWidth = indentCharWidth,
        isTitle = false,
        isFirstLine = true,
        paragraphNum = paragraphNum,
        textHeight = 10f,
        descent = 2f,
        cache = cache,
        fontKey = "body",
        hangFirstPunctuation = hangFirstPunctuation,
    )

    private fun titleParagraph(
        centerTitle: Boolean,
        cache: ParagraphLayoutCache?,
        text: String = "第一章标题",
    ) = ParagraphLayoutEngine.layoutParagraph(
        text = text,
        measurer = measurer,
        visibleWidth = 100,
        paragraphIndent = "",
        isTitle = true,
        isFirstLine = true,
        paragraphNum = 0,
        centerTitle = centerTitle,
        textHeight = 10f,
        descent = 2f,
        cache = cache,
        fontKey = "title",
    )

    private fun config(
        visibleHeight: Int,
        lineSpacingExtra: Float = 1f,
        paragraphSpacing: Int = 0,
        endPadding: Int = 0,
        doublePage: Boolean = false,
        paddingLeft: Int = 0,
        viewWidth: Int = 100,
    ) = PaginationConfig(
        visibleWidth = 100,
        visibleHeight = visibleHeight,
        paddingLeft = paddingLeft,
        paddingTop = 0,
        viewWidth = viewWidth,
        lineSpacingExtra = lineSpacingExtra,
        paragraphSpacing = paragraphSpacing,
        textHeight = 10f,
        endPadding = endPadding,
        doublePage = doublePage,
        textFullJustify = false,
    )

    /**
     * 段首标点悬挂：首行缩进后的开始夹注符号挂进缩进空间，被夹注正文仍从标准缩进位起笔。
     *
     * fixed 字宽 10px ⇒ 缩进 2 字 = 20px，引号被阶段 0 裁成半字 5px。
     * 关闭时正文从 25px 起，开启后缩进让出那 5px（15px），正文回到 20px。
     */
    @Test
    fun `段首开始夹注悬挂让出缩进宽度`() {
        val text = "　　“" + group
        val off = bodyParagraph(text, indent = "　　", indentCharWidth = 10f)
        val on = bodyParagraph(text, indent = "　　", indentCharWidth = 10f, hangFirstPunctuation = true)
        val offLine = off.lines.first()
        val onLine = on.lines.first()
        assertEquals(20f, offLine.indentWidth, 0f)
        assertEquals(15f, onLine.indentWidth, 0f)
        // 引号已是半字宽，两个开关下正文起点分别为 25px / 20px（与其它行缩进位一致）
        assertEquals(5f, onLine.widths.first(), 0f)
        assertEquals(
            offLine.indentWidth + offLine.widths.first(),
            onLine.indentWidth + onLine.widths.first() + 5f,
            0f,
        )
        assertEquals(20f, onLine.indentWidth + onLine.widths.first(), 0f)
    }

    /** 段首缩进后是普通文字（非开始夹注）时开关无效果。 */
    @Test
    fun `段首非标点不悬挂`() {
        val text = "　　" + group
        val off = bodyParagraph(text, indent = "　　", indentCharWidth = 10f)
        val on = bodyParagraph(text, indent = "　　", indentCharWidth = 10f, hangFirstPunctuation = true)
        assertEquals(off.lines.first().indentWidth, on.lines.first().indentWidth, 0f)
        assertEquals(20f, on.lines.first().indentWidth, 0f)
    }

    /** 缩进一字时同样只让出标点自身宽度（1 字缩进 10px，引号半字 5px）。 */
    @Test
    fun `缩进一字时悬挂让出标点宽度`() {
        val text = "　“" + group
        val on = bodyParagraph(text, indent = "　", indentCharWidth = 10f, hangFirstPunctuation = true)
        assertEquals(5f, on.lines.first().indentWidth, 0f)
        assertEquals(10f, on.lines.first().indentWidth + on.lines.first().widths.first(), 0f)
    }

    /** 无几何缩进（无段首缩进）时开关无效果：没有空间可借。 */
    @Test
    fun `无缩进时悬挂无效果`() {
        val text = "“" + group
        val off = bodyParagraph(text)
        val on = bodyParagraph(text, hangFirstPunctuation = true)
        assertEquals(0f, off.lines.first().indentWidth, 0f)
        assertEquals(off.lines.first().indentWidth, on.lines.first().indentWidth, 0f)
    }

    /**
     * 段首标点悬挂参与折行缓存键：同一段落开关两态不能互相命中缓存。
     */
    @Test
    fun `悬挂开关进折行缓存键`() {
        val cache = ParagraphLayoutCache()
        val text = "　　“" + group
        val off = bodyParagraph(text, cache = cache, indent = "　　", indentCharWidth = 10f)
        val on = bodyParagraph(
            text,
            cache = cache,
            indent = "　　",
            indentCharWidth = 10f,
            hangFirstPunctuation = true,
        )
        assertEquals(20f, off.lines.first().indentWidth, 0f)
        assertEquals(15f, on.lines.first().indentWidth, 0f)
    }

    /**
     * 走缓存与不走缓存必须产出逐字段相等的 [ParagraphLineMetrics]（含几何缩进首行），
     * 且第二次同参调用只命中缓存不重算。
     */
    @Test
    fun `有无缓存两条路径的段落度量逐字段相等`() {
        val text = "　　" + group.repeat(2)
        val noCache = bodyParagraph(text, cache = null, indent = "　　", indentCharWidth = 10f)

        val cache = ParagraphLayoutCache()
        val first = bodyParagraph(text, cache = cache, indent = "　　", indentCharWidth = 10f)
        val second = bodyParagraph(text, cache = cache, indent = "　　", indentCharWidth = 10f)

        assertEquals(noCache, first)
        assertEquals(noCache, second)
        assertEquals(1L, cache.missCount)
        assertEquals(1L, cache.hitCount)
        // 首行扣掉两个缩进簇：words 只剩 8 个，indentWidth 记 20px
        assertEquals(3, noCache.lineCount)
        assertEquals(8, noCache.lines[0].words.size)
        assertEquals(20f, noCache.lines[0].indentWidth, 0f)
        assertEquals(2, noCache.lines[0].indentLength)
        assertEquals(80f, noCache.lines[0].desiredWidth, 0f)
    }

    /**
     * 「行距边距微秒级响应」的前提：行距 / 段距 / 视口高度都不进缓存键，
     * 换 Y 轴参数时 Phase 1 全部命中缓存、断行结果一字不变，只有分页切点变。
     */
    @Test
    fun `只改 Y 轴参数不重算 Phase 1 且断行结果不变`() = runBlocking {
        val text = group.repeat(6)
        val cache = ParagraphLayoutCache()
        val configs = listOf(
            config(visibleHeight = 25),
            config(visibleHeight = 45, paragraphSpacing = 6),
            config(visibleHeight = 100, lineSpacingExtra = 1.8f, paragraphSpacing = 12),
        )

        val lineTexts = configs.map { cfg ->
            val metrics = bodyParagraph(text, cache = cache)
            assertEquals(6, metrics.lineCount)
            PaginationEngine.paginate(listOf(metrics), cfg)
                .flatMap { page -> page.lines.map { it.text } }
        }

        assertEquals(1L, cache.missCount)
        assertEquals(2L, cache.hitCount)
        assertEquals(lineTexts[0], lineTexts[1])
        assertEquals(lineTexts[0], lineTexts[2])

        // Y 轴参数确实改变了切页结果（否则上面的相等断言毫无意义）
        val pagesTight = PaginationEngine.paginate(listOf(bodyParagraph(text, cache)), configs[0])
        val pagesLoose = PaginationEngine.paginate(listOf(bodyParagraph(text, cache)), configs[2])
        assertTrue(pagesTight.size > pagesLoose.size)
    }

    /**
     * titleMode 切换（居中↔居左）走的是同一段标题文本，centerTitle 必须进缓存键，
     * 否则第二次会复用到错误的居中标记。两个方向各自 miss 一次，同参再来才命中。
     */
    @Test
    fun `切换标题居中不复用错误的 centerTitle`() {
        val cache = ParagraphLayoutCache()

        val centered = titleParagraph(centerTitle = true, cache = cache)
        val left = titleParagraph(centerTitle = false, cache = cache)
        val centeredAgain = titleParagraph(centerTitle = true, cache = cache)

        assertTrue(centered.lines.isNotEmpty())
        assertTrue(centered.lines.all { it.centerTitle })
        assertTrue(left.lines.none { it.centerTitle })
        assertTrue(centeredAgain.lines.all { it.centerTitle })
        assertEquals(2L, cache.missCount)
        assertEquals(1L, cache.hitCount)
    }

    /**
     * 阶段 0 在断行之前就定稿宽度：句中 `：“` 的 `“` 裁左半（5px）并记下 -5px 绘制偏移。
     * 这正是 clreq 6.1.1「挤压先于禁则」的可观测结果。
     */
    @Test
    fun `句中冒号引号在断行前挤压宽度`() {
        val line = bodyParagraph("甲乙：“丙丁").lines.single()

        assertEquals(listOf(10f, 10f, 10f, 5f, 10f, 10f), line.widths)
        assertEquals(listOf(0f, 0f, 0f, -5f, 0f, 0f), line.drawOffsets)
        assertEquals(55f, line.desiredWidth, 0f)
    }

    /**
     * 阶段 2 行首挤压：`“` 顶到行首 → 裁左半 + 偏移，行宽从 100 收到 95（两端对齐据此拉伸）；
     * 次行不带偏移数组。
     *
     * 正文取 12 字而非 10 字：末行若只剩一个字会触发 [LineBreaker] 的孤字修正（clreq 7.1.2）
     * 从首行取字下移，那是另一条金样的事，这里留足字数让首行切片保持满行。
     */
    @Test
    fun `行首开始夹注在度量里留下裁半宽与绘制偏移`() {
        val metrics = bodyParagraph("“甲乙丙丁戊己庚辛壬癸子丑")

        assertEquals(2, metrics.lineCount)
        val first = metrics.lines[0]
        assertEquals(10, first.words.size)
        assertEquals(5f, first.widths[0], 0f)
        assertEquals(List(10) { idx -> if (idx == 0) -5f else 0f }, first.drawOffsets)
        assertEquals(95f, first.desiredWidth, 0f)
        assertNull(metrics.lines[1].drawOffsets)
    }

    private fun imageParagraph(style: String, width: Float, height: Float, num: Int = 2) =
        ParagraphLineMetrics.createImage(
            img = ImgData(src = "img-$num.jpg", style = style, onclick = ""),
            width = width,
            height = height,
            paragraphNum = num,
        )

    /** 行盒底边恰好等于 visibleHeight 不换页（判据是严格 `>`），少 1px 就必须换页。 */
    @Test
    fun `一行恰好填满可视高不换页`() = runBlocking {
        val metrics = bodyParagraph(group.repeat(4))
        assertEquals(4, metrics.lineCount)

        val exact = PaginationEngine.paginate(listOf(metrics), config(visibleHeight = 30))
        assertEquals(2, exact.size)
        assertEquals(3, exact[0].lineSize)
        assertEquals(listOf(0f, 10f, 20f), exact[0].lines.map { it.lineTop })
        assertEquals(1, exact[1].lineSize)

        val short = PaginationEngine.paginate(listOf(metrics), config(visibleHeight = 29))
        assertEquals(2, short.size)
        assertEquals(2, short[0].lineSize)
        assertEquals(2, short[1].lineSize)
    }

    /**
     * FULL 图片：装得下就贴着当前 durY 排在同页，装不下才整页下移到新页页首。
     * 图片列按可视区居中，X 由 (visibleWidth - imageWidth) / 2 决定。
     */
    @Test
    fun `FULL 图片装不下才翻页`() = runBlocking {
        val paragraphs = listOf(
            bodyParagraph(group),
            imageParagraph(Book.imgStyleFull, width = 60f, height = 50f, num = 2),
            imageParagraph(Book.imgStyleFull, width = 60f, height = 50f, num = 3),
        )

        val pages = PaginationEngine.paginate(paragraphs, config(visibleHeight = 100))

        assertEquals(2, pages.size)
        // 第一张紧跟正文行（durY=10），50 <= 100-10 故不翻页
        assertEquals(2, pages[0].lineSize)
        assertTrue(pages[0].lines[1].isImage)
        assertEquals(10f, pages[0].lines[1].lineTop, 0f)
        assertEquals(60f, pages[0].lines[1].lineBottom, 0f)
        assertEquals(60f, pages[0].height, 0f)
        val column = pages[0].lines[1].columns.single() as ImageColumn
        assertEquals(20f, column.start, 0f)
        assertEquals(80f, column.end, 0f)
        assertEquals("img-2.jpg", column.src)
        // 第二张剩余空间只有 40，必须落到新页页首
        assertEquals(1, pages[1].lineSize)
        assertEquals(0f, pages[1].lines[0].lineTop, 0f)
        assertEquals(50f, pages[1].lines[0].lineBottom, 0f)
        assertEquals(50f, pages[1].height, 0f)
    }

    /** SINGLE 图片独占整页并垂直居中，其后正文必须再翻一页（durY 被顶到 visibleHeight）。 */
    @Test
    fun `SINGLE 图片独占整页且垂直居中`() = runBlocking {
        val paragraphs = listOf(
            bodyParagraph(group, paragraphNum = 1),
            imageParagraph(Book.imgStyleSingle, width = 60f, height = 40f, num = 2),
            bodyParagraph(group, paragraphNum = 3),
        )

        val pages = PaginationEngine.paginate(paragraphs, config(visibleHeight = 100))

        assertEquals(3, pages.size)
        assertEquals(1, pages[1].lineSize)
        val imageLine = pages[1].lines.single()
        assertTrue(imageLine.isImage)
        assertEquals(30f, imageLine.lineTop, 0f)
        assertEquals(70f, imageLine.lineBottom, 0f)
        assertEquals(100f, pages[1].height, 0f)
        assertEquals(1, pages[2].lineSize)
    }

    /** 双页：左栏排满切右栏（同页 Y 归零、isLeftLine 转 false），右栏排满才真正翻页。 */
    @Test
    fun `双页左右栏切换后才翻页`() = runBlocking {
        val metrics = bodyParagraph(group.repeat(8))
        assertEquals(8, metrics.lineCount)

        val pages = PaginationEngine.paginate(
            listOf(metrics),
            config(visibleHeight = 30, doublePage = true, paddingLeft = 10, viewWidth = 240),
        )

        assertEquals(2, pages.size)
        assertEquals(6, pages[0].lineSize)
        assertEquals(3, pages[0].leftLineSize)
        assertTrue(pages[0].lines.take(3).all { it.isLeftLine })
        assertTrue(pages[0].lines.drop(3).none { it.isLeftLine })
        // 右栏第一行回到页顶，起始 X 挪到中缝右侧
        assertEquals(0f, pages[0].lines[3].lineTop, 0f)
        assertEquals(130f, pages[0].lines[3].startX, 0f)
        assertEquals(2, pages[1].lineSize)
        assertTrue(pages[1].lines.all { it.isLeftLine })
    }

    /** endPadding 只加在末页页高上（末页 height 不足 durY+endPadding 时抬到该值）。 */
    @Test
    fun `endPadding 只抬高末页页高`() = runBlocking {
        val metrics = bodyParagraph(group)

        val noPadding = PaginationEngine.paginate(listOf(metrics), config(visibleHeight = 100))
        assertEquals(10f, noPadding.single().height, 0f)

        val padded = PaginationEngine.paginate(
            listOf(metrics),
            config(visibleHeight = 100, endPadding = 13),
        )
        assertEquals(23f, padded.single().height, 0f)
    }

    private fun inlineImageParagraph(images: List<ImgData>) =
        ParagraphLayoutEngine.layoutParagraph(
            text = "甲" + ChapterContentParserShared.srcReplaceChar + "乙",
            measurer = measurer,
            visibleWidth = 100,
            paragraphIndent = "",
            isTitle = false,
            paragraphNum = 1,
            textHeight = 10f,
            descent = 2f,
            images = images,
        )

    /** 行内图片：只有占位符消费图片队列，普通字绝不许把队首图片吞掉。 */
    @Test
    fun `只有图片占位符消费图片队列`() = runBlocking {
        val img = ImgData(src = "inline.jpg", style = "", onclick = "zoom()")
        val pages = PaginationEngine.paginate(
            listOf(inlineImageParagraph(listOf(img))),
            config(visibleHeight = 100),
        )

        val columns = pages.single().lines.single().columns
        assertEquals(3, columns.size)
        assertEquals("甲", (columns[0] as TextColumn).charData)
        assertEquals("inline.jpg", (columns[1] as ImageColumn).src)
        assertEquals("乙", (columns[2] as TextColumn).charData)
    }

    /** 占位符没有配对图片时退回文本列，不发空 src 的图片列（否则渲染侧会去加载空地址）。 */
    @Test
    fun `无配图的占位符退回文本列`() = runBlocking {
        val pages = PaginationEngine.paginate(
            listOf(inlineImageParagraph(emptyList())),
            config(visibleHeight = 100),
        )

        val columns = pages.single().lines.single().columns
        assertEquals(3, columns.size)
        assertTrue(columns.none { it is ImageColumn })
        assertEquals(ChapterContentParserShared.srcReplaceChar, (columns[1] as TextColumn).charData)
    }

    /**
     * 中西间距恰好在断行处时行尾空白清理：
     * 汉字「戊」与西文「A」之间注入 1/4 汉字宽（2.5px），但在「戊」与「A」之间断行时，
     * 上一行末尾残留的 2.5px 必须被扣除，使第一行期望宽度与各字宽精确等于 50px（5 个汉字），
     * 不残留行尾空白。
     */
    @Test
    fun `中西间距恰在断行处时行尾空白清理`() {
        // 输入末行需实质字符 ≥2 ("A汉"): 单孤字会触发 fixOrphanLastLine 把"戊"下移,
        // 与本用例要验证的行尾空白清理语义冲突 (原输入 "甲乙丙丁戊A" 自落地起必红)
        val paragraph = bodyParagraph("甲乙丙丁戊A汉", visibleWidth = 53)
        assertEquals(2, paragraph.lines.size)
        val line0 = paragraph.lines[0]
        val line1 = paragraph.lines[1]
        assertEquals("甲乙丙丁戊", line0.text)
        assertEquals("A汉", line1.text)
        assertEquals(50f, line0.desiredWidth, 0.001f)
        assertEquals(listOf(10f, 10f, 10f, 10f, 10f), line0.widths)
    }

    /** a=L：左对齐、不缩进、不做两端对齐。 */
    @Test
    fun `a=L 左对齐不缩进不两端对齐`() = runBlocking {
        val metrics = ParagraphLayoutEngine.layoutParagraph(
            text = group.repeat(2),
            measurer = measurer,
            visibleWidth = 95,
            paragraphIndent = "　　",
            indentCharWidth = 10f,
            isTitle = false,
            isFirstLine = true,
            paragraphNum = 1,
            textHeight = 10f,
            descent = 2f,
            align = 3,
        )
        assertEquals(0, metrics.lines.first().indentLength)
        assertEquals(0f, metrics.lines.first().indentWidth, 0f)

        val page = PaginationEngine.paginate(
            listOf(metrics),
            config(visibleHeight = 100).copy(
                visibleWidth = 95,
                textFullJustify = true,
                cnCharWidth = 10f,
            ),
        ).first()
        val firstLine = page.lines.first()
        assertTrue(firstLine.columns.none { it is TextColumn && it.charData == "　" })
        assertEquals(0f, firstLine.columns.first().start, 0f)
        assertEquals(90f, firstLine.columns.last().end, 0f)
    }

    private class FixedImageResolver(
        private val sizes: Map<String, ImageSize>,
    ) : ImageResolver {
        override suspend fun getImageSize(src: String): ImageSize = sizes.getValue(src)
    }

    private suspend fun layoutWithImageStyle(
        imageStyle: String,
        paragraphs: List<ParsedParagraph>,
        resolver: ImageResolver,
        maxImageWidthPx: Int,
    ) = SimpleChapterLayout(
        measurer = measurer,
        visibleWidth = 200,
        visibleHeight = 400,
        paddingLeft = 0,
        paddingTop = 0,
        textHeight = 10f,
        descent = 2f,
        lineSpacingExtra = 1f,
        paragraphSpacing = 0,
        titleTopSpacing = 0,
        titleBottomSpacing = 0,
        paragraphIndent = "",
        textFullJustify = false,
        maxImageWidthPx = maxImageWidthPx,
    ).layout(
        displayTitle = "",
        contents = emptyList(),
        chapterIndex = 0,
        chapterSize = 1,
        parsedParagraphs = paragraphs,
        imageResolver = resolver,
        imageStyle = imageStyle,
    )

    /** DEFAULT/FULL 受 maxImageWidthPx 限制宽图且不放大图；SINGLE 不受此限制。 */
    @Test
    fun `DEFAULT FULL 模式 maxImageWidthPx 限制宽图且不放大图`() = runBlocking {
        val resolver = FixedImageResolver(
            mapOf(
                "wide.jpg" to ImageSize(400, 200),
                "small.jpg" to ImageSize(40, 20),
            )
        )
        val paragraphs = listOf(
            ParsedParagraph(
                text = ChapterContentParserShared.srcReplaceChar,
                images = listOf(ImgData(src = "wide.jpg", style = "", onclick = "")),
            ),
            ParsedParagraph(
                text = ChapterContentParserShared.srcReplaceChar,
                images = listOf(ImgData(src = "small.jpg", style = "", onclick = "")),
            ),
        )

        val defaultColumns = layoutWithImageStyle(
            Book.imgStyleDefault, paragraphs, resolver, maxImageWidthPx = 100,
        ).flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<ImageColumn>()
        assertEquals(2, defaultColumns.size)
        val wide = defaultColumns.first { it.src == "wide.jpg" }
        assertEquals(100f, wide.end - wide.start, 0f)
        val small = defaultColumns.first { it.src == "small.jpg" }
        assertEquals(40f, small.end - small.start, 0f)

        val fullWide = layoutWithImageStyle(
            Book.imgStyleFull, paragraphs.take(1), resolver, maxImageWidthPx = 100,
        ).flatMap { it.lines }.flatMap { it.columns }
            .filterIsInstance<ImageColumn>().single()
        assertEquals(100f, fullWide.end - fullWide.start, 0f)

        val singleWide = layoutWithImageStyle(
            Book.imgStyleSingle, paragraphs.take(1), resolver, maxImageWidthPx = 100,
        ).flatMap { it.lines }.flatMap { it.columns }
            .filterIsInstance<ImageColumn>().single()
        assertEquals(200f, singleWide.end - singleWide.start, 0f)
    }

    /** ImageColumn 的 alt 从 ImgData 透传到列构造各路径。 */
    @Test
    fun `ImageColumn 透传 alt`() = runBlocking {
        val block = ParagraphLineMetrics.createImage(
            img = ImgData(
                src = "a.jpg",
                style = Book.imgStyleFull,
                onclick = "",
                alt = "图说",
            ),
            width = 60f,
            height = 50f,
            paragraphNum = 2,
        )
        val blockColumn = PaginationEngine.paginate(listOf(block), config(visibleHeight = 100))
            .single().lines.single().columns.single() as ImageColumn
        assertEquals("图说", blockColumn.alt)

        val inline = inlineImageParagraph(
            listOf(ImgData(src = "inline.jpg", style = "", onclick = "", alt = "内联图说"))
        )
        val inlineColumn = PaginationEngine.paginate(listOf(inline), config(visibleHeight = 100))
            .single().lines.single().columns.filterIsInstance<ImageColumn>().single()
        assertEquals("内联图说", inlineColumn.alt)

        val textColumn = layoutWithImageStyle(
            Book.imgStyleText,
            listOf(
                ParsedParagraph(
                    text = "甲${ChapterContentParserShared.srcReplaceChar}乙",
                    images = listOf(
                        ImgData(src = "inline.jpg", style = "", onclick = "", alt = "文本图说")
                    ),
                )
            ),
            FixedImageResolver(emptyMap()),
            maxImageWidthPx = 0,
        ).flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<ImageColumn>().single()
        assertEquals("文本图说", textColumn.alt)
    }

    @Test
    fun `图片 width height 支持百分比与单边等比缩放`() {
        val raw = ImageSize(1200, 600)
        assertEquals(
            300f to 150f,
            resolveImageFitSize(raw, Book.imgStyleDefault, 1000, 800, 600, width = "50%"),
        )
        assertEquals(
            160f to 80f,
            resolveImageFitSize(raw, Book.imgStyleDefault, 1000, 800, 600, height = "80px"),
        )
        assertEquals(
            200f to 100f,
            resolveImageFitSize(raw, Book.imgStyleDefault, 1000, 800, 600, width = "200", height = "100"),
        )
        // 数值与 px 单位是 CSS px, 按设备密度换算为排版使用的物理 px
        assertEquals(
            400f to 200f,
            resolveImageFitSize(raw, Book.imgStyleDefault, 1000, 800, 600, width = "200px", cssPixelScale = 2f),
        )
    }

    /** 各模式声明宽高口径: FULL/SINGLE 忽略声明, TEXT/DEFAULT 遵循; size 未知时也不跳变。 */
    @Test
    fun `FULL SINGLE 忽略声明宽高而 TEXT DEFAULT 遵循`() {
        val raw = ImageSize(1200, 600)
        // FULL: 忽略声明宽高, 但遵守 600 的最大宽度并保留原图比例
        assertEquals(
            600f to 300f,
            resolveImageFitSize(raw, Book.imgStyleFull, 1000, 800, 600, width = "200", height = "100"),
        )
        // SINGLE: 不受限也不被缩略属性压小
        assertEquals(
            1000f to 500f,
            resolveImageFitSize(raw, Book.imgStyleSingle, 1000, 800, 600, width = "200", height = "100"),
        )
        // TEXT: 不受限宽但遵循声明
        assertEquals(
            200f to 100f,
            resolveImageFitSize(raw, Book.imgStyleText, 1000, 800, 600, width = "200", height = "100"),
        )
        // DEFAULT: 限宽 600 且遵循声明
        assertEquals(
            200f to 100f,
            resolveImageFitSize(raw, Book.imgStyleDefault, 1000, 800, 600, width = "200", height = "100"),
        )
        // 尺寸未知: 有声明宽度就按它定宽, 不退回满宽导致加载前后跳变
        assertEquals(
            300f,
            resolveImageFitSize(null, Book.imgStyleDefault, 1000, 800, 600, width = "300").first,
            0f,
        )
        // 尺寸未知且无声明: 满宽 (受 maxImageWidthPx 限) 占位
        assertEquals(
            600f,
            resolveImageFitSize(null, Book.imgStyleDefault, 1000, 800, 600).first,
            0f,
        )
    }
}
