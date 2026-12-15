package io.legado.app.ui.book.manage

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookHelpShared
import io.legado.app.exception.LocalBookSourceFileDeleteException
import io.legado.app.help.book.delBookCore
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeType
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.toast.Toasters
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.manage.BookshelfManagePlatformProviders.get
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.toRouteRef
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 书架管理 ViewModel 共享核心 (commonMain)。
 *
 * 对照 app 端 `BookshelfManageViewModel(app) : BaseViewModel(app)`: 核心批量管理方法
 * (upCanUpdate/updateBook/deleteBook/changeSource/loadCacheFiles) 仅依赖
 * DAO + 协程 + WebBook + BookHelp + Book.migrateTo + FileBook.deleteBook, 可下沉多端复用。
 * DAO/AppConfig 走 [AppDbProviders.get]/[AppConfigProviders.get]; `execute{...}` 链式回调
 * 下沉为直接调 [Coroutine.async], 行为等价。
 *
 * 章节文件列表由 [BookshelfManagePlatform] 提供，删除复用四端下架入口。
 *
 * 状态桥接: batchChangeSourceState/Process → StateFlow, upAdapter → SharedFlow (事件语义);
 * app 端 VM 用 viewModelScope.launch { collect { liveData.postValue(it) } } 桥接。
 *
 * 设计: 组合委托 (BaseViewModel 是 AndroidViewModel 不能继承); saveAllUseBookSourceToFile /
 * exportBookshelf 留 app 端 (依赖 context.filesDir + 文件流)。
 *
 * @param scope 协程作用域 (Android = viewModelScope / 桌面 = 应用主作用域)
 * @param platform 书籍迁移与缓存列表入口。
 */
