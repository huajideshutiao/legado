package io.legado.app.ui.book.import.remote

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern.archiveFileRegex
import io.legado.app.constant.AppPattern.bookFileRegex
import io.legado.app.constant.AppPattern.videoFileRegex
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.exception.InvalidBooksDirException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.isImage
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavFile
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.fileBook.FileBookRemoteImportShared
import io.legado.app.model.remote.RemoteBook
import io.legado.app.ui.root.ImportStageHost
import io.legado.app.utils.AlphanumComparator
import io.legado.app.utils.isSecurityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.start_read
import legado.ui.generated.resources.unsupport_archivefile_entry
import org.jetbrains.compose.resources.getString

/**
 * 远程书籍 VM 共享核心 (KMP 版, commonMain)。
 *
 * 对照 app 端原 `RemoteBookViewModel(application: Application) : BaseViewModel(application)`:
 * - 去 Application / BaseViewModel 依赖, 改用 [CoroutineScope] 构造注入
 *   (Android = viewModelScope / 桌面 = rememberCoroutineScope())
 * - 去 MutableLiveData / callbackFlow, 改用 [MutableStateFlow] + [asStateFlow]
 *   (对照 [ServersViewModelShared] / [ServerConfigViewModelShared] 同模式)
 * - WebDav 连接初始化与文件操作通过 [RemoteBookConnectionProvider]/[RemoteBookOperations]
 *   注入；默认实现使用 [AppWebDavShared]/[WebDav]/[FileBook]，Android 注入原
 *   RemoteBookWebDav/网络检查/SAF 下载语义，避免共享简化实现改变 app 行为。
 *
 * # 设计选择 (组合委托)
 *
 * 与 [ServersViewModelShared] / [ServerConfigViewModelShared] 一致, 不采用 expect abstract
 * 让 app 端子类继承: BaseViewModel 是 AndroidViewModel, commonMain 不可用, Kotlin 单继承冲突。
 * 改用组合委托模式: app 端 RemoteBookViewModel 内部持有本类实例, 通过构造函数注入 [scope]
 * (app 端 = viewModelScope), 方法转发到本类, app 端调用方接口不变。
 *
 * @param scope 协程作用域, actual 平台注入
 *   (Android = viewModelScope / 桌面 = rememberCoroutineScope())
 * @param onStartRead 已上架书籍点击阅读时的启动回调 (平台注入, app 端走 startReadBook,
 *   桌面端切到 READER 路由 + 设置 readerBook)
 */
