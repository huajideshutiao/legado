package io.legado.app.ui.book.read

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.help.book.delBookCore
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isType
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.media.RemoteMediaCommand
import io.legado.app.help.media.SystemMediaControl
import io.legado.app.model.ActiveReadAloudHostPorts
import io.legado.app.model.ActiveReadBookRegistry
import io.legado.app.model.AudioPlayCommanders
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.ReadBookPlatforms
import io.legado.app.model.ReadBookShared
import io.legado.app.ui.book.audio.HeadlessAudioPlay
import io.legado.app.ui.root.AppNavigatorProviders
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.isAudioPage
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.postEvent
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.legado.app.help.coroutine.mainDispatcher
import kotlin.concurrent.Volatile

/**
 * 朗读快捷方式 / 朗读媒体键的跨端分派与"无活动阅读页"时的朗读宿主。
 *
 * # 原版形态 (archive d0c42f3242)
 * 快捷方式 `ShortCuts.buildReadAloudShortCutInfo` 给 `AssociationActivity` 塞
 * `action = "readAloud"`, 由它调 `MediaButtonReceiver.readAloud(appCtx, false)`; 媒体键走同一个
 * `readAloud(context, isMediaKey = true)`。该函数的分支顺序 (逐字):
 * ```
 * BaseReadAloudService.isRun         -> 暂停 / 继续 (并连带 AudioPlay.pause/resume)
 * AudioPlayService.isRun             -> 暂停 / 继续
 * isMediaKey && !readAloudByMediaButton -> 不处理
 * 阅读页在 (ReadBookActivity)          -> postEvent(MEDIA_BUTTON, true)      // 交页面切换
 * 音频页在 (AudioPlayActivity)         -> postEvent(MEDIA_BUTTON, true)      // 交页面切换
 * 都不在                              -> ReadAloud.upReadAloudClass()
 *                                        ReadBook.book != null ? ReadBook.readAloud()
 *                                        : appDb.bookDao.lastReadBook?.let {
 *                                              ReadBook.initData(it); ReadBook.clearTextChapter()
 *                                              ReadBook.loadContent(false) { ReadBook.readAloud() } }
 * ```
 * 末段**不打开阅读页**: 只在后台把这本最近阅读的书装到可朗读 (目录 + 正文 + 排版), 再开读。
 *
 * # 本仓为什么缺这一段, 以及这里复用了什么
 * 朗读宿主的章节/位置端口来自**活动阅读实例** ([ActiveReadAloudHostPorts]: 章节数据、位置流、
 * 切章、播控都在那里), 由 [ReadBookViewModelShared] 在 init 挂、onCleared 摘, 而
 * [ReadBookViewModelShared] 一直只由阅读页 ([ReaderScreenModel]) 创建 —— 没有阅读页就没有
 * 任何实例挂端口, 冷启动/后台按朗读键自然什么都不发生。
 *
 * 因此本节不新造任何装载/排版通路, 直接复用阅读页用的同一套编排:
 * [ReadBookShared] (跨平台阅读状态) + [ReadBookViewModelShared] (目录链 → 正文缓存/回源 →
 * ContentProcessor 处理 → 排版 → 回填三章滑窗), 只是没有页面与组合树 —— 朗读取到的仍是
 * 同一条排版产物, 章节换章、位置回写、通知书名/书内 TTS 引擎设置也随实例一起到位。
 * 排版几何取 [ReadBookViewModelShared] 构造参数的默认值 (阅读页会按窗口视口覆盖它)。
 *
 * 会话收束时机: 装载失败 (下次按下重试)、注册表被别的实例接管 (阅读页打开)。
 * 不随朗读结束销毁 —— 与 app 端 `ReadBook` 单例同语义, 朗读停止后实例留在原地待命。
 */
object HeadlessReadAloud {