@Suppress("MemberVisibilityCanBePrivate")
class BookshelfManageViewModelShared(
    private val scope: CoroutineScope,
    private val platform: BookshelfManagePlatform,
) {

    /** DAO 容器 (宿主启动时由 app 端注册 AppDbAccessorImpl)。 */
    private val appDb get() = AppDbProviders.get()

    /** AppConfig 容器 (宿主启动时由 app 端注册 WebBookProvidersImpl)。 */
    private val appConfig get() = AppConfigProviders.get()

    /** 书架分组 ID (Activity 在 onActivityCreated 时设置)。 */
    var groupId: Long = -1L

    /** 书架分组名 (Activity 异步加载, 用作搜索框 hint)。 */
    var groupName: String? = null

    /**
     * 批量换源进行中状态流 (对照原 `batchChangeSourceState: MutableLiveData<Boolean>`)。
     *
     * app 端用 `viewModelScope.launch { collect { batchChangeSourceState.postValue(it) } }` 桥接,
     * Activity `observe { if (it) waitDialog.show else waitDialog.dismiss }` 行为不变。
     */
    private val _batchChangeSourceState = MutableStateFlow(false)
    val batchChangeSourceState: StateFlow<Boolean> = _batchChangeSourceState.asStateFlow()

    /**
     * 批量换源进度文案流 (对照原 `batchChangeSourceProcessLiveData: MutableLiveData<String>`)。
     *
     * 格式 `"<index+1> / <total>"`, app 端桥接到 LiveData 后 Activity observe 显示到 waitDialog。
     */
    private val _batchChangeSourceProcess = MutableStateFlow("")
    val batchChangeSourceProcess: StateFlow<String> = _batchChangeSourceProcess.asStateFlow()

    /**
     * 当前批量换源协程 (对照原 `var batchChangeSourceCoroutine: Coroutine<Unit>?`)。
     *
     * Activity waitDialog.onCancelListener 调 `viewModel.batchChangeSourceCoroutine?.cancel()`
     * 取消换源, 通过 getter 转发。setter 私有: 仅 [changeSource] 内重新赋值。
     */
    var batchChangeSourceCoroutine: Coroutine<Unit>? = null
        private set

    /**
     * 章节缓存列表更新通知流 (对照原 `upAdapterLiveData: MutableLiveData<String>`)。
     *
     * 载荷使用完整 [BookContentKey] 列表: 实际删除缓存后发布失效 key, 批量扫描完成后
     * 按批发布已扫描完成的 key (每批 20 本合并一次, 对应原版 notifyItemChanged)。
     * 用 SharedFlow: 同一批重复推送相同 key, StateFlow 会去重导致该行不再刷新。
     */
    private val _upAdapter = MutableSharedFlow<List<BookContentKey>>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val upAdapter: SharedFlow<List<BookContentKey>> = _upAdapter.asSharedFlow()

    /**
     * 当前缓存加载协程 (对照原 `private var loadChapterCoroutine: Coroutine<Unit>?`)。
     *
     * Activity upBookDataByGroupId 在 books flow collect 时调用 [loadCacheFiles], 每次
     * 先 cancel 旧协程。setter 私有: 仅 [loadCacheFiles] 内重新赋值。
     */
    var loadChapterCoroutine: Coroutine<Unit>? = null
        private set

    /**
     * 每本书已缓存的章节 URL 集合 (对照原 `val cacheChapters = hashMapOf<String, HashSet<String>>()`)。
     *
     * 扫描在 IO 协程执行, 路由成功事件在 UI 线程到达, 所有读写统一走 [cacheLock];
     * 初次扫描尚未发布时, 成功事件先落 [pendingCachedChapters], 扫描完成再合并。
     */
    private val cacheChapters = hashMapOf<BookContentKey, HashSet<String>>()
    private val pendingCachedChapters = hashMapOf<BookContentKey, HashSet<String>>()
    /** 当前一次 loadCacheFiles 请求实际扫描的书籍身份及对应书快照 (用于比较实际缓存目录)。 */
    private var scanningBooks: Map<BookContentKey, Book> = emptyMap()
    private val cacheLock = SynchronizedObject()

    /**
     * 将已落盘章节合并进缓存集合。
     *
     * 只接受当前扫描范围内且与同键扫描对象实际缓存目录一致的书写入结果:
     * 初次扫描未发布时暂存 pending, 已发布则直接加入; 改名后旧目录迟到的
     * 保存事件因目录不同被拒绝。该方法可在 UI 线程调用, 内部短锁保护普通 HashSet。
     */
    fun mergeCachedChapter(book: Book, chapterUrl: String) {
        val key = BookContentKey(book.bookUrl, book.origin)
        synchronized(cacheLock) {
            val scanningBook = scanningBooks[key] ?: return@synchronized
            if (book.name != scanningBook.name &&
                BookHelpShared.shouldUpdateCacheFolder(scanningBook, book)
            ) return@synchronized
            val cached = cacheChapters[key]
            if (cached != null) {
                cached.add(chapterUrl)
            } else {
                // 只暂存当前扫描范围内、尚未 publish 的书的成功事件;
                // 范围外不建 pending, 下次打开该书分组由磁盘扫描发现, 避免无消费累积。
                pendingCachedChapters.getOrPut(key) { hashSetOf() }.add(chapterUrl)
            }
        }
    }

    /** 当前缓存章节数; 初次扫描完成前用已到达的成功事件数先行展示。 */
    fun cacheChapterCount(bookUrl: String, origin: String): Int? {
        val key = BookContentKey(bookUrl, origin)
        return synchronized(cacheLock) {
            cacheChapters[key]?.size ?: pendingCachedChapters[key]?.size
        }
    }

    /**
     * 批量更新书籍 canUpdate 标记, 对应 app 端 `upCanUpdate(books, canUpdate)`。
     *
     * # 实现细节保持
     *
     * - 用 `books[it].copy(canUpdate = canUpdate)` 复制新实例 (与原一致, 不修改入参);
     * - `canUpdate = false` 时 `removeType(BookType.updateError)` 清掉更新错误标记;
     * - `appDb.bookDao.update(*array)` 批量更新。
     *
     * 业务在 IO 跑 (DAO 写入必须 IO)。
     *
     * @param books 待更新的书籍
     * @param canUpdate 是否允许更新
     */
    fun upCanUpdate(books: List<Book>, canUpdate: Boolean) {
        Coroutine.async(scope = scope) {
            val array = Array(books.size) {
                books[it].copy(canUpdate = canUpdate).apply {
                    if (!canUpdate) {
                        removeType(BookType.updateError)
                    }
                }
            }
            appDb.bookDao.update(*array)
        }
    }

    /**
     * 更新书籍, 对应 app 端 `updateBook(vararg book: Book)`。
     *
     * 用于拖排落库 (Activity.persistOrder) / 改分组 (upGroup 回调) / 改分组位掩码等场景,
     * 纯 DAO update, 业务在 IO 跑。
     */
    fun updateBook(vararg book: Book) {
        Coroutine.async(scope = scope) {
            appDb.bookDao.update(*book)
        }
    }

    /**
     * 删除书籍, 对应 app 端 `deleteBook(books, deleteOriginal)`。
     *
     * 每本按确认时的来源下架，只有删除成功后，才按勾选清理允许删除的本地原件。
     *
     * 删源文件失败 (典型是目录授权失效) 必须报出来: 库里已删、文件还在磁盘上, 不说的话
     * 用户只能看到书从书架消失而不知道文件没删。单本失败不阻断其余书 (批量删除)。
     *
     * 业务在 IO 跑 (DAO + 文件 I/O)。
     *
     * @param books 待删除的书籍列表
     * @param deleteOriginal 是否同时删除本地源文件 (本地书场景)
     */
    fun deleteBook(books: List<Book>, deleteOriginal: Boolean = false) {
        Coroutine.async(scope = scope) {
            books.forEach { book ->
                try {
                    book.sessionCopy().delBookCore(deleteOriginal)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    reportBookshelfFailure(book, e, deleting = true)
                }
            }
        }
    }

    /**
     * 批量换源, 对应 app 端 `changeSource(books, source)`。
     *
     * # 实现细节保持
     *
     * 1. 先 cancel 旧 [batchChangeSourceCoroutine];
     * 2. 串行遍历 books:
     *    - 推送进度文案 `"<index+1> / <size>"` (对照原 `batchChangeSourceProcessLiveData.postValue`);
     *    - 本地书跳过 (无源可换);
     *    - 已是该源跳过 (`book.origin == source.bookSourceUrl`);
     *    - `WebBook.preciseSearchAwait` 精确搜索书籍, 失败记录 AppLog 并跳过;
     *    - tocUrl 为空时 `WebBook.getBookInfoAwait` 取详情, 失败记录 AppLog 并跳过;
     *    - `WebBook.getChapterListAwait` 取目录, 失败记录 AppLog 并跳过; 成功则:
     *      * 经 [BookSessionStore.withBook] 取该书会话, 调 `changeSource(source, newBook, toc)`
     *        统一完成迁移、事务落库、转绑与发布, 调用方不再自行整行写/插章节;
     *    - `delay(changeSourceDelay)` 限速 (避免被源封禁, 与原一致)。
     * 3. onStart 推送 batchChangeSourceState=true (Activity 显示 waitDialog);
     *    onFinally 推送 false (Activity 隐藏 waitDialog)。
     *
     * 业务在 IO 跑, onStart/onFinally 回调切到 mainDispatcher (与 BaseViewModel.execute 默认值一致)。
     *
     * @param books 待换源的书籍列表
     * @param source 目标书源
     */
    fun changeSource(books: List<Book>, source: BookSource) {
        batchChangeSourceCoroutine?.cancel()
        batchChangeSourceCoroutine = Coroutine.async(scope = scope) {
            val changeSourceDelay = appConfig.batchChangeSourceDelay * 1000L
            books.forEachIndexed { index, book ->
                _batchChangeSourceProcess.value = "${index + 1} / ${books.size}"
                if (book.isLocal) return@forEachIndexed
                if (book.origin == source.bookSourceUrl) return@forEachIndexed
                val newBook = WebBook.preciseSearchAwait(source, book.name, book.author)
                    .onFailure {
                        AppLog.put("搜索书籍出错\n${it.message}", it, true)
                    }.getOrNull() ?: return@forEachIndexed
                kotlin.runCatching {
                    if (newBook.tocUrl.isEmpty()) {
                        WebBook.getBookInfoAwait(source, newBook)
                    }
                }.onFailure {
                    AppLog.put("获取书籍详情出错\n${it.message}", it, true)
                    return@forEachIndexed
                }
                WebBook.getChapterListAwait(source, newBook)
                    .onFailure {
                        AppLog.put("获取目录出错\n${it.message}", it, true)
                    }.getOrNull()?.let { toc ->
                        BookSessionStore.withBook(book.toRouteRef()) {
                            it.changeSource(source, newBook, toc)
                        }
                    }
                delay(changeSourceDelay)
            }
        }.onStart {
            _batchChangeSourceState.value = true
        }.onFinally {
            _batchChangeSourceState.value = false
        }
    }

    /**
     * 加载书籍缓存文件列表, 对应 app 端 `loadCacheFiles(books)`。
     *
     * # 实现细节保持
     *
     * 1. 先 cancel 旧 [loadChapterCoroutine];
     * 2. 串行遍历 books:
     *    - 本地书跳过 (无章节缓存文件);
     *    - 已缓存过 (cacheChapters.contains) 跳过, 避免重复扫描 (diff: 仅结果集合
     *      变化时发射, 已扫描过的书不会重复推送事件);
     *    - 否则取 [BookshelfManagePlatform.getChapterFiles] (替代原
     *      `BookHelp.getChapterFiles(book)`, 返回已缓存的章节文件名集合);
     *    - 若缓存文件名非空, 读取同书址同来源的正式目录，遍历章节判断:
     *      * `cacheNames.contains(chapter.getFileName())` 文件存在 → 加入 chapterCaches;
     *      * 线上音视频书媒体本体命中缓存白名单后缀 (歌词单独不算) → 加入 chapterCaches;
     *      * `chapter.isVolume` 卷章节 (无正文) → 也视为已缓存 (与原一致);
     *    - 把 chapterCaches 存入 [cacheChapters];
     *    - 每扫描完成 20 本合并推送一次 [_upAdapter] (任务2: 批量发射, 对照原
     *      `upAdapterLiveData.sendValue(book.bookUrl)` 逐本通知, 由宿主端按 bookUrl
     *      per-key 聚合, 单书事件仅触发该书行局部刷新, 不再整页重组);
     *    - `ensureActive()` 检查协程取消 (与原一致)。
     *
     * 业务在 IO 跑。
     *
     * @param books 待扫描缓存的书籍列表
     */
    fun loadCacheFiles(books: List<Book>) {
        startCacheScan(books, emptySet())
    }

    /**
     * 缓存计数失效 (实际删除或缓存目录迁移完成) 后按完整 [BookContentKey] 发布失效,
     * 清除已发布与 pending 计数, 并重扫磁盘真实文件 (确保计数准确且可重新下载)。
     */
    fun reloadCacheFilesAfterInvalidation(books: List<Book>, invalidatedKeys: Set<BookContentKey>) {
        startCacheScan(books, invalidatedKeys)
    }

    private fun startCacheScan(books: List<Book>, invalidatedKeys: Set<BookContentKey>) {
        // 先取消旧 Job 再更新范围/清理状态: 旧 Job 阻塞读返回后根据自身 Job 活跃态
        // 在发布锁内复核, 不依赖代次令牌。
        loadChapterCoroutine?.cancel()
        val scanning = books.asSequence()
            .filterNot { it.isLocal }
            .associate { BookContentKey(it.bookUrl, it.origin) to it }
        val invalidated = invalidatedKeys.toMutableSet()
        synchronized(cacheLock) {
            val previous = scanningBooks
            scanningBooks = scanning
            val scanningKeys = scanning.keys
            // 只保留本次扫描范围的缓存与 pending, 切组回来后不复用无归属旧计数。
            cacheChapters.keys.retainAll(scanningKeys)
            pendingCachedChapters.keys.retainAll(scanningKeys)
            previous.forEach { (key, oldBook) ->
                val newBook = scanning[key] ?: return@forEach
                if (oldBook.name != newBook.name &&
                    BookHelpShared.shouldUpdateCacheFolder(oldBook, newBook)
                ) invalidated.add(key)
            }
            invalidated.forEach { key ->
                cacheChapters.remove(key)
                pendingCachedChapters.remove(key)
            }
        }
        if (invalidated.isNotEmpty()) {
            _upAdapter.tryEmit(invalidated.toList())
        }
        loadChapterCoroutine = Coroutine.async(scope = scope) {
            currentCoroutineContext().ensureActive()
            // 批量发射窗口: 每批 20 本合并 emit 一次, 降低事件量 (任务2)
            val batch = ArrayList<BookContentKey>(20)
            books.forEach { book ->
                currentCoroutineContext().ensureActive()
                val key = BookContentKey(book.bookUrl, book.origin)
                val shouldScan = synchronized(cacheLock) {
                    !book.isLocal && !cacheChapters.containsKey(key)
                }
                if (shouldScan) {
                    val chapterCaches = hashSetOf<String>()
                    val cacheNames = platform.getChapterFiles(book)
                    // getChapterFiles 是非挂起阻塞读, 返回后 Job 可能已被取消
                    currentCoroutineContext().ensureActive()
                    if (cacheNames.isNotEmpty()) {
                        val chapters = appDb.bookChapterDao.getShelfChapters(book.bookUrl, book.origin, 0, Int.MAX_VALUE)
                        currentCoroutineContext().ensureActive()
                        chapters.forEach { chapter ->
                            if (cacheNames.contains(chapter.getFileName()) ||
                                chapter.isVolume ||
                                BookHelpShared.hasChapterMediaCache(book, chapter)
                            ) {
                                chapterCaches.add(chapter.url)
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    // 范围清理与发布在同一短锁内: 旧 Job 已取消时不得写回结果。
                    val job = currentCoroutineContext()[Job]
                    val published = synchronized(cacheLock) {
                        if (job?.isActive != true) {
                            false
                        } else {
                            // 扫描期间到达的成功事件 (以及并发的旧扫描结果) 不能被本次空/旧结果覆盖
                            cacheChapters[key]?.let { chapterCaches.addAll(it) }
                            pendingCachedChapters.remove(key)?.let { chapterCaches.addAll(it) }
                            cacheChapters[key] = chapterCaches
                            true
                        }
                    }
                    if (!published) {
                        currentCoroutineContext().ensureActive()
                        return@async
                    }
                    batch.add(key)
                    if (batch.size >= 20) {
                        currentCoroutineContext().ensureActive()
                        _upAdapter.tryEmit(batch.toList())
                        batch.clear()
                    }
                }
                currentCoroutineContext().ensureActive()
            }
            if (batch.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                _upAdapter.tryEmit(batch.toList())
            }
        }
    }

}

/** 四端共用的书架操作反馈。桌面的日志通道不显示界面提示。 */
fun reportBookshelfFailure(book: Book, e: Throwable, deleting: Boolean) {
    if (e is CancellationException) throw e
    if (e is LocalBookSourceFileDeleteException) {
        reportLocalBookSourceFileDeleteFailure(book, e)
        return
    }
    val action = if (deleting) "删除书籍" else "加入书架"
    val message = "$action《${book.name}》失败\n${e.message.orEmpty()}"
    AppLog.put(message, e)
    Toasters.get().toast(message)
}

/**
 * 删本地书源文件失败的统一反馈: 记日志 + 既有文案提示书名与原因。
 *
 * 删源文件只有统一入口一个 (各端 accessor), 它删不掉时抛异常, 各调用方
 * (书架删除 / 书籍详情页下架) 都经本函数反馈。
 */
fun reportLocalBookSourceFileDeleteFailure(book: Book, e: Throwable) {
    AppLog.put("删除本地书源文件失败\n${book.name}\n${e.message}", e)
    Toasters.get().toast(
        syncGetString("delete_local_book_file_failed", book.name, e.message.orEmpty())
    )
}

/** 书架管理与按网址添加书籍共用的迁移和缓存列表入口。 */
interface BookshelfManagePlatform {

    /**
     * 迁移旧书信息到新书 (对照 `Book.migrateTo(newBook, toc)`)。
     *
     * 默认实现直接调下沉后的 `Book.migrateTo` (BookHelpChapterLocator + ContentProcessorProviders),
     * 各端不必再自写一份 —— 早期各端简化版跳过了标题替换规则, 与原版不一致。
     *
     * @param oldBook 旧书 (取 durChapterIndex/durChapterTitle/durChapterPos/group/order 等)
     * @param newBook 新书 (写入 durChapterIndex/durChapterTitle 等字段后返回)
     * @param toc 新源目录 (定位当前章节用)
     * @return 修改后的 [newBook] (与原 `book.migrateTo(newBook, toc)` 返回值一致)
     */
    fun migrateBook(oldBook: Book, newBook: Book, toc: List<BookChapter>): Book =
        oldBook.migrateTo(newBook, toc)

    /**
     * 列出书籍已缓存的章节文件名集合 (对照 `BookHelp.getChapterFiles(book): HashSet<String>`)。
     *
     * app 端委托 `BookHelp.getChapterFiles(book)` (内部扫描 book_cache/<folder>/ 目录)。
     *
     * @param book 待扫描的书籍
     * @return 已缓存的章节文件名集合 (不含路径, 用于 [BookChapter.getFileName] 比对)
     */
    fun getChapterFiles(book: Book): HashSet<String>
}

/**
 * [BookshelfManagePlatform] 注入容器 (shared commonMain)。
 *
 * 模式参考 [io.legado.app.data.AppDbProviders] /
 * [io.legado.app.ui.book.changesource.ChangeBookSourcePlatformProviders]。
 * 宿主启动早期注册一次 (App.onCreate / desktop main), shared 内通过 [get] 获取。
 * 未注册时调用 [get] 抛 IllegalStateException。
 */
object BookshelfManagePlatformProviders {

    @kotlin.concurrent.Volatile
    private var impl: BookshelfManagePlatform? = null

    /** 宿主启动早期注册一次 (任何 BookshelfManageViewModelShared 实例化之前)。 */
    fun register(impl: BookshelfManagePlatform) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): BookshelfManagePlatform =
        impl ?: error("BookshelfManagePlatformProviders not registered")

    /** 仅测试场景: 清空注册 (生产代码勿调用)。 */
    fun reset() {
        impl = null
    }
}
