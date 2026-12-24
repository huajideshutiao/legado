package io.legado.app.utils

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.nodes.Node
import com.fleeksoft.ksoup.nodes.TextNode
import io.legado.app.constant.AppPattern
import kotlin.math.abs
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
    const val ALIGN_LEFT = "a=L"
    const val SCALE_PREFIX = "s="
    const val SCALE_BIG = 1.2f
    const val SCALE_SMALL = 0.83f
    val SCALE_TIERS = floatArrayOf(0.83f, 1.0f, 1.2f, 1.4f, 1.6f)

    fun quantizeScale(raw: Float): Float {
        if (!raw.isFinite() || raw <= 0f) return 1.0f
        val clamped = raw.coerceIn(SCALE_TIERS.first(), SCALE_TIERS.last())
        var best = SCALE_TIERS[0]
        var bestDiff = abs(clamped - best)
        for (i in 1 until SCALE_TIERS.size) {
            val diff = abs(clamped - SCALE_TIERS[i])
            if (diff < bestDiff) {
                best = SCALE_TIERS[i]
                bestDiff = diff
            }
        }
        return best
    }

    fun formatScaleToken(scale: Float): String = when (scale) {
        0.83f -> SCALE_PREFIX + "0.83"
        1.2f -> SCALE_PREFIX + "1.2"
        1.4f -> SCALE_PREFIX + "1.4"
        1.6f -> SCALE_PREFIX + "1.6"
        else -> SCALE_PREFIX + "1"
    }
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
        val quantizedScale = InlineStyleTokens.quantizeScale(scale)
        if (!bold && !italic && !underline && !strike && script == 0 &&
            quantizedScale == 1f && color == null
        ) return null
        val tokens = ArrayList<String>(7)
        if (bold) tokens.add(InlineStyleTokens.BOLD)
        if (italic) tokens.add(InlineStyleTokens.ITALIC)
        if (underline) tokens.add(InlineStyleTokens.UNDERLINE)
        if (strike) tokens.add(InlineStyleTokens.STRIKE)
        when (script) {
            1 -> tokens.add(InlineStyleTokens.SUP)
            2 -> tokens.add(InlineStyleTokens.SUB)
        }
        if (quantizedScale != 1f) tokens.add(InlineStyleTokens.formatScaleToken(quantizedScale))
        color?.let {
            tokens.add(InlineStyleTokens.COLOR_PREFIX + (it and 0xFFFFFF).toString(16).uppercase().padStart(6, '0'))
        }
        return tokens.joinToString(";")
    }

    fun merge(element: Element): InlineState {
        val tag = element.tagName().lowercase()
        var s = this
        when (tag) {
            "b", "strong" -> s = s.copy(bold = true)
            "h1" -> s = s.copy(bold = true, align = 'L', scale = 1.6f)
            "h2" -> s = s.copy(bold = true, align = 'L', scale = 1.4f)
            "h3" -> s = s.copy(bold = true, align = 'L', scale = 1.2f)
            "h4" -> s = s.copy(bold = true, align = 'L', scale = 1.2f)
            "h5" -> s = s.copy(bold = true, align = 'L', scale = 1f)
            "h6" -> s = s.copy(bold = true, align = 'L', scale = 0.83f)
            "i", "em" -> s = s.copy(italic = true)
            "u" -> s = s.copy(underline = true)
            "s", "strike", "del" -> s = s.copy(strike = true)
            "sup" -> s = s.copy(script = 1)
            "sub" -> s = s.copy(script = 2)
            "big" -> s = s.copy(scale = InlineStyleTokens.SCALE_BIG)
            "small" -> s = s.copy(scale = InlineStyleTokens.SCALE_SMALL)
            "center" -> s = s.copy(align = 'C')
            "pre", "li" -> s = s.copy(align = 'L')
        }
        if (tag == "font") {
            if (element.hasAttr("color")) {
                parseCssColor(element.attr("color"))?.let { s = s.copy(color = it) }
            }
            if (element.hasAttr("size")) {
                fontSizeScale(element.attr("size"))?.let { s = s.copy(scale = it) }
            }
        }
        if (tag == "a" && isNoteref(element)) s = s.copy(script = 1)
        when (element.attr("align").trim().lowercase()) {
            "left", "start" -> s = s.copy(align = 'L')
            "justify" -> s = s.copy(align = 'N')
            "center" -> s = s.copy(align = 'C')
            "right", "end" -> s = s.copy(align = 'R')
        }
        if (element.hasAttr("style")) s = s.mergeStyle(element.attr("style"), this.scale)
        return s
    }

    private fun fontSizeScale(raw: String): Float? {
        val value = raw.trim().lowercase()
        if (value.isEmpty()) return null
        val level = if (value.startsWith("+") || value.startsWith("-")) {
            val delta = value.substring(1).toIntOrNull() ?: return null
            3 + if (value.startsWith("-")) -delta else delta
        } else {
            value.toIntOrNull() ?: return null
        }
        return when (level.coerceIn(1, 7)) {
            1, 2 -> 0.83f
            3 -> 1f
            4 -> 1.2f
            5 -> 1.4f
            6, 7 -> 1.6f
            else -> null
        }
    }

    /** CSS font-size 子集：关键字、百分比、em/rem、px/pt 转为正文基准倍数。 */
    private fun cssFontSizeScale(value: String, parentScale: Float): Float? {
        if (value.any { it.isWhitespace() }) return null
        val scale = when (value) {
            "inherit", "unset" -> parentScale
            "initial" -> 1f
            "larger" -> parentScale * 1.2f
            "smaller" -> parentScale * 0.83f
            "xx-small", "x-small", "small" -> 0.83f
            "medium" -> 1f
            "large" -> 1.2f
            "x-large" -> 1.4f
            "xx-large", "xxx-large" -> 1.6f
            else -> when {
                value.endsWith("%") -> {
                    val percentage = value.dropLast(1).toFloatOrNull() ?: return null
                    parentScale * percentage / 100f
                }
                value.endsWith("rem") -> value.dropLast(3).toFloatOrNull() ?: return null
                value.endsWith("em") -> {
                    val em = value.dropLast(2).toFloatOrNull() ?: return null
                    parentScale * em
                }
                value.endsWith("px") -> {
                    val px = value.dropLast(2).toFloatOrNull() ?: return null
                    px / 16f
                }
                value.endsWith("pt") -> {
                    val pt = value.dropLast(2).toFloatOrNull() ?: return null
                    pt * (96f / 72f) / 16f
                }
                else -> return null
            }
        }
        return scale.takeIf { it.isFinite() && it > 0f }
    }

    private fun isNoteref(element: Element): Boolean {
        val types = element.attr("epub:type").trim()
        if (types.isNotEmpty() &&
            types.split(Regex("\\s+")).any { it.equals("noteref", ignoreCase = true) }
        ) return true
        return element.attr("role").trim().equals("doc-noteref", ignoreCase = true)
    }

    private fun mergeStyle(style: String, parentScale: Float): InlineState {
        var fontSize: Float? = null
        var fontWeight: Boolean? = null
        var fontStyle: Boolean? = null
        var decoration: String? = null
        var textAlign: Char? = null
        var verticalAlign: Int? = null
        var colorValue: Int? = null
        var hasColor = false
        var fontSizeImportant = false
        var fontWeightImportant = false
        var fontStyleImportant = false
        var decorationImportant = false
        var textAlignImportant = false
        var verticalAlignImportant = false
        var colorImportant = false

        for (declaration in parseCssDeclarations(style)) {
            val value = declaration.value.lowercase()
            when (declaration.name) {
                "font-size" -> {
                    val parsed = cssFontSizeScale(value, parentScale) ?: continue
                    if (declaration.important || !fontSizeImportant) {
                        fontSize = parsed
                        fontSizeImportant = declaration.important
                    }
                }
                "font-weight" -> {
                    val parsed = when (value) {
                        "normal", "lighter" -> false
                        "bold", "bolder" -> true
                        else -> value.toFloatOrNull()?.takeIf { it in 1f..1000f }?.let { it >= 600f }
                    } ?: continue
                    if (declaration.important || !fontWeightImportant) {
                        fontWeight = parsed
                        fontWeightImportant = declaration.important
                    }
                }
                "font-style" -> {
                    val parsed = when (value) {
                        "normal" -> false
                        "italic", "oblique" -> true
                        else -> null
                    } ?: continue
                    if (declaration.important || !fontStyleImportant) {
                        fontStyle = parsed
                        fontStyleImportant = declaration.important
                    }
                }
                "text-decoration", "text-decoration-line" -> {
                    if (!value.contains("none") && !value.contains("underline") &&
                        !value.contains("line-through")
                    ) continue
                    if (declaration.important || !decorationImportant) {
                        decoration = value
                        decorationImportant = declaration.important
                    }
                }
                "text-align" -> {
                    val parsed = when (value) {
                        "left", "start" -> 'L'
                        "justify" -> 'N'
                        "center" -> 'C'
                        "right", "end" -> 'R'
                        else -> null
                    } ?: continue
                    if (declaration.important || !textAlignImportant) {
                        textAlign = parsed
                        textAlignImportant = declaration.important
                    }
                }
                "vertical-align" -> {
                    val parsed = when (value) {
                        "super" -> 1
                        "sub" -> 2
                        "baseline" -> 0
                        else -> null
                    } ?: continue
                    if (declaration.important || !verticalAlignImportant) {
                        verticalAlign = parsed
                        verticalAlignImportant = declaration.important
                    }
                }
                "color" -> {
                    val parsed = when (value) {
                        "inherit" -> this.color
                        "initial", "unset" -> null
                        else -> parseCssColor(value) ?: continue
                    }
                    if (declaration.important || !colorImportant) {
                        colorValue = parsed
                        hasColor = true
                        colorImportant = declaration.important
                    }
                }
            }
        }

        var s = this
        fontSize?.let { s = s.copy(scale = it) }
        fontWeight?.let { s = s.copy(bold = it) }
        fontStyle?.let { s = s.copy(italic = it) }
        decoration?.let { value ->
            if (value.contains("none")) {
                s = s.copy(underline = false, strike = false)
            } else {
                if (value.contains("underline")) s = s.copy(underline = true)
                if (value.contains("line-through")) s = s.copy(strike = true)
            }
        }
        textAlign?.let { s = s.copy(align = it) }
        verticalAlign?.let { s = s.copy(script = it) }
        if (hasColor) s = s.copy(color = colorValue)
        return s
    }
}

