package io.legado.app.model.webBook

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.parser.Parser
import io.legado.app.utils.MixedContentCodec

/**
 * webBook 共用规则解析与正文图片标签定位工具。
 *
 * 原 `WebBook.parseBoolean` / `WebBook.parseRulePrefix` 是 object WebBook 的 internal 方法,
 * 抽到独立工具后可被 shared 模块的 BookList/BookReview 直接调用,
 * 同时 app 端 WebBook/BookReview/BookChapterList 仍可继续使用。
 *
 * parseBoolean / parseRulePrefix 保持原 WebBook 行为；图片标签定位复用 MixedContentCodec 的 token 边界。
 */
object WebBookRuleUtils {

    /**
     * JS 规则求值结果 → Boolean。
     * 支持原生 Boolean / 数值 / 字符串 ("false"/"0"/"null"/空 视为 false)。
     */
    fun parseBoolean(raw: Any?): Boolean = when (raw) {
        null -> false
        is Boolean -> raw
        is Number -> raw.toDouble() != 0.0
        else -> {
            val s = raw.toString().trim()
            s.isNotEmpty() && !s.equals("false", true) && s != "0" && s != "null"
        }
    }

    /**
     * 解析规则前缀:
     * - "-" 开头: 反转列表 (reverse=true), 去掉前缀
     * - "+" 开头: 仅去掉前缀 (reverse=false)
     */
    fun parseRulePrefix(rule: String?): ParsedRule {
        var reverse = false
        var r = rule ?: ""
        if (r.startsWith("-")) {
            reverse = true
            r = r.substring(1)
        }
        if (r.startsWith("+")) {
            r = r.substring(1)
        }
        return ParsedRule(r, reverse)
    }

    internal fun parseImageTags(text: String): List<ImageTagSpan> {
        val result = ArrayList<ImageTagSpan>()
        for (token in MixedContentCodec.scanTokens(text)) {
            if (token.kind != MixedContentCodec.TokenKind.StartTag) continue
            if (token.tagName != "img" && token.tagName != "image") continue
            val doc = Ksoup.parse(
                text.substring(token.start, token.end),
                Parser.htmlParser().setTrackPosition(true)
            )
            doc.outputSettings()
                .syntax(Document.OutputSettings.Syntax.xml)
                .prettyPrint(false)
            val element = doc.selectFirst("img")
            if (element != null && element.hasAttr("src")) {
                result.add(ImageTagSpan(element, token.start, token.end))
            }
        }
        return result
    }

    data class ParsedRule(val rule: String, val reverse: Boolean)

    internal data class ImageTagSpan(
        val element: Element,
        val start: Int,
        val end: Int,
    )
}
