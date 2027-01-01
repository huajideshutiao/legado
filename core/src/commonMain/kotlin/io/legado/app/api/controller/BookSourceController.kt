package io.legado.app.api.controller


import io.legado.app.api.ReturnData
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.source.SourceHelp
import io.legado.app.help.source.exploreKinds
import io.legado.app.model.webBook.WebBook
import io.legado.app.model.webBook.pluginFilterSessionOf
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 书源 CRUD Web 接口 (shared commonMain 下沉版)。
 *
 * 原 app 端实现仅依赖 DAO + SourceHelp + GSON 扩展, 这些均已下沉 commonMain:
 * - `appDb.bookSourceDao` → `AppDbProviders.get().bookSourceDao` (与 SourceHelp 同模式)
 * - [SourceHelp] 已整体下沉 commonMain
 * - [GSON]/[fromJsonObject]/[fromJsonArray] 已下沉 commonMain (kotlinx-serialization 兼容层)
 *
 * 行为与原 app 端逐字等价, 仅多一层 provider 间接。消费方 import 不变。
 */
object BookSourceController {

    suspend fun sources(): ReturnData {
        val bookSources = AppDbProviders.get().bookSourceDao.all()
        val returnData = ReturnData()
        return if (bookSources.isEmpty()) {
            returnData.setErrorMsg("设备源列表为空")
        } else returnData.setData(bookSources)
    }

    suspend fun sourcesPart(): ReturnData {
        val bookSources = AppDbProviders.get().bookSourceDao.allPart()
        val returnData = ReturnData()
        return if (bookSources.isEmpty()) {
            returnData.setErrorMsg("设备源列表为空")
        } else returnData.setData(bookSources)
    }

    /** stamp=false 时不刷新更新时间, 供启停、推送等非保存语义的调用方使用。 */
    suspend fun saveSource(postData: String?, stamp: Boolean = true): ReturnData {
        val returnData = ReturnData()
        postData ?: return returnData.setErrorMsg("数据不能为空")
        val bookSource = GSON.fromJsonObject<BookSource>(postData).getOrNull()
        if (bookSource != null) {
            if (bookSource.bookSourceName.isEmpty() || bookSource.bookSourceUrl.isEmpty()) {
                returnData.setErrorMsg("源名称和URL不能为空")
            } else {
                val dao = AppDbProviders.get().bookSourceDao
                if (stamp) bookSource.stampUpdateTime(dao.getBookSource(bookSource.bookSourceUrl))
                dao.insert(bookSource)
                returnData.setData("")
            }
        } else {
            returnData.setErrorMsg("转换源失败")
        }
        return returnData
    }

    /** 批量端点只服务导入、推送与启停, 保留 JSON 原值不刷新 (导入语义下它是版本向量)。 */
    suspend fun saveSources(postData: String?): ReturnData {
        postData ?: return ReturnData().setErrorMsg("数据为空")
        val okSources = arrayListOf<BookSource>()
        val bookSources = GSON.fromJsonArray<BookSource>(postData).getOrNull()
        if (bookSources.isNullOrEmpty()) {
            return ReturnData().setErrorMsg("转换源失败")
        }
        bookSources.forEach { bookSource ->
            if (bookSource.bookSourceName.isNotBlank()
                && bookSource.bookSourceUrl.isNotBlank()
            ) {
                AppDbProviders.get().bookSourceDao.insert(bookSource)
                okSources.add(bookSource)
            }
        }
        return ReturnData().setData(okSources)
    }

    suspend fun getSource(parameters: Map<String, List<String>>): ReturnData {
        val url = parameters["url"]?.firstOrNull()
        val returnData = ReturnData()
        if (url.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url不能为空，请指定源地址")
        }
        val bookSource = AppDbProviders.get().bookSourceDao.getBookSource(url)
            ?: return returnData.setErrorMsg("未找到源，请检查书源地址")
        return returnData.setData(bookSource)
    }

    suspend fun deleteSources(postData: String?): ReturnData {
        kotlin.runCatching {
            GSON.fromJsonArray<BookSource>(postData).getOrThrow().let {
                SourceHelp.deleteBookSources(it)
            }
        }.onFailure {
            return ReturnData().setErrorMsg(it.message ?: "数据格式错误")
        }
        return ReturnData().setData("已执行"/*okSources*/)
    }

    suspend fun exploreKinds(parameters: Map<String, List<String>>): ReturnData {
        val url = parameters["url"]?.firstOrNull()
        val returnData = ReturnData()
        if (url.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url不能为空，请指定源地址")
        }
        val bookSource = AppDbProviders.get().bookSourceDao.getBookSource(url)
            ?: return returnData.setErrorMsg("未找到源，请检查书源地址")
        return kotlin.runCatching {
            val kinds = bookSource.exploreKinds()
            returnData.setData(kinds)
        }.getOrElse {
            returnData.setErrorMsg("解析分类失败: ${it.message}")
        }
    }

    suspend fun exploreBooks(parameters: Map<String, List<String>>): ReturnData {
        val url = parameters["url"]?.firstOrNull()
        val exploreUrl = parameters["exploreUrl"]?.firstOrNull()
        val page = parameters["page"]?.firstOrNull()?.toIntOrNull() ?: 1
        val returnData = ReturnData()
        if (url.isNullOrEmpty() || exploreUrl.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url和exploreUrl不能为空")
        }
        val bookSource = AppDbProviders.get().bookSourceDao.getBookSource(url)
            ?: return returnData.setErrorMsg("未找到源，请检查书源地址")
        return kotlin.runCatching {
            val pageResult = WebBook.getBookListAwait(
                bookSource = bookSource,
                key = exploreUrl,
                page = page,
                isSearch = false,
                pluginFilters = pluginFilterSessionOf(bookSource),
            )
            returnData.setData(pageResult.books.toSearchJson())
        }.getOrElse {
            returnData.setErrorMsg("加载发现书籍失败: ${it.message}")
        }
    }
}

internal fun List<Book>.toSearchJson(): JsonArray = JsonArray(map { book ->
    buildJsonObject {
        put("bookUrl", book.bookUrl)
        put("origin", book.origin)
        put("originName", book.originName)
        put("name", book.name)
        put("author", book.author)
        put("tocUrl", book.tocUrl)
        put("type", book.type)
        put("originOrder", book.originOrder)
        book.kind?.let { put("kind", it) }
        book.coverUrl?.let { put("coverUrl", it) }
        book.intro?.let { put("intro", it) }
        book.wordCount?.let { put("wordCount", it) }
        book.latestChapterTitle?.let { put("latestChapterTitle", it) }
        book.variable?.let { put("variable", it) }
        book.chapterWordCountText?.let { put("chapterWordCountText", it) }
        book.infoHtml?.let { put("infoHtml", it) }
        book.tocHtml?.let { put("tocHtml", it) }
        put("chapterWordCount", book.chapterWordCount)
        put("respondTime", book.respondTime)
        put("time", book.lastCheckTime)
    }
})