private sealed interface WalkItem

private class EnterNode(
    val node: Node,
    val state: InlineState,
    val inPre: Boolean = false,
) : WalkItem

private class EndBlock(
    val restorePrefix: String? = null,
    val clearPrefix: Boolean = false,
    val popList: Boolean = false,
) : WalkItem

private class ListContext(val ordered: Boolean, var index: Int, val step: Int = 1) {
    fun next(value: Int? = null): Int {
        val current = value ?: index
        index = current + step
        return current
    }
}

private val IMG_OPTIONAL_ATTRS = arrayOf("style", "onclick", "width", "height", "alt")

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
        val protected = MixedContentCodec.protectForHtmlParser(html)
        if (protected.indexOf('<') == -1) {
            MixedContentCodec.canonicalize(protected).lines().forEach {
                val oo = sanitizeInlineMarks(it).trim()
                if (oo == "") return@forEach
                if (str.isNotEmpty()) str.append("\n")
                str.append("　　")
                str.append(oo)
            }
        } else {
            val content = Ksoup.parse(protected, redirectUrl ?: "").body()
            val nodes = ArrayDeque<WalkItem>()
            nodes.addFirst(EnterNode(content, InlineState()))
            val listStack = ArrayDeque<ListContext>()

            var lastIsBlock = true // 初始视为块开始，触发首行缩进
            var pendingSpace = false
            var pendingPrefix = ""

            fun appendAlignToken(align: Char) {
                when (align) {
                    'C' -> str.append(INLINE_START).append(STYLE_CTRL)
                        .append(InlineStyleTokens.ALIGN_CENTER).append(INLINE_SEP).append(INLINE_END)
                    'R' -> str.append(INLINE_START).append(STYLE_CTRL)
                        .append(InlineStyleTokens.ALIGN_RIGHT).append(INLINE_SEP).append(INLINE_END)
                    'L' -> str.append(INLINE_START).append(STYLE_CTRL)
                        .append(InlineStyleTokens.ALIGN_LEFT).append(INLINE_SEP).append(INLINE_END)
                }
            }

            fun takePrefix(): String {
                val p = pendingPrefix
                pendingPrefix = ""
                return p
            }

            fun appendInline(text: String, align: Char) {
                if (lastIsBlock) {
                    if (str.isNotEmpty()) str.append("\n")
                    if (align == 'C' || align == 'R' || align == 'L') {
                        appendAlignToken(align)
                    } else {
                        str.append("　　")
                    }
                    pendingSpace = false
                } else if (pendingSpace) {
                    str.append(' ')
                    pendingSpace = false
                }
                val prefix = takePrefix()
                if (prefix.isNotEmpty()) str.append(prefix)
                str.append(text)
                lastIsBlock = false
            }

            /**
             * `<pre>` 空行只保留换行与对齐标记；显式居中/右对齐沿用原标记，其余复用明确左对齐标记，不塞占位字符或缩进。
             */
            fun appendPreEmptyLine(align: Char) {
                if (str.isNotEmpty()) str.append("\n")
                appendAlignToken(if (align == 'N') 'L' else align)
                pendingSpace = false
                val prefix = takePrefix()
                if (prefix.isNotEmpty()) str.append(prefix)
                lastIsBlock = false
            }

            /**
             * 块级图片单独成行: 不消费 [pendingPrefix], 否则 `<li><img></li>` 会拼出 `• <img ...>`,
             * 独占一行时列表符号本就无需保留, 直接丢弃并复位。
             */
            fun appendImageBlock(tagText: String) {
                if (str.isNotEmpty()) str.append("\n")
                // 块级图片独占一行且由列排版统一居中, 不输出对齐 token 也不带列符号,
                // 保证整行就是 `<img ...>` (下游按 ^<img 与 srcReplaceChar 都能识别)
                pendingPrefix = ""
                pendingSpace = false
                str.append(tagText)
                lastIsBlock = false
            }

            fun styledText(text: String, state: InlineState): String {
                val attrs = state.attrs() ?: return text
                return buildString(text.length + attrs.length + 5) {
                    append(INLINE_START).append(STYLE_CTRL).append(attrs)
                    append(INLINE_SEP).append(text).append(INLINE_END)
                }
            }

            fun pushChildren(element: Element, state: InlineState, inPre: Boolean) {
                val children = element.childNodes()
                for (i in children.indices.reversed()) {
                    nodes.addFirst(EnterNode(children[i], state, inPre))
                }
            }

            while (nodes.isNotEmpty()) {
                val item = nodes.removeFirstOrNull() ?: continue
                when (item) {
                    is EndBlock -> {
                        lastIsBlock = true
                        pendingSpace = false
                        item.restorePrefix?.let { pendingPrefix = it }
                        if (item.clearPrefix) pendingPrefix = ""
                        if (item.popList) listStack.removeLastOrNull()
                    }
                    is EnterNode -> {
                        when (val node = item.node) {
                            is TextNode -> {
                                val raw = sanitizeInlineMarks(node.getWholeText())
                                if (raw.isNotEmpty()) {
                                    if (item.inPre) {
                                        // <pre> 保留换行与空行: 逐行重置块状态, 使每行都带 a=L 不缩进/不两端对齐
                                        var lineStart = 0
                                        while (true) {
                                            val lineEnd = raw.indexOf('\n', lineStart)
                                            if (lineEnd < 0) break
                                            val line = raw.substring(lineStart, lineEnd)
                                            when {
                                                line.isNotEmpty() -> appendInline(
                                                    styledText(
                                                        MixedContentCodec.escapeText(line),
                                                        item.state
                                                    ),
                                                    item.state.align
                                                )
                                                lastIsBlock -> appendPreEmptyLine(item.state.align)
                                            }
                                            lastIsBlock = true
                                            pendingSpace = false
                                            lineStart = lineEnd + 1
                                        }
                                        if (lineStart < raw.length) {
                                            appendInline(
                                                styledText(
                                                    MixedContentCodec.escapeText(raw.substring(lineStart)),
                                                    item.state
                                                ),
                                                item.state.align
                                            )
                                        }
                                    } else {
                                        val sb = StringBuilder(raw.length)
                                        var leadingWs = false
                                        var trailingWs = false
                                        // 只折叠 HTML 定义的回 ASCII 空白, 全角空格 U+3000 属排版缩进需保留
                                        for (c in raw) {
                                            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C') {
                                                if (sb.isEmpty()) leadingWs = true else trailingWs = true
                                            } else {
                                                if (trailingWs) {
                                                    sb.append(' ')
                                                    trailingWs = false
                                                }
                                                sb.append(c)
                                            }
                                        }
                                        if (sb.isEmpty()) {
                                            if (leadingWs && !lastIsBlock) pendingSpace = true
                                        } else {
                                            if (leadingWs && !lastIsBlock) pendingSpace = true
                                            appendInline(
                                                styledText(
                                                    MixedContentCodec.escapeText(sb.toString()),
                                                    item.state
                                                ),
                                                item.state.align
                                            )
                                            if (trailingWs) pendingSpace = true
                                        }
                                    }
                                }
                            }
                            is Element -> {
                                val tagName = node.tagName().lowercase()
                                when {
                                    tagName == "img" -> {
                                        val src = when {
                                            node.hasAttr("data-src") -> node.absUrl("data-src")
                                                .ifEmpty { node.attr("data-src") }
                                            node.hasAttr("data-original") -> node.absUrl("data-original")
                                                .ifEmpty { node.attr("data-original") }
                                            else -> node.absUrl("src").ifEmpty { node.attr("src") }
                                        }
                                        val img = buildString {
                                            append("<img src=\"").append(escapeAttr(src)).append('"')
                                            for (name in IMG_OPTIONAL_ATTRS) {
                                                val value = node.attr(name)
                                                if (value.isNotEmpty()) {
                                                    append(' ').append(name).append("=\"")
                                                        .append(escapeAttr(value)).append('"')
                                                }
                                            }
                                            append('>')
                                        }
                                        if (lastIsBlock &&
                                            (pendingPrefix.isEmpty() ||
                                                !node.attr("style").trim().equals("TEXT", ignoreCase = true))
                                        ) {
                                            appendImageBlock(img)
                                        } else {
                                            // 行内图片及待输出列表前缀项首的显式 TEXT 图: 与前文同段, 消费待输出前缀
                                            appendInline(img, item.state.align)
                                        }
                                    }
                                    tagName == "ruby" && node.getElementsByTag("img").isEmpty() -> {
                                        val rubyText = buildRuby(node)
                                        if (rubyText.isNotEmpty()) {
                                            appendInline(
                                                styledText(
                                                    MixedContentCodec.escapeText(rubyText),
                                                    item.state
                                                ),
                                                item.state.align
                                            )
                                        }
                                    }
                                    tagName == "hr" -> {
                                        lastIsBlock = true
                                        pendingSpace = false
                                        // 块级分隔线不啃列表符号也不带走它: 先摘掉前缀, 渲染后放回
                                        val savedPrefix = pendingPrefix
                                        pendingPrefix = ""
                                        appendInline("────────", 'C')
                                        pendingPrefix = savedPrefix
                                        lastIsBlock = true
                                        pendingSpace = false
                                    }
                                    tagName == "br" -> {
                                        lastIsBlock = true
                                        pendingSpace = false
                                    }
                                    tagName == "li" -> {
                                        lastIsBlock = true
                                        pendingSpace = false
                                        val prevPrefix = pendingPrefix
                                        val list = listStack.lastOrNull()
                                        pendingPrefix = if (list?.ordered == true) {
                                            val value = node.attr("value").trim().toIntOrNull()
                                            "${list.next(value)}. "
                                        } else {
                                            "• "
                                        }
                                        val liState = item.state.merge(node)
                                        // 回到外层时若无待恢复前缀则显式清空, 否则内层残余的 "• " 会让外层首段再吐一个符号
                                        nodes.addFirst(
                                            EndBlock(
                                                restorePrefix = prevPrefix.takeIf { it.isNotEmpty() },
                                                clearPrefix = prevPrefix.isEmpty(),
                                            )
                                        )
                                        pushChildren(node, liState, item.inPre)
                                    }
                                    tagName == "ul" || tagName == "ol" -> {
                                        lastIsBlock = true
                                        pendingSpace = false
                                        val ordered = tagName == "ol"
                                        val reversed = ordered && node.hasAttr("reversed")
                                        val start = if (!ordered) {
                                            1
                                        } else {
                                            node.attr("start").trim().toIntOrNull()
                                                ?: if (reversed) {
                                                    node.childNodes().count {
                                                        it is Element &&
                                                            it.tagName().equals("li", ignoreCase = true)
                                                    }
                                                } else {
                                                    1
                                                }
                                        }
                                        listStack.addLast(
                                            ListContext(ordered, start, if (reversed) -1 else 1)
                                        )
                                        // 保存外层列表上下文，避免内层结束后外层的列表符号/编号被冲掉
                                        val savedPrefix = pendingPrefix
                                        nodes.addFirst(
                                            EndBlock(
                                                popList = true,
                                                restorePrefix = savedPrefix.takeIf { it.isNotEmpty() }
                                            )
                                        )
                                        pendingPrefix = ""
                                        pushChildren(node, item.state.merge(node), item.inPre)
                                    }
                                    else -> {
                                        val isBlock = node.isBlock()
                                        if (isBlock) {
                                            lastIsBlock = true
                                            pendingSpace = false
                                            nodes.addFirst(EndBlock())
                                        }
                                        val childState = item.state.merge(node)
                                        val childInPre = item.inPre || tagName == "pre"
                                        pushChildren(node, childState, childInPre)
                                    }
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
        return str.toString()
    }

    fun escapeAttr(value: String): String {
        for (c in value) {
            if (c == '&' || c == '"' || c == '<' || c == '>') {
                val sb = StringBuilder(value.length + 8)
                for (ch in value) {
                    when (ch) {
                        '&' -> sb.append("&amp;")
                        '"' -> sb.append("&quot;")
                        '<' -> sb.append("&lt;")
                        '>' -> sb.append("&gt;")
                        else -> sb.append(ch)
                    }
                }
                return sb.toString()
            }
        }
        return value
    }

    private fun sanitizeInlineMarks(text: String): String {
        if (text.indexOf(INLINE_START) == -1 && text.indexOf(INLINE_SEP) == -1 &&
            text.indexOf(INLINE_END) == -1 && text.indexOf(STYLE_CTRL) == -1
        ) return text
        // STYLE_CTRL 一并剔除: 源码里的 U+0002 会被下游误认作样式区起始, 拆坏后续整段
        return text.filterNot {
            it == INLINE_START || it == INLINE_SEP || it == INLINE_END || it == STYLE_CTRL
        }
    }

    private fun normalizeRubyInline(raw: CharSequence): String {
        val out = StringBuilder(raw.length)
        var pendingSpace = false
        for (c in raw) {
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C') {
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
