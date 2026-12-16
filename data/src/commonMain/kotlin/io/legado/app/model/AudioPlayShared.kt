package io.legado.app.model

import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.TocActiveProgress
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.book.BookLoadResult
import io.legado.app.model.AudioPlayShared.bookSourceOf
import io.legado.app.model.AudioPlayShared.durLrc
import io.legado.app.model.audio.AudioPlayRequest
import io.legado.app.model.audio.AudioPlaySession
import io.legado.app.model.audio.AudioSpectrum
import io.legado.app.model.chapter.ChapterProgressSnapshot
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.chapter.ChapterProgressWriteGate
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionState
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.model.session.sessionKey
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.contentKey
import io.legado.app.ui.root.screenModelScope
import io.legado.app.ui.root.toRouteRef
import io.legado.app.utils.postEvent
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * 音频播放跨组件共享状态 + Service 派发包装 (KMP shared/commonMain 版本)。
 *
 * 原 app 端 `io.legado.app.model.AudioPlay` object 整体下沉, app 端通过
 * `typealias AudioPlay = AudioPlayShared` 保持 100+ 调用点零改动。
 *
 * # 内容归属
 * 书籍/目录/书源/在架不再由本对象持有: 播放侧按 [playbackOwner] 绑定
 * [BookSessionStore] 会话 ([openPlayback]), 只把会话状态镜像到本对象的展示字段,
 * 可变引擎 (资源直链/章节长度/歌词引用) 写会话给出的工作副本。页面另持自己的绑定,
 * 会话随宿主终结 ([releasePlayback]) 才解绑, 因此 A 书退出界面仍按会话继续播,
 * 浏览 B 书的详情或目录不会改到 A 的绑定。打开另一播放目标会交接媒体。
 *
 * # 平台差异处理
 * - **Service 派发**: 原 `sendAction(action) { putExtra(...) }` 走
 *   `appCtx.startService<AudioPlayService>`, 依赖 Android Context/Intent/splitties,
 *   抽象为 [AudioPlayCommander] 接口, app 端注册 `AudioPlayProvidersImpl` 实现
 *   (内部仍走 startService<AudioPlayService> + IntentAction + extras, 行为完全等价)。
 * - **Book 操作**: `book.saveRead()` / `book.save()` 已是 [Book] 的 commonMain 成员, 四端直接调;
 *   书源查询走 [bookSourceOf] (suspend DAO, 不用 runBlocking 的 `Book.getBookSource()` 扩展)。
 * - **PlayMode.iconRes**: R.drawable.* 是 Android 资源 ID, enum 构造参数无法跨平台。
 *   下沉后 PlayMode 不含 iconRes, app 端通过扩展属性 `PlayMode.iconRes` 提供
 *   (见 app 端 AudioPlay.kt), 调用方 `playMode.iconRes` 语法不变 (Kotlin 扩展属性与
 *   构造属性访问语法一致)。
 * - **appDb**: 改为 `AppDbProviders.get().bookChapterDao` (已下沉 provider)。
 * - **进度落库**: 走 [io.legado.app.model.chapter.ChapterProgressStore] (四模式共用,
 *   内部经 provider 访问 DAO 与标题替换规则)。
 *
 * # 不在这里 (与 app 端一致)
 * - 歌词解析: 见 [LrcParser]
 * - 加载播放 URL / 封面 / 歌词: 见 [io.legado.app.model.audio.AudioPlayManager]
 * - 播放会话状态机 (起播/暂停/倍速/定时/引擎回调): 见
 *   [io.legado.app.model.audio.AudioPlaySession], 平台接入见 `AudioPlaySessionHost`
 *
 * UI 更新一律通过 EventBus 推送 (AUDIO_COVER / AUDIO_LOADING / ...),
 * 不持有 Activity 引用以避免内存泄漏。歌词是例外: 见 [durLrc]。
 *
 * UI 命令面应通过 AudioPlayViewModel, 而不是直接调本对象。
 */
object AudioPlayShared {
    /** 可设倍速区间 (UI 滑块同区间; 0.1X ~ 3.0X)。 */
    const val SPEED_MIN = 0.1f
    const val SPEED_MAX = 3f
    const val SPEED_DEFAULT = 1f

    /**
     * 播放模式 (跨平台版本, 不含 iconRes)。
     *
     * app 端通过扩展属性 `val PlayMode.iconRes: Int` 提供图标资源 ID
     * (R.drawable.ic_play_mode_*), 调用方 `playMode.iconRes` 语法不变。
     */
    enum class PlayMode {
        LIST_END_STOP,
        SINGLE_LOOP,
        RANDOM,
        LIST_LOOP;

        fun next(): PlayMode = when (this) {
            LIST_END_STOP -> SINGLE_LOOP
            SINGLE_LOOP -> RANDOM
            RANDOM -> LIST_LOOP
            LIST_LOOP -> LIST_END_STOP
        }
    }

    var playMode = PlayMode.LIST_END_STOP
    var status = Status.STOP

    /**
     * 播放速率 (由 [io.legado.app.model.audio.AudioPlaySession] 写入)。
     *
     * 是共享状态而不是事件, 两个原因: [io.legado.app.model.audio.LyricPublisher] 要按它把
     * "到下一行还有多少歌曲时间"换算成墙上时间, 而会话起始沿用上一轮倍速时并不会 post
     * AUDIO_SPEED; 且 Android 的会话随 Service 重建, 倍速要靠这里跨会话存活。
     */
    var playSpeed: Float = SPEED_DEFAULT
        /**
         * 无效倍速一律拦在写入处: 播控引擎把 "speed > 0" 当硬约束 (Media3 的
         * PlaybackParameters 直接抛 IllegalArgumentException), 且这个值是跨会话存活的,
         * 一旦写进 0 就会在之后每次"引擎就绪重设倍速"时把已终结的调用链炸掉。
         */
        set(value) {
            field = if (value.isNaN()) SPEED_DEFAULT else value.coerceIn(SPEED_MIN, SPEED_MAX)
        }

    /**
     * 当前播放书籍 (会话工作副本镜像; 直投为 null)。
     *
     * 展示/播控/引擎直接读它; 目录/来源/在架随内容会话更新 (见 [openPlayback] 与状态接管)。
     * 写入点只在本对象 (镜像) 与页面显隐字段, 别处不得就地改目录/来源。
     */
    var book: Book? = null

    /**
     * 播放内容绑定所有者 (进程内唯一): 播放会话结束才释放, 与页面/目录弹窗的绑定互不影响。
     *
     * 只用普通对象作 owner: 不能拿可变实体或 entryId 当 owner (换书不等于换所有者)。
     */
    private val playbackOwner = Any()

