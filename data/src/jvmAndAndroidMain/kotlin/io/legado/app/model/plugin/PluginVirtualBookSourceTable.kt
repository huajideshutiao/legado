package io.legado.app.model.plugin

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.PluginExploreKindUrl
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.extension.MangaExtensionManager
import io.legado.app.help.extension.model.MangaExtension
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString

/**
 * 插件虚拟书源行表公共实现 (漫画/视频共用, 消除两套手工同步的重复实现)。
 *
 * 历史教训 (2026-10-05): 漫画/视频两个 PluginSources 曾各自复制同步逻辑, 虚拟源登录
 * 标记 (loginUrl) 只补了视频侧、漏了漫画侧; 行构造/同步/清理只在本类实现一份,
 * 两侧薄壳 ([io.legado.app.model.manga.MangaPluginSources] /
 * [io.legado.app.model.anime.AnimePluginSources]) 仅提供类型差异
 * (分组/类型/前缀/头提取/源列表), 不再需要逐处手工对齐。
 */
internal class PluginVirtualBookSourceTable<SRC>(
    private val groupName: String,
    private val bookSourceType: Int,
    private val kindLabel: String,
    private val logTag: String,
    private val exploreUrl: String,
    private val headersOf: (SRC) -> Map<String, String>?,
) {

    /** 待同步行: url 身份 + 归属扩展包名 (可空) + 源实例 + 显示名 + 发现分类覆写 (可空)。 */
    data class Row<SRC>(
        val url: String,
        val pkgName: String?,
        val source: SRC,
        val name: String,
        /** 覆写默认 [exploreUrl] (如漫画/视频按源筛选器有无追加"筛选"分类段); null 用默认。 */
        val exploreUrlOverride: String? = null,
    )

    /**
     * 由插件源构造虚拟 BookSource 行 (不落库)。
     * loginUrl 判定**唯一出处**: 可配置扩展把包名写进 loginUrl, 登录入口据此直达扩展设置
     * (未配置扩展无登录入口)。
     */
    fun buildVirtualSource(row: Row<SRC>): BookSource = BookSource(
        bookSourceUrl = row.url,
        bookSourceName = row.name,
        bookSourceGroup = groupName,
        bookSourceType = bookSourceType,
        enabled = true,
        enabledExplore = true,
        exploreUrl = row.exploreUrlOverride ?: exploreUrl,
        header = headerJsonOf(row.source),
        loginUrl = row.pkgName?.takeIf { MangaExtensionManager.isPkgConfigurable(it) },
        bookSourceComment = listOfNotNull(
            kindLabel,
            row.pkgName?.let { "pkg: $it" },
        ).joinToString("\n"),
    )

    /**
     * 与插件宿主已装载源同步虚拟行: 新装载 upsert (保留用户 enabled/customOrder),
     * 已卸载删除。由 MangaExtensionManager.loadExtensions 在注册表更新后调用。
     */
    suspend fun sync(rows: List<Row<SRC>>) = withContext(IoDispatcher) {
        runCatching {
            val dao = AppDbProviders.get().bookSourceDao
            val urls = rows.mapTo(HashSet()) { it.url }
            // 删除已卸载/失效的虚拟行
            val existing = dao.getByGroup(groupName)
                .filter { it.bookSourceType == bookSourceType }
            val stale = existing.filter { it.bookSourceUrl !in urls }
            if (stale.isNotEmpty()) dao.deleteIn(stale.map { it.bookSourceUrl })
            // upsert 新装载行 (存在则只补齐名称/登录包名/请求头, 不动用户设置)
            for (row in rows) {
                val fresh = buildVirtualSource(row)
                val old = dao.getBookSource(row.url)
                if (old == null) {
                    dao.insert(fresh)
                } else if (old.bookSourceName != fresh.bookSourceName ||
                    old.loginUrl != fresh.loginUrl ||
                    old.exploreUrl != fresh.exploreUrl ||
                    !headerSuperset(old.header, fresh.header)
                ) {
                    old.bookSourceName = fresh.bookSourceName
                    old.loginUrl = fresh.loginUrl
                    old.header = fresh.header
                    old.exploreUrl = fresh.exploreUrl
                    dao.update(old)
                }
            }
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.put("$logTag 虚拟书源同步失败", it)
        }
    }

    /** 清理本组全部虚拟行 (插件宿主整体停用时使用)。 */
    suspend fun removeAll() = withContext(IoDispatcher) {
        runCatching {
            val dao = AppDbProviders.get().bookSourceDao
            val rows = dao.getByGroup(groupName)
                .filter { it.bookSourceType == bookSourceType }
            if (rows.isNotEmpty()) dao.deleteIn(rows.map { it.bookSourceUrl })
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.put("$logTag 虚拟书源清理失败", it)
        }
    }

    private val stringMapSerializer = MapSerializer(String.serializer(), String.serializer())

    private fun headerJsonOf(source: SRC): String? {
        val headers = headersOf(source) ?: return null
        return runCatching { GSON.encodeToString<Map<String, String>>(headers) }.getOrNull()
    }

    /** old.header 已含 fresh.header 全部键值时视为超集 (防盗链合并头), 不被静态头回退覆盖。 */
    private fun headerSuperset(oldJson: String?, freshJson: String?): Boolean {
        if (oldJson == freshJson) return true
        val old = oldJson?.let { runCatching { GSON.decodeFromString(stringMapSerializer, it) }.getOrNull() }
            ?: return false
        val fresh = freshJson?.let { runCatching { GSON.decodeFromString(stringMapSerializer, it) }.getOrNull() }
            ?: return true
        return old.entries.containsAll(fresh.entries)
    }
}

/** 虚拟行基础发现分类 (热门/最新, 所有插件源恒有)。 */
internal const val PLUGIN_EXPLORE_URL_BASE =
    "热门::${PluginExploreKindUrl.POPULAR}\n最新::${PluginExploreKindUrl.LATEST}"

/** 含筛选段的发现分类 (源声明了筛选器时用, 对齐 Mihon 仅 filters 非空才显示 Filter chip)。 */
private const val PLUGIN_EXPLORE_URL_WITH_FILTER =
    "$PLUGIN_EXPLORE_URL_BASE\n筛选::${PluginExploreKindUrl.FILTER}"

/**
 * 插件源筛选器有无 → 虚拟行 exploreUrl 的判定 (漫画/视频共用, 两侧判定不许各写一份)。
 *
 * "取不到" 与 "真的没有" 分开: 扩展 `getFilterList` 抛出时按声明了筛选器保留"筛选"入口,
 * 落成基础分类即该源不再出该入口, 页面侧再也问不到它的筛选器; 待下次注册表同步重判。
 * 源答出空表才是不声明筛选器。
 */
internal fun pluginExploreUrlOf(
    logTag: String,
    sourceName: String,
    probe: () -> Collection<*>?,
): String {
    val filters = try {
        probe()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        AppLog.put("$logTag $sourceName 筛选器取不到, 保留筛选入口待下次同步重判", e)
        return PLUGIN_EXPLORE_URL_WITH_FILTER
    }
    return if (filters.isNullOrEmpty()) PLUGIN_EXPLORE_URL_BASE else PLUGIN_EXPLORE_URL_WITH_FILTER
}

/** 已装载/未装载扩展查询 (漫画/视频共用, 原两侧 installedOf 收敛于此)。 */
fun pluginInstalledOf(pkgName: String): MangaExtension.Installed? =
    MangaExtensionManager.loadedExtensions.value[pkgName]
        ?: MangaExtensionManager.notLoadedExtensions.value[pkgName]
