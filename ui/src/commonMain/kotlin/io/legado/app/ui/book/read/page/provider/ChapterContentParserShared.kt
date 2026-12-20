package io.legado.app.ui.book.read.page.provider

import io.legado.app.help.book.BookContent
import io.legado.app.ui.book.read.page.entities.column.InlineStyle
import io.legado.app.utils.EscapeUtils
import io.legado.app.utils.INLINE_START
import io.legado.app.utils.InlineStyleTokens
import io.legado.app.utils.forEachInlineSpan
import io.legado.app.utils.scan.TagScan

/**
 * 章节正文轻量解析器的共享实现。
 *
 * 从 app 端 `ChapterContentParser` 原样下沉：逐项消费 [BookContent.textList]，把 `<img>`
 * 替换为 [srcReplaceChar]，保留 src/style/onclick 顺序，把 `<br>` 转换为换行，并对文本
 * 做 HTML entity 解码。Android 端解析器改为委托本实现，确保下沉前后行为一致。
 */
object ChapterContentParserShared {

    const val srcReplaceChar = "▩"

    fun parse(bookContent: BookContent): List<ParsedParagraph> {
        return bookContent.textList.map { content ->
            if (content.isEmpty()) return@map ParsedParagraph("", emptyList())
            if (content.indexOf('<') == -1) {
                if (content.indexOf(INLINE_START) == -1) {
                    return@map ParsedParagraph(decodeHtml(content), emptyList())
                }
                val rubies = ArrayList<RubySpan>()
                val styles = ArrayList<StyleSpan>()
                val aligns = ArrayList<AlignSpan>()
                val textBuilder = StringBuilder(content.length)
                appendTextChunk(content, 0, content.length, textBuilder, rubies, styles, aligns)
                return@map ParsedParagraph(textBuilder.toString(), emptyList(), rubies, styles, aligns)
            }

            val images = mutableListOf<ImgData>()
            val rubies = ArrayList<RubySpan>()
            val styles = ArrayList<StyleSpan>()
            val aligns = ArrayList<AlignSpan>()
            val textBuilder = StringBuilder(content.length)
            var cursor = 0
            //发现规则与 [extractImages] 共用 TagScan.forEachTag：旧实现本函数另写一遍
            //indexOf('<')/indexOf('>') 发现循环，两端口径会分叉（引号内的 `>`、`<a<img ...>`）
            TagScan.forEachTag(content) { tagStart, tagEnd, name ->
                if (tagStart > cursor) {
                    appendTextChunk(content, cursor, tagStart, textBuilder, rubies, styles, aligns)
                }
                val tagContent = content.substring(tagStart + 1, tagEnd)
                if (TagScan.isImgTag(name)) {
                    //标签整名比对：`<image>`/`<imgx>` 不再是图片标签（旧版用 startsWith("img") 会误吃原文）
                    val fullTag = content.substring(tagStart, tagEnd + 1)
                    // 取不到 src 就整个丢弃, 不写占位符: 兜成空串只会在阅读页留一个永远
                    // 加载不出的 ▩, 且与 extractImages / 缓存侧口径不一致
                    val src = TagScan.attr(fullTag, "src")
                    if (src != null) {
                        images.add(
                            ImgData(
                                src = src,
                                style = TagScan.attr(fullTag, "style") ?: "",
                                onclick = TagScan.attr(fullTag, "onclick") ?: "",
                            )
                        )
                        textBuilder.append(srcReplaceChar)
                    }
                } else if (
                    tagContent.equals("br", ignoreCase = true) ||
                    tagContent.equals("br/", ignoreCase = true)
                ) {
                    textBuilder.append('\n')
                }
                cursor = tagEnd + 1
            }
            //最后一个标签之后的正文、以及回调不到的残缺标签 (无闭合 `>`) 都要原样保留:
            //forEachTag 正常扫完返回串长、遇残缺标签返回那个 `<`, 两种情况都从 cursor 补到串尾
            if (cursor < content.length) {
                appendTextChunk(content, cursor, content.length, textBuilder, rubies, styles, aligns)
            }

            ParsedParagraph(textBuilder.toString(), images, rubies, styles, aligns)
        }
    }