class RemoteBookViewModelShared(
    private val scope: CoroutineScope,
    private val onStartRead: (Book) -> Unit = {},
    private val connectionProvider: RemoteBookConnectionProvider = DefaultRemoteBookConnectionProvider(),
    private val operations: RemoteBookOperations = DefaultRemoteBookOperations(),
    private val onPermissionDenied: suspend () -> Boolean = { false },
    /**
     * 本页的用户选择阶段 (压缩包缺包确认等): 只依赖 commonMain 的 [ImportStageHost] 接口,
     * 具体持有者是页面模型 ([io.legado.app.ui.book.import.remote.RemoteBookScreenModel])。
     */
    private val stages: ImportStageHost,
) {

    /** DAO 容器 (宿主启动时由 app 端注册 AppDbAccessorImpl)。 */
    private val appDb get() = AppDbProviders.get()

    var sortKey: RemoteBookSort = RemoteBookSort.Default
        private set
    var sortAscending: Boolean = false
        private set
    var isDefaultWebdav: Boolean = false
        private set

    /** 子目录栈 (面包屑路径用, 空表示在根目录), 对照 app VM dirList。 */
    val dirList: MutableList<RemoteBook> = mutableListOf()

    private val _items = MutableStateFlow<List<RemoteBook>>(emptyList())
    val items: StateFlow<List<RemoteBook>> = _items.asStateFlow()
    private var sourceItems: List<RemoteBook> = emptyList()
    private var filterKey: String? = null

    /** 面包屑路径 (相对, UI 显示用, 对照 app Activity.path)。 */
    private val _currentPath = MutableStateFlow<String?>(null)
    val currentPath: StateFlow<String?> = _currentPath.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    // 当前 WebDav 配置 (initData 设置)
    private var authorization: Authorization? = null
    private var rootBookUrl: String? = null
    private var serverID: Long? = null

    /** 最近一次 loadPath 的实际 URL (供 [refresh] 使用)。 */
    private var lastLoadedPath: String? = null

    /**
     * 初始化 WebDav 配置 (对照 app VM initData)。
     *
     * - remoteServerId 对应 Server 存在且 config 非空: 走自定义服务器
     * - 否则: 走默认 webdav (坚果云), 调 [AppWebDavShared.upConfig] 完成认证,
     *   手工拼接 rootBookUrl = rootWebDavUrl + "books/" (对照 app AppWebDav.defaultBookWebDav)
     *
     * @param onSuccess 初始化成功回调 (调用方通常 [upPath] 拉取根目录列表)
     */
    fun initData(onSuccess: () -> Unit) {
        scope.launch(IoDispatcher) {
            try {
                val connection = connectionProvider.resolve()
                isDefaultWebdav = connection.isDefaultWebdav
                authorization = connection.authorization
                rootBookUrl = connection.rootBookUrl
                serverID = connection.serverID
                withContext(mainDispatcher) { onSuccess() }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLog.put("初始化webDav出错\n${e.message}", e)
                Toasters.get().toast("初始化webDav出错:${e.message}")
            }
        }
    }

    /**
     * 加载指定路径下的远程书籍列表 (对照 app VM loadRemoteBookList)。
     *
     * 不修改 [_currentPath] (面包屑由 [upPath] 维护), 仅记录 [lastLoadedPath] 供 [refresh]。
     *
     * @param path 远程路径, null 时用 [rootBookUrl]
     */
    fun loadPath(path: String?) {
        val auth = authorization
        val rootUrl = rootBookUrl
        if (auth == null || rootUrl == null) {
            Toasters.get().toast("没有配置webDav")
            return
        }
        val targetPath = path ?: rootUrl
        lastLoadedPath = targetPath
        scope.launch(IoDispatcher) {
            try {
                _isLoading.value = true
                _error.value = null
                sourceItems = emptyList()
                publishItems()
                val remoteBooks = operations.listFiles(targetPath, auth)
                    .filter { file ->
                        file.isDir
                            || bookFileRegex.matches(file.displayName)
                            || archiveFileRegex.matches(file.displayName)
                            || videoFileRegex.matches(file.displayName)
                    }
                    .map { RemoteBook.create(it) }
                sourceItems = remoteBooks
                publishItems()
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLog.put("获取webDav书籍出错\n${e.message}", e)
                Toasters.get().toast("获取webDav书籍出错\n${e.message}")
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * 进入子目录或返回根目录 (对照 app Activity.upPath + VM.loadRemoteBookList)。
     *
     * - isDefaultWebdav=true 时根路径前缀 "books/", 否则 "/"
     * - 拼接 [dirList] 中各 filename 形成面包屑路径
     * - 实际加载路径: [dirList] 非空时取末尾 path, 否则用 [rootBookUrl]
     */
    fun upPath() {
        val breadcrumb = (if (isDefaultWebdav) "books/" else "/") +
            dirList.joinToString("") { "${it.filename}/" }
        _currentPath.value = breadcrumb
        loadPath(dirList.lastOrNull()?.path ?: rootBookUrl)
    }

    /**
     * 加入书架 (对照 app VM.addToBookshelf + FileBook.importRemoteBook)。
     *
     * @param selection 选中的远程书籍集合
     * @param finally 完成回调 (无论成功失败均调用, 调用方清空 selection / 刷新列表)
     */
    fun addSelectionToBookshelf(
        selection: Set<RemoteBook>,
        finally: () -> Unit,
    ) {
        val auth = authorization
        if (auth == null) {
            Toasters.get().toast("没有配置webDav")
            finally()
            return
        }
        scope.launch(IoDispatcher) {
            _isLoading.value = true
            // 已完成的 path: 不读列表也不依赖列表对象, 列表在导入期间被刷新也不影响判定
            val done = mutableSetOf<String>()
            suspend fun importAll(targets: Collection<RemoteBook>): Throwable? = try {
                targets.forEach { remoteBook ->
                    operations.importRemoteBook(
                        authorization = auth,
                        serverID = serverID,
                        remoteBook = remoteBook,
                    )
                    done.add(remoteBook.path)
                    sourceItems.firstOrNull { it.path == remoteBook.path }?.isOnBookShelf = true
                }
                null
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                e
            }
            try {
                var error = importAll(selection)
                var pickedDir = false
                if (error != null && (error.isSecurityException() || error is InvalidBooksDirException)) {
                    // 选完保存位置后只重做没上成的那些一次
                    pickedDir = onPermissionDenied()
                    if (pickedDir) error = importAll(selection.filterNot { it.path in done })
                }
                if (error != null) {
                    val reason = error.localizedMessage ?: error.toString()
                    AppLog.put("导入出错\n$reason", error)
                    // 用户放弃选目录不再报一次; 其余失败如实提示一次
                    if (pickedDir || !(error.isSecurityException() || error is InvalidBooksDirException)) {
                        Toasters.get().toast("导入出错:$reason")
                    }
                }
            } finally {
                // 中途失败时前面已入库的条目同样要切成已上架, 故发布放在任何退出路径上都走
                publishItems()
                // 对照 app 端 callback 内 loading=false
                _isLoading.value = false
                withContext(mainDispatcher) { finally() }
            }
        }
    }

    /**
     * 视频条目的播放入口 (长按触发): 已入架取库里那本, 未入架造一本带未入架标记的临时书。
     *
     * 临时书不落库: 播放/目录全走既有未入架书链路 (章节不落库), 退出时由既有
     * “未入架书退出确认” 弹框决定是否入架。
     */
    fun playVideo(remoteBook: RemoteBook, onBook: (Book) -> Unit) {
        scope.launch(IoDispatcher) {
            val book = appDb.bookDao.getBookByFileName(remoteBook.filename)
                ?: videoTempBook(remoteBook)
            withContext(mainDispatcher) { onBook(book) }
        }
    }

    /** 未入架视频书 (不落库): 来源串与入架时的完全一致, 入架后不会变成另一本书。 */
    private fun videoTempBook(remoteBook: RemoteBook): Book {
        val origin = FileBookRemoteImportShared.remoteOrigin(remoteBook.path, serverID)
        return Book(
            bookUrl = origin,
            name = remoteBook.filename.substringBeforeLast("."),
            author = "",
            originName = remoteBook.filename,
            origin = origin,
            latestChapterTime = remoteBook.lastModify,
            totalChapterNum = 1,
            type = BookType.video or BookType.local or BookType.notShelf,
        )
    }

    /**
     * 开始阅读已上架书籍 (对照 app RemoteBookActivity.startRead)。
     *
     * - 图片书 (zip 漫画): 直接打开 —— 图就在包里按区间读, 不需看包内条目
     * - 其他格式: 按文件名取书架书籍 (与列表“已上架”同一判据) 直接阅读
     * - 压缩包 (非图片书): 先列包内书文件 (只读中央目录, 不下载整包), 再按原选章交互
     *   打开 —— 一本直接开, 多本让用户选, 选中的那本未入库则导入后打开。包位置取书自己的
     *   来源地址, 不要求包已下载到书籍目录
     *
     * @param remoteBook 远程书籍条目
     */
    fun startRead(remoteBook: RemoteBook) {
        val filename = remoteBook.filename
        scope.launch(IoDispatcher) {
            val book = appDb.bookDao.getBookByFile(filename)
            // 图片书: 包内图按区间读, 不必解析包内条目
            if (book != null && book.isImage) {
                onStartRead(book)
                return@launch
            }
            if (book != null && !archiveFileRegex.matches(filename)) {
                onStartRead(book)
                return@launch
            }
            if (book == null) return@launch
            // 列清单失败与“包里确实没有书文件”是两件事: 前者如实报错, 不伪装成纯图片包
            val names = try {
                FileBook.listArchiveBookFiles(book, remoteBook.size)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLog.put("读取压缩包条目失败\n${e.localizedMessage}", e, true)
                onStartRead(book)
                return@launch
            }
            // null = 包打不开 (定位不到/容器不支持): 如实报错, 不当作“包里没有书文件”
            if (names == null) {
                AppLog.put("无法读取压缩包\n${remoteBook.filename}", null, true)
                onStartRead(book)
                return@launch
            }
            when {
                names.isEmpty() -> onStartRead(book)
                names.size == 1 -> openArchiveEntry(book, names.first(), remoteBook.size)
                else -> {
                    val index = stages.choose(getString(Res.string.start_read), names)
                        ?: return@launch
                    names.getOrNull(index)?.let { openArchiveEntry(book, it, remoteBook.size) }
                }
            }
        }
    }

    /**
     * 打开包内某本书: 库里已有就直读, 否则导入该条目后读。
     *
     * 条目名即导入时落库的文件名, 按它取书与上架时的查库口径一致。
     * 写入被拒或未设保存位置时, 先让用户选定目录再导入一次; 用户取消或再次失败则收手。
     */
    private suspend fun openArchiveEntry(shelfBook: Book, entryName: String, archiveSize: Long) {
        // 包内条目在全系统以条目名作唯一标识 (落盘名、查库键都是它): 不同压缩包含同名条目时,
        // 这里会命中另一包的那本书。
        appDb.bookDao.getBookByFileName(entryName)?.let {
            onStartRead(it)
            return
        }
        // 先直接导入; 仅保存位置类失败时让用户选定目录后再导入一次
        var needSaveDir = false
        var book: Book? = null
        try {
            book = FileBook.importArchiveEntry(shelfBook, entryName, archiveSize)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            needSaveDir = e.isSecurityException() || e is InvalidBooksDirException
            if (!needSaveDir) {
                AppLog.put("导入压缩包书籍失败\n${e.localizedMessage ?: e}", e, true)
                return
            }
        }
        // 重选目录后重试一次; 用户取消则不再重试, 也不提示
        val picked = needSaveDir && onPermissionDenied()
        if (picked) {
            try {
                book = FileBook.importArchiveEntry(shelfBook, entryName, archiveSize)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLog.put("导入压缩包书籍失败\n${e.localizedMessage ?: e}", e, true)
                return
            }
        }
        when {
            book != null -> onStartRead(book)
            // 用户放弃了选目录: 不必再报一次
            needSaveDir && !picked -> Unit
            else -> Toasters.get().toast(getString(Res.string.unsupport_archivefile_entry))
        }
    }

    /** 刷新当前路径 (对照 app Activity 拉顶栏刷新按钮)。 */
    fun refresh() {
        loadPath(lastLoadedPath)
    }

    /**
     * 排序切换 (对照 app RemoteBookActivity.sortCheck)。
     *
     * @param newSortKey 新排序键 (与当前相同则切换升降序, 否则重置为升序)
     * @param onSortChanged 排序状态变更回调 (调用方刷新 UI 显示的 sortKeyState)
     */
    fun sortCheck(
        newSortKey: RemoteBookSort,
        onSortChanged: (RemoteBookSort, Boolean) -> Unit,
        reorderCurrent: Boolean = true,
    ) {
        if (sortKey == newSortKey) {
            sortAscending = !sortAscending
        } else {
            sortAscending = true
            sortKey = newSortKey
        }
        onSortChanged(sortKey, sortAscending)
        // Android 原入口随后 upPath 重新请求，避免在此产生一次原版没有的中间列表更新。
        if (reorderCurrent) publishItems()
    }

    /** 对照 app VM updateCallBackFlow/DataCallback.screen，空关键字恢复完整列表。 */
    fun updateFilter(key: String?) {
        filterKey = key?.takeIf { it.isNotBlank() }
        publishItems()
    }

    private fun publishItems() {
        val filtered = filterKey?.let { key ->
            sourceItems.filter { it.filename.contains(key) }
        } ?: sourceItems
        // copy 对齐旧 callbackFlow 每次 emit 新列表引用，也让 isOnBookShelf 原地变更可靠触发 UI。
        _items.value = sortItems(filtered).map { it.copy() }
    }

    /** 按 sortKey + sortAscending 排序 (对照 app VM dataFlow.map 排序逻辑)。 */
    private fun sortItems(list: List<RemoteBook>): List<RemoteBook> {
        val secondary: Comparator<RemoteBook> = when (sortKey) {
            RemoteBookSort.Name -> compareBy(AlphanumComparator) { it: RemoteBook -> it.filename }
            else -> compareBy { it: RemoteBook -> it.lastModify }
        }.let { if (sortAscending) it else it.reversed() }
        return list.sortedWith(compareBy<RemoteBook> { !it.isDir }.then(secondary))
    }
}

data class RemoteBookConnection(
    val authorization: Authorization,
    val rootBookUrl: String,
    val serverID: Long?,
    val isDefaultWebdav: Boolean,
)

interface RemoteBookConnectionProvider {
    suspend fun resolve(): RemoteBookConnection
}

private class DefaultRemoteBookConnectionProvider : RemoteBookConnectionProvider {
    override suspend fun resolve(): RemoteBookConnection {
        val serverId = AppConfigProviders.get().remoteServerId
        val server = AppDbProviders.get().serverDao.get(serverId)
        val config = server?.getWebDavConfig()
        if (config != null) {
            return RemoteBookConnection(
                authorization = Authorization(config),
                rootBookUrl = config.url,
                serverID = server.id,
                isDefaultWebdav = false,
            )
        }

        AppWebDavShared.upConfig()
        val authorization = AppWebDavShared.authorization
            ?: throw NoStackTraceException("webDav没有配置")
        val configUrl = AppConfigProviders.get().webDavUrl
        var rootUrl = if (configUrl.isEmpty()) "https://dav.jianguoyun.com/dav/" else configUrl
        if (!rootUrl.endsWith("/")) rootUrl = "$rootUrl/"
        PreferenceProviders.get().getString(PreferKey.webDavDir, "legado")
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { rootUrl = "$rootUrl$it/" }
        return RemoteBookConnection(
            authorization = authorization,
            rootBookUrl = "${rootUrl}books/",
            serverID = null,
            isDefaultWebdav = true,
        )
    }
}

interface RemoteBookOperations {
    suspend fun listFiles(path: String, authorization: Authorization): List<WebDavFile>

    suspend fun importRemoteBook(
        authorization: Authorization,
        serverID: Long?,
        remoteBook: RemoteBook,
    )
}

private class DefaultRemoteBookOperations : RemoteBookOperations {
    override suspend fun listFiles(
        path: String,
        authorization: Authorization,
    ): List<WebDavFile> = WebDav(path, authorization).listFiles()

    override suspend fun importRemoteBook(
        authorization: Authorization,
        serverID: Long?,
        remoteBook: RemoteBook,
    ) {
        FileBook.importRemoteBook(
            webDav = WebDav(remoteBook.path, authorization),
            serverID = serverID,
            name = remoteBook.filename,
            path = remoteBook.path,
            size = remoteBook.size,
            lastModify = remoteBook.lastModify,
            downloadFile = true,
        )
    }
}
