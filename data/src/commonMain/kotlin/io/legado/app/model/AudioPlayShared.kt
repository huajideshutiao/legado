package io.legado.app.model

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
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.model.AudioPlayShared.bookSourceOf
import io.legado.app.model.AudioPlayShared.durLrc
import io.legado.app.model.AudioPlayShared.resetData
import io.legado.app.model.audio.AudioPlayRequest
import io.legado.app.model.audio.AudioSpectrum
import io.legado.app.model.chapter.ChapterProgressSnapshot
import io.legado.app.model.chapter.ChapterProgressSnapshotTicket
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.chapter.ChapterProgressWriteGate
import io.legado.app.model.chapter.ChapterPositionAt
import io.legado.app.model.chapter.SelectionCommitResult
import io.legado.app.model.chapter.resolveChapter
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.postEvent
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * 音频播放跨组件共享状态 + Service 派发包装 (KMP shared/commonMain 版本)。
 *
 * 原 app 端 `io.legado.app.model.AudioPlay` object 整体下沉, app 端通过
 * `typealias AudioPlay = AudioPlayShared` 保持 100+ 调用点零改动。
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
 * # 保留不动的逻辑 (与 app 端完全一致)
 * - 跨 Activity / Service 的可见状态 (book, chapter, durPlayUrl, lrc 等)
 * - 与 state 强耦合的写入操作 (saveRead, saveDurChapter, upDurChapter, playPositionChanged)
 * - 章节切换核心逻辑 (prev/next/skipTo/setProgress, playMode 决定 newIndex)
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
    var book: Book? = null

    /** 已接纳的内容身份 (Main 接纳时落账)。 */
    private var acceptedBookKey: BookContentKey? = null

    /** 实际媒体已就绪的书身份 (只由 tagged READY 登记). */
    private var readyBookKey: BookContentKey? = null

    /** 真正发出 READY 的媒体 attempt; 用于禁止旧媒体借当前全局状态认领。 */
    private var readyAttempt: Long? = null

    /** 该 attempt 冻结的真实章节地址; 目录重排后按 URL 映射当前目标, 不持章对象。 */
    private var readyChapterUrl: String? = null

    /** 内容会话代次: 只在换书/换源/新内容接纳时递增, 不随切章/暂停变化。 */
    var contentSessionEpoch = 0L
        private set

    /** 普通进度快照的选择意图门禁: 显式切章/重选与普通写入按音频会话串行。 */
    private val progressWriteGate = ChapterProgressWriteGate()

    /** 跨会话也唯一的媒体 attempt 编号; 只做身份, 不参与播放状态。 */
    private val attemptIds = atomic(0L)
    fun nextAttemptId(): Long = attemptIds.incrementAndGet()

    /** 用户显式切章/重选的章节地址; 只按本次 attempt 的 URL 与当前目标定位解除 detach。 */
    private var pendingChapterSelectionUrl: String? = null

    /** 旧内容交接已退休普通写权; 旧媒体迟到的 READY 不得重新接纳。 */
    @Volatile
    private var progressWriteRetired = false

    /** 新内容被接纳: 旧书的就绪身份作废 (目录/媒体尚未就绪)。 */
    fun acceptContent(key: BookContentKey) = progressWriteGate.withStateBlocking {
        acceptContentLocked(key)
    }

    /** [acceptContent] 的门内写块: 调用方须已持 [progressWriteGate]。 */
    private fun acceptContentLocked(key: BookContentKey) {
        // 同内容重入时旧媒体仍是真实已就绪目标: 取消此前被中止的交接门禁。
        val sameReadyTarget = acceptedBookKey == key &&
            readyBookKey == key &&
            readyChapterUrl != null &&
            activeChapterUrl == readyChapterUrl &&
            pendingChapterSelectionUrl == null
        if (sameReadyTarget) progressWriteRetired = false
        if (acceptedBookKey != key) {
            contentSessionEpoch++
            readyAttempt = null
            readyChapterUrl = null
        }
        acceptedBookKey = key
        directUrl = null
        directTitle = null
        // 同内容重入保持原就绪身份 (媒体未重装)
        if (readyBookKey != key) {
            readyBookKey = null
        }
        pendingChapterSelectionUrl = null
    }

    /**
     * 仅由 tagged attempt READY 调用: 登记的是发起该媒体的冻结请求, 而不是回调时的全局书/章。
     * 当前已接纳内容已换代时直接忽略, 旧媒体 READY 不能改新书的就绪身份。
     */
    fun onSessionReady(request: AudioPlayRequest) {
        if (progressWriteRetired) return
        progressWriteGate.withStateBlocking {
        val key = request.bookKey ?: request.book?.let { BookContentKey(it.bookUrl, it.origin) }
        if (key != null && acceptedBookKey != key) return@withStateBlocking
        // 目录选章提交中/等待定位: 旧 attempt 的章址不等当前选定地址必须拒绝,
        // 不能在 gate 释放间隙把旧章重新发布为活动章
        if (pendingChapterSelectionUrl != null && request.chapterUrl != pendingChapterSelectionUrl) {
            return@withStateBlocking
        }
        readyBookKey = key
        readyAttempt = request.id
        readyChapterUrl = request.chapterUrl
        activeChapterUrl = request.chapterUrl
        // 只有显式重选的真实新 attempt READY 才恢复; 按 URL 与当前目录映射定位,
        // 不比较跨目录不稳定的章对象或发起时的旧 index。
        val selectedUrl = pendingChapterSelectionUrl
        if (selectedUrl != null && request.chapterUrl == selectedUrl) {
            val selectedChapter = chapterList?.firstOrNull { it.url == selectedUrl }
            if (selectedChapter != null) {
                // READY 是新 attempt 的唯一接纳点: 按当前目录的 URL 映射恢复目标序号,
                // 不沿用发起选择时可能已被目录重排替换的旧 index。
                durChapterIndex = selectedChapter.index
                durChapter = selectedChapter
                book?.durChapterIndex = selectedChapter.index
                if (progressDetached) progressDetached = false
                pendingChapterSelectionUrl = null
            }
        }
        }
    }

    /** 最新目录选章请求的交接代次 (fresh 固定槽消费才设置; 页内选章/直投/换书作废)。 */
    @Volatile
    var tocRequestGeneration: Long? = null

    fun progressGate(): ChapterProgressWriteGate = progressWriteGate

    fun <T> progressSnapshotState(
        bypassSelection: Boolean = false,
        block: (ChapterProgressSnapshotTicket) -> T,
    ): T = progressWriteGate.snapshotBlocking(bypassSelection, block)

    /** 目录选章进度提交: owner 门禁内核验本请求仍是最新接纳、真实活动章已是所选则零写
     *  保持; 否则 await 两列 PATCH, 成功同锁内失效旧活动章并冻结选定地址 (旧 attempt
     *  READY 在 onSessionReady 按冻结地址拦截), 失败内存状态完全不改并返回 [Failed]。
     *  整段在非 Main 调度器执行 (原语内切 Default): 锁跨 IO, 避免 Main 段 withStateBlocking
     *  的 runBlocking 与本段互等。 */
    /** [isNewContent] = 换内容接纳: 新书目录尚未装载, TOC raw index 直接两列写库,
     *  不用旧书 chapterList/playableIndex/simulatedChapterSize 推导或判同章 (旧 READY
     *  与新书无关); 新书可播映射与定位仍由既有 loader 在新目录 READY 后完成。 */
    suspend fun commitTocSelection(
        bookUrl: String,
        index: Int,
        pos: Int,
        generation: Long?,
        isNewContent: Boolean = false,
    ): SelectionCommitResult = ChapterProgressStore.commitChapterSelection(
        progressWriteGate,
        isLatestRequest = { generation == null || tocRequestGeneration == generation },
        isRealSameChapter = sameChapter@{
            if (isNewContent) return@sameChapter null
            val target = playableIndex(index, step = 1)
            if (target != null && activeChapterUrl != null &&
                chapterList?.getOrNull(target)?.url == activeChapterUrl
            ) ChapterPositionAt(durChapterIndex, durChapterPos) else null
        },
        write = {
            if (isNewContent) {
                AppDbProviders.get().bookDao.upDurChapter(bookUrl, index, pos)
            } else {
                if (index !in 0..<simulatedChapterSize) {
                    throw IllegalStateException("目录选章超出可播范围")
                }
                val target = playableIndex(index, step = 1)
                    ?: throw IllegalStateException("目录选章无可播目标")
                AppDbProviders.get().bookDao.upDurChapter(bookUrl, target, pos)
            }
        },
        onCommittedLocked = {
            activeChapterUrl = null
            if (!isNewContent) {
                pendingChapterSelectionUrl = playableIndex(index, step = 1)
                    ?.let { chapterList?.getOrNull(it)?.url }
            }
        },
    )

    /** 旧内容退休时先关闭普通写权; 交接票据仍可完成旧内容的最后一次保存。 */
    fun invalidateProgressWrite(retireTocSelection: Boolean = false) {
        progressWriteGate.withStateBlocking {
            if (retireTocSelection) tocRequestGeneration = null
            progressWriteRetired = true
            // 同一门禁内解除当前章归属: 退休后的普通快照读不到旧 READY 目标
            activeChapterUrl = null
        }
    }

    /** 交接退休窗口内的旧媒体终止事件不得再推进旧内容。 */
    fun isProgressWriteRetired(): Boolean = progressWriteRetired

    /** 交接快照归属: 旧『实际已就绪身份』。 */
    val readyIdentity: BookContentKey? get() = readyBookKey

    /** 交接边界可核验的真实 READY attempt。 */
    val readyAttemptIdentity: Long? get() = readyAttempt

    /** 交接边界可核验的真实已接纳章地址 (不暴露章对象)。 */
    val readyChapterUrlIdentity: String? get() = readyChapterUrl

    /** 已接纳内容身份 (失败目录/未接纳为 null)。 */
    val acceptedIdentity: BookContentKey? get() = acceptedBookKey

    /**
     * 纯内存换内容清理 (Main): 只停旧媒体并清旧业务归属, 服务与后台 scope 不动。
     * 请求书仅作轻量展示, 不登记为已生效。
     */
    fun beginContentSwitch(requestedBook: Book) = progressWriteGate.withStateBlocking {
        contentSessionEpoch++
        progressWriteRetired = true
        stopPlay()
        progressWriteRetired = false
        status = Status.STOP
        book = requestedBook
        progressDetached = false
        pendingChapterSelectionUrl = null
        chapterList = null
        bookSource = null
        durChapter = null
        durChapterIndex = requestedBook.durChapterIndex
        durChapterPos = requestedBook.durChapterPos
        activeChapterUrl = null
        chapterSize = 0
        simulatedChapterSize = 0
        durPlayUrl = ""
        durAudioSize = 0
        publishedLrcKey = null
        durLrc.value = null
        acceptedBookKey = null
        readyBookKey = null
        readyAttempt = null
        readyChapterUrl = null
        directUrl = null
        directTitle = null
        }

    var chapterSize = 0
    var simulatedChapterSize = 0
    var chapterList: List<BookChapter>? = null
    var durChapterIndex = 0
    var durChapterPos = 0
    var durChapter: BookChapter? = null

    /** 已接纳当前媒体的章地址; 目录重排后按地址映射新序号。 */
    var activeChapterUrl: String? = null
        private set

    /** 目录重扫删了当前章: 会话保持当前媒体, 关闭前不再落库进度; 切到新目录里的章后解除。 */
    var progressDetached = false
        private set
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
     * 界面当前歌词所属的书与章。
     *
     * 同一章被重复装载 (播放出错重试等) 时据此免去重复清空: 清空再发布同一份歌词会让界面
     * 把歌词行表与高亮索引整体重建 (表现为歌词闪一下)。
     */
    private var publishedLrcKey: Pair<String, Int>? = null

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

    /** 接纳外部直投音频: 清书籍态、不建书不落库, 只把地址交给播放会话。 */
    fun beginDirectContent(url: String, title: String?) = progressWriteGate.withStateBlocking {
        progressWriteRetired = true
        contentSessionEpoch++
        stopPlay()
        progressWriteRetired = false
        // 旧书的听书时长到此收尾; 直投没有可归属的书, 不再计入时长
        ReadTimeRecorder.end(ReadTimeRecorder.Source.AUDIO)
        status = Status.STOP
        book = null
        chapterList = null
        bookSource = null
        durChapter = null
        durChapterIndex = 0
        durChapterPos = 0
        activeChapterUrl = null
        chapterSize = 0
        simulatedChapterSize = 0
        durPlayUrl = url
        durCoverUrl = null
        durAudioSize = 0
        publishedLrcKey = null
        durLrc.value = null
        inBookshelf = false
        pendingChapterSelectionUrl = null
        acceptedBookKey = null
        readyBookKey = null
        readyAttempt = null
        readyChapterUrl = null
        directUrl = url
        directTitle = title
        }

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

    fun adjustProgress(position: Int) {
        durChapterPos = position
        seekSignal.update { SeekSignal(it.epoch + 1, position) }
        AudioPlayCommanders.get().adjustProgress(position)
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

    suspend fun upData(book: Book, source: BookSource?) {
        // 同书同源重入的复用前提: 本次完整目录数量、目标章索引、目标章 URL 三者全同
        // (chapterList 已由接纳块先换成新列表; chapterSize 与 durChapter 仍是旧事实)
        val targetChapter = chapterList?.getOrNull(book.durChapterIndex)
        if (durChapterIndex != book.durChapterIndex ||
            this.book?.bookUrl != book.bookUrl ||
            chapterSize != chapterList?.size ||
            (!progressDetached && durChapter?.url != targetChapter?.url)
        ) {
            resetData(book, source)
            return
        }
        // 重进同书不走 resetData (它会 stop() 打断播放), 但书籍快照要换成新的。
        // 原版 upData 也不写 this.book —— 这里刻意加, 因为目录弹窗现在收
        // AudioPlayShared.book 作"现行书籍"(换源后 route 快照的 bookUrl 已失效),
        // 而目录的显示上界读 book.totalChapterNum: 单例里的书一陈旧, 新增章节就被截掉
        this.book = book
        // 目录已就位时重算章节计数, 否则 simulatedChapterSize 停留在
        // 旧值(首次进入目录未就绪时为 0), 播放完 next() 静默 return → 不切下一首 (对照 origin resetData)
        if (!chapterList.isNullOrEmpty()) {
            chapterSize = chapterList!!.size
            simulatedChapterSize = if (book.readSimulating()) {
                book.simulatedTotalChapterNum()
            } else {
                chapterList!!.size
            }
        }
        durCoverUrl?.let { postEvent(EventBus.AUDIO_COVER, it) }
        postEvent(EventBus.AUDIO_PROGRESS, durChapterPos)
    }

    /**
     * @param source 书籍对应书源, 由调用方从书籍装载流程取得
     * @param expectedEpoch 非空时门内校验内容代次; 不一致不改变任何状态返回 false。
     * @param acceptKey 非空时门内先按该身份接纳内容 (换书必换代), 与 [acceptContent] 同一写块。
     * @param resolveChapter false = 不在此处解析当前章 (交服务装载链)。
     * @return false = 内容代次已变 (让位), 未写入任何状态。
     */
    suspend fun resetData(
        book: Book,
        source: BookSource?,
        loadedChapterList: List<BookChapter>? = null,
        expectedEpoch: Long? = null,
        acceptKey: BookContentKey? = null,
        resolveChapter: Boolean = true,
    ): Boolean {
        // DB 查询在门禁外完成: 门禁内的状态变更不挂起, 避免阻塞 Main 上的阻塞取锁调用
        // 目录已在手时章节数直接用列表长度 (于后文), 不再查库
        val chapterCount = if (loadedChapterList == null) {
            withContext(IoDispatcher) {
                AppDbProviders.get().bookChapterDao.getChapterCount(book.bookUrl)
            }
        } else 0
        val epoch: Long? = progressWriteGate.withState {
        if (expectedEpoch != null && contentSessionEpoch != expectedEpoch) return@withState null
        acceptKey?.let { acceptContentLocked(it) }
        if (acceptKey != null) inBookshelf = !book.isNotShelf
        contentSessionEpoch++
        progressWriteRetired = true
        // 换书/换源只停当前播放, 服务保持存活接着装新书: 停服务会让平台在销毁回调与下一条命令
        // 之间复用同一个服务实例, 而播放器已随销毁释放, 后续装载与起播会全部落在已释放的播放器上
        stopPlay()
        progressWriteRetired = false
        status = Status.STOP
        this.book = book
        progressDetached = false
        pendingChapterSelectionUrl = null
        activeChapterUrl = null
        readyBookKey = null
        readyAttempt = null
        readyChapterUrl = null
        ReadTimeRecorder.setBook(ReadTimeRecorder.Source.AUDIO, book.name)
        if (loadedChapterList != null) {
            chapterList = loadedChapterList
        } else if (chapterList?.firstOrNull()?.bookUrl != book.bookUrl) {
            chapterList = null
        }
        chapterSize = chapterList?.size ?: chapterCount
        simulatedChapterSize =
            if (book.readSimulating()) book.simulatedTotalChapterNum() else chapterSize
        bookSource = source
        durChapterIndex = book.durChapterIndex
        durChapterPos = book.durChapterPos
        durPlayUrl = ""
        durAudioSize = 0
        directUrl = null
        directTitle = null
        postEvent(EventBus.AUDIO_BUFFER_PROGRESS, 0)
        contentSessionEpoch
        } ?: return false
        // resolveChapter 可能查库, 放到门禁外; 内容会话已换代则丢弃这次解析
        if (resolveChapter) upDurChapter(epoch)
        return true
    }

    /**
     * 目录到货后同步章节计数 (对齐 [resetData] 语义, 参照 ReadBook.updateChapterList)。
     *
     * 进入播放页时若 DB 无目录, [resetData] 只能把 simulatedChapterSize 算到 0,
     * 切章按钮可用性与 skipTo 边界会永久失效; 异步回源成功后必须调用本函数重算。
     */
    fun updateChapterList(list: List<BookChapter>) = progressWriteGate.withStateBlocking {
        updateChapterListLocked(list)
    }

    /** 目录加载后只发布列表, 不重算计数 (upData 的复用判定依赖旧 chapterSize)。 */
    fun applyLoadedChapterList(list: List<BookChapter>?) = progressWriteGate.withStateBlocking {
        chapterList = list
    }

    /** 调用方已持 owner 门禁时使用。 */
    fun updateChapterListLocked(list: List<BookChapter>) {
        val cur = book ?: return
        // 换书竞态防护: 目录与当前书不匹配时忽略 (对齐 resetData 的 bookUrl 校验),
        // 防旧书回源协程晚到污染新书的计数/目录
        if (list.firstOrNull()?.bookUrl != cur.bookUrl) return
        val currentUrl = activeChapterUrl ?: durChapter?.url
        if (currentUrl != null && list.none { it.url == currentUrl }) {
            // 目录交换后当前媒体已不在新目录: 旧会话不再落库进度。
            // 之后 URL 再出现也不能自动解除 detach, 只有新媒体的真实 READY 才恢复。
            progressDetached = true
        }
        chapterList = list
        chapterSize = list.size
        // 模拟追读按日解锁章节数 (与 resetData 一致)
        simulatedChapterSize = if (cur.readSimulating()) {
            cur.simulatedTotalChapterNum()
        } else {
            list.size
        }
    }

    /**
     * 目录重排后按章址把当前播放索引同步到新目录 (目录更新按 url 映射新旧 index)。
     *
     * 当前章址不在新目录时保持当前媒体不动, 只标记不再落库进度 (旧章已从目录删除):
     * 关闭后重新打开读已重置的第一可播放章与章内位置。
     */
    fun syncActiveChapterIndex() {
        val currentUrl = activeChapterUrl ?: durChapter?.url ?: return
        val list = chapterList ?: return
        val mapped = list.indexOfFirst { it.url == currentUrl }
        if (mapped < 0) {
            progressDetached = true
            return
        }
        durChapterIndex = mapped
        durChapter = list[mapped]
        activeChapterUrl = currentUrl
        book?.durChapterIndex = mapped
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
     * 落库章节变量 (当前实现是章级手选歌词引用); 未入架书只改内存。
     */
    suspend fun saveChapterVariable(chapter: BookChapter) {
        durChapter = chapter
        chapterList?.let { list ->
            val index = list.indexOfFirst { it.url == chapter.url }
            if (index >= 0 && list[index] !== chapter) {
                chapterList = list.toMutableList().also { it[index] = chapter }
            }
        }
        val book = book ?: return
        if (!inBookshelf) return
        withContext(IoDispatcher) {
            AppDbProviders.get().bookChapterDao.upVariable(
                book.bookUrl, chapter.url, chapter.variable
            )
        }
    }

    suspend fun upDurChapter(expectedContentEpoch: Long? = null) {
        val book = book ?: return
        // 内存目录优先, 库兜底 (实现已收敛至 resolveChapter, 四模式共用; 原 chapterList?.get()
        // 在目录滞后于 durChapterIndex 时会抛 IndexOutOfBounds)
        val resolved = withContext(IoDispatcher) {
            resolveChapter(book, durChapterIndex, chapterList)
        }
        // resetData 解析期间内容已换代: 旧解析结果不得覆盖新书/新源状态
        if (expectedContentEpoch != null && contentSessionEpoch != expectedContentEpoch) return
        durChapter = resolved
        durAudioSize = durChapter?.end?.toInt() ?: 0
        val lrcKey = book.bookUrl to durChapterIndex
        if (publishedLrcKey != lrcKey) {
            publishedLrcKey = lrcKey
            durLrc.value = null
        }
        val title = durChapter?.title ?: appString(AppStringKey.data_loading)
        postEvent(EventBus.AUDIO_SUB_TITLE, title)
        postEvent(EventBus.AUDIO_SIZE, durAudioSize)
        postEvent(EventBus.AUDIO_PROGRESS, durChapterPos)
    }

    /**
     * 应用云端进度: 章节变化则 skipTo 并保留新的 pos, 同章节仅调 adjustProgress
     */
    fun setProgress(progress: BookProgress) {
        if (progress.durChapterIndex >= simulatedChapterSize) return
        if (durChapterIndex == progress.durChapterIndex
            && durChapterPos == progress.durChapterPos
        ) return
        if (durChapterIndex != progress.durChapterIndex) {
            // 切章 + 起始位置一次到位: 分两步会把章头位置先落库/落书 (saveRead 与后续赋值竞态),
            // 云端进度下来后从章头起播
            skipTo(progress.durChapterIndex, progress.durChapterPos)
        } else {
            adjustProgress(progress.durChapterPos)
        }
    }

    /** @return false = 施加资格核验失败 (被更新选择取代), 未做任何状态变更与装载。 */
    fun skipTo(index: Int, startPos: Int = 0, expectedGeneration: Long? = null): Boolean {
        if (index !in 0..<simulatedChapterSize) return false
        val target = playableIndex(index, step = 1) ?: return false
        ReadTimeRecorder.flushAll()
        var claimed = false
        progressWriteGate.withStateBlocking {
            if (expectedGeneration != null) {
                // post-commit 施加资格: 本请求仍是最新接纳才认领施加, 被更新选择取代则
                // 不停播不写状态不清最新代次 (其提交接手施加)
                if (tocRequestGeneration != expectedGeneration) return@withStateBlocking
            } else {
                // 页内选章是最新接纳者: 与提交事务同一门禁排序, 使在飞目录选章 handoff 请求失权
                tocRequestGeneration = null
            }
            claimed = true
            stopPlay()
            pendingChapterSelectionUrl = chapterList?.getOrNull(target)?.url
            durChapterIndex = target
            durChapterPos = startPos
            book?.durChapterPos = startPos
            book?.durChapterIndex = target
            durPlayUrl = ""
        }
        if (!claimed) return false
        saveRead()
        AudioPlayCommanders.get().loadPlayUrl()
        return true
    }

    fun prev() {
        if (durChapterIndex <= 0) return
        val target = playableIndex(durChapterIndex - 1, step = -1) ?: return
        ReadTimeRecorder.flushAll()
        progressWriteGate.withStateBlocking {
            // 页内选章是最新接纳者: 与提交事务同一门禁排序, 使在飞目录选章 handoff 请求失权
            tocRequestGeneration = null
            stopPlay()
            pendingChapterSelectionUrl = chapterList?.getOrNull(target)?.url
            durChapterIndex = target
            durChapterPos = 0
            durPlayUrl = ""
            // 同步落到 book (saveRead 是 async 落库): doLoadPlayUrl 的章节作废校验
            // (chapter.index != book.durChapterIndex) 读 book 即时值, 不同步会误判新章
            // 作废 → LOADING 残留无限转圈 (对齐 skipTo 的同步写法)
            book?.durChapterIndex = durChapterIndex
            book?.durChapterPos = durChapterPos
        }
        saveRead()
        AudioPlayCommanders.get().loadPlayUrl()
    }

    fun next(): Boolean {
        // 目录未就绪/为空时 RANDOM 分支 `(0 until 0).random()` 会抛异常, 防御
        if (simulatedChapterSize <= 0) return false
        val newIndex = when (playMode) {
            PlayMode.LIST_END_STOP ->
                if (durChapterIndex + 1 < simulatedChapterSize) {
                    playableIndex(durChapterIndex + 1, step = 1, wrap = false) ?: return false
                } else return false
            PlayMode.SINGLE_LOOP -> playableIndex(durChapterIndex, step = 1, wrap = true) ?: return false
            PlayMode.RANDOM -> playableIndex(
                (0 until simulatedChapterSize).random(), step = 1, wrap = true
            ) ?: return false
            PlayMode.LIST_LOOP -> playableIndex(
                (durChapterIndex + 1) % simulatedChapterSize, step = 1, wrap = true
            ) ?: return false
        }
        ReadTimeRecorder.flushAll()
        progressWriteGate.withStateBlocking {
            // 页内选章是最新接纳者: 与提交事务同一门禁排序, 使在飞目录选章 handoff 请求失权
            tocRequestGeneration = null
            stopPlay()
            pendingChapterSelectionUrl = chapterList?.getOrNull(newIndex)?.url
            durChapterIndex = newIndex
            durChapterPos = 0
            durPlayUrl = ""
            // 同步落到 book (saveRead 是 async 落库): 同 prev(), 防 doLoadPlayUrl 的
            // 章节作废校验误判 → LOADING 残留无限转圈 (对齐 skipTo 的同步写法)
            book?.durChapterIndex = durChapterIndex
            book?.durChapterPos = durChapterPos
        }
        saveRead()
        AudioPlayCommanders.get().loadPlayUrl()
        return true
    }

    /**
     * 目录提交边界读取的活动目标: 只有本次真实 READY、书身份一致且 durChapter 与活动 URL
     * 同一章同一索引时才上报 URL+位置; 目标未就绪/索引不一致保持进度不动。
     */
    fun tocProgress(): TocActiveProgress {
        val key = readyBookKey
        if (key == null || key != acceptedBookKey) return TocActiveProgress.Preserve
        val attempt = readyAttempt ?: return TocActiveProgress.Preserve
        val currentBook = book ?: return TocActiveProgress.Preserve
        if (currentBook.bookUrl != key.bookUrl || currentBook.origin != key.origin) {
            return TocActiveProgress.Preserve
        }
        val chapterUrl = readyChapterUrl ?: return TocActiveProgress.Preserve
        if (activeChapterUrl != chapterUrl) return TocActiveProgress.Preserve
        if (progressDetached) {
            return TocActiveProgress.Reset(chapterUrl, attempt)
        }
        val chapter = chapterList?.firstOrNull { it.url == chapterUrl }
            ?: return TocActiveProgress.Preserve
        if (chapter.index != durChapterIndex) return TocActiveProgress.Preserve
        return TocActiveProgress.Active(chapterUrl, durChapterPos, attempt)
    }

    /**
     * 实际已生效目标的进度快照 (仅媒体已就绪且书/目录仍属当前已接纳目标时拍摄)。
     * 普通保存还要求没有待完成的选择意图; 交接快照只认真实旧 READY, 不受普通意图令牌影响。
     */
    fun progressSnapshot(forHandoff: Boolean = false): ChapterProgressSnapshot? =
        progressWriteGate.snapshotBlocking(bypassSelection = forHandoff) { ticket ->
            if (progressDetached) return@snapshotBlocking null
            if (!forHandoff && pendingChapterSelectionUrl != null) return@snapshotBlocking null
            val key = readyBookKey
            if (key == null || key != acceptedBookKey) return@snapshotBlocking null
            val currentBook = book ?: return@snapshotBlocking null
            if (currentBook.bookUrl != key.bookUrl || currentBook.origin != key.origin) {
                return@snapshotBlocking null
            }
            val chapterUrl = readyChapterUrl ?: return@snapshotBlocking null
            if (activeChapterUrl != chapterUrl) return@snapshotBlocking null
            val chapter = chapterList?.firstOrNull { it.url == chapterUrl }
                ?: return@snapshotBlocking null
            if (chapter.bookUrl != key.bookUrl) return@snapshotBlocking null
            val index = chapter.index
            if (index != durChapterIndex) return@snapshotBlocking null
            ChapterProgressSnapshot(
                book = currentBook,
                durChapterIndex = index,
                durChapterPos = durChapterPos,
                chapter = chapter,
                chapterUrl = chapterUrl,
                stillCurrent = { !progressDetached },
                writeTicket = ticket,
            )
        }

    fun saveRead() {
        val snapshot = progressSnapshot() ?: return
        saveReadScope.launch { saveReadSnapshot(snapshot) }
    }

    /** 音频进度保存作用域: 进程级, 归音频会话寿命 (换书只换书籍任务, 不换它)。 */
    private val saveReadScope = screenModelScope("音频进度保存", IoDispatcher)

    /**
     * 按固定快照落库并通知书架: 只写库, 不上云 (上云由调用方按原时机另起)。
     */
    suspend fun saveReadSnapshot(snapshot: ChapterProgressSnapshot) {
        if (progressDetached) return
        ChapterProgressStore.save(snapshot)
        postEvent(EventBus.UP_BOOKSHELF, snapshot.book.bookUrl)
    }

    /**
     * [saveRead] 的可等待形式: 落库完成才返回。
     *
     * 供退出流程在结束进程前确保当前位置已写回库 (异步版会在进程结束前被截断)。
     */
    suspend fun saveReadAwait() {
        val snapshot = progressSnapshot() ?: return
        saveReadSnapshot(snapshot)
    }

    /**
     * 保存章节长度
     */
    fun saveDurChapter(audioSize: Long) {
        val book = book ?: return
        val chapter = durChapter ?: return
        durAudioSize = audioSize.toInt()
        chapter.end = audioSize
        Coroutine.async {
            // 只 PATCH end 列; 整行 update 会冲掉正文解析等并发写入的章节字段
            if (!book.isNotShelf) {
                AppDbProviders.get().bookChapterDao.upEnd(chapter.bookUrl, chapter.url, audioSize)
            }
        }
    }

    fun playPositionChanged(position: Int) {
        durChapterPos = position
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
