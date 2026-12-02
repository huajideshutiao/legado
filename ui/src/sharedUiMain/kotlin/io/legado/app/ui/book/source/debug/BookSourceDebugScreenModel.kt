package io.legado.app.ui.book.source.debug

import androidx.compose.runtime.mutableStateListOf
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.help.IntentData
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.source.clearExploreKindsCache
import io.legado.app.help.source.exploreKinds
import io.legado.app.model.Debug
import io.legado.app.model.webBook.ExploreOptionUiState
import io.legado.app.model.webBook.mergeExploreOptionDefinitions
import io.legado.app.ui.book.search.SearchTagItem
import io.legado.app.ui.book.search.evalSearchTags
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.screenModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书源调试页 ScreenModel (shared sharedUiMain)。
 *
 * 调试状态机 (init/observe/startSearch) 与全部 mutableStateOf 状态从 app 端
 * [BookSourceDebugModel] / [BookSourceDebugActivity] 迁入本类:
 * - 持有 [BookSourceDebugUiState] 的 [MutableStateFlow], logs 透传 SnapshotStateList 引用
 * - 实现 [Debug.Callback], printLog 内更新 logs/loading 与各阶段源码字段
 * - [dispatch] 处理 query/submit/chip/selectExplore/refreshExplore 等事件
 * - 平台字符串 (my/system/fxDefault/错误格式化) 经构造函数注入; toast 副作用经 [onError] 注入
 */
