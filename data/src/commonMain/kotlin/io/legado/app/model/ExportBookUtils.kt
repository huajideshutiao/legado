package io.legado.app.model

import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Entities
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.model.webBook.WebBookRuleUtils
import io.legado.app.utils.EscapeUtils

/**
 * 导出书籍公共工具：范围/分卷计算、ComicInfo 生成与 EPUB 导出行处理。
 *
 * @see <a href="https://anansi-project.github.io/docs/comicinfo/schema">ComicInfo schema</a>
 */
object ExportBookUtils {

    /**
     * 解析分割 epub 后的数量。
     *
     * @param total 章节总数
     * @param size 每个 epub 文件包含多少章节
     * @return 分割后的 epub 文件数(余数进位)
     */
    fun paresNumOfEpub(total: Int, size: Int): Int {
        val i = total % size
        var result = total / size
        if (i > 0) {
            result++
        }
        return result
    }

    /**
     * 解析范围字符串。
     *
     * 支持单值(`"5"`)和区间(`"1-3"`)混合, 逗号分隔。
     * 输入为 1-based 章节号, 输出为 0-based 索引集合(与 app 端 `CustomExporter` 原逻辑一致)。
     *
     * @param scope 范围字符串(如 `"1-3,5,7-9"`)
     * @return 0-based 索引集合(保持插入顺序, linkedSetOf)
     */
    fun parseScope(scope: String): Set<Int> {
        val split = scope.split(",")

        val result = linkedSetOf<Int>()
        for (s in split) {
            val v = s.split("-")
            if (v.size != 2) {
                result.add(s.toInt() - 1)
                continue
            }
            val left = v[0].toInt()
            val right = v[1].toInt()
            if (left > right) {
                AppLog.put("Error expression : $s; left > right")
                continue
            }
            for (i in left..right)
                result.add(i - 1)
        }
        return result
    }

