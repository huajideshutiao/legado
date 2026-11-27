package io.legado.app.model.audio

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.Status
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.resolveWebDavPlayable
import io.legado.app.help.casUpdate
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.coroutine.SingleJobSlot
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.Lrc
import io.legado.app.model.LrcParser
import io.legado.app.model.ResourceUrlPreloader
import io.legado.app.model.analyzeRule.AnalyzeRuleCore
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.model.audio.AudioPlayManager.Companion.NO_SEEK
import io.legado.app.model.chapter.ChapterLoadingGuard
import io.legado.app.model.chapter.ChapterTocUpdater
import io.legado.app.model.chapter.updateResourceUrl
import io.legado.app.model.webBook.WebBook.getContentAwait
import io.legado.app.utils.postEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.atomicfu.atomic
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * 音频播放纯逻辑管理器 (KMP commonMain)。
 *
 * 从 app 端 `AudioPlayService` 下沉的纯逻辑部分:
 * - 进度上报循环 ([upPlayProgress])
 * - 播放位置真源 ([positionMs] / [onSeekTo], 消化引擎 seek 异步)
 * - 加载态 (AUDIO_LOADING) 的置位/收位 ([beginLoading] / [endLoading] / [clearLoading])
 * - 章节资源加载流程 ([loadPlayUrl] / [loadCoverUrl] / [loadLrcData] / [contentLoadFinish] / [refreshChapter])
 * - 前后章直链预解析 ([ResourceUrlPreloader])
 * - 章节并发加载守卫 ([ChapterLoadingGuard], 四模式共用)
 * - 进度协程取消 ([cancelProgressJob])
 *
 * # 平台差异处理
 * - 底层播放器状态查询 (currentPosition / bufferedPosition / playbackState) 经
 *   [AudioPlayController] 抽象注入, app 端用 ExoPlayer 实现
 * - AnalyzeRule 构造 (app 端 `AnalyzeRule` 子类带 JsExtensions) 经
 *   [AudioPlayAnalyzeRuleFactory] 抽象注入, 返回 commonMain 的 [AnalyzeRuleCore]
 * - 平台副作用 (封面加载 / toast / 起播) 经 [AudioPlaySession] 转给宿主
 * - CoroutineScope 由 Service 生命周期注入 (app 端 lifecycleScope)
 *
 * # 保留不动的逻辑 (与 app 端完全一致)
 * - contentLoadFinish 的 isPlayToEnd 判断
 *
 * # 不在这里
 * 歌词高亮行不由本类推送: 它是 (歌词, 播放位置) 的纯函数, 见 [io.legado.app.model.Lrc.indexAt]。
 * 界面按帧求值, 对外发布见 [LyricPublisher]。
 *
 * 模式参考 [io.legado.app.help.tts.HttpTtsDownloadScheduler]。
 *
 * @param controller 底层播放器抽象 (app 端 ExoPlayer 包装)
 * @param scope 协程作用域 (app 端 lifecycleScope)
 * @param analyzeRuleFactory AnalyzeRule 工厂 (app 端创建带 JsExtensions 的子类)
 * @param session 会话状态机 (起播 / 封面 / toast 的落点)
 */
