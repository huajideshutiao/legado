package io.legado.app.utils

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.nodes.Node
import com.fleeksoft.ksoup.nodes.TextNode
import io.legado.app.constant.AppPattern
import kotlin.math.roundToInt

const val INLINE_START = '\uFFF9'
const val INLINE_SEP = '\uFFFA'
const val INLINE_END = '\uFFFB'
const val STYLE_CTRL = '\u0002'

object InlineStyleTokens {
    const val BOLD = "b"
    const val ITALIC = "i"
    const val UNDERLINE = "u"
    const val STRIKE = "s"
    const val SUP = "sup"
    const val SUB = "sub"
    const val BIG = "big"
    const val SMALL = "small"
    const val COLOR_PREFIX = "c="
    const val ALIGN_CENTER = "a=C"
    const val ALIGN_RIGHT = "a=R"
    const val SCALE_BIG = 1.2f
    const val SCALE_SMALL = 0.83f
}

fun String.stripInlineAnnotations(): String {
    if (indexOf(INLINE_START) == -1 && indexOf(INLINE_SEP) == -1 &&
        indexOf(INLINE_END) == -1 && indexOf(STYLE_CTRL) == -1
    ) return this
    val out = StringBuilder(length)
    forEachInlineSpan(
        text = this,
        onText = { start, end ->
            for (i in start until end) {
                val c = this[i]
                if (c != INLINE_START && c != INLINE_SEP && c != INLINE_END && c != STYLE_CTRL) {
                    out.append(c)
                }
            }
        },
        onRuby = { baseStart, baseEnd, _, _ -> out.append(this, baseStart, baseEnd) },
    )
    return out.toString()
}

fun forEachInlineSpan(
    text: String,
    onText: (start: Int, end: Int) -> Unit,
    onRuby: (baseStart: Int, baseEnd: Int, rubyStart: Int, rubyEnd: Int) -> Unit,
    onStyleStart: (attrStart: Int, attrEnd: Int) -> Unit = { _, _ -> },
    onStyleEnd: (attrStart: Int, attrEnd: Int) -> Unit = { _, _ -> },
) {
    var cursor = 0
    var search = 0
    val n = text.length
    while (search < n) {
        val start = text.indexOf(INLINE_START, search)
        if (start == -1) break
        if (start + 1 < n && text[start + 1] == STYLE_CTRL) {
            val sep = text.indexOf(INLINE_SEP, start + 2)
            if (sep == -1) {
                search = start + 1
                continue
            }
            var scan = sep + 1
            var end = -1
            while (scan < n) {
                val nextEnd = text.indexOf(INLINE_END, scan)
                if (nextEnd == -1) break
                val nextRuby = text.indexOf(INLINE_START, scan)
                if (nextRuby != -1 && nextRuby < nextEnd &&
                    nextRuby + 1 < n && text[nextRuby + 1] != STYLE_CTRL
                ) {
                    val rSep = text.indexOf(INLINE_SEP, nextRuby + 1)
                    val rEnd = if (rSep == -1) -1 else text.indexOf(INLINE_END, rSep + 1)
                    if (rSep != -1 && rEnd != -1) {
                        scan = rEnd + 1
                        continue
                    }
                }
                end = nextEnd
                break
            }
            if (end == -1) {
                search = start + 1
                continue
            }
            if (cursor < start) onText(cursor, start)
            onStyleStart(start + 2, sep)
            var pos = sep + 1
            while (pos < end) {
                val nextRuby = text.indexOf(INLINE_START, pos)
                if (nextRuby == -1 || nextRuby >= end) {
                    onText(pos, end)
                    break
                }
                val rSep = text.indexOf(INLINE_SEP, nextRuby + 1)
                val rEnd = if (rSep == -1) -1 else text.indexOf(INLINE_END, rSep + 1)
                if (rSep == -1 || rEnd == -1 || rEnd >= end) {
                    onText(pos, end)
                    break
                }
                if (nextRuby > pos) onText(pos, nextRuby)
                onRuby(nextRuby + 1, rSep, rSep + 1, rEnd)
                pos = rEnd + 1
            }
            onStyleEnd(start + 2, sep)
            cursor = end + 1
            search = cursor
            continue
        }
        val sep = text.indexOf(INLINE_SEP, start + 1)
        val end = if (sep == -1) -1 else text.indexOf(INLINE_END, sep + 1)
        if (sep == -1 || end == -1) {
            search = start + 1
            continue
        }
        if (cursor < start) onText(cursor, start)
        onRuby(start + 1, sep, sep + 1, end)
        cursor = end + 1
        search = cursor
    }
    if (cursor < n) onText(cursor, n)
}

