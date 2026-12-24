package io.legado.app.format.epub

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.nodes.TextNode
import com.fleeksoft.ksoup.select.Elements
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.utils.Base64Lenient
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.isDataUrl
import io.legado.app.utils.parseCssDeclarations
import io.legado.app.utils.resolveCssDeclaration
import io.legado.app.utils.resolveCssImageDimensions

/** EPUB 章节正文装配, 按阅读顺序与 fragment 边界截取。 */
internal object EpubContentReader {
    fun read(readingOrder: List<EpubResource>, chapter: BookChapter, deleteTags: Long): String {
        val nextChapterFirstResourceHref = chapter.getVariable("nextUrl").substringBeforeLast("#")
        val currentChapterFirstResourceHref = chapter.url.substringBeforeLast("#")
        check(readingOrder.any { it.href == currentChapterFirstResourceHref }) {
            "EPUB 章节资源不在阅读顺序中：${chapter.url}"
        }
        val isLastChapter = nextChapterFirstResourceHref.isBlank()
        val startFragmentId = chapter.startFragmentId
        val endFragmentId = chapter.endFragmentId
        val elements = Elements()
        var findChapterFirstSource = false
        val includeNextChapterResource = !endFragmentId.isNullOrBlank()
        val sameNextResource = !isLastChapter && currentChapterFirstResourceHref == nextChapterFirstResourceHref
        // 一些书籍依靠href索引的resource会包含多个章节, 需依据fragmentId截取当前章节内容
        for (res in readingOrder) {
            if (!findChapterFirstSource) {
                if (currentChapterFirstResourceHref != res.href) continue
                findChapterFirstSource = true
                // 第一个xhtml文件
                elements.add(getBody(res, startFragmentId, endFragmentId.takeIf { sameNextResource }, deleteTags).first)
                // 不是最后章节 且 已经遍历到下一章节的内容时停止
                if (!isLastChapter && res.href == nextChapterFirstResourceHref) break
                continue
            }
            if (nextChapterFirstResourceHref != res.href) {
                // 其余部分
                elements.add(getBody(res, null, null, deleteTags).first)
            } else {
                // 下一章节的第一个xhtml
                if (includeNextChapterResource) {
                    // 有Fragment 则添加到上一章节; endFragmentId 在下一资源实际命中才并入,
                    // 锚失效时按当前资源边界收束, 防止下一章整文件并入当前章末尾造成内容错位重复
                    val (body, endAnchorHit) = getBody(res, null, endFragmentId, deleteTags)
                    if (endAnchorHit) {
                        elements.add(body)
                    }
                }
                break
            }
        }
        // title标签中的内容不需要显示在正文中, 去除
        elements.select("title").remove()
        elements.select("img").forEach { normalizeImage(it) }
        val tag = Book.rubyTag
        if (deleteTags and tag == tag) {
            elements.select("rp, rt").remove()
        }
        val html = elements.outerHtml()
        return HtmlFormatter.formatKeepImg(html)
    }

    private data class ParsedImage(
        val mode: String?,
        val cssWidth: String?,
        val cssHeight: String?,
        val width: String,
        val height: String,
    )

    private fun parseImageSource(element: Element, allowMode: Boolean): ParsedImage {
        val rawStyle = element.attr("style").trim()
        val mode = if (allowMode) rawStyle.uppercase().takeIf {
            it == Book.imgStyleText || it == Book.imgStyleFull || it == Book.imgStyleSingle
        } else {
            null
        }
        var cssWidth: String? = null
        var cssHeight: String? = null
        if (mode == null && rawStyle.isNotEmpty()) {
            val dimensions = resolveCssImageDimensions(rawStyle)
            cssWidth = dimensions.width
            cssHeight = dimensions.height
        }
        return ParsedImage(
            mode = mode,
            cssWidth = cssWidth,
            cssHeight = cssHeight,
            width = element.attr("width").trim(),
            height = element.attr("height").trim(),
        )
    }

    private fun enclosingSvg(element: Element): Element? {
        var node = element.parent()
        while (node != null) {
            val current = node
            when (current.tagName().lowercase()) {
                "svg" -> return current
                "foreignobject" -> return null
            }
            node = current.parent()
        }
        return null
    }

    private fun normalizeImage(img: Element) {
        val src = img.attr("src")
        val alt = img.attr("alt")
        val own = parseImageSource(img, allowMode = true)
        val outer = enclosingSvg(img)?.let { parseImageSource(it, allowMode = false) }
        val mode = own.mode
        val cssWidth = if (mode == null) own.cssWidth ?: outer?.cssWidth else null
        val cssHeight = if (mode == null) own.cssHeight ?: outer?.cssHeight else null
        val width = if (mode == null && own.width.isEmpty()) outer?.width.orEmpty() else own.width
        val height = if (mode == null && own.height.isEmpty()) outer?.height.orEmpty() else own.height
        val style = when {
            mode != null -> mode
            cssWidth != null || cssHeight != null -> buildString {
                cssWidth?.let { append("width:").append(it) }
                if (cssHeight != null) {
                    if (isNotEmpty()) append(';')
                    append("height:").append(cssHeight)
                }
            }
            else -> ""
        }
        img.clearAttributes()
        img.attr("src", src)
        if (style.isNotEmpty()) img.attr("style", style)
        if (width.isNotEmpty()) img.attr("width", width)
        if (height.isNotEmpty()) img.attr("height", height)
        if (alt.isNotEmpty()) img.attr("alt", alt)
    }

