package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.REMOTE_ARCHIVE_META_VARIABLE
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.lib.epublib.domain.EpubBook
import io.legado.app.lib.epublib.domain.MediaType
import io.legado.app.lib.epublib.domain.MediaTypes
import io.legado.app.lib.epublib.domain.Resource
import io.legado.app.lib.epublib.domain.TOCReference
import io.legado.app.lib.epublib.epub.EpubReader
import io.legado.app.lib.epublib.epub.ResourcesLoader
import io.legado.app.lib.epublib.util.zip.ZipFileWrapper
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.encodeURI
import io.legado.app.utils.ignoreError
import io.legado.app.utils.isDataUrl
import io.legado.app.utils.isXml
import io.legado.app.help.coroutine.runBlockingInScope
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.parser.Parser
import com.fleeksoft.ksoup.select.Elements
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.Charset

/**
 * EpubFile epub 解析 (jvmAndAndroidMain)。
 *
 * # KMP 化说明
 * 原 app 端 `EpubFile` 依赖 `android.graphics.Bitmap`/`BitmapFactory`/`ParcelFileDescriptor`/
 * `AndroidZipFile`/`BookHelp.getBookPFD`/`AppWebDav.authorization`, 已下沉到本文件:
 * - **Bitmap 编解码**: 拆分为 expect/actual ([LocalEpubResource] / [decodeBitmap] / [compressBitmap]),
 *   android actual 用 BitmapFactory, jvm actual 用 ImageIO
 * - **本地文件打开**: 封装到 [LocalEpubResource] expect class, android actual 用
 *   ParcelFileDescriptor + `AndroidZipFile` (零拷贝随机访问), jvm actual 直接用 `java.util.zip.ZipFile`
 * - **远程文件**: 走跨平台的 [RemoteZipWrapper] (commonMain), 无需 expect/actual
 * - **AppWebDav.authorization**: 替换为 [AppWebDavShared.authorization] (commonMain 等价物)
 *
 * # 为何在 jvmAndAndroidMain 而非 commonMain
 * 本文件依赖 [epublib](`io.legado.app.lib.epublib.*`, jvmAndAndroidMain) + [RemoteZipWrapper]
 * (commonMain) + `java.io.File`/`java.net.URI`/`java.nio.charset.Charset` (JVM 专属),
 * 这些在 commonMain 不可见。iOS/鸿蒙 epub 支持待 epublib 全平台化后再迁移到 commonMain。
 *
 * expect/actual 声明见 [EpubFilePlatform.kt](commonMain/.../EpubFilePlatform.kt)。
 */
class EpubFile(var book: Book) {

    companion object : BaseFileBook {
        private var eFile: EpubFile? = null

        @Synchronized
        private fun getEFile(book: Book): EpubFile {
            if (eFile == null || eFile?.book?.bookUrl != book.bookUrl) {
                eFile = EpubFile(book)
                //对于Epub文件默认不启用替换
                //io.legado.app.data.entities.Book getUseReplaceRule
                return eFile!!
            }
            eFile?.book = book
            return eFile!!
        }

        override fun getChapterList(book: Book): ArrayList<BookChapter> {
            return getEFile(book).getChapterList()
        }

        override fun getContent(book: Book, chapter: BookChapter): String? {
            return getEFile(book).getContent(chapter)
        }

        override fun getImage(
            book: Book,
            href: String
        ): InputStream? {
            return getEFile(book).getImage(href)
        }

        @Synchronized
        override fun upBookInfo(book: Book) {
            return getEFile(book).upBookInfo()
        }

        override fun clear() {
            eFile = null
        }
    }

    private var mCharset: Charset = Charset.defaultCharset()

    // 替代原 android.os.ParcelFileDescriptor; 平台 actual 内持 ParcelFileDescriptor / java.util.zip.ZipFile
    @Volatile
    private var localResource: LocalEpubResource? = null

    @Volatile
    private var remoteZipWrapper: RemoteZipWrapper? = null

