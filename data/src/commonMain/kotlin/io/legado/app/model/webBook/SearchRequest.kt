package io.legado.app.model.webBook

import io.legado.app.ui.book.search.SearchScope

/**
 * 一轮搜索的不可变标识。
 *
 * 跨轮判断只用对象身份（[SearchRequest] 引用），不再使用数字代次：
 * 新搜索创建新对象，续搜沿用当前对象，关闭后当前对象置空；
 * 旧对象永远不等于新对象或 null，因此不会出现“关闭后 id 回退反而放行旧请求”。
 *
 * [scope] 是本轮独立快照，解析书源时只改自身，不写全局搜索范围配置。
 */
class SearchRequest(
    val key: String,
    /** 已选标签值, 按选择顺序保留; 仅值进入搜索模板, 显示名留在 UI 层。 */
    val tagValues: List<String?>,
    val scope: SearchScope,
    /** 已选标签显示名, 与 [tagValues] 同序; 仅用于界面展示, 不进入搜索模板。 */
    val tagNames: List<String> = emptyList(),
)
