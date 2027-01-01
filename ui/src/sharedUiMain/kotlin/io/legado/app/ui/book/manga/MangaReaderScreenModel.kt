package io.legado.app.ui.book.manga

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Bookmark
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.model.chapter.ChapterLoadState
import io.legado.app.ui.book.manga.config.MangaColorFilterConfig
import io.legado.app.ui.book.manga.config.MangaFooterConfig
import io.legado.app.ui.book.manga.entities.BaseMangaPage
import io.legado.app.ui.book.manga.entities.MangaCellState
import io.legado.app.ui.book.manga.entities.MangaPage
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.book.read.config.ClickActionConfig
import io.legado.app.ui.book.read.page.provider.ChapterContentParserShared
import io.legado.app.ui.book.read.page.readClickActionConfig
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.GSON
import io.legado.app.utils.format
import io.legado.app.utils.formatTimeOfDay
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.math.abs

/** 正文 <img> src 提取 (对照 app 端 BookHelp.flowImages: 同一解析器 + 跳过空 src)。 */
private fun sharedFlowImages(content: String): Flow<String> =
    ChapterContentParserShared.extractImages(content)
        .map { it.src }
        .filter { it.isNotBlank() }
        .asFlow()

/**
 * 漫画阅读页 shared ScreenModel: 适配 [MangaReaderViewModelShared] 各 StateFlow
 * 为统一 [MangaReaderUiState], 供 [MangaReaderScreenContent] 消费。
 *
 * 图片提取 ([MangaImageExtractor]) 默认走 [ChapterContentParserShared], 平台可覆写
 * (app 端走 BookHelp.flowImages)。其余章节状态/翻页/加载逻辑全部复用 shared VM。
 *
 * 信息条 (电池/时间/进度) 对照 [io.legado.app.ui.book.read.ReaderScreenModel]:
 * 平台通过 [Platform.getBatteryLevel] 提供电量, [refreshBattery] 由路由定时调用;
 * 系统时间由本类协程每分钟刷新。
 */
class MangaReaderScreenModel : ScreenModel {

    private val scope = screenModelScope("漫画阅读", mainDispatcher)

    interface Platform {
        fun flowImages(bookChapter: BookChapter, content: String): Flow<String> =
            sharedFlowImages(content)

        /**
         * 当前电池电量 0-100。
         * 读取失败/无电池统一回落 100 (用户拍板 2026-08: 电量恒显示; 台式机 AC 供电视为满电),
         * 不再使用 -1=不显示语义 (原 app/shared 契约, 与 desktop 100 不一致, 已统一)。
         */
        fun getBatteryLevel(): Int = 100

        /**
         * 保存图片到本地 (对照 app 端 `BaseReadViewModel.saveImage`)。
         *
         * 字节只从图片缓存/本地书内嵌图取, 未命中就不保存 —— 保存把已经看过的图导出到用户手上,
         * 不因导出重新下载; 命名与异常收口在 shared [saveCachedMangaImage], 本方法只提供本端落点
         * 原语 ([io.legado.app.ui.root.FilePickerService.saveImageToUser]: 落相册 / 记住的图片目录 /
         * 沙盒导出目录, 与图像查看器长按保存同一入口)。
         * 返回: true=保存成功, false=保存失败, null=用户取消选择 (静默不提示)。
         */
        suspend fun saveImage(
            url: String,
            book: Book?,
            source: BookSource?,
        ): Boolean? = false

        /**
         * 预加载图片到内存缓存 (Coil3 端命中内存缓存直接返回, 未命中才取数解码并写缓存)。
         * 默认空实现: 不支持预载的平台照常按需加载。
         */
        suspend fun preloadImage(
            url: String,
            book: Book,
            source: BookSource?
        ) {
        }

        @Composable
        fun Image(
            url: String,
            modifier: Modifier,
            horizontal: Boolean,
            book: Book?,
            source: BookSource?,
            colorFilterConfig: MangaColorFilterConfig,
            grayEnabled: Boolean,
            onLoadState: (MangaCellState) -> Unit,
            retryTick: Int,
            onProgress: (String) -> Unit,
        )
    }

    object Providers {
        @Volatile
        private var impl: Platform? = null
        fun register(platform: Platform) {
            impl = platform
        }

        fun getOrNull(): Platform? = impl
    }

    private val platform get() = Providers.getOrNull()
    private val imageExtractor = platform.let { p ->
        object : MangaImageExtractor {
            override fun flowImages(bookChapter: BookChapter, content: String): Flow<String> =
                p?.flowImages(bookChapter, content) ?: sharedFlowImages(content)
        }
    }

