package io.legado.app.ui.root

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 一次入栈的结果。
 *
 * @param entryId 复用或新建的页面身份
 * @param removed 本次被移除的页面 (单例页复用会销毁它上面的页), 调用方负责释放其结果通道与页面数据
 */
data class RoutePushResult(
    val entryId: RouteEntryId,
    val removed: List<RouteEntry> = emptyList(),
)

/**
 * 页面栈抽象：管理 RouteEntry 顺序、id 分配与持久化快照。
 */
class RouteBackStack(
    initialRoute: AppRoute,
    restoredSnapshot: NavigationSnapshot? = null,
) {
    private var nextEntryId: Long = restoredSnapshot?.nextEntryId ?: 1L

    /** 恢复的快照 (空快照回落初始路由), 收拢四类内容页的重复 entry。 */
    private val restoredEntries: List<RouteEntry> = restoredSnapshot?.entries
        ?.takeIf { it.isNotEmpty() }
        ?.let(::normalizeSingletonContentPages)
        ?: listOf(newEntry(initialRoute, resultKey = null))

    private val _backStack: MutableStateFlow<List<RouteEntry>> = MutableStateFlow(restoredEntries)
    val backStack: StateFlow<List<RouteEntry>> = _backStack.asStateFlow()

    /**
     * 每页的书籍冷恢复种子: 只并入下次快照编码, 不进 [backStack]。
     *
     * 不能直接替换 entry 的 route: route 参与 [RouteTransitionState] 的段比较与入栈幂等,
     * 已落定的转场会因 route 变化被当成新的一段 (当前页重新滑入), SingleTask 重复导航
     * 也会被打乱。种子只影响冷恢复后重新打开的页面参数; 页面身份/转场 token 不变。
     */
    private val bookRefSeeds = mutableMapOf<RouteEntryId, BookRef>()

    /**
     * 收拢快照里同一类内容页的多个 entry: 每类只保留最靠近栈顶的那个, 其它类页面不受影响。
     *
     * 指向被移除 entry 的回传关联 (resultKey + resultTargetEntryId) 一并清掉: 留着会把将来的
     * 结果投给已不存在的页面, 也不改投保留的那个同类页。
     */
    private fun normalizeSingletonContentPages(entries: List<RouteEntry>): List<RouteEntry> {
        val seenKinds = HashSet<Any>()
        val removedIds = HashSet<RouteEntryId>()
        val kept = ArrayList<RouteEntry>(entries.size)
        for (entry in entries.asReversed()) {
            val route = entry.route
            if (route.isSingletonContentPage && !seenKinds.add(route::class)) {
                removedIds.add(entry.id)
                continue
            }
            kept.add(entry)
        }
        if (removedIds.isEmpty()) return entries
        kept.reverse()
        return kept.map { entry ->
            val target = entry.resultTargetEntryId
            if (target != null && target in removedIds) {
                entry.copy(resultKey = null, resultTargetEntryId = null)
            } else {
                entry
            }
        }
    }

    fun peek(): RouteEntry? = _backStack.value.lastOrNull()

    fun push(
        route: AppRoute,
        resultKey: String? = null,
        resultTargetEntryId: RouteEntryId? = null,
        sharedToken: String? = null,
    ): RouteEntryId {
        val current = _backStack.value.lastOrNull()
        if (
            current?.route == route &&
            current.resultKey == resultKey &&
            current.resultTargetEntryId == resultTargetEntryId
        ) {
            return current.id
        }
        val entry = newEntry(route, resultKey, resultTargetEntryId, sharedToken)
        _backStack.value += entry
        return entry.id
    }

    /**
     * 按 [AppRoute.launchMode] 入栈。
     *
     * 单例模式命中时保留原页面身份 (id 不变, 页面数据与界面状态都不重建), 只替换路由参数;
     * 命中的是 [RouteLaunchMode.SingleTask] 时, 它上面的页面一并移除。
     */
    fun pushWithLaunchMode(
        route: AppRoute,
        resultKey: String? = null,
        sharedToken: String? = null,
    ): RoutePushResult {
        val entries = _backStack.value
        val top = entries.lastOrNull()
        val reusedIndex = when (route.launchMode) {
            RouteLaunchMode.Standard -> -1
            // 栈顶同类即复用 (对照原版 singleTop: 按 Activity 类判栈顶)
            RouteLaunchMode.SingleTop ->
                if (top != null && top.route.samePage(route) && top.resultKey == resultKey) {
                    entries.lastIndex
                } else {
                    -1
                }
            // 全栈查找 (对照原版 singleTask: 复用已存在实例并销毁它上面的页)
            RouteLaunchMode.SingleTask -> entries.indexOfLast { it.route.samePage(route) }
        }
        if (reusedIndex < 0) {
            return RoutePushResult(push(route, resultKey, resultKey?.let { top?.id }, sharedToken))
        }
        val reused = entries[reusedIndex].copy(
            route = route,
            resultKey = resultKey,
            // 结果回传目标是复用页下面那页: 它上面的页即将被移除, 不能再当回传目标
            resultTargetEntryId = resultKey?.let { entries.getOrNull(reusedIndex - 1)?.id },
            sharedToken = sharedToken,
        )
        // 复用页换到别的书/无书目标: 丢弃旧书的种子, 否则下次冷恢复会把新目标重绑回旧书;
        // 同书换目标保留旧种子 (页面装载后可能不再重复上报)
        bookRefSeeds[reused.id]?.let { seed ->
            val target = reused.route.restoreBookRef
            if (target == null || target.contentKey != seed.contentKey) {
                bookRefSeeds.remove(reused.id)
            }
        }
        val removed = entries.subList(reusedIndex + 1, entries.size).toList()
        _backStack.value = entries.subList(0, reusedIndex) + reused
        removed.forEach { bookRefSeeds.remove(it.id) }
        return RoutePushResult(reused.id, removed)
    }

    /**
     * 更新指定页面的书籍冷恢复种子 (页面已接纳的当前书: 初装对账/编辑/换源/导入后调用)。
     *
     * 只更新仍在栈中的对应 entry: 不逐出/重建页面, 不写 reuse 意图; 新导航换到别的书时
     * 会丢弃本种子 (见 [pushWithLaunchMode]), 不会被旧页在回合中重绑。
     *
     * @return true = 已登记; false = 该页已不在栈中/无书
     */
    fun updateBookRef(entryId: RouteEntryId, ref: BookRef): Boolean {
        val entry = _backStack.value.firstOrNull { it.id == entryId } ?: return false
        val current = entry.route.restoreBookRef ?: return false
        if (current == ref) bookRefSeeds.remove(entryId) else bookRefSeeds[entryId] = ref
        return true
    }

    /**
     * 替换栈顶页 (原位替掉顶页新建, 沿用被替页的回传关联)。
     */
    fun replace(route: AppRoute): RouteEntryId {
        val old = _backStack.value.last()
        val entry = newEntry(route, old.resultKey, old.resultTargetEntryId)
        _backStack.value = _backStack.value.dropLast(1) + entry
        bookRefSeeds.remove(old.id)
        return entry.id
    }

    fun pop(): Boolean {
        val entries = _backStack.value
        if (entries.size <= 1) return false
        bookRefSeeds.remove(entries.last().id)
        _backStack.value = entries.dropLast(1)
        return true
    }

    fun snapshot(): NavigationSnapshot = NavigationSnapshot(
        entries = _backStack.value.map { entry ->
            // 种子只在编码时并入 (含换源/导入后的新书); 无书条目不应用
            val seed = bookRefSeeds[entry.id]
            if (seed != null && entry.route.restoreBookRef != null) {
                entry.copy(route = entry.route.withRestoreBookRef(seed))
            } else {
                entry
            }
        },
        overlays = emptyList(),
        nextEntryId = nextEntryId,
    )

    private fun newEntry(
        route: AppRoute,
        resultKey: String?,
        resultTargetEntryId: RouteEntryId? = null,
        sharedToken: String? = null,
    ): RouteEntry = RouteEntry(
        id = RouteEntryId(nextEntryId++),
        route = route,
        resultKey = resultKey,
        resultTargetEntryId = resultTargetEntryId,
        sharedToken = sharedToken,
    )
}
