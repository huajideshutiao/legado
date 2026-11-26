package io.legado.app.help.book

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import kotlin.random.Random
import kotlinx.coroutines.CancellationException

/**
 * 目录提交边界由当前内容所有者给出的活动进度。
 *
 * 互斥三态, 不把 URL/位置与"无目标"混在可空字段里:
 * - [Active] 已发布正文/媒体对应的真实章节地址与同目标章内位置;
 * - [Reset] 旧会话已发现该章从新目录删除, 但尚未有本次目录事务提交过重置;
 * - [Preserve] 目标章尚未发布/索引不一致, 或本次已无有效所有者, 目录不得改进度。
 *
 * [Active]/[Reset] 携带创建它的内容会话短票据 (不把章节对象长持有); 调用方可在事务提交后
 * 复核仍是同一会话/地址, 避免旧请求/旧会话把进度发布到已经换代的新内容。
 */
sealed interface TocActiveProgress {
    data class Active(
        val chapterUrl: String,
        val chapterPos: Int,
        val ownerEpoch: Long,
    ) : TocActiveProgress

    /** @param chapterUrl 被删除的旧章地址; 仅当前目录仍含该 URL 时执行一次首章重置 */
    data class Reset(val chapterUrl: String, val ownerEpoch: Long) : TocActiveProgress

    data object Preserve : TocActiveProgress
}

/**
 * 事务提交后复核: 仍是同一内容会话所有者与同一真实章 URL, 才允许发布已提交的
 * index/title; 位置不作为目录事务的发布门禁 (正常翻页只让共享 Book 的新位置胜出)。
 */
internal fun TocActiveProgress.sameCommitState(other: TocActiveProgress?): Boolean = when (this) {
    is TocActiveProgress.Active -> other is TocActiveProgress.Active &&
        ownerEpoch == other.ownerEpoch && chapterUrl == other.chapterUrl

    is TocActiveProgress.Reset -> other is TocActiveProgress.Reset &&
        ownerEpoch == other.ownerEpoch && chapterUrl == other.chapterUrl

    TocActiveProgress.Preserve -> false
}

/** 章节缓存文件名形态: `{5 位以上 index}-{16 位 titleMD5}.{后缀}` (见 [BookChapter.getFileName])。 */
private val chapterCacheName = Regex("^(\\d{5,})-([0-9a-fA-F]{16})\\.([A-Za-z0-9]+)$")

/** 章节缓存的媒体本体/歌词后缀集合 (封面、`.nb` 正文、子目录不参与迁移/清理)。 */
private val chapterCacheSuffixes: Set<String> = BookHelpShared.chapterCacheSuffixes