    fun extractImages(content: String): List<ImgData> {
        if (!content.contains("<img", ignoreCase = true)) return emptyList()
        val images = mutableListOf<ImgData>()
        //发现规则与 parse 共用 TagScan.forEachTag：旧版本函数直接搜 `<img` 子串，
        //遇到 `<a<img src="b.jpg">` 会取到阅读页根本不显示的图，两端口径不一致
        TagScan.forEachTag(content) { tagStart, tagEnd, name ->
            if (!TagScan.isImgTag(name)) return@forEachTag
            val fullTag = content.substring(tagStart, tagEnd + 1)
            val src = TagScan.attr(fullTag, "src")
            if (src != null) {
                images.add(
                    ImgData(
                        src = src,
                        style = TagScan.attr(fullTag, "style") ?: "",
                        onclick = TagScan.attr(fullTag, "onclick") ?: "",
                    )
                )
            }
        }
        return images
    }

    private fun appendTextChunk(
        content: String,
        from: Int,
        to: Int,
        textBuilder: StringBuilder,
        rubies: MutableList<RubySpan>,
        styles: MutableList<StyleSpan>,
        aligns: MutableList<AlignSpan>,
    ) {
        var special = false
        for (i in from until to) {
            val c = content[i]
            if (c == '&' || c == INLINE_START) {
                special = true
                break
            }
        }
        if (!special) {
            textBuilder.append(content, from, to)
            return
        }
        val decoded = decodeHtml(content.substring(from, to))
        if (decoded.indexOf(INLINE_START) == -1) {
            textBuilder.append(decoded)
            return
        }
        var spanStart = 0
        forEachInlineSpan(
            text = decoded,
            onText = { start, end -> textBuilder.append(decoded, start, end) },
            onRuby = { baseStart, baseEnd, rubyStart, rubyEnd ->
                val start = textBuilder.length
                textBuilder.append(decoded, baseStart, baseEnd)
                rubies.add(
                    RubySpan(start, textBuilder.length, decoded.substring(rubyStart, rubyEnd)),
                )
            },
            onStyleStart = { _, _ -> spanStart = textBuilder.length },
            onStyleEnd = { attrStart, attrEnd ->
                val spanEnd = textBuilder.length
                val attrs = decoded.substring(attrStart, attrEnd)
                if (spanEnd > spanStart) {
                    parseStyleAttrs(attrs)?.let { style ->
                        val last = styles.lastOrNull()
                        if (last != null && last.end == spanStart && last.style == style) {
                            styles[styles.lastIndex] = StyleSpan(last.start, spanEnd, style)
                        } else {
                            styles.add(StyleSpan(spanStart, spanEnd, style))
                        }
                    }
                } else {
                    parseAlign(attrs)?.let { aligns.add(AlignSpan(spanStart, it)) }
                }
            },
        )
    }

    private fun parseStyleAttrs(attrs: String): InlineStyle? {
        var bold = false
        var italic = false
        var underline = false
        var strike = false
        var script = 0
        var scale = 1f
        var color: Int? = null
        for (raw in attrs.split(';')) {
            when (val token = raw.trim()) {
                InlineStyleTokens.BOLD -> bold = true
                InlineStyleTokens.ITALIC -> italic = true
                InlineStyleTokens.UNDERLINE -> underline = true
                InlineStyleTokens.STRIKE -> strike = true
                InlineStyleTokens.SUP -> script = 1
                InlineStyleTokens.SUB -> script = 2
                InlineStyleTokens.BIG -> scale = InlineStyleTokens.SCALE_BIG
                InlineStyleTokens.SMALL -> scale = InlineStyleTokens.SCALE_SMALL
                else -> if (token.startsWith(InlineStyleTokens.COLOR_PREFIX)) {
                    color = token.substring(InlineStyleTokens.COLOR_PREFIX.length).toIntOrNull(16)
                }
            }
        }
        val style = InlineStyle(bold, italic, underline, strike, script, scale, color)
        return if (style == InlineStyle()) null else style
    }

    private fun parseAlign(attrs: String): Int? {
        for (raw in attrs.split(';')) {
            when (raw.trim()) {
                InlineStyleTokens.ALIGN_CENTER -> return 1
                InlineStyleTokens.ALIGN_RIGHT -> return 2
            }
        }
        return null
    }

    private fun decodeHtml(html: String): String {
        return if (html.contains('&')) EscapeUtils.unescapeHtml(html) else html
    }
}