    /**
     * 构建 `ComicInfo.xml`(cbz 元数据), 符合 ComicInfo schema 规范。
     *
     * @param book 书籍(取 name/author/intro/kind)
     * @param pageCount 总页数
     * @return ComicInfo.xml 字符串
     */
    fun buildComicInfo(book: Book, pageCount: Int): String {
        fun esc(s: String?): String = (s ?: "")
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<ComicInfo xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" ")
            append("xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\">\n")
            append("  <Title>").append(esc(book.name)).append("</Title>\n")
            book.getRealAuthor().takeIf { it.isNotBlank() }?.let {
                append("  <Writer>").append(esc(it)).append("</Writer>\n")
            }
            book.getDisplayIntro().takeIf { !it.isNullOrBlank() }?.let {
                append("  <Summary>").append(esc(it)).append("</Summary>\n")
            }
            book.kind?.takeIf { it.isNotBlank() }?.let {
                append("  <Genre>").append(esc(it.replace(",", ", "))).append("</Genre>\n")
            }
            append("  <PageCount>").append(pageCount).append("</PageCount>\n")
            append("  <LanguageISO>zh</LanguageISO>\n")
            append("  <Manga>Yes</Manga>\n")
            append("</ComicInfo>\n")
        }
    }

    fun rewriteExportImageSrc(
        content: String,
        resolveImageSrc: (String) -> String?,
    ): String {
        // 只替换命中的 src 原值区间；无命中时原样返回，保留全部换行与缩进。
        val images = WebBookRuleUtils.parseImageTags(content)
        var out: StringBuilder? = null
        var xmlSettings: Document.OutputSettings? = null
        var cursor = 0
        for (image in images) {
            val src = image.element.attr("src")
            if (src.isEmpty()) continue
            val valueRange = image.element.attributes().sourceRange("src").valueRange()
            if (!valueRange.isTracked()) continue
            val from = image.start + valueRange.startPos()
            val to = image.start + valueRange.endPos()
            if (from < cursor || to < from || to > content.length) continue
            val replacement = resolveImageSrc(src) ?: continue
            val builder = out ?: StringBuilder(content.length).also { out = it }
            val settings = xmlSettings ?: xmlOutputSettings().also { xmlSettings = it }
            builder.append(content, cursor, from)
            builder.append(Entities.escape(replacement, settings))
            cursor = to
        }
        val builder = out ?: return content
        builder.append(content, cursor, content.length)
        return builder.toString()
    }

    fun formatExportHtml(
        content: String,
        escapeNonImageText: Boolean,
        singleImageDivClass: String,
        singleImageClass: String?,
        resolveImageSrc: ((String) -> String?)? = null,
    ): String {
        val images = WebBookRuleUtils.parseImageTags(content)
        val xmlSettings = xmlOutputSettings()
        val out = StringBuilder(content.length + 32)
        val lineImages = ArrayList<WebBookRuleUtils.ImageTagSpan>()
        var firstLine = true

        fun flushLine(lineStart: Int, lineEnd: Int, imagesInLine: List<WebBookRuleUtils.ImageTagSpan>) {
            var trimStart = lineStart
            var trimEnd = lineEnd
            while (trimStart < trimEnd && content[trimStart].isWhitespace()) trimStart++
            while (trimEnd > trimStart && content[trimEnd - 1].isWhitespace()) trimEnd--
            if (trimStart >= trimEnd) return
            if (!firstLine) out.append('\n')
            firstLine = false
            val singleImage = imagesInLine.size == 1 &&
                trimStart == imagesInLine[0].start &&
                trimEnd == imagesInLine[0].end
            out.append(if (singleImage) "<div class=\"$singleImageDivClass\">" else "<p>")
            var cursor = trimStart
            for (image in imagesInLine) {
                if (cursor < image.start) {
                    if (escapeNonImageText) {
                        out.append(escapeXmlText(content.substring(cursor, image.start), xmlSettings))
                    } else {
                        out.append(content, cursor, image.start)
                    }
                }
                val element = image.element
                val src = element.attr("src")
                val replacement = if (src.isNotEmpty()) resolveImageSrc?.invoke(src) else null
                if (replacement != null) {
                    element.attr("src", replacement)
                }
                element.removeAttr("onclick")
                if (element.attr("alt").isEmpty()) {
                    element.attr("alt", "")
                }
                if (singleImage) {
                    singleImageClass?.let { imageClass ->
                        val classes = element.attr("class").split(' ').filter { it.isNotBlank() }
                        if (imageClass !in classes) {
                            element.attr("class", (classes + imageClass).joinToString(" "))
                        }
                    }
                }
                out.append(element.outerHtml())
                cursor = image.end
            }
            if (cursor < trimEnd) {
                if (escapeNonImageText) {
                    out.append(escapeXmlText(content.substring(cursor, trimEnd), xmlSettings))
                } else {
                    out.append(content, cursor, trimEnd)
                }
            }
            out.append(if (singleImage) "</div>" else "</p>")
        }

        // 仅在图片区间之外识别换行分段，图片属性内的换行不拆行。
        var imageIndex = 0
        var lineStart = 0
        var i = 0
        while (i < content.length) {
            if (imageIndex < images.size && i == images[imageIndex].start) {
                val image = images[imageIndex++]
                lineImages.add(image)
                i = image.end
                continue
            }
            val c = content[i]
            if (c == '\r' || c == '\n') {
                flushLine(lineStart, i, lineImages)
                lineImages.clear()
                i++
                if (c == '\r' && i < content.length && content[i] == '\n') i++
                lineStart = i
                continue
            }
            i++
        }
        flushLine(lineStart, content.length, lineImages)
        return out.toString()
    }
}

// syntax(xml) 同时选用 EscapeMode.xhtml，Entities.escape 据此丢弃 XML 1.0 非法字符。
private fun xmlOutputSettings(): Document.OutputSettings =
    Document.OutputSettings()
        .syntax(Document.OutputSettings.Syntax.xml)
        .escapeMode(Entities.EscapeMode.xhtml)
        .prettyPrint(false)

private fun escapeXmlText(text: String, settings: Document.OutputSettings): String =
    Entities.escape(EscapeUtils.unescapeHtml(text), settings)
