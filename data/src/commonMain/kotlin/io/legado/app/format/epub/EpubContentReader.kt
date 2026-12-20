package io.legado.app.format.epub

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.select.Elements
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.utils.Base64Lenient
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.isDataUrl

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
        // 一些书籍依靠href索引的resource会包含多个章节, 需依据fragmentId截取当前章节内容
        for (res in readingOrder) {
            if (!findChapterFirstSource) {
                if (currentChapterFirstResourceHref != res.href) continue
                findChapterFirstSource = true
                // 第一个xhtml文件
                elements.add(getBody(res, startFragmentId, endFragmentId, deleteTags).first)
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
        elements.select("[style*=display:none]").remove()
        elements.select("img").forEach {
            if (it.attributesSize() <= 1) {
                return@forEach
            }
            val src = it.attr("src")
            it.clearAttributes()
            it.attr("src", src)
        }
        val tag = Book.rubyTag
        if (deleteTags and tag == tag) {
            elements.select("rp, rt").remove()
        }
        val html = elements.outerHtml()
        return HtmlFormatter.formatKeepImg(html)
    }

    /**
     * 返回 (正文, endFragmentId 是否在资源内命中)。endFragmentId 为空时恒 true (无并入要求)。
     * 锚点命中即边界确定: getElementById 命中元素含唯一 id, 其序列化开始标签(单行且含 id)
     * 在资源串内唯一, 字符串锚定精确可靠。
     */
    private fun getBody(res: EpubResource, startFragmentId: String?, endFragmentId: String?, deleteTags: Long): Pair<Element, Boolean> {
        // Ksoup 可能会修复不规范的 xhtml 文件, 解析处理后再获取
        var bodyElement = Ksoup.parse(res.data.decodeToString()).body()
        val endAnchorHit = endFragmentId.isNullOrBlank() ||
            bodyElement.getElementById(endFragmentId) != null
        bodyElement.children().run {
            select("script").remove()
            select("style").remove()
        }
        var bodyString = bodyElement.outerHtml()
        val originBodyString = bodyString
        // 某些 xhtml 文件章节标题和内容不在一个节点或不是兄弟节点, 用 FragmentId 截取
        if (!startFragmentId.isNullOrBlank()) {
            bodyElement.getElementById(startFragmentId)?.outerHtml()?.let {
                val tagStart = it.substringBefore("\n")
                bodyString = tagStart + bodyString.substringAfter(tagStart)
            }
        }
        if (!endFragmentId.isNullOrBlank() && endFragmentId != startFragmentId) {
            bodyElement.getElementById(endFragmentId)?.outerHtml()?.let {
                val tagStart = it.substringBefore("\n")
                bodyString = bodyString.substringBefore(tagStart)
            }
        }
        // 截取过再重新解析
        if (bodyString != originBodyString) {
            bodyElement = Ksoup.parse(bodyString).body()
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
            svg.replaceWith(Element("img").attr("src", "data:image/svg+xml;base64,$payload"))
        }
        // SVG <image> 转 <img>
        bodyElement.select("image").forEach {
            it.tagName("img")
            it.attr("src", it.attr("href").ifBlank { it.attr("xlink:href") })
        }
        // 解析 img src 为 zip 内绝对路径 (供 getImage 查找)
        bodyElement.select("img").forEach {
            val src = it.attr("src").trim()
            if (src.isDataUrl()) {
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