private data class InlineState(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val script: Int = 0,
    val scale: Float = 1f,
    val color: Int? = null,
    val align: Char = 'N',
) {
    fun attrs(): String? {
        if (!bold && !italic && !underline && !strike && script == 0 &&
            scale == 1f && color == null
        ) return null
        val tokens = ArrayList<String>(6)
        if (bold) tokens.add(InlineStyleTokens.BOLD)
        if (italic) tokens.add(InlineStyleTokens.ITALIC)
        if (underline) tokens.add(InlineStyleTokens.UNDERLINE)
        if (strike) tokens.add(InlineStyleTokens.STRIKE)
        when (script) {
            1 -> tokens.add(InlineStyleTokens.SUP)
            2 -> tokens.add(InlineStyleTokens.SUB)
        }
        if (scale > 1f) tokens.add(InlineStyleTokens.BIG)
        else if (scale < 1f) tokens.add(InlineStyleTokens.SMALL)
        color?.let {
            tokens.add(InlineStyleTokens.COLOR_PREFIX + (it and 0xFFFFFF).toString(16).uppercase().padStart(6, '0'))
        }
        return tokens.joinToString(";")
    }

    fun merge(element: Element): InlineState {
        val tag = element.tagName().lowercase()
        var s = this
        when (tag) {
            "b", "strong", "h1", "h2", "h3", "h4", "h5", "h6" -> s = s.copy(bold = true)
            "i", "em" -> s = s.copy(italic = true)
            "u" -> s = s.copy(underline = true)
            "s", "strike", "del" -> s = s.copy(strike = true)
            "sup" -> s = s.copy(script = 1)
            "sub" -> s = s.copy(script = 2)
            "big" -> s = s.copy(scale = InlineStyleTokens.SCALE_BIG)
            "small" -> s = s.copy(scale = InlineStyleTokens.SCALE_SMALL)
            "center" -> s = s.copy(align = 'C')
        }
        if (tag == "font" && element.hasAttr("color")) {
            parseCssColor(element.attr("color"))?.let { s = s.copy(color = it) }
        }
        when (element.attr("align").trim().lowercase()) {
            "left", "justify" -> s = s.copy(align = 'N')
            "center" -> s = s.copy(align = 'C')
            "right" -> s = s.copy(align = 'R')
        }
        if (element.hasAttr("style")) s = s.mergeStyle(element.attr("style"))
        return s
    }

    private fun mergeStyle(style: String): InlineState {
        var s = this
        for (declaration in style.split(';')) {
            val colon = declaration.indexOf(':')
            if (colon < 0) continue
            val name = declaration.substring(0, colon).trim().lowercase()
            var value = declaration.substring(colon + 1).trim().lowercase()
            if (value.endsWith("!important")) value = value.removeSuffix("!important").trim()
            when (name) {
                "font-weight" -> {
                    val weight = value.toIntOrNull()
                    s = when {
                        value == "normal" || value == "lighter" ||
                            (weight != null && weight < 600) -> s.copy(bold = false)
                        value == "bold" || value == "bolder" || (weight != null && weight >= 600) ->
                            s.copy(bold = true)
                        else -> s
                    }
                }
                "font-style" -> when (value) {
                    "normal" -> s = s.copy(italic = false)
                    "italic", "oblique" -> s = s.copy(italic = true)
                }
                "text-decoration", "text-decoration-line" -> {
                    if (value.contains("none")) {
                        s = s.copy(underline = false, strike = false)
                    } else {
                        if (value.contains("underline")) s = s.copy(underline = true)
                        if (value.contains("line-through")) s = s.copy(strike = true)
                    }
                }
                "text-align" -> when (value) {
                    "left", "justify", "start" -> s = s.copy(align = 'N')
                    "center" -> s = s.copy(align = 'C')
                    "right", "end" -> s = s.copy(align = 'R')
                }
                "vertical-align" -> when (value) {
                    "super" -> s = s.copy(script = 1)
                    "sub" -> s = s.copy(script = 2)
                    "baseline" -> s = s.copy(script = 0)
                }
                "color" -> when (value) {
                    "inherit" -> Unit
                    "initial", "unset" -> s = s.copy(color = null)
                    else -> parseCssColor(value)?.let { s = s.copy(color = it) }
                }
            }
        }
        return s
    }
}

private class StyledNode(val node: Node?, val state: InlineState)

private val CSS_BASIC_COLORS = mapOf(
    "aqua" to 0x00FFFF,
    "black" to 0x000000,
    "blue" to 0x0000FF,
    "fuchsia" to 0xFF00FF,
    "gray" to 0x808080,
    "green" to 0x008000,
    "lime" to 0x00FF00,
    "maroon" to 0x800000,
    "navy" to 0x000080,
    "olive" to 0x808000,
    "purple" to 0x800080,
    "red" to 0xFF0000,
    "silver" to 0xC0C0C0,
    "teal" to 0x008080,
    "white" to 0xFFFFFF,
    "yellow" to 0xFFFF00,
)

