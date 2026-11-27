package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.model.audio.AUDIO_LRC_SIDECAR_VARIABLE
import io.legado.app.utils.AlphanumComparator
import kotlinx.coroutines.CancellationException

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
 * 目录访问只经 [FileBookAccessor] 的目录引用入口 ([FileBookAccessor.listDirChildren] /
 * [FileBookAccessor.openLocalFileRef]), 普通书文件定位不受影响。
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

    override fun getChapterList(book: Book): ArrayList<BookChapter> = getChapterList(book, null)

    /**
     * 导入专用入口: 本次章节枚举挂调用方请求 Job, 取消时中止正在进行的远程列举。
     *
     * 阅读路径仍走 [getChapterList] (无请求 Job), 语义不变。
     */
    fun getChapterList(book: Book, parent: Job?): ArrayList<BookChapter> {
        val root = children(book.bookUrl, required = true, parent = parent)!!
        val chapters = if (book.isImage) {
            comicChapters(book, root, parent)
        } else {
            mediaChapters(book, root, audio = book.isAudio, parent)
        }
        // 目录书没有可读文件, 字数位显示条目数: 解析目录时顺手给出, 不额外遍历
        book.wordCount = "${chapters.size}章"
        return ArrayList(chapters)
    }

    override fun getContent(book: Book, chapter: BookChapter): String? {
        // 音视频章节地址就是媒体文件本身 (播放侧按平台引用直接起播); 卷章无正文
        if (!book.isImage) return if (chapter.isVolume) null else chapter.url
        if (chapter.isVolume) return null
        val pages = if (chapter.url == book.bookUrl) {
            sorted(rootImages(children(book.bookUrl, required = false) ?: emptyList()))
        } else {
            collectImages(chapter.url)
        }
        if (pages.isEmpty()) return null
        return pages.joinToString("") { "<img src=\"${it.ref}\"/>" }
    }

    override fun getImage(book: Book, href: String) =
        FileBookProviders.get().openLocalFileRef(href)

    private fun comicChapters(book: Book, root: List<DirEntry>): List<BookChapter> {
        val chapters = ArrayList<BookChapter>()
        // 根目录散图 = 整目录一章 (目录本身作章节地址, 正文只列根目录图片)
        if (root.any { !it.isDir && !it.name.startsWith(".") && AppPattern.imgFileRegex.matches(it.name) }) {
            chapters.add(BookChapter(url = book.bookUrl, title = book.name, bookUrl = book.bookUrl))
        }
        for (entry in sorted(root)) {
            if (entry.name.startsWith(".")) continue
            if (!entry.isDir) continue
            if (collectImages(entry.ref).isEmpty()) continue
            chapters.add(
                BookChapter(url = entry.ref, title = entry.name, bookUrl = book.bookUrl)
            )
        }
        return chapters
    }

    private fun mediaChapters(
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
    private fun collectMedia(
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

    /** 递归收集章节目录内的图片页 (只列图片, 不分章节)。 */
    private fun collectImages(dirRef: String): List<DirEntry> {
        val pages = ArrayList<DirEntry>()
        for (entry in sorted(children(dirRef, required = false) ?: return pages)) {
            if (entry.name.startsWith(".")) continue
            if (entry.isDir) {
                pages.addAll(collectImages(entry.ref))
            } else if (AppPattern.imgFileRegex.matches(entry.name)) {
                pages.add(entry)
            }
        }
        return pages
    }

    private fun rootImages(children: List<DirEntry>): List<DirEntry> =
        children.filter {
            !it.isDir && !it.name.startsWith(".") && AppPattern.imgFileRegex.matches(it.name)
        }

    private fun sorted(entries: List<DirEntry>): List<DirEntry> =
        entries.sortedWith(compareBy(AlphanumComparator) { it.name })

    /**
     * 列目录一级子项。
     *
     * @param required true = 根目录, 不可读时抛出 (目录书没有可用目录); false = 卷/章子目录,
     *   不可读时记日志跳过, 不因单个子目录让整本目录不可用
     */
    private fun children(dirRef: String, required: Boolean): List<DirEntry>? {
        val result = try {
            FileBookProviders.get().listDirChildren(dirRef)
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
