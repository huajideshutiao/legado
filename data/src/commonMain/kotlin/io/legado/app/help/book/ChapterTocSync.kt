package io.legado.app.help.book

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.fileBook.MediaChapterFormats
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 章节缓存文件名形态: `{5 位以上 index}-{16 位 titleMD5}.{后缀}` (见 [BookChapter.getFileName])。 */
private val chapterCacheName = Regex("^(\\d{5,})-([0-9a-fA-F]{16})\\.([A-Za-z0-9]+)$")

/** 章节缓存的媒体/歌词后缀白名单 (封面、`.nb` 正文、子目录一律不参与迁移/清理)。 */
private val chapterCacheSuffixes: Set<String> = MediaChapterFormats.cacheSuffixes

/**
 * 目录替换前的旧→新章节地址映射应用。
 *
 * 1. **进度回填**: 当前章按 [BookChapter.url] 在旧目录里找到同一章在新目录里的位置,
 *    回填 [Book.durChapterIndex]/[Book.durChapterTitle], 避免旧 index 指向重排后的另一集;
 *    目标 url 不在新目录时保持原值 (没有定义过的重定位规则不猜、不清零、不找相似标题)。
 * 2. **章节缓存迁移**: 仅在线音视频书 (`!isLocal && (isAudio || isVideo)`)。缓存文件按旧/新
 *    章节的 `index + titleMD5` 基名一对一改名, 媒体后缀白名单 + 可选 `.lrc` 同组处理;
 *    先整书把命中缓存改成随机临时名 (任一失败尽力全回滚并跳过孤儿清理), 再逐组补偿到新名;
 *    补偿失败按文件实际位置降级 (媒体在那即可播, 歌词没到即缺), 不宣称绝对原子。
 *    最后清掉目录顶层不再对应任何章节的章节形态媒体/歌词缓存 (不扫封面/子目录/其它后缀)。
 * 3. 本地目录媒体书没有章节媒体/歌词缓存, 不做缓存迁移与清理。
 *
 * 旧目录取库里的当前章节表 (调用点都在覆盖目录之前); 取不到时只跳过本步, 不影响目录落库。
 */
object ChapterTocSync {

