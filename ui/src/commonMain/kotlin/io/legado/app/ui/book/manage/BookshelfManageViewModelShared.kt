package io.legado.app.ui.book.manage

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.canDeleteLocalSourceFile
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeType
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.toast.Toasters
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.manage.BookshelfManagePlatformProviders.get
import io.legado.app.ui.compose.platform.syncGetString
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
 * 平台专属逻辑经 [BookshelfManagePlatform] 注入: BookHelp.getChapterFiles、
 * FileBook.deleteBook (DocumentFile/ContentResolver) 留 app 端, 本地书删除经
 * deleteLocalBook 委托。
 *
 * 状态桥接: batchChangeSourceState/Process → StateFlow, upAdapter → SharedFlow (事件语义);
 * app 端 VM 用 viewModelScope.launch { collect { liveData.postValue(it) } } 桥接。
 *
 * 设计: 组合委托 (BaseViewModel 是 AndroidViewModel 不能继承); saveAllUseBookSourceToFile /
 * exportBookshelf 留 app 端 (依赖 context.filesDir + 文件流)。
 *
 * @param scope 协程作用域 (Android = viewModelScope / 桌面 = 应用主作用域)
 * @param platform 平台专属依赖聚合 (Book.migrateTo + BookHelp.getChapterFiles +
 *   FileBook.deleteBook)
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
     * [loadCacheFiles] 完成扫描后按批推送本批已扫描完成的 bookUrl 列表 (任务2: 批量发射,
     * 每批 20 本合并一次, 避免海量书籍逐本发射事件), 对应原版 notifyItemChanged。
     * 用 SharedFlow: 同一批重复推送相同 bookUrl, StateFlow 会去重导致该行不再刷新。
     */
    private val _upAdapter = MutableSharedFlow<List<String>>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val upAdapter: SharedFlow<List<String>> = _upAdapter.asSharedFlow()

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
    private val cacheChapters = hashMapOf<String, HashSet<String>>()
    private val pendingCachedChapters = hashMapOf<String, HashSet<String>>()
    /** 当前一次 loadCacheFiles 请求实际扫描的非本地书 URL 范围。 */
    private var scanningBookUrls: Set<String> = emptySet()
    /** 每次 loadCacheFiles 递增; 旧 Job 即便阻塞读返回后也不能发布结果。 */
    private var scanGeneration: Long = 0
    private val cacheLock = SynchronizedObject()

    /**
     * 将已落盘章节合并进缓存集合。
     *
     * 该书初次扫描还没发布结果时先暂存, 由 [loadCacheFiles] 在扫描完成时一并合并;
     * 扫描已完成则直接加入现有集合。该方法可在 UI 线程调用, 内部短锁保护普通 HashSet。
     */
    fun mergeCachedChapter(bookUrl: String, chapterUrl: String) {
        synchronized(cacheLock) {
            val cached = cacheChapters[bookUrl]
            when {
                cached != null -> cached.add(chapterUrl)
                // 只暂存当前扫描请求范围内、尚未 publish 的书的成功事件;
                // 范围外不建 pending, 下次打开该书分组由磁盘扫描发现, 避免无消费累积。
                bookUrl in scanningBookUrls ->
                    pendingCachedChapters.getOrPut(bookUrl) { hashSetOf() }.add(chapterUrl)
            }
        }
    }

    /** 当前缓存章节数; 初次扫描完成前用已到达的成功事件数先行展示。 */
    fun cacheChapterCount(bookUrl: String): Int? = synchronized(cacheLock) {
        cacheChapters[bookUrl]?.size ?: pendingCachedChapters[bookUrl]?.size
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
     * # 实现细节保持
     *
     * - `appDb.bookDao.delete(*books.toTypedArray())` 先从数据库删除;
     * - 本地书 (isLocal) 清掉路径记忆, 并调 [BookshelfManagePlatform.deleteLocalBook] 清应用
     *   私有的章节缓存与封面; 目录书 (源是整个目录) 与远端引用书 (源在 webDav/http) 绝不动源文件,
     *   其余本地书才按 deleteOriginal 一并删源文件。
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
            appDb.bookDao.delete(*books.toTypedArray())
            books.forEach { book ->
                if (!book.isLocal) return@forEach
                // 路径记忆只关缓存, 不碰文件 (删文件唯一走统一入口)
                LocalBookLocators.get().removeLocalPathCache(book)
                // 批量勾选是整体意图, 执行时逐本过滤: 源不在本机或整本是一个目录的书
                // 只清应用缓存/封面, 绝不把 deleteOriginal=true 传给目录源或远端引用
                val deleteOriginalBook = deleteOriginal && book.canDeleteLocalSourceFile()
                runCatching {
                    platform.deleteLocalBook(book, deleteOriginalBook)
                }.onFailure { e ->
                    reportLocalBookSourceFileDeleteFailure(book, e)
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
     *      * `platform.migrateBook(book, newBook, toc)` 迁移进度/分组/自定义字段
     *        (替代原 `book.migrateTo(newBook, toc)`, 行为等价);
     *      * `book.removeType(BookType.updateError)` 清更新错误标记;
     *      * `appDb.bookDao.insert(newBook)` + `appDb.bookChapterDao.insert(*toc)`;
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
                        platform.migrateBook(book, newBook, toc)
                        book.removeType(BookType.updateError)
                        appDb.bookDao.insert(newBook)
                        appDb.bookChapterDao.insert(*toc.toTypedArray())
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
     *    - 若缓存文件名非空, 取 `appDb.bookChapterDao.getChapterList(bookUrl)` 同步
     *      `book.totalChapterNum`, 遍历章节判断:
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
        // 先在锁内发布本次请求的范围和代次, 再取消旧 Job:
        // 旧 Job 即使阻塞读返回, 也会在发布前看到代次已变而停止。
        val scanToken = synchronized(cacheLock) {
            scanGeneration++
            scanningBookUrls = books.asSequence()
                .filterNot { it.isLocal }
                .map { it.bookUrl }
                .toSet()
            val stalePending = pendingCachedChapters.keys.filter { it !in scanningBookUrls }
            stalePending.forEach { pendingCachedChapters.remove(it) }
            scanGeneration
        }
        loadChapterCoroutine?.cancel()
        loadChapterCoroutine = Coroutine.async(scope = scope) {
            ensureScanRequest(scanToken)
            // 批量发射窗口: 每批 20 本合并 emit 一次, 降低事件量 (任务2)
            val batch = ArrayList<String>(20)
            books.forEach { book ->
                ensureScanRequest(scanToken)
                val shouldScan = synchronized(cacheLock) {
                    !book.isLocal && !cacheChapters.containsKey(book.bookUrl)
                }
                if (shouldScan) {
                    val chapterCaches = hashSetOf<String>()
                    val cacheNames = platform.getChapterFiles(book)
                    // getChapterFiles 是非挂起阻塞读, 返回后 Job 可能已被取消/替换
                    ensureScanRequest(scanToken)
                    if (cacheNames.isNotEmpty()) {
                        appDb.bookChapterDao.getChapterList(book.bookUrl).also {
                            book.totalChapterNum = it.size
                        }.forEach { chapter ->
                            if (cacheNames.contains(chapter.getFileName()) ||
                                chapter.isVolume ||
                                BookHelpShared.hasChapterMediaCache(book, chapter)
                            ) {
                                chapterCaches.add(chapter.url)
                            }
                        }
                    }
                    ensureScanRequest(scanToken)
                    // 范围/代次检查与 cacheChapters 发布在同一短锁内可建立顺序:
                    // 新请求先拿到锁则旧 Job 的 token 必不匹配, 不得写 published marker。
                    val job = currentCoroutineContext()[Job]
                    val published = synchronized(cacheLock) {
                        if (scanToken != scanGeneration || job?.isActive != true) {
                            false
                        } else {
                            // 扫描期间到达的成功事件 (以及并发的旧扫描结果) 不能被本次空/旧结果覆盖
                            cacheChapters[book.bookUrl]?.let { chapterCaches.addAll(it) }
                            pendingCachedChapters.remove(book.bookUrl)?.let { chapterCaches.addAll(it) }
                            cacheChapters[book.bookUrl] = chapterCaches
                            true
                        }
                    }
                    if (!published) {
                        throw CancellationException("缓存扫描请求已被替换")
                    }
                    batch.add(book.bookUrl)
                    if (batch.size >= 20) {
                        ensureScanRequest(scanToken)
                        _upAdapter.tryEmit(batch.toList())
                        batch.clear()
                    }
                }
                ensureScanRequest(scanToken)
            }
            if (batch.isNotEmpty()) {
                ensureScanRequest(scanToken)
                _upAdapter.tryEmit(batch.toList())
            }
        }
    }

    /** 每次阻塞/异步工作返回及发布前复核: 当前 Job 仍活跃且 scan 代次未被新请求替换。 */
    private suspend fun ensureScanRequest(token: Long) {
        currentCoroutineContext().ensureActive()
        val current = synchronized(cacheLock) { token == scanGeneration }
        if (!current) {
            throw CancellationException("缓存扫描请求已被替换")
        }
    }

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

/**
 * 书架管理平台专属依赖聚合接口 (KMP 注入点)。
 *
 * 用一个聚合接口封装所有平台专属依赖, 避免在 [BookshelfManageViewModelShared] 构造函数
 * 列出 5+ 个 lambda 参数 (违反"避免超多继承与参数传递"原则)。
 *
 * 各端实现:
 * - **Android**: `AndroidBookshelfManagePlatform` 包装 `Book.migrateTo` /
 *   `BookHelp.getChapterFiles` / `FileBook.deleteBook`;
 * - **桌面**: `DesktopBookshelfManagePlatform` (BookStorageProviders 取章节文件,
 *   删源文件走 `FileBook.deleteBook`);
 * - **iOS / 鸿蒙**: `NativeBookshelfManagePlatform` (与桌面同一口径: BookStorageProviders 取章节文件,
 *   删源文件走 `FileBook.deleteBook`)。
 *
 * # 为何不扩展既有 Provider 接口
 *
 * - [io.legado.app.help.book.BookHelpAccessor] 仅暴露 saveContent, 不含 getChapterFiles
 *   (BookHelp 重 Android 依赖留 app 端);
 * - [io.legado.app.model.fileBook.FileBookAccessor.deleteBook] 带 deleteOriginal 参数但只删字节,
 *   与书架批量删除要的"先删库再删文件"顺序不同;
 * - 用聚合接口注入只改 BookshelfManageViewModel 一处, 不扩散既有 accessor, 符合
 *   "避免超多 Provider 接口" 原则。
 *
 * 模式参考 [io.legado.app.ui.book.changesource.ChangeBookSourcePlatform]。
 */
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

    /**
     * 删除本地书源文件 (对照 `FileBook.deleteBook(book, deleteOriginal)`)。
     *
     * 各端统一委托 `FileBook.deleteBook(book, deleteOriginal)` —— 删源文件只有这一个入口
     * (清章节缓存 + 删封面 + 按 deleteOriginal 删源文件); iOS/鸿蒙的目录授权由该入口外层的
     * 授权装饰器挂点, 授权失效时抛异常而不是默不作声。
     *
     * @param book 待删除的本地书
     * @param deleteOriginal 是否同时删除源文件 (本地 txt/epub 等场景)
     */
    fun deleteLocalBook(book: Book, deleteOriginal: Boolean)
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
