package io.legado.app.web.mcp

import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookListPage
import io.legado.app.data.entities.BookSource
import io.legado.app.help.http.StrResponse
import io.legado.app.help.source.SourceDebugLogger
import io.legado.app.help.source.SourceDebugLoggerElement
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.analyzeRule.AnalyzeRuleFactories
import io.legado.app.model.webBook.WebBook
import io.legado.app.model.webBook.WebBook.getBookInfoAwait
import io.legado.app.model.webBook.WebBook.getChapterListAwait
import io.legado.app.model.webBook.WebBook.getContentAwait
import io.legado.app.utils.GSON
import io.legado.app.utils.toJsonElement
import io.legado.app.api.controller.toSearchJson
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * AI 编写与调试书源的工具。调试直接走 WebBook 的 Await 函数, 不经 Debug 单例,
 * 不落库、不写缓存, 与 App 内调试页互不影响; 原始响应经 SourceDebugLoggerElement 收集。
 */
object SourceTools {

    private const val DEFAULT_MAX_CHARS = 20000
    private val runtimeFields = setOf("lastUpdateTime", "respondTime", "weight")

    private val listSources = McpTool(
        name = "list_book_sources",
        description = "列出设备上的书源摘要 (地址、名称、分组、启用状态), 不含规则; filter 为名称或地址子串。",
        properties = buildJsonObject { put("filter", stringSchema("名称或地址子串, 可省略")) },
    ) { args ->
        val filter = args.string("filter")
        val sources = AppDbProviders.get().bookSourceDao.allPart().filter {
            filter == null || it.bookSourceName.contains(filter) || it.bookSourceUrl.contains(filter)
        }
        JsonArray(sources.map { it.toJsonElement() })
    }

    private val getSource = McpTool(
        name = "get_book_source",
        description = "读取已保存书源的完整规则 JSON。omit 可省略 jsLib 等长字段; 回写时省略的字段必须原样补回, 否则等于删除。",
        properties = buildJsonObject {
            put("url", stringSchema("书源地址 bookSourceUrl"))
            put("omit", stringArraySchema("要省略的顶层字段名, 可省略"))
        },
        required = listOf("url"),
    ) { args ->
        val json = loadSource(args.require("url")).toJsonElement().jsonObject
        JsonObject(json - args.strings("omit").toSet())
    }

    private val debugStep = McpTool(
        name = "debug_source_step",
        description = "用书源规则跑一步链路, 返回解析结果 result、原始响应 rawBody 及其引用 pageId。" +
            " step=search 搜索 (keyword 缺省 \"我的\"); explore 发现 (需 exploreUrl); bookInfo 详情 (需 bookUrl);" +
            " toc 目录 (需 bookUrl, 可选 tocUrl 直接给目录地址); content 正文 (需 bookUrl 和 chapterUrl)。" +
            " sourceUrl 读已保存的源, source 传完整 JSON 调试未保存的源, 二选一。" +
            " requestUrl/status 仅 search/explore 步有值。",
        properties = buildJsonObject {
            put("step", enumSchema("search", "explore", "bookInfo", "toc", "content"))
            put("sourceUrl", stringSchema("已保存书源的地址"))
            put("source", objectSchema("完整书源 JSON, 用于未保存的源"))
            put("keyword", stringSchema("search 步的搜索词"))
            put("exploreUrl", stringSchema("explore 步的分类地址"))
            put("bookUrl", stringSchema("bookInfo / toc / content 步的书籍地址"))
            put("tocUrl", stringSchema("toc 步可直接给目录地址"))
            put("chapterUrl", stringSchema("content 步的章节地址"))
            put("maxChars", buildJsonObject {
                put("type", "integer")
                put("description", "rawBody 与正文的截断长度, 缺省 $DEFAULT_MAX_CHARS, 0 不截断")
            })
        },
        required = listOf("step"),
    ) { args ->
        val source = resolveSource(args)
        val maxChars = args.int("maxChars") ?: DEFAULT_MAX_CHARS
        val trace = Trace()
        val result = withContext(currentCoroutineContext() + SourceDebugLoggerElement(trace)) {
            when (val step = args.require("step")) {
                "search" -> WebBook.getBookListAwait(source, args.string("keyword") ?: "我的", onResponse = trace::response).toJson()
                "explore" -> WebBook.getBookListAwait(source, args.require("exploreUrl"), 1, isSearch = false, onResponse = trace::response).toJson()
                "bookInfo" -> getBookInfoAwait(source, book(source, args)).toJsonElement()
                "toc" -> JsonArray(getChapterListAwait(source, book(source, args, args.string("tocUrl"))).getOrThrow().map { it.toJsonElement() })
                "content" -> JsonPrimitive(truncate(getContentAwait(source, book(source, args), chapter(args), needSave = false), maxChars))
                else -> throw IllegalArgumentException("未知 step: $step")
            }
        }
        buildJsonObject {
            put("requestUrl", trace.url?.let(::JsonPrimitive) ?: JsonNull)
            put("status", trace.status?.let(::JsonPrimitive) ?: JsonNull)
            put("rawBody", truncate(trace.body.orEmpty(), maxChars))
            put("pageId", PageCache.put(trace.url, trace.body)?.let(::JsonPrimitive) ?: JsonNull)
            put("result", result)
        }
    }