    private fun trimBefore(node: Element, root: Element) {
        var current: Element? = node
        while (current != null && current !== root) {
            val parent = current.parent()
            var sibling = current.previousSibling()
            while (sibling != null) {
                val previous = sibling.previousSibling()
                sibling.remove()
                sibling = previous
            }
            current = parent
        }
    }

    private fun trimAfter(node: Element, root: Element) {
        if (node === root) {
            root.empty()
            return
        }
        var current: Element? = node
        while (current != null && current !== root) {
            val parent = current.parent()
            var sibling = current.nextSibling()
            while (sibling != null) {
                val next = sibling.nextSibling()
                sibling.remove()
                sibling = next
            }
            if (current === node) current.remove()
            current = parent
        }
    }

    private fun filterHidden(
        element: Element,
        inheritedVisible: Boolean,
        isRoot: Boolean,
    ): Boolean {
        val declarations = parseCssDeclarations(element.attr("style"))
        if (resolveCssDeclaration(declarations, "display")?.value?.equals("none", ignoreCase = true) == true) {
            dropHidden(element, isRoot)
            return false
        }
        val visibility = resolveCssDeclaration(declarations, "visibility")?.value?.lowercase()
        val ownVisible = when (visibility) {
            "hidden", "collapse" -> false
            "visible", "initial" -> true
            else -> inheritedVisible
        }
        if (ownVisible) {
            for (child in element.childNodes()) {
                if (child is Element) filterHidden(child, true, false)
            }
            return true
        }
        val children = element.childNodes()
        for (child in children) {
            if (child is TextNode) child.remove()
        }
        var hasVisible = false
        for (child in children) {
            if (child is Element && filterHidden(child, false, false)) {
                hasVisible = true
            }
        }
        if (!hasVisible) {
            dropHidden(element, isRoot)
            return false
        }
        return true
    }

    private fun dropHidden(element: Element, isRoot: Boolean) {
        if (isRoot) element.empty() else element.remove()
    }

    private fun getBody(res: EpubResource, startFragmentId: String?, endFragmentId: String?, deleteTags: Long): Pair<Element, Boolean> {
        // Ksoup 可能会修复不规范的 xhtml 文件, 解析处理后再获取
        val bodyElement = Ksoup.parse(res.data.decodeToString()).body()
        val startAnchor = startFragmentId?.takeIf { it.isNotBlank() }?.let { bodyElement.getElementById(it) }
        val endAnchor = endFragmentId?.takeIf { it.isNotBlank() }?.let { bodyElement.getElementById(it) }
        val endAnchorHit = endFragmentId.isNullOrBlank() || endAnchor != null
        if (startAnchor != null) trimBefore(startAnchor, bodyElement)
        if (endAnchor != null && endFragmentId != startFragmentId) trimAfter(endAnchor, bodyElement)
        val html = bodyElement.parent()
        val htmlDeclarations = parseCssDeclarations(html?.attr("style").orEmpty())
        bodyElement.children().run {
            select("script").remove()
            select("style").remove()
        }
        if (resolveCssDeclaration(htmlDeclarations, "display")?.value?.equals("none", ignoreCase = true) == true) {
            bodyElement.empty()
        } else {
            val htmlVisibility = resolveCssDeclaration(htmlDeclarations, "visibility")?.value?.lowercase()
            filterHidden(bodyElement, htmlVisibility != "hidden" && htmlVisibility != "collapse", isRoot = true)
        }
        // 去除正文中的 H 标签 (部分书籍标题与阅读标题重复)
        val tag = Book.hTag
        if (deleteTags and tag == tag) {
            bodyElement.run {
                select("h1, h2, h3, h4, h5, h6").remove()
            }
        }
        bodyElement.select("svg").forEach { svg ->
            if (svg.select("image").isNotEmpty()) return@forEach
            if (svg.attr("xmlns") != "http://www.w3.org/2000/svg") {
                svg.attr("xmlns", "http://www.w3.org/2000/svg")
            }
            val payload = Base64Lenient.encodeToString(svg.outerHtml().encodeToByteArray())
            val svgImg = Element("img").attr("src", "data:image/svg+xml;base64,$payload")
            for (name in arrayOf("style", "width", "height", "alt")) {
                val value = svg.attr(name)
                if (value.isNotEmpty()) svgImg.attr(name, value)
            }
            svg.replaceWith(svgImg)
        }
        // SVG <image> 转 <img>
        bodyElement.select("image").forEach {
            it.tagName("img")
            it.attr("src", it.attr("href").ifBlank { it.attr("xlink:href") })
        }
        // 解析 img src 为 zip 内绝对路径 (供 getImage 查找)
        bodyElement.select("img").forEach {
            val src = it.attr("src").trim()
            if (src.isEmpty()) {
                // 空 src 若走 resolvePath 会解析成章节自身路径, 导致 <img> 指向 xhtml
                it.removeAttr("src")
            } else if (src.isDataUrl()) {
                it.attr("src", src)
            } else {
                // 用 EpubParser.resolvePath 规范化相对路径为 zip 内绝对路径
                val resolvedHref = EpubParser.resolvePath(res.href, src)
                it.attr("src", resolvedHref)
            }
        }
        return bodyElement to endAnchorHit
    }
}
