package io.legado.app.model

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.math.min

/** 线上音视频单章媒体本体已落盘 (UP_DOWNLOAD 载荷): 书架管理把该章并入该书的已缓存章节集合。 */
data class MediaCachedChapter(
    val bookUrl: String,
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
     * @return 本地书、书籍无书源或不存在时返回 null
     */
    suspend fun getOrCreate(bookUrl: String, expectedOrigin: String? = null): CacheBookModelShared? =
        BookSessionStore.withCatalogWrite(bookUrl) {
            val db = AppDbProviders.get()
            val book = db.bookDao.getBook(bookUrl) ?: return@withCatalogWrite null
            if (book.isLocal || book.isNotShelf) return@withCatalogWrite null
            if (expectedOrigin != null && book.origin != expectedOrigin) return@withCatalogWrite null
            val source = db.bookSourceDao.getBookSource(book.origin) ?: return@withCatalogWrite null
            getOrCreate(source, book, forQueue = true)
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
     * @return false = 这本书已取不到 (不在书架/已删/本地书无需缓存/无书源)、目录保障失败或范围无效
     */
    suspend fun enqueueDownload(bookUrl: String, start: Int, end: Int): Boolean {
        val cacheBook = getOrCreate(bookUrl)
        if (cacheBook == null) {
            // 区分取不到的原因: 书不在库、本地书内容即源文件、书源被删的处置不同
            val book = AppDbProviders.get().bookDao.getBook(bookUrl)
            val msg = when {
                book == null || book.isNotShelf -> "无法开始缓存: 书籍不在书架"
                book.isLocal -> "无法开始缓存《${book.name}》: 本地书内容即源文件, 无需缓存"
                else -> "无法开始缓存《${book.name}》: 书源已删除或失效"
            }
            AppLog.put(msg, toast = true)
            return false
        }
        if (!cacheBook.ensureToc()) return false
        val book = cacheBook.book
        val actualEnd = if (end < 0) {
            book.lastChapterIndex
        } else {
            min(end, book.lastChapterIndex)
        }
        if (start > actualEnd) {
            cacheBook.setLoading(false)
            val msg = "缓存范围无效: 起始章节 ${start + 1} 晚于结束章节 ${actualEnd + 1}"
            AppLog.put(msg, toast = true)
            return false
        }
        return cacheBook.addDownload(start, actualEnd)
    }

    /**
     * 按书源 + 书籍获取或创建 [CacheBookModelShared] (对照 app 端 CacheBook.getOrCreate)。
     *
     * 调用方提供非本地书及其对应书源。
     *
     * @param bookSource 书源 (存在时更新, 书源可能会变化, 必须更新)
     * @param book 书籍
     */
    fun getOrCreate(bookSource: BookSource, book: Book): CacheBookModelShared =
        getOrCreate(bookSource, book, forQueue = false)

    private fun getOrCreate(bookSource: BookSource, book: Book, forQueue: Boolean): CacheBookModelShared {
        val (current, previous) = synchronized(lock) {
            updateBookSource(bookSource)
            val old = cacheBookMap[book.bookUrl]
            if (old != null && old.book.origin == book.origin) {
                old.book = book
                return old
            }
            val model = CacheBookModelShared(bookSource, book)
            // 只有已核对正式记录的下载入口可以替换另一来源的队列。
            if (old != null && !forQueue) return model
            cacheBookMapRef.casUpdate { it + (book.bookUrl to model) }
            model to old
        }
        previous?.stop()
        return current
    }

    /** 同源书源更新 (对照 app 端 CacheBook.updateBookSource) */
    private fun updateBookSource(newBookSource: BookSource) {
        cacheBookMap.forEach {
            val model = it.value
            if (model.bookSource.bookSourceUrl == newBookSource.bookSourceUrl) {
                model.bookSource = newBookSource
            }
        }
    }

    /** 清理所有下载任务 + 清空 map (对照 app 端 CacheBook.close) */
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
                it.download(this, coroutineContext)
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
    class CacheBookModelShared(var bookSource: BookSource, var book: Book) {

        /** KMP 互斥锁 (替代 @Synchronized, Native 端 @Synchronized 无效) */
        private val lock = SynchronizedObject()

        private val waitDownloadSet = linkedSetOf<Int>()
        private val onDownloadSet = linkedSetOf<Int>()
        private val batchDownloadSet = mutableSetOf<Int>()
        private val tasks = CompositeCoroutine()
        private var isStopped = false
        private var retryingCount = 0
        private var isLoading = false

        /**
         * 内存目录快照, 供下载时取下一章地址 (部分书源依赖 nextChapterUrl)。
         *
         * 阅读页注入已加载的目录，整本缓存由 [ensureToc] 同步书籍和目录。
         */
        var chapterList: List<BookChapter>? = null

        val waitCount get() = waitDownloadSet.size
        val onDownloadCount get() = onDownloadSet.size

        init {
            postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
        }

        fun isRun(): Boolean = synchronized(lock) {
            return waitDownloadSet.isNotEmpty() || onDownloadSet.isNotEmpty() || retryingCount > 0 || isLoading
        }

        fun isStop(): Boolean = synchronized(lock) {
            // 内联 isRun() 逻辑, 避免同锁重入 (atomicfu synchronized Native 端可能不可重入)
            val isRunning = waitDownloadSet.isNotEmpty() || onDownloadSet.isNotEmpty() || retryingCount > 0 || isLoading
            return isStopped || !isRunning
        }

        fun isLoading(): Boolean = synchronized(lock) {
            return isLoading
        }

        fun hasWaitingDownloads(): Boolean = synchronized(lock) {
            return !isLoading && waitDownloadSet.isNotEmpty()
        }

        /**
         * 无待下载项、无在途任务、无待重试 —— 与 [download] 内移除空模型的条件一致
         * (锁不可重入, 那处无法直接调本方法); 调度循环据此把空模型取出来走清理分支。
         */
        fun isIdle(): Boolean = synchronized(lock) {
            return !isLoading && waitDownloadSet.isEmpty() &&
                onDownloadSet.isEmpty() && retryingCount == 0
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
         * 只需放弃本次入队; 取消同样先收尾再原样重抛。
         *
         * @return false=拉取失败 (该书的下载任务已在收尾中移除)
         */
        suspend fun ensureToc(): Boolean {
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
            setLoading(true)
            try {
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
            } catch (e: CancellationException) {
                failToc()
                throw e
            } catch (e: Throwable) {
                failToc()
                throw e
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
            synchronized(lock) {
                isStopped = true
                cacheBookMapRef.casUpdate { cur ->
                    if (cur[book.bookUrl] === this) cur - book.bookUrl else cur
                }
                waitDownloadSet.clear()
                batchDownloadSet.clear()
                isLoading = false
                retryingCount = 0
            }
            tasks.clear()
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
        fun addDownload(start: Int, end: Int): Boolean = synchronized(lock) {
            if (isStopped) return@synchronized false
            cacheBookMapRef.casUpdate { cur ->
                if (book.bookUrl in cur) cur else cur + (book.bookUrl to this)
            }
            if (cacheBookMap[book.bookUrl] !== this) return@synchronized false
            for (i in start..end) {
                batchDownloadSet.add(i)
                if (!onDownloadSet.contains(i)) {
                    waitDownloadSet.add(i)
                }
            }
            isLoading = false
            postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
            true
        }

        private fun onSuccess(chapter: BookChapter) = synchronized(lock) {
            onDownloadSet.remove(chapter.index)
            batchDownloadSet.remove(chapter.index)
            val key = book.sessionKey to chapter.url
            successDownloadSet.add(key)
            errorDownloadMap.remove(key)
        }

        private fun recordFailure(chapter: BookChapter, error: Throwable): Int {
            val key = book.sessionKey to chapter.url
            val failures = errorDownloadMap[key] ?: 0
            if (error is ConcurrentException) return failures
            errorDownloadMap[key] = failures + 1
            return failures + 1
        }

        private fun onPreError(chapter: BookChapter, error: Throwable) = synchronized(lock) {
            retryingCount++
            recordFailure(chapter, error)
            onDownloadSet.remove(chapter.index)
        }

        private fun onPostError(chapter: BookChapter, error: Throwable) = synchronized(lock) {
            //重试3次
            if ((failureCount(book, chapter) ?: 0) < 3 && !isStopped) {
                waitDownloadSet.add(chapter.index)
            } else {
                batchDownloadSet.remove(chapter.index)
                AppLog.put(
                    "下载${book.name}-${chapter.title}失败\n${error.message}",
                    error
                )
            }
        }

        private fun onRetryFinished() = synchronized(lock) {
            if (retryingCount > 0) retryingCount--
        }

        private fun onError(chapter: BookChapter, error: Throwable) = synchronized(lock) {
            // 阅读页单章请求没有批量调度器, 失败只记次数, 不留下无人处理的等待任务。
            val failures = recordFailure(chapter, error)
            onDownloadSet.remove(chapter.index)
            if (chapter.index in batchDownloadSet && !isStopped) {
                waitDownloadSet.add(chapter.index)
            }
            if (failures >= 3) {
                AppLog.put(
                    "下载${book.name}-${chapter.title}失败\n${error.message}",
                    error
                )
            }
        }

        private fun onCancel(index: Int) = synchronized(lock) {
            onDownloadSet.remove(index)
            if (!isStopped) waitDownloadSet.add(index)
        }

        private fun onDirectCancel(index: Int) = synchronized(lock) {
            onDownloadSet.remove(index)
            if (index in batchDownloadSet && !isStopped) waitDownloadSet.add(index)
        }

        private fun onFinally() = synchronized(lock) {
            if (waitDownloadSet.isEmpty() && onDownloadSet.isEmpty() && retryingCount == 0) {
                cacheBookMapRef.casUpdate { cur ->
                    if (cur[book.bookUrl] === this) cur - book.bookUrl else cur
                }
            }
            postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
        }

        /**
         * 从待下载列表内取第一条下载 (对照 app 端 CacheBookModel.download)。
         *
         * 流程:
         * 1. 锁内取 waitDownloadSet 第一条并直接预占进 onDownloadSet, 保证任意时刻 index
         *    至少在一个集合中 (等价原版单 @Synchronized 块语义, isRun/isStop/onFinally 不会误判)
         * 2. 锁外查 DB chapter (suspend 不能进锁); 查不到/被 stop/isVolume 则加锁回滚预占
         * 3. 已缓存 (BookStorage.hasContent): 重新加载内容并 saveImages 刷新图片缓存
         *    (四端均走 [BookHelpProviders] 的同一份编排)
         * 4. 未缓存: getContentAwait + saveImages, 成功后通过
         *    [CacheBookCallback.onContentLoadFinish] 通知阅读流
         * 5. 任务一律 LAZY 构造 (锁内构造不执行), start() 在锁外: atomicfu 锁非重入,
         *    持锁 start 时快速完成的任务会同步回调 onSuccess/onFinally 重入自死锁
         *
         * @param scope 协程作用域 (Coroutine.async 用)
         * @param context 协程上下文 (Coroutine.async 用, 与 app 端一致)
         */
        suspend fun download(scope: CoroutineScope, context: CoroutineContext) {
            // 锁内: 取 chapterIndex 并直接预占进 onDownloadSet (中间窗口 index 不落空)
            val chapterIndex = synchronized(lock) {
                val idx = waitDownloadSet.firstOrNull()
                if (idx == null) {
                    if (!isLoading && onDownloadSet.isEmpty() && retryingCount == 0) {
                        cacheBookMapRef.casUpdate { cur ->
                            if (cur[book.bookUrl] === this) cur - book.bookUrl else cur
                        }
                    }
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
            val key = book.sessionKey
            val chapters = AppDbProviders.get().bookChapterDao.getShelfChapters(
                key.bookUrl, key.origin, chapterIndex, chapterIndex + 1,
            )
            val chapter = chapters.firstOrNull { it.index == chapterIndex }
            if (chapter == null) {
                synchronized(lock) {
                    onDownloadSet.remove(chapterIndex)
                    batchDownloadSet.remove(chapterIndex)
                }
                return
            }
            // 锁内: 状态检查 + LAZY 任务构造; start() 必须在锁外 (见 KDoc 第 5 条)
            val task: Coroutine<*> = synchronized(lock) {
                if (isStopped) {
                    // DB 查询窗口内被 stop(): 回滚预占, 不启动任务 (等价原版 stop 先于 download)
                    onDownloadSet.remove(chapterIndex)
                    return
                }
                if (chapter.isVolume) {
                    /** 修正下载计数 */
                    postEvent(EventBus.SAVE_CONTENT, Pair(book, chapter))
                    onDownloadSet.remove(chapterIndex)
                    batchDownloadSet.remove(chapterIndex)
                    return
                }
                val bookHelp = BookHelpProviders.get()
                if (BookHelpShared.isChapterMediaBook(book)) {
                    // 线上音视频书: 手动缓存的正文就是要播的媒体本体, 不走正文缓存链
                    Coroutine.async(
                        scope,
                        context,
                        start = CoroutineStart.LAZY,
                        executeContext = context
                    ) {
                        cacheMediaChapter(chapter)
                    }.onSuccess {
                        onSuccess(chapter)
                        // 媒体本体已落盘才计入书架缓存计数 (无本体/仅歌词/M3U8 清单不加)
                        if (BookHelpShared.hasChapterMediaCache(book, chapter)) {
                            postEvent(EventBus.UP_DOWNLOAD, MediaCachedChapter(book.bookUrl, chapter.url))
                        }
                    }.onError {
                        onPreError(chapter, it)
                        //出现错误等待一秒后重新加入待下载列表
                        try {
                            delay(1000)
                            onPostError(chapter, it)
                        } finally {
                            onRetryFinished()
                        }
                    }.onCancel {
                        onCancel(chapterIndex)
                    }.onFinally {
                        onFinally()
                    }.also {
                        tasks.add(it)
                    }
                } else if (BookStorageProviders.get().hasContent(book, chapter)) {
                    Coroutine.async(
                        scope,
                        context,
                        start = CoroutineStart.LAZY,
                        executeContext = context
                    ) {
                        bookHelp.getContent(book, chapter)?.let {
                            bookHelp.saveImages(bookSource, book, chapter, it, 1)
                        }
                    }.onSuccess {
                        onSuccess(chapter)
                    }.onError {
                        onPreError(chapter, it)
                        //出现错误等待一秒后重新加入待下载列表
                        try {
                            delay(1000)
                            onPostError(chapter, it)
                        } finally {
                            onRetryFinished()
                        }
                    }.onCancel {
                        onCancel(chapterIndex)
                    }.onFinally {
                        onFinally()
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
                        val content = getContentAwait(bookSource, book, chapter, nextChapterUrl)
                        if (!BookStorageProviders.get().hasContent(book, chapter)) {
                            error("章节正文未写入缓存")
                        }
                        bookHelp.saveImages(bookSource, book, chapter, content, 2)
                        //正文落盘由 getContentAwait 内部完成 (WebBook.getContentAwait needSave=true
                        //默认调 BookHelpProviders.get().saveContent), 与 app 端原版一致,
                        //此处不再重复 saveContent (避免双重落盘)
                        content
                    }.onSuccess { content ->
                        onSuccess(chapter)
                        downloadFinish(chapter, content)
                    }.onError {
                        onPreError(chapter, it)
                        //出现错误等待一秒后重新加入待下载列表
                        try {
                            delay(1000)
                            onPostError(chapter, it)
                        } finally {
                            onRetryFinished()
                        }
                        downloadFinish(chapter, "获取正文失败\n${it.message}")
                    }.onCancel {
                        onCancel(chapterIndex)
                    }.onFinally {
                        onFinally()
                    }.also {
                        tasks.add(it)
                    }
                }
            }
            // 锁外启动; 若 stop() 在窗口内 tasks.clear() 已取消该 LAZY 任务, start() 为 no-op
            task.start()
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
        private suspend fun cacheMediaChapter(chapter: BookChapter) {
            val storage = BookStorageProviders.get()
            if (storage.hasContent(book, chapter)) return
            val content = getContentAwait(bookSource, book, chapter, needSave = false)
            val (mediaUrl, headers) = resolveMediaRequest(content, chapter) ?: return
            val urlPath = mediaUrl.substringBefore('?').substringBefore('#')
            val suffix = BookHelpShared.mediaCacheSuffix(urlPath.substringAfterLast('.', "")) ?: return
            val downloaded = FileDownloaders.get().download(
                mediaUrl,
                storage.getCacheDirectory(book),
                chapter.getFileName(suffix),
                headers
            )
            if (!downloaded) error("媒体缓存下载失败: ${book.name}-${chapter.title}")
            // 媒体已就位: 取消不得再继续拉歌词
            currentCoroutineContext().ensureActive()
            try {
                cacheLyrics(chapter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 歌词只是侧车: 普通业务失败不影响媒体本体已缓存的结果;
                // Error 等致命异常不吞, 由调用链正常传播。
                AppLog.put("歌词缓存失败: ${book.name}-${chapter.title}\n${e.message}", e)
            }
        }

        /** 播放侧同一套媒体解析: 视频复用共享解析器, 音频复用书源地址规则。 */
        private suspend fun resolveMediaRequest(
            content: String,
            chapter: BookChapter
        ): Pair<String, Map<String, String>>? {
            if (content.isBlank()) return null
            if (book.isVideo) {
                return VideoMediaParser.parse(content, bookSource).mediaRequest()
            }
            return AnalyzeUrlFactories.create(
                rawUrl = content,
                source = bookSource,
                ruleData = book,
                chapter = chapter,
                coroutineContext = currentCoroutineContext(),
            ).resolveMedia()
        }

        /** 手动缓存时同基名补一份书源歌词 (subContent 规则, 与播放侧同一份规则)。 */
        private suspend fun cacheLyrics(chapter: BookChapter) {
            val subContent = bookSource.contentRule.subContent
            if (subContent.isNullOrBlank()) return
            val rule = AnalyzeRuleFactories.create(book, bookSource).apply {
                coroutineContext = currentCoroutineContext()
                setBaseUrl(chapter.url)
                this.chapter = chapter
            }
            val raw = rule.evalJS(subContent) as? List<*> ?: return
            val lrcText = LrcParser.parse(raw).raw ?: return
            currentCoroutineContext().ensureActive()
            val path = FileUtilsCommon.getPath(
                BookStorageProviders.get().getCacheDirectory(book),
                chapter.getFileName("lrc")
            )
            if (!writeTextAtomically(path, lrcText)) {
                AppLog.put("歌词缓存写入失败: ${book.name}-${chapter.title}\n$path")
            }
        }

        /**
         * 同步等待单章下载 (对照 app 端 CacheBookModel.downloadAwait)。
         *
         * app 端阅读流 (ReadBook.loadContent) 在缓存未命中时调用本方法同步获取正文。
         * 桌面端阅读流 (ReadBookViewModelShared) 不经此方法, 直接用 WebBook.getContentAwait。
         */
        suspend fun downloadAwait(chapter: BookChapter): String {
            synchronized(lock) {
                onDownloadSet.add(chapter.index)
                waitDownloadSet.remove(chapter.index)
            }
            try {
                val nextChapterUrl = chapterList?.getOrNull(chapter.index + 1)?.url
                val content = getContentAwait(bookSource, book, chapter, nextChapterUrl)
                if (BookStorageProviders.get().hasContent(book, chapter)) {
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
                postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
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
            // 锁内只做集合状态变更 + LAZY 任务构造; start() 在锁外, 避免任务快速完成时
            // 同步回调 onSuccess/onError 重入非重入锁自死锁 (atomicfu Native 端非重入)
            val task = synchronized(lock) {
                if (isStopped || onDownloadSet.contains(chapter.index)) {
                    return
                }
                onDownloadSet.add(chapter.index)
                waitDownloadSet.remove(chapter.index)
                val nextChapterUrl = chapterList?.getOrNull(chapter.index + 1)?.url
                Coroutine.async(
                    scope,
                    start = CoroutineStart.LAZY,
                    semaphore = semaphore
                ) {
                    getContentAwait(bookSource, book, chapter, nextChapterUrl)
                }.onSuccess { content ->
                    if (BookStorageProviders.get().hasContent(book, chapter)) {
                        onSuccess(chapter)
                    } else {
                        onDirectCancel(chapter.index)
                    }
                    downloadFinish(chapter, content, resetPageOffset)
                }.onError {
                    onError(chapter, it)
                    downloadFinish(chapter, "获取正文失败\n${it.message}", resetPageOffset)
                }.onCancel {
                    onDirectCancel(chapter.index)
                    downloadFinish(chapter, "download canceled", resetPageOffset, true)
                }.onFinally {
                    postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
                }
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
            chapter: BookChapter,
            content: String,
            resetPageOffset: Boolean = false,
            canceled: Boolean = false
        ) {
            CacheBookCallbacks.get().onContentLoadFinish(
                book, chapter, content,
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
     * - 桌面端无 ReadBook 单例, 用 postEvent(EventBus.UP_DOWNLOAD, bookUrl) +
     *   postEvent(EventBus.SAVE_CONTENT, Pair(book, chapter)) 通知阅读页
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
