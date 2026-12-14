package io.legado.app.ui.book.searchContent

import io.legado.app.data.AppDbProviders
import io.legado.app.data.readSnapshot
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.root.toRouteRef
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.isLocal
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.mainDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书内全文搜索 ViewModel 共享核心 (commonMain)。
 *
 * 对照 app 端 `SearchContentViewModel(app) : BaseViewModel(app)`: 核心搜索逻辑
 * (initBook/searchChapter/searchPosition/getResultAndQueryIndex) 不依赖 Android 专属 API,
 * 可下沉多端复用。DAO 走 [AppDbProviders.get]; 章节正文缓存走 [BookStorageProviders.get]
 * (替代 BookHelp, 重 Android 依赖留 app 端); 正文处理走 [ContentProcessorProviders.get];
 * 简繁转换配置走 [AppConfigProviders.get].chineseConverterType。
 *
 * 简繁转换经 lambda [chineseConverter] 注入 (ChineseUtils 依赖 quick-transfer 库 + 反射,
 * 各端实现不同; 不直接 import 以解耦, 便于单测 stub): 签名 `(type: Int, text: String) -> String`,
 * shared 按 chineseConverterType 分发, 0=不转换原样返回, 1=t2s, 2=s2t。
 *
 * 设计: 组合委托 (BaseViewModel 是 AndroidViewModel 不能继承), 仅注入 [scope] +
 * [chineseConverter] 两个参数, 可变状态字段供宿主直接读写 (Activity 访问模式不变)。
 *
 * @param scope 协程作用域 (Android = viewModelScope / 桌面 = 应用主作用域)
 * @param chineseConverter 章节标题简繁转换, 入参 (type: 0/1/2, text), 返回转换后标题
 */
