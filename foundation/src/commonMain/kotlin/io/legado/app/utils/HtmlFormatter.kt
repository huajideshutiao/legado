package io.legado.app.utils

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.nodes.Node
import com.fleeksoft.ksoup.nodes.TextNode
import io.legado.app.constant.AppPattern

private const val RUBY_START = '\uFFF9'
private const val RUBY_SEP = '\uFFFA'
private const val RUBY_END = '\uFFFB'

fun String.stripInlineAnnotations(): String {
    if (indexOf(RUBY_START) == -1) return this
    val out = StringBuilder(length)
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c == RUBY_START) {
            val sep = indexOf(RUBY_SEP, i + 1)
            val end = if (sep == -1) -1 else indexOf(RUBY_END, sep + 1)
            if (end != -1) {
                out.append(this, i + 1, sep)
                i = end + 1
                continue
            }
        }
        if (c != RUBY_SEP && c != RUBY_END) out.append(c)
        i++
    }
    return out.toString()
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
            val nodes = ArrayDeque<Node>()
            nodes.add(content)

            var lastIsBlock = true // 初始视为块开始，触发首行缩进

            fun appendInline(text: String) {
                if (lastIsBlock) {
                    if (str.isNotEmpty()) str.append("\n")
                    str.append("　　")
                }
                str.append(text)
                lastIsBlock = false
            }

            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirstOrNull() ?: continue
                when (node) {
                    is TextNode -> {
                        val text = sanitizeInlineMarks(node.getWholeText()).trim()
                        if (text.isNotEmpty()) appendInline(text)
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
                        } else if (tagName == "ruby" && !containsImg(node)) {
                            val rubyText = buildRuby(node)
                            if (rubyText.isNotEmpty()) appendInline(rubyText)
                        } else {
                            // 块级标签处理
                            val isBlock = node.isBlock() || tagName == "br"
                            if (isBlock && !lastIsBlock) {
                                lastIsBlock = true
                            }
                            // 将子节点逆序放入队列前端，实现深度优先遍历
                            val childNodes = node.childNodes()
                            for (i in childNodes.indices.reversed()) {
                                nodes.addFirst(childNodes[i])
                            }
                        }
                    }
                }
            }
        }
        return str.toString()
    }

    private fun sanitizeInlineMarks(text: String): String {
        if (text.indexOf(RUBY_START) == -1 && text.indexOf(RUBY_SEP) == -1 &&
            text.indexOf(RUBY_END) == -1
        ) return text
        return text.filterNot { it == RUBY_START || it == RUBY_SEP || it == RUBY_END }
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

    private fun containsImg(element: Element): Boolean {
        val children = element.childNodes()
        for (i in children.indices) {
            val child = children[i]
            if (child is Element && (child.tagName() == "img" || containsImg(child))) return true
        }
        return false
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
                                out.append(RUBY_START).append(baseText).append(RUBY_SEP)
                                    .append(rtText).append(RUBY_END)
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
