package io.legado.app.help.source

import io.legado.app.constant.SourceType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.AppCacheManager
import io.legado.app.help.book.isLocal
import io.legado.app.help.config.SourceConfig
import io.legado.app.model.session.BookSessionStore
import io.legado.app.ui.root.BookContentKey

/**
 * 书源/音频源 CRUD 与排序维护 (shared commonMain 下沉版)。
 *
 * 查询按源址直查 DAO；删源副作用直接调用 commonMain 的 [SourceConfig] 与 [AppCacheManager]，
 * 持久化源变量仍在事务内删除。全部方法为 suspend (DAO 经 [AppDbProviders] 访问)。
 */
object SourceHelp {

    /** 已接纳的快照包括“书源已删除”的 null，只有没有会话时才另查。 */
    suspend fun sourceFor(book: Book): BookSource? {
        if (book.isLocal) return null
        val key = BookContentKey(book.bookUrl, book.origin)
        val state = BookSessionStore.find(key)?.current
        if (state != null && state.key == key && state.ready) return state.source?.copy()
        return AppDbProviders.get().bookSourceDao.getBookSource(book.origin)
    }

    suspend fun getSource(key: String?): BaseSource? {
        key ?: return null
        return AppDbProviders.get().bookSourceDao.getBookSource(key)
    }

    suspend fun getSource(key: String?, type: Int): BaseSource? {
        key ?: return null
        return when (type) {
            SourceType.book, SourceType.rss -> getSource(key)
            SourceType.tts -> AppDbProviders.get().httpTTSDao.get(
                key.substringAfter("httpTts:").toLongOrNull() ?: -1
            )
            else -> null
        }
    }

    suspend fun deleteSource(key: String, type: Int) {
        when (type) {
            SourceType.book, SourceType.rss -> deleteBookSource(key)
            SourceType.tts -> {
                AppDbProviders.get().httpTTSDao.get(
                    key.substringAfter("httpTts:").toLongOrNull() ?: -1
                )?.let {
                    AppDbProviders.get().httpTTSDao.delete(it)
                }
            }
        }
    }

    suspend fun deleteBookSourceParts(sources: List<BookSourcePart>) {
        if (sources.isEmpty()) return
        val keys = sources.map { it.bookSourceUrl }
        deleteBookSourcesByKeys(sources = sources, keys = keys)
    }

    suspend fun deleteBookSources(sources: List<BookSource>) {
        if (sources.isEmpty()) return
        val keys = sources.map { it.bookSourceUrl }
        deleteBookSourcesByKeys(keys = keys)
    }

    private suspend fun deleteBookSourcesByKeys(
        sources: List<BookSourcePart>? = null,
        keys: List<String>
    ) {
        AppDbProviders.get().runInTransactionSuspending {
            if (sources != null) {
                AppDbProviders.get().bookSourceDao.delete(sources)
            } else {
                // chunked 返回 List, forEach 是 inline 允许 suspend 调用 (chunked 的 transform lambda 非 suspend)
                keys.chunked(999).forEach { AppDbProviders.get().bookSourceDao.deleteIn(it) }
            }
            // deleteSourceVariables 含 LIKE 'v_KEY_%'，无法折叠成 IN 批量；逐键执行，但仍包在外层事务里
            keys.forEach { AppDbProviders.get().cacheDao.deleteSourceVariables(it) }
        }
        SourceConfig.removeSources(keys)
        AppCacheManager.clearSourceVariables()
    }

    /**
     * 书源行删除/替换在事务提交成功后的既有清理 (源配置 + 源变量内存缓存)。
     *
     * 只在事务已提交后调用: 回滚或失败时执行会把仍存活的书源行的配置与缓存清掉。
     */
    private fun onBookSourceRowCommitted(key: String) {
        SourceConfig.removeSource(key)
        AppCacheManager.clearSourceVariables()
    }

    suspend fun deleteBookSource(key: String) {
        // 行与该源变量表在同一事务内删除, 提交成功后再做配置/缓存清理
        AppDbProviders.get().runInTransactionSuspending {
            AppDbProviders.get().bookSourceDao.delete(key)
            AppDbProviders.get().cacheDao.deleteSourceVariables(key)
        }
        onBookSourceRowCommitted(key)
    }

    /**
     * 书源编辑保存的行替换: 同一事务内删旧行 (改 URL 时连同旧 URL 的源变量) 并写入新行 (同址即 REPLACE 覆盖)。
     *
     * 原保存路径先 [deleteBookSource] 再 insert: 插入失败会永久丢掉旧行与配置; 现在行改动原子完成,
     * 附属清理只在提交成功后执行。
     */
    suspend fun saveBookSource(oldSource: BookSource?, source: BookSource) {
        val db = AppDbProviders.get()
        val replacedUrl = oldSource?.bookSourceUrl?.takeIf { it != source.bookSourceUrl }
        db.runInTransactionSuspending {
            if (replacedUrl != null) {
                db.bookSourceDao.delete(replacedUrl)
                db.cacheDao.deleteSourceVariables(replacedUrl)
            }
            db.bookSourceDao.insert(source)
        }
        if (replacedUrl != null) {
            // 旧 URL 已不存在: 走整源删除的既有清理
            onBookSourceRowCommitted(replacedUrl)
        }
    }

    suspend fun enableSource(key: String, type: Int, enable: Boolean) {
        when (type) {
            SourceType.book, SourceType.rss -> AppDbProviders.get().bookSourceDao.enable(key, enable)
            SourceType.tts -> Unit
        }
    }

    /**
     * 调整排序序号
     */
    suspend fun adjustSortNumber() {
        val dao = AppDbProviders.get().bookSourceDao
        val max = dao.maxOrder()
        val min = dao.minOrder()
        val rangeOverflow = max > 99999 || min < -99999
        val hasDup = dao.hasDuplicateOrder()
        if (!rangeOverflow && !hasDup) return

        // 快路径：仅绝对值越界，但 max-min 还能塞进 [-99999, 99999]。
        // 一条 UPDATE 整体平移就能修好，免去加载并回写每个 BookSourcePart。
        if (!hasDup && (max - min) <= 199998) {
            dao.shiftCustomOrder(-((max + min) / 2))
            return
        }

        // 兜底：全量重排为 0..N-1
        val sources = dao.allPart()
        sources.forEachIndexed { index, bookSource ->
            bookSource.customOrder = index
        }
        dao.upOrder(sources)
    }

}
