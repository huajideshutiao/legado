package io.legado.app.help

import io.legado.app.constant.EventBus
import io.legado.app.data.entities.PinnedExplore
import io.legado.app.help.PinnedExploreHelp.FILE_NAME
import io.legado.app.help.storage.FilesJsonStore
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.postEvent
import io.legado.app.utils.toJson
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * 发现页置顶条目管理。
 *
 * 真身存 filesDir JSON 文件 [FILE_NAME] (桌面端 java.util.prefs value ≤ 8192
 * 超限抛异常), 备份/恢复经 config.json 走文件内容 (见 BackupShared/RestoreShared)。
 */
object PinnedExploreHelp {
    const val PREF_KEY = "exploreFavorites"
    const val FILE_NAME = "exploreFavorites.json"

    private var pinnedExplores: List<PinnedExplore>? = null
    private val lock = SynchronizedObject()

    private fun loadLocked(): List<PinnedExplore> {
        pinnedExplores?.let { return it }
        val loaded = GSON.fromJsonArray<PinnedExplore>(FilesJsonStore.readText(FILE_NAME))
            .getOrNull() ?: emptyList()
        pinnedExplores = loaded
        return loaded
    }

    fun getPinnedExplores(): List<PinnedExplore> = synchronized(lock) { loadLocked() }

    fun addPinnedExplore(pinned: PinnedExplore) {
        synchronized(lock) {
            val favorites = loadLocked().toMutableList()
            favorites.add(pinned)
            pinnedExplores = favorites
            FilesJsonStore.writeText(FILE_NAME, GSON.toJson(favorites))
        }
        postEvent(EventBus.UP_EXPLORE_PINNED, "add")
    }

    fun removePinnedExplore(pinned: PinnedExplore) {
        val index = synchronized(lock) {
            val favorites = loadLocked().toMutableList()
            val idx = favorites.indexOf(pinned)
            if (idx == -1) return@synchronized -1
            favorites.removeAt(idx)
            pinnedExplores = favorites
            FilesJsonStore.writeText(FILE_NAME, GSON.toJson(favorites))
            idx
        }
        if (index != -1) postEvent(EventBus.UP_EXPLORE_PINNED, "remove:$index")
    }

    /** 恢复备份写回文件后清内存缓存, 通知发现页重取快照 (见 RestoreShared) */
    fun invalidate() {
        synchronized(lock) { pinnedExplores = null }
        postEvent(EventBus.UP_EXPLORE_PINNED, "invalidate")
    }
}
