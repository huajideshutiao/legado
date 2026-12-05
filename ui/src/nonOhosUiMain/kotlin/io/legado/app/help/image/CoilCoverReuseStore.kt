package io.legado.app.help.image

import androidx.compose.ui.graphics.ImageBitmap
import coil3.Image
import coil3.PlatformContext
import coil3.annotation.ExperimentalCoilApi
import coil3.memory.MemoryCache
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal data class CoilCoverSlot(val key: MemoryCache.Key, val image: Image)

internal fun buildCoverMemoryCache(context: PlatformContext): MemoryCache =
    CoverMemoryCache(MemoryCache.Builder().maxSizePercent(context).build())

private const val EXTRA_COVER_USAGES = "legado#coverUsages"

private class CoilCoverUsages(var generation: Any, var usages: Set<CoverUsage>? = null)

/** 请求写入、淘汰与用途元数据共用锁；元数据不持有图片。 */
@OptIn(ExperimentalCoilApi::class)
private class CoverMemoryCache(private val delegate: MemoryCache) : MemoryCache by delegate {
    val lock = SynchronizedObject()
    var generation: Any = Any()

    override fun get(key: MemoryCache.Key): MemoryCache.Value? = synchronized(lock) { delegate[key] }

    override fun set(key: MemoryCache.Key, value: MemoryCache.Value) = synchronized(lock) {
        if (key.isCoverKey()) {
            val previous = delegate[key]
            // 同域并发的小尺寸结果不能替换仍有效的大图, 采样与磁盘元数据跟随原图。
            if (previous != null && previous.coverUsages()?.generation === generation &&
                previous.image.width.toLong() * previous.image.height > value.image.width.toLong() * value.image.height
            ) return@synchronized
            val usages = if (previous != null && previous.image === value.image) previous.coverUsages() else null
            delegate[key] = value.copy(extras = value.extras +
                (EXTRA_COVER_USAGES to (usages ?: CoilCoverUsages(generation))))
        } else {
            delegate[key] = value
        }
    }

    override fun remove(key: MemoryCache.Key): Boolean = synchronized(lock) { delegate.remove(key) }

    override fun clear() = synchronized(lock) { delegate.clear() }

    override fun trimToSize(size: Long) = synchronized(lock) { delegate.trimToSize(size) }

    override var maxSize: Long
        get() = delegate.maxSize
        set(value) = synchronized(lock) { delegate.maxSize = value }
}

/** 封面用途写回 Coil 的真实请求缓存项, 保留库自己的采样与磁盘元数据。 */
internal class CoilCoverReuseStore(
    private val memoryCache: MemoryCache,
    private val toImageBitmap: (Image) -> ImageBitmap,
) : CoverReuseStore {

    private val cache = memoryCache as CoverMemoryCache
    private val lock = cache.lock

    override fun <T> withOwnerLock(block: () -> T): T = synchronized(lock) { block() }

    override fun slotsOf(url: String, scope: CoverScope): List<CoverEntry> =
        candidates(CoverQuery.Qualified(url, scope.origin, scope.partition))

    override fun candidates(query: CoverQuery): List<CoverEntry> = memoryCache.keys
        .filter { it.matches(query) }
        .mapNotNull { key ->
            val value = memoryCache[key] ?: return@mapNotNull null
            val entry = value.toEntry(key)
            if (entry.matches(query)) entry else null
        }

    override fun record(bitmap: ImageBitmap, url: String, scope: CoverScope, slot: Any?) {
        if (slot == null) return
        val loaded = slot as CoilCoverSlot
        val key = loaded.key
        check(key.matches(CoverQuery.Qualified(url, scope.origin, scope.partition)))
        val usage = CoverUsage(url, scope)
        synchronized(lock) {
            val value = memoryCache[key] ?: return
            val entry = if (value.image === loaded.image) {
                CoverEntry(loaded, bitmap, value.usages())
            } else {
                // 同一完整请求键保留的大图, 可承接已成功小图的封面用途。
                if (value.coverUsages()?.generation !== cache.generation ||
                    value.image.width.toLong() * value.image.height <= bitmap.pixelArea()
                ) return
                value.toEntry(key)
            }
            CoverReuse.recordExisting(this, entry, usage)
        }
    }

    override fun updateUsages(entry: CoverEntry, usages: Set<CoverUsage>) {
        val slot = entry.slot as CoilCoverSlot
        val value = memoryCache[slot.key] ?: return
        if (value.image !== slot.image) return
        val metadata = checkNotNull(value.coverUsages())
        metadata.generation = cache.generation
        metadata.usages = usages.toSet()
    }

    override fun markUsed(entry: CoverEntry) {
        memoryCache[(entry.slot as CoilCoverSlot).key]
    }

    /** 撤销强、弱缓存所有历史版本的用途登记, 不改图片引用或 LRU 顺序。 */
    override fun clearCoverEntries() {
        synchronized(lock) { cache.generation = Any() }
    }

    /** 退出阅读只清普通图; 已登记的真实封面项跨页面存活。 */
    override fun clearNonCoverEntries() {
        synchronized(lock) {
            memoryCache.keys.forEach { key ->
                val metadata = if (key.isCoverKey()) memoryCache[key]?.coverUsages() else null
                if (metadata?.generation !== cache.generation || metadata.usages == null) {
                    memoryCache.remove(key)
                }
            }
        }
    }

    /** 先按键筛选, 不取出无关图片而改变它们的 LRU 顺序。 */
    private fun MemoryCache.Key.matches(query: CoverQuery): Boolean {
        if (!isCoverKey()) return false
        return when (query) {
            is CoverQuery.ByUrl -> extras[COVER_REUSE_KEY_URL] == query.url
            is CoverQuery.Qualified -> {
                val origin = query.origin
                extras[COVER_REUSE_KEY_URL] == query.url &&
                    extras[COVER_REUSE_KEY_ORIGIN_KIND] == when (origin) {
                        CoverOrigin.Unknown -> "unknown"
                        CoverOrigin.None -> "none"
                        is CoverOrigin.Known -> "known"
                    } &&
                    (origin !is CoverOrigin.Known || extras[COVER_REUSE_KEY_ORIGIN_VALUE] == origin.bookUrl) &&
                    (query.partition == CoverPartition.Unknown ||
                        extras[COVER_REUSE_KEY_PARTITION] == if (query.partition == CoverPartition.Persistent) "persistent" else "ephemeral")
            }
        }
    }

    private fun MemoryCache.Value.usages(): Set<CoverUsage> =
        coverUsages()?.takeIf { it.generation === cache.generation }?.usages.orEmpty()

    private fun MemoryCache.Value.toEntry(key: MemoryCache.Key): CoverEntry =
        CoverEntry(CoilCoverSlot(key, image), toImageBitmap(image), usages())
}

private fun MemoryCache.Value.coverUsages(): CoilCoverUsages? =
    extras[EXTRA_COVER_USAGES] as? CoilCoverUsages

private fun MemoryCache.Key.isCoverKey(): Boolean =
    extras[COVER_REUSE_KEY_TAG] == "true" &&
        extras[COVER_REUSE_KEY_URL] != null &&
        extras[COVER_REUSE_KEY_ORIGIN_KIND] != null &&
        extras[COVER_REUSE_KEY_ORIGIN_VALUE] != null &&
        extras[COVER_REUSE_KEY_PARTITION] != null