    /** 一次无头朗读会话: 只持有阅读状态与它的装载编排。 */
    private class Session(
        val scope: CoroutineScope,
        val readBook: ReadBookShared,
        val viewModel: ReadBookViewModelShared,
        /**
         * 冷启动装载的完成信号: 排版就绪置 true, 装载失败/取消/会话作废 (close) 置 false。
         * 服务宿主据此按无任务收场。
         */
        val loadSignal: CompletableDeferred<Boolean> = CompletableDeferred(),
    ) {
        /** 装载任务单次 owner: 重复调用不再起第二份装载。 */
        @Volatile
        var loadJob: Job? = null
    }

    private val lock = SynchronizedObject()

    @Volatile
    private var session: Session? = null

    /** 冷启动分派端登记的文本服务待接管项: 绑定请求 token/目标书地址/目标服务键, 防交错错配。
     *  服务键为跨平台 String (Android 边界传服务类全名, common 不依赖 JVM Class)。 */
    private class PendingServiceStart(
        val token: Long,
        val bookUrl: String,
        val serviceKey: String,
        val book: Book,
    )

    /** 多槽: 异步分派可交错, 各服务实例只认发给自己的待接管项 (读写均持 [lock])。 */
    private val pendingServiceStarts = LinkedHashMap<Long, PendingServiceStart>()

    private var pendingServiceStartSeq = 0L

    /**
     * 朗读快捷方式的共享入口 (对照原版 `MediaButtonReceiver.readAloud(context, isMediaKey = false)`)。
     *
     * 分支顺序与上列原版逐条对齐; `readAloudByMediaButton` 开关只挡媒体键,
     * 快捷方式恒放行, 故不在此列。
     * 朗读在跑时的暂停/继续交 [SystemMediaControl.onRemoteCommand] (朗读优先且连带切换有声书,
     * 与系统播控卡片、桌面任务栏媒体键同一份); 有声书的暂停/继续落到跨平台出口 [AudioPlayShared];
     * 都没有时交 [start]。
     */
    fun startFromShortcut() {
        val platform = ReadBookPlatforms.get()
        val audioRunning = AudioPlayCommanders.getOrNull()?.isServiceRunning == true
        when {
            // 朗读在跑: 暂停 / 继续 (连带切换有声书)
            platform.isReadAloudRun ->
                SystemMediaControl.onRemoteCommand(RemoteMediaCommand.TogglePlayPause)

            // 有声书在跑: 暂停 / 继续 (停止态按停止前的会话重新拉流, 与系统播控同一分支)
            audioRunning -> when (AudioPlayShared.status) {
                Status.PLAY -> AudioPlayShared.pause()
                Status.PAUSE -> AudioPlayShared.resume()
                else -> AudioPlayShared.loadOrUpPlayUrl()
            }

            // 音频页在栈顶: 交页面切换 (AudioPlayScreenModel 订阅 EventBus.MEDIA_BUTTON)
            AppNavigatorProviders.getOrNull()?.currentRoute?.isAudioPage == true ->
                postEvent(EventBus.MEDIA_BUTTON, true)

            // 阅读页在 / 都不在: 由 [start] 分流 (前者交页面, 后者无头起播)
            else -> start()
        }
    }

    /**
     * 按"最近媒体播放"记录精确解析冷启动目标书 (goAsync 短窗口内调用): 读偏好 + 按 URL
     * 精确查书 + 书型过滤; 无记录/已删/不支持书型返回 null。不触碰共享会话/页面事件副作用
     * —— 同步分支已处理正在运行/页面场景, 竞态新会话由服务端 token fail closed 与共享内容
     * 让位校验收场。
     */
    suspend fun resolveColdStartBook(): Book? {
        val bookUrl = PreferenceProviders.get()
            .getStringOrNull(PreferKey.lastMediaPlayBookUrl)
            ?.takeIf { it.isNotEmpty() } ?: return null
        val book = AppDbProviders.get().bookDao.getBook(bookUrl) ?: return null
        return if (book.isAudio || book.isType(BookType.text)) book else null
    }

