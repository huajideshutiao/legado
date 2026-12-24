package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.model.audio.AUDIO_LRC_SIDECAR_VARIABLE
import io.legado.app.utils.AlphanumComparator
import io.legado.app.utils.HtmlFormatter
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 目录书/压缩包书封面文件的变量键: 导入/解析时记下选中的约定名封面项, 正文分页不再把它当页。
 * 单纯顺序第一张不当封面 (两边都没有这种兜底), 所以不需要额外判断。
 */
const val MEDIA_DIR_COVER_VARIABLE = "mediaDirCoverRef"

/**
 * 本地媒体/漫画目录书解析 (四端共用)。
 *
 * 目录结构:
 * - 音视频书: 一级子目录=卷 ([BookChapter.isVolume] 分组章, 无正文), 其下媒体文件 (递归)=章节;
 *   根目录散放的媒体文件同样各算一章;
 * - 漫画书: 一级子目录=章节, 其内图片 (递归)=页; 根目录散图合为以目录本身为一章;
 * - 相邻 `.lrc` 按同基名匹配, 命中时把同级真实引用写进章节变量 (目录扫描已持有同级列表,
 *   不按 document id 拆父目录); 未命中的不参与章节遍历;
 * - 章节目录/媒体文件清单每次现场列举, 目录被增删改后由重扫取最新结果。
 *
 * 本地目录访问经 [FileBookAccessor], 远程目录访问经 [RemoteDirAccess]。
 * 扫描继承调用协程, 同步章节、正文与图片流接口各在边界桥接一次。
 */
object MediaDirFileBook : BaseFileBook {
    override fun upBookInfo(book: Book) {
        if (book.name.isBlank()) {
            book.name = if (RemoteDirAccess.isRemoteRef(book.bookUrl)) {
                RemoteDirAccess.displayName(book.bookUrl)
            } else {
                FileBookProviders.get().dirDisplayName(book.bookUrl).orEmpty()
            }
        }
    }

    override fun getChapterList(book: Book): ArrayList<BookChapter> =
        runBlockingInScope(EmptyCoroutineContext) {
            val root = children(book.bookUrl, required = true)!!
            val chapters = if (book.isImage) {
                comicChapters(book, root)
            } else {
                mediaChapters(book, root, audio = book.isAudio)
            }
            // 目录书没有可读文件, 字数位显示条目数: 解析目录时顺手给出, 不额外遍历
            book.wordCount = "${chapters.size}章"
            ArrayList(chapters)
        }

    /** 只找首个匹配媒体即停止, 供目录导入取首文件封面, 不构造章节对象。 */
    suspend fun firstImportMediaRef(book: Book, root: List<DirEntry>? = null): String? {
        val mediaRegex = if (book.isAudio) MediaChapterFormats.audioRegex else MediaChapterFormats.videoRegex
        return firstMediaRef(root ?: children(book.bookUrl, required = true)!!, mediaRegex)
    }

    private suspend fun firstMediaRef(
        entries: List<DirEntry>,
        mediaRegex: Regex,
    ): String? {
        for (entry in sorted(entries)) {
            if (entry.name.startsWith(".")) continue
            if (!entry.isDir && mediaRegex.matches(entry.name)) return entry.ref
            if (entry.isDir) {
                val sub = children(entry.ref, required = false) ?: continue
                firstMediaRef(sub, mediaRegex)?.let { return it }
            }
        }
        return null
    }

    override fun getContent(book: Book, chapter: BookChapter): String? {
        // 音视频章节地址就是媒体文件本身 (播放侧按平台引用直接起播); 卷章无正文
        if (!book.isImage) return if (chapter.isVolume) null else chapter.url
        if (chapter.isVolume) return null
        val excluded = coverRef(book)
        val pages = runBlockingInScope(EmptyCoroutineContext) {
            if (chapter.url == book.bookUrl) {
                sorted(rootImages(children(book.bookUrl, required = false) ?: emptyList(), excluded))
            } else {
                collectImages(chapter.url, excluded)
            }
        }
        if (pages.isEmpty()) return null
        // 原始引用转义一次写入双引号属性，不 URL 转码，读侧一次反解还原。
        return pages.joinToString("") { "<img src=\"${HtmlFormatter.escapeAttr(it.ref)}\"/>" }
    }

    override fun getImage(book: Book, href: String) =
        if (RemoteDirAccess.isRemoteRef(href)) RemoteDirAccess.openFile(href)
        else FileBookProviders.get().openLocalFileRef(href)

    private suspend fun comicChapters(book: Book, root: List<DirEntry>): List<BookChapter> {
        val chapters = ArrayList<BookChapter>()
        val excluded = coverRef(book)
        // 根目录散图 = 整目录一章 (目录本身作章节地址, 正文只列根目录图片; 封面文件不入页)
        if (root.any {
                !it.isDir && !it.name.startsWith(".") &&
                    AppPattern.imgFileRegex.matches(it.name) && it.ref != excluded
            }) {
            chapters.add(BookChapter(url = book.bookUrl, title = book.name, bookUrl = book.bookUrl))
        }
        for (entry in sorted(root)) {
            if (entry.name.startsWith(".")) continue
            if (!entry.isDir) continue
            if (collectImages(entry.ref, excluded).isEmpty()) continue
            chapters.add(
                BookChapter(url = entry.ref, title = entry.name, bookUrl = book.bookUrl)
            )
        }
        return chapters
    }

