package io.legado.app.ui.root

import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.constant.SourceType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.Review
import io.legado.app.help.DirectLinkUploadRule
import io.legado.app.help.RssToolbarActions
import io.legado.app.help.book.effectiveBookSaveDir
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.fileBook.LocalMediaDirType
import io.legado.app.ui.book.import.ImportFileItem
import io.legado.app.ui.book.read.config.FontItem
import io.legado.app.ui.book.source.BookSourceSort
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.ui.widget.dialog.WaitDialogHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import io.legado.app.utils.FlowBus
import io.legado.app.utils.encodeURI
import io.legado.app.utils.isAbsUrl
import io.legado.app.web.WebServerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** AppRoot 只依赖能力面；实现由唯一系统入口注册。 */
interface PlatformCapabilities {
    fun unsupported(capability: String) {
        Toasters.get().toast("当前平台暂不支持：$capability")
    }

    fun exitApplication()

    /**
     * 统一返回链没消费返回 (栈里也没有可出的页) 时的兜底。
     *
     * 只有 Android 有真实现 (对照原 MainActivity 的 back 回调: 先提示、2 秒内再按退回调用方);
     * 其余端无此语义 (没上一页时返回本就无事可做), 默认空实现即正确行为。
     */
    fun onBackUnconsumed() {}

    /** 非主页根栈（如 Android 外部打开单页阅读宿主）显式退出当前宿主，默认空实现。 */
    fun finishCurrentHost() {}

    fun openExternalUrl(url: String)

    /**
     * 打开外部链接 (带 MIME 类型, 供跳转确认等显式指定打开类型的场景; 默认实现忽略 mimeType)。
     * Android 端实现同步: mimeType 非空时 setDataAndType 打开 (对照原版 OpenUrlConfirmDialog.openUrl)。
     */
    fun openExternalUrl(url: String, mimeType: String?) {
        openExternalUrl(url)
    }

    fun shareText(text: String)

    /**
     * 网页搜索 (对照原版 TextActionMenu.menu_browser): [text] 是 URL 就直接打开, 否则搜索它。
     * 默认走 bing; Android 覆写为 ACTION_VIEW / ACTION_WEB_SEARCH 交系统选择应用。
     */
    fun searchWeb(text: String) {
        val url = if (text.isAbsUrl()) {
            text
        } else {
            "https://www.bing.com/search?q=" + text.encodeURI()
        }
        openExternalUrl(url)
    }

    /**
     * 打开 WebView (2026-08-06 用户拍板: 中转 WebView 界面不再内嵌路由):
     * 桌面端 = 独立浏览器窗口 (cookie 经 sourceKey 回写);
     * 移动端 = 保持原 WebViewRoute 内嵌路由 (表单登录/验证的对话框语义)。
     * 功能契约 (各端都要保留): cookie 回写 / 登录确认 (isLogin) / 验证回传 (saveResult)。
     */
    fun openWebView(url: String, sourceKey: String = "", sourceName: String = "") {
        openExternalUrl(url)
    }

    /**
     * 书源 URL 登录直开窗 (2026-08-07 用户拍板: 去掉登录中转界面;
     * 2026-08-19 用户拍板: 登录直进全屏 WebView, 去掉对话框外壳)。
     *
     * 仅 URL 登录 (loginUi 为空) 时调用; 返回 true = 平台已直接处理 (推全屏 WebView 路由 /
     * 桌面端开独立浏览器窗口), 调用方不再弹 sourceLogin Overlay 对话框。
     * 默认实现 (Android/iOS/鸿蒙): 推全屏 [AppRoute.WebView] 路由 (isLogin=true,
     * 对照原版 WebViewActivity 全屏登录页), cookie 回写由 WebView slot 按 [sourceKey] 完成;
     * 桌面端 override 为带 isLogin 工具栏的独立浏览器窗口。
     * 功能契约: 登录窗口必须带 isLogin 语义 (工具栏"确定" = 确认 cookie 后 reload 关窗) +
     * cookie 按 [sourceKey] 回写 (登录态可复用)。
     *
     * [sourceName] / [sourceType] 对照原版 intent 的 sourceName/sourceType: 前者作标题栏副标题
     * 与登录页标题 (getString(login_source, 源名)), 后者供禁用源/删除源菜单按源类型操作
     * (HttpTTS 登录不能按书源删)。
     */
    fun openLoginWebView(
        url: String,
        sourceKey: String,
        sourceName: String = "",
        sourceType: Int = SourceType.book,
    ): Boolean {
        AppNavigatorProviders.get().push(
            AppRoute.WebView(
                url = url,
                sourceName = sourceName,
                sourceKey = sourceKey,
                sourceType = sourceType,
                isLogin = true,
            )
        )
        return true
    }

    /**
     * RSS 阅读直开窗 (2026-08-07 用户拍板: RSS 阅读页去外壳, 功能移入浏览器窗口工具栏)。
     *
     * 返回 true = 平台已处理 (弹出带 RSS 工具栏的浏览器窗口), 调用方不再渲染 ReadRssScreen
     * 页面外壳 (移动端默认 false, 保持内嵌页面)。窗口工具栏带 收藏/朗读/分享/登录 按钮
     * (目录不入窗口工具栏: 弹层在主窗口, 会被 RSS 独立窗口遮挡)
     * (动作经 [RssToolbarActions] 回调回 shared), 星收藏态经 [RssToolbarActions.onStarChanged]
     * 反推更新; 窗口被关闭时平台实现负责让 RSS 路由出栈。
     *
     * @param js 源注入脚本 (无正文规则、直接加载网址时传入): 原版在每次网页加载完成后执行,
     *   平台实现应在每次导航完成时执行它 (有正文规则时脚本已随正文 HTML 内联, 传 null)。
     */
    fun openRssReader(
        book: Book,
        chapter: BookChapter?,
        url: String,
        html: String?,
        headerMap: Map<String, String>,
        actions: RssToolbarActions,
        js: String? = null,
    ): Boolean = false

    /**
     * 更新已打开的 RSS 直开窗内容 (每次明确加载结果推给原窗口, 不新开窗口)。
     *
     * 按 [actions] 定位窗口 (与 [openRssReader] 传同一个 actions 实例); 窗口标题/书源
     * 菜单目标/cookie 标签随 [book] (当前订阅) 更新。默认 no-op: 移动端无 RSS 直开窗。
     */
    fun updateRssReader(
        book: Book,
        actions: RssToolbarActions,
        url: String,
        html: String?,
        headerMap: Map<String, String>,
        js: String?,
    ) = Unit

