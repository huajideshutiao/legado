package io.legado.app.model

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.readSnapshot
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.ConcurrentException
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.BookHelpProviders
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isVideo
import io.legado.app.help.casUpdate
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.CompositeCoroutine
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.file.FileDownloaders
import io.legado.app.help.writeTextAtomically
import io.legado.app.model.CacheBookCallbacks.get
import io.legado.app.model.CacheBookShared.cacheBookMap
import io.legado.app.model.CacheBookShared.close
import io.legado.app.model.CacheBookShared.processScope
import io.legado.app.model.CacheBookShared.startProcessJob
import io.legado.app.model.analyzeRule.AnalyzeRuleFactories
import io.legado.app.model.analyzeRule.AnalyzeUrlFactories
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.model.session.sessionKey
import io.legado.app.ui.root.BookContentKey
import io.legado.app.model.video.VideoMediaParser
import io.legado.app.model.webBook.WebBook.getContentAwait
import io.legado.app.model.webBook.WebBook.getBookInfoAwait
import io.legado.app.utils.concurrent.newConcurrentMap
import io.legado.app.utils.concurrent.newConcurrentSet
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.onEachParallel
import io.legado.app.utils.postEvent
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.math.min

/** 线上音视频单章媒体本体已落盘 (UP_DOWNLOAD 载荷): 携带落盘时书籍副本与章址, 供书架管理按实际缓存目录合并。 */
data class MediaCachedChapter(
    val book: Book,
    val chapterUrl: String,
)

/**
 * 跨平台 CacheBook 调度核心 (commonMain): 章节预下载调度。
 *
 * 背景: app 端 CacheBook (object 单例) + CacheBookService (Android Service 前台下载 +
 * 通知栏进度), 桌面端用 DesktopCacheBook (协程模拟 Service) 重复实现; 本类把非平台特有
 * 逻辑下沉供 app/desktop/iOS/鸿蒙复用。
 *
 * 平台差异经 [CacheBookCallback] + [CacheBookCallbacks] 注入:
 * - start/remove/stop (Context.startService) 保留 app 端薄壳 (走 ServiceLaunchers), 不下沉
 * - ReadBook 单例回调 (contentLoadFinish/downloadedChapters/downloadFailChapters) →
 *   callback 抽象; 桌面端 callback 用 postEvent 通知阅读页自行重载
 * - BookHelp (BitmapFactory 等重 Android) → [BookHelpProviders]/[BookStorageProviders];
 *   四端均经 [BookHelpProviders] 接入同一份章节图片下载编排 (app/桌面/iOS/鸿蒙)
 * - appDb/AppConfig → [AppDbProviders.get()]/[AppConfigProviders.get().threadCount]
 *
 * 生命周期: object 单例进程内全局共享; [close] 由宿主 (CacheBookService.onDestroy /
 * 桌面阅读 VM) 调用。
 */
object CacheBookShared {

    /** KMP 互斥锁 (替代 @Synchronized, Native 端 @Synchronized 无效) */
    private val lock = SynchronizedObject()

    /** 目录保障互斥 (对照 app 端 CacheBookService 的实例 mutex, 跨书互斥防并发拉详情/目录) */
    private val tocEnsureMutex = Mutex()

    /**
     * 按 bookUrl 索引的下载模型 map (对照 app 端 CacheBook.cacheBookMap)。
     *
     * 读多写少 (写仅发生在书籍任务建立/移除, 书籍量级) 且调度循环每秒全量遍历:
     * 写侧在 [cacheBookMapRef] 上复制新 map CAS 发布, 读与遍历取当前快照 —— 零锁、
     * 零分配, 快照发布后不再变更, 遍历天然不抛并发修改异常 (对齐原版
     * ConcurrentHashMap 的弱一致迭代语义)。外部调用方仅做 get/isEmpty/keys 只读访问。
     */
    val cacheBookMap: Map<String, CacheBookModelShared>
        get() = cacheBookMapRef.value

    private val cacheBookMapRef = atomic<Map<String, CacheBookModelShared>>(emptyMap())

    /**
     * 工作状态控制 (对照 app 端 CacheBook.workingState)。
     *
     * false 时 [startProcessJob] 内部 [CacheBookModelShared.download] 会被阻塞
     * (在 workingState.first { it } 处等待), 用于目录更新进行中时暂停预下载,
     * 让网络资源优先服务于目录更新 (现在更多网站限制并发)。
     */
    private val workingState = MutableStateFlow(true)

    /**
     * 下载调度全局作用域 (独立于调用方生命周期)。
     *
     * 调度循环运行在本 scope 上: 调用方 (VM/Service/UI) 协程被取消只中断
     * startProcessJob 的 join, 不中断循环本身 —— 宿主 (如 MainViewModel
     * viewModelScope) 销毁时排队书籍仍会处理完并从 map 收敛, 不再残留
     * "运行中" 状态 (原版遗留: 循环随调用方 scope 取消而中断, 管理界面
     * 缓存按钮恒显停止图标)。
     */
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 当前调度循环 job (全局单实例, 替代原 mutex 串行等待) */
    private var processJob: Job? = null

    /** 调度 job 启动互斥 */
    private val processLock = SynchronizedObject()

    /** 按书址、来源和章址统计成功数与失败次数，异源试读不消耗下载队列的重试机会。 */
    val successDownloadSet = newConcurrentSet<Pair<BookContentKey, String>>()
    val errorDownloadMap = newConcurrentMap<Pair<BookContentKey, String>, Int>()

    fun failureCount(book: Book, chapter: BookChapter): Int? = errorDownloadMap[book.sessionKey to chapter.url]

    internal fun stopFor(key: BookContentKey) {
        cacheBookMap[key.bookUrl]?.takeIf { it.book.sessionKey == key }?.stop()
    }