    /** 当前实际音频页面的绑定 owner (无头无页面为 null); 仅记录普通 owner 引用。 */
    private var pageOwner: Any? = null

    /** 播放内容状态订阅 (换绑时切到新会话, 解绑时取消)。 */
    private var contentObserveJob: Job? = null
    private var observedSession: BookSession? = null
    private val contentObserveScope = screenModelScope("音频内容接管", IoDispatcher)

    /** 已接管的内容身份 (换书/换源的判定依据; 未接纳为 null)。 */
    private var acceptedBookKey: BookContentKey? = null

    /** 已接管会话状态的展示签名: 普通进度变化不重排目录/不重发标题。 */
    private var mirroredState: BookSessionState? = null

    /** 真正接管了当前绑定的宿主，不以 Android 服务是否还活着代替。 */
    private var playbackHost: AudioPlaySession? = null

    /** 只有引擎回报 READY 的实际请求可以提交位置和时长。 */
    private var readyRequest: AudioPlayRequest? = null

    /** 普通进度快照的选择意图门禁: 显式切章/重选与普通写入按音频会话串行。 */
    private val progressWriteGate = ChapterProgressWriteGate()

    /** 跨会话也唯一的媒体 attempt 编号; 只做身份, 不参与播放状态。 */
    private val attemptIds = atomic(0L)

    /** 云端进度拉取任务: 登记在公共状态, 手动定位/切章入口统一取消。 */
    private val progressSyncJob = atomic<Job?>(null)

    /**
     * 取消旧任务并登记本次云端进度同步的 LAZY 任务, 返回给调用方在发出装载命令后启动。
     * 任务登记供装载失败/手动入口取消, 页面销毁随其 scope 取消。
     * 回调应用自身进度前先由 [setProgress] 认领并摘掉引用, 不当成手动定位而自取消。
     */
    fun launchProgressSync(
        scope: CoroutineScope,
        context: CoroutineContext,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        val job = scope.launch(context, start = CoroutineStart.LAZY) { block() }
        progressSyncJob.getAndSet(job)?.cancel()
        job.invokeOnCompletion { progressSyncJob.compareAndSet(job, null) }
        return job
    }

    /** 取消尚未应用的云端进度同步 (手动定位/切章/换目标入口)。 */
    fun cancelProgressSync() {
        progressSyncJob.getAndSet(null)?.cancel()
    }

    /** 在进度锁内一次取齐已接纳的装源输入；解析方传入本次实际使用的书/源/章。 */
    internal fun playRequest(
        playNew: Boolean = false,
        targetBook: Book? = book,
        targetSource: BookSource? = bookSource,
        targetChapter: BookChapter? = durChapter,
    ) = AudioPlayRequest(
        id = attemptIds.incrementAndGet(), book = targetBook, bookSource = targetSource,
        chapter = targetChapter, bookKey = acceptedBookKey, chapterUrl = targetChapter?.url,
        url = durPlayUrl, positionMs = if (playNew) 0 else durChapterPos,
    )

    /** 已接纳内容身份 (失败目录/未接纳为 null)。 */
    val acceptedIdentity: BookContentKey? get() = acceptedBookKey

    fun progressGate(): ChapterProgressWriteGate = progressWriteGate

    // region 内容会话接管

    /** 播放侧当前内容会话 (页面可经它读同一份内容; 对账/换源后原引用仍转发最终目标)。 */
    fun playbackSession(): BookSession? = BookSessionStore.current(playbackOwner)

    fun isCatalogReadyFor(key: BookContentKey): Boolean {
        val state = playbackSession()?.current ?: return false
        return state.ready && state.key == key && state.chapters.isNotEmpty() &&
            acceptedBookKey == key && !chapterList.isNullOrEmpty()
    }

    /** 由宿主实际收到起播/装载命令时接管；只有接管者负责终结解绑。 */
    internal fun takePlayback(host: AudioPlaySession): Boolean = withBindingLock {
        takePlaybackLocked(host)
    }

    /** 调用方持有绑定锁；实链安装与宿主接管在同一次提交内完成。 */
    internal fun takePlaybackLocked(host: AudioPlaySession): Boolean {
        if (directUrl != null) return true
        val key = acceptedBookKey ?: return false
        if (!isCatalogReadyFor(key)) return false
        playbackHost = host
        return true
    }

    /**
     * 已接纳当前书 (镜像工作副本; 换书/换源/编辑后随会话更新)。
     *
     * 供页面/导航跟随"播放器现行书": 页面重绑冷恢复种子 (AppNavigator.updateBookRef)
     * 与标题/书源入口刷新都按它, 不再重读路由入口快照。
     */
    val currentBook = MutableStateFlow<Book?>(null)

    /**
     * 绑定提交锁: 串行绑定接纳、媒体安装与失败退出，顺序即后到请求胜。
     * 失败退出的宿主同步与停止在进度门禁外、绑定锁内完成；装载等待、库写和旧媒体清理不进本锁。
     */
    private val bindingLock = SynchronizedObject()

    internal fun <T> withBindingLock(block: () -> T): T = synchronized(bindingLock, block)

    /** 同一绑定在换源后仍保持引用，释放再重开同一本书则是不同绑定。 */
    private fun isCurrentPlayback(session: BookSession): Boolean = playbackSession() === session

