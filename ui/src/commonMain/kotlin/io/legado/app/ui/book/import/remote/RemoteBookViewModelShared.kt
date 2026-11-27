package io.legado.app.ui.book.import.remote

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern.archiveFileRegex
import io.legado.app.constant.AppPattern.bookFileRegex
import io.legado.app.constant.AppPattern.localAudioFileRegex
import io.legado.app.constant.AppPattern.videoFileRegex
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.exception.InvalidBooksDirException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.book.isImage
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavAuthProvider
import io.legado.app.lib.webdav.serverAuthProvider
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.fileBook.FileBookRemoteImportShared
import io.legado.app.model.fileBook.LocalMediaDirType
import io.legado.app.model.remote.RemoteBook
import io.legado.app.model.remote.RemoteBookEntry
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
    private val onStartRead: (Book, sourcePath: String) -> Unit = { _, _ -> },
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
    private var authProvider: WebDavAuthProvider? = null

    /** 最近一次 loadPath 的实际 URL (供 [refresh] 使用)。 */
    private var lastLoadedPath: String? = null

    /**
     * 页面生命周期内的目录列表缓存 (targetPath → 已载入列表, 含上架标记)。
     *
     * 返回已探索目录时直接复用, 不再发网络请求; 连接身份变化/页面销毁/显式刷新时清除。
     */
    private val pathCache = HashMap<String, List<RemoteBook>>()

    private val _dirDepth = MutableStateFlow(0)

    /** 当前目录栈深度 (根目录为 0): 预测返回在非零深度时不做整页预览。 */
    val dirDepth: StateFlow<Int> = _dirDepth.asStateFlow()

    /**
     * 当前目录列表代次: 换目录/刷新/换服务器都递增, 只允许本代请求发布列表/错误/加载结束。
     *
     * 代次与列表的读写都在主线程串行域内完成 (见 [loadPath]/[recheckShelfStatus]): IO 只持有
     * 本次请求的不可变快照, 因此"校验代次 + 发布"是同一个无挂起段。
     */
    private var listGeneration = 0L

    /** 批量导入成功标记的写入序号 (每次标记递增), 用于判定标记是否晚于某次重核的快照。 */
    private var shelfMarkSeq = 0L

    /** 本目录内由批量导入成功标记的条目: 路径 → 标记时的序号。 */
    private val batchShelfMarks = HashMap<String, Long>()

    /** 服务器初始化请求序号: 迟到的旧解析结果不得覆盖后选的服务器。 */
    private var initRequestSeq = 0L

    /**
     * 初始化 WebDav 配置 (对照 app VM initData)。
     *
     * - 未选自定义服务器 (偏好为 [AppConst.DEFAULT_WEBDAV_ID] 或默认值 0): 走默认 webdav (坚果云),
     *   调 [AppWebDavShared.upConfig] 完成认证, 拼接 rootBookUrl = rootWebDavUrl + "books/"
     *   (对照 app AppWebDav.defaultBookWebDav)
     * - 选中了自定义服务器: 必须取到该记录与其 WebDav 配置; 记录被删或配置损坏直接失败,
     *   不回退默认配置 (否则默认账号会被发到别人的服务器上)
     *
     * @param onSuccess 初始化成功回调 (调用方通常 [upPath] 拉取根目录列表)
     */
    fun initData(onSuccess: () -> Unit) {
        val requestSeq = ++initRequestSeq
        scope.launch(IoDispatcher) {
            try {
                val connection = connectionProvider.resolve()
                withContext(mainDispatcher) {
                    // 迟到的旧解析不得覆盖后选的服务器
                    if (requestSeq != initRequestSeq) return@withContext
                    // 换了服务器即丢弃旧目录: 旧目录的路径属于旧连接, 不能当新连接的当前位置
                    if (connection.serverID != serverID || connection.rootBookUrl != rootBookUrl) {
                        dirList.clear()
                        pathCache.clear()
                        _currentPath.value = null
                        _dirDepth.value = 0
                    }
                    isDefaultWebdav = connection.isDefaultWebdav
                    authorization = connection.authorization
                    rootBookUrl = connection.rootBookUrl
                    serverID = connection.serverID
                    // 默认配置绑定: 实际发送一律由动态 provider 覆盖 (即便调用方没带 provider),
                    // 避免用连接里那份固定 Authorization 直接发送
                    authProvider = connection.authProvider
                        ?: AppWebDavShared.authProvider.takeIf { connection.isDefaultWebdav }
                    // 换了服务器即换掉本目录: 旧代次的在途请求不得再发布
                    ++listGeneration
                    batchShelfMarks.clear()
                    onSuccess()
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLog.put("初始化webDav出错\n${e.message}", e)
                Toasters.get().toast("初始化webDav出错:${e.message}")
                withContext(mainDispatcher) {
                    // 解析失败不能继续把上一台服务器的连接与目录当成本次选择的连接
                    if (requestSeq != initRequestSeq) return@withContext
                    authorization = null
                    rootBookUrl = null
                    serverID = null
                    authProvider = null
                    isDefaultWebdav = false
                    dirList.clear()
                    pathCache.clear()
                    _currentPath.value = null
                    _dirDepth.value = 0
                    lastLoadedPath = null
                    sourceItems = emptyList()
                    ++listGeneration
                    _isLoading.value = false
                    publishItems()
                }
            }
        }
    }

    /**
     * 加载指定路径下的远程书籍列表 (对照 app VM loadRemoteBookList)。
     *
     * 不修改 [_currentPath] (面包屑由 [upPath] 维护), 仅记录 [lastLoadedPath] 供 [refresh]。
     *
     * @param path 远程路径, null 时用 [rootBookUrl]
     * @param useCache 已探索目录命中本页缓存时直接复用列表 (不发网络请求); 显式刷新传 false
     */
    fun loadPath(path: String?, useCache: Boolean = true) {
        scope.launch(mainDispatcher) {
            // 串行域: 连接身份/目标/代次在同一段内取定, 换掉本目录状态
            val auth = authorization
            val rootUrl = rootBookUrl
            if (auth == null || rootUrl == null) {
                Toasters.get().toast("没有配置webDav")
                return@launch
            }
            val provider = authProvider
            val sid = serverID
            val targetPath = path ?: rootUrl
            val generation = ++listGeneration
            lastLoadedPath = targetPath
            batchShelfMarks.clear()
            if (useCache) {
                pathCache[targetPath]?.let { cached ->
                    _isLoading.value = false
                    _error.value = null
                    sourceItems = cached
                    publishItems()
                    return@launch
                }
            }
            _isLoading.value = true
            _error.value = null
            sourceItems = emptyList()
            publishItems()
            // IO: 只持有本次请求的不可变参数, 做网络与 DAO
            val result = runCatching {
                withContext(IoDispatcher) {
                    operations.listEntries(targetPath, auth, provider, sid)
                        .filter { entry ->
                            entry.isDir
                                || bookFileRegex.matches(entry.name)
                                || archiveFileRegex.matches(entry.name)
                                || videoFileRegex.matches(entry.name)
                                || localAudioFileRegex.matches(entry.name)
                        }
                        .map { entry ->
                            val remoteBook = RemoteBook(entry)
                            remoteBook.isOnBookShelf = if (entry.isDir) {
                                // 目录条目: 仅按“目录本身被导入成目录书”判定, 不按名字回退
                                appDb.bookDao.getBook(
                                    FileBookRemoteImportShared.remoteOrigin(entry.path, sid)
                                ) != null
                            } else {
                                findShelfBook(remoteBook, sid) != null
                            }
                            remoteBook
                        }
                }
            }
            // 回到主线程: 代次未变才发布 (列表/错误/加载结束都属于本代)
            if (generation != listGeneration) return@launch
            _isLoading.value = false
            result.onSuccess { remoteBooks ->
                // 同目录刷新时本代批量导入可能已确认入库而这次查询还没看到: 用本代标记补上
                // (代次切换时已清空上一代标记, 故此处无需水位)
                sourceItems = mergeBatchShelfMarks(remoteBooks, 0L)
                pathCache[targetPath] = sourceItems
                publishItems()
            }.onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.put("获取webDav书籍出错\n${e.message}", e)
                Toasters.get().toast("获取webDav书籍出错\n${e.message}")
                _error.value = e.message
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
        _dirDepth.value = dirList.size
        loadPath(dirList.lastOrNull()?.path ?: rootBookUrl)
    }

    /**
     * 加入书架 (对照 app VM.addToBookshelf + FileBook.importRemoteBook)。
     *
     * @param selection 选中的远程书籍集合
     * @param finally 完成回调 (无论成功失败均调用); 参数是应当从当前选择里移除的路径:
     *   - 同代: 本次提交的集合 (原定规则)
     *   - 换过代次但仍是同一来源同一目录 (同目录刷新): 只含确已入库且已为本目录标记过的路径
     *   - 换了来源或目录: 空集 (新目录的勾选不得被旧批次动到)
     */
    fun addSelectionToBookshelf(
        selection: Set<RemoteBook>,
        finally: (removePaths: Set<String>) -> Unit,
    ) {
        scope.launch(mainDispatcher) {
            // 串行域: 冻结本批次的连接身份与目标目录 (IO 期间这些字段可能被改)
            val auth = authorization
            // 本次提交的路径: 同代按原定规则整片交还
            val submitted = selection.map { it.path }.toSet()
            if (auth == null) {
                Toasters.get().toast("没有配置webDav")
                finally(submitted)
                return@launch
            }
            val provider = authProvider
            val sid = serverID
            val rootUrl = rootBookUrl
            val batchPath = lastLoadedPath
            val batchGeneration = listGeneration
            _isLoading.value = true
            // 已完成的 path: 不读列表也不依赖列表对象, 列表在导入期间被刷新也不影响判定
            val done = mutableSetOf<String>()
            suspend fun importAll(targets: Collection<RemoteBook>): Throwable? = try {
                targets.forEach { remoteBook ->
                    operations.importRemoteBook(
                        authorization = auth,
                        authProvider = provider,
                        serverID = sid,
                        remoteBook = remoteBook,
                    )
                    done.add(remoteBook.path)
                    // 标记写入属列表状态: 进主线程串行域做 copy-on-write 并记录水位,
                    // 既不原地改快照, 也让并发的重核能判定"这次入架晚于我的快照"。
                    // 只标记仍属本批次连接与目录的列表: 换了连接后同 path 是另一本书
                    withContext(mainDispatcher) {
                        if (serverID == sid && rootBookUrl == rootUrl && lastLoadedPath == batchPath) {
                            markShelved(remoteBook.path)
                        }
                    }
                }
                null
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                e
            }
            try {
                // 导入本身走 IO; 成功标记在 importAll 内切回主线程串行域
                var error = withContext(IoDispatcher) { importAll(selection) }
                var pickedDir = false
                if (error != null && (error.isSecurityException() || error is InvalidBooksDirException)) {
                    // 选完保存位置后只重做没上成的那些一次 (选择器在主线程弹)
                    pickedDir = onPermissionDenied()
                    if (pickedDir) {
                        error = withContext(IoDispatcher) { importAll(selection.filterNot { it.path in done }) }
                    }
                }
                if (error != null) {
                    val reason = error.message ?: error.toString()
                    AppLog.put("导入出错\n$reason", error)
                    // 用户放弃选目录不再报一次; 其余失败如实提示一次
                    if (pickedDir || !(error.isSecurityException() || error is InvalidBooksDirException)) {
                        Toasters.get().toast("导入出错:$reason")
                    }
                }
            } finally {
                // 中途失败时前面已入库的条目同样要切成已上架, 故发布放在任何退出路径上都走
                // (与标记写入同处主线程串行域)
                withContext(mainDispatcher) {
                    // 本批确已入库的路径使对应目录缓存失效: 之后回到该目录重新取库, 不读旧上架标
                    if (done.isNotEmpty()) pathCache.remove(batchPath)
                    publishItems()
                    // 只有本批次仍是原列表代次时才由它清加载态; 换目录后新请求的加载态
                    // 不能被旧批次提前清掉 (选择改由回调交还的路径收口)
                    val sameGeneration = listGeneration == batchGeneration
                    if (sameGeneration) _isLoading.value = false
                    // 交还应当移除的路径: 换代但仍是同一来源同一目录 (同目录刷新) 时,
                    // 只移除确已入库且已为本目录标记的那些; 换了来源/目录则一个都不动
                    val removePaths = when {
                        sameGeneration -> submitted
                        serverID == sid && rootBookUrl == rootUrl && lastLoadedPath == batchPath ->
                            done.filter { it in batchShelfMarks }.toSet()
                        else -> emptySet()
                    }
                    // 完成回调无条件交付 (调用方据此关闭自己的弹窗), 移除范围由上面的判定收口
                    finally(removePaths)
                }
            }
        }
    }

    /**
     * 已上架条目打开详情 (长按): 取库里那本 (不重新导入), 详情页可再做远端信息重解析。
     */
    fun openBookInfo(remoteBook: RemoteBook, onBook: (Book) -> Unit) {
        scope.launch(IoDispatcher) {
            val book = findShelfBook(remoteBook) ?: return@launch
            withContext(mainDispatcher) { onBook(book) }
        }
    }

    /**
     * 视频条目的播放入口 (长按触发): 已入架取库里那本, 未入架造一本带未入架标记的临时书。
     *
     * 临时书不落库: 播放/目录全走既有未入架书链路 (章节不落库), 退出时由既有
     * “未入架书退出确认” 弹框决定是否入架。
     */
    fun playVideo(remoteBook: RemoteBook, onBook: (Book, sourcePath: String) -> Unit) {
        scope.launch(IoDispatcher) {
            val book = findShelfBook(remoteBook) ?: videoTempBook(remoteBook)
            withContext(mainDispatcher) { onBook(book, remoteBook.path) }
        }
    }

    /**
     * 远程条目对应的书架书 (标记/单击/长按共用同一判据)。
     *
     * 视频按来源串取: 它就是视频书的主键, 未命中即未上架 —— 不按文件名回退, 否则同名但
     * 不同目录/不同服务器的另一个文件会被认成这本。
     * 其余条目 (已下载副本、压缩包内书) 主键是本地文件, 先按来源串再按文件名尾名取。
     */
    private suspend fun findShelfBook(
        remoteBook: RemoteBook,
        serverID: Long? = this.serverID,
    ): Book? {
        val origin = FileBookRemoteImportShared.remoteOrigin(remoteBook.path, serverID)
        if (videoFileRegex.matches(remoteBook.filename)) return appDb.bookDao.getBook(origin)
        return appDb.bookDao.getBook(origin) ?: appDb.bookDao.getBookByFile(remoteBook.filename)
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
            val book = findShelfBook(remoteBook)
            // 图片书: 包内图按区间读, 不必解析包内条目
            if (book != null && book.isImage) {
                onStartRead(book, remoteBook.path)
                return@launch
            }
            if (book != null && !archiveFileRegex.matches(filename)) {
                onStartRead(book, remoteBook.path)
                return@launch
            }
            if (book == null) return@launch
            val archiveSize = remoteBook.size
            // 列清单失败与“包里确实没有书文件”是两件事: 前者如实报错, 不伪装成纯图片包
            val files = try {
                FileBook.listArchiveBookFiles(book, archiveSize)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLog.put("读取压缩包条目失败\n${e.message}", e, true)
                reportUnreadableArchive()
                return@launch
            }
            // null = 包打不开 (定位不到/容器不支持): 如实报错, 不当作“包里没有书文件”
            if (files == null) {
                AppLog.put("无法读取压缩包\n${remoteBook.filename}", null, true)
                reportUnreadableArchive()
                return@launch
            }
            when {
                files.isEmpty() -> onStartRead(book, remoteBook.path)
                files.size == 1 ->
                    openArchiveEntry(book, files.first(), archiveSize, remoteBook.path)
                else -> {
                    // 选择项显示解码后的条目名, 选中的仍是该条目的原始定位键
                    val index = stages.choose(
                        getString(Res.string.start_read), files.map { it.displayName }
                    ) ?: return@launch
                    files.getOrNull(index)
                        ?.let { openArchiveEntry(book, it, archiveSize, remoteBook.path) }
                }
            }
        }
    }

    /**
     * 打开包内某本书: 库里已有就直读, 否则导入该条目后读。
     *
     * 查库按解码后条目名的末段 (与保存时的落盘名同一口径), 定位用原始条目名。
     * 写入被拒或未设保存位置时, 先让用户选定目录再导入一次; 用户取消或再次失败则收手。
     */
    private suspend fun openArchiveEntry(
        shelfBook: Book,
        file: FileBookRemoteImportShared.ArchiveBookFile,
        archiveSize: Long,
        sourcePath: String,
    ) {
        // 落盘名与查库键都是解码后条目名的末段 (与保存时同一口径), 定位仍用原始条目名;
        // 不同压缩包含同名条目时会命中另一包的那本书 (既有查库口径不变)
        val saveName = FileUtilsCommon.getName(file.displayName)
        appDb.bookDao.getBookByFileName(saveName)?.let {
            onStartRead(it, sourcePath)
            return
        }
        // 一次请求只物化一次: 取出条目字节后容器与句柄已关闭, 之后不再读包/重解压
        val materialized = try {
            FileBook.materializeArchiveEntry(shelfBook, file.entryName, archiveSize)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            AppLog.put("导入压缩包书籍失败\n${e.message ?: e}", e, true)
            return
        } ?: run {
            Toasters.get().toast(getString(Res.string.unsupport_archivefile_entry))
            return
        }
        // 先直接保存; 仅保存位置类失败时让用户选定目录后再保存一次 (不再读包)
        var needSaveDir = false
        var book: Book? = null
        try {
            book = FileBook.saveArchiveEntry(materialized)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            needSaveDir = e.isSecurityException() || e is InvalidBooksDirException
            if (!needSaveDir) {
                AppLog.put("导入压缩包书籍失败\n${e.message ?: e}", e, true)
                return
            }
        }
        // 重选目录后重试一次; 用户取消则不再重试, 也不提示
        val picked = needSaveDir && onPermissionDenied()
        if (picked) {
            try {
                book = FileBook.saveArchiveEntry(materialized)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLog.put("导入压缩包书籍失败\n${e.message ?: e}", e, true)
                return
            }
        }
        when {
            book != null -> onStartRead(book, sourcePath)
            // 用户放弃了选目录: 不必再报一次
            needSaveDir && !picked -> Unit
            else -> Toasters.get().toast(getString(Res.string.unsupport_archivefile_entry))
        }
    }

    /**
     * 返场只重核刚打开的那一项的上架状态: 只看库, 不联网刷新列表。
     *
     * 供从播放器/阅读页返回时用 —— 那边可能刚上架或下架过。其余条目与其选中状态不动。
     *
     * @param path 刚打开/操作的远程条目路径 (来自该次导航本身, 不是全局最近值)
     * @param onDone 该项最新上架状态; 页面据此只调整这一条的勾选
     */
    suspend fun recheckShelfStatus(path: String, onDone: ((isOnBookShelf: Boolean) -> Unit)? = null) {
        // 主线程无挂起段: 列表/服务器/代次/水位一次取定 (调用方在页面 effect 内)
        val generation = listGeneration
        val sid = serverID
        val startSeq = shelfMarkSeq
        val target = sourceItems.firstOrNull { !it.isDir && it.path == path } ?: return
        // IO: 只查这一条, 结果以数据库为准 (含"已下架"的 false)
        val onShelf = withContext(IoDispatcher) { findShelfBook(target, sid) != null }
        // 回到主线程的同一段: 代次/服务器都对上才发布 (调用方 effect 取消即放弃本次结果)
        if (generation != listGeneration || serverID != sid) return
        // 本次快照之后由批量导入确认入库的条目不回退 (数据库此刻可能还看不到该行)
        val marked = batchShelfMarks[path]?.let { it > startSeq } == true
        val effective = onShelf || marked
        if (target.isOnBookShelf != effective) {
            sourceItems = sourceItems.map {
                if (!it.isDir && it.path == path) it.copy(isOnBookShelf = effective) else it
            }
            lastLoadedPath?.let { cachedPath ->
                pathCache[cachedPath]?.let { cached ->
                    pathCache[cachedPath] = cached.map {
                        if (!it.isDir && it.path == path) it.copy(isOnBookShelf = effective) else it
                    }
                }
            }
            publishItems()
        }
        onDone?.invoke(effective)
    }

    /** 压缩包读不出条目 (打不开/容器不支持): 只提示, 不导航 —— 没有可读的目录可进。 */
    private suspend fun reportUnreadableArchive() {
        withContext(mainDispatcher) {
            Toasters.get().toast(getString(Res.string.unsupport_archivefile_entry))
        }
    }

    /** 刷新当前路径 (对照 app Activity 拉顶栏刷新按钮): 绕过并清空本页该目录缓存。 */
    fun refresh() {
        lastLoadedPath?.let { pathCache.remove(it) }
        loadPath(lastLoadedPath, useCache = false)
    }

    /** 页面真退出: 丢弃本页目录缓存。 */
    fun clearDirectoryCache() {
        pathCache.clear()
    }

    /** 当前所在目录的引用 (右上角“把当前目录导入为目录书”用)。 */
    fun currentDirRef(): String? = dirList.lastOrNull()?.path ?: rootBookUrl

    /** 按来源串找当前目录已被导入成的目录书 (未导入返回 null)。 */
    suspend fun findDirBook(dirRef: String): Book? = withContext(IoDispatcher) {
        appDb.bookDao.getBook(FileBookRemoteImportShared.remoteOrigin(dirRef, serverID))
    }

    /** 打开已导入的目录书 (右上角菜单用: 没有条目对象时按目录引用直取)。 */
    fun openDirBook(dirRef: String) {
        val ref = FileBookRemoteImportShared.remoteOrigin(dirRef, serverID)
        scope.launch {
            val book = appDb.bookDao.getBook(ref) ?: return@launch
            withContext(mainDispatcher) { onStartRead(book, ref) }
        }
    }

    /**
     * 把远程目录导入为目录书。
     *
     * 导入本身与本地目录书共用同一套落库流程; 书目信息/封面按目录里的刮削产物补。
     */
    fun importDirBook(dirRef: String, dirType: LocalMediaDirType, onDone: (Book?) -> Unit) {
        scope.launch {
            // 目录引用转成远程引用 (带服务器身份) 后才是目录书的书籍地址
            val ref = FileBookRemoteImportShared.remoteOrigin(dirRef, serverID)
            val result = runCatching {
                withContext(IoDispatcher) {
                    operations.importMediaDir(ref, dirType)
                }
            }
            withContext(mainDispatcher) {
                result.onSuccess { onDone(it) }.onFailure { e ->
                    if (e is CancellationException) throw e
                    AppLog.put("导入目录书失败\n${e.message}", e)
                    Toasters.get().toast("导入目录书失败\n${e.message}")
                    onDone(null)
                }
            }
        }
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

    /**
     * 把本代已由批量导入确认入库的条目合并进列表快照。
     *
     * 数据库此刻可能还查不到刚入库的行, 而 [batchShelfMarks] 已记下"确已入库并属本目录"。
     * 调用方必须在主线程串行域内调用 (标记只在该域写入)。
     *
     * @param afterSeq 只认序号大于它的标记: 返场重核用本次快照的水位, 本代列表首次加载传 0
     */
    private fun mergeBatchShelfMarks(items: List<RemoteBook>, afterSeq: Long): List<RemoteBook> {
        val marked = batchShelfMarks.filterValues { it > afterSeq }.keys
        if (marked.isEmpty()) return items
        return items.map { item ->
            if (!item.isOnBookShelf && item.path in marked) item.copy(isOnBookShelf = true) else item
        }
    }

    /**
     * 批量导入成功后标记本目录条目为已上架 (copy-on-write)。
     *
     * 只在主线程串行域调用: 替换列表元素而非原地改快照, 并记录写入水位, 供并发重核判断
     * 该次入架是否发生在其快照之后。
     */
    private fun markShelved(path: String) {
        batchShelfMarks[path] = ++shelfMarkSeq
        val index = sourceItems.indexOfFirst { it.path == path }
        if (index >= 0) {
            val current = sourceItems[index]
            if (!current.isOnBookShelf) {
                sourceItems =
                    sourceItems.toMutableList().also { it[index] = current.copy(isOnBookShelf = true) }
            }
        }
        val cachedPath = lastLoadedPath ?: return
        val cached = pathCache[cachedPath] ?: return
        val cachedIndex = cached.indexOfFirst { it.path == path }
        if (cachedIndex < 0 || cached[cachedIndex].isOnBookShelf) return
        pathCache[cachedPath] = cached.toMutableList().also {
            it[cachedIndex] = it[cachedIndex].copy(isOnBookShelf = true)
        }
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
    /**
     * 每次真实发送时取凭据的动态认证来源。
     *
     * 默认配置绑定的会话按全局配置快照取; 自定义服务器的会话按该服务器 ID 每次查库取当前
     * 记录 (记录被删/改后随之变化, 取不到即失败, 不回退默认配置)。
     */
    val authProvider: WebDavAuthProvider? = null,
)

interface RemoteBookConnectionProvider {
    suspend fun resolve(): RemoteBookConnection
}

private class DefaultRemoteBookConnectionProvider : RemoteBookConnectionProvider {
    override suspend fun resolve(): RemoteBookConnection {
        val serverId = AppConfigProviders.get().remoteServerId
        // 0 = 偏好从未写入 (四端默认值), -1 = 用户显式切回默认; 两者都不是自定义服务器
        if (serverId != AppConst.DEFAULT_WEBDAV_ID && serverId != 0L) {
            // 选中了自定义服务器: 记录缺失或配置损坏必须拒绝, 不能回退默认配置
            val server = AppDbProviders.get().serverDao.get(serverId)
                ?: throw NoStackTraceException("webDav服务器不存在: $serverId")
            val config = server.getWebDavConfig()
                ?: throw NoStackTraceException("webDav服务器配置损坏: $serverId")
            return RemoteBookConnection(
                authorization = Authorization(config),
                rootBookUrl = config.url,
                serverID = server.id,
                isDefaultWebdav = false,
                // 自定义服务器也按库当前记录取凭据: 记录被删/改后, 每次真实发送取到的是当时那份,
                // 不会用会话建立时的旧凭据继续请求 (取不到即失败, 不回退默认配置)
                authProvider = serverAuthProvider(server.id),
            )
        }

        AppWebDavShared.upConfig()
        val authorization = AppWebDavShared.authorization
            ?: throw NoStackTraceException("webDav没有配置")
        // 根地址取共享层同一份快照 (含子目录), 不在本处再拼一次
        return RemoteBookConnection(
            authorization = authorization,
            rootBookUrl = "${AppWebDavShared.rootWebDavUrl}books/",
            serverID = null,
            isDefaultWebdav = true,
            authProvider = AppWebDavShared.authProvider,
        )
    }
}

interface RemoteBookOperations {

    /** 列目录条目。 */
    suspend fun listEntries(
        path: String,
        authorization: Authorization,
        authProvider: WebDavAuthProvider? = null,
        serverID: Long? = null,
    ): List<RemoteBookEntry>

    suspend fun importRemoteBook(
        authorization: Authorization,
        authProvider: WebDavAuthProvider? = null,
        serverID: Long?,
        remoteBook: RemoteBook,
    )

    /** 目录书导入。 */
    suspend fun importMediaDir(dirRef: String, dirType: LocalMediaDirType): Book
}

private class DefaultRemoteBookOperations : RemoteBookOperations {
    override suspend fun listEntries(
        path: String,
        authorization: Authorization,
        authProvider: WebDavAuthProvider?,
        serverID: Long?,
    ): List<RemoteBookEntry> {
        return WebDav(path, authorization, authProvider).listFiles().map { file ->
            RemoteBookEntry(
                name = file.displayName,
                path = file.path,
                size = file.size,
                lastModified = file.lastModify,
                isDir = file.isDir,
            )
        }
    }

    override suspend fun importRemoteBook(
        authorization: Authorization,
        authProvider: WebDavAuthProvider?,
        serverID: Long?,
        remoteBook: RemoteBook,
    ) {
        FileBook.importRemoteBook(
            webDav = WebDav(remoteBook.path, authorization, authProvider),
            serverID = serverID,
            name = remoteBook.filename,
            path = remoteBook.path,
            size = remoteBook.size,
            lastModify = remoteBook.lastModify,
            downloadFile = true,
        )
    }

    override suspend fun importMediaDir(dirRef: String, dirType: LocalMediaDirType): Book =
        FileBookRemoteImportShared.importRemoteMediaDir(dirRef, dirType)
}