    /**
     * 冷启动分派端登记文本服务待接管的目标书 (绑定向本服务类分派的请求 token): 服务
     * onCreate 据此识别发给本类的特殊启动并保持存活至接手; onStartCommand 按 token/地址/
     * 服务类精确消费, 分派失败同 token 撤销。仅文本服务需要 (音频服务无实例退出分支依赖)。
     *
     * @return 请求 token (随 coldStart intent 下发; 服务消费与分派撤销都凭它)
     */
    fun registerServiceStart(book: Book, serviceKey: String): Long = synchronized(lock) {
        val token = ++pendingServiceStartSeq
        pendingServiceStarts[token] = PendingServiceStart(token, book.bookUrl, serviceKey, book)
        token
    }

    /** 分派失败撤销预登记 (token 不匹配说明已被新请求顶替, 不动)。 */
    fun unregisterServiceStart(token: Long) {
        synchronized(lock) { pendingServiceStarts.remove(token) }
    }

    /** 是否有发给该服务键的待接管项 (服务 onCreate/startForegroundNotification 据此不退出)。 */
    fun hasPendingServiceStart(serviceKey: String): Boolean = synchronized(lock) {
        pendingServiceStarts.values.any { it.serviceKey == serviceKey }
    }

    /**
     * 精确消费待接管项: token/目标书地址/服务键三项全匹配才返回目标书并摘除;
     * 错配 (旧请求/别类服务/别书) 返回 null, 宿主按无任务收场不接纳。
     */
    fun consumeServiceStart(token: Long, bookUrl: String, serviceKey: String): Book? =
        synchronized(lock) {
            val pending = pendingServiceStarts[token]
            if (pending != null && pending.bookUrl == bookUrl && pending.serviceKey == serviceKey) {
                pendingServiceStarts.remove(token)
                pending.book
            } else null
        }

    /** 只读发给该服务键的待接管项目标书 (不消费): 服务 onCreate/准备态展示用它显示分派目标。 */
    fun peekPendingServiceStart(serviceKey: String): Book? = synchronized(lock) {
        pendingServiceStarts.values.firstOrNull { it.serviceKey == serviceKey }?.book
    }

    /**
     * 无活动阅读页时的"直接起播": 按"最近媒体播放"记录选书 (起播请求入口记账)。
     *
     * 活动阅读实例已挂接 (阅读页开着) 时把按键交给它, 与原版 `LifecycleHelp.isExistActivity
     * (ReadBookActivity)` 分支同义 —— 不再造第二个实例。本对象自己的无头会话不算活动实例,
     * 否则第一次用过之后快捷方式就会永远转给一个不存在的页面。
     *
     * 已有无头会话时按当前进度重开 (对照原版 `ReadBook.book != null ? ReadBook.readAloud()`)。
     */
    fun start() {
        val current = session
        val attached = ActiveReadBookRegistry.current
        if (attached != null && attached !== current?.readBook) {
            ReadBookEvents.postMediaButton(true)
            return
        }
        if (current != null) {
            current.readBook.readAloud()
            return
        }
        launchFromRecord()
    }

    /**
     * 按"最近媒体播放"记录解析起播书: 有声书交 [HeadlessAudioPlay.start] 无头起播,
     * 文本书走无头朗读装载; 其余书型/无记录/书已删不动作。
     */
    private fun launchFromRecord() {
        val scope = screenModelScope("直接起播")
        scope.launch {
            val book = resolveColdStartBook() ?: return@launch
            when {
                book.isAudio -> HeadlessAudioPlay.start(book)
                else -> launchSession(book)
            }
        }
    }

