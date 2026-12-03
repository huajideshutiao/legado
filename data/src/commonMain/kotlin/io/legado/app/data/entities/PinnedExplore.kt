package io.legado.app.data.entities

import kotlinx.serialization.Serializable

@Serializable
data class PinnedExplore(
    val sourceUrl: String,
    val sourceName: String,
    val categoryName: String,
    val categoryUrl: String,
    /** 非空 = 搜索类收藏 (单源搜索结果页, categoryUrl 存书源 searchUrl): 发现页点击转搜索模式; 主页展示项候选时一并写入 searchKey */
    val searchKey: String? = null,
    /** 非空 = 搜索类收藏的已选标签值, 重入时随搜索请求注入 */
    val tagValues: List<String?> = emptyList(),
    /** 非空 = 搜索类收藏的已选标签显示名 (与 [tagValues] 同序), 展示用 */
    val tagNames: List<String> = emptyList(),
) {
    /** 标签筛选后缀: 区分同源同词的不同条件收藏; 旧数据无显示名时按值展示 */
    fun tagSuffix(): String =
        tagNames.tagFilterSuffix().ifEmpty { tagValues.tagFilterSuffix() }
}

/** 标签条件文本: 拼接非空标签项, 无可用标签返回空串。 */
fun List<String?>.tagFilterText(): String =
    mapNotNull { it?.takeIf(String::isNotBlank) }.joinToString()

/** 标签条件显示后缀: 标签文本加括号, 无可用标签返回空串。 */
fun List<String?>.tagFilterSuffix(): String =
    tagFilterText().let { if (it.isEmpty()) "" else " ($it)" }