    @Volatile
    private var epubBook: EpubBook? = null
        get() = field ?: synchronized(this) {
            field ?: readEpub().also { field = it }
        }

    @Volatile
    private var epubBookContents: List<Resource>? = null
        get() = field ?: synchronized(this) {
            field ?: epubBook?.contents?.filterNotNull()?.also { field = it }
        }

    init {
        upBookCover(true)
    }

    /**
     * 重写epub文件解析代码，直接读出压缩包文件生成Resources给epublib
     * 对于远程EPUB文件，使用RemoteZipWrapper实现动态加载（不全量下载）
     */
    private fun readEpub(): EpubBook {
        return try {
            val parsed = if (book.bookUrl.startsWith(BookType.webDavTag) || book.bookUrl.startsWith("http")) {
                readEpubRemote()
            } else {
                // 本地路径走平台 actual: android 用 PFD + AndroidZipFile (零拷贝),
                // jvm 用 java.util.zip.ZipFile (经 LocalEpubResource 封装)
                // res.epubBook 返回 Any? (commonMain expect 不见 EpubBook), cast 回 EpubBook
                LocalEpubResource(book).let { res ->
                    localResource = res
                    res.epubBook as EpubBook
                }
            }
            val spineReferences = parsed.spine.spineReferences.orEmpty()
            if (parsed.opfResource == null || spineReferences.none { it.resource != null }) {
                throw IllegalStateException("EpubParser: OPF/spine 解析失败: ${book.bookUrl}")
            }
            parsed
        } catch (t: Throwable) {
            ignoreError { localResource?.close() }
            localResource = null
            ignoreError { remoteZipWrapper?.close() }
            remoteZipWrapper = null
            throw t
        }
    }

    /**
     * 使用RemoteZipWrapper动态加载远程EPUB
     * 类似CBZ的处理方式：仅下载中央目录元数据，文件内容按需获取
     */
    private fun readEpubRemote(): EpubBook {
        val url = book.getRemoteUrl() ?: book.bookUrl
        // 带 serverID 的路径按该服务器解析 (失败原样抛出); 只有无 serverID 才回落默认配置
        val webDav = runBlockingInScope(EmptyCoroutineContext) {
            AppWebDavShared.webDavForPathAwait(url)
        } ?: throw IllegalStateException("Epub: WebDav 未配置, 无法加载远程 epub. url: $url")

        var size = 0L
        var eocd = 0L
        var central = 0L
        var entryCount = 0
        // 从书籍变量中恢复缓存的元数据（如果存在）
        book.getVariable(REMOTE_ARCHIVE_META_VARIABLE)
            .takeIf { it.startsWith("epub:") }?.substring(5)?.split(",")
            ?.let { p ->
                eocd = p.getOrNull(0)?.toLongOrNull() ?: 0L
                central = p.getOrNull(1)?.toLongOrNull() ?: 0L
                size = p.getOrNull(2)?.toLongOrNull() ?: 0L
                entryCount = p.getOrNull(3)?.toIntOrNull() ?: 0
            }

        val wrapper = RemoteZipWrapper(
            RangedSource { offset, length, fileSize, onBytes ->
                webDav.readRange(offset, length, fileSize, onBytes)
            },
            book.originName, size, eocd, central, entryCount
        )
        remoteZipWrapper = wrapper
        val zipFileWrapper = ZipFileWrapper(wrapper)
        val lazyLoadedTypes: MutableList<MediaType?> = MediaTypes.mediaTypes.toMutableList()
        val resources = ResourcesLoader.loadResources(zipFileWrapper, "utf-8", lazyLoadedTypes)
        return EpubReader().readEpub(resources)
            ?: throw IllegalStateException("读取Epub文件失败: ${book.bookUrl}")
    }