    /**
     * 创建并登记无头会话 (同步): 服务接手与快捷方式装载共用。已有会话先作废 —— 新目标
     * 取代旧目标, 旧装载随其作用域取消, 旧结果不再接纳、写最近记录或起播。
     *
     * 书籍信息 (书源/章数/进度位) 同步装载 (本地查询); 目录/正文/网络装载由 [startLoadJob]
     * 发起。构造即挂朗读端口 (ReadBookViewModelShared.init), 与阅读页同一入口。
     */
    /**
     * 创建并登记无头会话: 服务接手与快捷方式装载共用。已有会话先作废 —— 新目标取代旧目标。
     *
     * 创建与登记在锁内原子 (并发接手时后登记者胜); 书籍信息同步装载在锁外 (本地查询),
     * 装载失败作废本会话再传异常; 发布为原子条件发布 (readBook CAS + viewModel/朗读端口
     * 同一 Main 同步段) —— 初始核对只接受无归属/现有 retained 会话 (cold/替代路径的
     * 期待归属为 null), 发布 CAS 失败即被新阅读实例接管, 作废本会话返回 false,
     * 调用方按无任务收场/交页面。
     */
    suspend fun attachSession(book: Book): Boolean {
        val created = synchronized(lock) {
            val currentSession = session
            val attached = ActiveReadBookRegistry.current
            // 归属核对: 只允许注册表无归属或归属是现有 retained headless 会话自己 (可替代);
            // 新 Reader 等后发意图让位, 不创建/不覆盖 (页面退出交接走 takeOverFromPage 专用路径)
            val replaceable = attached == null || attached === currentSession?.readBook
            if (!replaceable) return false
            session.also { session = null }?.let { close(it) }
            val scope = screenModelScope("无头朗读")
            val readBook = ReadBookShared()
            // 冷创建会话: 构造不发布 viewModel/朗读端口 (避免覆盖并发 Reader 的归属),
            // 三份归属在发布段原子完成
            val viewModel = ReadBookViewModelShared(readBook, scope, deferAttach = true)
            Session(scope, readBook, viewModel).also { session = it }
        }
        try {
            withContext(Dispatchers.Default) {
                created.readBook.loadBook(book)
            }
        } catch (e: Throwable) {
            // 书籍信息装载失败: 会话立即作废 (无已发布归属, 清理无判等风险), 异常再传宿主收场
            close(created)
            throw e
        }
        synchronized(lock) {
            if (session !== created) {
                // 装载书籍信息期间目标已被更新 (新会话已登记): 本次作废, 不覆盖新目标
                close(created)
                return false
            }
        }
        // 三份归属 (readBook 注册表 + viewModel + 朗读端口) 原子发布: Main 同步块与 Reader
        // 页面构造串行无交错, 新 Reader 不会发生于 readBook CAS 与端口发布之间
        var published = false
        withContext(mainDispatcher) {
            synchronized(lock) {
                if (session === created &&
                    ActiveReadBookRegistry.attachIfCurrent(null, created.readBook)
                ) {
                    created.viewModel.attachAsActive()
                    published = true
                }
            }
        }
        if (!published) {
            // 发布被拒 (装载期间/发布时被新阅读实例接管): 作废本会话交页面, 服务按无任务收场;
            // close 的归属判等 detach 不清新实例已建立的归属
            close(created)
            return false
        }
        armSessionWatch(created)
        return true
    }

    /** 挂会话自收尾监控: 阅读页接管与朗读结束后的临时书库残留清理 (随会话作用域)。 */
    private fun armSessionWatch(created: Session) {
        val readBook = created.readBook
        created.scope.launch {
            // 阅读页接手 (注册表换成别的实例) 时收掉无头会话: 端口与状态都由页面提供
            ActiveReadBookRegistry.currentFlow.collect { current ->
                if (current != null && current !== readBook) close(created)
            }
        }
        created.scope.launch {
            // 朗读结束后收掉临时书 (未入架) 的库残留: 页面在朗读活跃期退出时不再删它
            // (那一刻删会把朗读正在读的章节从库里摘掉), 改由持有这本书的会话在朗读结束后按库里
            // 最新状态判一次 —— 期间用户把它加进书架就不会误删。
            ReadBookPlatforms.get().awaitReadAloudStopped()
            val book = readBook.bookValue ?: return@launch
            if (ActiveReadBookRegistry.current !== readBook) return@launch
            val stored = AppDbProviders.get().bookDao.getBook(book.name, book.author) ?: return@launch
            if (stored.isNotShelf) book.delBookCore()
        }
    }