    /**
     * 按 bookUrl 获取或创建 [CacheBookModelShared] (对照 app 端 CacheBook.getOrCreate(bookUrl))。
     *
     * 书址不变时来源也可能已切换。按库里的实际来源复用下载模型，本地书无需缓存。
     *
     * @param bookUrl 书籍唯一标识
     * @param expectedOrigin 发起操作时的书籍来源; 必须与最新在架行一致
     * @param textOnly 仅允许主类型为纯文本的书籍进入自动预下载队列; 手动缓存传 false, 不受此限
     * @return 本地书、书籍无书源、不存在、来源不符或自动准入不通过时返回 null
     */
    suspend fun getOrCreate(
        bookUrl: String,
        expectedOrigin: String,
        textOnly: Boolean = false,
    ): CacheBookModelShared? =
        BookSessionStore.withCatalogWrite(bookUrl) {
            val db = AppDbProviders.get()
            val book = db.bookDao.getBook(bookUrl) ?: return@withCatalogWrite null
            if (book.isLocal || book.isNotShelf) return@withCatalogWrite null
            if (book.origin != expectedOrigin) return@withCatalogWrite null
            if (textOnly && (book.type and BookType.allBookType) != BookType.text) {
                return@withCatalogWrite null
            }
            val source = db.bookSourceDao.getBookSource(book.origin) ?: return@withCatalogWrite null
            getOrCreateQueue(source, book)
        }

    /**
     * 入队一段章节的缓存下载 (app 服务 / 桌面与 iOS 鸿蒙启动器的缓存入口共用)。
     *
     * 流程: 取模型 → 目录保障 [CacheBookModelShared.ensureToc] → 章节范围收敛到
     * [Book.lastChapterIndex] → 入队。
     *
     * 目录保障失败时 [CacheBookModelShared.ensureToc] 已自行把该书的下载任务移出, 调用方
     * 只需放弃本次入队。
     *
     * 失败原因对用户可见: 入队失败是用户主动点缓存后能遇到的真实结果 (书源被删、书不在
     * 书架、本地书无需缓存、范围填反), 静默返回会让入口看起来毫无反应。本方法是四端缓存入口的唯一上报点,
     * 提示走 [AppLog] 的 toast 通道, 各端启动器不再重复处理返回值。
     *
     * @param start 起始章节 index (含)
     * @param end 结束章节 index (含); <0 表示下载到最后一章
     * @param expectedOrigin 发起操作时的书籍来源; 必须与最新在架行一致
     * @return false = 这本书已取不到 (不在书架/已删/本地书无需缓存/来源已变/无书源)、目录保障失败或范围无效
     */
    suspend fun enqueueDownload(
        bookUrl: String,
        start: Int,
        end: Int,
        expectedOrigin: String,
    ): Boolean {
        val cacheBook = getOrCreate(bookUrl, expectedOrigin)
        if (cacheBook == null) {
            // 区分取不到的原因: 书不在库、本地书内容即源文件、来源已变、书源被删的处置不同
            val book = AppDbProviders.get().bookDao.getBook(bookUrl)
            val msg = when {
                book == null || book.isNotShelf -> "无法开始缓存: 书籍不在书架"
                book.isLocal -> "无法开始缓存《${book.name}》: 本地书内容即源文件, 无需缓存"
                book.origin != expectedOrigin ->
                    "无法开始缓存《${book.name}》: 书籍来源已变化"
                else -> "无法开始缓存《${book.name}》: 书源已删除或失效"
            }
            AppLog.put(msg, toast = true)
            return false
        }
        postEvent(EventBus.UP_DOWNLOAD, bookUrl)
        if (!cacheBook.ensureToc()) return false
        val book = cacheBook.book
        val actualEnd = if (end < 0) {
            book.lastChapterIndex
        } else {
            min(end, book.lastChapterIndex)
        }
        if (start > actualEnd) {
            cacheBook.finishEnqueue()
            val msg = "缓存范围无效: 起始章节 ${start + 1} 晚于结束章节 ${actualEnd + 1}"
            AppLog.put(msg, toast = true)
            return false
        }
        return cacheBook.addDownload(start, actualEnd)
    }

    /**
     * 创建只供阅读页按需下载正文的模型, 不纳入后台缓存池。
     *
     * 按需正文由调用方的内容任务作用域持有; 书籍切换/页面退出会取消该任务, 模型随后释放。
     * 批量缓存和正式预下载必须经 [getOrCreate] 取得已核验的在架模型。
     */
    fun newReaderModel(bookSource: BookSource, book: Book): CacheBookModelShared =
        CacheBookModelShared(
            bookSource.copy(),
            book.sessionCopy(),
            trackFormalStats = false,
        )

    /** 已核对最新在架行与来源的后台缓存模型，可替换同址旧来源的正式模型。 */
    private fun getOrCreateQueue(bookSource: BookSource, book: Book): CacheBookModelShared {
        var previous: CacheBookModelShared? = null
        val current = synchronized(lock) {
            val old = cacheBookMap[book.bookUrl]
            if (old != null && old.book.origin == book.origin && old.claimQueue(bookSource, book)) {
                old
            } else {
                previous = old
                val model = CacheBookModelShared(bookSource.copy(), book.sessionCopy())
                model.claimQueue(bookSource, book, checkPool = false)
                cacheBookMapRef.casUpdate { it + (book.bookUrl to model) }
                model
            }
        }
        previous?.stop()
        return current
    }

    /** 清空正式下载任务。阅读页的单章任务随正文作用域结束。 */
    fun close() {
        cacheBookMapRef.getAndSet(emptyMap()).values.forEach { it.stop() }
        successDownloadSet.clear()
        errorDownloadMap.clear()
    }

    /** 设置工作状态 (对照 app 端 CacheBook.setWorkingState) */
    fun setWorkingState(value: Boolean) {
        workingState.value = value
    }