    /**
     * 接上播放内容再起播 (页面/无头同一入口): 换内容先保存旧内容最后进度并停旧媒体,
     * 登记绑定后装载目录, 用会话当前状态接管。
     *
     * 只有仍是当前绑定的请求才接管镜像/挂观察并返回结果; 装载期间已被换绑/解绑时返回
     * null (旧任务不得接管后来请求的观察, 也不得据此报成功或起播)。失败照旧抛出。
     */
    suspend fun openPlayback(ref: BookRef): BookLoadResult? {
        val key = ref.contentKey
        currentCoroutineContext().ensureActive()
        var handoff: ChapterProgressSnapshot? = null
        val (session, changing) = withBindingLock {
            val changing = key != acceptedBookKey
            if (changing) {
                savePlaybackVariables()
                progressWriteGate.withStateBlocking {
                    handoff = snapshotLocked(forHandoff = true)
                    clearPlaybackTargetLocked()
                }
                playbackHost = null
                mirroredState = null
            }
            BookSessionStore.bind(playbackOwner, ref) to changing
        }
        if (changing) cancelProgressSync()
        try {
            if (changing) {
                withContext(NonCancellable) {
                    withContext(mainDispatcher) {
                        if (isCurrentPlayback(session)) {
                            stopPlay()
                            ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.AUDIO)
                        }
                    }
                    handoff?.let { saveReadSnapshot(it) }
                }
            }
            // 绑定后立刻核验协作取消: 被退出/直投取消的旧请求不得留下绑定
            currentCoroutineContext().ensureActive()
            // 活动进度提供者挂在会话上: 目录提交在会话门禁内按真实 READY 目标取进度
            session.attachReader(playbackOwner, progressWriteGate) { tocProgress() }
            session.awaitLoaded()
            return withContext(IoDispatcher) {
                val (result, stop) = withBindingLock {
                    if (!isCurrentPlayback(session)) return@withBindingLock null
                    val accepted = adoptState(session.current) ?: return@withBindingLock null
                    observeContentLocked(session)
                    accepted
                } ?: return@withContext null
                if (stop) stopPlaybackFor(session, result.book.sessionKey)
                result
            }
        } catch (e: CancellationException) {
            withBindingLock {
                if (isCurrentPlayback(session) && playbackHost == null) releasePlaybackLocked()
            }
            throw e
        } catch (e: Throwable) {
            // 失败后仍可跟随详情页修复；播放按钮重试也走同一会话。
            withBindingLock { observeContentLocked(session) }
            throw e
        }
    }

    /** 起播只接纳已装载的当前绑定。会话终结后重按播放，按最后的书重新接通。 */
    suspend fun ensurePlaybackBinding(): Boolean {
        val bound = playbackSession() ?: return book?.let { openPlayback(it.toRouteRef()) != null }
            ?: (directUrl != null)
        return isCatalogReadyFor(bound.current.key)
    }

    /**
     * 整体解绑播放内容 (直投换内容等入口)。
     *
     * 先摘活动进度提供者再释放绑定; 会话已不在时无需再摘。页面自己的绑定按页面寿命另行释放。
     */
    fun releasePlayback() = withBindingLock { releasePlaybackLocked() }

    /** 页面绑定内容会话并登记当前实际页面 owner。 */
    fun bindPage(owner: Any, ref: BookRef): BookSession = withBindingLock {
        pageOwner = owner
        BookSessionStore.bind(owner, ref)
    }

    /** 页面释放自己的绑定; 仅登记 owner 仍是自己时清引用并收回同书无宿主的播放绑定。 */
    fun releasePage(owner: Any) = withBindingLock {
        val pageTarget = BookSessionStore.current(owner)?.target
        BookSessionStore.release(owner)
        if (pageOwner !== owner) return@withBindingLock
        pageOwner = null
        if (playbackHost == null && pageTarget != null &&
            pageTarget === playbackSession()?.target
        ) releasePlaybackLocked()
    }

    /** 是否有实际接管当前播放内容的宿主。 */
    fun hasPlaybackHost(): Boolean = withBindingLock { playbackHost != null }

    /** 无头装载失败时，仅当没有播放宿主且播放侧仍绑定本目标才整体解绑。 */
    fun releasePlaybackIfBoundTo(ref: BookRef) = withBindingLock {
        if (playbackHost == null && playbackSession()?.current?.key == ref.contentKey) releasePlaybackLocked()
    }

    internal fun releasePlayback(host: AudioPlaySession) = withBindingLock {
        releasePlaybackLocked(host)
    }

    /** 调用方持有绑定锁；失败退出与继任请求的安装按同一顺序提交。 */
    internal fun releasePlaybackLocked(host: AudioPlaySession) {
        if (playbackHost !== host) return
        val pageTarget = pageOwner?.let { BookSessionStore.current(it)?.target }
        if (pageTarget != null && pageTarget === playbackSession()?.target) {
            cancelProgressSync()
            clearPlaybackHostLocked()
            return
        }
        releasePlaybackLocked()
    }

    /** 清掉宿主与当前媒体写入资格; 调用方须持有 bindingLock。 */
    private fun clearPlaybackHostLocked() {
        playbackHost = null
        progressWriteGate.withStateBlocking {
            readyRequest = null
            if (directUrl == null) durPlayUrl = ""
        }
    }

    private fun releasePlaybackLocked() {
        contentObserveJob?.cancel()
        contentObserveJob = null
        observedSession = null
        clearPlaybackHostLocked()
        savePlaybackVariables()
        mirroredState = null
        BookSessionStore.release(playbackOwner)
    }

    /** 同一播放会话只保留一份观察，内容转接由会话流传递。 */
    private fun observeContentLocked(session: BookSession) {
        if (!isCurrentPlayback(session)) return
        if (contentObserveJob?.isActive == true && observedSession === session) return
        contentObserveJob?.cancel()
        observedSession = session
        contentObserveJob = contentObserveScope.launch {
            session.state.collect { state ->
                // 已解除的旧订阅不能再更新当前播放。
                val switched = withBindingLock {
                    if (isCurrentPlayback(session)) onContentState(state) else false
                }
                if (switched) stopPlaybackFor(session, state.key)
            }
        }
    }

    /** 进度变化不重建引擎目录。返回是否需在锁外停止旧媒体。 */
    private fun onContentState(state: BookSessionState): Boolean {
        if (!state.ready || state.chapters.isEmpty()) {
            if (playbackSession()?.current !== state) return false
            return progressWriteGate.withStateBlocking {
                val hadMedia = acceptedBookKey != null
                clearPlaybackTargetLocked()
                currentBook.value = state.book.sessionCopy()
                mirroredState = null
                hadMedia
            }
        }
        val previous = mirroredState
        if (previous != null && state.key == previous.key && state.chapters === previous.chapters &&
            state.source === previous.source && state.inBookshelf == previous.inBookshelf &&
            state.book.name == previous.book.name && state.book.author == previous.book.author &&
            state.book.coverUrl == previous.book.coverUrl && state.book.customCoverUrl == previous.book.customCoverUrl &&
            state.book.totalChapterNum == previous.book.totalChapterNum &&
            state.book.variable == previous.book.variable
        ) return false
        return adoptState(state)?.second == true
    }

    /**
     * 门禁外按序停旧媒体 (主线程同步执行); 停之前再核验绑定仍属本次内容,
     * 已被后来请求换走的绑定不在这里停 (不得晚到停掉新媒体)。
     */
    private suspend fun stopPlaybackFor(session: BookSession, key: BookContentKey) {
        withContext(mainDispatcher) {
            if (isCurrentPlayback(session) && session.current.key == key && status == Status.STOP) {
                stopPlay()
                ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.AUDIO)
            }
        }
    }

    /**
     * 用绑定会话的当前值接管 (目录/书籍/来源/在架), 镜像签名随之更新。
     *
     * 总是取 [playbackSession] 的最新状态: 状态观察与起播落定可能并发, 旧值不得写回镜像;
     * [state] 只作“本次是否仍属当前内容”的核验。
     */
    private fun adoptState(state: BookSessionState): Pair<BookLoadResult, Boolean>? {
        val current = playbackSession()?.current ?: return null
        if (current.key != state.key || !current.ready || current.chapters.isEmpty()) return null
        val copy = current.workingCopy()
        val previous = mirroredState
        if (previous != null && previous.key == current.key && previous.book.variable == current.book.variable) {
            copy.book.variable = book?.variable
        }
        if (previous != null && previous.key != current.key) savePlaybackVariables()
        mirroredState = current
        return copy to adopt(copy, current)
    }

    /** 门内撤销旧媒体的写入资格，返回是否需要在门外停引擎。 */
    private fun adopt(copy: BookLoadResult, state: BookSessionState): Boolean =
        progressWriteGate.withStateBlocking {
            val key = state.key
            val previousKey = acceptedBookKey
            val previousBook = book
            val previousIndex = durChapterIndex
            val previousSize = simulatedChapterSize
            book = copy.book
            bookSource = copy.source
            chapterList = copy.chapterList
            chapterSize = copy.chapterList.size
            simulatedChapterSize = if (copy.book.readSimulating()) {
                copy.book.simulatedTotalChapterNum()
            } else {
                copy.chapterList.size
            }
            inBookshelf = state.inBookshelf
            acceptedBookKey = key
            currentBook.value = copy.book
            val old = durChapter
            val url = activeChapterUrl ?: old?.url
            val mapped = if (key == previousKey && url != null) copy.chapterList.firstOrNull { it.url == url } else null
            if (mapped == null) {
                resetMediaForContentLocked()
                publishChapterTarget()
                return@withStateBlocking previousKey != null
            }
            // 下载文件按书名、章序和标题命名。重排不打断在播媒体，但下次装源必须重新找副本。
            if (previousBook?.name != copy.book.name || old == null ||
                old.index != mapped.index || old.title != mapped.title
            ) {
                durPlayUrl = ""
            }
            syncActiveChapterIndex(mapped)
            val availabilityChanged =
                (previousIndex > 0) != (mapped.index > 0) ||
                    (previousIndex < previousSize - 1) != (mapped.index < simulatedChapterSize - 1)
            if (old?.title != mapped.title || previousIndex != mapped.index || availabilityChanged) {
                postEvent(EventBus.AUDIO_SUB_TITLE, mapped.title)
            }
            false
        }

    private fun clearPlaybackTargetLocked() {
        acceptedBookKey = null
        book = null
        bookSource = null
        chapterList = null
        chapterSize = 0
        simulatedChapterSize = 0
        inBookshelf = false
        currentBook.value = null
        resetMediaForContentLocked()
    }

    private fun resetMediaForContentLocked() {
        status = Status.STOP
        directUrl = null
        directTitle = null
        durChapterIndex = book?.durChapterIndex ?: 0
        durChapterPos = book?.durChapterPos ?: 0
        durChapter = chapterList?.getOrNull(durChapterIndex)
        readyRequest = null
        durPlayUrl = ""
        durAudioSize = 0
        durCoverUrl = null
        publishedLrcKey = null
        durLrc.value = null
    }

    /** 已装载目录才可接纳媒体，书源和真实章址均须属于当前目标。 */
    internal fun isCurrentChapter(key: BookContentKey, url: String?): Boolean =
        isCatalogReadyFor(key) && url != null && chapterList?.getOrNull(durChapterIndex)?.url == url

    internal fun isCurrentMedia(request: AudioPlayRequest): Boolean =
        request.bookKey?.let { isCurrentChapter(it, request.chapterUrl) } ?: (directUrl == request.url)

    /** 本次媒体已由带身份的 READY 回调接纳，恢复命令不能代替首次接纳。 */
    internal fun isReadyMedia(request: AudioPlayRequest): Boolean = readyRequest === request

    internal fun retireMedia(request: AudioPlayRequest) {
        if (readyRequest === request) readyRequest = null
    }

    /** 第一次 READY 提交引擎实际位置，包含缓冲期间的用户调位。 */
    internal fun onSessionReady(
        request: AudioPlayRequest,
        positionMs: Int,
        duration: Long,
        state: Int,
        current: () -> Boolean,
    ): Boolean {
        val firstReady = progressWriteGate.withStateBlocking {
            if (!current() || !isCurrentMedia(request)) return@withStateBlocking null
            status = state
            if (state == Status.PLAY) {
                request.book?.let { ReadTimeRecorder.start(ReadTimeRecorder.Source.AUDIO, it.name) }
            }
            if (duration > 0 && duration.toInt() != durAudioSize) saveDurChapter(duration)
            if (readyRequest === request) return@withStateBlocking false
            readyRequest = request
            durChapterPos = positionMs
            book?.durChapterIndex = durChapterIndex
            true
        } ?: return false
        if (firstReady && request.bookKey != null) saveRead()
        return true
    }

    /**
     * 目录选章 (宽窄屏/详情返回同一入口): 按点击时冻结的章址在已接纳目录定位。
     *
     * 章址不在当前目录 (章已删/目录未就绪) 拒绝本次选择, 不退回旧序号; 同章 0 重开本章,
     * 同章正位置只调整章内位置 (不重载媒体), 异章按章址两列写库后切章。
     *
     * 判断与提交都在进度门禁内按**当前**真实章址完成 (期间换书/目录重排不会沿用旧序号);
     * 播放器动作 (停播/装载) 在门禁外施加, 不在门内等主线程/引擎。
     *
     * 写库失败不吞: 异常抛给调用方 (页面按既有提示/日志通道反馈), 此时内存状态未改。
     *
     * @return false = 本次选择被拒绝 (内存与库均未变)
     */
    suspend fun selectChapter(selection: ChapterSelection): Boolean {
        cancelProgressSync()
        val chapterUrl = selection.chapterUrl
        val pos = selection.position
        // 门禁内的判断+写库在 IO: 库写会挂起, 不能拿主线程充当持锁段
        val decision: SelectionDecision = withContext(IoDispatcher) {
            progressWriteGate.withLock {
                // 已解绑/换绑 (页面退出、直投等) 的旧点击不改当前播放
                val currentBook = book ?: return@withLock null
                if (!isCatalogReadyFor(selection.bookKey)) return@withLock null
                // 目录与章址都取门内的最新值: 不能拿进函数时的旧序号判断同章或施加定位
                val target = chapterList?.firstOrNull { it.url == chapterUrl } ?: return@withLock null
                if (target.bookUrl != currentBook.bookUrl) return@withLock null
                val index = target.index
                if (index !in 0..<simulatedChapterSize) return@withLock null
                if (playableIndex(index, step = 1) != index) return@withLock null
                val sameChapter = activeChapterUrl == chapterUrl && durChapterIndex == index
                if (sameChapter && pos > 0 && pos == durChapterPos) {
                    return@withLock SelectionDecision.KEEP
                }
                ChapterProgressStore.writeSelection(currentBook, chapterUrl, pos)
                if (sameChapter && pos > 0) return@withLock SelectionDecision.SEEK_IN_CHAPTER
                setChapterTarget(index, pos)
                SelectionDecision.RELOAD
            }
        } ?: return false
        // 门禁外的播放器动作在主线程按序完成: 停旧媒体 + 按新章址装载
        when (decision) {
            SelectionDecision.KEEP -> return true
            SelectionDecision.SEEK_IN_CHAPTER -> withContext(mainDispatcher) { adjustProgress(pos) }
            SelectionDecision.RELOAD -> {
                ReadTimeRecorder.flushAll()
                withContext(mainDispatcher) {
                    stopPlay()
                    loadOrUpPlayUrl()
                }
            }
        }
        return true
    }

    private enum class SelectionDecision { KEEP, SEEK_IN_CHAPTER, RELOAD }

    /**
     * 纯内存换直投意图清理: 解播放侧绑定与停旧媒体均在门禁外 (可能取消/等待会话任务或引擎动作)。
     */
    suspend fun beginDirectContent(url: String, title: String?) {
        cancelProgressSync()
        // 释放绑定不进门禁: 可能取消/等待会话自身任务, 与进度写入门禁互锁
        releasePlayback()
        progressWriteGate.withStateBlocking {
            clearPlaybackTargetLocked()
            durPlayUrl = url
            directUrl = url
            directTitle = title
        }
        // 旧书的听书时长立即收尾; 直投没有可归属的书, 不再计入时长
        ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.AUDIO)
        status = Status.STOP
        // 门禁外实际停旧播放 (主线程/引擎线程); 调用方随后发 play 与本次停播同序
        withContext(mainDispatcher) { stopPlay() }
    }

    // endregion

    var chapterSize = 0
    var simulatedChapterSize = 0
    var chapterList: List<BookChapter>? = null
    var durChapterIndex = 0
    var durChapterPos = 0
    var durChapter: BookChapter? = null

    /** 已接纳当前媒体的章地址; 目录重排后按地址映射新序号。 */
    val activeChapterUrl: String? get() = readyRequest?.chapterUrl

    var durPlayUrl = ""
    var durCoverUrl: String? = null

    /**
     * 一帧音频可视信号: 整体能量 + 各频段幅度。
     *
     * 派发方必须保证每帧都是新实例, 不能改旧实例的字段: 订阅方把"收到一帧"当作
     * "管道还在供数"的依据 (相同数值也必须照常通知), 并用 [bands] 换数组建立重绘依赖。
     *
     * @param energy 整体能量 0~1: 供歌词辉光
     * @param bands 各频段幅度 0~1 (长度 [AudioSpectrum.BAND_COUNT]): 供页面边缘光效按段驱动
     */
    class AudioVisualFrame(
        val energy: Float,
        val bands: FloatArray,
    )

    /**
     * 底层播放器实时音频可视信号。
     *
     * 由底层播放器真实音频物理 PCM 驱动: [AudioVisualFrame.energy] 用于实时调制歌词微弱柔光与
     * 背景流光的呼吸收放, [AudioVisualFrame.bands] 供页面边缘光效按频段分别驱动 (低频、人声、
     * 高频各占不同位置), 两者同源但口径不同。
     *
     * 无频谱能力的端 (桌面走播放器峰值电平、鸿蒙只给整体幅度) 用整体电平填满各段 ——
     * 如实退化, 不伪造频谱。
     *
     * 只在播放器真的产出 PCM 时更新; 暂停后值停在最后一帧, 所以**显示侧自己按播放状态
     * 收到 0**(见 AudioEnergyEnvelope 的两个使用方), 不依赖谁去清零。
     */
    val audioVisual = MutableStateFlow(
        AudioVisualFrame(0f, FloatArray(AudioSpectrum.BAND_COUNT))
    )

    /**
     * 当前章节歌词 (null = 无歌词/未就绪)。
     *
     * 用 StateFlow 而不是 sticky 事件: 歌词是状态不是通知, 订阅即拿到当前值, 换章置 null、
     * 到货置新值, 没有"空列表"这种中间态。当前高亮行不在此处发布 —— 它是
     * (歌词, 播放位置) 的派生量, 由消费方按需求值 (见 [Lrc.indexAt])。
     */
    val durLrc = MutableStateFlow<Lrc?>(null)

    /**
     * 界面当前歌词所属的书与章 (内容身份 + 真实章址)。
     *
     * 按章址而非序号区分: 目录反转/重排后同一序号会指向另一章, 不能沿用上一章歌词；
     * 同一章被重复装载 (播放出错重试、手选歌词等) 时键相同, 据此免去重复清空: 清空再发布
     * 同一份歌词会让界面把歌词行表与高亮索引整体重建 (表现为歌词闪一下)。
     */
    private var publishedLrcKey: Pair<BookContentKey, String>? = null

    /**
     * 跳转信号: [epoch] 每次跳转自增 (驱动歌词调度与车载发布循环重算),
     * [targetMs] 是本次跳转的目标位置 (null = 无跳转目标)。
     *
     * 目标位置与信号同源发布: 播放侧的位置真源要等跳转命令送达才带上目标值, 歌词调度据此在
     * 跳转当帧就按目标定位 (见 [SeekTargetTracker])。
     */
    data class SeekSignal(val epoch: Int, val targetMs: Int? = null)

    val seekSignal = MutableStateFlow(SeekSignal(0))

    /**
     * 跳转目标追踪器 (歌词调度用): 本次重算由新跳转引起时给出目标位置, 其余情况给出 null
     * (调用方回读位置真源)。
     *
     * 纪元与上次相同即该次重算与跳转无关 (暂停/变速/换章/歌词到货); 首次见到信号只记纪元
     * (那是页面/会话打开前留下的目标位置)。
     */
    class SeekTargetTracker {
        private var epoch: Int? = null

        /** [signal] 是新跳转时返回其目标位置, 否则 null。 */
        fun targetOf(signal: SeekSignal): Int? {
            val previous = epoch
            epoch = signal.epoch
            return signal.targetMs.takeIf { previous != null && previous != signal.epoch }
        }
    }

    /** 跳转未落地期间的重算间隔 (毫秒): 位置真源被跳转目标钉住时的唤醒上限。 */
    const val SEEK_POLL_MS = 250L

    /**
     * 歌词调度的下一次唤醒时长 (毫秒): [remainMs] 为到下一行的墙上等待。
     *
     * 跳转尚未被位置真源采纳 ([truthMs] 仍停在 [seekTargetMs]) 时封顶为 [SEEK_POLL_MS] ——
     * 真源抖动或落地判定走超时兜底都能在一个短间隔内被发现; 真源反映引擎真实位置后按行精准睡眠。
     */
    fun lyricWakeUpMs(remainMs: Long, truthMs: Int, seekTargetMs: Int?): Long =
        if (seekTargetMs != null && truthMs == seekTargetMs) {
            remainMs.coerceAtMost(SEEK_POLL_MS)
        } else {
            remainMs
        }

    var durAudioSize = 0
    var inBookshelf = false
    var bookSource: BookSource? = null

    /** 外部直投音频目标 (null = 当前是书籍音频/无目标): 页面/通知点击回跳用。 */
    var directUrl: String? = null
        private set
    var directTitle: String? = null
        private set

    // ---------- Service 派发 (经 AudioPlayCommander 抽象, 平台差异见接口注释) ----------

    fun play() = AudioPlayCommanders.get().play()

    fun stop() {
        AudioPlayCommanders.get().stop()
    }

    fun stopPlay() {
        AudioPlayCommanders.get().stopPlay()
    }

    fun pause() {
        saveRead()
        AudioPlayCommanders.get().pause()
    }

    fun resume() = AudioPlayCommanders.get().resume()

    fun adjustSpeed(adjust: Float) =
        AudioPlayCommanders.get().adjustSpeed(adjust)

    fun adjustProgress(position: Int): Boolean {
        cancelProgressSync()
        val accepted = progressWriteGate.withStateBlocking {
            if (directUrl == null && acceptedBookKey?.let(::isCatalogReadyFor) != true) return@withStateBlocking false
            durChapterPos = position
            true
        }
        if (!accepted) return false
        seekSignal.update { SeekSignal(it.epoch + 1, position) }
        AudioPlayCommanders.get().adjustProgress(position)
        return true
    }

    fun setTimer(minute: Int) {
        val commander = AudioPlayCommanders.get()
        if (commander.isServiceRunning) {
            commander.setTimer(minute)
        } else {
            commander.pendingTimerMinute = minute
            postEvent(EventBus.AUDIO_DS, minute)
        }
    }

    fun addTimer() = AudioPlayCommanders.get().addTimer()

    /**
     * 发布一帧音频可视信号 (能量 + 各频段)。
     *
     * [bands] 会被复制一份, 调用方可以直接传自己复用的数组 (不要依赖“必须拷贝”的口头约定);
     * 传 null 表示该帧没有新的频段值, 沿用上一帧的。
     */
    fun publishVisual(energy: Float, bands: FloatArray?) {
        val previous = audioVisual.value
        audioVisual.value = AudioVisualFrame(energy, bands?.copyOf() ?: previous.bands)
    }

    /**
     * 无频谱能力的端 (桌面 / 鸿蒙): 用整体电平填满各段 —— 如实退化, 不伪造频谱。
     *
     * 也是“没有信号了”(停止/拆链/flush) 的清零入口。
     */
    fun publishLevelOnly(energy: Float) {
        audioVisual.value = AudioVisualFrame(energy, FloatArray(AudioSpectrum.BAND_COUNT) { energy })
    }

    /**
     * 按两个辉光开关与音频页可见性同步底层 offload 策略 (开关切换、页面进出可见态后调用)。
     *
     * 采样旁路常挂, offload 是运行时参数: 页面不可见时一律开 offload 省电, 可见时只在
     * 两个辉光开关都关时才开 (任一开启要取 PCM 供光效使用)。
     */
    fun syncAudioOffload() = AudioPlayCommanders.get().syncAudioOffload()

    /**
     * 音频页当前处于 RESUMED 的页面 id 集合。
     *
     * 用集合而不是单个布尔: 换书时旧页退场与新页进场同帧发生, 两个回调的先后顺序不确定,
     * 单个布尔会被后到的 "离开" 覆盖成不可见; 按 id 记账后结果与顺序无关。
     */
    private val resumedAudioPages = mutableSetOf<Long>()

    /**
     * 记录一个音频页进入/离开可见态 (RESUMED = 栈顶且 app 在前台)。
     *
     * 只有聚合结果翻转时才下发一次策略: 被盖住/退后台算不可见, 回来算可见。
     */
    fun setAudioPageResumed(pageId: Long, resumed: Boolean) {
        val before = resumedAudioPages.isNotEmpty()
        if (resumed) resumedAudioPages += pageId else resumedAudioPages -= pageId
        if (resumedAudioPages.isNotEmpty() != before) syncAudioOffload()
    }

    /** 音频页是否可见 (RESUMED); 没有任何音频页在场时为 false。 */
    fun isAudioPageResumed(): Boolean = resumedAudioPages.isNotEmpty()

    /**
     * 两个辉光开关任一开启即需要 PCM 采样。
     *
     * 这是“要不要关解码省电”的开关判定处: 播放服务、界面开关都只看这里, 不再各自拼条件。
     * 实际是否关 offload 还要叠加页面可见性, 见 [isAudioPageResumed]。
     */
    fun needsAudioPcm(): Boolean {
        val prefs = PreferenceProviders.get()
        return prefs.getBoolean(PreferKey.audioEnergyGlow, PreferKey.audioGlowDefault) ||
            prefs.getBoolean(PreferKey.audioEdgeGlow, PreferKey.audioGlowDefault)
    }

    /**
     * 触发 Service 加载当前章节的播放 URL / 封面 / 歌词。
     * Service 未运行时此调用会启动 Service。
     *
     * 也是"最近媒体播放"记录的写入点: 有声书请求起播/加载时即记账, 引擎在请求之后失败
     * 仍保留该书, 后续按键可重试。
     */
    fun loadOrUpPlayUrl() {
        book?.bookUrl?.takeIf { it.isNotEmpty() }?.let {
            PreferenceProviders.get().putString(PreferKey.lastMediaPlayBookUrl, it)
        }
        if (durPlayUrl.isEmpty()) {
            AudioPlayCommanders.get().loadPlayUrl()
        } else {
            play()
        }
    }

    // ---------- 状态变更 ----------

    fun changePlayMode() {
        playMode = playMode.next()
        postEvent(EventBus.PLAY_MODE_CHANGED, playMode)
    }

    /** 目录重排后按原章址接纳新序号；活动章归属仍只由 READY 登记。 */
    private fun syncActiveChapterIndex(mapped: BookChapter) {
        durChapterIndex = mapped.index
        durChapter = mapped
        book?.durChapterIndex = mapped.index
    }

    /** 新接纳目标替换当前章后，按新目标重新发布章名、位置、时长与上下章可用性。 */
    private fun publishChapterTarget() {
        postEvent(EventBus.AUDIO_SUB_TITLE, durChapter?.title ?: "")
        postEvent(EventBus.AUDIO_SIZE, durAudioSize)
        postEvent(EventBus.AUDIO_PROGRESS, durChapterPos)
    }

    /** 本地音视频书 (含媒体目录书): 目录书的一级子目录是卷, 不是可播章。 */
    private fun isMediaChapterBook(): Boolean = book?.let {
        it.isLocal && (it.isAudio || it.isVideo)
    } == true

    /**
     * 从 [from] 起按 [step] 找最近的非卷章; [wrap] 为真时到边界后从头/尾再扫一轮。
     *
     * 非媒体目录书原样返回 [from], 不改变普通音频书的既有切章行为。
     */
    private fun playableIndex(from: Int, step: Int, wrap: Boolean = false): Int? {
        if (!isMediaChapterBook()) return from
        val list = chapterList ?: return from
        var index = from
        while (index in list.indices) {
            if (!list[index].isVolume) return index
            index += step
        }
        if (!wrap) return null
        val range = if (step > 0) 0..list.lastIndex else list.lastIndex downTo 0
        return range.firstOrNull { !list[it].isVolume }
    }

    /**
     * 选择器前固定在门内取书身份与当前章址 (本地音频书); 返回后按该身份回写。
     */
    fun freezeChapterVariableTarget(): Pair<BookContentKey, String>? =
        progressWriteGate.withStateBlocking {
            val currentBook = book ?: return@withStateBlocking null
            if (!currentBook.isLocal || !currentBook.isAudio) return@withStateBlocking null
            val key = acceptedBookKey ?: return@withStateBlocking null
            if (!isCatalogReadyFor(key)) return@withStateBlocking null
            val chapter = durChapter ?: return@withStateBlocking null
            if (chapter.url.isEmpty()) return@withStateBlocking null
            key to chapter.url
        }

    /**
     * 按固定身份在最新工作目录中更新章级变量并落库; 不改变当前播放章与位置，
     * 返回最新工作副本供门外解析歌词。在架书按身份来源和当前在架状态 PATCH。
     */
    suspend fun saveChapterVariable(
        target: Pair<BookContentKey, String>,
        variableKey: String,
        value: String?,
    ): Pair<Book, BookChapter>? = withContext(IoDispatcher) {
        val (key, chapterUrl) = target
        progressWriteGate.withLock {
            val currentBook = book ?: return@withLock null
            if (!isCatalogReadyFor(key)) return@withLock null
            val list = chapterList ?: return@withLock null
            val index = list.indexOfFirst { it.url == chapterUrl }
            if (index < 0) return@withLock null
            val latest = list[index].copy()
            latest.putVariable(variableKey, value)
            chapterList = list.toMutableList().also { it[index] = latest }
            if (durChapter?.url == chapterUrl) durChapter = latest
            if (inBookshelf) {
                AppDbProviders.get().bookChapterDao.upVariable(
                    currentBook.bookUrl, chapterUrl, latest.variable, key.origin
                )
            }
            currentBook to latest
        }
    }

    /** 解析完成 (门外) 后确认仍属当前章才发布歌词。 */
    fun publishChapterLrc(target: Pair<BookContentKey, String>, lrc: Lrc?): Boolean =
        progressWriteGate.withStateBlocking {
            if (!isCurrentChapter(target.first, target.second)) return@withStateBlocking false
            durLrc.value = lrc?.takeIf { it.lines.isNotEmpty() }
            true
        }

    /** 由装载方在门内取同一批书、来源和完整工作目录，不按旧序号回查其他来源的章节。 */
    internal fun upDurChapter(): BookLoadResult? {
        val book = book ?: return null
        if (!isCatalogReadyFor(book.sessionKey)) return null
        val chapters = chapterList ?: return null
        val chapter = chapters.getOrNull(durChapterIndex) ?: return null
        durChapter = chapter
        durAudioSize = chapter.end?.toInt() ?: 0
        val lrcKey = book.sessionKey to chapter.url
        if (publishedLrcKey != lrcKey) {
            publishedLrcKey = lrcKey
            durLrc.value = null
        }
        postEvent(EventBus.AUDIO_SUB_TITLE, chapter.title)
        postEvent(EventBus.AUDIO_SIZE, durAudioSize)
        postEvent(EventBus.AUDIO_PROGRESS, durChapterPos)
        return BookLoadResult(book, bookSource, chapters)
    }

    /**
     * 应用云端进度: 章节变化则 skipTo 并保留新的 pos, 同章节仅调 adjustProgress。
     * @return true = 本次同步任务认领成功并接受进度; false = 越界/相同进度/任务已被取消或替换。
     */
    fun setProgress(progress: BookProgress, job: Job): Boolean {
        if (progress.durChapterIndex !in 0..<simulatedChapterSize) return false
        if (durChapterIndex == progress.durChapterIndex
            && durChapterPos == progress.durChapterPos
        ) return false
        // 云回调认领本次任务: 已被取消或替换时不得改动进度, 也不得摘走新任务
        if (!progressSyncJob.compareAndSet(job, null)) return false
        if (durChapterIndex != progress.durChapterIndex) {
            // 切章 + 起始位置一次到位: 分两步会把章头位置先落库/落书 (saveRead 与后续赋值竞态),
            // 云端进度下来后从章头起播
            return skipTo(progress.durChapterIndex, progress.durChapterPos)
        }
        return adjustProgress(progress.durChapterPos)
    }

    /** @return false = 越界/无可播章, 未做任何状态变更与装载。 */
    fun skipTo(index: Int, startPos: Int = 0): Boolean {
        cancelProgressSync()
        return switchChapter(startPos) {
            if (index !in 0..<simulatedChapterSize) null else playableIndex(index, step = 1)
        }
    }

    /** 所有切章共用的内存提交。旧媒体失去归属，新媒体要等 READY 才能保存进度。 */
    private fun setChapterTarget(index: Int, pos: Int) {
        readyRequest = null
        durChapterIndex = index
        durChapterPos = pos
        durChapter = chapterList?.getOrNull(index)
        durPlayUrl = ""
        book?.durChapterIndex = index
        book?.durChapterPos = pos
    }

    private fun switchChapter(pos: Int = 0, select: () -> Int?): Boolean {
        val accepted = progressWriteGate.withStateBlocking {
            if (acceptedBookKey?.let(::isCatalogReadyFor) != true) return@withStateBlocking false
            val target = select() ?: return@withStateBlocking false
            setChapterTarget(target, pos)
            true
        }
        if (!accepted) return false
        ReadTimeRecorder.flushAll()
        stopPlay()
        loadOrUpPlayUrl()
        return true
    }

    fun prev() {
        cancelProgressSync()
        switchChapter { if (durChapterIndex <= 0) null else playableIndex(durChapterIndex - 1, step = -1) }
    }

    fun next(request: AudioPlayRequest? = null): Boolean {
        if (request == null) cancelProgressSync()
        return switchChapter {
            if (request != null && readyRequest !== request) return@switchChapter null
            if (simulatedChapterSize <= 0) return@switchChapter null
            when (playMode) {
                PlayMode.LIST_END_STOP -> if (durChapterIndex + 1 < simulatedChapterSize) {
                    playableIndex(durChapterIndex + 1, step = 1)
                } else null
                PlayMode.SINGLE_LOOP -> playableIndex(durChapterIndex, step = 1, wrap = true)
                PlayMode.RANDOM -> playableIndex((0 until simulatedChapterSize).random(), step = 1, wrap = true)
                PlayMode.LIST_LOOP -> playableIndex((durChapterIndex + 1) % simulatedChapterSize, step = 1, wrap = true)
            }
        }
    }

    /**
     * 目录提交边界读取的活动目标: 只有本次真实 READY、书身份一致且 durChapter 与活动 URL
     * 同一章同一索引时才上报 URL+位置; 目标未就绪/索引不一致保持进度不动。
     */
    fun tocProgress(): TocActiveProgress? {
        val request = readyRequest ?: return null
        val chapterUrl = request.chapterUrl ?: return null
        if (!isCurrentMedia(request)) return null
        return TocActiveProgress(chapterUrl, durChapterPos)
    }

    /** 普通进度要求同一媒体仍在播放；交接前在门内固定旧书位置。 */
    fun progressSnapshot(forHandoff: Boolean = false): ChapterProgressSnapshot? =
        progressWriteGate.snapshotBlocking { snapshotLocked(forHandoff) }

    private fun snapshotLocked(forHandoff: Boolean): ChapterProgressSnapshot? {
        val ready = readyRequest ?: return null
        val currentBook = book ?: return null
        val chapterUrl = ready.chapterUrl ?: return null
        if (!isCurrentMedia(ready)) return null
        val chapter = chapterList?.getOrNull(durChapterIndex) ?: return null
        return ChapterProgressSnapshot(
            book = currentBook,
            durChapterIndex = chapter.index,
            durChapterPos = durChapterPos,
            chapter = chapter,
            chapterUrl = chapterUrl,
            stillCurrent = { forHandoff || (readyRequest === ready && isCurrentMedia(ready)) },
            resolveCurrentChapter = {
                if (forHandoff) chapter else chapterList?.firstOrNull { it.url == chapterUrl }
            },
            gate = progressWriteGate,
        )
    }

    /** 只交回本轮脚本实际改动的变量。进度、目录和页面编辑不归停播流程写入。 */
    fun savePlaybackVariables() {
        val initial = mirroredState ?: return
        val current = book ?: return
        val variable = current.variable
        if (!initial.inBookshelf || initial.key != acceptedBookKey || variable == initial.book.variable) return
        saveReadScope.launch {
            try {
                val db = AppDbProviders.get()
                db.runInTransactionSuspending {
                    val latest = db.bookDao.getBook(initial.key.bookUrl) ?: return@runInTransactionSuspending
                    if (!latest.isNotShelf && latest.origin == initial.key.origin && latest.variable == initial.book.variable) {
                        latest.variable = variable
                        db.bookDao.update(latest)
                    }
                }
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("保存音频书籍变量失败\n${e.message}", e)
            }
        }
    }

    fun saveRead() {
        val snapshot = progressSnapshot() ?: return
        saveReadScope.launch { saveReadSnapshot(snapshot) }
    }

    private val finalSave = atomic<Job?>(null)

    internal fun saveFinalPosition(request: AudioPlayRequest, positionMs: Int) {
        val last = progressWriteGate.snapshotBlocking {
            if (readyRequest !== request || !isCurrentMedia(request)) return@snapshotBlocking null
            durChapterPos = positionMs
            snapshotLocked(forHandoff = true).also { readyRequest = null }
        } ?: return
        finalSave.value = saveReadScope.launch { saveReadSnapshot(last) }
    }

    /** 音频进度保存作用域: 进程级, 归音频会话寿命 (换书只换书籍任务, 不换它)。 */
    private val saveReadScope = screenModelScope("音频进度保存", IoDispatcher)

    /**
     * 按固定快照落库并通知书架: 只写库, 不上云 (上云由调用方按原时机另起)。
     */
    suspend fun saveReadSnapshot(snapshot: ChapterProgressSnapshot) {
        // 落库持门禁且事务会挂起: 统一切 IO, 避免主线程持锁等待形成互等
        withContext(IoDispatcher) { ChapterProgressStore.save(snapshot) }
        postEvent(EventBus.UP_BOOKSHELF, snapshot.book.bookUrl)
    }

    /**
     * [saveRead] 的可等待形式: 落库完成才返回。
     *
     * 供退出流程在结束进程前确保当前位置已写回库 (异步版会在进程结束前被截断)。
     */
    suspend fun saveReadAwait() {
        finalSave.value?.join()
        progressSnapshot()?.let { saveReadSnapshot(it) }
    }

    /** 位置和时长只交给实际就绪的媒体；播放器读数在取门禁前采样。 */
    internal fun playPositionChanged(request: AudioPlayRequest, position: Int, duration: Long = 0): Boolean =
        progressWriteGate.withStateBlocking {
            if (readyRequest !== request || !isCurrentMedia(request)) return@withStateBlocking false
            durChapterPos = position
            if (duration > 0 && duration.toInt() != durAudioSize) saveDurChapter(duration)
            true
        }

    private fun saveDurChapter(audioSize: Long) {
        durAudioSize = audioSize.toInt()
        postEvent(EventBus.AUDIO_SIZE, durAudioSize)
        val book = book ?: return
        val chapter = durChapter ?: return
        chapter.end = audioSize
        if (!book.isNotShelf) saveReadScope.launch {
            AppDbProviders.get().bookChapterDao.upEnd(chapter.bookUrl, chapter.url, audioSize, book.origin)
        }
    }

    /**
     * 书籍对应书源。
     *
     * 不用 `Book.getBookSource()`: 那个是 runBlocking 扩展, 而调用方可能从主线程协程进入。
     */
    suspend fun bookSourceOf(book: Book): BookSource? = withContext(IoDispatcher) {
        AppDbProviders.get().bookSourceDao.getBookSource(book.origin)
    }

}

/**
 * 音频页封面兜底值: 书籍封面 (空白视为无)。
 *
 * 封面地址由装载流程产生, 进入页面首帧拿不到; 界面层与页面状态层都以本值为兜底,
 * 取值只此一处, 两处不会走偏。
 */
fun Book.audioCoverFallback(): String? = getDisplayCover()?.takeIf { it.isNotBlank() }