    /**
     * 漫画阅读配置快照: 非按书项直读 prefs, 左右翻页由当前书阅读配置决定。
     * 每次求值都重读, 菜单改完立刻生效。
     */
    val readerConfig: MangaReaderConfig
        get() {
            val prefs = PreferenceProviders.get()
            return MangaReaderConfig(
                hideMangaTitle = prefs.getBoolean(PreferKey.hideMangaTitle, false),
                // 旧版可写入大于 30 的值, 读入时按运行时有效值收敛到 0..30; 0 表示不限制
                preDownloadNum = prefs.getInt(PreferKey.mangaPreDownloadNum, 10).coerceIn(0, 30),
                syncBookProgressPlus = prefs.getBoolean(PreferKey.syncBookProgress, true) &&
                    prefs.getBoolean(PreferKey.syncBookProgressPlus, false),
                horizontal = true,
                autoPageSpeed = prefs.getInt(PreferKey.mangaAutoPageSpeed, 3),
                grayEnabled = prefs.getBoolean(PreferKey.enableMangaGray, false),
                colorFilterConfig = GSON.fromJsonObject<MangaColorFilterConfig>(
                    prefs.getString(PreferKey.mangaColorFilter, "")
                ).getOrNull() ?: MangaColorFilterConfig(),
                gifAutoNext = prefs.getBoolean(PreferKey.enableMangaGifAutoNext, false),
                disablePageAnim = prefs.getBoolean(PreferKey.disableMangaPageAnim, false),
                footerConfig = GSON.fromJsonObject<MangaFooterConfig>(
                    prefs.getString(PreferKey.mangaFooterConfig, "")
                ).getOrNull() ?: MangaFooterConfig(),
            )
        }

    private val shared = MangaReaderViewModelShared(
        scope = scope,
        imageExtractor = imageExtractor,
        config = readerConfig,
    )

    // 初始 UI 状态与 shared 的配置快照同一份, 不重读一遍 prefs
    private val _state = MutableStateFlow(
        shared.config.let { config ->
            MangaReaderUiState(
                horizontal = config.horizontal,
                autoPageSpeed = config.autoPageSpeed,
                colorFilterConfig = config.colorFilterConfig,
                grayEnabled = config.grayEnabled,
                footerConfig = config.footerConfig,
                hideMangaTitle = config.hideMangaTitle,
                disablePageAnim = config.disablePageAnim,
                gifAutoNext = config.gifAutoNext,
                preDownloadNum = config.preDownloadNum,
                clickActionConfig = readClickActionConfig(),
            )
        }
    )
    val state: StateFlow<MangaReaderUiState> = _state.asStateFlow()
    val currentBook: Book? get() = shared.book.value

    private fun effectiveHorizontal(): Boolean = currentBook?.config?.mangaHorizontal ?: true

    /** 当前章节表 (从 Session 发布的工作目录读取) */
    val chapterList: List<BookChapter> get() = shared.chapterList.value

    val currentChapter: BookChapter? get() = shared.durChapter.value
    val currentSource get() = shared.bookSource.value
    val platformRenderer: Platform? get() = platform

    // 信息条: 电池电量 (对照 ReaderScreenModel._batteryLevel; 平台缺失回落 100 恒显示)
    private val _batteryLevel = MutableStateFlow(platform?.getBatteryLevel() ?: 100)
    val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

    // 信息条: 系统时间, 每分钟刷新
    private val _systemTime = MutableStateFlow(formatTime())
    val systemTime: StateFlow<String> = _systemTime.asStateFlow()

