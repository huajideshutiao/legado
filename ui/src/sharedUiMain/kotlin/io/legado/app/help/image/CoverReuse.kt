package io.legado.app.help.image

import androidx.compose.ui.graphics.ImageBitmap

/**
 * 书源来源的登记/查询范围。
 *
 * "不知道来源"与"明确没有来源"是两件事: 前者不得命中任何已知来源的条目,
 * 后者才能与按本体（无来源）登记的封面互认。
 */
internal sealed interface CoverOrigin {
    /** 调用方没有来源信息 (不得据此猜测)。 */
    data object Unknown : CoverOrigin

    /** 资源本身没有来源 (如分组封面)。 */
    data object None : CoverOrigin

    /** 真实书源地址。 */
    data class Known(val bookUrl: String) : CoverOrigin
}

/** 字节分区的登记/查询范围。 */
internal sealed interface CoverPartition {
    /** 调用方不知道分区: 查询时表示跨分区只读。 */
    data object Unknown : CoverPartition
    data object Ephemeral : CoverPartition
    data object Persistent : CoverPartition
}

/** 一次真实登记范围: 来源 + 分区。 */
internal data class CoverScope(
    val origin: CoverOrigin,
    val partition: CoverPartition,
)

/**
 * 一条**完整**的封面登记: 逻辑地址与它自己的来源/分区绑定在一起。
 *
 * 地址与范围不能拆成两个集合: 拆开后会凭空允许"地址 A + 来源 B"这种从未成功登记过的组合。
 */
internal data class CoverUsage(
    val url: String,
    val scope: CoverScope,
)

internal const val COVER_REUSE_KEY_TAG = "legado#cover"
internal const val COVER_REUSE_KEY_URL = "legado#coverUrl"
internal const val COVER_REUSE_KEY_ORIGIN_KIND = "legado#coverOriginKind"
internal const val COVER_REUSE_KEY_ORIGIN_VALUE = "legado#coverOriginValue"
internal const val COVER_REUSE_KEY_PARTITION = "legado#coverPartition"

internal object CoverReuseCacheKey {
    fun extras(url: String, origin: String?, persistent: Boolean): Map<String, String> = mapOf(
        COVER_REUSE_KEY_TAG to "true",
        COVER_REUSE_KEY_URL to url,
        COVER_REUSE_KEY_ORIGIN_KIND to if (origin == null) "none" else "known",
        COVER_REUSE_KEY_ORIGIN_VALUE to origin.orEmpty(),
        COVER_REUSE_KEY_PARTITION to if (persistent) "persistent" else "ephemeral",
    )
}

/** 封面复用查询范围。 */
internal sealed interface CoverQuery {
    /** 原 URL 级: 只知道逻辑封面地址, 不限定来源与分区。 */
    data class ByUrl(val url: String) : CoverQuery

    /** 上下文完整: 限定真实来源; 分区未知时只做跨分区只读。 */
    data class Qualified(
        val url: String,
        val origin: CoverOrigin,
        val partition: CoverPartition,
    ) : CoverQuery
}

/** 已登记的封面条目: 真实库槽身份 + 位图 + 完整关联 (重复登记已去重)。 */
internal class CoverEntry(
    /** 该记录在库内的真实槽身份 (各端自己的键类型, 对外不解释)。 */
    val slot: Any,
    val bitmap: ImageBitmap,
    val usages: Set<CoverUsage>,
)

/**
 * 封面复用存储: 各端现成有界缓存上的最窄操作。
 *
 * 查询与提交都按真实库槽进行: 候选按完整关联筛出并带上槽身份, 提交/只更新登记/触访问
 * 都作用在被核准的那个槽上, 不按逻辑键猜另一个槽。读取是否改变库内访问序取决于各端实现。
 */
internal interface CoverReuseStore {
    /**
     * 在真实缓存 owner 锁内执行登记决策与提交。
     *
     * 各端的请求写入、淘汰、登记和清理都通过同一 owner 边界。
     */
    fun <T> withOwnerLock(block: () -> T): T

    /** 该真实登记范围下的现有记录 (可能为空)。 */
    fun slotsOf(url: String, scope: CoverScope): List<CoverEntry>

    /**
     * 与该查询相关的候选记录 (按完整关联筛)。
     *
     * 是否改变库内访问序由各端实现与其库能力决定, 不是统一"非变更读取"。
     */
    fun candidates(query: CoverQuery): List<CoverEntry>

    /** 槽包含该次成功请求的缓存键与资源身份; 主表端使用自身的解码槽。 */
    fun record(bitmap: ImageBitmap, url: String, scope: CoverScope, slot: Any?)

    /** 只更新某个已有槽的完整关联 (不动位图)。 */
    fun updateUsages(entry: CoverEntry, usages: Set<CoverUsage>)

    /** 把真正被选中的那个槽按真实使用刷新访问序。 */
    fun markUsed(entry: CoverEntry)

    /** 清掉本存储里已登记的封面用途条目 (设置页清缓存); 不动库里的普通条目与磁盘内容。 */
    fun clearCoverEntries()

    /** 清掉本存储里的普通图片条目、保留已登记的封面用途条目 (退出阅读只清非封面)。 */
    fun clearNonCoverEntries()
}

