package io.legado.app.utils

import com.fleeksoft.io.StringReader
import com.fleeksoft.ksoup.parser.Parser
import com.fleeksoft.ksoup.parser.TokeniserState
import com.fleeksoft.ksoup.parser.TreeBuilder

object MixedContentCodec {

    enum class TokenKind {
        StartTag,
        EndTag,
        Comment,
        Doctype,
        RawText,
    }

    data class HtmlToken(
        val start: Int,
        val end: Int,
        val kind: TokenKind,
        val tagName: String = "",
    )

    fun protectForHtmlParser(text: String): String {
        if (text.indexOf('<') == -1) return text
        val tokens = scanTokens(text)
        val sb = StringBuilder(text.length + 16)
        var cursor = 0
        for (token in tokens) {
            if (cursor < token.start) appendProtected(sb, text, cursor, token.start)
            sb.append(text, token.start, token.end)
            cursor = token.end
        }
        if (cursor < text.length) appendProtected(sb, text, cursor, text.length)
        return sb.toString()
    }

    fun canonicalize(text: String): String {
        if (text.isEmpty()) return text
        if (text.indexOf('<') == -1 && text.indexOf('&') == -1 && text.indexOf('>') == -1) {
            return text
        }
        val tokens = scanTokens(text)
        val sb = StringBuilder(text.length + 16)
        var cursor = 0
        for (token in tokens) {
            if (cursor < token.start) appendCanonicalText(sb, text, cursor, token.start)
            sb.append(text, token.start, token.end)
            cursor = token.end
        }
        if (cursor < text.length) appendCanonicalText(sb, text, cursor, text.length)
        return sb.toString()
    }

    fun scanTokens(text: String): List<HtmlToken> {
        if (text.indexOf('<') == -1) return emptyList()
        val parser = Parser.htmlParser().setTrackPosition(true)
        val treeBuilder = parser.getTreeBuilder()
        val result = ArrayList<HtmlToken>()
        var search = 0
        while (search < text.length) {
            val lt = text.indexOf('<', search)
            if (lt == -1) break
            val token = readToken(text, lt, parser, treeBuilder)
            if (token == null) {
                search = lt + 1
            } else {
                result.add(token)
                search = token.end
            }
        }
        return result
    }

    internal fun escapeText(text: String): String {
        for (c in text) {
            if (c == '&' || c == '<' || c == '>') {
                val sb = StringBuilder(text.length + 8)
                appendEscaped(sb, text)
                return sb.toString()
            }
        }
        return text
    }

    private fun appendProtected(sb: StringBuilder, text: String, from: Int, to: Int) {
        var start = from
        for (i in from until to) {
            if (text[i] == '<') {
                if (i > start) sb.append(text, start, i)
                sb.append("&lt;")
                start = i + 1
            }
        }
        if (start < to) sb.append(text, start, to)
    }

    private fun appendCanonicalText(sb: StringBuilder, text: String, from: Int, to: Int) {
        if (from >= to) return
        val raw = text.substring(from, to)
        val decoded = if (raw.indexOf('&') != -1) EscapeUtils.unescapeHtml(raw) else raw
        appendEscaped(sb, decoded)
    }

    private fun appendEscaped(sb: StringBuilder, text: String) {
        for (c in text) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> sb.append(c)
            }
        }
    }

    private fun readToken(
        text: String,
        start: Int,
        parser: Parser,
        treeBuilder: TreeBuilder,
    ): HtmlToken? {
        if (start + 1 >= text.length) return null
        val next = text[start + 1]
        if (!(next in 'a'..'z' || next in 'A'..'Z' || next == '/' || next == '!' || next == '?')) {
            return null
        }
        val reader = StringReader(text)
        reader.skip(start.toLong())
        treeBuilder.initialiseParse(reader, "", parser)
        try {
            val tokeniser = treeBuilder.tokeniser ?: return null
            val token = tokeniser.read()
            val endPos = token.endPos()
            if (endPos <= 0) return null
            val end = start + endPos
            if (end <= start || end > text.length) return null
            if (token.isStartTag() || token.isEndTag()) {
                if (text[end - 1] != '>') return null
                if (hasNestedLessThanInTag(text, start, end)) return null
                if (token.isEndTag()) {
                    return HtmlToken(start, end, TokenKind.EndTag, token.asEndTag().name().lowercase())
                }
                val startTag = token.asStartTag()
                val tagName = startTag.name().lowercase()
                val rawState = when {
                    tagName == "script" -> TokeniserState.ScriptData
                    tagName == "plaintext" -> TokeniserState.PLAINTEXT
                    else -> treeBuilder.tagFor(startTag).textState()
                }
                if (rawState != null) {
                    tokeniser.transition(rawState)
                    while (true) {
                        val rawToken = tokeniser.read()
                        try {
                            if (rawToken.isEndTag()) {
                                val rawEnd = start + rawToken.endPos()
                                if (rawEnd > end && rawEnd <= text.length && text[rawEnd - 1] == '>') {
                                    return HtmlToken(start, rawEnd, TokenKind.RawText, tagName)
                                }
                                break
                            }
                            if (rawToken.isEOF()) break
                        } finally {
                            rawToken.reset()
                        }
                    }
                    return HtmlToken(start, text.length, TokenKind.RawText, tagName)
                }
                return HtmlToken(start, end, TokenKind.StartTag, tagName)
            }
            if (token.isComment()) {
                return HtmlToken(start, end, TokenKind.Comment)
            }
            if (token.isDoctype()) {
                if (text[end - 1] == '>') return HtmlToken(start, end, TokenKind.Doctype)
                return null
            }
            return null
        } finally {
            treeBuilder.completeParse()
        }
    }

    private fun hasNestedLessThanInTag(text: String, start: Int, end: Int): Boolean {
        val limit = end - 1
        var i = start + 1
        if (i < limit && text[i] == '/') i++
        while (i < limit) {
            val c = text[i]
            if (c == '<') return true
            if (isHtmlSpace(c) || c == '/' || c == '>') break
            i++
        }
        while (i < limit) {
            val c = text[i]
            if (isHtmlSpace(c) || c == '/') {
                i++
                continue
            }
            if (c == '>') break
            if (c == '<') return true
            if (c == '=') i++
            while (i < limit) {
                val a = text[i]
                if (a == '<') return true
                if (a == '=' || isHtmlSpace(a) || a == '/' || a == '>') break
                i++
            }
            if (i >= limit) break
            if (isHtmlSpace(text[i])) {
                while (i < limit && isHtmlSpace(text[i])) i++
            }
            if (i >= limit) break
            if (text[i] != '=') continue
            i++
            while (i < limit && isHtmlSpace(text[i])) i++
            if (i >= limit) break
            val v = text[i]
            if (v == '"' || v == '\'') {
                val quote = v
                i++
                while (i < limit && text[i] != quote) i++
                if (i < limit) i++
            } else {
                while (i < limit) {
                    val u = text[i]
                    if (u == '<') return true
                    if (isHtmlSpace(u) || u == '>') break
                    i++
                }
            }
        }
        return false
    }

    private fun isHtmlSpace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C'
}
