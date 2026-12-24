package io.legado.app.utils

import kotlin.test.Test
import kotlin.test.assertEquals

class HtmlFormatterTest {

    private fun style(attrs: String, text: String): String =
        "\uFFF9\u0002$attrs\uFFFA$text\uFFFB"

    private fun align(value: Char): String =
        "\uFFF9\u0002a=$value\uFFFA\uFFFB"

    @Test
    fun inlineWhitespaceIsPreservedBetweenStyledRuns() {
        assertEquals(
            "　　This is ${style("b", "bold")} text.",
            HtmlFormatter.formatKeepImg("<p>This is <b>bold</b> text.</p>")
        )
    }

    @Test
    fun sourceNewlinesAndRepeatedSpacesCollapseToSingleSpaces() {
        assertEquals(
            "　　甲 ${style("i", "乙")} 丙",
            HtmlFormatter.formatKeepImg("<p>甲\n   <em>乙</em>\n   丙</p>")
        )
    }

    @Test
    fun blockBoundariesDropPendingInlineSpaces() {
        assertEquals(
            "　　甲\n　　乙",
            HtmlFormatter.formatKeepImg("<p>甲 </p><p> 乙</p>")
        )
    }

    @Test
    fun prePreservesLineBreaksAndSpacesWithoutIndent() {
        // 每行各自成块并各自带 a=L: 否则第 2 行起会被 TrimStart + 首行缩进 + 两端对齐破坏
        assertEquals(
            align('L') + "line 1\n" + align('L') + "  line 2",
            HtmlFormatter.formatKeepImg("<pre>line 1\n  line 2</pre>")
        )
    }

    @Test
    fun fullWidthSpaceIsNotCollapsedAsWhitespace() {
        // U+3000 是排版缩进, 不能被 HTML 空白折叠吞掉
        assertEquals(
            "　　甲\u3000\u3000乙",
            HtmlFormatter.formatKeepImg("<p>甲\u3000\u3000乙</p>")
        )
    }

    @Test
    fun listItemWithBlockImageDoesNotGetBulletPrefix() {
        // 块级图片独占一行: 不能拼成 "• <img ...>", 否则下游按 ^<img 的正则与 startsWith 判定都会失配
        val out = HtmlFormatter.formatKeepImg("<ul><li><img src=\"a.jpg\"></li></ul>")
        assertEquals("<img src=\"a.jpg\">", out)
    }

    @Test
    fun nestedListKeepsOuterBulletAndOrderedIndex() {
        val out = HtmlFormatter.formatKeepImg(
            "<ul><li>甲<ul><li>甲一</li></ul>乙</li></ul>"
        )
        val lines = out.split("\n")
        assertEquals(3, lines.size)
        assertEquals(align('L') + "• 甲", lines[0])
        assertEquals(align('L') + "• 甲一", lines[1])
        assertEquals(align('L') + "乙", lines[2])
    }

    @Test
    fun controlCharInSourceTextIsStripped() {
        // 正文里字面出现的 U+0002 会被下游误认作样式区起始
        assertEquals(
            "　　甲乙",
            HtmlFormatter.formatKeepImg("<p>甲\u0002乙</p>")
        )
    }

    @Test
    fun imgAndRubyKeepSurroundingSpaces() {
        assertEquals(
            "　　前 <img src=\"a.jpg?x=1&amp;y=2\" onclick=\"go()\" width=\"10\" height=\"20\" alt=\"图\"> 后",
            HtmlFormatter.formatKeepImg(
                "<p>前 <img src=\"a.jpg?x=1&amp;y=2\" width=\"10\" height=\"20\" alt=\"图\" onclick=\"go()\"> 后</p>"
            )
        )
        val ruby = "\uFFF9汉\uFFFAhan\uFFFB"
        assertEquals(
            "　　前 $ruby 后",
            HtmlFormatter.formatKeepImg("<p>前 <ruby>汉<rt>han</rt></ruby> 后</p>")
        )
    }

    @Test
    fun blockImageStartsNewLineWithoutIndent() {
        assertEquals(
            "　　甲\n<img src=\"a.jpg\">",
            HtmlFormatter.formatKeepImg("<p>甲</p><p><img src=\"a.jpg\"></p>")
        )
    }

    @Test
    fun plainTextBranchOutputsCanonicalText() {
        assertEquals("　　第一行\n　　第二行", HtmlFormatter.formatKeepImg("第一行\n第二行"))
        assertEquals("　　a &lt; b", HtmlFormatter.formatKeepImg("a < b"))
    }