    /**
     * RSS 阅读是否直开独立窗口 (2026-08-07): true 时 ReadRssRoute 跳过页面外壳渲染
     * (内容加载期间无占位界面, 就绪后经 [openRssReader] 开窗); 移动端 false 保持内嵌页面。
     */
    val rssDirectWindow: Boolean get() = false

    /**
     * 该端是否有可用于**页面内子状态返回**的返回通道: Android/鸿蒙的返回键与返回手势 (系统交给
     * 应用), 桌面的 ESC 统一返回链。
     *
     * false 的端 (iOS) 虽有应用层边缘返回手势 (只作用于页面栈, 覆盖不到根页与全屏播放器内部),
     * 仍按"无系统返回通道"处理: 页面内的子状态必须自带可见退出口 (书架文件夹样式分组内顶栏返回
     * 箭头 / 视频页全屏退出钮)。
     */
    val supportsSystemBack: Boolean get() = true

    // 书籍路由解析: shared 无 DB 能力, 按 bookUrl 解析为 BookRef 供 LaunchRequest 路由导航
    suspend fun resolveBookRef(bookUrl: String): BookRef? = null

    // 主题: 切换日夜模式 (对照 app 端 ThemeConfig.applyDayNight)
    fun applyDayNight() = unsupported("applyDayNight")

    // 剪贴板: 复制文本 (对照 app 端 sendToClip)
    fun copyToClipboard(text: String) = unsupported("copyToClipboard")

    fun getClipboardText(): String? = null

    // 导出分发: 上传文件到直链上传规则接口并解析直链 (对照原版 DirectLinkUpload.upLoad)
    // onResult 传 null 表失败 (失败提示由实现内 toast, 对照原版 errorLiveData → toastOnUi)
    fun upLoadFile(fileName: String, file: Any, contentType: String, onResult: (String?) -> Unit) =
        unsupported("上传文件")

    fun testDirectLinkUpload(
        rule: DirectLinkUploadRule,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit,
    ) = unsupported("测试直链上传")

    // Web 服务: 启停服务 (Android 起 Service 壳, 其余端直接调 WebServerManager)
    fun setWebService(enabled: Boolean) = unsupported("setWebService")

    // Web 服务: 当前访问地址 ("" = 未运行), 开关态与副标题都由它派生
    val webServiceAddress: StateFlow<String> get() = WebServiceAddressState.flow

    // 评论列表对话框 (对照 app 端 ReviewListDialog BottomSheetDialogFragment)
    // 返回 true 表示平台已弹出对话框; false 时调用方回退共享列表页
    fun showReviewListDialog(
        book: Book,
        chapter: BookChapter?,
        paragraphIndex: Int,
        parentReview: Review? = null,
    ): Boolean = false

    // 默认封面画廊弹窗 (对照 app 端 DefaultCoverGalleryDialog)
    fun showDefaultCoverGallery(isNight: Boolean) = unsupported("选择默认封面")

    // 刷新默认封面缓存 (app 端清 BookCover Drawable 解码缓存; 列表缓存已按 raw 串自动失效)
    fun refreshDefaultCover() = unsupported("刷新默认封面")

    // 跳转系统 TTS 设置页 (app 端 IntentHelp.openTTSSetting)
    fun openTtsSettings() = unsupported("系统 TTS 设置")

    /** 弹出 HttpTTS 引擎新增/编辑对话框 (对照 app 端 HttpTtsEditDialog, engine=null 新增) */
    fun showHttpTtsEditDialog(engine: HttpTTS?) = unsupported("编辑 TTS 引擎")

    /** 保存引擎后刷新平台正在使用的朗读配置。 */
    fun onHttpTtsEdited(engine: HttpTTS) = Unit

    /** 朗读引擎配置变更后按最新配置重新选路（仅已运行朗读时由各端重载，未运行不启动）。 */
    fun onTtsEngineChanged() = Unit

    // 触摸滑动阈值 (对照 app 端 ViewConfiguration.get(ctx).scaledTouchSlop), 默认 0
    fun getScaledTouchSlop(): Int = 0

    // 导入本地书籍平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照 app 端 ImportBookActivity 同名方法
    /** 选择导入根目录 (对照 onPickFolder / selectFolder.launch) */
    fun pickImportFolder() = unsupported("选择导入目录")

    /** 扫描当前文件夹及子文件夹 (对照 onScanFolder / scanFolder) */
    fun scanImportFolder() = unsupported("扫描导入目录")

    /** 弹出文件名导入 js 编辑框 (对照 onAlertImportFileName / alertImportFileName) */
    fun alertImportFileName() = unsupported("按文件名导入")

    /**
     * 将选中条目上架 (对照 onAddSelectionToBookshelf / addSelectionToBookshelf), 完成后回调 onComplete。
     * [scope] 是发起本次上架的页面请求作用域, 导入随它取消。
     */
    fun addImportSelectionToBookshelf(
        items: List<ImportFileItem>,
        onComplete: () -> Unit = {},
        scope: CoroutineScope,
    ) {
        unsupported("导入所选书籍")
    }

    /**
     * 直接导入用户在系统面板里选定的书文件 (多选, 不经列表勾选): 与 [addImportSelectionToBookshelf]
     * 同一条导入链, 完成后回调 onComplete。调用方已按扩展名筛过并提示过不支持的文件。
     *
     * [scope] 是发起本次导入的页面请求作用域, 导入与等待随它取消。
     */
    fun importPickedBookFiles(
        files: List<PickedFile>,
        onComplete: () -> Unit = {},
        scope: CoroutineScope,
    ) {
        unsupported("导入所选书籍")
    }