    /**
     * 当前会话的目录/正文装载: 与阅读页同一入口, 排版就绪信号为滑窗当前章被回填
     * (失败也回填, 内容是占位提示页)。未就绪不强行开读 (对照原版 readAloud 对未完成章节
     * 直接返回), 会话作废以便下次按下重试; 就绪后按现有朗读命令起播。
     *
     * 装载必须挂在会话作用域: 会话被顶替/作废 (close) 时随其取消, 不再起播。
     */
    private suspend fun Session.loadToReadyAndStart(): Boolean {
        val chapterIndex = readBook.durChapterIndexValue
        // 与阅读页同一入口装载: 目录(内存/库/回源) → 正文(缓存/回源) → 处理 → 排版
        viewModel.loadChapter(chapterIndex, keepScrollOffset = false)
        val chapter = readBook.curTextChapter.first { it?.chapterIndex == chapterIndex }
        val message = chapter?.pages?.firstOrNull()
        if (chapter == null || message == null || message.isMsgPage) {
            AppLog.put("直接朗读: ${readBook.bookValue?.name} 正文未就绪\n${message?.text.orEmpty()}")
            close(this)
            return false
        }
        // 宿主收场 (等待被取消/会话被作废) 后不再发起起播命令: 挂起恢复后的同步段也核对取消
        currentCoroutineContext().ensureActive()
        readBook.readAloud()
        return true
    }

    /** 发起会话装载 (单次 owner): 已有装载任务在跑时不再重复发起; 就绪后按现有命令起播。 */
    private fun startLoadJob(created: Session) {
        synchronized(lock) {
            if (created.loadJob?.isActive == true) return
            created.loadJob = created.scope.launch {
                try {
                    val ready = try {
                        created.loadToReadyAndStart()
                    } catch (e: CancellationException) {
                        // 取消 (宿主收场/会话作废): 触发方已 close 并完成信号, 仅传播
                        throw e
                    } catch (e: Exception) {
                        // 正常可处理的装载失败: 如实上报, 会话按失败作废 (registry/端口摘除):
                        // 仍是被登记会话时清登记, 下次按键可按记录重新装载; 已被顶替时 close
                        // 的引用判等保证只清自己的资源, 不拆别的会话/阅读实例
                        AppLog.put("直接朗读: ${created.readBook.bookValue?.name} 装载出错\n${e.message}", e)
                        close(created)
                        false
                    }
                    created.loadSignal.complete(ready)
                } finally {
                    // Error 等非业务退出兜底: 等待方不悬挂 (信号已完成的 complete 幂等无效)
                    created.loadSignal.complete(false)
                }
            }
        }
    }

    private suspend fun launchSession(book: Book) {
        // 被新阅读实例接管 (起播间隙用户打开页面): 本次无头起播放弃, 交页面
        if (!attachSession(book)) return
        val created = synchronized(lock) { session } ?: return
        startLoadJob(created)
    }

    /**
     * 冷启动服务请求的装载发起: 单次 owner (重复调用不重起装载), 等待排版就绪或失败/取消。
     * 就绪后按现有朗读命令起播。
     *
     * @return false = 会话缺失/装载失败/异常/被顶替 (服务宿主按无任务收场)
     */
    suspend fun startSessionLoad(): Boolean {
        val created = synchronized(lock) { session } ?: return false
        startLoadJob(created)
        try {
            return created.loadSignal.await()
        } catch (e: CancellationException) {
            // 冷启动宿主收场 (服务 stop/destroy/被新 owner 取代) 取消等待: 会话仍是被登记
            // 目标时作废它 —— 终止装载/摘所有权/不起播, 不留下 Headless 会话或注册表归属;
            // 已被别的阅读实例接管时 close 的引用判等只清本会话资源, 不拆别的实例。
            // 快捷方式路径不经本函数, 其会话生命周期不变; 用户暂停不取消等待, 不误伤。
            synchronized(lock) { if (session === created) close(created) }
            throw e
        }
    }

