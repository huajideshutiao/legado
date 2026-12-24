package io.legado.app.lib.epublib.util

import io.legado.app.lib.epublib.domain.Resource

/**
 * Various resource utility methods
 * 
 * @author paul
 */
object ResourceUtil {
    /**
     * 快速创建HTML类型的Resource
     * 
     * @param title 章节的标题
     * @param txt   章节的正文
     * @param model html模板
     * @return 返回Resource
     */
    fun createChapterResource(title: String, txt: String, model: String, href: String?): Resource {
        var title = title
        val ori_title: String? = title
        title = title.replaceFirst("\\s+".toRegex(), "</span><br />")
        if (title.contains("</span>")) {
            title = "<span class=\"chapter-sequence-number\">" + title
        }
        val html = model.replace("{title}", title)
            .replace("{ori_title}", ori_title!!)
            .replace("{content}", StringUtil.formatChapterHtml(txt))
        return Resource(html.toByteArray(), href)
    }

    fun createPublicResource(
        name: String,
        author: String,
        intro: String?,
        kind: String?,
        wordCount: String?,
        model: String,
        href: String?
    ): Resource {
        val html = model.replace("{name}", name)
            .replace("{author}", author)
            .replace("{kind}", if (kind == null) "" else kind)
            .replace("{wordCount}", if (wordCount == null) "" else wordCount)
            .replace("{intro}", StringUtil.formatHtml(if (intro == null) "" else intro))
        return Resource(html.toByteArray(), href)
    }
}