private fun parseCssChannel(raw: String): Int? {
    val v = raw.trim()
    if (v.endsWith("%")) {
        val p = v.dropLast(1).toFloatOrNull() ?: return null
        return (p * 255f / 100f).roundToInt().coerceIn(0, 255)
    }
    return (v.toFloatOrNull() ?: return null).roundToInt().coerceIn(0, 255)
}

private fun parseCssColor(raw: String): Int? {
    var value = raw.trim().lowercase()
    if (value.endsWith("!important")) value = value.removeSuffix("!important").trim()
    if (value.isEmpty()) return null
    if (value.startsWith("#")) {
        val hex = value.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
            }
            6 -> hex.toIntOrNull(16)
            else -> null
        }
    }
    if (value.startsWith("rgb")) {
        val open = value.indexOf('(')
        val close = value.lastIndexOf(')')
        if (open < 0 || close <= open) return null
        val parts = value.substring(open + 1, close)
            .replace('/', ' ')
            .split(',', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val r = parseCssChannel(parts[0]) ?: return null
        val g = parseCssChannel(parts[1]) ?: return null
        val b = parseCssChannel(parts[2]) ?: return null
        return (r shl 16) or (g shl 8) or b
    }
    return CSS_BASIC_COLORS[value]
}

object HtmlFormatter {
    private val nbspRegex = "(&nbsp;)+".toRegex()
    private val espRegex = "(&ensp;|&emsp;)".toRegex()
    private val noPrintRegex = "(&thinsp;|&zwnj;|&zwj;|\u2009|\u200C|\u200D)".toRegex()
    private val wrapHtmlRegex = "</?(?:div|p|br|hr|h\\d|article|dd|dl)[^>]*>".toRegex()
    private val commentRegex = "<!--[^>]*-->".toRegex() //注释
    private val otherHtmlRegex = "</?[a-zA-Z]+(?=[ >])[^<>]*>".toRegex()

    // 与 otherHtmlRegex 同，但放行 <button>/<img>（含其闭合形式）
    private val otherHtmlRegexKeepRich =
        "</?(?!(?:button|img)\\b)[a-zA-Z]+(?=[ >])[^<>]*>".toRegex()
    // 空白显式写 [AppPattern.spaceClass] (含 U+3000): 各端 `\s` 定义不同,
    // native stdlib 的 `\s` 不含 U+3000 全角空格, 而正文缩进大量用它
    private val indent1Regex = "${AppPattern.spaceClass}*\n+${AppPattern.spaceClass}*".toRegex()
    private val indent2Regex = "^[\n${AppPattern.spaceClassBody}]+".toRegex()
    private val lastRegex = "[\n${AppPattern.spaceClassBody}]+$".toRegex()

    fun formatKeepRichTags(html: String?): String = format(html, otherHtmlRegexKeepRich)

    fun format(html: String?, otherRegex: Regex = otherHtmlRegex): String {
        html ?: return ""
        return html.replace(nbspRegex, " ")
            .replace(espRegex, " ")
            .replace(noPrintRegex, "")
            .replace(wrapHtmlRegex, "\n")
            .replace(commentRegex, "")
            .replace(otherRegex, "")
            .replace(indent1Regex, "\n　　")
            .replace(indent2Regex, "　　")
            .replace(lastRegex, "")
    }