    /**
     * 启动下载处理 job, 持续遍历 [cacheBookMap] 处理等待队列
     * (对照 app 端 CacheBook.startProcessJob)。
     *
     * 与 app 端差异 (有意修复): 调度循环不再跑在调用方协程里, 而是由
     * [processScope] 全局单实例持有 —— 调用方取消 (Activity/VM 销毁、服务停止)
     * 只中断本函数的 join 等待, 不中断循环, 排队书籍最终处理完并从 map 移除,
     * 避免残留 "运行中" 状态导致 UI 恒显停止图标。单实例语义与原 mutex 等价
     * (同一时刻至多一个循环), 差异仅是新调用方 join 活跃循环而非排队重跑。
     * flow 循环: 只要 map 非空且协程活跃就持续遍历, 对 [CacheBookModelShared.hasWaitingDownloads]
     * 或 [CacheBookModelShared.isIdle] 的 model 调用 [CacheBookModelShared.download]
     * (后者只会走清理分支把空模型移出 map); 无可处理项时 delay(1000) 避免空转。
     */
    suspend fun startProcessJob() {
        val job = synchronized(processLock) {
            processJob?.takeIf { it.isActive } ?: launchProcessJob().also { processJob = it }
        }
        job.join()
    }

    private fun launchProcessJob(): Job = processScope.launch {
        setWorkingState(true)
        flow {
            while (currentCoroutineContext().isActive && cacheBookMap.isNotEmpty()) {
                var emitted = false

                cacheBookMap.forEach { (_, model) ->
                    if (model.hasWaitingDownloads() || model.isIdle()) {
                        emit(model)
                        emitted = true
                    }
                    workingState.first { it }
                }

                if (!emitted) {
                    delay(1000)
                }
            }
        }.onStart {
            postEvent(EventBus.UP_DOWNLOAD_STATE, "")
        }.onEachParallel(min(AppConfigProviders.get().threadCount, AppConst.MAX_THREAD)) {
            coroutineScope {
                it.download(this, coroutineContext.minusKey(Job))
            }
        }.onCompletion {
            postEvent(EventBus.UP_DOWNLOAD_STATE, "")
        }.collect()
    }


    /** 下载摘要文案 (对照 app 端 CacheBook.downloadSummary) */
    val downloadSummary: String
        get() {
            return "正在下载:${onDownloadCount}|等待中:${waitCount}|失败:${errorDownloadMap.count()}|成功:${successDownloadSet.size}"
        }

    /**
     * 供通知进度条使用的 (已完成, 总数). (对照 app 端 CacheBook.downloadProgress)
     * 总数 = 成功 + 失败 + 下载中 + 等待中, 会随排队动态增长, 已完成随之逼近总数。
     */
    val downloadProgress: Pair<Int, Int>
        get() {
            val done = successDownloadSet.size + errorDownloadMap.size
            return done to (done + onDownloadCount + waitCount)
        }

    /** 是否有下载任务在跑 (对照 app 端 CacheBook.isRun) */
    val isRun: Boolean
        get() {
            cacheBookMap.forEach {
                if (it.value.isRun()) {
                    return true
                }
            }
            return false
        }

    private val waitCount: Int
        get() {
            var count = 0
            cacheBookMap.forEach {
                count += it.value.waitCount
            }
            return count
        }

    val onDownloadCount: Int
        get() {
            var count = 0
            cacheBookMap.forEach {
                count += it.value.onDownloadCount
            }
            return count
        }