    init {
        // 引擎内初始/目录选章/换源施加完成后统一发一次性定位请求, 不在 UI 侧重复接一次。
        shared.onPositionRequested = { index, page ->
            requestJumpTo(index, page)
        }
        // VM 状态流 → UiState 的增量合并。
        // scope 统一 mainDispatcher 后收集器与 UI 直写在主线程串行; _state 仍走 update{}
        // 原子读改写, 避免嵌套 update 重试时重复读取捕获值或覆盖并发字段。
        // contentEpoch 必须参与本次发射: 它是「内容确实重建了」的身份信号 (身份而非内容,
        // 见 MangaReaderViewModelShared.contentEpoch)。内容层据此重启定位 effect —— 光靠
        // items 不行, 列表是 data class 实例, 新旧逐元素相等时 Compose 的 key 判等成立,
        // effect 不重启, 定位请求就永远没人消费。
        combine(
            shared.book, shared.durChapter,
            combine(shared.mangaContent, shared.contentEpoch) { content, epoch -> content to epoch },
            shared.durChapterIndex,
            combine(shared.loadState, shared.prevLoadState, shared.nextLoadState) { l, p, n ->
                Triple(l, p, n)
            },
        ) { book, durChapter, (mangaContent, contentEpoch), durChapterIndex, (loadState, prevLoadState, nextLoadState) ->
            // VM 侧的值在发射时刻取好, 不留到 update{} 里读 (update 失败重试会重复读)
            val imageCount = shared.currentImageCount
            val chapterSize = shared.chapterSize
            val durChapterPos = shared.durChapterPos.value
            // 有评论规则才显示"评论"菜单项 (对照 app 端 onMenuOpened 里 reviewUrl 判空)
            val hasReview = shared.bookSource.value?.reviewRule?.reviewUrl.isNullOrBlank() == false
            val items = mangaContent?.items?.filterIsInstance<BaseMangaPage>() ?: emptyList()
            val merge: (MangaReaderUiState) -> MangaReaderUiState = { cur ->
                cur.copy(
                    // 内容批次更换 (换书/换源/换代重载) 后旧中心快照失效: 清空回落共享进度显示
                    centerPage = if (cur.contentBookUrl == mangaContent?.bookUrl.orEmpty() &&
                        cur.contentGeneration == (mangaContent?.generation ?: 0)
                    ) cur.centerPage else null,
                    bookName = book?.name ?: "",
                    chapterTitle = durChapter?.title ?: "",
                    items = items,
                    curFinish = mangaContent?.curFinish == true,
                    curChapterIndex = durChapterIndex,
                    chapterSize = chapterSize,
                    currentPage = durChapterPos.coerceIn(0, (imageCount - 1).coerceAtLeast(0)),
                    pageCount = imageCount,
                    loadState = loadState,
                    prevLoadState = prevLoadState,
                    nextLoadState = nextLoadState,
                    hasReview = hasReview,
                    contentEpoch = contentEpoch,
                    contentBookUrl = mangaContent?.bookUrl.orEmpty(),
                    contentGeneration = mangaContent?.generation ?: 0,
                    // 批次归属与 items 同一次 update 发布: 取图/保存用它们, 不读换源后的活字段
                    contentBook = mangaContent?.book,
                    contentSource = mangaContent?.source,
                )
            }
            merge
        }.onEach { merge -> _state.update(merge) }.launchIn(scope)

        // 按书翻页方向只随换书/换源同步; 不进上面的 combine —— combine 每次切章/内容/加载态
        // 发射都触发, 与用户翻转并发时会用过期值覆盖 (update 重试重放捕获值); 书流同对象
        // 不发射, 用户翻转也不会触发本收集器, 两条路径写同一离散值无竞争。
        scope.launch {
            shared.book.collect { book ->
                val horizontal = book?.config?.mangaHorizontal ?: true
                if (shared.config.horizontal != horizontal) {
                    shared.config = shared.config.copy(horizontal = horizontal)
                }
                _state.update { it.copy(horizontal = horizontal) }
            }
        }

        // 章内页码/进度 → state: 独立增量写, 翻页 (durChapterPos 发射) 不覆盖
        // horizontal/positionRequest 等直写字段 (原 3 级 combine 链 stage-2 丢弃 stage-1 输出,
        // 导致 items/bookName 永不更新; 此处拆链修复)
        scope.launch {
            shared.durChapterPos.collect { pos ->
                val imageCount = shared.currentImageCount
                _state.update {
                    it.copy(
                        currentPage = pos.coerceIn(0, (imageCount - 1).coerceAtLeast(0)),
                        progressPercent = computeProgress(
                            it.curChapterIndex, it.chapterSize, pos, imageCount
                        ),
                    )
                }
            }
        }

        // 系统时间刷新 (对照 ReaderScreenModel: 平台广播经 ReadBookEvents.timeChanged 推送,
        // 订阅者更新 StateFlow 驱动信息条重组; 无 ACTION_TIME_TICK 的平台由下方轮询兜底)
        scope.launch {
            ReadBookEvents.timeChanged.collect { _systemTime.value = formatTime() }
        }
        // 无 ACTION_TIME_TICK 的平台 (桌面/iOS/鸿蒙) 整分兜底刷新:
        // 对齐原版 TimeBatteryReceiver 的 ACTION_TIME_TICK 整分语义 —— 首次 delay 等到下个整分,
        // 之后每整分刷新; 若从 model 创建时刻起算, 刷新点漂移会导致时间周期性滞后最多 59 秒
        scope.launch {
            delay(60_000L - systemCurrentTimeMillis() % 60_000L)
            while (isActive) {
                _systemTime.value = formatTime()
                // 桌面端无 BATTERY_CHANGED 广播, 电池随同一整分轮询读取
                refreshBattery()
                delay(60_000L)
            }
        }
    }

    /** 平台收到电量变化时调用, 更新信息条电量 */
    fun refreshBattery() {
        _batteryLevel.value = platform?.getBatteryLevel() ?: 100
    }

    /** 主线程核对期望 owner 是否仍是当前共享内容。 */
    fun isOwnerCurrent(owner: ChapterMoveOwner): Boolean =
        shared.isCurrentOwner(owner)