/**
 * 目录替换前的旧→新章节地址映射应用。
 *
 * 1. **进度回填**: 当前章按 [BookChapter.url] 在旧目录里找到同一章在新目录里的位置,
 *    回填 [Book.durChapterIndex]/[Book.durChapterTitle], 避免旧 index 指向重排后的另一集;
 *    目标 url 不在新目录时重置到第一可播放章 (跳过卷头) 并把章内位置归零, 不猜相似标题。
 * 2. **章节缓存迁移**: 仅在线音视频书 (`!isLocal && (isAudio || isVideo)`)。缓存文件按旧/新
 *    章节的 `index + titleMD5` 基名一对一改名, 媒体本体后缀白名单 + `.lrc` 歌词同组处理;
 *    先整书把命中缓存改成随机临时名 (任一失败尽力全回滚并跳过孤儿清理), 再逐组补偿到新名;
 *    补偿失败按文件实际位置降级 (媒体在那即可播, 歌词没到即缺), 不宣称绝对原子。
 *    最后清掉目录顶层不再对应任何章节的章节形态媒体/歌词缓存 (不扫封面/子目录/其它后缀)。
 * 3. 本地目录媒体书没有章节媒体/歌词缓存, 不做缓存迁移与清理。
 *
 * 旧目录由 [prepareTocChange] 在缓存迁移/目录事务前读取; [applyTocProgress] 只使用已取得的 plan,
 * 读取失败时只跳过回填, 不影响目录落库。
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

    /**
     * 读取旧目录并建立旧新章节对; 必须在缓存目录/文件迁移之前调用。
     *
     * @return 旧目录取不到时 canMigrateCache=false, 但仍保留新列表的 URL→新章映射。
     */
    internal suspend fun prepareTocChange(
        oldBook: Book,
        newChapters: List<BookChapter>,
    ): TocChangePlan {
        if (newChapters.isEmpty()) {
            return TocChangePlan(emptyMap(), emptyList(), false)
        }
        // 新列表本身已知: 即便旧表读不到/为空, 仍保留真实 URL→新章映射供进度重定位;
        // 旧表只决定缓存迁移, 不决定新目录里有没有该章。
        val newByUrl = newChapters.associateBy { it.url }
        val oldChapters = try {
            AppDbProviders.get().bookChapterDao.getChapterList(oldBook.bookUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("读取旧目录失败, 跳过进度回填\n${e.message}", e)
            return TocChangePlan(newByUrl, emptyList(), false)
        }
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
            .onFailure { AppLog.put("章节缓存迁移异常\n${it.message}", it) }
    }

    /**
     * 在当前目录事务内把进度定位到已接纳章的新位置。
     *
     * 首次缺章才可由 [TocActiveProgress.Reset]/[TocActiveProgress.Active] 重置首章:
     * 以 writer 内当前数据库进度 index 对应的真实章节 URL 为界; 最新 DB 进度已属其他章则保留,
     * 同 URL 并发重排仍按 URL 映射到新目录。目录事务提交后当前表已是新目录/进度已推进,
     * 旧会话后续扫描不会再次重置。
     *
     * @return true = 当前章已按 URL 重定位/重置到第一可播放章
     */
    internal fun applyTocProgress(
        book: Book,
        plan: TocChangePlan,
        newChapters: List<BookChapter>,
        activeProgress: TocActiveProgress? = null,
        currentDbChapter: BookChapter? = null,
    ): Boolean {
        when (activeProgress) {
            TocActiveProgress.Preserve -> return false
            is TocActiveProgress.Reset -> {
                val oldUrl = activeProgress.chapterUrl
                // 只认 writer 内当前进度 index 指向的真实章节行, 不用并发前的旧表序号。
                val currentOld = currentDbChapter ?: return false
                if (currentOld.url != oldUrl) return false
                val newCurrent = plan.newByUrl[oldUrl]
                if (newCurrent != null) {
                    book.durChapterIndex = newCurrent.index
                    book.durChapterTitle = chapterDisplayTitle(book, newCurrent)
                    return true
                }
                return resetToFirstPlayable(book, newChapters)
            }
            is TocActiveProgress.Active -> {
                val activeChapterUrl = activeProgress.chapterUrl
                val current = currentDbChapter ?: return false
                // 最新持久进度已指向别的章: 旧 active owner 不得按自己的 URL 改写。
                if (current.url != activeChapterUrl) return false
                val newCurrent = plan.newByUrl[activeChapterUrl]
                if (newCurrent != null) {
                    // 命中时按 url 精确定位: 只换序号与章名, 章内位置保留
                    book.durChapterIndex = newCurrent.index
                    book.durChapterTitle = chapterDisplayTitle(book, newCurrent)
                    book.durChapterPos = activeProgress.chapterPos
                    return false
                }
                return resetToFirstPlayable(book, newChapters)
            }
            null -> {
                // 没有活动内容所有者时不能证明 Reset 归属: 只按当前 DB 进度行 URL 做已有回填,
                // 当前章被删也保持 DB 最新进度, 不退回数字序号猜首章。
                val current = currentDbChapter ?: return false
                val newCurrent = plan.newByUrl[current.url] ?: return false
                book.durChapterIndex = newCurrent.index
                book.durChapterTitle = chapterDisplayTitle(book, newCurrent)
                return false
            }
        }
    }

    /** 重置到第一可播放章 (跳过卷头) 并把章内位置归零; 无有效章时不改。 */
    private fun resetToFirstPlayable(book: Book, newChapters: List<BookChapter>): Boolean {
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