    suspend fun applyTocChange(
        book: Book,
        oldBook: Book,
        newChapters: List<BookChapter>,
    ) {
        if (newChapters.isEmpty()) return
        val oldChapters = try {
            withContext(IoDispatcher) {
                AppDbProviders.get().bookChapterDao.getChapterList(oldBook.bookUrl)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("读取旧目录失败, 跳过进度回填\n${e.message}", e)
            return
        }
        if (oldChapters.isEmpty()) return
        val newByUrl = newChapters.associateBy { it.url }
        val pairs = oldChapters.mapNotNull { old ->
            newByUrl[old.url]?.let { old to it }
        }
        applyProgress(book, oldBook, oldChapters, newByUrl)
        if (book.isLocal || !(book.isAudio || book.isVideo)) return
        if (oldBook.bookUrl != book.bookUrl) return
        withContext(NonCancellable + IoDispatcher) {
            // 缓存迁移是尽力项: 自身异常不得拦住目录落库 (失败已按阶段语义回滚/降级并记日志)
            runCatching { migrateChapterCache(book, pairs, newChapters) }
                .onFailure { AppLog.put("章节缓存迁移异常\n${it.message}", it) }
        }
    }

    /** 当前章按 url 映射到新目录位置; 找不到对应章时保持原进度。 */
    private fun applyProgress(
        book: Book,
        oldBook: Book,
        oldChapters: List<BookChapter>,
        newByUrl: Map<String, BookChapter>,
    ) {
        val oldCurrent = oldChapters.firstOrNull { it.index == oldBook.durChapterIndex } ?: return
        val newCurrent = newByUrl[oldCurrent.url] ?: return
        val title = try {
            newCurrent.getDisplayTitle(
                ContentProcessorProviders.get().getTitleReplaceRules(book),
                book.getUseReplaceRule(),
            )
        } catch (e: Throwable) {
            // 标题净化失败不拦进度回填: 序号仍是同一章, 章名退回原始标题
            newCurrent.title
        }
        book.durChapterIndex = newCurrent.index
        book.durChapterTitle = title
    }

    private fun migrateChapterCache(
        book: Book,
        pairs: List<Pair<BookChapter, BookChapter>>,
        newChapters: List<BookChapter>,
    ) {
        val storage = BookStorageProviders.get()
        // 已落在“新名”的文件视为上次迁移已完成: 目录落库失败后重试时不得再腾空,
        // 否则阶段二按旧名找不到它们, 会把这些缓存当孤儿删掉。旧名+新名同名(换位)时仍参与腾空。
        val oldNames = HashSet<String>()
        val newNames = HashSet<String>()
        for ((old, _) in pairs) {
            for (suffix in chapterCacheSuffixes) {
                oldNames.add(old.getFileName(suffix))
            }
        }
        for (chapter in newChapters) {
            for (suffix in chapterCacheSuffixes) {
                newNames.add(chapter.getFileName(suffix))
            }
        }
        val existing = storage.getChapterFiles(book).filter {
            it.isChapterCacheFile() && (it !in newNames || it in oldNames)
        }
        if (existing.isEmpty()) return

        // 旧基名 → 新基名; 基名含 index, 任何实际变化都要求腾空-补偿两阶段
        var change = false
        for ((old, new) in pairs) {
            for (suffix in chapterCacheSuffixes) {
                if (old.getFileName(suffix) != new.getFileName(suffix)) change = true
            }
        }
        if (!change) {
            // 目录未改章节名: 只清历史残留 (旧名字节形态缓存)
            cleanOrphans(storage, book, newChapters)
            return
        }
        // 阶段一: 整书腾空。所有章节形态缓存先改成随机临时名, 让全部目标名空出来
        val usedNames = HashSet(existing)
        val moved = LinkedHashMap<String, String>(existing.size)
        for (name in existing) {
            val temp = nextTempName(name, usedNames)
            if (!storage.renameCacheFile(book, name, temp)) {
                rollback(storage, book, moved)
                AppLog.put("章节缓存迁移失败, 已回滚本次已移动文件: $name")
                return
            }
            moved[name] = temp
            usedNames.add(temp)
        }

        // 阶段二: 逐组补偿到新名; 单组失败按实际位置降级, 不整体回滚
        val placed = HashSet<String>()
        for ((old, new) in pairs) {
            for (suffix in chapterCacheSuffixes) {
                val temp = moved[old.getFileName(suffix)] ?: continue
                val newName = new.getFileName(suffix)
                if (storage.renameCacheFile(book, temp, newName)) {
                    placed.add(temp)
                } else {
                    AppLog.put("章节缓存补偿失败: $temp → $newName")
                }
            }
        }
        // 未找到新名字的临时件 (章节已从目录移除) 与补偿失败的临时件在此收尾, 不留随机名残留
        for ((_, temp) in moved) {
            if (temp !in placed) storage.deleteCacheFile(book, temp)
        }
        cleanOrphans(storage, book, newChapters)
    }

    /** 阶段一回滚: 反序改回原名; 改不回去的临时件按末尾临时件删除 (不留随机名残留)。 */
    private fun rollback(
        storage: BookStorage,
        book: Book,
        moved: Map<String, String>,
    ) {
        var leftover = false
        for ((old, temp) in moved.entries.reversed()) {
            if (!storage.renameCacheFile(book, temp, old)) leftover = true
        }
        if (leftover) {
            for ((_, temp) in moved) storage.deleteCacheFile(book, temp)
        }
    }

    /**
     * 孤儿清理: 只删缓存目录顶层的章节形态媒体/歌词文件 —— 基名不属于当前任何章节;
     * 封面 (md5.jpg)、`.nb` 正文、图片缓存子目录、其它后缀一概不碰。
     */
    private fun cleanOrphans(
        storage: BookStorage,
        book: Book,
        newChapters: List<BookChapter>,
    ) {
        val expected = HashSet<String>()
        for (chapter in newChapters) {
            for (suffix in chapterCacheSuffixes) {
                expected.add(chapter.getFileName(suffix))
            }
        }
        for (name in storage.getChapterFiles(book)) {
            if (name !in expected && name.isChapterCacheFile()) {
                storage.deleteCacheFile(book, name)
            }
        }
    }

    /** 文件是否命中章节缓存名字形态 + 媒体/歌词后缀白名单。 */
    private fun String.isChapterCacheFile(): Boolean {
        val match = chapterCacheName.matchEntire(this) ?: return false
        return match.groupValues[3].lowercase() in chapterCacheSuffixes
    }

    /** 随机临时名 (无固定前缀, 保留原后缀便于同组识别), 与现有文件名和本次已分配的临时名不重名。 */
    private fun nextTempName(fileName: String, usedNames: Set<String>): String {
        val suffix = fileName.substringAfterLast('.', "")
        while (true) {
            val random = Random.nextLong().toULong().toString(16) +
                Random.nextLong().toULong().toString(16)
            val candidate = if (suffix.isEmpty()) random else "$random.$suffix"
            if (candidate !in usedNames) return candidate
        }
    }
}