    /**
     * 居中页变化 (对照 app 端 ReadMangaActivity.initRenderLayer 的 onCenterItemChanged):
     * 跨到相邻章即切章, 同章则同步章内页码并触发预下载。
     *
     * [owner] 是事件产生帧同批冻结的渲染批次 owner; 先与实时共享状态核对, 不匹配
     * (相邻切章不换代, 书/源/代际拦不住活动章已变的迟到事件) 整条丢弃: 显示快照/
     * 页位/预下载/切章全不做。
     */
    fun onCenterItemChanged(
        item: BaseMangaPage,
        reanchored: Boolean,
        owner: ChapterMoveOwner,
    ) {
        if (!isOwnerCurrent(owner)) return
        // 方向与同章判定用冻结的活动章, 不在回调后重读实时值冒充产生批次
        val durIndex = owner.durChapterIndex
        // reanchored = items 重建后 LazyList 按 key 把视口锚回同一张图, 不是用户滚动:
        // 据此跨章会把刚切到的章立刻拽回去 (章节点了不跳的病根), 只同步同章页码与预下载
        if (reanchored) {
            if (durIndex == item.chapterIndex) {
                if (item is MangaPage) {
                    // 显示快照/预下载都在 owner 被主线程同步 setter 接受后提交, 拒绝零副作用
                    if (shared.setDurChapterPos(item.index, owner)) {
                        updateCenterPageDisplay(item)
                        shared.curPageChanged()
                    }
                } else if (shared.isCurrentOwner(owner)) {
                    clearStaleCenterPage(item)
                    shared.curPageChanged()
                }
            }
            return
        }
        when {
            durIndex < item.chapterIndex -> {
                // 滚动切章: 目标页随章切换一起写入 —— 中心 MangaPage 携带真实目标页,
                // 中心是章节标题/卷页 (ReaderLoading) 时以新章首图 0 为目标页;
                // 切章保存快照即目标章目标页, 页位置不被新章图数夹制。
                // 显示状态在切章被接受 (或 owner 仍有效的边界拒绝) 后才提交
                if (shared.moveToNextChapter(targetPos = if (item is MangaPage) item.index else 0, owner = owner) ||
                    isOwnerCurrent(owner)
                ) {
                    commitCenterPage(item)
                }
            }

            durIndex > item.chapterIndex -> {
                if (shared.moveToPrevChapter(targetPos = if (item is MangaPage) item.index else 0, owner = owner) ||
                    isOwnerCurrent(owner)
                ) {
                    commitCenterPage(item)
                }
            }

            else -> {
                if (item is MangaPage) {
                    if (shared.setDurChapterPos(item.index, owner)) {
                        updateCenterPageDisplay(item)
                        shared.curPageChanged()
                    }
                } else if (shared.isCurrentOwner(owner)) {
                    clearStaleCenterPage(item)
                    shared.curPageChanged()
                }
            }
        }
    }

    /** 中心条目被 owner 接受后提交显示状态: 图片页更新快照, 章节标题/卷页清异章快照。 */
    private fun commitCenterPage(item: BaseMangaPage) {
        if (item is MangaPage) {
            updateCenterPageDisplay(item)
        } else {
            clearStaleCenterPage(item)
        }
    }

    /** 清掉不属于当前中心章的旧显示快照, 页码回落活动阅读状态; 同章快照保留。 */
    private fun clearStaleCenterPage(item: BaseMangaPage) {
        _state.update { cur ->
            if (cur.centerPage?.chapterIndex != item.chapterIndex) {
                cur.copy(centerPage = null)
            } else {
                cur
            }
        }
    }

    /** 中心图片 → 显示快照 (进度百分比按该图所属章/页计算)。 */
    private fun updateCenterPageDisplay(item: MangaPage) {
        _state.update {
            it.copy(
                centerPage = MangaCenterPageSnapshot(
                    chapterName = item.mChapterName,
                    chapterIndex = item.chapterIndex,
                    chapterSize = item.chapterSize,
                    pageIndex = item.index,
                    imageCount = item.imageCount,
                    progressPercent = computeProgress(
                        item.chapterIndex, item.chapterSize, item.index, item.imageCount
                    ),
                )
            )
        }
    }

    /**
     * SeekBar 拖动定位 (对照 app 端 skipToPage: 列表定位在 Content 内完成)。
     *
     * 页位置写入交给 shared 的 owner 版本: 冻结身份作为 owner 在主线程核验并写入,
     * 核验与写入同步完成; 活动状态已变/页号越界/位置未变均丢弃。
     */
    fun seekToPage(index: Int, owner: ChapterMoveOwner) {
        shared.setDurChapterPos(index, owner)
    }

    /** 图片预加载执行体 (缓存未命中才取数解码写内存缓存), 平台默认空实现 */
    val preloadImage: (suspend (String, Book, BookSource?) -> Unit)?
        get() = platform?.let { p -> { url, book, source -> p.preloadImage(url, book, source) } }