    /**
     * 选择目录并导入为本地媒体/漫画目录书。
     *
     * 目录引用来自导入页列表里的目录条目 ([dirRef]), 或经既有“书籍目录”选择器
     * ([pickBookTreeUri]) 让用户选; 两个来源的目录授权均已登记 (Android SAF 持久树权限 /
     * iOS、鸿蒙 BookTree 授权 / 桌面绝对路径), 重启后可直接访问; 目录本身只被引用,
     * 不复制其中任何媒体文件。
     *
     * @param type 用户选定的目录内容类型 (视频/音频/漫画)
     * @param scope 发起本次导入的页面请求作用域, 目录选择与导入随它取消
     * @param dirRef 已选定的目录引用 (导入页里的目录条目给出, 免再弹选择器);
     *   null = 经 [pickBookTreeUri] 让用户选
     */
    fun importLocalMediaDir(
        type: LocalMediaDirType,
        scope: CoroutineScope,
        dirRef: String? = null,
    ) {
        scope.launch {
            val parent = currentCoroutineContext()[Job]
            val selected = dirRef ?: run {
                try {
                    awaitBookTreeUriSelection(parent)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.put("选择目录失败\n${e.message}", e)
                    Toasters.get().toast("选择目录失败")
                    null
                }
            } ?: return@launch
            try {
                val book = withContext(IoDispatcher) {
                    FileBook.importLocalMediaDir(selected, type)
                }
                Toasters.get().toast("已导入目录书：${book.name}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("导入目录书失败\n${e.message}", e)
                Toasters.get().toast("导入目录书失败\n${e.message}")
            }
        }
    }

    /** 更新搜索过滤关键字 (对照 onSearchTextChange / viewModel.updateCallBackFlow) */
    fun updateImportBookFilter(key: String) = unsupported("筛选导入书籍")

    /** 更新排序方式 (对照 upSort / viewModel.sort + AppConfig.localBookImportSort) */
    fun updateImportBookSort(sort: Int) = unsupported("切换导入排序")

    /**
     * 打开已上架书籍阅读页 (对照 startRead / startReadBook)。
     *
     * [scope] 是发起本请求的页面作用域; [stages] 是**该页模型**持有的用户选择阶段
     * (压缩包内选章/缺书确认/未知文件确认), 平台只按阶段挂起等真回执, 不自己弹宿主框。
     */
    fun openImportedBookReader(
        item: ImportFileItem,
        scope: CoroutineScope,
        stages: ImportStageHost,
    ) = unsupported("打开导入书籍")

    /** 进入子目录 (对照 onItemClick isDir 分支 / nextDoc) */
    fun navigateImportDir(item: ImportFileItem) = unsupported("进入导入目录")

    /** 返回上级目录 (对照 onItemClick isUpDir 分支 / goBackDir) */
    fun goBackImportDir() = unsupported("返回上级导入目录")

    // 关于页平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照原版 archive 分支 AboutFragment.onPreferenceTreeClick 各分支
    // ("检查更新" 不在此列: 四端已统一走 shared AppUpdateManager, 无平台分支)

    /** 显示崩溃日志 (对照 onShowCrashLogs / showDialogFragment<CrashLogsDialog>) */
    fun showCrashLogs() = unsupported("查看崩溃日志")

    /** 保存日志到书籍保存位置 (对照 onSaveLog / saveLog) */
    fun saveLog() = unsupported("保存日志")

    /** 创建堆转储 (对照 onCreateHeapDump / createHeapDump) */
    fun createHeapDump() = unsupported("创建堆转储")

    /**
     * 是否具备堆转储能力 (关于页"创建堆转储"入口的显隐 gate)。
     *
     * 只有存在 JVM 堆的平台才有这个概念 (Android 的 `Debug.dumpHprofData` / 桌面 JVM 的
     * `HotSpotDiagnosticMXBean`); iOS/鸿蒙无 JVM, 保留入口只会弹一句"暂不支持"。
     * 默认 true (与既有四端行为一致, 除 iOS/鸿蒙显式置 false)。
     */
    val createHeapDumpSupported: Boolean get() = true

    // 书籍详情页平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照 app 端 BookInfoActivity 同名方法
    /** 上传书籍到远程 (对照 onUploadBook) */
    fun uploadBook(book: Book, success: (() -> Unit)? = null) = unsupported("上传书籍")

    /**
     * 下载到本地 (对照 onDownloadToLocal)。
     *
     * [scope] 是发起本请求的页面作用域: 下载归本请求, 页面真退即随撤; 交付 (toast/回调)
     * 由实现落在**当前**可呈现的 UI 上, 不捕获发起时的窗口。
     */
    fun downloadBookToLocal(
        book: Book,
        scope: CoroutineScope,
        success: (() -> Unit)? = null,
    ) = unsupported("下载书籍到本地")

    /** 源变量弹窗 (对照 onSetSourceVariable) */
    fun showSourceVariableDialog(book: Book) = unsupported("编辑书源变量")

    /** 书籍变量弹窗 (对照 onSetBookVariable) */
    fun showBookVariableDialog(book: Book) = unsupported("编辑书籍变量")

    /**
     * 书架操作: 上架/下架 (对照 onShelfClick, onComplete: null=删除, true=已上架, false=取消)
     *
     * [onComplete] 在主线程回调 (调用方在其中做导航返回/状态派发); 实现内部在 IO 上落库/删文件。
     *
     * @param chapters 上架时随书落库的目录 (对照原 addToBookshelf 里的
     *   `chapterListData.value?.let { bookChapterDao.insert(...) }`); null = 调用方无内存目录
     */
    fun toggleBookshelf(
        book: Book,
        inBookshelf: Boolean,
        scope: CoroutineScope,
        onComplete: (Boolean?) -> Unit,
        onWaitDialog: (Boolean, WaitDialogHandle) -> Unit = { _, _ -> },
        stages: ImportStageHost,
        chapters: List<BookChapter>? = null,
    ) {
        unsupported("书架操作")
    }

    /**
     * 下架确认框是否由能力面自己弹 (历史钩子)。
     *
     * 当前四端统一 false: 详情/阅读/音频/书架管理都由共享 [io.legado.app.ui.book.manage.startShelfDelete]
     * 弹确认, 勾选值再交 [deleteBookshelfBook]; 能力面不再自己弹系统 alert (避免双弹窗)。
     * true = 调用方直接把下架交给 [deleteBookshelfBook], 确认框与"删除源文件"勾选值由能力面处理。
     */
    fun confirmsDeleteBookInCapability(): Boolean = false

    /**
     * 下架唯一执行入口 (对照原版 `BaseReadViewModel.delBook`): 删章节 + 删记录 + 按 [deleteOriginal]
     * 删本地书源文件; 不勾选时只下架、不碰文件 (onComplete: null=下架成功, false=失败)。
     *
     * 媒体/漫画目录书与远端引用没有可删的本地源文件意图: 实现必须按共享门禁过滤, 即使收到
     * deleteOriginal=true 也只移记录并清应用缓存/封面。
     *
     * [onComplete] 在主线程回调 (调用方在其中做导航返回/状态派发); 实现内部在 IO 上删库/删文件。
     */
    fun deleteBookshelfBook(
        book: Book,
        deleteOriginal: Boolean,
        onComplete: (Boolean?) -> Unit,
    ) {
        // 四端实际都走 SharedPlatformCapabilities 的下架链; 无页面 scope 可造,
        // 不为消编译错制造独立 Job —— 直落真实已有入口的缺口由实现方覆盖
        unsupported("下架书目")
    }

    /**
     * 从 WebDav 拉本地书的远端更新 (对照 BookInfoViewModel.refreshWebDavBook)。
     * suspend 而非回调, 调用方需在拉完后才读 book.bookUrl; 无 WebDav 书能力的平台默认空实现。
     */
    suspend fun refreshWebDavBook(book: Book) {}

    /**
     * webFile 下载导入后阅读 (对照 onReadClick isWebFile 分支)。
     *
     * [stages] 是发起页面的阶段持有者: 候选/压缩包条目/不支持格式确认都由共享层挂起等真回执
     * (不再由各端把框挂在宿主上), 平台实现只保留下载/取条目/导入/交系统打开四个叶子。
     */
    fun handleWebFileRead(
        book: Book,
        scope: CoroutineScope,
        onWaitDialog: (Boolean, WaitDialogHandle) -> Unit = { _, _ -> },
        stages: ImportStageHost,
        onSuccess: ((Book) -> Unit)? = null,
    ) = unsupported("下载并阅读 Web 文件")

    /**
     * 用系统程序打开已下载的本地文件 (对照 app 端 `activity.openFileUri(path, 任意 MIME)`)。
     *
     * 由**当前注册实现**在调用时承接: 配置重建后是新宿主的实例, 重建间隙由实现自己
     * 挂起等同窗可呈现的宿主 (真退出随请求撤销), 不在调用方捕获旧 Activity。
     */
    suspend fun openLocalFileWithSystem(path: String) = unsupported("用系统程序打开本地文件")

    /** 简介动作 JS 派发 (对照 onDispatchIntroAction / source.evalJS) */
    fun evalIntroAction(book: Book, js: String) = unsupported("执行简介动作")

    /**
     * 本地书文件字节数 (对照 upWordCount 内 FileDoc.fromFile(book.bookUrl).size)。
     * 返回 0 表示不可得, 调用方按原版逻辑跳过大小展示。
     */
    suspend fun localBookFileSize(bookUrl: String): Long = 0L

    // 书籍详情页三态相关平台能力 (各端按需 override, 默认值避免破坏未实现端)
    // 对照 BookInfoActivity.Content 内 isLandscape 计算
    /** 当前是否横屏 (对照 LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE) */
    fun isLandscape(): Boolean = false

    // 设置项按平台过滤: 无系统栏/无屏幕方向的端 (桌面) 隐藏对应开关, 拨了也没效果
    /** 是否有系统状态栏/导航栏 (决定 MoreConfig 的隐藏状态栏/导航栏开关显隐) */
    fun hasSystemBars(): Boolean = true

    /** 是否支持锁定屏幕方向 (决定 MoreConfig 的屏幕方向选项显隐) */
    fun hasScreenOrientation(): Boolean = true

    /** 是否支持反向竖屏 */
    fun hasReversePortrait(): Boolean = true

    /**
     * 服务是否真持唤醒锁 (决定其它设置页"音频服务唤醒锁"/"web 服务唤醒锁"两项显隐)。
     * 仅 Android 前台 AudioPlayService / WebService 消费这两个 pref, 其余端拨了没效果。
     */
    val wakeLockSupported: Boolean get() = false

    /**
     * 是否有「纯音频能量驱动与 DSP offload 互斥」这条关系 (决定其它设置页辉光开关）。
     * 仅 Android 的音频播放有 DSP offload; 其余端不存在这个取舍。
     */
    val audioEnergyGlowSupported: Boolean get() = false

    /**
     * 桌面歌词浮窗是否在本端有落点。
     *
     * Android 挂音频服务的悬浮窗 (需 SYSTEM_ALERT_WINDOW), 桌面建独立窗口;
     * Harmony 仅在系统歌词组件可用 (API 23+) 时进入, iOS 仅在系统画中画可用时进入;
     * 两端都不做无权/低版本降级, 不支持时入口隐藏。
     */
    val audioLyricOverlaySupported: Boolean get() = false

    /** 桌面歌词浮窗权限是否已就绪 (Android 读 canDrawOverlays; 其余端无需申请)。 */
    fun hasAudioLyricOverlayPermission(): Boolean = false

    /** 浮窗宽度是否可调 (画中画/系统歌词组件的窗口尺寸由系统决定时为 false)。 */
    val audioLyricOverlayWidthSupported: Boolean get() = true

    /** 异步能力查询结果流 (鸿蒙 isDesktopLyricSupported); null = 该端能力是静态的。 */
    val audioLyricOverlaySupportFlow: StateFlow<Boolean>? get() = null

    /** 浮窗字号/颜色/背景控件与次行开关是否可用 (鸿蒙系统歌词组件自绘整段 LRC 时为 false)。 */
    val audioLyricOverlayVisualStyleSupported: Boolean get() = true

    /** 是否需要在音频页溢出菜单里额外提供"歌词外观"入口 (浮窗自身没有设置按钮的端)。 */
    val audioLyricOverlayStyleInAppMenu: Boolean get() = false

    /**
     * 从当前可见页面申请桌面歌词浮窗权限。
     *
     * Android 走音频页既有的权限通道拉起系统悬浮窗权限页;
     * 桌面无需申请, 直接回报已授权。返回值是撤销函数: 页面离开/会话结束时调用,
     * 撤销未完成的申请, 迟到回执不再启用浮窗。
     */
    fun requestAudioLyricOverlayPermission(onResult: (Boolean) -> Unit): () -> Unit = {
        onResult(false)
    }

    /**
     * 绘制期模糊 (框架模糊修饰符) 在当前系统上是否真的生效。
     *
     * 不生效的端由加载层先算好模糊位图 (见 BookImageLoader.blurForBackground),
     * 背景层不再叠绘制期模糊。
     */
    val drawBlurSupported: Boolean get() = true

    /**
     * 是否真正消费 [io.legado.app.constant.PreferKey.cronet] (其他设置里的 Cronet 开关 gate)。
     *
     * 只有 Android 端注册了 CronetProvider (App.onCreate registerAndroidCronetProvider),
     * 其余端的 shared createOkHttpClient 里 `CronetProviders.get()` 返回 null,
     * 开关拨了完全无效 —— 所以不支持的端直接隐藏条目。
     */
    val cronetSupported: Boolean get() = false

    /** 是否支持系统主屏手势自动进入视频 PiP (Android 12+ 且设备支持 PiP)。 */
    val autoPipSupported: Boolean get() = false

    /**
     * 是否能切应用内语言 (其他设置里的"语言"条目 gate)。
     *
     * 安卓端靠 AppContextWrapper.wrap 包 Context; 桌面端靠
     * [applyAppLanguage] + 重启进程; iOS/鸿蒙未接入。
     */
    val languageSwitchSupported: Boolean get() = false

    /**
     * 应用语言变更后的平台收尾 (已写入 [io.legado.app.constant.PreferKey.language] 之后调)。
     *
     * 对照原版 OtherConfigFragment 的 `PreferKey.language -> appCtx.restart()`:
     * 安卓/桌面都是重启应用生效 (CMP 资源按 Locale.current 选 values-xx 目录,
     * 进程内改默认 locale 不会重取已组合的字符串)。
     */
    fun applyAppLanguage() = unsupported("切换语言")

    /**
     * 是否有系统媒体按键通道 (其他设置里"退出后响应媒体按键"/"媒体按键唤醒朗读"两项 gate)。
     *
     * 两个 pref 只有 Android 的 MediaButtonReceiver 读, 其余端无消费方。
     */
    val mediaButtonSupported: Boolean get() = false

    /**
     * 是否能抢系统音频焦点 (其他设置里"忽略音频焦点"条目 gate)。
     *
     * Android 走 AudioFocusController 申请/归还焦点, iOS 走 AVAudioSession 类别;
     * 鸿蒙的申请/归还由 AVPlayer 按 StreamUsage 自动完成 (setAudioFocus 是空实现),
     * 仅事件回调经 AVPlayer.on('audioInterrupt') 接入同一状态机;
     * 桌面 (DesktopSmtc.setAudioFocus = Unit) 同样无申请/归还能力, 拨了等于没拨。
     */
    val audioFocusSupported: Boolean get() = false

    /**
     * 是否支持选择更新渠道 (其他设置里"更新渠道"条目 gate)。
     *
     * 仅 Android/桌面端消费 [PreferKey.updateToVariant] (正式版/beta); iOS/鸿蒙固定检查
     * multiplatform-test 测试发布, 该选项无意义。
     */
    val updateChannelSupported: Boolean get() = false

    /**
     * 是否有"预测式返回跟手"能力 (决定其他设置里该开关的显隐)。
     *
     * 只有 Android 接了这条通道 (系统 API 34+ 给跟手进度, 按键/旧式返回走同一出口);
     * 其余端没有该通道, 开关拨了无效。
     */
    val predictiveBackSupported: Boolean get() = false

    /**
     * 是否有系统级文本操作菜单入口 (其他设置里"文字操作显示搜索"条目 gate)。
     *
     * 对应 Android 的 PROCESS_TEXT activity-alias, 其余端无此概念。
     */
    val processTextSupported: Boolean get() = false

    /**
     * 读"文字操作显示搜索"的真实开启态 (对照原版 OtherConfigFragment.isProcessTextEnabled:
     * 读组件启用态而非 pref, 因为用户可能在系统设置里改过)。
     */
    fun isProcessTextEnabled(): Boolean = false

    /**
     * 写"文字操作显示搜索"开启态 (对照原版 setProcessTextEnable:
     * setComponentEnabledSetting 切 ProcessTextActivity alias 的启用态)。
     */
    fun setProcessTextEnabled(enabled: Boolean) = unsupported("文字操作菜单")

    /**
     * 是否有堆转储能力 (其他设置里"记录堆转储"开关 gate)。
     *
     * PreferKey.recordHeapDump 只有 Android 的 CrashHandler (OOM 时 doHeapDump) 读。
     * 关于页的"创建堆转储"是另一个手动入口 ([createHeapDump]), 桌面端有实现,
     * 与本开关 (崩溃时自动转储) 不是同一件事。
     */
    val heapDumpRecordSupported: Boolean get() = false

    /**
     * 关闭主窗口是否能缩小到系统托盘 (其他设置里"关闭窗口时缩小到托盘"开关 gate)。
     *
     * 仅桌面端有系统托盘概念; 其余端无窗口关闭语义, 该开关无法生效。
     */
    val closeToTraySupported: Boolean get() = false

    /**
     * 是否平板设备（决定"平板/横屏双页" auto 分支是否启用双页，对照 app 端
     * `Context.isPad`；桌面默认 false，宽屏下由宽>高分支兜底）。
     */
    fun isTablet(): Boolean = false

    /**
     * 是否电视/机顶盒形态 (对照 app 端 `Context.isTv`: uiMode 为 TELEVISION)。
     *
     * 决定阅读页首启引导开哪种配置界面 (对照 app 端 BaseReadBookActivity 的
     * `if (isTv) showCustomPageKeyConfig() else showClickRegionalConfig()`):
     * 遥控器无"点击区域"概念, 电视机型引导配置翻页按键。
     * 其余端无此形态, 默认 false。
     */
    fun isTelevision(): Boolean = false

    /** 获取 app 版本名 (对照 app 端 AppConst.appInfo.versionName), 供 AboutRoute 初始化 state */
    fun getAppVersionName(): String? = null

    // 书架管理平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照 app 端 BookshelfManageActivity 同名方法/状态
    /** 导出全部选中书籍为书源 JSON (对照 exportAllUseBookSource) */
    fun exportAllUseBookSource() = unsupported("导出所用书源")

    /** 导出全部选中书籍为文件 (对照 exportAll) */
    fun exportAllBooks(books: List<Book>) = unsupported("导出书籍")

    /** 导出书架 JSON (对照 exportBookshelf) */
    fun exportBookshelf(books: List<Book>) = unsupported("导出书架")

    /** 切换"导出替换"开关 (对照 toggleEnableReplace) */
    fun toggleExportUseReplace() = unsupported("切换导出替换")

    /** 切换"自定义导出"开关 (对照 toggleCustomExport) */
    fun toggleCustomExport() = unsupported("切换自定义导出")

    /** 切换"导出到 WebDav"开关 (对照 toggleExportWebDav) */
    fun toggleExportWebDav() = unsupported("切换 WebDav 导出")

    /**
     * 弹出自定义导出章节配置对话框 (对照 app 端 configExportSection / dialog_select_section_export.xml):
     * 导出全部 / 自定义导出 (章节范围 + epub 分卷大小 + epub 文件名 JS 规则)。
     *
     * @param path 已选定的导出目录 (书籍保存位置)
     * @param books 待导出书籍 (自定义导出时逐本按 epubScope/epubSize 启动导出)
     */
    /** 弹出自定义导出章节配置对话框 (对照 configExportSection / dialog_select_section_export.xml) */
    fun showExportSectionConfig(books: List<Book>) = unsupported("自定义导出章节")

    /**
     * 按章节范围分卷导出 (对照原版 configExportSection 的自定义分支: 逐本按 epubScope/epubSize 导出)。
     *
     * @param epubSize 每卷章节数
     * @param epubScope 章节范围文本 (如 `1-5,8`, 与导出入口同一表示; 由各端自行解析)
     */
    fun exportCustomBooks(books: List<Book>, epubSize: Int, epubScope: String) =
        unsupported("自定义章节导出")

    /** 弹出导出配置对话框 (对照 showExportConfig) */
    fun showExportConfig() = unsupported("导出配置")

    /** "导出替换"开关当前值 (对照 AppConfig.exportUseReplace) */
    fun exportUseReplace(): Boolean = false

    /**
     * "自定义导出"开关当前值 (对照 AppConfig.enableCustomExport), 供菜单勾选态与翻转;
     * 导出时先弹章节配置对话框的判定见 [io.legado.app.utils.enableCustomExport] (另含导出类型为 epub)。
     */
    fun enableCustomExport(): Boolean = false

    /** "导出到 WebDav"开关当前值 (对照 AppConfig.exportToWebDav) */
    fun exportToWebDav(): Boolean = false

    /** 读取"删除源文件"偏好 (对照 LocalConfig.deleteBookOriginal) */
    fun getDeleteBookOriginal(): Boolean = false

    /** 持久化"删除源文件"偏好 (对照 LocalConfig.deleteBookOriginal = value) */
    fun setDeleteBookOriginal(value: Boolean) = unsupported("保存删除源文件设置")

    // 导入本地书籍平台状态 (各端按需 override, 默认空状态避免破坏未实现端)
    // 对照 app 端 ImportBookActivity 同名状态字段
    /** 导入文件列表 (对照 items) */
    fun importBookItems(): StateFlow<List<ImportFileItem>> =
        PlatformCapabilitiesDefaults.emptyItemsFlow

    /** 当前路径 (对照 path) */
    fun importBookPath(): StateFlow<String?> = PlatformCapabilitiesDefaults.nullStringFlow

    /** 加载中 (对照 loading) */
    fun importBookLoading(): StateFlow<Boolean> = PlatformCapabilitiesDefaults.falseFlow

    /** 空消息可见 (对照 emptyMsgVisible) */
    fun importBookEmptyMsgVisible(): StateFlow<Boolean> = PlatformCapabilitiesDefaults.falseFlow

    /**
     * 当前目录是否还有上级目录 (返回键据此逐级返回, 对照原版
     * `setupBackPress { goBackDir() }`: 已在根目录才退出页面)。
     */
    fun importBookHasParentDir(): StateFlow<Boolean> = PlatformCapabilitiesDefaults.falseFlow

    /**
     * 初始化导入数据 (对照 onActivityCreated 内 initData)。
     *
     * @return true = 尚未有可用目录, 页面需拉起选目录选择器 (对照原版 initRootDoc 的
     *   `selectFolder.launch()` 条件); 返回时初始化已结束 (含其中的选目录流程), 调用方
     *   据此决定是否再拉一次, 不会出现两个选择器并存。
     */
    suspend fun initImportBookData(): Boolean = false

    /** 离开导入页时的收尾 (对照原版 Activity 销毁即取消进行中的目录扫描); 默认无动作。 */
    fun onImportBookPageCleared() = Unit

    /** 处理文件关联直接传入的文件路径或 URI；未实现的平台必须明确报告不支持。 */
    fun openImportFile(filePath: String) {
        error("Importing associated files is not supported on this platform: $filePath")
    }

    // 阅读样式平台能力 (各端按需 override, 未实现端返回空列表)
    // 对照 app 端 FontSelectDialog.loadFontFiles: 字体目录 + 本地字体合并去重排序
    /** 扫描字体文件列表 (对照 app 端 FontSelectDialog, 未实现端空列表) */
    suspend fun scanFontItems(): List<FontItem> = emptyList()

    /**
     * 把用户选定的字体文件复制进内置字体目录, 返回成功导入的文件名。
     *
     * 复制而不引用原位置: 字体可能来自应用容器外的目录、系统面板复制进沙盒的临时件或云盘上的
     * 占位件, 复制进内置目录后扫描与加载都只认沙盒内文件, 不受目录授权与下载状态影响。
     * 同名文件按覆盖语义替换。调用方已按扩展名筛过并提示过不支持的文件。
     */
    fun importPickedFontFiles(files: List<PickedFile>): List<String> = emptyList()

    // 书源管理平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照 app 端 BookSourceActivity 同名方法
    /** 新建书源 (对照 addBookSource / startActivity<BookSourceEditActivity>()) */
    fun addBookSource() = unsupported("新建书源")

    /** 取消书源校验 (对照 cancelCheckSource / CheckSource.stop + Debug.finishChecking) */
    fun cancelCheckSource() = unsupported("取消书源校验")

    /**
     * 校验中重进书源管理页时恢复界面态 (对照 resumeCheckSource: keepScreenOn + CheckSource.resume)。
     * 调用前提由路由用 [io.legado.app.model.Debug.isChecking] 判定。
     * 桌面/iOS/鸿蒙的校验跑在进程级协程域, 无通知/跨进程边界可恢复, 默认空实现。
     */
    fun resumeCheckSource() {}

    /** 批量加入分组 (对照 selectionAddToGroups, 含 alert 输入分组名) */
    fun selectionAddToGroups(selection: List<BookSourcePart>) = unsupported("书源加入分组")

    /** 批量移出分组 (对照 selectionRemoveFromGroups, 含 alert 输入分组名) */
    fun selectionRemoveFromGroups(selection: List<BookSourcePart>) = unsupported("书源移出分组")

    /** 导出选中书源到文件 (对照 exportSelection / saveToFile + exportDir.launch) */
    fun exportBookSourceSelection(
        selection: List<BookSourcePart>,
        allCount: Int,
        sortAscending: Boolean,
        sort: BookSourceSort
    ) = unsupported("导出书源")

    /** 分享选中书源 (对照 shareSelection / saveToFile + share) */
    fun shareBookSourceSelection(
        selection: List<BookSourcePart>,
        allCount: Int,
        sortAscending: Boolean,
        sort: BookSourceSort
    ) = unsupported("分享书源")

    /** 校验选中书源 (对照 checkSource, 含 alert 输入关键词 + CheckSource.start) */
    fun checkBookSource(selection: List<BookSourcePart>) = unsupported("校验书源")

    /**
     * 弹"校验书源"对话框 (关键词输入 + 校验设置中性钮), 确认后调 [startCheckBookSource]。
     *
     * 各端共用同一个共享对话框 (overlay), 保证与 Android 逐字一致; 平台侧只需实现
     * [startCheckBookSource] 这一个动作。Android 有自己的 alert 实现, 不调本方法。
     */
    fun showCheckBookSourceDialog(selection: List<BookSourcePart>) {
        if (selection.isEmpty()) return
        AppNavigatorProviders.get().showOverlay(
            AppOverlay.Dialog(
                key = "check_book_source",
                payload = selection.joinToString(",") { it.bookSourceUrl },
            )
        )
    }

    /**
     * 按书源 URL 启动校验 (各端平台实现: 桌面 [DesktopCheckSource] / iOS / 鸿蒙各自的 CheckSource 调度)。
     *
     * 关键词由对话框写回 [CheckSourceShared.keyword], 本方法只管启动。
     */
    fun startCheckBookSource(urls: List<String>) = unsupported("校验书源")

    // 书源编辑平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照 app 端 BookSourceEditActivity 同名方法
    /** 书源变量编辑 (对照 setSourceVariable, 先保存后弹 showSourceVariableDialog) */
    fun showBookSourceVariableDialog(source: BookSource) = unsupported("编辑书源变量")

    /** 危险 API 开关点击 (对照 onDangerousApiClick, 含 SharedJsScope.remove + alert 确认) */
    fun onEnableDangerousApiClick(
        isChecked: Boolean,
        bookSource: BookSource?,
        onRevert: () -> Unit
    ) {
        onRevert()
        unsupported("危险 API 设置")
    }

    // 主页管理平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 主题设置弹窗平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照 app 端 ThemeConfigHost 同名方法; onSearchLayout 已在 shared 用 Compose 重建, 不在此注入
    /** 显示书架布局配置对话框 (对照 ThemeConfigHost.configBookshelf) */
    fun showBookshelfLayoutDialog() = unsupported("书架布局配置")

    /** 显示底栏配置对话框 (对照 ThemeConfigHost.configBottomNav) */
    fun showBottomNavConfigDialog() = unsupported("底栏配置")

    /** 显示主题列表对话框 (对照 ThemeListDialog) */
    fun showThemeListDialog() = unsupported("主题列表")

    /**
     * 显示主题自定义编辑对话框 (对照 ThemeCustomizeDialog)。
     *
     * - configIndex != null: 编辑指定索引的自定义主题
     * - configIndex == null: 新建主题, isNight 指定日间/夜间
     */
    fun showThemeCustomizeDialog(configIndex: Int?, isNight: Boolean = false) =
        unsupported("自定义主题")

    /** 显示自定义日间主题对话框 (对照 ThemeCustomizeDialog.editPrefs(false)) */
    fun showCustomizeDayThemeDialog() = unsupported("自定义日间主题")

    /** 显示自定义夜间主题对话框 (对照 ThemeCustomizeDialog.editPrefs(true)) */
    fun showCustomizeNightThemeDialog() = unsupported("自定义夜间主题")

    // 莫奈取色平台能力: 依赖 Android 12+ 壁纸取色 API + material-color-utilities (仅 app 端在
    // classpath), 其他端无实现, 与弹窗类能力一样默认 unsupported + 入口按 [monetColorExtractSupported] 隐藏
    /** 平台是否支持莫奈取色 (决定主题设置页“莫奈取色”项显隐; Android 12+ 才为 true) */
    val monetColorExtractSupported: Boolean get() = false

    /**
     * 打开莫奈取色: 读当前系统壁纸主色作种子, 派生日/夜两组色板写入派生色层并走既有刷新管线
     * 生效, 同时注册壁纸变化监听。读色在后台线程, 壁纸取不到时 toast 提示且不改任何状态。
     */
    fun applyMonetColorFromWallpaper() = unsupported("莫奈取色")

    /** 关闭莫奈取色: 注销壁纸监听并清派生色层, 主题立即回落到用户主题色 */
    fun disableMonetColorFollow() = unsupported("莫奈取色")

    // 换桌面图标平台能力 (对照 app 端 LauncherIconHelp.changeIcon: 多 LAUNCHER 组件运行时切换)。
    // Android 端 setComponentEnabledSetting 实现; iOS 端 setAlternateIconName 实现;
    // 桌面/鸿蒙无对应平台机制, 默认 unsupported + 设置项按 [launcherIconChangeSupported] 隐藏。
    /** 切换到指定桌面图标 (icon 为图标值: ic_launcher/launcher1/launcher4/launcher5) */
    fun changeLauncherIcon(icon: String) = unsupported("更换桌面图标")

    /** 平台是否支持更换桌面图标 (决定主题设置页"换图标"项显隐, 对照 [hasSystemBars] 平台过滤) */
    val launcherIconChangeSupported: Boolean get() = false

    // 其它设置平台能力 (各端按需 override, 未实现端统一给出明确提示)
    // 对照 app 端 OtherConfigHost 同名方法
    /** 写本地密码 (对照 app 端 LocalConfig.password = value, 写 "local" SharedPreferences) */
    fun setLocalPassword(password: String?) = unsupported("设置本地密码")

    /**
     * SAF 选书籍目录 (对照 app 端 localBookTreeSelect.launch DIR_SYS), 选中后回调 onSelected(uri)。
     *
     * 回调不保证在界面线程: 安卓在界面线程回调, 桌面/iOS/鸿蒙在后台线程回调;
     * 调用方若要在回调里做界面动作需自行切主线程。
     */
    fun pickBookTreeUri(parent: Job? = null, onSelected: (String?, Throwable?) -> Unit) =
        unsupported("选择书籍目录")

    /**
     * 在指定目录里按文件名找回本地书, 返回新的 bookUrl (找不到返回 null)。
     *
     * 对照 app 端 `BaseReadBookActivity` 的 `FileDoc.fromUri(uri, true).find(book.originName)`:
     * 本地书权限失效/文件被移动后, 用户重新选定书籍目录, 靠本方法把文件重新定位到。
     * Android 端是 SAF 树 URI (需逐层列举), 其余端是普通路径 (直接拼接后判存在)。
     *
     * @param dirUri [pickBookTreeUri] 回传的目录标识
     * @param fileName 目标文件名 (调用方传 `book.originName`)
     */
    fun findBookFileInDir(dirUri: String, fileName: String): String? = null

    /** 显示直链上传规则 Dialog (对照 app 端 showDialogFragment<DirectLinkUploadConfig>) */
    fun showDirectLinkUploadConfigDialog() = unsupported("直链上传配置")

    /** 清理 WebView 数据 (对照 app 端 viewModel.clearWebViewData: 删 webview 目录 + toast + 重启) */
    fun clearWebViewData() = unsupported("清理 WebView 数据")

    // ===== 全局转场动画平台 spec (方案 A: 动画单一注入点参数化) =====
    // 动画仍由 shared LegadoApp 唯一注入点驱动; 各端按系统转场语义 override
    // (Android 时长运行时动态读系统动画缩放), 未 override 端 (ohos) 用 shared 默认值 (iOS 式 300ms)。
    /** 路由转场动画参数 (push/pop 几何 + 时长 + 插值器), 平台可运行时动态提供 */
    val routeTransitionSpec: RouteTransitionSpec get() = DefaultRouteTransitionSpec

    /** 对话框/底部弹层动画参数 (进入/退出时长 + 插值器) */
    val dialogTransitionSpec: DialogTransitionSpec get() = DefaultDialogTransitionSpec
}

object PlatformCapabilityProviders {
    private var provider: PlatformCapabilities? = null