class AudioPlayManager(
    val controller: AudioPlayController,
    private val scope: CoroutineScope,
    private val analyzeRuleFactory: AudioPlayAnalyzeRuleFactory,
    private val session: AudioPlaySession,
) {

    /** 章节装载守卫 (四模式共用, 见 [ChapterLoadingGuard]): 同一章不并发加载。 */
    private val loadGuard = ChapterLoadingGuard(scope)

    /** 进度上报协程槽 (写侧唯一常驻点, 见 [upPlayProgress])。 */
    private val progressSlot = SingleJobSlot(scope)

    /** 前后各一章的直链预解析器 (窗口写死 ±1, 不读 preDownloadNum)。 */
    private val preloader = ResourceUrlPreloader(scope)

    /** 本次播放的媒体来自缓存副本 (播放出错时首次重试改走直链)。 */
    private var playingCacheKey: String? = null

    /** 已确认播不出的缓存章节 (书址+章址): 本章后续装载不再优先缓存。 */
    private var cacheBypassKey: String? = null

    /**
     * 目录自动更新 (四模式共用 [ChapterTocUpdater])。
     *
     * 原版音频侧没有这一步: 追更书播到内存目录最后一章就停, 不会去看有没有新章
     * (文字/漫画都有 upToc), 属缺陷, 此处补齐。
     */
    private val tocUpdater = ChapterTocUpdater(
        scope = scope,
        onUpdated = { _, chapters ->
            // 发布资格由 upToc 创建时的不可变内容会话 owner 核验; 这里不读每次切章/暂停
            // 都会变化的 contentGeneration。
            AudioPlayShared.updateChapterListLocked(chapters)
            AudioPlayShared.syncActiveChapterIndex()
        },
    )

    /**
     * 进行中的 seek: 目标 / 出发位置 / 触发时刻, 同一份不可变快照原子发布。
     *
     * 引擎 seekTo 是异步的 (mpv / AVPlayer / 鸿蒙 AVPlayer 尤其明显), 完成前引擎自身报告的
     * 仍是旧位置, 据此判定歌词行会先把高亮拉回旧行、等旧行播完才跳回。Media3 内部替调用方
     * 消化了这件事, 别的引擎没有 —— 于是在此统一消化一次, 四端语义一致。
     *
     * 三个值必须同源: 读侧 (歌词界面按帧 / 进度上报每秒) 与写侧 (命令线程) 分属不同线程,
     * 逐字段读会出现"新目标配旧出发位置/旧时刻"的混合判定, 把远距离 seek 当近距离 (或反之),
     * 位置真源提前交还给引擎, 高亮回旧行。
     */
    private data class SeekState(
        val targetMs: Int,
        val originMs: Int,
        val startedAt: TimeMark?,
    )

    private val seek = atomic(SeekState(NO_SEEK, NO_SEEK, null))

    /**
     * 当前章节装载链: 正文 / 封面 / 歌词 / 装载协程, 同一份不可变快照原子发布。
     *
     * 取消旧的与落新的若分处两次写, 并发下会漏: 后写的协程谁都拿不到引用 (无人能取消的活协程),
     * 而正文协程到手即触发起播。取走方是唯一取消者 (见 [cancelChapterJobs])。
     */
    private data class ChapterLoad(
        val content: Coroutine<*>? = null,
        val cover: Coroutine<*>? = null,
        val lrc: Coroutine<*>? = null,
        val job: Job? = null,
    )

    private val chapterLoad = atomic(ChapterLoad())

    /**
     * 正文装载世代: 作废在途正文装载时自增。
     *
     * 取消协程挡不住已经在跑的回调, 世代比对让那一轮回调在提交 (改播放状态 / 触发起播) 前
     * 看到自己已被暂停/停播/换章作废。
     */
    private val contentGeneration = atomic(0L)

    /**
     * 播放位置真源 (毫秒): 歌词判定与进度上报都读它。
     *
     * 引擎空转时它报的还是上一章的位置 (换章要等新直链解析完才 setMediaItem), 此时本章的位置真源
     * 是章节进度 —— next/prev/skipTo 已把起始位置同步写好。
     *
     * seek 落地前返回 seek 目标; 落地判定见 [seekSettled], 与读侧何时取样无关。本属性是纯读:
     * 未落地的 seek 只由写侧显式作废或换代 ([clearPendingSeek] / [onSeekTo]), 读路径不改状态
     * —— 读侧含每帧求值的歌词界面, 一次帧绘不应成为状态跃迁的驱动者。
     */
    val positionMs: Int
        get() {
            val state = controller.playbackState

            // 1. 播放结束时以引擎实时值为准 (未落地的 seek 由会话在结束路径上显式清理)
            if (state == AudioPlayController.STATE_ENDED) {
                return controller.currentPosition.toInt()
            }

            val current = seek.value

            // 2. 无进行中的 seek 时，IDLE 状态回退到 durChapterPos，非 IDLE 返回引擎实时值
            if (current.targetMs == NO_SEEK) {
                return if (state == AudioPlayController.STATE_IDLE) {
                    AudioPlayShared.durChapterPos
                } else {
                    controller.currentPosition.toInt()
                }
            }

            // 3. 控制器 IDLE 期间优先返回该目标 (起播登记的 seek 目标不被旧进度冲掉)
            if (state == AudioPlayController.STATE_IDLE) {
                return current.targetMs
            }

            // 4. 控制器已有明确时长时，规范化越界目标 (防越界 seek 长期盖住真实位置)
            val duration = controller.duration
            val target = if (duration > 0) {
                current.targetMs.coerceAtMost(duration.toInt())
            } else {
                current.targetMs
            }

            val engine = controller.currentPosition.toInt()
            if (seekSettled(current, target, engine)) return engine
            return target
        }

    /**
     * 引擎将要就位到 [position] 时告知 (拖动 seek 与起播, 对标原版 adjustProgress 里的歌词位置重置时机)。
     */
    fun onSeekTo(position: Int) {
        val duration = controller.duration
        val target = if (duration > 0) {
            position.coerceIn(0, duration.toInt())
        } else {
            position.coerceAtLeast(0)
        }
        val origin = if (controller.playbackState != AudioPlayController.STATE_IDLE) {
            controller.currentPosition.toInt()
        } else {
            NO_SEEK
        }
        publishSeek(target, origin)
        // 叫醒歌词调度: 发布循环可能正睡在"旧的下一行"时间点上, 界面按信号里的目标位置当帧重定位
        LyricPublisher.invalidate(target)
    }

    /** 清理未完成的 seek 目标 (切章 / 停播 / 播放结束时调用)。 */
    fun clearPendingSeek() {
        seek.casUpdate { SeekState(NO_SEEK, NO_SEEK, null) }
    }

    /** 整份发布一次 seek (落地判定从头开始)。 */
    private fun publishSeek(target: Int, origin: Int) {
        seek.casUpdate { SeekState(target, origin, TimeSource.Monotonic.markNow()) }
    }

    /**
     * seek 是否已落地 (纯函数, 不写状态)。
     *
     * - 超时兜底: 超过 [SEEK_TIMEOUT_MS] 不再等待 (引擎拒绝 seek 时不让目标长期盖住真实位置)
     * - 引擎报告在目标 1s 邻域内即落地; 出发位置本就在邻域内的近距离 seek (歌词小步拖动)
     *   光比位置分不出新旧, 故加 [SEEK_HOLD_MS] 保持期: 期内只认 [SEEK_NEAR_ACK_MS] 紧邻域
     * - 引擎报告已越过邻域 [SEEK_ACK_MS] 时, 读侧何时取样由消费方决定 (歌词界面每帧 / 进度上报
     *   每秒), 倍速播放下两次取样之间引擎能整段跨过邻域, 光比邻域会一直判成未落地 —— 故按
     *   [seekOvershot] 认定"越过邻域"实为从目标播过来的, 不依赖取样时刻落在邻域内
     */
    private fun seekSettled(current: SeekState, target: Int, engine: Int): Boolean {
        val elapsed = current.startedAt?.elapsedNow()?.inWholeMilliseconds ?: 0L
        if (elapsed >= SEEK_TIMEOUT_MS) return true
        val origin = current.originMs
        if (origin != NO_SEEK && abs(origin - target) < SEEK_ACK_MS) {
            return abs(engine - target) <= SEEK_NEAR_ACK_MS ||
                (elapsed >= SEEK_HOLD_MS &&
                    (abs(engine - target) < SEEK_ACK_MS || seekOvershot(elapsed, target, engine)))
        }
        return abs(engine - target) < SEEK_ACK_MS ||
            (elapsed >= SEEK_HOLD_MS && seekOvershot(elapsed, target, engine))
    }

    /**
     * 引擎是否已在播放方向上越过目标邻域 (纯函数)。
     *
     * 越过 [SEEK_ACK_MS] 只能证明"现在在目标之后", 证明不了"是从目标走过来的": 向后 seek 未生效
     * 时引擎还停在出发位置 (也在目标之后), 且仍在继续前进。故再要求从目标走到当前位置所需的
     * 播放时长不超过已过时长 —— 未生效时引擎位置里含有出发位置与目标的距离, 该式不成立;
     * 生效后引擎正是从目标走到当前位置的, 必然成立。
     *
     * 倍速越大, 同样的已过时长覆盖的媒体距离越长, 与"引擎两次取样之间跨过邻域"同一量级;
     * 引擎长时间不动的情况仍由 [SEEK_TIMEOUT_MS] 兜底。
     */
    private fun seekOvershot(elapsed: Long, target: Int, engine: Int): Boolean {
        val past = engine - target
        if (past < SEEK_ACK_MS) return false
        return elapsed * AudioPlayShared.playSpeed >= past
    }

    // region 进度上报

    /**
     * 每隔 1 秒发送播放进度。
     *
     * 对标 app 端 `AudioPlayService.upPlayProgress`。
     */
    fun upPlayProgress() {
        progressSlot.restart {
            while (currentCoroutineContext().isActive) {
                // 进度与歌词都用位置真源: seek 未落地时它是 seek 目标
                AudioPlayShared.durChapterPos = positionMs
                postEvent(EventBus.AUDIO_BUFFER_PROGRESS, controller.bufferedPosition.toInt())
                postEvent(EventBus.AUDIO_PROGRESS, AudioPlayShared.durChapterPos)
                // 时长兜底: 流式资源 READY 时 duration 可能未知 (0/-1), 播放中变已知后
                // 心跳补发 AUDIO_SIZE, 否则 UI 时长恒 0/旧值, 进度会“超过时长”
                val duration = controller.duration
                if (duration > 0 && duration.toInt() != AudioPlayShared.durAudioSize) {
                    AudioPlayShared.durAudioSize = duration.toInt()
                    postEvent(EventBus.AUDIO_SIZE, AudioPlayShared.durAudioSize)
                    AudioPlayShared.saveDurChapter(duration)
                }
                delay(1000)
            }
        }
    }

    /** 取消进度上报协程。 */
    fun cancelProgressJob() {
        progressSlot.cancel()
    }

    // endregion

    // region 章节数据加载

    /**
     * 清掉当前章节 URL 并重新加载, 用于播放器报错后的自动重试。
     *
     * 对标 app 端 `AudioPlayService.refreshChapter`。
     */
    fun refreshChapter() {
        val chapter = AudioPlayShared.durChapter ?: return
        // 缓存副本播不出: 本次重新装载改走直链, 不重试同一坏缓存
        playingCacheKey?.let {
            cacheBypassKey = it
            playingCacheKey = null
        }
        chapter.resourceUrl = null
        AudioPlayShared.durPlayUrl = ""
        loadPlayUrl()
    }

    /**
     * 停播 / 会话终结时作废预解析 (由 [AudioPlaySession.endSession] 调)。
     *
     * 不跟着 [cancelProgressJob] 走: 进度上报每次换章都会重启, 预解析只在会话结束时才该停。
     */
    fun cancelPreload() {
        preloader.cancel()
    }

    /**
     * 取消当前正在执行的章节装载任务 (封面、歌词、正文获取及守卫标记)。
     */
    fun cancelChapterLoad() {
        cancelChapterJobs()
        loadGuard.clear()
    }

    /**
     * 作废在途的章节正文装载 (暂停时调用, 见 [AudioPlaySession.pause])。
     *
     * 正文到手即触发起播 (见 [contentLoadFinish]), 暂停后放着它跑完音频会自己放出来;
     * 封面与歌词是显示资源, 不跟着作废。
     */
    fun cancelContentLoad() {
        cancelContentJob()
    }

    /**
     * 作废在途的章节装载协程 (正文/封面/歌词/装载链)。
     *
     * 取走 (CAS 置空) 与取消在同一份快照上完成: 并发调用的两方里只有一方能拿到旧链去取消,
     * 不会把别人刚发布的那一轮误取消。
     */
    private fun cancelChapterJobs() {
        cancelContentJob()
        val previous = chapterLoad.getAndSet(ChapterLoad())
        // 与 cancelContentJob 之间可能又落进一份正文: 一并取消 (取消幂等)
        previous.content?.cancel()
        previous.cover?.cancel()
        previous.lrc?.cancel()
        previous.job?.cancel()
    }

    /** 作废在途正文装载: 世代自增 + 摘掉引用取消 (已在跑的回调由世代比对拦住)。 */
    private fun cancelContentJob() {
        contentGeneration.incrementAndGet()
        while (true) {
            val current = chapterLoad.value
            val content = current.content ?: return
            if (chapterLoad.compareAndSet(current, current.copy(content = null))) {
                content.cancel()
                return
            }
        }
    }

    /**
     * 加载态 (AUDIO_LOADING) 的令牌: 0 = 没有环节在途。
     *
     * 转圈是"还有环节在途"的显示量, 而在途环节可以有两个 (拉章节链接 / 起播缓冲): 换章时
     * 起播环节先置位, 拉链接环节稍后才退出。布尔量表达不了这件事 —— 旧环节退出时会把新环节的
     * 转圈一起收掉。令牌让每次置位都能被认领, 只有令牌仍是当前值时才收位: 每个置位点都有唯一
     * 的收位点, 作废路径 (暂停 / 停播 / 换章 / 迟到的正文) 也能把自己的位收掉。
     */
    private val loadingToken = atomic(0L)

    /** 置位加载态并领取令牌; 收位凭它认领 ([endLoading]), 作废时不计令牌 ([clearLoading])。 */
    fun beginLoading(): Long {
        val token = loadingToken.incrementAndGet()
        postEvent(EventBus.AUDIO_LOADING, true)
        return token
    }

    /** 收位加载态; 令牌为 0 或已被更晚的一环取代时不动作 (新环节的转圈归新环节收)。 */
    fun endLoading(token: Long) {
        if (token == 0L) return
        if (loadingToken.compareAndSet(token, 0L)) {
            postEvent(EventBus.AUDIO_LOADING, false)
        }
    }

    /** 作废全部在途环节的加载态 (暂停 / 停播 / 会话终结): 令牌置空, 此后旧环节的收位一律落空。 */
    fun clearLoading() {
        while (true) {
            val cur = loadingToken.value
            if (cur == 0L) return
            if (loadingToken.compareAndSet(cur, 0L)) {
                postEvent(EventBus.AUDIO_LOADING, false)
                return
            }
        }
    }

    /**
     * 加载当前章节的播放 URL, 并联动拉取封面 + 歌词。
     *
     * 流程:
     * 1. 取 chapter.resourceUrl, 没有则 fetch 章节内容
     * 2. 内容回来后写回章节并触发 [AudioPlaySession.onTriggerPlay]
     * 3. 同时并行启动 [loadCoverUrl] 与 [loadLrcData]
     *
     * 对标 app 端 `AudioPlayService.loadPlayUrl`。
     */
    fun loadPlayUrl() {
        val index = AudioPlayShared.durChapterIndex
        if (!loadGuard.tryAdd(index)) return
        val book = AudioPlayShared.book
        val bookSource = AudioPlayShared.bookSource
        if (book == null || (bookSource == null && !book.isLocalMediaBook())) {
            loadGuard.releaseNow(index)
            session.onToast("book or source is null")
            return
        }
        // 切源重新装载时作废并清理先前的章节任务
        cancelChapterJobs()
        // 本次装载的世代: 之后的作废 (暂停/停播/换章) 自增它, 迟到的正文回调据此丢弃
        val generation = contentGeneration.value
        val load = scope.launch {
            // 世代不同 = 本轮已被暂停/停播/换章作废 (上面捕获后被自增): 不再起封面/歌词/正文
            if (generation != contentGeneration.value) return@launch
            // 装载权交接给下面的 Coroutine.async 之前 (取目录 / 起封面歌词) 若抛错或被取消,
            // 没人再释放标记, 该章将永久拉不起来 —— 未交接的路径统一由 finally 释放
            var handedOff = false
            // 本环领到的加载态令牌 (未领到时为 0): 交接给正文协程之前就退出时由 finally 收位
            var loading = 0L
            try {
                AudioPlayShared.upDurChapter()
                val chapter = AudioPlayShared.durChapter ?: return@launch
                if (chapter.isVolume) {
                    AudioPlayShared.skipTo(index + 1)
                    return@launch
                }
                // 拉链接窗口置 LOADING, 让 UI 能区分"没在播"和"正在启动"(否则退出界面会被误判为停播)
                AudioPlayShared.status = Status.LOADING
                postEvent(EventBus.AUDIO_STATE, Status.LOADING)
                loading = beginLoading()
                // 开解当前章前先作废上一轮预解析: 两者共用书源, 并行跑会拖慢用户等的这一章
                preloader.cancel()
                AudioPlayShared.durCoverUrl = null
                session.onResetCoverCache()
                val cover = loadCoverUrl(bookSource, book, chapter)
                chapterLoad.casUpdate { it.copy(cover = cover) }
                val lrc = loadLrcData(bookSource, book, chapter)
                chapterLoad.casUpdate { it.copy(lrc = lrc) }
                val content = Coroutine.async(scope = scope) {
                    resolvePlayContent(bookSource, book, chapter)
                }.onSuccess { load ->
                    // 本轮已被暂停/停播/换章作废: 迟到的正文不得再改播放状态或触发起播
                    if (generation != contentGeneration.value) {
                        // 作废的一轮自己收位: 不收就再没人收, 转圈会一直挂在暂停/换章的界面上
                        endLoading(loading)
                        return@onSuccess
                    }
                    if (load.content.isEmpty()) {
                        // 拿不到链接也要收掉 loading 并回落 STOP, 否则转圈一直挂着
                        session.onToast("未获取到资源链接")
                        endLoading(loading)
                        AudioPlayShared.status = Status.STOP
                        postEvent(EventBus.AUDIO_STATE, Status.STOP)
                    } else {
                        // 直链回写 + 在架书 PATCH 落库 (实现已收敛至 updateResourceUrl, 音视频共用);
                        // 本地媒体章址/缓存副本不是书源直链, 不写回章节资源字段
                        if (!book.isLocalMediaBook() && !load.fromCache) {
                            chapter.updateResourceUrl(load.content, AudioPlayShared.inBookshelf)
                        }
                        contentLoadFinish(chapter, load.content, load.fromCache)
                        // 本环到此结束: 起播环节若已领走加载态, 这一收位自然落空
                        endLoading(loading)
                        // 当前章就绪后再预解析前后各一章 (对标小说 contentLoadFinish → preDownload 的时机)
                        if (bookSource != null) preloadNeighbors(bookSource, book, chapter)
                        // 播到目录尾部时检查新章 (对标小说 preDownload 里的 upToc)
                        upToc()
                    }
                }.onError {
                    AppLog.put("获取资源链接出错\n$it", it, true)
                    endLoading(loading)
                    AudioPlayShared.status = Status.STOP
                    postEvent(EventBus.AUDIO_STATE, Status.STOP)
                }.onCancel {
                    // 暂停/停播/换章作废了本轮: 加载态随本环一起收
                    endLoading(loading)
                    loadGuard.releaseNow(index)
                }.onFinally {
                    loadGuard.releaseNow(index)
                }
                chapterLoad.casUpdate { it.copy(content = content) }
                // 装载权已交给上面的 Coroutine (它的 onCancel/onFinally 负责释放)
                handedOff = true
            } finally {
                if (!handedOff) {
                    // 正文协程没接手: 本环的加载态与装载标记都得自己收 (回调可能还没挂上)
                    endLoading(loading)
                    loadGuard.releaseNow(index)
                }
            }
        }
        chapterLoad.casUpdate { it.copy(job = load) }
    }

    /**
     * 播到目录尾部时检查目录有无新章 (四模式共用 [ChapterTocUpdater])。
     *
     * @param force 跳过 canUpdate / 剩余章数 / 节流三重守卫
     */
    fun upToc(force: Boolean = false) {
        val book = AudioPlayShared.book ?: return
        val requestSession = AudioPlayShared.contentSessionEpoch
        tocUpdater.upToc(
            book = book,
            bookSource = AudioPlayShared.bookSource,
            chapterSize = AudioPlayShared.chapterSize,
            durChapterIndex = AudioPlayShared.durChapterIndex,
            force = force,
            activeProgress = {
                // 在提交边界现读活动目标: 同内容会话内切章后也按最新 READY 定位。
                AudioPlayShared.tocProgress().takeIf {
                    val current = AudioPlayShared.book
                    current != null && current.bookUrl == book.bookUrl &&
                        current.origin == book.origin
                }
            },
            requestOwner = {
                val current = AudioPlayShared.book
                AudioPlayShared.contentSessionEpoch == requestSession &&
                    current != null && current.bookUrl == book.bookUrl &&
                    current.origin == book.origin
            },
            activeGate = { AudioPlayShared.progressGate() },
        )
    }

    /**
     * 预解析前后各一章的播放直链。
     *
     * 窗口写死 ±1 而不读 `preDownloadNum`: 直链大多带时效签名, 预取多了到播的时候已失效。
     * 不传 nextChapterUrl: 音频正文就是一条直链, 不存在正文翻页 (与 [loadPlayUrl] 一致)。
     *
     * @param chapter 刚就绪的章节; 已不是当前章就不预解析 —— 同 [contentLoadFinish] 的作废判定,
     *   否则连点切章时旧一轮的尾巴会跟新一轮抢书源
     */
    private fun preloadNeighbors(bookSource: BookSource, book: Book, chapter: BookChapter) {
        if (chapter.index != AudioPlayShared.durChapterIndex) return
        // 本地媒体章址即刻可读, 没有书源直链需要预解析
        if (book.isLocalMediaBook()) return
        preloader.preload(
            book = book,
            chapters = AudioPlayShared.chapterList,
            centerIndex = AudioPlayShared.durChapterIndex,
            inBookshelf = AudioPlayShared.inBookshelf,
        ) { target ->
            getContentAwait(bookSource, book, target, needSave = false)
        }
    }

    /**
     * 用书源的 musicCover 规则计算封面 URL, 空规则就用书的默认 cover。
     *
     * 对标 app 端 `AudioPlayService.loadCoverUrl`; 多级回落对齐 desktop 版
     * (2026-08 修): 规则求值失败/结果 null/空白时兜底书籍默认封面, 不再把
     * evalJS 的 null 经 toString() 变成字符串 "null" 当 URL 推送 —— 否则 UI
     * 加载 "null" 失败回落默认封面, 真实书封面被顶掉。
     */
    private fun loadCoverUrl(
        bookSource: BookSource?,
        book: Book,
        chapter: BookChapter
    ): Coroutine<String?> {
        return Coroutine.async(scope = scope) {
            // 本地媒体书没有书源封面规则: 用书籍封面 (含平台为本地媒体书生成的封面)
            if (book.isLocalMediaBook()) return@async book.getDisplayCover()
            val source = bookSource ?: return@async book.getDisplayCover()
            val musicCover = source.contentRule.musicCover
            if (!musicCover.isNullOrBlank()) {
                runCatching {
                    val rule = analyzeRuleFactory.create(
                        book, source, chapter, currentCoroutineContext()
                    )
                    rule.evalJS(musicCover)?.toString()?.takeIf { it.isNotBlank() }
                }.getOrNull() ?: book.getDisplayCover()
            } else {
                book.getDisplayCover()
            }
        }.onSuccess { coverUrl ->
            // 防旧章节封面异步晚到污染当前章节
            if (chapter.index != AudioPlayShared.durChapterIndex) return@onSuccess
            AudioPlayShared.durCoverUrl = coverUrl
            if (!coverUrl.isNullOrBlank()) {
                postEvent(EventBus.AUDIO_COVER, coverUrl)
                session.onLoadCover(coverUrl)
            }
        }
    }

    /**
     * 用书源的 subContent 规则计算歌词数据, 就绪后写入 [AudioPlayShared.durLrc]。
     *
     * 对标 app 端 `AudioPlayService.loadLrcData`。
     */
    private fun loadLrcData(
        bookSource: BookSource?,
        book: Book,
        chapter: BookChapter
    ): Coroutine<Lrc?> {
        return Coroutine.async(scope = scope) {
            // 章级手选引用 > 精确同名文件 (本地媒体书); 内嵌歌词由标签通道另行提供
            LocalAudioLyrics.resolve(book, chapter)?.let { return@async it }
            if (book.isLocalMediaBook()) return@async null
            val source = bookSource ?: return@async null
            val subContent = source.contentRule.subContent
            if (subContent.isNullOrBlank()) return@async null
            val rule = analyzeRuleFactory.create(
                book, source, chapter, currentCoroutineContext()
            )
            val raw = rule.evalJS(subContent) as? List<*> ?: return@async null
            LrcParser.parse(raw)
        }.onSuccess {
            // 防旧章节歌词异步晚到污染当前章节
            if (chapter.index != AudioPlayShared.durChapterIndex) return@onSuccess
            val lrc = it ?: return@onSuccess
            if (lrc.lines.isEmpty()) return@onSuccess
            // 同一份歌词被重复装载时不再发布: 歌词数据按引用比较, 重复发布会让界面把
            // 行表与高亮索引整体重建 (切章 / 缓冲完成时表现为歌词闪一下)
            if (AudioPlayShared.durLrc.value?.lines == lrc.lines) return@onSuccess
            // 只发布数据; 当前行由消费方按播放位置求值 (界面按帧, 对外发布按行唤醒)
            AudioPlayShared.durLrc.value = lrc
        }.onError {
            AppLog.put("获取歌词出错\n$it", it, true)
        }
    }

    /**
     * 章节内容加载完成, 写回 durPlayUrl 并触发播放。
     *
     * 对标 app 端 `AudioPlayService.contentLoadFinish`。
     */
    private fun contentLoadFinish(chapter: BookChapter, content: String, fromCache: Boolean = false) {
        if (chapter.index != AudioPlayShared.durChapterIndex) return
        AudioPlayShared.durPlayUrl = content
        playingCacheKey = if (fromCache) mediaCacheKey(AudioPlayShared.book, chapter) else null
        val isPlayToEnd =
            AudioPlayShared.durChapterIndex + 1 == AudioPlayShared.simulatedChapterSize &&
                AudioPlayShared.durChapterPos == AudioPlayShared.durAudioSize
        session.onTriggerPlay(isPlayToEnd)
    }

    // endregion

    // region 本地媒体 / 缓存副本

    /** 本地音频/视频书不走书源直链解析, 章址就是可播引用。 */
    private fun Book.isLocalMediaBook(): Boolean = isLocal && (isAudio || isVideo)

    /** 缓存章节的键: 书址+章址, 跨书同地址不串。 */
    private fun mediaCacheKey(book: Book?, chapter: BookChapter): String =
        "${book?.bookUrl}\u0000${chapter.url}"

    /**
     * 本章可用的缓存媒体副本 (仅线上音视频书); 已确认播不出的章节不再命中。
     *
     * 文件名规则与缓存下载队列同源: [BookHelpShared.chapterMediaSuffixes] 白名单后缀 +
     * 章节基名; 文件引用由 [BookStorageProviders] 给出本端可播形态。
     */
    private fun cachedMediaUri(book: Book, chapter: BookChapter): String? {
        if (cacheBypassKey == mediaCacheKey(book, chapter)) return null
        if (!BookHelpShared.isChapterMediaBook(book)) return null
        val storage = BookStorageProviders.get()
        for (suffix in BookHelpShared.chapterMediaSuffixes) {
            val fileName = chapter.getFileName(suffix)
            if (storage.hasCacheFile(book, fileName)) {
                return storage.getCacheFileUri(book, fileName)
            }
        }
        return null
    }

    /**
     * 本章正文来源: 有效缓存副本 > 本地媒体章址 > 书源直链。
     *
     * [PlayContent.fromCache] 标记本次是否用了缓存副本, 上层据此决定是否回写资源字段
     * 以及播放失败后是否改走直链。
     */
    private suspend fun resolvePlayContent(
        bookSource: BookSource?,
        book: Book,
        chapter: BookChapter,
    ): PlayContent {
        cachedMediaUri(book, chapter)?.let { return PlayContent(it, fromCache = true) }
        if (book.isLocalMediaBook()) {
            val url = chapter.url
            // 远程目录书的章址是远程引用: 换成可播直链并把认证头随链接带给播放器
            // (与视频书同一条解析; 非远程引用保持原样)
            if (url.startsWith(BookType.webDavTag)) {
                resolveWebDavPlayable(url)?.let { (playUrl, headers) ->
                    val urlWithHeaders = CustomUrl(playUrl)
                        .putAttribute("headers", headers)
                        .toString()
                    return PlayContent(urlWithHeaders, fromCache = false)
                }
            }
            return PlayContent(url, fromCache = false)
        }
        val content = chapter.resourceUrl
            ?: getContentAwait(requireNotNull(bookSource), book, chapter, needSave = false)
        return PlayContent(content, fromCache = false)
    }

    private data class PlayContent(val content: String, val fromCache: Boolean)

    // endregion

    private companion object {
        /** [NO_SEEK] 的空值 (真实位置不会是负数)。 */
        const val NO_SEEK = -1

        /** 引擎报告与 seek 目标的差值小于此值即认为远距离 seek 已生效 (毫秒)。 */
        const val SEEK_ACK_MS = 1000

        /** 近距离 seek 紧邻域阈值 (毫秒)。 */
        const val SEEK_NEAR_ACK_MS = 100

        /** 近距离 seek 防早确认保持时间 (毫秒)。 */
        const val SEEK_HOLD_MS = 600L

        /** seek 确认超时兜底时长 (毫秒)。 */
        const val SEEK_TIMEOUT_MS = 3000L
    }
}

/**
 * AnalyzeRule 工厂 (KMP 版)。
 *
 * app 端创建带 JsExtensions 的 [io.legado.app.model.analyzeRule.AnalyzeRule] (app 子类),
 * commonMain 只依赖 [AnalyzeRuleCore]。工厂返回 AnalyzeRuleCore, 实际实例由 app 端决定,
 * 保证 JS bindings 中 `java` 变量可见 JsExtensions 方法。
 *
 * 模式参考 [io.legado.app.help.tts.HttpTtsAnalyzeUrlFactory]。
 */
fun interface AudioPlayAnalyzeRuleFactory {

    fun create(
        book: Book,
        bookSource: BookSource,
        chapter: BookChapter,
        coroutineContext: CoroutineContext,
    ): AnalyzeRuleCore
}