    /**
     * 整书换源 (对照原版 BaseReadViewModel.changeTo): 进度迁移、事务、目录转绑与发布
     * 全部由 Session 负责; 实际引擎切换跟随 Session state 的内容键变化。
     */
    fun changeTo(source: BookSource, newBook: Book, toc: List<BookChapter>) {
        scope.launch(mainDispatcher) {
            try {
                shared.changeSource(source, newBook, toc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("换源失败\n$e", e, true)
            }
        }
    }

    /** 切换当前书的横/纵向翻页, 默认左右翻页并随阅读配置按书保存。 */
    fun toggleHorizontal() {
        val book = currentBook ?: return
        val newHorizontal = !book.config.mangaHorizontal
        book.config.mangaHorizontal = newHorizontal
        _state.update { it.copy(horizontal = newHorizontal) }
        refreshSharedConfig()
        scope.launch(IoDispatcher) {
            AppDbProviders.get().bookDao.updateReadConfig(book.bookUrl, book.config)
        }
    }

    /** 更新颜色滤镜配置并持久化 (对照 app 端 MangaColorFilterDialog.Callback.updateColorFilter) */
    fun updateColorFilter(config: MangaColorFilterConfig) {
        PreferenceProviders.get().putString(PreferKey.mangaColorFilter, config.toJson())
        _state.update { it.copy(colorFilterConfig = config) }
    }

    /** 更新灰度开关并持久化 (对照 app 端 MangaColorFilterDialog.upGray) */
    fun updateGray(enable: Boolean) {
        PreferenceProviders.get().putBoolean(PreferKey.enableMangaGray, enable)
        _state.update { it.copy(grayEnabled = enable) }
        refreshSharedConfig()
    }

    /** 更新页脚配置并持久化 (对照 app 端 MangaFooterSettingDialog.onDismiss) */
    fun updateFooterConfig(config: MangaFooterConfig) {
        PreferenceProviders.get().putString(PreferKey.mangaFooterConfig, GSON.toJson(config))
        _state.update { it.copy(footerConfig = config) }
    }

    /** 切换隐藏漫画标题 (对照 app 端 MangaMenuAction.HIDE_TITLE), 触发 shared 重新加载章节内容 */
    fun toggleHideTitle() {
        val newHide = togglePrefBoolean(PreferKey.hideMangaTitle, false)
        _state.update { it.copy(hideMangaTitle = newHide) }
        refreshSharedConfig()
        // 重新加载当前章节, 让 ReaderLoading 头按新配置增减 (对照 app 端 viewModel.loadContent)
        shared.loadContent()
    }

    /** 切换禁用翻页动画 (对照 app 端 MangaMenuAction.DISABLE_PAGE_ANIM) */
    fun toggleDisablePageAnim() {
        val newDisable = togglePrefBoolean(PreferKey.disableMangaPageAnim, false)
        _state.update { it.copy(disablePageAnim = newDisable) }
        refreshSharedConfig()
    }

    /** 切换 GIF 播完翻页 (对照 app 端 MangaMenuAction.GIF_AUTO_NEXT) */
    fun toggleGifAutoNext() {
        val newEnable = togglePrefBoolean(PreferKey.enableMangaGifAutoNext, false)
        _state.update { it.copy(gifAutoNext = newEnable) }
        refreshSharedConfig()
    }

    /** 设置页级图片预载数量并持久化 (0 不限制, 1..30 有限窗口) */
    fun setPreDownloadNum(num: Int) {
        PreferenceProviders.get().putInt(PreferKey.mangaPreDownloadNum, num)
        _state.update { it.copy(preDownloadNum = num) }
        refreshSharedConfig()
    }

    /** 设置自动翻页速度并持久化 (对照 app 端 MangaMenuAction.AUTO_PAGE_SPEED) */
    fun setAutoPageSpeed(speed: Int) {
        PreferenceProviders.get().putInt(PreferKey.mangaAutoPageSpeed, speed)
        _state.update { it.copy(autoPageSpeed = speed) }
        refreshSharedConfig()
    }

    /** 更新点击区域配置并持久化 (对照 app 端 ClickActionConfigDialog 即时写 AppConfig.clickActionXX) */
    fun updateClickActionConfig(config: ClickActionConfig) {
        PreferenceProviders.get().run {
            putInt(PreferKey.clickActionTL, config.tl)
            putInt(PreferKey.clickActionTC, config.tc)
            putInt(PreferKey.clickActionTR, config.tr)
            putInt(PreferKey.clickActionML, config.ml)
            putInt(PreferKey.clickActionMC, config.mc)
            putInt(PreferKey.clickActionMR, config.mr)
            putInt(PreferKey.clickActionBL, config.bl)
            putInt(PreferKey.clickActionBC, config.bc)
            putInt(PreferKey.clickActionBR, config.br)
        }
        _state.update { it.copy(clickActionConfig = config) }
    }

    /**
     * 从偏好重读点击区域配置到状态。
     *
     * 对话框关闭时的九宫格校验可能改写 MC (对照原版 AppConfig.detectClickArea), 而漫画点击
     * 动作读的是 state 里的快照, 必须跟上 (原版每次点击现读 AppConfig.clickActionXX)。
     */
    fun refreshClickActionConfig() {
        _state.update { it.copy(clickActionConfig = readClickActionConfig()) }
    }

    /** 菜单勾选的布尔开关直写 prefs (key 与 app 端 AppConfig 一致), 返回切换后的新值。 */
    private fun togglePrefBoolean(key: String, defaultValue: Boolean): Boolean {
        val prefs = PreferenceProviders.get()
        val newValue = !prefs.getBoolean(key, defaultValue)
        prefs.putBoolean(key, newValue)
        return newValue
    }

    /** 菜单项切换后刷新 VM 的配置快照, 保证切章/重载 (hideMangaTitle/preDownloadNum 等) 读到新值。 */
    private fun refreshSharedConfig() {
        shared.config = readerConfig.copy(horizontal = effectiveHorizontal())
    }

    /** 构造当前阅读位置书签 (对照 ReadMangaActivity.addBookmark) */    fun buildBookmark(): Bookmark? {
        val book = currentBook ?: return null
        val chapterIndex = shared.durChapterIndex.value
        val pos = shared.durChapterPos.value
        val imageCount = shared.currentImageCount
        val chapterName = shared.durChapter.value?.title ?: book.durChapterTitle ?: ""
        return Bookmark(bookName = book.name, bookAuthor = book.author).apply {
            this.chapterIndex = chapterIndex
            this.chapterPos = pos
            this.chapterName = chapterName
            this.bookText =
                "第${pos + 1}页 / 共${if (imageCount > 0) "${imageCount}页" else "未知"}"
        }
    }

    private fun computeProgress(
        chapterIndex: Int,
        chapterSize: Int,
        pos: Int,
        imageCount: Int
    ): String {
        if (chapterSize == 0) return "0.0%"
        if (imageCount == 0) {
            return "%.1f%%".format((chapterIndex + 1.0) / chapterSize * 100)
        }
        var percent = "%.1f%%".format(
            (chapterIndex * 1.0 / chapterSize + 1.0 / chapterSize * (pos + 1) / imageCount) * 100
        )
        if (percent == "100.0%" && (chapterIndex + 1 != chapterSize || pos + 1 != imageCount)) {
            percent = "99.9%"
        }
        return percent
    }

    private fun formatTime(): String =
        formatTimeOfDay(systemCurrentTimeMillis())

    /**
     * 发布一次性定位请求 (第 [chapterIndex] 章第 [page] 页)。
     *
     * 每次调用都产生**身份不同**的新请求 (id 基于 [MangaReaderUiState.lastRequestId] 单调自增,
     * 经 update 的 CAS 保证并发下单调; 消费清空后不复位, 旧回执永远撞不上新请求), 内容层
     * effect 以请求对象为 key, 因此"再点一次当前章"也能重启定位 —— 目标位置与是否重复无关,
     * 只与"这是一次新请求"有关 (只带位置不带身份的 key 会因逐字段相等被 Compose 判为未变,
     * 定位静默丢失)。请求携带发出时的书籍归属, 换书/换源后遗留请求不得被新内容消费。
     */
    private fun requestJumpTo(chapterIndex: Int, page: Int) {
        val book = shared.book.value ?: return
        _state.update {
            it.withJumpRequest(chapterIndex, page, book.bookUrl, shared.generation)
        }
    }

    /**
     * 按 shared 当前进度发定位请求 (重载/刷新/换源等"内容重建后回到原位置"的场景)。
     *
     * 页号取绝对值: 停在章末的进度用负数编码 (见 [MangaReaderViewModelShared.saveRead]),
     * 定位只需要章内位置。
     */
    private fun requestCurrentPosition() {
        requestJumpTo(
            shared.durChapterIndex.value,
            abs(shared.durChapterPos.value),
        )
    }

    /**
     * 内容层已消费定位请求 (对照官方 UI 事件口径: 消费后回报状态持有者清空, 否则下一轮内容
     * 重建会把视口拉回旧目标)。按 id 比对: 回报的是过期请求时不清新请求 (id 单调, 不复位)。
     */
    // region 路由接纳 (MangaReaderRoute 唯一入口; 定位/提交一律按 Session 章址)
    /** 路由当前已接纳书籍的冷恢复种子 (由引擎统一发布)。 */
    val acceptedBookRef: StateFlow<BookRef?> get() = shared.acceptedBookRef

    /** 首次已接纳过的模型在宿主重建后不重放旧路由定位。 */
    val hasAcceptedRouteContent: Boolean get() = shared.hasAcceptedRouteContent

    /**
     * 路由目标接纳 (换内容/同书新定位/同书目录选章)。
     *
     * 实际装载、Session 绑定、目录提交与施加都在引擎内排队完成; 本层只转发本次点击
     * 冻结的目录章址与位置, 不把目录页展示列表当作权威写回。
     */
    suspend fun acceptRouteContent(
        book: BookRef,
        key: BookContentKey,
        chapterIndex: Int?,
        chapterPos: Int?,
        tocSelection: ChapterSelection?,
    ) {
        shared.acceptRouteContent(book, key, chapterIndex, chapterPos, tocSelection)
    }

    /** 页内目录/书签选章: 只交点击时冻结的章址与位置。 */
    fun selectTocChapter(chapterUrl: String, position: Int) {
        shared.selectTocChapter(chapterUrl, position)
    }
    // endregion

    fun onPositionRequestConsumed(request: MangaPositionRequest) {
        _state.update { it.withRequestReceipt(request) }
    }

    fun dispatch(event: MangaReaderUiEvent) {
        when (event) {
            // toFirst=true: 用户主动切章回首图并显示 loading; 接受后才发定位请求。
            MangaReaderUiEvent.NextChapter -> {
                if (shared.moveToNextChapter(true)) {
                    requestJumpTo(shared.durChapterIndex.value, 0)
                }
            }

            MangaReaderUiEvent.PrevChapter -> {
                if (shared.moveToPrevChapter(true)) {
                    requestJumpTo(shared.durChapterIndex.value, 0)
                }
            }

            // 错误重试: 目录/正文未就绪时重做本目标初始化, 否则回到当前位置补载。
            MangaReaderUiEvent.Retry -> shared.retry()

            // 刷新当前章: 删缓存后重载；定位请求在重载边界之后发出。
            MangaReaderUiEvent.Refresh -> currentBook?.let {
                shared.refreshContentDur(it) { requestCurrentPosition() }
            }

            // 换源回填: 迁移/事务/转绑/发布由 Session 负责。
            is MangaReaderUiEvent.ChangeSource -> changeTo(event.source, event.book, event.toc)
        }
    }

    /** 进入阅读页 (对照 app 端 onResume): 开始阅读计时 */
    fun onEnter() = shared.onEnter()

    /** 离开阅读页 (对照 app 端 onPause): 结束计时 + 落库 + 上传进度 + 取消预下载 */
    fun onLeave() = shared.onLeave()

    /** 子页 (书籍详情等) 返回后补载缺失章节 (对照原版 ReadMangaViewModel.loadOrUpContent) */
    fun loadOrUpContent() = shared.loadOrUpContent()

    /** 用户确认同步云端进度 (对照 app 端 ReadMangaActivity.sureNewProgress okButton → viewModel.setProgress) */
    fun confirmSyncProgress(progress: BookProgress) {
        // 守卫拒绝 (章号越界/位置未变) 时不发定位请求: 该请求对应的章并未生效
        if (shared.confirmSyncProgress(progress)) {
            requestJumpTo(progress.durChapterIndex, abs(progress.durChapterPos))
        }
    }

    /** 用户取消同步云端进度 (对照 app 端 noButton) */
    fun dismissSyncProgress() = shared.dismissSyncProgress()

    override fun onPreRemoved() {
        // 导航 pop 动画开始前先落库 (对照原版返回键按下即 onPause → saveRead):
        // 不等动画播完后的 retain → onCleared, 退出漫画阅读回书架立即可见最新进度
        shared.saveRead()
    }

    override fun onCleared() {
        shared.onCleared()
        scope.cancel()
    }
}

/**
 * 一次性定位请求: 第 [chapterIndex] 章第 [page] 页, [id] 表达身份。
 *
 * [id] 不可省: 内容层 effect 以本对象为 key, 而 Compose 的 `remember(key)` 走 equals
 * (`GapComposer.kt:842`), 只带目标位置的话"再点一次当前章"的新请求与上一轮逐字段相等,
 * effect 不重启, 定位静默丢失 (漫画目录点当前章不跳的病根)。
 */
data class MangaPositionRequest(
    val id: Int,
    /** 发出时的书籍归属 (bookUrl): 消费方与内容自身快照核对, 异书请求作废 */
    val bookUrl: String,
    /** 发出时的装载代际: 内容批次代际落后于它即不可消费 (combine 异步滞后窗口的旧批) */
    val generation: Int,
    val chapterIndex: Int,
    val page: Int,
)

/** 发布定位请求的纯规则 (供回归测试): id 单调自增且不随消费复位, 请求携带书籍与代际归属。 */
internal fun MangaReaderUiState.withJumpRequest(
    chapterIndex: Int,
    page: Int,
    bookUrl: String,
    generation: Int,
): MangaReaderUiState {
    val id = lastRequestId + 1
    return copy(
        lastRequestId = id,
        positionRequest = MangaPositionRequest(
            id = id,
            bookUrl = bookUrl,
            generation = generation,
            chapterIndex = chapterIndex,
            page = page,
        ),
    )
}

/** 消费回执的纯规则 (供回归测试): 仅当前请求 (id 匹配) 被清, 过期回执不动新请求。 */
internal fun MangaReaderUiState.withRequestReceipt(
    receipt: MangaPositionRequest,
): MangaReaderUiState =
    if (positionRequest?.id == receipt.id) copy(positionRequest = null) else this

/** 当前中心图片的显示快照: 页脚/菜单页码以屏幕中心图片数据为显示源 (对照原版滚动回调直接读 MangaPage)。 */
data class MangaCenterPageSnapshot(
    val chapterName: String,
    val chapterIndex: Int,
    val chapterSize: Int,
    /** 章内图片页索引 (0-based) */
    val pageIndex: Int,
    /** 章内图片总数 */
    val imageCount: Int,
    /** 按中心图片所属章/页算出的全书进度百分比 */
    val progressPercent: String,
)

/** 漫画阅读页 UI 状态, 字段对齐 [MangaReaderScreenContent] 入参。 */
data class MangaReaderUiState(
    val bookName: String = "",
    val chapterTitle: String = "",
    val items: List<BaseMangaPage> = emptyList(),
    val curFinish: Boolean = false,
    val curChapterIndex: Int = 0,
    val chapterSize: Int = 0,
    val horizontal: Boolean = false,
    val autoPageSpeed: Int = 0,
    /** 章节装载状态 (空闲/加载中/失败, 单一状态源: shared VM 的 loadState 直传) */
    val loadState: ChapterLoadState = ChapterLoadState.Idle,
    /** 前一章装载状态 (非 Idle 时列表最前显示占位条) */
    val prevLoadState: ChapterLoadState = ChapterLoadState.Idle,
    /** 后一章装载状态 (非 Idle 时列表最后显示占位条) */
    val nextLoadState: ChapterLoadState = ChapterLoadState.Idle,
    /** 一次性定位请求 (初始打开/菜单切章/目录选章/书签跳转/刷新/云进度/换源发出) */
    val positionRequest: MangaPositionRequest? = null,
    /** 已发出的最后一个请求 id (单调真源): 与 positionRequest 分开持有, 消费清空后不复位 */
    val lastRequestId: Int = 0,
    /** items 所属内容批次的归属书籍 (同一快照): 消费定位请求时与请求核对, 空串 = 尚无批次 */
    val contentBookUrl: String = "",
    /** items 所属内容批次的装载代际 (同一快照): 请求只消费不早于自身代际的批次 */
    val contentGeneration: Int = 0,
    /** items 所属内容批次的书籍 (同一快照): 取图/预载/保存都用它; 空批为 null */
    val contentBook: Book? = null,
    /** 与 [contentBook] 同批固定的书源 (同一快照); 空批为 null */
    val contentSource: BookSource? = null,
    /** 内容重建身份号 (shared 每次发布新内容自增); 内容层用它判断"新内容到了, 该消费请求了" */
    val contentEpoch: Int = 0,
    val currentPage: Int = 0,
    val pageCount: Int = 0,
    val progressPercent: String = "0.0%",
    /** 当前中心图片显示快照: 页脚/菜单页码显示源 (null 时页脚/菜单回落 currentPage/pageCount 等进度状态) */
    val centerPage: MangaCenterPageSnapshot? = null,
    val colorFilterConfig: MangaColorFilterConfig = MangaColorFilterConfig(),
    val grayEnabled: Boolean = false,
    val footerConfig: MangaFooterConfig = MangaFooterConfig(),
    val hideMangaTitle: Boolean = false,
    val disablePageAnim: Boolean = false,
    val gifAutoNext: Boolean = false,
    /** 页级图片预载数量: 0 不限制, 1..30 有限窗口 */
    val preDownloadNum: Int = 10,
    val hasReview: Boolean = false,
    val clickActionConfig: ClickActionConfig = ClickActionConfig(),
)

/** ScreenModel 可处理的 UI 事件 (平台相关回调如 onBack/onOpenToc 仍走 Route)。 */
sealed interface MangaReaderUiEvent {
    /** 下一章 */
    object NextChapter : MangaReaderUiEvent

    /** 上一章 */
    object PrevChapter : MangaReaderUiEvent
    /** 错误重试 */
    object Retry : MangaReaderUiEvent

    /** 刷新当前章节 (对照 app 端 MangaMenuAction.REFRESH → viewModel.refreshContentDur) */
    object Refresh : MangaReaderUiEvent

    /**
     * 整书换源回填 (对应 RouteResults.CHANGE_SOURCE 回传 source + book + toc)。
     * 走 [MangaReaderScreenModel.changeTo]: migrateTo + 落库 + 装载新源/目录。
     */
    data class ChangeSource(
        val source: BookSource,
        val book: Book,
        val toc: List<BookChapter>,
    ) : MangaReaderUiEvent
}
