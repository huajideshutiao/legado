package io.legado.app.web.api

import io.legado.app.api.controller.toSearchJson
import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.webBook.SearchModel
import io.legado.app.model.webBook.SearchRequest
import io.legado.app.model.webBook.SearchResults
import io.legado.app.ui.book.search.SearchScope
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.isJson
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * 全网搜索的平台无关处理器 (零 android import)。
 *
 * 出站经注入的 [WsSession]; 平台壳负责帧解码与 30s ping。
 * @param cannotEmptyMsg 由平台壳注入的「不能为空」本地化文案 (原 R.string.cannot_empty)
 *
 * 下沉 commonMain: 依赖 (SearchModel/Book/GSON) 均已下沉; 原 app 端 AppConfig.searchScope
 * (app 专属) 替换为 AppConfigProviders.get().searchScope (shared 跨平台访问器, 值同源)。
 */
class SearchWsHandler(
    private val session: WsSession,
    private val cannotEmptyMsg: String,
) : WsHandler, SearchModel.CallBack, CoroutineScope by MainScope() {

    private val searchModel = SearchModel(this, this)

    private val searchFinish = "Search finish"
    private val roundLock = SynchronizedObject()
    private var currentRound: SearchRequest? = null
    /** 已进入关闭流程: 之后到达的消息不得再开新搜索, 避免旧关闭动作误关新会话。 */
    private var closing = false

    private val messageQueue = Channel<String>(Channel.UNLIMITED)

    init {
        // 单消费者串行处理消息: 轮次设置/取消旧搜索/启动新搜索严格按接收顺序执行。
        launch(IoDispatcher) {
            for (text in messageQueue) {
                handleMessage(text)
            }
        }
    }

    override fun onMessage(text: String) {
        messageQueue.trySend(text)
    }

    private suspend fun handleMessage(text: String) {
        try {
            if (!text.isJson()) {
                markClosing()
                session.send("数据必须为Json格式")
                session.close(searchFinish)
                return
            }
            val searchMap =
                GSON.fromJsonObject<Map<String, String>>(text).getOrNull()
            if (searchMap != null) {
                val key = searchMap["key"]
                if (key.isNullOrBlank()) {
                    markClosing()
                    session.send(cannotEmptyMsg)
                    session.close(searchFinish)
                    return
                }
                val scope = searchMap["scope"]
                val round = SearchRequest(
                    key,
                    emptyList<String?>(),
                    scope?.takeIf { it.isNotBlank() }?.let { SearchScope(it) }
                        ?: SearchScope(AppConfigProviders.get().searchScope),
                )
                val accepted = synchronized(roundLock) {
                    if (closing) {
                        false
                    } else {
                        currentRound = round
                        true
                    }
                }
                if (!accepted) return
                if (!isCurrentRequest(round)) return
                searchModel.cancelSearch()
                searchModel.search(round)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("搜索WS消息处理失败: ${e.message}", e)
        }
    }

    override fun onClose() {
        markClosing()
        messageQueue.close()
        cancel()
        searchModel.close()
    }

    private fun markClosing() {
        synchronized(roundLock) {
            closing = true
            currentRound = null
        }
    }

    override fun onException() {

    }

    override fun isCurrentRequest(request: SearchRequest): Boolean =
        synchronized(roundLock) { currentRound === request }

    override fun onSearchStart(request: SearchRequest) {

    }

    override fun onSearchSuccess(request: SearchRequest, searchBooks: SearchResults) {
        synchronized(roundLock) {
            if (closing || currentRound !== request) return
            session.send(searchBooks.books.toSearchJson().toString())
        }
    }

    override fun onSearchFinish(request: SearchRequest, isEmpty: Boolean, hasMore: Boolean) {
        val shouldClose = synchronized(roundLock) {
            if (currentRound !== request) {
                false
            } else {
                closing = true
                currentRound = null
                true
            }
        }
        if (shouldClose) session.close(searchFinish)
    }

    override fun onSearchCancel(request: SearchRequest?, exception: Throwable?) {
        val shouldClose = synchronized(roundLock) {
            if (request == null || currentRound !== request) {
                false
            } else {
                closing = true
                currentRound = null
                true
            }
        }
        if (shouldClose) session.close(exception?.toString() ?: searchFinish)
    }
}