class BookSourceDebugScreenModel(
    private val defaultTextMy: String,
    private val defaultTextFx: String,
    private val systemText: String,
    private val exploreErrorText: (String) -> String,
    private val exploreJsonErrorText: (Throwable) -> String,
) : ScreenModel, Debug.Callback {

    private val scope = screenModelScope("书源调试", IoDispatcher)

    private val logs = mutableStateListOf<String>()

    /** 搜索框是否曾获得过焦点: 进入时旧界面焦点未释放, 首个 onFocusChanged(false) 不覆盖初值 helpVisible=true */
    private var hasFocusEver = false

    var bookSource: BookSource? = null
        private set

    var searchSrc: String? = null
        private set

    var bookSrc: String? = null
        private set

    var tocSrc: String? = null
        private set

    var contentSrc: String? = null
        private set

    var reviewSrc: String? = null
        private set

    /** 当前调试目标与本次真实请求返回的定义/选择 (页面会话持有)。 */
    private val stateLock = SynchronizedObject()
    private var debugKey: String? = null
    private var exploreOptionList: List<ExploreOptionUiState> = emptyList()
    private var debugJob: Job? = null
    private var tagSuggestJob: Job? = null
    private var debugRequestId = 0L

    /** 启动调试出错 (如 bookSource 为 null) 时触发, 由 Activity 注入 toast 副作用 */
    var onError: (() -> Unit)? = null

    private val _uiState = MutableStateFlow(
        BookSourceDebugUiState(
            logs = logs,
            query = "",
            helpVisible = true,
            loading = false,
            textMy = defaultTextMy,
            textFx = defaultTextFx,
            exploreKinds = emptyList(),
            exploreOptions = emptyList(),
        )
    )
    val uiState: StateFlow<BookSourceDebugUiState> = _uiState.asStateFlow()

    /**
     * 事件流工厂: replay=1 + DROP_OLDEST, 语义对齐 LiveData.postValue。
     *
     * 不能用 StateFlow: StateFlow 按值去重, 重复投递相同值不会触发下游。
     */
    private fun <T> signalFlow() = MutableSharedFlow<T>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 清焦信号 (对照 app 端 searchView.clearFocus()), 每次提交搜索都投递一次。 */
    private val _clearFocusFlow = signalFlow<Unit>()
    val clearFocusFlow: SharedFlow<Unit> = _clearFocusFlow.asSharedFlow()

    // ===== 调试状态机 (迁自 BookSourceDebugModel) =====

    fun init(sourceUrl: String?) {
        scope.launch(IoDispatcher) {
            try {
                // 优先取编辑页跳转前塞入的内存对象 (含未落库的最新编辑结果);
                // 书源管理页只带 url, 走 DB 兜底
                bookSource = IntentData.source as? BookSource
                    ?: sourceUrl?.let { AppDbProviders.get().bookSourceDao.getBookSource(it) }
            } finally {
                initHelpView()
            }
        }
    }

    private fun initHelpView() {
        bookSource?.searchRule?.checkKeyWord?.let {
            if (it.isNotBlank()) {
                _uiState.update { state -> state.copy(textMy = it) }
            }
        }
        requestTagSuggestions(_uiState.value.query)
        initExploreKinds()
    }

    private fun initExploreKinds() {
        scope.launch(IoDispatcher) {
            try {
                val kinds = bookSource?.exploreKinds()?.filter { !it.url.isNullOrBlank() }.orEmpty()
                _uiState.update { state ->
                    state.copy(
                        exploreKinds = kinds,
                        textFx = kinds.firstOrNull()?.let { "${it.title}::${it.url}" }
                            ?: state.textFx,
                    )
                }
                kinds.firstOrNull()?.let {
                    if (it.title.startsWith("ERROR:")) {
                        // 对照原版: 探索分类解析出错时隐藏帮助面板并收键盘,
                        // 重新点击搜索框可唤回 (对齐 app 端 SearchView.clearFocus 语义)
                        // logs 直喂 LazyColumn 的 items, 写入必须在主线程
                        // (同 printLog 里 scope.launch(mainDispatcher) { logs.add(msg) } 的做法)
                        withContext(mainDispatcher) { logs.add(exploreErrorText(it.url ?: "")) }
                        _uiState.update { state -> state.copy(helpVisible = false) }
                        _clearFocusFlow.tryEmit(Unit)
                    }
                }
            } catch (e: NullPointerException) {
                withContext(mainDispatcher) { logs.add(exploreJsonErrorText(e)) }
                _uiState.update { state -> state.copy(helpVisible = false) }
                _clearFocusFlow.tryEmit(Unit)
            }
        }
    }

    /** 公开启动入口: 原有 key/start/error 签名与回调语义保留。 */
    fun startDebug(
        key: String,
        start: (() -> Unit)? = null,
        error: (() -> Unit)? = null,
    ) {
        startDebugInternal(
            key = key,
            transformOptions = null,
            start = start,
            error = error,
        )
    }

    private fun startSearch(key: String) {
        startDebug(key = key, error = { onError?.invoke() })
    }

    /**
     * 唯一启动生命周期: 公开入口与参数选择共用。
     * [key] 为 null 时取当前已提交目标; [transformOptions] 在锁内改写选择快照。
     */
    private fun startDebugInternal(
        key: String?,
        transformOptions: ((List<ExploreOptionUiState>) -> List<ExploreOptionUiState>?)?,
        start: (() -> Unit)?,
        error: (() -> Unit)?,
    ) {
        val requestId = Debug.newDebugRequestId()
        var oldJob: Job? = null
        val startedJob = synchronized(stateLock) {
            oldJob = debugJob
            val targetKey = key ?: debugKey ?: return
            val baseOptions = if (debugKey == targetKey) exploreOptionList else emptyList()
            val options = if (transformOptions == null) {
                baseOptions
            } else {
                transformOptions(baseOptions) ?: return
            }
            createDebugJobLocked(
                key = targetKey,
                options = options,
                requestId = requestId,
                error = error,
            ).also { debugJob = it }
        }
        start?.invoke()
        finishDebugStart(oldJob, startedJob, requestId)
    }

    /** 必须在 [stateLock] 内调用: 新请求身份、已提交目标、选择快照与本次展示清空一次提交。 */
    private fun createDebugJobLocked(
        key: String,
        options: List<ExploreOptionUiState>,
        requestId: Long,
        error: (() -> Unit)?,
    ): Job {
        debugRequestId = requestId
        debugKey = key
        exploreOptionList = options
        val selections = options.associate { it.name to it.selectionSnapshot() }
            .takeIf { it.isNotEmpty() }
        searchSrc = null
        bookSrc = null
        tocSrc = null
        contentSrc = null
        reviewSrc = null
        logs.clear()
        _uiState.update { it.copy(exploreOptions = options, loading = true) }
        return scope.launch(IoDispatcher, start = CoroutineStart.LAZY) {
            try {
                val tags = _uiState.value.selectedTags.map { it.value }
                Debug.startDebug(
                    this,
                    bookSource!!,
                    key,
                    selections,
                    requestId,
                    this@BookSourceDebugScreenModel,
                    tags,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (synchronized(stateLock) { debugRequestId == requestId && requestId != 0L }) {
                    error?.invoke()
                }
            }
        }
    }

    /** 锁外取消旧 Job/注册新 completion, 避免 cancel 同步执行旧 completion 时重入 [stateLock]。 */
    private fun finishDebugStart(oldJob: Job?, startedJob: Job, requestId: Long) {
        oldJob?.cancel()
        startedJob.invokeOnCompletion { _ ->
            synchronized(stateLock) {
                if (debugRequestId != requestId) return@synchronized
                if (debugJob === startedJob) debugJob = null
                _uiState.update { it.copy(loading = false) }
            }
        }
        startedJob.start()
    }

    /** 参数弹窗身份: 已提交调试目标, 不含正在编辑的 query。 */
    val optionsOwnerKey: Any
        get() = synchronized(stateLock) {
            Triple(bookSource?.bookSourceUrl.orEmpty(), "debug", debugKey.orEmpty())
        }

    override fun onExploreOptionsResolved(
        options: List<io.legado.app.model.webBook.ExploreOption>,
        invalidated: Boolean,
        requestId: Long,
    ) {
        synchronized(stateLock) {
            if (debugRequestId != requestId || requestId == 0L) return
            val update = mergeExploreOptionDefinitions(
                exploreOptionList,
                options,
                replaceAll = true,
            )
            exploreOptionList = if (invalidated) {
                options.map { it.toUiState() }
            } else {
                update.options
            }
            // 定义与 UI 快照在同一提交边界发布, 不再先取旧快照再锁外 update。
            _uiState.update { it.copy(exploreOptions = exploreOptionList) }
        }
    }

    override fun printLog(state: Int, msg: String) {
        // 旧公开契约; 有身份的 Debug 日志走三参数重载。
    }

    override fun printLog(state: Int, msg: String, requestId: Long) {
        when (state) {
            10 -> synchronized(stateLock) {
                if (debugRequestId == requestId && requestId != 0L) searchSrc = msg
            }

            20 -> synchronized(stateLock) {
                if (debugRequestId == requestId && requestId != 0L) bookSrc = msg
            }

            30 -> synchronized(stateLock) {
                if (debugRequestId == requestId && requestId != 0L) tocSrc = msg
            }

            40 -> synchronized(stateLock) {
                if (debugRequestId == requestId && requestId != 0L) contentSrc = msg
            }

            50 -> synchronized(stateLock) {
                if (debugRequestId == requestId && requestId != 0L) reviewSrc = msg
            }

            else -> scope.launch(mainDispatcher) {
                synchronized(stateLock) {
                    if (debugRequestId != requestId || requestId == 0L) return@synchronized
                    logs.add(msg)
                    if (state == -1 || state == 1000) {
                        _uiState.update { it.copy(loading = false) }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        val requestId = synchronized(stateLock) {
            _uiState.update { it.copy(loading = false) }
            debugRequestId
        }
        if (requestId != 0L) Debug.cancelDebug(true, requestId)
        scope.cancel()
    }

    // ===== 事件分发 =====

    fun dispatch(event: BookSourceDebugUiEvent) {
        when (event) {
            is BookSourceDebugUiEvent.Init -> init(event.sourceUrl)
            is BookSourceDebugUiEvent.QueryChange -> {
                _uiState.update { it.copy(query = event.text) }
                requestTagSuggestions(event.text)
            }

            BookSourceDebugUiEvent.SubmitQuery -> setQuery(_uiState.value.query, true)
            is BookSourceDebugUiEvent.SearchFocusChanged -> {
                if (event.focused) hasFocusEver = true
                // 从未获得过焦点前的首个失焦回调 (旧界面焦点未释放导致) 不覆盖初值 helpVisible=true;
                // 获得过焦点后 (提交/出错清焦、重新点击搜索框) 仍按焦点联动隐藏/唤回
                if (event.focused || hasFocusEver) {
                    _uiState.update { it.copy(helpVisible = event.focused) }
                }
                if (event.focused) requestTagSuggestions(_uiState.value.query)
            }

            is BookSourceDebugUiEvent.TagClick -> selectTag(event.tag)
            is BookSourceDebugUiEvent.RemoveTag -> removeTag(event.tag)

            BookSourceDebugUiEvent.ChipMyClick -> setQuery(_uiState.value.textMy, true)
            BookSourceDebugUiEvent.ChipSystemClick -> setQuery(systemText, true)
            BookSourceDebugUiEvent.ChipFxClick -> setQuery(_uiState.value.textFx, true)
            BookSourceDebugUiEvent.ChipDetailClick -> setQuery(_uiState.value.query, true)
            BookSourceDebugUiEvent.ChipTocClick -> prefixAutoComplete("++")
            BookSourceDebugUiEvent.ChipContentClick -> prefixAutoComplete("--")
            is BookSourceDebugUiEvent.SelectExplore -> {
                val explore = _uiState.value.exploreKinds.getOrNull(event.index) ?: return
                val fx = "${explore.title}::${explore.url}"
                _uiState.update { it.copy(textFx = fx) }
                setQuery(fx, true)
            }

            BookSourceDebugUiEvent.RefreshExplore -> refreshExplore()

            is BookSourceDebugUiEvent.SelectOption -> updateExploreOption(
                event.name,
                transform = { option ->
                    if (option.multiSelect || option.items.none { it.second == event.value }) null
                    else if (option.selectedValue == event.value) null
                    else option.copy(selectedValue = event.value)
                },
            )

            is BookSourceDebugUiEvent.SelectOptions -> updateExploreOption(
                event.name,
                transform = { option ->
                    if (!option.multiSelect) return@updateExploreOption null
                    val allowed = option.items.asSequence()
                        .map { it.second }
                        .filter { it.isNotBlank() }
                        .toHashSet()
                    val accepted = event.values.filterTo(HashSet()) { it in allowed }
                    if (accepted == option.selectedValues) null
                    else option.copy(selectedValues = accepted)
                },
            )

            is BookSourceDebugUiEvent.ResetOption -> updateExploreOption(
                event.name,
                transform = { option ->
                    val updated = if (option.multiSelect) {
                        option.copy(selectedValues = emptySet())
                    } else {
                        option.copy(selectedValue = option.items.firstOrNull()?.second.orEmpty())
                    }
                    if (updated == option) null else updated
                },
            )
        }
    }

    private fun setQuery(text: String, submit: Boolean) {
        _uiState.update { it.copy(query = text) }
        requestTagSuggestions(text)
        if (submit) {
            // 对齐 app 端: 空白 query 用默认搜索词兜底, 始终走完整提交流程
            _uiState.update { it.copy(helpVisible = false) }
            _clearFocusFlow.tryEmit(Unit)
            startSearch(text.ifBlank { defaultTextMy })
        }
    }

    private fun prefixAutoComplete(prefix: String) {
        val q = _uiState.value.query
        if (q.isBlank() || q.length <= 2) {
            setQuery(prefix, false)
        } else {
            if (!q.startsWith(prefix)) {
                setQuery("$prefix$q", true)
            } else {
                setQuery(q, true)
            }
        }
    }

    private fun selectTag(tag: SearchTagItem) {
        if (_uiState.value.selectedTags.any {
                it.display == tag.display && it.value == tag.value
            }
        ) {
            return
        }
        tagSuggestJob?.cancel()
        _uiState.update { state ->
            state.copy(
                selectedTags = state.selectedTags + tag,
                query = "",
                tagSuggestions = emptyList(),
            )
        }
    }

    private fun removeTag(tag: SearchTagItem) {
        _uiState.update { state ->
            state.copy(selectedTags = state.selectedTags.filterNot {
                it.display == tag.display && it.value == tag.value
            })
        }
    }

    /** 调试关键字变化时执行单源 searchTags; 结果只对当前关键字生效。 */
    private fun requestTagSuggestions(key: String) {
        tagSuggestJob?.cancel()
        val source = bookSource
        val script = source?.searchRule?.searchTags?.takeIf { it.isNotBlank() }
        if (source == null || script == null || key.isBlank()) {
            _uiState.update { it.copy(tagSuggestions = emptyList()) }
            return
        }
        val sourceUrl = source.bookSourceUrl
        tagSuggestJob = scope.launch(IoDispatcher) {
            delay(300)
            val tags = try {
                evalSearchTags(source, script, key)
            } catch (e: Exception) {
                withContext(mainDispatcher) {
                    logs.add("搜索标签解析失败: ${e.message}")
                }
                emptyList()
            }
            if (key == _uiState.value.query && sourceUrl == bookSource?.bookSourceUrl) {
                _uiState.update { it.copy(tagSuggestions = tags) }
            }
        }
    }

    private fun updateExploreOption(
        name: String,
        transform: (ExploreOptionUiState) -> ExploreOptionUiState?,
    ) {
        startDebugInternal(
            key = null,
            transformOptions = { options ->
                val index = options.indexOfFirst { it.name == name }
                if (index < 0) {
                    null
                } else {
                    val updated = transform(options[index])
                    if (updated == null) {
                        null
                    } else {
                        options.toMutableList().also { it[index] = updated }
                    }
                }
            },
            start = null,
            error = { onError?.invoke() },
        )
    }

    private fun refreshExplore() {
        scope.launch(IoDispatcher) {
            bookSource?.clearExploreKindsCache()
            withContext(mainDispatcher) { logs.clear() }
            _uiState.update { it.copy(helpVisible = true) }
            initExploreKinds()
        }
    }
}

sealed interface BookSourceDebugUiEvent {
    data class Init(val sourceUrl: String?) : BookSourceDebugUiEvent
    data class QueryChange(val text: String) : BookSourceDebugUiEvent
    object SubmitQuery : BookSourceDebugUiEvent
    data class SearchFocusChanged(val focused: Boolean) : BookSourceDebugUiEvent
    object ChipMyClick : BookSourceDebugUiEvent
    object ChipSystemClick : BookSourceDebugUiEvent
    object ChipFxClick : BookSourceDebugUiEvent
    object ChipDetailClick : BookSourceDebugUiEvent
    object ChipTocClick : BookSourceDebugUiEvent
    object ChipContentClick : BookSourceDebugUiEvent
    data class SelectExplore(val index: Int) : BookSourceDebugUiEvent
    object RefreshExplore : BookSourceDebugUiEvent
    data class SelectOption(val name: String, val value: String) : BookSourceDebugUiEvent
    data class SelectOptions(val name: String, val values: Set<String>) : BookSourceDebugUiEvent
    data class ResetOption(val name: String) : BookSourceDebugUiEvent
    data class TagClick(val tag: SearchTagItem) : BookSourceDebugUiEvent
    data class RemoveTag(val tag: SearchTagItem) : BookSourceDebugUiEvent
}