    @Test
    fun headingsUseLeftAlignmentAndDiscreteScaleTiers() {
        val cases = listOf(
            "h1" to style("b;s=1.6", "标题"),
            "h2" to style("b;s=1.4", "标题"),
            "h3" to style("b;s=1.2", "标题"),
            "h4" to style("b;s=1.2", "标题"),
            "h5" to style("b", "标题"),
            "h6" to style("b;s=0.83", "标题"),
        )
        for ((tag, styled) in cases) {
            assertEquals(
                align('L') + styled,
                HtmlFormatter.formatKeepImg("<$tag>标题</$tag>")
            )
        }
    }

    @Test
    fun fontSizeMapsToDiscreteScaleTokens() {
        assertEquals(
            "　　${style("s=1.2", "字")}",
            HtmlFormatter.formatKeepImg("<p><font size=\"4\">字</font></p>")
        )
        assertEquals(
            "　　${style("s=1.6", "字")}",
            HtmlFormatter.formatKeepImg("<p><font size=\"7\">字</font></p>")
        )
        assertEquals(
            "　　字",
            HtmlFormatter.formatKeepImg("<p><font size=\"3\">字</font></p>")
        )
        assertEquals(
            "　　${style("s=1.4", "字")}",
            HtmlFormatter.formatKeepImg("<p><font size=\"+2\">字</font></p>")
        )
    }

    @Test
    fun cssFontSizeMapsToDiscreteScaleTokens() {
        assertEquals(
            "　　${style("s=1.4", "字")}",
            HtmlFormatter.formatKeepImg("<p><span style=\"font-size: 1.4em\">字</span></p>")
        )
        assertEquals(
            "　　${style("s=1.6", "字")}",
            HtmlFormatter.formatKeepImg("<p><span style=\"font-size: 160%\">字</span></p>")
        )
        assertEquals(
            "　　字",
            HtmlFormatter.formatKeepImg("<p><span style=\"font-size: 12pt\">字</span></p>")
        )
        assertEquals(
            "　　${style("s=1.2", "字")}",
            HtmlFormatter.formatKeepImg("<p style=\"font-size: 20px\">字</p>")
        )
        assertEquals(
            "　　${style("s=1.2", "字")}",
            HtmlFormatter.formatKeepImg(
                "<p style=\"font-size: 20px !important; font-size: 30px\">字</p>"
            )
        )
    }

    @Test
    fun listsRenderPrefixesAndFlattenFirstParagraph() {
        assertEquals(
            align('L') + "• 甲\n" + align('L') + "• 乙",
            HtmlFormatter.formatKeepImg("<ul><li>甲</li><li>乙</li></ul>")
        )
        assertEquals(
            align('L') + "3. 甲\n" + align('L') + "4. 乙",
            HtmlFormatter.formatKeepImg("<ol start=\"3\"><li>甲</li><li>乙</li></ol>")
        )
        assertEquals(
            align('L') + "• 第一段\n" + align('L') + "第二段",
            HtmlFormatter.formatKeepImg("<ul><li><p>第一段</p><p>第二段</p></li></ul>")
        )
    }

    @Test
    fun hrEmitsCenteredSeparatorAsOwnBlock() {
        assertEquals(
            "　　上\n" + align('C') + "────────\n　　下",
            HtmlFormatter.formatKeepImg("<p>上</p><hr><p>下</p>")
        )
    }

    @Test
    fun noterefAnchorsRenderAsSuperscript() {
        assertEquals(
            "　　文${style("sup", "1")}后",
            HtmlFormatter.formatKeepImg("<p>文<a epub:type=\"noteref\" href=\"#n1\">1</a>后</p>")
        )
        assertEquals(
            "　　文${style("sup", "2")}后",
            HtmlFormatter.formatKeepImg("<p>文<a role=\"doc-noteref\">2</a>后</p>")
        )
    }

    @Test
    fun scaleQuantizationSnapsToDiscreteTiers() {
        assertEquals(1.0f, InlineStyleTokens.quantizeScale(Float.NaN))
        assertEquals(1.0f, InlineStyleTokens.quantizeScale(0f))
        assertEquals(0.83f, InlineStyleTokens.quantizeScale(0.5f))
        assertEquals(1.2f, InlineStyleTokens.quantizeScale(1.15f))
        assertEquals(1.6f, InlineStyleTokens.quantizeScale(3f))
    }
}