    private fun getContent(chapter: BookChapter): String? {
        /*获取当前章节文本*/
        val contents = epubBookContents ?: return null
        val nextChapterFirstResourceHref = chapter.getVariable("nextUrl").substringBeforeLast("#")
        val currentChapterFirstResourceHref = chapter.url.substringBeforeLast("#")
        val isLastChapter = nextChapterFirstResourceHref.isBlank()
        val startFragmentId = chapter.startFragmentId
        val endFragmentId = chapter.endFragmentId
        val elements = Elements()
        var findChapterFirstSource = false
        val includeNextChapterResource = !endFragmentId.isNullOrBlank()
        /*一些书籍依靠href索引的resource会包含多个章节，需要依靠fragmentId来截取到当前章节的内容*/
        /*注:这里较大增加了内容加载的时间，所以首次获取内容后可存储到本地cache，减少重复加载*/
        for (res in contents) {
            if (!findChapterFirstSource) {
                if (currentChapterFirstResourceHref != res.getHref()) continue
                findChapterFirstSource = true
                // 第一个xhtml文件
                elements.add(
                    getBody(res, startFragmentId, endFragmentId).first
                )
                // 不是最后章节 且 已经遍历到下一章节的内容时停止
                if (!isLastChapter && res.getHref() == nextChapterFirstResourceHref) break
                continue
            }
            if (nextChapterFirstResourceHref != res.getHref()) {
                // 其余部分
                elements.add(getBody(res, null, null).first)
            } else {
                // 下一章节的第一个xhtml
                if (includeNextChapterResource) {
                    //有Fragment 则添加到上一章节; endFragmentId 在下一资源实际命中才并入,
                    //锚失效时按当前资源边界收束, 防下一章整文件并入当前章末尾造成内容错位重复
                    val (body, endAnchorHit) = getBody(res, null, endFragmentId)
                    if (endAnchorHit) {
                        elements.add(body)
                    }
                }
                break
            }
        }
        //title标签中的内容不需要显示在正文中，去除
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
        if (book.config.delTag and tag == tag) {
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
    private fun getBody(res: Resource, startFragmentId: String?, endFragmentId: String?): Pair<Element, Boolean> {
        // Jsoup可能会修复不规范的xhtml文件 解析处理后再获取
        var bodyElement = Ksoup.parse(String(res.data ?: ByteArray(0), mCharset)).body()
        val endAnchorHit = endFragmentId.isNullOrBlank() ||
            bodyElement.getElementById(endFragmentId) != null
        bodyElement.children().run {
            select("script").remove()
            select("style").remove()
        }
        // 获取body对应的文本
        var bodyString = bodyElement.outerHtml()
        val originBodyString = bodyString
        /**
         * 某些xhtml文件 章节标题和内容不在一个节点或者不是兄弟节点
         * <div>
         *    <a class="mulu1>目录1</a>
         * </div>
         * <p>....</p>
         * <div>
         *    <a class="mulu2>目录2</a>
         * </div>
         * <p>....</p>
         * 先找到FragmentId对应的Element 然后直接截取之间的html
         */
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
        //截取过再重新解析
        if (bodyString != originBodyString) {
            bodyElement = Ksoup.parse(bodyString).body()
        }
        /*选择去除正文中的H标签，部分书籍标题与阅读标题重复待优化*/
        val tag = Book.hTag
        if (book.config.delTag and tag == tag) {
            bodyElement.run {
                select("h1, h2, h3, h4, h5, h6").remove()
                //getElementsMatchingOwnText(chapter.title)?.remove()
            }
        }
        bodyElement.select("image").forEach {
            it.tagName("img", Parser.NamespaceHtml)
            it.attr("src", it.attr("xlink:href"))
        }
        bodyElement.select("img").forEach {
            val src = it.attr("src").trim()
            if (src.isDataUrl()) {
                it.attr("src", src)
            } else {
                val encodedSrc = src.encodeURI()
                val href = res.getHref().encodeURI()
                val resolvedHref =
                    URLDecoder.decode(URI(href).resolve(encodedSrc).toString(), "UTF-8")
                it.attr("src", resolvedHref)
            }
        }
        return bodyElement to endAnchorHit
    }

    private fun getImage(href: String): InputStream? {
        val decodedHref = URLDecoder.decode(href, "UTF-8")

        // 精确匹配原始href
        epubBook?.resources?.getByHref(href)?.inputStream?.let {
            return it
        }

        // 尝试解码后的href
        if (decodedHref != href) {
            epubBook?.resources?.getByHref(decodedHref)?.inputStream?.let {
                return it
            }
        }

        // 兜底：按文件名模糊匹配，处理路径前缀不匹配的情况
        val fileName = decodedHref.substringAfterLast("/")
        if (fileName.isNotEmpty()) {
            epubBook?.resources?.all?.find { resource ->
                val resourceHref = resource.getHref()
                resourceHref.equals(fileName, ignoreCase = true)
                    || resourceHref.endsWith("/$fileName", ignoreCase = true)
            }?.inputStream?.let {
                return it
            }
        }

        return null
    }

    private fun upBookCover(fastCheck: Boolean = false) {
        val ebook = epubBook ?: return
        try {
            if (book.coverUrl.isNullOrEmpty()) {
                book.coverUrl = FileBook.getCoverPath(book.bookUrl)
            }
            // coverUrl 是落库存储引用 (桌面端 oldCovers/ 相对引用), 读写文件前先解析为本地路径
            val coverPath = resolveStoredLocalPath(book.coverUrl!!)
            if (fastCheck && File(coverPath).exists()) {
                return
            }
            /*部分书籍DRM处理后，封面获取异常，待优化*/
            ebook.coverImage?.inputStream?.use { input ->
                // 原 app 端用 BitmapFactory.decodeStream + Bitmap.compress 重新编码封面,
                // 跨平台后改为: 读取字节 → decodeBitmap → compressBitmap 写入文件。
                val bytes = input.readBytes()
                val cover = decodeBitmap(bytes)
                if (cover != null) {
                    compressBitmap(cover, "JPEG", 90, coverPath)
                }
            } ?: AppLog.putDebug("Epub: 封面获取为空. path: ${book.bookUrl}")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLog.put("加载书籍封面失败\n${e.localizedMessage}", e)
        }
    }

    private fun upBookInfo() {
        val ebook = epubBook
            ?: throw IllegalStateException("读取Epub文件失败: ${book.bookUrl}")
        upBookCover()
        // 保存远程EPUB的元数据，供后续动态加载使用（类似CBZ的variable存储）
        remoteZipWrapper?.apply {
            book.putVariable(
                REMOTE_ARCHIVE_META_VARIABLE,
                "epub:$eocdOffset,$centralOffset,$fileSize,$entryCount"
            )
        }
        val metadata = ebook.metadata
        book.name = metadata.firstTitle ?: ""
        if (book.name.isEmpty()) {
            book.name = book.originName.replace(".epub", "")
        }

        if (metadata.authors.isNotEmpty()) {
            val author =
                metadata.authors[0].toString().replace("^, |, $".toRegex(), "")
            book.author = author
        }
        if (metadata.descriptions.isNotEmpty()) {
            val desc = metadata.descriptions[0]
            book.intro = if (desc.isXml()) {
                Ksoup.parse(metadata.descriptions[0] ?: "").text()
            } else {
                desc
            }
        }
    }

    private fun getChapterList(): ArrayList<BookChapter> {
        val chapterList = ArrayList<BookChapter>()
        epubBook?.let { eBook ->
            val refs = eBook.tableOfContents.tocReferences
            if (refs.isNullOrEmpty()) {
                AppLog.putDebug("Epub: NCX file parse error, check the file: ${book.bookUrl}")
                val spineReferences = eBook.spine.spineReferences
                var i = 0
                val size = spineReferences?.size ?: 0
                while (i < size) {
                    val resource = spineReferences?.get(i)?.resource
                    var title = resource?.title
                    if (title.isNullOrEmpty()) {
                        try {
                            val doc =
                                Ksoup.parse(String(resource?.data ?: ByteArray(0), mCharset))
                            val elements = doc.getElementsByTag("title")
                            if (elements.isNotEmpty()) {
                                title = elements[0].text()
                            }
                        } catch (e: IOException) {
                            e.printStackTrace()
                        }
                    }
                    val chapter = BookChapter()
                    chapter.index = i
                    chapter.bookUrl = book.bookUrl
                    chapter.url = resource?.getHref() ?: ""
                    if (i == 0 && title.isNullOrEmpty()) {
                        chapter.title = "封面"
                    } else {
                        chapter.title = title ?: ""
                    }
                    chapterList.lastOrNull()?.putVariable("nextUrl", chapter.url)
                    chapterList.add(chapter)
                    i++
                }
            } else {
                parseFirstPage(chapterList, refs)
                parseMenu(chapterList, refs, 0)
                for (i in chapterList.indices) {
                    chapterList[i].index = i
                }
            }
        }
        return chapterList
    }

    /*获取书籍起始页内容。部分书籍第一章之前存在封面，引言，扉页等内容*/
    /*tile获取不同书籍风格杂乱，格式化处理待优化*/
    private var durIndex = 0
    private fun parseFirstPage(
        chapterList: ArrayList<BookChapter>,
        refs: List<TOCReference>?
    ) {
        val contents = epubBook?.contents
        if (epubBook == null || contents == null || refs == null) return
        val firstRef = refs.firstOrNull { it.resource != null } ?: return
        var i = 0
        durIndex = 0
        while (i < contents.size) {
            val content = contents[i] ?: run { i++; continue }
            if (!content.mediaType.toString().contains("htm")) {
                i++
                continue
            }
            /**
             * 检索到第一章href停止
             * completeHref可能有fragment(#id) 必须去除
             * fix https://github.com/gedoor/legado/issues/1932
             */
            if (firstRef.completeHref?.substringBeforeLast("#") == content.getHref()) break
            val chapter = BookChapter()
            var title = content.title
            if (title.isNullOrEmpty()) {
                val elements = Ksoup.parse(
                    String(
                        epubBook!!.resources.getByHref(content.getHref())?.data ?: ByteArray(0),
                        mCharset
                    )
                ).getElementsByTag("title")
                title =
                    if (elements.isNotEmpty() && elements[0].text().isNotBlank())
                        elements[0].text()
                    else
                        "--卷首--"
            }
            chapter.bookUrl = book.bookUrl
            chapter.title = title
            chapter.url = content.getHref()
            chapter.startFragmentId =
                if (content.getHref().substringAfter("#") == content.getHref()) null
                else content.getHref().substringAfter("#")

            chapterList.lastOrNull()?.endFragmentId = chapter.startFragmentId
            chapterList.lastOrNull()?.putVariable("nextUrl", chapter.url)
            chapterList.add(chapter)
            durIndex++
            i++
        }
    }

    private fun parseMenu(
        chapterList: ArrayList<BookChapter>,
        refs: List<TOCReference>?,
        level: Int
    ) {
        refs?.forEach { ref ->
            if (ref.resource != null) {
                val chapter = BookChapter()
                chapter.bookUrl = book.bookUrl
                chapter.title = ref.title ?: ""
                chapter.url = ref.completeHref ?: ""
                chapter.startFragmentId = ref.fragmentId
                chapterList.lastOrNull()?.endFragmentId = chapter.startFragmentId
                chapterList.lastOrNull()?.putVariable("nextUrl", chapter.url)
                chapterList.add(chapter)
                durIndex++
            }
            if (ref.children.isNotEmpty()) {
                chapterList.lastOrNull()?.isVolume = true
                parseMenu(chapterList, ref.children, level + 1)
            }
        }
    }


    protected fun finalize() {
        localResource?.close()
        remoteZipWrapper?.close()
    }

}