    fun formatKeepImg(html: String, redirectUrl: String? = null): String {
        val str = StringBuilder()
        val tmp = html.indexOf("<")
        if (tmp == -1 || html.indexOf(">", tmp) == -1) {
            EscapeUtils.unescapeHtml(html).lines().forEach {
                val oo = sanitizeInlineMarks(it).trim()
                if (oo == "") return@forEach
                if (str.isNotEmpty()) str.append("\n")
                str.append("　　")
                str.append(oo)
            }
        } else {
            val content = Ksoup.parse(html, redirectUrl ?: "").body()
            val nodes = ArrayDeque<StyledNode>()
            nodes.add(StyledNode(content, InlineState()))

            var lastIsBlock = true // 初始视为块开始，触发首行缩进

            fun appendInline(text: String, align: Char) {
                if (lastIsBlock) {
                    if (str.isNotEmpty()) str.append("\n")
                    if (align == 'C' || align == 'R') {
                        str.append(INLINE_START).append(STYLE_CTRL)
                            .append(if (align == 'C') InlineStyleTokens.ALIGN_CENTER else InlineStyleTokens.ALIGN_RIGHT)
                            .append(INLINE_SEP).append(INLINE_END)
                    } else {
                        str.append("　　")
                    }
                }
                str.append(text)
                lastIsBlock = false
            }

            fun styledText(text: String, state: InlineState): String {
                val attrs = state.attrs() ?: return text
                return buildString(text.length + attrs.length + 5) {
                    append(INLINE_START).append(STYLE_CTRL).append(attrs)
                    append(INLINE_SEP).append(text).append(INLINE_END)
                }
            }

            while (nodes.isNotEmpty()) {
                val styled = nodes.removeFirstOrNull() ?: continue
                val node = styled.node
                if (node == null) {
                    lastIsBlock = true
                    continue
                }
                val state = styled.state
                when (node) {
                    is TextNode -> {
                        val text = sanitizeInlineMarks(node.getWholeText()).trim()
                        if (text.isNotEmpty()) appendInline(styledText(text, state), state.align)
                    }

                    is Element -> {
                        val tagName = node.tagName()
                        if (tagName == "img") {
                            val src = when {
                                node.hasAttr("data-src") -> node.absUrl("data-src")
                                    .ifEmpty { node.attr("data-src") }

                                node.hasAttr("data-original") -> node.absUrl("data-original")
                                    .ifEmpty { node.attr("data-original") }

                                else -> node.absUrl("src").ifEmpty { node.attr("src") }
                            }
                            str.append("<img src=\"$src\"")
                            node.attribute("style")?.let { str.append(" style=\"${it.value}\"") }
                            node.attribute("onclick")
                                ?.let { str.append(" onclick=\"${it.value}\"") }
                            str.append(">")
                            lastIsBlock = false
                        } else if (tagName == "ruby" && node.getElementsByTag("img").isEmpty()) {
                            val rubyText = buildRuby(node)
                            if (rubyText.isNotEmpty()) appendInline(styledText(rubyText, state), state.align)
                        } else {
                            val isBlock = node.isBlock() || tagName == "br"
                            if (isBlock) {
                                lastIsBlock = true
                                nodes.addFirst(StyledNode(null, state))
                            }
                            val childState = state.merge(node)
                            val childNodes = node.childNodes()
                            for (i in childNodes.indices.reversed()) {
                                nodes.addFirst(StyledNode(childNodes[i], childState))
                            }
                        }
                    }
                }
            }
        }
        return str.toString()
    }

    private fun sanitizeInlineMarks(text: String): String {
        if (text.indexOf(INLINE_START) == -1 && text.indexOf(INLINE_SEP) == -1 &&
            text.indexOf(INLINE_END) == -1
        ) return text
        return text.filterNot { it == INLINE_START || it == INLINE_SEP || it == INLINE_END }
    }

    private fun normalizeRubyInline(raw: CharSequence): String {
        val out = StringBuilder(raw.length)
        var pendingSpace = false
        for (c in raw) {
            if (c.isWhitespace()) {
                if (out.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append(c)
            }
        }
        return sanitizeInlineMarks(out.toString())
    }

    private fun appendRubyRawText(element: Element, out: StringBuilder) {
        val children = element.childNodes()
        for (i in children.indices) {
            when (val child = children[i]) {
                is TextNode -> out.append(child.getWholeText())
                is Element -> {
                    val name = child.tagName()
                    if (name != "rt" && name != "rp") appendRubyRawText(child, out)
                }
            }
        }
    }

    private fun rubyAnnotationText(rt: Element): String {
        val raw = StringBuilder()
        appendRubyRawText(rt, raw)
        return normalizeRubyInline(raw)
    }

    private fun buildRuby(element: Element): String {
        val out = StringBuilder()
        val base = StringBuilder()
        val children = element.childNodes()
        for (i in children.indices) {
            when (val child = children[i]) {
                is TextNode -> base.append(child.getWholeText())
                is Element -> when (child.tagName()) {
                    "rt" -> {
                        val baseText = normalizeRubyInline(base)
                        base.setLength(0)
                        if (baseText.isNotEmpty()) {
                            val rtText = rubyAnnotationText(child)
                            if (rtText.isNotEmpty()) {
                                out.append(INLINE_START).append(baseText).append(INLINE_SEP)
                                    .append(rtText).append(INLINE_END)
                            } else {
                                out.append(baseText)
                            }
                        }
                    }
                    "rp" -> Unit
                    else -> appendRubyRawText(child, base)
                }
            }
        }
        if (base.isNotEmpty()) {
            val rest = normalizeRubyInline(base)
            if (rest.isNotEmpty()) out.append(rest)
        }
        return out.toString()
    }
}
