package io.legado.app.model.audio

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isMediaDirBook
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.Lrc
import io.legado.app.model.LrcParser
import io.legado.app.model.fileBook.FileBookProviders
import io.legado.app.model.fileBook.RemoteDirAccess
import io.legado.app.utils.readAllAndClose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/** 章级手选歌词引用在 [BookChapter.variable] 里的键。 */
const val AUDIO_LRC_REF_VARIABLE = "lrcRef"

/** 目录扫描记下的同级 `.lrc` 真实引用在 [BookChapter.variable] 里的键 (与手选引用分开)。 */
const val AUDIO_LRC_SIDECAR_VARIABLE = "lrcSidecarRef"

/**
 * 本地媒体书的章级歌词来源 (手选引用 > 精确同名文件)。
 *
 * 只按引用读取, 不复制、不落盘: 引用失效 (跨端清理/文件移动) 时返回 null, 由调用方
 * 按"没有歌词"处理。内嵌歌词由标签读取通道另行提供, 不在此处落盘。
 */
object LocalAudioLyrics {

    /**
     * 解析本章歌词: 手选引用 > 目录扫描记下的同级 `.lrc` > 普通本地音频书的既有侧车查找。
     *
     * 读取外部授权目录文件走 [FileBookProviders] 的本地书籍输入流 (iOS/鸿蒙的目录授权
     * 由它内部持有), 不直接按路径读字节。
     */
    suspend fun resolve(book: Book, chapter: BookChapter): Lrc? {
        chapter.variableMap[AUDIO_LRC_REF_VARIABLE]?.let { ref ->
            parseText(readText(ref))?.let { return it }
        }
        if (!book.isLocal) return null
        chapter.variableMap[AUDIO_LRC_SIDECAR_VARIABLE]?.let { ref ->
            parseText(readText(ref))?.let { return it }
        }
        // 目录书章节的歌词只认扫描时记下的同级引用: 单章媒体引用推不出父目录 (SAF document id 不透明)
        if (book.isMediaDirBook) return null
        val sidecar = withContext(IoDispatcher) {
            runCatching { FileBookProviders.get().findSidecarRef(chapter.url, "lrc") }.getOrNull()
        } ?: return null
        return parseText(readText(sidecar))
    }

    /** 按引用读取一份歌词文本; 读不到返回 null。 */
    suspend fun readText(ref: String): String? = withContext(IoDispatcher) {
        try {
            // 引用形态决定打开方式: 远程目录书的侧车走远程文件客户端, 其余走书籍访问器的本地文件入口
            if (RemoteDirAccess.isRemoteRef(ref)) {
                RemoteDirAccess.readBytes(ref).decodeToString()
            } else {
                FileBookProviders.get().openLocalFileRef(ref)?.readAllAndClose()?.decodeToString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }?.takeIf { it.isNotBlank() }

    private fun parseText(text: String?): Lrc? {
        val raw = text?.takeIf { it.isNotBlank() } ?: return null
        return LrcParser.parse(listOf(raw))
    }
}