    /**
     * 单本书的下载模型 (对照 app 端 CacheBook.CacheBookModel)。
     *
     * 维护:
     * - [waitDownloadSet]: 待下载章节 index 队列 (LRU 去重)
     * - [onDownloadSet]: 正在下载的章节 index 集合
     * - [tasks]: 已启动的下载任务集合 (CompositeCoroutine 管理, stop 时统一取消)
     *
     * 平台差异通过 [CacheBookCallbacks] 注入: app 端桥接 ReadBook 单例,
     * 桌面端用 postEvent 通知阅读页。
     */
    class CacheBookModelShared(
        var bookSource: BookSource,
        var book: Book,
        private val trackFormalStats: Boolean = true,
    ) {

        /** KMP 互斥锁 (替代 @Synchronized, Native 端 @Synchronized 无效) */
        private val lock = SynchronizedObject()

        private val waitDownloadSet = linkedSetOf<Int>()
        private val onDownloadSet = linkedSetOf<Int>()
        private val batchDownloadSet = mutableSetOf<Int>()
        private val tasks = CompositeCoroutine()
        /** 在途目录补载作用域 Job 集合 (锁保护): stop() 锁内取出并在锁外取消。 */
        private val tocJobs = mutableSetOf<Job>()
        private var isStopped = false
        private var isLoading = false
        private var queueClaims = 0

        /**
         * 内存目录快照, 供下载时取下一章地址 (部分书源依赖 nextChapterUrl)。
         *
         * 阅读页注入已加载的目录，整本缓存由 [ensureToc] 同步书籍和目录。
         */
        var chapterList: List<BookChapter>? = null

        val waitCount get() = waitDownloadSet.size
        val onDownloadCount get() = onDownloadSet.size

        private fun isRunningLocked(): Boolean =
            waitDownloadSet.isNotEmpty() || onDownloadSet.isNotEmpty() ||
                isLoading || queueClaims > 0

        private fun canEvictLocked(): Boolean =
            !isLoading && queueClaims == 0 && waitDownloadSet.isEmpty() &&
                onDownloadSet.isEmpty()

        private fun removeFromPoolLocked() {
            cacheBookMapRef.casUpdate { cur ->
                if (cur[book.bookUrl] === this) cur - book.bookUrl else cur
            }
        }

        private fun releaseQueueClaimLocked() {
            if (queueClaims > 0) queueClaims--
        }

        /**
         * 原子建立入队占用: 取到已有模型或创建新模型后、调用方开始入队前,
         * 模型不能被并发清理移出池。
         */
        internal fun claimQueue(
            source: BookSource,
            sourceBook: Book,
            checkPool: Boolean = true,
        ): Boolean = synchronized(lock) {
            if (isStopped || (checkPool && cacheBookMap[book.bookUrl] !== this)) {
                return@synchronized false
            }
            bookSource = source.copy()
            book = sourceBook.sessionCopy()
            queueClaims++
            true
        }

        /**
         * 未真正进入 [addDownload] 的入队失败路径释放占用并收敛空模型。
         *
         * 调用方必须仅在尚未进入 [addDownload] 的分支调用；[addDownload] 自己释放占用，
         * 不得与本方法重复调用。
         */
        fun finishEnqueue() {
            val notify = synchronized(lock) {
                releaseQueueClaimLocked()
                isLoading = false
                if (canEvictLocked()) removeFromPoolLocked()
                !isStopped
            }
            if (notify) postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
        }

        fun isRun(): Boolean = synchronized(lock) {
            return isRunningLocked()
        }

        fun isStop(): Boolean = synchronized(lock) {
            return isStopped || !isRunningLocked()
        }

        fun isLoading(): Boolean = synchronized(lock) {
            return isLoading
        }

        fun hasWaitingDownloads(): Boolean = synchronized(lock) {
            return !isLoading && waitDownloadSet.isNotEmpty()
        }

        /**
         * 无待下载项、无在途任务、无待重试且无入队占用 —— 与 [download] 内移除空模型
         * 的条件一致 (锁不可重入, 那处无法直接调本方法); 调度循环据此清理空模型。
         */
        fun isIdle(): Boolean = synchronized(lock) {
            return canEvictLocked()
        }

        fun setLoading(loading: Boolean) = synchronized(lock) {
            isLoading = loading
        }

        /**
         * 缓存前的目录保障 (对照 app 端 CacheBookService.addDownloadData 的目录为空分支):
         * 章节为空时先拉详情页补全目录地址, 再经 [BookChapterLoader.fetchCatalog] 取目录;
         * 只在库目录仍为空时由 [BookChapterLoader.commit] 统一提交 (onlyIfEmpty),
         * 不覆盖等待期间其他流程已写入的目录/元数据。
         *
         * 失败时本方法自行收尾 ([failToc]): 复位加载中标记并把模型移出下载池, 各端调用点
         * 只需放弃本次入队; 外部取消先收尾再原样重抛, 模型 stop()/close() 触发的取消由
         * 该次停止自行发出最终事件并返回 false。停止会取消进入不可取消提交段前的
         * 目录补载; 进入不可取消提交段后仍会继续提交 (即使随后仍在等待阅读器门禁、
         * Room 事务尚未开始)。
         *
         * @return false=拉取失败、已停止或已被移出下载池
         */
        suspend fun ensureToc(): Boolean {
            return try {
                coroutineScope {
                    val scopeJob = coroutineContext.job
                    synchronized(lock) {
                        if (isStopped || cacheBookMap[book.bookUrl] !== this@CacheBookModelShared) {
                            return@coroutineScope false
                        }
                        isLoading = true
                        tocJobs.add(scopeJob)
                    }
                    try {
                        ensureTocBody()
                    } finally {
                        synchronized(lock) {
                            tocJobs.remove(scopeJob)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (synchronized(lock) { isStopped }) {
                    if (currentCoroutineContext().isActive) return false
                } else {
                    failToc()
                }
                throw e
            } catch (e: Throwable) {
                failToc()
                throw e
            }
        }

        private suspend fun ensureTocBody(): Boolean {
            val original = book.sessionCopy()
            // null 表示请求的归属已失效，不能再用原来源补载。
            suspend fun useStoredCatalog(): Boolean? = AppDbProviders.get().readSnapshot {
                val stored = bookDao.getBook(original.bookUrl)
                if (stored == null || stored.isNotShelf || stored.origin != original.origin) return@readSnapshot null
                val chapters = bookChapterDao.getChapterList(stored.bookUrl)
                if (chapters.isEmpty()) return@readSnapshot false
                book = stored.apply { totalChapterNum = chapters.size }
                chapterList = chapters
                true
            }
            if (useStoredCatalog() ?: return failToc()) return true
            tocEnsureMutex.withLock {
                if (useStoredCatalog() ?: return failToc()) return true
                val name = original.name
                val source = bookSource
                val candidate = original.sessionCopy()
                val updateInfo = candidate.tocUrl.isEmpty()
                var fetchingToc = false
                val toc = try {
                    if (updateInfo) getBookInfoAwait(source, candidate)
                    fetchingToc = true
                    BookChapterLoader.fetchCatalog(candidate, source)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    AppDbProviders.get().bookDao.updateLastCheckTime(
                        original.bookUrl, original.origin, systemCurrentTimeMillis(), clearCount = fetchingToc,
                    )
                    val stage = if (fetchingToc) "目录" else "详情页"
                    AppLog.put("《$name》目录为空且加载${stage}失败\n${e.message}", e, false)
                    return failToc()
                }
                currentCoroutineContext().ensureActive()
                try {
                    val committed = BookChapterLoader.commit(
                        oldBook = original,
                        book = candidate,
                        chapters = toc,
                        updateInfo = updateInfo,
                        source = source,
                        onlyIfEmpty = true,
                    )
                    book = committed.book.sessionCopy()
                    chapterList = committed.chapterList.map { it.copy() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.put("《$name》目录为空且提交目录失败\n${e.message}", e, false)
                    return failToc()
                }
            }
            return true
        }

        /**
         * 目录保障失败收尾: 清空队列、复位加载中标记并把本模型移出下载池。
         *
         * 收尾只能放在共享层: 模型带着 isLoading 留在池里既不可处理 (调度循环只挑
         * [hasWaitingDownloads] / [isIdle] 的模型), 又不被清理 ([isIdle] 判 false),
         * 缓存状态与托盘/通知因此永不消失, 调度循环还会每秒空转。
         */
        private fun failToc(): Boolean {
            stop()
            return false
        }

        fun stop() {
            val jobs = synchronized(lock) {
                if (isStopped) return
                isStopped = true
                waitDownloadSet.clear()
                onDownloadSet.clear()
                batchDownloadSet.clear()
                isLoading = false
                queueClaims = 0
                removeFromPoolLocked()
                tocJobs.toList().also { tocJobs.clear() }
            }
            tasks.clear()
            jobs.forEach { it.cancel() }
            postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
        }

        /**
         * 添加下载范围 (对照 app 端 CacheBookModel.addDownload)。
         *
         * @param start 起始章节 index (含)
         * @param end 结束章节 index (含); 注意: 与 app 端一致, 本方法不做 clamp -
         *           缓存入口的范围收敛由 [CacheBookShared.enqueueDownload] 负责, 阅读页
         *           预下载由调用方自行收敛 (对照原版 CacheBookModel.addDownload)。
         */
        fun addDownload(start: Int, end: Int): Boolean {
            val added = synchronized(lock) {
                releaseQueueClaimLocked()
                if (start > end || isStopped) {
                    isLoading = false
                    if (canEvictLocked()) removeFromPoolLocked()
                    return@synchronized false
                }
                if (cacheBookMap[book.bookUrl] !== this) {
                    isLoading = false
                    if (canEvictLocked()) removeFromPoolLocked()
                    return@synchronized false
                }
                for (i in start..end) {
                    batchDownloadSet.add(i)
                    if (!onDownloadSet.contains(i)) {
                        waitDownloadSet.add(i)
                    }
                }
                isLoading = false
                true
            }
            if (added) postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
            return added
        }

        /** 结算成功统计并释放单章占用与批量归属；完成回调据此只做空闲模型清理。 */
        private fun onSuccessLocked(chapter: BookChapter) {
            onDownloadSet.remove(chapter.index)
            batchDownloadSet.remove(chapter.index)
            if (trackFormalStats && !isStopped) {
                val key = book.sessionKey to chapter.url
                successDownloadSet.add(key)
                errorDownloadMap.remove(key)
            }
        }

        private fun onSuccess(chapter: BookChapter) = synchronized(lock) {
            onSuccessLocked(chapter)
        }

        private fun recordFailure(chapter: BookChapter, error: Throwable): Int {
            if (!trackFormalStats) return 0
            val key = book.sessionKey to chapter.url
            val failures = errorDownloadMap[key] ?: 0
            if (error is ConcurrentException) return failures
            errorDownloadMap[key] = failures + 1
            return failures + 1
        }

        private fun onPreError(chapter: BookChapter, error: Throwable) = synchronized(lock) {
            if (isStopped) return@synchronized
            // 重试延迟期间保持 onDownloadSet 占用，由 onPostError 或任务完成收尾释放
            recordFailure(chapter, error)
        }

        private fun onPostError(chapter: BookChapter, error: Throwable) = synchronized(lock) {
            if (isStopped) return@synchronized
            onDownloadSet.remove(chapter.index)
            //重试3次
            if ((failureCount(book, chapter) ?: 0) < 3) {
                if (chapter.index in batchDownloadSet) waitDownloadSet.add(chapter.index)
            } else {
                batchDownloadSet.remove(chapter.index)
                AppLog.put(
                    "下载${book.name}-${chapter.title}失败\n${error.message}",
                    error
                )
            }
        }

        private fun onError(chapter: BookChapter, error: Throwable) = synchronized(lock) {
            if (isStopped) return@synchronized
            val failures = recordFailure(chapter, error)
            onDownloadSet.remove(chapter.index)
            if (trackFormalStats && chapter.index in batchDownloadSet) {
                if (failures < 3) {
                    waitDownloadSet.add(chapter.index)
                } else {
                    batchDownloadSet.remove(chapter.index)
                }
            }
            if (trackFormalStats && failures >= 3) {
                AppLog.put(
                    "下载${book.name}-${chapter.title}失败\n${error.message}",
                    error
                )
            }
        }

        /**
         * 任务真实完成收尾：已结算任务已在结算时释放占用，这里只清理空闲模型；
         * 未结算（取消）时释放单章占用，只有仍在池中且属于批量的章节才回队并保留批量归属，
         * 否则一并清掉批量归属，并在同一锁内清理空闲模型。
         *
         * @return 收尾时模型是否已停止; stop() 已自行发出最终事件, 调用方据此避免重复发送。
         */
        private fun onTaskFinished(index: Int, settled: Boolean): Boolean = synchronized(lock) {
            val stopped = isStopped
            if (!settled) {
                onDownloadSet.remove(index)
                if (index in batchDownloadSet) {
                    if (!stopped && cacheBookMap[book.bookUrl] === this) {
                        waitDownloadSet.add(index)
                    } else {
                        batchDownloadSet.remove(index)
                    }
                }
            }
            if (canEvictLocked()) removeFromPoolLocked()
            stopped
        }

        private fun onDirectCancel(index: Int) = synchronized(lock) {
            onDownloadSet.remove(index)
            if (index in batchDownloadSet && !isStopped) waitDownloadSet.add(index)
        }

        /**
         * 从待下载列表内取第一条下载 (对照 app 端 CacheBookModel.download)。
         *
         * 流程:
         * 1. 锁内取 waitDownloadSet 第一条并直接预占进 onDownloadSet, 保证任意时刻 index
         *    至少在一个集合中 (等价原版单 @Synchronized 块语义, isRun/isStop/完成收尾不会误判)
         * 2. 锁外查 DB chapter (suspend 不能进锁); 查不到/被 stop/isVolume 则加锁回滚预占
         * 3. 已缓存 (BookStorage.hasContent): 重新加载内容并 saveImages 刷新图片缓存
         *    (四端均走 [BookHelpProviders] 的同一份编排)
         * 4. 未缓存: getContentAwait + saveImages, 成功后通过
         *    [CacheBookCallback.onContentLoadFinish] 通知阅读流
         * 5. 任务一律 LAZY 构造 (锁内构造不执行), 完成处理绑定与 start() 在锁外:
         *    atomicfu 锁非重入, 避免快速完成的任务同步回调完成处理重入自死锁
         *
         * @param scope 协程作用域 (Coroutine.async 用)
         * @param context 协程上下文 (Coroutine.async 用, 与 app 端一致)
         */
        suspend fun download(scope: CoroutineScope, context: CoroutineContext) {
            // 锁内: 取 chapterIndex 并直接预占进 onDownloadSet (中间窗口 index 不落空)
            val chapterIndex = synchronized(lock) {
                val idx = waitDownloadSet.firstOrNull()
                if (idx == null) {
                    if (canEvictLocked()) removeFromPoolLocked()
                    return
                }
                if (onDownloadSet.contains(idx)) {
                    waitDownloadSet.remove(idx)
                    return
                }
                waitDownloadSet.remove(idx)
                onDownloadSet.add(idx)
                idx
            }
            // 批量队列只读同源在架目录，当前章和下一章来自同一份快照。
            val chapters = try {
                val key = book.sessionKey
                AppDbProviders.get().bookChapterDao.getShelfChapters(
                    key.bookUrl, key.origin, chapterIndex, chapterIndex + 1,
                )
            } catch (e: Throwable) {
                if (e !is CancellationException) {
                    synchronized(lock) { batchDownloadSet.remove(chapterIndex) }
                }
                val stopped = onTaskFinished(chapterIndex, settled = false)
                if (!stopped) postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
                throw e
            }
            val chapter = chapters.firstOrNull { it.index == chapterIndex }
            if (chapter == null) {
                synchronized(lock) { batchDownloadSet.remove(chapterIndex) }
                if (!onTaskFinished(chapterIndex, settled = false)) {
                    postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
                }
                return
            }
            var settled = false
            // 锁内: 状态检查 + LAZY 任务构造; 完成处理和 start() 必须在锁外 (见 KDoc 第 5 条)
            val pair: Pair<Coroutine<*>?, Book> = synchronized(lock) {
                if (isStopped) {
                    // DB 查询窗口内被 stop(): 回滚预占, 不启动任务 (等价原版 stop 先于 download)
                    onDownloadSet.remove(chapterIndex)
                    return
                }
                val taskBook = book.sessionCopy()
                val taskSource = bookSource.copy()
                if (chapter.isVolume) {
                    /** 卷章节无正文，直接清理计数并计入成功统计 */
                    onSuccessLocked(chapter)
                    return@synchronized Pair<Coroutine<*>?, Book>(null, taskBook)
                }
                val bookHelp = BookHelpProviders.get()
                val task: Coroutine<*> = if (BookHelpShared.isChapterMediaBook(taskBook)) {
                    // 线上音视频书: 手动缓存的正文就是要播的媒体本体, 不走正文缓存链
                    Coroutine.async(
                        scope,
                        context,
                        start = CoroutineStart.LAZY,
                        executeContext = context
                    ) {
                        cacheMediaChapter(taskBook, taskSource, chapter)
                    }.onSuccess {
                        onSuccess(chapter)
                        settled = true
                        // 媒体本体已落盘才计入书架缓存计数 (无本体/仅歌词/M3U8 清单不加)
                        if (BookHelpShared.hasChapterMediaCache(taskBook, chapter)) {
                            postEvent(
                                EventBus.UP_DOWNLOAD,
                                MediaCachedChapter(taskBook, chapter.url),
                            )
                        }
                    }.onError {
                        onPreError(chapter, it)
                        //出现错误等待一秒后重新加入待下载列表
                        delay(1000)
                        onPostError(chapter, it)
                        settled = true
                    }.also {
                        tasks.add(it)
                    }
                } else if (BookStorageProviders.get().hasContent(taskBook, chapter)) {
                    Coroutine.async(
                        scope,
                        context,
                        start = CoroutineStart.LAZY,
                        executeContext = context
                    ) {
                        bookHelp.getContent(taskBook, chapter)?.let {
                            bookHelp.saveImages(taskSource, taskBook, chapter, it, 1)
                        }
                    }.onSuccess {
                        onSuccess(chapter)
                        settled = true
                    }.onError {
                        onPreError(chapter, it)
                        //出现错误等待一秒后重新加入待下载列表
                        delay(1000)
                        onPostError(chapter, it)
                        settled = true
                    }.also {
                        tasks.add(it)
                    }
                } else {
                    val nextChapterUrl = chapters.getOrNull(1)?.url
                    Coroutine.async(
                        scope,
                        context,
                        start = CoroutineStart.LAZY,
                    ) {
                        val content = getContentAwait(taskSource, taskBook, chapter, nextChapterUrl)
                        if (!BookStorageProviders.get().hasContent(taskBook, chapter)) {
                            error("章节正文未写入缓存")
                        }
                        bookHelp.saveImages(taskSource, taskBook, chapter, content, 2)
                        //正文落盘由 getContentAwait 内部完成 (WebBook.getContentAwait needSave=true
                        //默认调 BookHelpProviders.get().saveContent), 与 app 端原版一致,
                        //此处不再重复 saveContent (避免双重落盘)
                        content
                    }.onSuccess { content ->
                        onSuccess(chapter)
                        settled = true
                        downloadFinish(taskBook, chapter, content)
                    }.onError {
                        onPreError(chapter, it)
                        //出现错误等待一秒后重新加入待下载列表
                        delay(1000)
                        onPostError(chapter, it)
                        settled = true
                        downloadFinish(taskBook, chapter, "获取正文失败\n${it.message}")
                    }.also {
                        tasks.add(it)
                    }
                }
                Pair<Coroutine<*>?, Book>(task, taskBook)
            }
            val activeTask = pair.first
            val taskBook = pair.second
            if (activeTask == null) {
                postEvent(EventBus.SAVE_CONTENT, Pair(taskBook, chapter))
                postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
                return
            }
            activeTask.invokeOnCompletion { cause ->
                tasks.delete(activeTask)
                val stopped = onTaskFinished(chapterIndex, settled)
                if (!stopped) postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
            }
            // 锁外绑定完成处理并启动; 若 stop() 在窗口内 tasks.clear() 已取消该 LAZY 任务, start() 为 no-op
            activeTask.start()
        }

        /**
         * 线上音视频书的手动章节缓存: 把播放侧解析出的单体媒体写入章节缓存目录。
         *
         * 只有手动缓存队列会走到这里, 播放链路不调用。媒体地址与请求头沿用播放侧解析结果
         * (视频走 [VideoMediaParser], 音频走 [AnalyzeUrlFactories] + [io.legado.app.model.analyzeRule.AnalyzeUrlCore.resolveMedia]),
         * 只缓存白名单单体媒体: m3u8 清单与取不到后缀的地址不缓存, 直接算本次完成。
         * 已缓存 (正文白名单媒体存在) 不再重下; 歌词按书源 subContent 规则另存同基名 `.lrc`,
         * 取不到不影响媒体缓存结果。
         */
        private suspend fun cacheMediaChapter(
            taskBook: Book,
            taskSource: BookSource,
            chapter: BookChapter,
        ) {
            val storage = BookStorageProviders.get()
            if (storage.hasContent(taskBook, chapter)) return
            // 解析可能改写标题与标题摘要；副本只服务解析，落盘文件名始终取正式目录章。
            val parseChapter = chapter.copy()
            val content = getContentAwait(taskSource, taskBook, parseChapter, needSave = false)
            val (mediaUrl, headers) = resolveMediaRequest(taskBook, taskSource, content, parseChapter) ?: return
            val urlPath = mediaUrl.substringBefore('?').substringBefore('#')
            val suffix = BookHelpShared.mediaCacheSuffix(urlPath.substringAfterLast('.', "")) ?: return
            val downloaded = FileDownloaders.get().download(
                mediaUrl,
                storage.getCacheDirectory(taskBook),
                chapter.getFileName(suffix),
                headers
            )
            if (!downloaded) error("媒体缓存下载失败: ${taskBook.name}-${chapter.title}")
            // 媒体已就位: 取消不得再继续拉歌词
            currentCoroutineContext().ensureActive()
            try {
                cacheLyrics(taskBook, taskSource, chapter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 歌词只是侧车: 普通业务失败不影响媒体本体已缓存的结果;
                // Error 等致命异常不吞, 由调用链正常传播。
                AppLog.put("歌词缓存失败: ${taskBook.name}-${chapter.title}\n${e.message}", e)
            }
        }

        /** 播放侧同一套媒体解析: 视频复用共享解析器, 音频复用书源地址规则。 */
        private suspend fun resolveMediaRequest(
            taskBook: Book,
            taskSource: BookSource,
            content: String,
            parseChapter: BookChapter,
        ): Pair<String, Map<String, String>>? {
            if (content.isBlank()) return null
            if (taskBook.isVideo) {
                return VideoMediaParser.parse(content, taskSource).mediaRequest()
            }
            return AnalyzeUrlFactories.create(
                rawUrl = content,
                source = taskSource,
                ruleData = taskBook,
                chapter = parseChapter,
                coroutineContext = currentCoroutineContext(),
            ).resolveMedia()
        }

        /** 手动缓存时同基名补一份书源歌词 (subContent 规则, 与播放侧同一份规则)。 */
        private suspend fun cacheLyrics(
            taskBook: Book,
            taskSource: BookSource,
            chapter: BookChapter,
        ) {
            val subContent = taskSource.contentRule.subContent
            if (subContent.isNullOrBlank()) return
            val ruleChapter = chapter.copy()
            val rule = AnalyzeRuleFactories.create(taskBook, taskSource).apply {
                coroutineContext = currentCoroutineContext()
                setBaseUrl(ruleChapter.url)
                this.chapter = ruleChapter
            }
            val raw = rule.evalJS(subContent) as? List<*> ?: return
            val lrcText = LrcParser.parse(raw).raw ?: return
            currentCoroutineContext().ensureActive()
            val path = FileUtilsCommon.getPath(
                BookStorageProviders.get().getCacheDirectory(taskBook),
                chapter.getFileName("lrc")
            )
            if (!writeTextAtomically(path, lrcText)) {
                AppLog.put("歌词缓存写入失败: ${taskBook.name}-${chapter.title}\n$path")
            }
        }

        /**
         * 同步等待单章下载 (对照 app 端 CacheBookModel.downloadAwait)。
         *
         * 文本阅读器在缓存未命中时调用，与预下载共用当前正文的下载模型。
         */
        suspend fun downloadAwait(chapter: BookChapter): String {
            val (taskBook, taskSource, nextChapterUrl) = synchronized(lock) {
                releaseQueueClaimLocked()
                onDownloadSet.add(chapter.index)
                waitDownloadSet.remove(chapter.index)
                Triple(
                    book.sessionCopy(),
                    bookSource.copy(),
                    chapterList?.getOrNull(chapter.index + 1)?.url,
                )
            }
            try {
                val content = getContentAwait(taskSource, taskBook, chapter, nextChapterUrl)
                if (BookStorageProviders.get().hasContent(taskBook, chapter)) {
                    onSuccess(chapter)
                } else {
                    onDirectCancel(chapter.index)
                }
                return content
            } catch (e: Exception) {
                if (e is CancellationException) {
                    onDirectCancel(chapter.index)
                    throw e
                }
                onError(chapter, e)
                return "获取正文失败\n${e.message}"
            } finally {
                if (trackFormalStats) postEvent(EventBus.UP_DOWNLOAD, taskBook.bookUrl)
            }
        }

        /**
         * 单章异步下载 (对照 app 端 CacheBookModel.download(scope, chapter, semaphore, resetPageOffset))。
         *
         * 与 [downloadAwait] 区别: 异步启动 (LAZY + semaphore), 不阻塞调用方;
         * app 端阅读流 (ReadBook.preDownload) 用本方法预下载前/后章节。
         *
         * @param semaphore 并发信号量 (app 端 preDownloadSemaphore, 限制预下载并发数)
         * @param resetPageOffset 是否重置页码偏移 (章节内容刷新后由阅读流决定)
         */
        fun download(
            scope: CoroutineScope,
            chapter: BookChapter,
            semaphore: Semaphore?,
            resetPageOffset: Boolean = false
        ) {
            var settled = false
            // 锁内只做集合状态变更 + LAZY 任务构造并交给 tasks; 完成处理与 start() 在锁外,
            // 避免任务快速完成时同步回调重入非重入锁自死锁 (atomicfu Native 端非重入)
            val (task, bookCopy) = synchronized(lock) {
                releaseQueueClaimLocked()
                if (isStopped || onDownloadSet.contains(chapter.index)) {
                    if (canEvictLocked()) removeFromPoolLocked()
                    return
                }
                onDownloadSet.add(chapter.index)
                waitDownloadSet.remove(chapter.index)
                val taskBook = book.sessionCopy()
                val taskSource = bookSource.copy()
                val nextChapterUrl = chapterList?.getOrNull(chapter.index + 1)?.url
                (Coroutine.async(
                    scope,
                    start = CoroutineStart.LAZY,
                    semaphore = semaphore
                ) {
                    getContentAwait(taskSource, taskBook, chapter, nextChapterUrl)
                }.onSuccess { content ->
                    if (BookStorageProviders.get().hasContent(taskBook, chapter)) {
                        onSuccess(chapter)
                    } else {
                        onDirectCancel(chapter.index)
                    }
                    settled = true
                    downloadFinish(taskBook, chapter, content, resetPageOffset)
                }.onError {
                    onError(chapter, it)
                    settled = true
                    downloadFinish(taskBook, chapter, "获取正文失败\n${it.message}", resetPageOffset)
                }.also {
                    tasks.add(it)
                }) to taskBook
            }
            task.invokeOnCompletion { cause ->
                tasks.delete(task)
                val stopped = onTaskFinished(chapter.index, settled)
                if (!settled && cause is CancellationException) {
                    downloadFinish(bookCopy, chapter, "download canceled", resetPageOffset, true)
                }
                if (trackFormalStats && !stopped) postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
            }
            task.start()
        }

        /**
         * 章节下载完成, 通知阅读流重载 (对照 app 端 CacheBookModel.downloadFinish)。
         *
         * 平台差异: app 端调 `ReadBook.contentLoadFinish(book, chapter, content, ...)`
         * (内部检查 `ReadBook.book?.bookUrl == book.bookUrl` 才生效);
         * 桌面端 callback 用 postEvent 通知阅读页 Composable 监听自行重载。
         * 由 [CacheBookCallback.onContentLoadFinish] 实现侧自行判断是否生效。
         */
        private fun downloadFinish(
            taskBook: Book,
            chapter: BookChapter,
            content: String,
            resetPageOffset: Boolean = false,
            canceled: Boolean = false
        ) {
            CacheBookCallbacks.get().onContentLoadFinish(
                taskBook, chapter, content,
                resetPageOffset = resetPageOffset,
                canceled = canceled
            )
        }

    }

}

/**
 * CacheBook 与平台阅读流集成的回调抽象 (shared commonMain)。
 *
 * # 背景
 * app 端 `io.legado.app.model.CacheBook.CacheBookModel` 内部直接引用 `ReadBook` 单例:
 * - `downloadFinish` 调 `ReadBook.contentLoadFinish(book, chapter, content, ...)`
 *   (内部检查当前阅读书 == 下载书才生效)
 * - `downloadAwait` / `download(scope, chapter, ...)` 操作
 *   `ReadBook.downloadedChapters` / `ReadBook.downloadFailChapters`
 *
 * 桌面端无 ReadBook 单例 (ReadBookShared 是 Compose 注入实例, CacheBookShared 不持有引用),
 * 改用 postEvent 通知阅读页 Composable 监听自行重载。
 *
 * 本接口把上述差异抽象出来, 由各端 actual 自行实现注册:
 * - Android: app 端 `CacheBook` 薄壳注册, 桥接到 `ReadBook` 单例
 * - 桌面: `DesktopCacheBook` 薄壳注册, 用 postEvent 通知
 *
 * 模式参考 [io.legado.app.help.book.BookHelpProviders] / [io.legado.app.help.service.ServiceLaunchers]。
 */
interface CacheBookCallback {

    /**
     * 章节正文下载完成, 通知阅读流重载 (对应 app 端 `ReadBook.contentLoadFinish`)。
     *
     * 实现侧自行判断当前阅读书是否匹配:
     * - app 端检查 `ReadBook.book?.bookUrl == book.bookUrl` 才调 contentLoadFinish
     * - 桌面端无 ReadBook 单例, 只用 postEvent(EventBus.UP_DOWNLOAD, bookUrl) 通知阅读页;
     *   SAVE_CONTENT 由真正落盘保存正文的存储端发布
     *
     * @param book 下载完成的书籍
     * @param chapter 下载完成的章节
     * @param content 章节正文 (失败时为错误文案)
     * @param resetPageOffset 是否重置页码偏移 (章节内容刷新后由阅读流决定)
     * @param canceled 是否因取消而结束
     */
    fun onContentLoadFinish(
        book: Book,
        chapter: BookChapter,
        content: String,
        resetPageOffset: Boolean = false,
        canceled: Boolean = false
    ) {
    }
}

/**
 * [CacheBookCallback] 容器 (provider 注入模式)。
 *
 * 宿主启动早期注册一次 (app 端 App.onCreate / 桌面端 desktop main), shared 内通过 [get] 获取。
 * 未注册时调用 [get] 抛 [IllegalStateException]。
 *
 * 模式参考 [io.legado.app.help.book.BookHelpProviders]。
 */
object CacheBookCallbacks {

    @Volatile
    private var impl: CacheBookCallback? = null

    /** 宿主启动早期注册一次 (任何 CacheBookShared 调用之前)。 */
    fun register(impl: CacheBookCallback) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): CacheBookCallback =
        impl ?: error("CacheBookCallbacks not registered; call register() first")

    /** 仅测试场景: 清空注册 (生产代码勿调用)。 */
    fun reset() {
        impl = null
    }
}