    private suspend fun mediaChapters(
        book: Book,
        root: List<DirEntry>,
        audio: Boolean,
    ): List<BookChapter> {
        val mediaRegex = if (audio) MediaChapterFormats.audioRegex else MediaChapterFormats.videoRegex
        val chapters = ArrayList<BookChapter>()
        for (entry in sorted(root)) {
            if (entry.name.startsWith(".")) continue
            if (entry.isDir) {
                val files = ArrayList<Triple<String, DirEntry, String?>>()
                collectMedia(entry.ref, mediaRegex, "", files)
                if (files.isEmpty()) continue
                // 卷章只有分组语义: 正文不会被读, 地址用卷目录引用保持旧→新映射可配对
                chapters.add(
                    BookChapter(
                        url = entry.ref,
                        title = entry.name,
                        isVolume = true,
                        bookUrl = book.bookUrl,
                    )
                )
                for ((relativePath, file, lrcRef) in files) {
                    chapters.add(
                        BookChapter(
                            url = file.ref,
                            title = relativePath.substringBeforeLast('.'),
                            bookUrl = book.bookUrl,
                        ).apply {
                            if (audio) lrcRef?.let { putVariable(AUDIO_LRC_SIDECAR_VARIABLE, it) }
                        }
                    )
                }
            } else if (mediaRegex.matches(entry.name)) {
                chapters.add(
                    BookChapter(
                        url = entry.ref,
                        title = entry.name.substringBeforeLast('.'),
                        bookUrl = book.bookUrl,
                    ).apply {
                        if (audio) sidecarRef(root, entry.name)?.let {
                            putVariable(AUDIO_LRC_SIDECAR_VARIABLE, it)
                        }
                    }
                )
            }
        }
        return chapters
    }

    /** 递归收集卷内媒体文件 (相对卷目录的路径 → 目录项 → 同级同基名 `.lrc` 引用), 保持名称序遍历顺序。 */
    private suspend fun collectMedia(
        dirRef: String,
        mediaRegex: Regex,
        prefix: String,
        out: MutableList<Triple<String, DirEntry, String?>>,
    ) {
        val entries = sorted(children(dirRef, required = false) ?: return)
        for (entry in entries) {
            if (entry.name.startsWith(".")) continue
            val relativePath = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
            if (entry.isDir) {
                collectMedia(entry.ref, mediaRegex, relativePath, out)
            } else if (mediaRegex.matches(entry.name)) {
                out.add(Triple(relativePath, entry, sidecarRef(entries, entry.name)))
            }
        }
    }

    /** 同级列表里与媒体同基名的 `.lrc` 引用; 目录扫描已持有同级项, 不按 document id 拆父目录。 */
    private fun sidecarRef(siblings: List<DirEntry>, mediaName: String): String? {
        val expected = "${mediaName.substringBeforeLast('.')}.lrc"
        return siblings.firstOrNull { !it.isDir && it.name.equals(expected, ignoreCase = true) }?.ref
    }

    /** 递归收集章节目录内的图片页 (只列图片, 不分章节; 封面文件本身不当页)。 */
    private suspend fun collectImages(dirRef: String, excludeRef: String?): List<DirEntry> {
        val pages = ArrayList<DirEntry>()
        for (entry in sorted(children(dirRef, required = false) ?: return pages)) {
            if (entry.name.startsWith(".")) continue
            if (entry.isDir) {
                pages.addAll(collectImages(entry.ref, excludeRef))
            } else if (AppPattern.imgFileRegex.matches(entry.name) && entry.ref != excludeRef) {
                pages.add(entry)
            }
        }
        return pages
    }

    private fun rootImages(children: List<DirEntry>, excludeRef: String?): List<DirEntry> =
        children.filter {
            !it.isDir && !it.name.startsWith(".") &&
                AppPattern.imgFileRegex.matches(it.name) && it.ref != excludeRef
        }

    /** 导入时记下的封面项引用; 老书没有记录时为空, 行为与之前一致。 */
    private fun coverRef(book: Book): String? =
        book.getVariable(MEDIA_DIR_COVER_VARIABLE).takeIf { it.isNotBlank() }

    private fun sorted(entries: List<DirEntry>): List<DirEntry> =
        entries.sortedWith(compareBy(AlphanumComparator) { it.name })

    /**
     * 列目录一级子项。
     *
     * @param required true = 根目录, 不可读时抛出 (目录书没有可用目录); false = 卷/章子目录,
     *   不可读时记日志跳过, 不因单个子目录让整本目录不可用
     */
    private suspend fun children(dirRef: String, required: Boolean): List<DirEntry>? {
        val result = try {
            if (RemoteDirAccess.isRemoteRef(dirRef)) RemoteDirAccess.listChildren(dirRef)
            else FileBookProviders.get().listDirChildren(dirRef)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (required) throw e
            AppLog.put("目录读取失败, 已跳过: $dirRef\n${e.message}", e)
            return null
        }
        if (result == null) {
            if (required) throw NoStackTraceException("无法读取目录: $dirRef")
            AppLog.put("目录读取失败, 已跳过: $dirRef")
        }
        return result
    }
}