    /**
     * 阅读页退出且朗读正在运行时调用: 把朗读的数据源交给无头会话。
     *
     * 朗读的章节/位置端口来自阅读实例, 而页面实例随页面销毁; 会话用同一套装载通路按页面退出时的
     * 内存状态 (书 + 进度) 重新装载并接管注册表与端口, 页面因此可以照常清理, 不必为朗读把它们保活。
     *
     * @return true 表示已交给会话 (临时书的库残留清理也随之交给它)
     */
    fun takeOverFromPage(source: ReadBookShared): Boolean {
        val book = source.bookValue ?: return false
        val created = synchronized(lock) {
            // 交接窗口调用栈仍持 source (页面 detach 在本函数返回后): 同步段完成会话创建
            // 与三份归属原子移交, 长耗时/网络装载异步由新会话 scope 处理
            session.also { session = null }?.let { close(it) }
            // 仅当归属仍是正在移交的页面才接管; 已被新 Reader 接管则让位
            // (handedOver=false, 页面照常清理, 新意图优先; close 判等不清新 Reader 归属)
            if (ActiveReadBookRegistry.current !== source) return false
            val scope = screenModelScope("无头朗读")
            val readBook = ReadBookShared()
            val viewModel = ReadBookViewModelShared(readBook, scope, deferAttach = true)
            val created = Session(scope, readBook, viewModel).also { session = it }
            // 调用栈持 source, 核对与 CAS 同主线程同步段无交错: 原子移交 source→headless;
            // 失败 (并发归属已变) 则作废本会话让位, 不覆盖新意图
            if (!ActiveReadBookRegistry.attachIfCurrent(source, readBook)) {
                close(created)
                return false
            }
            viewModel.attachAsActive()
            armSessionWatch(created)
            created
        }
        // 书源/章数与目录/正文装载异步由新会话 scope 处理; 装载失败作废会话 (归属随失败消亡)
        created.scope.launch {
            try {
                created.readBook.loadBook(book)
            } catch (e: CancellationException) {
                // 会话取消 (close 触发方已收场): 保持取消传播, 不当失败处理
                throw e
            } catch (e: Exception) {
                AppLog.put("页面交接朗读装载失败\n${e.message}", e)
                close(created)
                return@launch
            }
            startLoadJob(created)
        }
        return true
    }

    /**
     * 作废会话: 停预下载 + 摘注册表 + 停协程。
     *
     * 预下载跑在自己的作用域 ([ReadBookViewModelShared] 的下载 scope), 不随下面 [CoroutineScope.cancel]
     * 一起停, 必须显式取消。朗读端口与阅读状态留给下一个活动实例接管 (都由注册表按引用判等),
     * 不在此处调 `onCleared` —— 它会顺手删掉未入架的最近阅读书, 而这里可能正被阅读页接手。
     *
     * 会话已被新会话顶替时也要释放自己的资源 (取消协程/摘自己的注册), 否则旧会话的协程无人回收。
     */
    private fun close(target: Session) {
        synchronized(lock) { if (session === target) session = null }
        // 等待装载结果的宿主 (冷启动服务) 按无任务收场; 已就绪的完成值不受影响
        target.loadSignal.complete(false)
        target.viewModel.cancelPreDownloadTask()
        ActiveReadBookRegistry.detach(target.readBook)
        target.viewModel.detachReadAloudPorts()
        target.scope.cancel()
    }
}
