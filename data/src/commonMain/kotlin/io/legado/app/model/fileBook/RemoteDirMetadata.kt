package io.legado.app.model.fileBook

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.parser.Parser
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.utils.AlphanumComparator
import kotlinx.coroutines.Job
import kotlin.coroutines.cancellation.CancellationException

/**
 * 远程目录书的 NFO/封面侧车读取 (四端共用)。
 *
 * NFO 按 Jellyfin/Kodi 约定: <目录名>.nfo 优先, 否则目录里排序第一的 .nfo。
 * 封面按目录约定名 cover.* / poster.* / folder.*; 漫画目录没有约定封面时用排序第一张图兜底。
 * 封面项不参与正文分页; 第一张图只作显示封面, 仍是正文第一页。
 *
 * 只读取目录里真实存在的文件, 从原始目录补书名/简介/分类/封面。
 */
object RemoteDirMetadata {

    class Metadata(
        val name: String?,
        val intro: String?,
        /** 按 `组:值` 拼接的分类标签, 每个值都带组名前缀, 供详情页分组显示。 */
        val kind: String?,
        val coverBytes: ByteArray?,
        val coverRef: String?,
    )

    /**
     * 读目录里的刮削产物。
     *
     * 目录读不到时返回 null (不阻断目录书导入); 目录里没有侧车时各字段为空。
     *
     * @param firstImageFallback 没有约定名封面时是否回退到第一张图 (漫画目录才开;
     *   音视频目录里全是媒体文件, 没必要为了找图去遍历子目录)
     * @param parent 发起这次读取的请求 Job: 取消时中止正在进行的网络读取; 普通读取失败不阻断导入
     */
    fun read(
        dirRef: String,
        firstImageFallback: Boolean = false,
        parent: Job? = null,
    ): Metadata? {
        val dirName = RemoteDirAccess.displayName(dirRef)
        val children = try {
            RemoteDirAccess.listChildren(dirRef, parent)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            AppLog.put("读取目录元数据失败: $dirRef\n${e.message}", e)
            return null
        }
        val nfo = findNfo(children, dirName)
        val nfoMeta = nfo?.let { parseNfo(it.ref, parent) }
        val coverChild = findConventionalCover(children)
        // 都没有才用排序第一张图当显示封面 (不算封面资源, 正文里照旧保留)
        val fallbackCover = if (coverChild == null && firstImageFallback) {
            findFirstPage(children, parent)
        } else null
        val coverBytes = (coverChild ?: fallbackCover)?.let { child ->
            runCatching { RemoteDirAccess.readBytes(child.ref, parent) }.onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.put("读取目录封面失败: ${child.name}\n${e.message}", e)
            }.getOrNull()
        }
        return Metadata(
            name = nfoMeta?.name,
            intro = nfoMeta?.intro,
            kind = nfoMeta?.kind,
            coverBytes = coverBytes,
            coverRef = coverChild?.ref,
        )
    }

    private class Sidecar(
        val name: String?,
        val intro: String?,
        val kind: String?,
    )

    /** <目录名>.nfo 优先, 否则目录里排序第一的 .nfo。 */
    private fun findNfo(children: List<DirEntry>, dirName: String): DirEntry? {
        val nfoFiles = children.filter {
            !it.isDir && !it.name.startsWith(".") && it.name.endsWith(".nfo", ignoreCase = true)
        }
        return nfoFiles.firstOrNull { it.name.equals("$dirName.nfo", ignoreCase = true) }
            ?: nfoFiles.minWithOrNull(compareBy(AlphanumComparator) { it.name })
    }

    /** 排序第一张图 (根目录没有则透入名称序第一个子目录), 仅作显示封面, 不参与正文排除。 */
    private fun findFirstPage(children: List<DirEntry>, parent: Job?): DirEntry? {
        children.filter {
            !it.isDir && !it.name.startsWith(".") && AppPattern.imgFileRegex.matches(it.name)
        }.minWithOrNull(compareBy(AlphanumComparator) { it.name })?.let { return it }
        for (dir in children.filter { it.isDir && !it.name.startsWith(".") }
                     .sortedWith(compareBy(AlphanumComparator) { it.name })) {
            val sub = runCatching { RemoteDirAccess.listChildren(dir.ref, parent) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: continue
            findFirstPage(sub, parent)?.let { return it }
        }
        return null
    }

    /** 按约定名挑封面图 (cover → poster → folder); 选中的不进正文页。 */
    private fun findConventionalCover(children: List<DirEntry>): DirEntry? {
        val conventional = listOf("cover", "poster", "folder")
        for (base in conventional) {
            children.firstOrNull { entry ->
                if (entry.isDir) return@firstOrNull false
                AppPattern.imgFileRegex.matches(entry.name) &&
                    entry.name.substringBeforeLast('.').lowercase() == base
            }?.let { return it }
        }
        return null
    }

    private fun parseNfo(ref: String, parent: Job?): Sidecar? {
        val xml = runCatching { RemoteDirAccess.readBytes(ref, parent).decodeToString() }
            .onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.put("读取目录元数据失败: $ref\n${e.message}", e)
            }
            .getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val doc = Ksoup.parse(xml, parser = Parser.xmlParser())

            fun field(tag: String) =
                doc.selectFirst(tag)?.text()?.trim()?.takeUnless { it.isBlank() }

            fun values(tag: String) = doc.select(tag).mapNotNull {
                it.text().trim().takeUnless { it.isBlank() }
            }.distinct()

            // 详情页按逗号拆 kind 项, 值内半角逗号归一为全角, 避免拆出无组名的碎片
            fun kindValue(group: String, value: String) = "$group:${value.replace(',', '，')}"

            val kind = buildList {
                values("director").forEach { add(kindValue("导演", it)) }
                values("writer").forEach { add(kindValue("编剧", it)) }
                values("actor > name").forEach { add(kindValue("演员", it)) }
                values("genre").forEach { add(kindValue("类型", it)) }
                values("tag").forEach { add(kindValue("标签", it)) }
                field("year")?.let { add(kindValue("年份", it)) }
            }.joinToString(",").takeIf { it.isNotBlank() }
            Sidecar(field("title"), field("plot") ?: field("outline"), kind)
        }.onFailure { e ->
            AppLog.put("解析目录元数据失败: $ref\n${e.message}", e)
        }.getOrNull()
    }
}
