package io.legado.app.ui.book.read.page.provider

import io.legado.app.help.book.BookContent
import io.legado.app.ui.book.read.page.entities.column.InlineStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterContentParserSharedTest {

    @Test
    fun `保留 BookContent textList 项边界与空项`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(
                sameTitleRemoved = true,
                textList = listOf("  第一段  ", "", "第二段\n\n第三段"),
                effectiveReplaceRules = null,
            )
        )

        assertEquals(3, parsed.size)
        assertEquals("  第一段  ", parsed[0].text)
        assertEquals("", parsed[1].text)
        assertEquals("第二段\n\n第三段", parsed[2].text)
    }

    @Test
    fun `图片 br 与 HTML entity 按原版顺序解析`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(
                sameTitleRemoved = false,
                textList = listOf("甲&amp;乙<br><img src='a.jpg' style=FULL onclick=preview()>尾"),
                effectiveReplaceRules = null,
            )
        ).single()

        assertEquals("甲&乙\n${ChapterContentParserShared.srcReplaceChar}尾", parsed.text)
        assertEquals(1, parsed.images.size)
        assertEquals("a.jpg", parsed.images.single().src)
        assertEquals("FULL", parsed.images.single().style)
        assertEquals("preview()", parsed.images.single().onclick)
    }

    @Test
    fun `残缺标签作为文字保留`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf("正文<img src='broken'"), null)
        ).single()

        assertEquals("正文<img src='broken'", parsed.text)
        assertTrue(parsed.images.isEmpty())
        assertTrue(ChapterContentParserShared.extractImages("正文<img src='broken'").isEmpty())
    }

    @Test
    fun `取不到 src 的 img 不产出占位符也不产出图`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf("""前<img data-src="real">后"""), null)
        ).single()

        // 与 extractImages / 缓存侧同口径: 不兜成空串, 免得阅读页留一个永远加载不出的 ▩
        assertEquals("前后", parsed.text)
        assertTrue(parsed.images.isEmpty())
    }

    @Test
    fun `属性名边界判定 不取 style 内的 src`() {
        val tag = """<img style="background:url(x?src=y)" src="a.jpg">"""

        val image = ChapterContentParserShared.extractImages(tag).single()
        assertEquals("a.jpg", image.src)
        assertEquals("background:url(x?src=y)", image.style)

        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf(tag), null)
        ).single()
        assertEquals(ChapterContentParserShared.srcReplaceChar, parsed.text)
        assertEquals("a.jpg", parsed.images.single().src)
        assertEquals("background:url(x?src=y)", parsed.images.single().style)
    }

    @Test
    fun `src 属性等号前后允许空白`() {
        val image = ChapterContentParserShared.extractImages("""<img src = "a.jpg">""").single()
        assertEquals("a.jpg", image.src)
    }

    @Test
    fun `无引号值在空白与右尖括号处结束`() {
        assertEquals("a.jpg", ChapterContentParserShared.extractImages("<img src=a.jpg>").single().src)
        assertEquals("a.jpg", ChapterContentParserShared.extractImages("<img src=a.jpg >").single().src)
        assertEquals("a.jpg", ChapterContentParserShared.extractImages("<img src=a.jpg />").single().src)
        assertEquals("a.jpg", ChapterContentParserShared.extractImages("<img src=a.jpg\n>").single().src)
        assertEquals(
            listOf("a.jpg", "a.jpg"),
            ChapterContentParserShared.extractImages("<img src=a.jpg\n><img src=a.jpg >")
                .map { it.src },
        )
    }

    @Test
    fun `单引号值正常取到`() {
        assertEquals(
            "a.jpg",
            ChapterContentParserShared.extractImages("<img src='a.jpg'>").single().src,
        )
    }

    @Test
    fun `空 src 取到空串 且仍产出一张图`() {
        val tag = """<img src="">"""

        val images = ChapterContentParserShared.extractImages(tag)
        assertEquals(1, images.size)
        assertEquals("", images.single().src)

        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf(tag), null)
        ).single()
        assertEquals(ChapterContentParserShared.srcReplaceChar, parsed.text)
        assertEquals(1, parsed.images.size)
        assertEquals("", parsed.images.single().src)
    }

    @Test
    fun `data 前缀属性不参与 src 取值`() {
        // 刻意保留的当前行为: 与 Android 端 BookHelp.flowImages 同口径, 只认 src。
        val both = """<img data-src="real" src="ph">"""
        val onlyDataSrc = """<img data-src="real">"""

        assertEquals("ph", ChapterContentParserShared.extractImages(both).single().src)
        assertTrue(ChapterContentParserShared.extractImages(onlyDataSrc).isEmpty())
    }

    @Test
    fun `多张 img 按出现顺序保留且不去重`() {
        val images = ChapterContentParserShared.extractImages(
            """<img src="a.jpg">文字<img src="b.jpg"><p>段</p><img src="a.jpg">"""
        )

        assertEquals(listOf("a.jpg", "b.jpg", "a.jpg"), images.map { it.src })
    }

    @Test
    fun `无 img 的纯文本与缺少闭合尖括号的残缺标签都不产出图`() {
        assertTrue(ChapterContentParserShared.extractImages("纯文本没有任何标签").isEmpty())
        assertTrue(ChapterContentParserShared.extractImages("正文<img src='a.jpg'").isEmpty())
    }

    @Test
    fun `img 标签名与属性名大小写不敏感`() {
        val images = ChapterContentParserShared.extractImages(
            """<IMG SRC="a.jpg"><Img Src='b.jpg'>"""
        )

        assertEquals(listOf("a.jpg", "b.jpg"), images.map { it.src })
    }

    @Test
    fun `漫画侧 src 列表等价于 extractImages 过滤空 src`() {
        // 钉住 sharedFlowImages 的转换式, 与 Android 端 BookHelp.flowImages 同口径。
        val content = """<img src="p1.jpg"><img src=""><img data-src="real"><img src='p2.jpg'>"""

        assertEquals(3, ChapterContentParserShared.extractImages(content).size)
        assertEquals(
            listOf("p1.jpg", "p2.jpg"),
            ChapterContentParserShared.extractImages(content)
                .map { it.src }
                .filter { it.isNotBlank() },
        )
    }

    @Test
    fun `裸小于号文本原样保留`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf("a < b", "a < b < c"), null)
        )

        assertEquals("a < b", parsed[0].text)
        assertEquals("a < b < c", parsed[1].text)
        assertTrue(parsed[0].images.isEmpty())
        assertTrue(parsed[1].images.isEmpty())
    }

    @Test
    fun `HTML 实体只解码一次`() {
        val fastPath = ChapterContentParserShared.parse(
            BookContent(false, listOf("&amp;lt;"), null)
        ).single()
        assertEquals("&lt;", fastPath.text)

        val withTags = ChapterContentParserShared.parse(
            BookContent(false, listOf("&amp;lt;<br>&lt;&amp;"), null)
        ).single()
        assertEquals("&lt;\n<&", withTags.text)
    }

    @Test
    fun `换行原样保留`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf("第一行\n<br>第二行\n第三行"), null)
        ).single()

        assertEquals("第一行\n\n第二行\n第三行", parsed.text)
    }

    @Test
    fun `控制符经 Ksoup 路径完整保留并解析内联标记`() {
        val content =
            "甲\uFFF9漢\uFFFAかん\uFFFB乙\uFFF9\u0002b\uFFFA粗\uFFFB丙\uFFF9\u0002a=R\uFFFA\uFFFB丁<br><img src='a.jpg'>尾"
        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf(content), null)
        ).single()

        assertEquals("甲漢乙粗丙丁\n${ChapterContentParserShared.srcReplaceChar}尾", parsed.text)
        assertEquals(1, parsed.images.size)
        assertEquals("a.jpg", parsed.images.single().src)
        assertEquals(1, parsed.rubies.size)
        assertEquals(RubySpan(1, 2, "かん"), parsed.rubies.single())
        assertEquals(1, parsed.styles.size)
        assertEquals(StyleSpan(3, 4, InlineStyle(bold = true)), parsed.styles.single())
        assertEquals(1, parsed.aligns.size)
        assertEquals(AlignSpan(5, 2), parsed.aligns.single())
    }

    @Test
    fun `引号内大于号与 src 前属性不影响 img 解析`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(
                false,
                listOf("""<img alt="说明" src="a.jpg" style="x>y">"""),
                null,
            )
        ).single()

        assertEquals(ChapterContentParserShared.srcReplaceChar, parsed.text)
        val image = parsed.images.single()
        assertEquals("a.jpg", image.src)
        assertEquals("x>y", image.style)

        val extracted = ChapterContentParserShared.extractImages(
            """<img style="x>y" src="a.jpg">"""
        ).single()
        assertEquals("a.jpg", extracted.src)
        assertEquals("x>y", extracted.style)
    }

    @Test
    fun `s 缩放标记按离散档位量化`() {
        val cases = listOf(
            "s=0.83" to 0.83f,
            "s=1.2" to 1.2f,
            "s=1.4" to 1.4f,
            "s=1.6" to 1.6f,
            "s=1.35" to 1.4f,
            "s=0.9" to 0.83f,
        )
        for ((token, expected) in cases) {
            val parsed = ChapterContentParserShared.parse(
                BookContent(false, listOf("甲\uFFF9\u0002$token\uFFFA大\uFFFB乙"), null)
            ).single()
            assertEquals("甲大乙", parsed.text)
            assertEquals(StyleSpan(1, 2, InlineStyle(scale = expected)), parsed.styles.single())
        }
        val normal = ChapterContentParserShared.parse(
            BookContent(false, listOf("\uFFF9\u0002s=1.0\uFFFA大\uFFFB"), null)
        ).single()
        assertTrue(normal.styles.isEmpty())
    }

    @Test
    fun `big small 兼容标记仍生效`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(
                false,
                listOf("甲\uFFF9\u0002big\uFFFA大\uFFFB乙\uFFF9\u0002small\uFFFA小\uFFFB"),
                null,
            )
        ).single()
        assertEquals("甲大乙小", parsed.text)
        assertEquals(
            listOf(
                StyleSpan(1, 2, InlineStyle(scale = 1.2f)),
                StyleSpan(3, 4, InlineStyle(scale = 0.83f)),
            ),
            parsed.styles,
        )
    }

    @Test
    fun `a=L 对齐标记解析为左对齐值 3`() {
        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf("甲\uFFF9\u0002a=L\uFFFA\uFFFB乙"), null)
        ).single()
        assertEquals("甲乙", parsed.text)
        assertEquals(listOf(AlignSpan(1, 3)), parsed.aligns)
    }

    @Test
    fun `ImgData 提取 width height alt 且不污染 style`() {
        val tag = """<img src="a.jpg" style="FULL" onclick="preview()" width="120" height="80" alt="说明">"""
        val image = ChapterContentParserShared.extractImages(tag).single()
        assertEquals("a.jpg", image.src)
        assertEquals("FULL", image.style)
        assertEquals("preview()", image.onclick)
        assertEquals("120", image.width)
        assertEquals("80", image.height)
        assertEquals("说明", image.alt)

        val parsed = ChapterContentParserShared.parse(
            BookContent(false, listOf(tag), null)
        ).single()
        assertEquals(ChapterContentParserShared.srcReplaceChar, parsed.text)
        assertEquals(listOf(image), parsed.images)
    }

    @Test
    fun `image 与 img 标签的提取和解析口径一致`() {
        val single = """<image src="a.jpg" alt="图说">"""
        val singleExtracted = ChapterContentParserShared.extractImages(single)
        val singleParsed = ChapterContentParserShared.parse(
            BookContent(false, listOf(single), null)
        ).single()
        assertEquals(1, singleExtracted.size)
        assertEquals("a.jpg", singleExtracted.single().src)
        assertEquals("图说", singleExtracted.single().alt)
        assertEquals(ChapterContentParserShared.srcReplaceChar, singleParsed.text)
        assertEquals(singleExtracted, singleParsed.images)

        val mixed = """<image src="a.jpg"><img src="b.jpg">"""
        val mixedExtracted = ChapterContentParserShared.extractImages(mixed)
        val mixedParsed = ChapterContentParserShared.parse(
            BookContent(false, listOf(mixed), null)
        ).single()
        assertEquals(listOf("a.jpg", "b.jpg"), mixedExtracted.map { it.src })
        assertEquals(mixedExtracted, mixedParsed.images)
        assertEquals(
            ChapterContentParserShared.srcReplaceChar.repeat(2),
            mixedParsed.text,
        )
    }
}