    private val testRule = McpTool(
        name = "test_rule",
        description = "对一段内容执行一条规则并返回解析结果。content 直接给文本, 或用 pageId 引用最近 debug_source_step 的原始响应。" +
            " mode=string 单值 (缺省), list 文本列表, elements 元素列表。sourceUrl 让规则能用该书源的 jsLib 与变量。",
        properties = buildJsonObject {
            put("rule", stringSchema("规则表达式, 如 class.bookbox@tag.a.0@text"))
            put("content", stringSchema("待解析的文本"))
            put("pageId", stringSchema("debug_source_step 返回的原始响应引用"))
            put("mode", enumSchema("string", "list", "elements"))
            put("baseUrl", stringSchema("相对链接的基准地址, 缺省用 pageId 对应的请求地址 (仅 search/explore 步有)"))
            put("sourceUrl", stringSchema("书源地址, 提供规则上下文"))
        },
        required = listOf("rule"),
    ) { args ->
        val page = args.string("pageId")?.let { PageCache.get(it) ?: throw IllegalArgumentException("pageId 已失效") }
        val content = page?.second ?: args.require("content")
        val source = args.string("sourceUrl")?.let { loadSource(it) }
        withContext(currentCoroutineContext() + SourceDebugLoggerElement(Trace())) {
            val rule = AnalyzeRuleFactories.create(source = source)
            rule.coroutineContext = currentCoroutineContext()
            rule.setContent(content, args.string("baseUrl") ?: page?.first)
            val expr = args.require("rule")
            when (val mode = args.string("mode") ?: "string") {
                "list" -> JsonArray(rule.getStringList(expr).orEmpty().map(::JsonPrimitive))
                "elements" -> JsonArray(rule.getElements(expr).map { JsonPrimitive(it.toString()) })
                "string" -> JsonPrimitive(rule.getString(expr))
                else -> throw IllegalArgumentException("未知 mode: $mode")
            }
        }
    }

    private val patchSource = McpTool(
        name = "patch_book_source",
        description = "按 JSON Merge Patch (RFC 7386) 修改已保存书源的指定字段, 其余保留;" +
            " 如 {\"ruleSearch\":{\"bookList\":\"...\"}} 只改这一个子字段, 值为 null 表示删除该字段。" +
            " 首次调用只返回字段级 diff 不落库; 同一请求加 confirm=true 再调才写入。",
        properties = buildJsonObject {
            put("url", stringSchema("书源地址"))
            put("patch", objectSchema("Merge Patch 对象"))
            put("confirm", boolSchema("true 才落库"))
        },
        required = listOf("url", "patch"),
    ) { args ->
        val old = loadSource(args.require("url"))
        val oldJson = old.toJsonElement().jsonObject
        val newJson = mergePatch(oldJson, args.obj("patch") ?: throw IllegalArgumentException("patch 必须是对象")).jsonObject
        applyOrDiff(old, GSON.decodeFromJsonElement<BookSource>(newJson), oldJson, newJson, args.bool("confirm"))
    }

    private val saveSource = McpTool(
        name = "save_book_source",
        description = "保存或整体替换书源, source 为完整书源 JSON 且必须带 bookSourceUrl 和 bookSourceName。" +
            " 库里没有该地址时须传 allowCreate=true 才新建。首次调用只返回字段级 diff 不落库; confirm=true 再调才写入。",
        properties = buildJsonObject {
            put("source", objectSchema("完整书源 JSON"))
            put("confirm", boolSchema("true 才落库"))
            put("allowCreate", boolSchema("库中不存在时允许新建"))
        },
        required = listOf("source"),
    ) { args ->
        val new = GSON.decodeFromJsonElement<BookSource>(args.obj("source") ?: throw IllegalArgumentException("source 必须是对象"))
        require(new.bookSourceUrl.isNotBlank() && new.bookSourceName.isNotBlank()) { "源名称和URL不能为空" }
        val old = AppDbProviders.get().bookSourceDao.getBookSource(new.bookSourceUrl)
        if (old == null && !args.bool("allowCreate")) throw IllegalArgumentException("书源不存在, 新建请传 allowCreate=true")
        applyOrDiff(old, new, old?.toJsonElement()?.jsonObject ?: JsonObject(emptyMap()), new.toJsonElement().jsonObject, args.bool("confirm"))
    }

    val all = listOf(listSources, getSource, debugStep, testRule, patchSource, saveSource)

    private suspend fun resolveSource(args: JsonObject): BookSource =
        args.obj("source")?.let { GSON.decodeFromJsonElement<BookSource>(it) }
            ?: loadSource(args.string("sourceUrl") ?: throw IllegalArgumentException("sourceUrl 与 source 二选一"))