    /**
     * 当前注册实例的变化流: 宿主重建时新实例注册会发出新值。
     * 供"必须落在可呈现窗口上"的能力 (如交系统打开文件) 等在重建间隙接纳请求, 而不是误判退出。
     */
    private val _current = MutableStateFlow<PlatformCapabilities?>(null)
    val current: StateFlow<PlatformCapabilities?> = _current.asStateFlow()

    fun register(value: PlatformCapabilities) {
        provider = value
        _current.value = value
    }

    fun get(): PlatformCapabilities = provider
        ?: error("PlatformCapabilities must be registered by the system entry")

    fun getOrNull(): PlatformCapabilities? = provider
}

/**
 * 拉起既有的"书籍保存位置"选择器 ([PlatformCapabilities.pickBookTreeUri]) 并等用户选定
 * (与"其它设置 → 书籍保存位置"同一个选择器)。选择器是平台 UI, 在主线程拉起;
 * 平台未实现该能力时按用户取消处理。
 *
 * @return 选定的目录标识; null = 用户取消
 */
private suspend fun awaitBookTreeUriSelection(parent: Job?): String? {
    val result = CompletableDeferred<String?>()
    withContext(mainDispatcher) {
        // 启动失败是系统错误不是用户取消: 原异常交回原等待 (不再折成 null/false)
        PlatformCapabilityProviders.get().pickBookTreeUri(parent) { uri, err ->
            if (err != null) result.completeExceptionally(err) else result.complete(uri)
        }
    }
    return result.await()
}

/**
 * 确保"书籍保存位置"可用: 已设置时直接返回; 未设置时拉起既有选择器并记住选定目录
 * ([PreferKey.defaultBookTreeUri])。
 *
 * @return true = 保存位置已可用 (原本已设置, 或本次已选定); false = 用户取消
 */
suspend fun ensureBookSaveDirSelected(parent: Job? = null): Boolean =
    effectiveBookSaveDir() != null || reselectBookSaveDir(parent)

/**
 * 重新拉起"书籍保存位置"选择器并覆盖已记住的目录 —— 已设置但不可用/不可写 (目录被删、授权失效)
 * 时用, 与各端"去设置目录"出口同一入口 ([PlatformCapabilities.pickBookTreeUri]) 与偏好键。
 *
 * @return true = 本次已选定新目录 (已覆盖旧值); false = 用户取消 (既有目录不动)
 */
suspend fun reselectBookSaveDir(parent: Job? = null): Boolean {
    val uri = awaitBookTreeUriSelection(parent)?.takeIf { it.isNotBlank() } ?: return false
    PreferenceProviders.get().putString(PreferKey.defaultBookTreeUri, uri)
    return true
}

// 平台能力默认 StateFlow 实例 (稳定引用, 避免每次调用返回新实例)
internal object PlatformCapabilitiesDefaults {
    val emptyItemsFlow: StateFlow<List<ImportFileItem>> = MutableStateFlow(emptyList())
    val nullStringFlow: StateFlow<String?> = MutableStateFlow(null)
    val falseFlow: StateFlow<Boolean> = MutableStateFlow(false)
}

/**
 * Web 服务访问地址 (进程级单例, 四端唯一一份)。
 *
 * WEB_SERVICE 事件的载荷就是地址, 但仍回读 [WebServerManager.hostAddress] 以免依赖载荷类型;
 * 空串即未运行, 服务启动中显示正在启动服务, 运行但无可用网络时是平台传入的本地化文案。
 */
internal object WebServiceAddressState {

    private val scope = CoroutineScope(SupervisorJob() + IoDispatcher)

    private fun currentAddress(): String {
        val address = WebServerManager.hostAddress
        if (address.isNotEmpty()) return address
        if (WebServerManager.isRun) {
            return syncGetString("service_starting")
        }
        return ""
    }

    val flow: StateFlow<String> by lazy {
        MutableStateFlow(currentAddress()).also { state ->
            scope.launch {
                FlowBus.with(EventBus.WEB_SERVICE).collect {
                    state.value = currentAddress()
                }
            }
        }
    }
}
