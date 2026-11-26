package io.legado.app.model.audio

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.isLocal
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.Lrc
import io.legado.app.model.LrcParser
import io.legado.app.model.fileBook.FileBookProviders
import io.legado.app.utils.readAllAndClose
import kotlinx.coroutines.withContext

/** 章级手选歌词引用在 [BookChapter.variable] 里的键。 */
const val AUDIO_LRC_REF_VARIABLE = "lrcRef"

/**
 * 本地媒体书的章级歌词来源 (手选引用 > 精确同名文件)。
 *
 * 只按引用读取, 不复制、不落盘: 引用失效 (跨端清理/文件移动) 时返回 null, 由调用方
 * 按"没有歌词"处理。内嵌歌词由标签读取通道另行提供, 不在此处落盘。
 */
object LocalAudioLyrics {

    /**
     * 解析本章歌词; 无手选引用且找不到同名 `.lrc` 时返回 null。
     *
     * 读取外部授权目录文件走 [FileBookProviders] 的本地书籍输入流 (iOS/鸿蒙的目录授权
     * 由它内部持有), 不直接按路径读字节。
     */
    suspend fun resolve(book: Book, chapter: BookChapter): Lrc? {
        chapter.variableMap[AUDIO_LRC_REF_VARIABLE]?.let { ref ->
            parseText(readText(ref))?.let { return it }
        }
        if (!book.isLocal) return null
        val sidecar = withContext(IoDispatcher) {
            runCatching { FileBookProviders.get().findSidecarRef(chapter.url, "lrc") }.getOrNull()
        } ?: return null
        return parseText(readText(sidecar))
    }

    /** 按引用读取一份歌词文本; 读不到返回 null。 */
    suspend fun readText(ref: String): String? = withContext(IoDispatcher) {
        runCatching {
            // 本地文件引用 (content:// / file:// / 裸路径) 的授权与打开统一走书籍访问器的本地文件入口
            FileBookProviders.get().openLocalFileRef(ref)?.readAllAndClose()?.decodeToString()
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun parseText(text: String?): Lrc? {
        val raw = text?.takeIf { it.isNotBlank() } ?: return null
        return LrcParser.parse(listOf(raw))
    }
}