    private suspend fun loadSource(url: String): BookSource =
        AppDbProviders.get().bookSourceDao.getBookSource(url) ?: throw IllegalArgumentException("未找到书源: $url")

    private fun book(source: BookSource, args: JsonObject, tocUrl: String? = null) = Book().apply {
        origin = source.bookSourceUrl
        bookUrl = args.require("bookUrl")
        this.tocUrl = tocUrl.orEmpty()
    }

    private fun chapter(args: JsonObject) = BookChapter().apply {
        title = "调试"
        url = args.require("chapterUrl")
    }

    private fun BookListPage.toJson() = buildJsonObject {
        put("books", books.toSearchJson())
        put("hasNextPage", hasNextPage)
        put("nextPageUrl", nextPageUrl?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun truncate(text: String, maxChars: Int): String =
        if (maxChars <= 0 || text.length <= maxChars) text else text.take(maxChars) + "\n…[已截断, 共 ${text.length} 字符]"

    /** 运行期字段由本机持有, 不接纳回传值: 校验结果等在模型读取后可能已变, 回传会把它退回去。 */
    private suspend fun applyOrDiff(old: BookSource?, new: BookSource, oldJson: JsonObject, newJson: JsonObject, confirm: Boolean): JsonObject {
        if (old != null) {
            new.respondTime = old.respondTime
            new.weight = old.weight
        }
        new.stampUpdateTime(old)
        val diff = diff(oldJson, newJson)
        if (confirm) SourceHelp.saveBookSource(old, new)
        return buildJsonObject {
            putJsonObject("diff") { diff.forEach { (path, v) -> putJsonObject(path) { put("before", v.first); put("after", v.second) } } }
            put("applied", confirm)
        }
    }

    private fun mergePatch(target: JsonElement, patch: JsonElement): JsonElement {
        if (patch !is JsonObject) return patch
        val out = (target as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        for ((k, v) in patch) {
            if (v is JsonNull) out.remove(k) else out[k] = mergePatch(out[k] ?: JsonObject(emptyMap()), v)
        }
        return JsonObject(out)
    }

    /** 递归比较到叶子, 跳过每次保存都会变的运行期字段, 只留真正的改动。 */
    private fun diff(
        a: JsonElement,
        b: JsonElement,
        path: String = "",
        out: LinkedHashMap<String, Pair<JsonElement, JsonElement>> = LinkedHashMap(),
    ): Map<String, Pair<JsonElement, JsonElement>> {
        if (a == b) return out
        if (a is JsonObject && b is JsonObject) {
            for (k in (a.keys + b.keys) - runtimeFields) diff(a[k] ?: JsonNull, b[k] ?: JsonNull, if (path.isEmpty()) k else "$path.$k", out)
        } else out[path] = a to b
        return out
    }

    /** state 10/20/30/40 是搜索/详情/目录/正文的原始响应体 (BookList/BookInfo/BookChapterList/BookContent 的日志调用)。 */
    private class Trace : SourceDebugLogger {
        var url: String? = null
        var status: Int? = null
        var body: String? = null

        fun response(res: StrResponse) {
            url = res.url
            status = res.code()
        }

        override fun log(key: String, msg: String, print: Boolean, state: Int, showTime: Boolean) {
            if (state in 10..40) body = msg
        }
    }

    private fun JsonObject.primitive(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }
    private fun JsonObject.string(key: String): String? = primitive(key)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = primitive(key)?.intOrNull
    private fun JsonObject.bool(key: String): Boolean = primitive(key)?.booleanOrNull == true
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.strings(key: String): List<String> = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    private fun JsonObject.require(key: String): String = string(key)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("缺少参数 $key")

    private fun stringSchema(desc: String) = buildJsonObject { put("type", "string"); put("description", desc) }
    private fun objectSchema(desc: String) = buildJsonObject { put("type", "object"); put("description", desc) }
    private fun stringArraySchema(desc: String) = buildJsonObject {
        put("type", "array"); put("items", buildJsonObject { put("type", "string") }); put("description", desc)
    }
    private fun boolSchema(desc: String) = buildJsonObject { put("type", "boolean"); put("description", desc) }
    private fun enumSchema(vararg values: String) = buildJsonObject {
        put("type", "string"); put("enum", JsonArray(values.map(::JsonPrimitive)))
    }
}

/** 最近若干次原始响应的有界缓存, 供 test_rule 用 pageId 引用而不重传大段 HTML。 */
object PageCache {
    private const val CAPACITY = 16
    private val lock = SynchronizedObject()
    private val pages = LinkedHashMap<String, Pair<String?, String>>()
    private var nextId = 0L

    fun put(url: String?, body: String?): String? = synchronized(lock) {
        if (body == null) return null
        val id = "p${++nextId}"
        pages[id] = url to body
        while (pages.size > CAPACITY) pages.remove(pages.keys.first())
        id
    }

    fun get(id: String): Pair<String?, String>? = synchronized(lock) { pages[id] }
}