/**
 * 封面复用的共用语义: 查询选择与登记提交。
 *
 * 面积比较与提交在同一条窄锁内完成, 网络/解码都在锁外;
 * 同一资源域内更小的图不替代已就绪的更大图, 同面积的新结果照常生效。
 */
internal object CoverReuse {

    /**
     * 按查询范围选当前可复用的最大面积记录, 并把胜出的槽刷成最近使用。
     *
     * 候选读取、胜出判定与刷新访问序都在存储自己的 owner 边界内完成,
     * 不会在中间被并发的登记/清理插进来。
     */
    fun select(store: CoverReuseStore, query: CoverQuery): ImageBitmap? = store.withOwnerLock {
        val picked = store.candidates(query).maxByOrNull { it.area() } ?: return@withOwnerLock null
        store.markUsed(picked)
        picked.bitmap
    }

    /**
     * 1) 同一真实缓存记录只并入用途关联;
     * 2) 同一范围按面积选择显示图;
     * 3) 新结果只通过存储自己的真实缓存入口登记。
     *
     * 不同来源/分区是不同范围, 因此另一范围的旧图不会被本范围登记冒用。
     */
    fun record(
        store: DecodedCoverTable,
        bitmap: ImageBitmap,
        url: String,
        scope: CoverScope,
    ) {
        val usage = CoverUsage(url, scope)
        val native = bitmap.resourceIdentity()
        store.withOwnerLock {
            val sameNative = store.slotOfNative(url, scope, native)
            if (sameNative != null) {
                recordExisting(store, sameNative, usage)
                return@withOwnerLock
            }
            val target = store.slotsOf(url, scope).maxByOrNull { it.area() }
            if (target != null) {
                val usages = if (usage in target.usages) target.usages else target.usages + usage
                if (target.area() > bitmap.pixelArea()) {
                    // 本域更小的新结果不顶掉已就绪的大图, 关联仍并入
                    store.updateUsages(target, usages)
                    return@withOwnerLock
                }
                // 本域同面积/更大的新图实际生效; 旧图其它真实域仍留在受限条目里, 不迁给新图
                val others = target.usages - usage
                if (others.isEmpty() && store.isCanonicalSlot(target, url, scope)) {
                    // 这条记录只服务本域且就是本域规范槽: 就地换图, 被拒则维持原图
                    if (!store.replace(target, bitmap, setOf(usage))) store.updateUsages(target, usages)
                    return@withOwnerLock
                }
                // 先把新图真正落库; 没被接收 (如单张超上限) 就维持原图继续服务本域, 不改旧元数据
                val accepted = store.putNew(url, scope, bitmap, setOf(usage))
                if (!accepted) {
                    store.updateUsages(target, usages)
                    return@withOwnerLock
                }
                // 已接收: 原图留在原记录继续服务其它真实域 (不复制像素/不多记账), 本域交给新图
                store.updateUsages(target, others)
                return@withOwnerLock
            }
            store.putNew(url, scope, bitmap, setOf(usage))
        }
    }

    /** 调用方持 owner 锁; 同面积新结果接替旧关联, 更小结果不替代大图。 */
    fun recordExisting(store: CoverReuseStore, entry: CoverEntry, usage: CoverUsage) {
        if (usage !in entry.usages) store.updateUsages(entry, entry.usages + usage)
        val candidates = store.slotsOf(usage.url, usage.scope)
        val winner = candidates.maxByOrNull { it.area() }
        if (winner == null || winner.area() <= entry.area()) {
            handOver(store, usage.url, usage.scope, keep = entry)
        } else {
            candidates.filter { it.slot != entry.slot && it.area() == entry.area() }
                .forEach { store.updateUsages(it, it.usages - usage) }
        }
    }
}

private fun CoverEntry.area(): Long = bitmap.width.toLong() * bitmap.height

internal fun CoverEntry.matches(query: CoverQuery): Boolean = usages.any { it.matches(query) }

private fun CoverUsage.matches(query: CoverQuery): Boolean = when (query) {
    is CoverQuery.ByUrl -> url == query.url
    is CoverQuery.Qualified -> url == query.url && scope.matches(query)
}

private fun CoverScope.matches(query: CoverQuery.Qualified): Boolean =
    originMatches(query.origin) &&
        (query.partition == CoverPartition.Unknown || partition == query.partition)

/** 未知来源的登记不得冒充已知来源命中; 明确无来源只与同为无来源的查询互认。 */
private fun CoverScope.originMatches(queryOrigin: CoverOrigin): Boolean = when (origin) {
    CoverOrigin.Unknown -> false
    CoverOrigin.None -> queryOrigin == CoverOrigin.None
    is CoverOrigin.Known -> queryOrigin == origin
}

/** 本域显示复用已交给 [keep] 那张图: 其它记录里的同一关联撤掉, 位图与别的域都不动。 */
private fun handOver(
    store: CoverReuseStore,
    url: String,
    scope: CoverScope,
    keep: CoverEntry,
) {
    val usage = CoverUsage(url, scope)
    store.slotsOf(url, scope)
        .filter { it.slot != keep.slot && usage in it.usages }
        .forEach { store.updateUsages(it, it.usages - usage) }
}
