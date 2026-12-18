package io.legado.app.help.book

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import kotlin.random.Random
import kotlinx.coroutines.CancellationException

/**
 * 目录事务边界由当前内容所有者给出的活动章。
 *
 * 只有"有活动章"(已发布正文/媒体对应的真实章址与章内位置) 与"没有"(null) 两种:
 * 目录提交时按章址把进度对齐到新目录, 章址不在新目录里就保持不动 —— 目录列表视为
 * 单增或整体替换, 不存在"其他章节照旧、只有当前章被换掉"而需要另行重置的情况。
 * 不带会话票据: 归属由调用方在事务内按章址直接判定。
 */
data class TocActiveProgress(
    val chapterUrl: String,
    val chapterPos: Int,
)

/** 章节缓存文件名形态: `{5 位以上 index}-{16 位 titleMD5}.{后缀}` (见 [BookChapter.getFileName])。 */
private val chapterCacheName = Regex("^(\\d{5,})-([0-9a-fA-F]{16})\\.([A-Za-z0-9]+)$")

/** 章节缓存的媒体本体/歌词后缀集合 (封面、`.nb` 正文、子目录不参与迁移/清理)。 */
private val chapterCacheSuffixes: Set<String> = BookHelpShared.chapterCacheSuffixes

/**
 * 目录替换前的旧→新章节地址映射应用。
 *
 * 1. **进度回填**: 当前章按 [BookChapter.url] 在旧目录里找到同一章在新目录里的位置,
 *    回填 [Book.durChapterIndex]/[Book.durChapterTitle], 避免旧 index 指向重排后的另一集;
 *    目标 url 不在新目录时保持序号不动 (目录视为单增或整体替换, 不猜相似标题)。
 * 2. **章节缓存迁移**: 仅在线音视频书 (`!isLocal && (isAudio || isVideo)`)。缓存文件按旧/新
 *    章节的 `index + titleMD5` 基名一对一改名, 媒体本体后缀白名单 + `.lrc` 歌词同组处理;
 *    先整书把命中缓存改成随机临时名 (任一失败尽力全回滚并跳过孤儿清理), 再逐组补偿到新名;
 *    补偿失败按文件实际位置降级 (媒体在那即可播, 歌词没到即缺), 不宣称绝对原子。
 *    最后清掉目录顶层不再对应任何章节的章节形态媒体/歌词缓存 (不扫封面/子目录/其它后缀)。
 * 3. 本地目录媒体书没有章节媒体/歌词缓存, 不做缓存迁移与清理。
 *
 * 旧目录由提交入口在书址锁内读取，缓存迁移和进度映射复用同一份快照。
 */
object ChapterTocSync {

    /**
     * 目录变更的内存计划: 旧新章节对供缓存迁移, URL→新章供提交边界进度映射。
     * 读取发生在目录事务之前; 进度映射由 [applyTocProgress] 在提交边界执行。
     */
    internal data class TocChangePlan(
        val newByUrl: Map<String, BookChapter>,
        val pairs: List<Pair<BookChapter, BookChapter>>,
        val canMigrateCache: Boolean,
    )

    internal fun prepareTocChange(
        newChapters: List<BookChapter>,
        oldChapters: List<BookChapter>,
    ): TocChangePlan {
        val newByUrl = newChapters.associateBy { it.url }
        if (oldChapters.isEmpty()) {
            return TocChangePlan(newByUrl, emptyList(), false)
        }
        val pairs = oldChapters.mapNotNull { old ->
            newByUrl[old.url]?.let { old to it }
        }
        return TocChangePlan(newByUrl, pairs, true)
    }

    /** 目录事务前按已取得的旧/新目录迁移在线音视频缓存; 迁移失败只记日志。 */
    internal suspend fun migrateTocCache(
        book: Book,
        oldBook: Book,
        plan: TocChangePlan,
        newChapters: List<BookChapter>,
    ) {
        if (book.isLocal || !(book.isAudio || book.isVideo)) return
        if (!plan.canMigrateCache) return
        if (oldBook.bookUrl != book.bookUrl) return
        // 缓存迁移是尽力项: 自身异常不得拦住目录落库 (失败已按阶段语义回滚/降级并记日志)。
        // 调用方负责把本段与紧随其后的目录事务放入同一不可取消提交段。
        runCatching { migrateChapterCache(book, plan.pairs, newChapters) }
            .onFailure {
                if (it is CancellationException) throw it
                AppLog.put("章节缓存迁移异常\n${it.message}", it)
            }
    }

    /**
     * 在当前目录事务内把进度定位到已接纳章的新位置 (按章址对齐, 找不到就不动)。
     *
     * @return true = 已按章址重定位到新目录
     */
    internal fun applyTocProgress(
        book: Book,
        plan: TocChangePlan,
        activeProgress: TocActiveProgress? = null,
        currentDbChapter: BookChapter? = null,
    ): Boolean {
        // 有活动章按它的章址对齐; 没有则按库里最新进度行的章址对齐。
        // 章址不在新目录 (换源换了另一套章节/当前章被删) 一律保持不动, 不猜首章也不按下标平移。
        val activeUrl = activeProgress?.chapterUrl ?: currentDbChapter?.url ?: return false
        if (currentDbChapter != null && currentDbChapter.url != activeUrl) return false
        val newCurrent = plan.newByUrl[activeUrl] ?: return false
        book.durChapterIndex = newCurrent.index
        book.durChapterTitle = chapterDisplayTitle(book, newCurrent)
        activeProgress?.let { book.durChapterPos = it.chapterPos }
        return true
    }

    /** 重置到第一可播放章 (跳过卷头) 并把章内位置归零; 无有效章时不改。 */
    internal fun resetToFirstPlayable(book: Book, newChapters: List<BookChapter>): Boolean {
        val firstPlayable = newChapters.firstOrNull { !it.isVolume } ?: return false
        book.durChapterIndex = firstPlayable.index
        book.durChapterTitle = chapterDisplayTitle(book, firstPlayable)
        book.durChapterPos = 0
        return true
    }

    /** 章名按标题替换规则显示; 替换规则取不到时退回原始标题, 不拦进度回填。 */
    private fun chapterDisplayTitle(book: Book, chapter: BookChapter): String =
        try {
            chapter.getDisplayTitle(
                ContentProcessorProviders.get().getTitleReplaceRules(book),
                book.getUseReplaceRule(),
            )
        } catch (e: Throwable) {
            chapter.title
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