class SearchContentViewModelShared(
    private val scope: CoroutineScope,
    private val chineseConverter: (type: Int, text: String) -> String,
) {

    /** DAO 容器 (宿主启动时由 app 端注册 AppDbAccessorImpl), 供 [searchAllChapters] 取章节列表。 */
    private val appDb get() = AppDbProviders.get()

    /** AppConfig 容器 (宿主启动时由 app 端注册 WebBookProvidersImpl)。 */
    private val appConfig get() = AppConfigProviders.get()

    var bookUrl: String = ""
        private set

    var book: Book? = null
        private set

    var lastQuery: String = ""

    /**
     * 已缓存章节文件名集合: 只允许主线程写 (ScreenModel 的 onSaveContent 与 initCacheFileNames
     * 均在主线程落数据), IO 线程不直接读它——搜索开始时由调用方拍只读快照交给
     * [searchAllChapters]。
     */
    val cacheChapterNames = hashSetOf<String>()

    var replaceEnabled: Boolean = false

    /**
     * 绑定阅读页的书级会话。搜索使用可写的工作副本，标题简繁转换不改共享目录。
     *
     * @param book 路由传入的当前书籍
     * @param success 初始化成功回调 (对应原 execute.onSuccess, 切到 [mainDispatcher] 回调,
     *   与原 executeContext=Main 一致; 宿主回调内会 touch Compose/View, 必须在主线程)
     */
    fun initBook(success: () -> Unit, book: Book? = null) {
        val bound = book?.let { BookSessionStore.bind(this, it.toRouteRef()) }
        scope.launch {
            this@SearchContentViewModelShared.book = bound?.state?.value?.book?.sessionCopy()
            bookUrl = this@SearchContentViewModelShared.book?.bookUrl.orEmpty()
            // onSuccess 回调: 原 BaseViewModel.execute 的 executeContext 默认 Main,
            // onSuccess 在主线程回调; 此处显式切 mainDispatcher (scope 由宿主注入,
            // SearchContentScreenModel 用 IoDispatcher, 直接回调会在线程池线程 touch
            // Compose 视图 → CalledFromWrongThreadException, 2026-08-14)
            withContext(mainDispatcher) { success.invoke() }
        }
    }

    /**
     * 在指定章节内搜索 query, 返回该章节内所有匹配结果。
     *
     * 对照原 SearchContentViewModel.searchChapter:
     * 1. 取章节正文: `BookHelp.getContent(book, chapter)` →
     *    [BookStorageProviders.get].getContent (跨平台抽象, 行为等价);
     *    正文为空 (未缓存/读不到) 返回空列表, 与原一致。
     * 2. ensureActive: 协程取消检查, 与原一致。
     * 3. 章节标题简繁转换: 原 `ChineseUtils.t2s/s2t(chapter.title)` →
     *    [chineseConverter] lambda 注入, 由宿主实现具体转换;
     *    type=0 (不转换) 时由宿主原样返回, 行为与原 else 分支一致。
     * 4. ensureActive: 协程取消检查, 与原一致。
     * 5. 正文处理: `contentProcessor!!.getContent(book, chapter, content, useReplace = replaceEnabled)`
     *    → [ContentProcessorProviders.get].getContent(book, chapter, content, useReplace)
     *    (WebBookProvidersImpl 委托 `ContentProcessor.get(book).getContent(...)`, 行为等价)。
     * 6. 正则搜索: [searchPosition] + [getResultAndQueryIndex] (纯函数, 直接复用)。
     *
     * @param query 搜索关键词 (子串匹配, 非正则)
     * @param chapter 待搜索章节
     * @return 该章节内所有匹配结果 (空列表表示无匹配或正文为空)
     */
    suspend fun searchChapter(
        query: String,
        chapter: BookChapter
    ): List<SearchResult> {
        val searchResultsWithinChapter: MutableList<SearchResult> = mutableListOf()
        val book = book ?: return searchResultsWithinChapter
        val chapterContent = BookStorageProviders.get().getContent(book, chapter)
            ?: return searchResultsWithinChapter
        currentCoroutineContext().ensureActive()
        chapter.title = chineseConverter(appConfig.chineseConverterType, chapter.title)
        currentCoroutineContext().ensureActive()
        val mContent = ContentProcessorProviders.get().getContent(
            book, chapter, chapterContent, useReplace = replaceEnabled
        ).toString()
        val positions = searchPosition(mContent, query)
        positions.forEachIndexed { index, position ->
            currentCoroutineContext().ensureActive()
            val construct = getResultAndQueryIndex(mContent, position, query)
            val result = SearchResult(
                resultCountWithinChapter = index,
                resultText = construct.second,
                chapterTitle = chapter.title,
                query = query,
                chapterIndex = chapter.index,
                queryIndexInResult = construct.first,
                queryIndexInChapter = position
            )
            searchResultsWithinChapter.add(result)
        }
        return searchResultsWithinChapter
    }

    /**
     * 在所有已缓存章节内搜索 query, 返回所有匹配结果。
     *
     * 对照原 SearchContentActivity.startContentSearch 的搜索编排逻辑 (下沉到 shared):
     * 1. 固定本次搜索的完整目录快照，仅读取已缓存的正文。
     * 2. 遍历章节, 跳过未缓存章节 (非本地书且 [cachedChapterNames] 不含章节文件名),
     *    与原 `if (isLocalBook || viewModel.cacheChapterNames.contains(...))` 一致;
     * 3. 对每个已缓存章节调用 [searchChapter];
     * 4. 结果仅在本次调用的局部列表中累计，并通过 [onResults] 回调通知调用方增量更新 UI;
     * 5. 返回本次搜索的所有结果。
     *
     * UI 状态 (searching 标志 / 空结果提示 / 错误处理) 由调用方管理,
     * 本方法仅负责搜索编排 + 结果累加, 与原 Activity 职责划分一致。
     *
     * 协程取消: 每次循环 [ensureActive] 检查, 与原 `ensureActive()` 一致;
     * 调用方取消协程即可中止整个搜索流程。
     *
     * 线程: 本方法在调用方线程 (IO) 跑逐章读文件 + 子串匹配; [onResults] 每批经
     * `withContext(mainDispatcher)` 投回主线程, 对照原版 `SearchContentActivity:210-214` 的
     * `binding.tvCurrentSearchInfo.post { adapter.addItems(results) }` —— 原版就是「IO 干活 +
     * 主线程改 UI 数据源」两份列表, 下沉时压成了一份 Compose 快照列表又留在 IO 直写,
     * 导致 LazyList 测量期 itemCount 与实际 size 撕裂 (IndexOutOfBoundsException 闪退)。
     *
     * @param query 搜索关键词 (子串匹配, 非正则)
     * @param cachedChapterNames 已缓存章节文件名集合。由调用方在主线程从 [cacheChapterNames]
     *   拍的只读快照传入: 该集合主线程 (SAVE_CONTENT 事件) 会写、本方法在 IO 线程逐章读,
     *   裸 HashSet 跨线程读写会丢条目/读到扩容中的坏桶 (原版同样裸, 属缺陷不复制)。
     * @param onResults 每章搜索完成回调 (该章非空结果、本次搜索累计命中数), 供 UI 增量更新;
     *   **在主线程调用**, 默认 no-op, 调用方可不传
     * @return 本次搜索所有章节的结果总和
     */
    suspend fun searchAllChapters(
        query: String,
        cachedChapterNames: Set<String>,
        onResults: suspend (results: List<SearchResult>, totalCount: Int) -> Unit = { _, _ -> }
    ): List<SearchResult> {
        val session = BookSessionStore.current(this)?.state?.value
        val book = session?.book?.sessionCopy() ?: book ?: return emptyList()
        this.book = book
        bookUrl = book.bookUrl
        val allResults = mutableListOf<SearchResult>()
        val isLocalBook = book.isLocal
        val chapters = session?.chapters?.takeIf { it.isNotEmpty() }?.map { it.copy() }
            ?: appDb.readSnapshot {
                if (bookDao.getBook(book.bookUrl)?.origin == book.origin) {
                    bookChapterDao.getChapterList(book.bookUrl)
                } else emptyList()
            }
        chapters.forEach { chapter ->
            currentCoroutineContext().ensureActive()
            val results = if (isLocalBook || cachedChapterNames.contains(chapter.getFileName())) {
                searchChapter(query, chapter)
            } else {
                emptyList()
            }
            currentCoroutineContext().ensureActive()
            if (results.isNotEmpty()) {
                allResults.addAll(results)
                withContext(mainDispatcher) { onResults(results, allResults.size) }
            }
        }
        return allResults
    }

    /**
     * 在 content 中查找 pattern 所有出现位置 (子串匹配, 非正则)。
     *
     * 对照原 SearchContentViewModel.searchPosition: 纯函数, 直接复用。
     * 每次循环 ensureActive 检查协程取消 (与原一致)。
     */
    private suspend fun searchPosition(content: String, pattern: String): List<Int> {
        val position: MutableList<Int> = mutableListOf()
        var index = content.indexOf(pattern)
        while (index >= 0) {
            currentCoroutineContext().ensureActive()
            position.add(index)
            index = content.indexOf(pattern, index + pattern.length)
        }
        return position
    }

    /**
     * 截取 queryIndexInContent 周围 length 个字符作为搜索结果展示文本,
     * 并返回 (queryIndexInResult, resultText)。
     *
     * 对照原 SearchContentViewModel.getResultAndQueryIndex: 纯函数, 直接复用。
     * 左右各移动 length (=20) 个字符, 越界自动夹到 0/content.length。
     */
    private fun getResultAndQueryIndex(
        content: String,
        queryIndexInContent: Int,
        query: String
    ): Pair<Int, String> {
        // 左右移动20个字符，构建关键词周边文字，在搜索结果里显示
        // 判断段落，只在关键词所在段落内分割
        // 利用标点符号分割完整的句
        // length和设置结合，自由调整周边文字长度
        val length = 20
        var po1 = queryIndexInContent - length
        var po2 = queryIndexInContent + query.length + length
        if (po1 < 0) {
            po1 = 0
        }
        if (po2 > content.length) {
            po2 = content.length
        }
        val queryIndexInResult = queryIndexInContent - po1
        val newText = content.substring(po1, po2)
        return queryIndexInResult to newText
    }

}
