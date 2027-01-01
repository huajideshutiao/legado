package io.legado.app.help

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.exception.DuplicateBookException
import io.legado.app.exception.InvalidBooksDirException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared.DEFAULT_WEB_DAV_URL
import io.legado.app.help.AppWebDavShared.downloadAllBookProgress
import io.legado.app.help.AppWebDavShared.exportWebDav
import io.legado.app.help.AppWebDavShared.rootWebDavUrl
import io.legado.app.help.AppWebDavShared.upConfig
import io.legado.app.help.AppWebDavShared.uploadBookProgress
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.isNotShelf
import io.legado.app.model.session.BookSessionStore
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.book.requireBookSaveDir
import io.legado.app.model.fileBook.FileBookProviders
import io.legado.app.model.fileBook.androidSaveRef
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import io.legado.app.model.remote.RemoteBook
import io.legado.app.model.remote.uploadLocalBook
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.help.sync.CloudSync
import io.legado.app.help.sync.SyncCategory
import io.legado.app.help.sync.SyncDirection
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavAuthProvider
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.lib.webdav.isRequestUrlInScope
import io.legado.app.lib.webdav.serverAuthProvider
import io.legado.app.model.analyzeRule.AnalyzeUrlCore
import io.legado.app.model.fileBook.FileBookRemoteImportShared
import io.legado.app.utils.GSON
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import io.legado.app.utils.ignoreError
import io.legado.app.utils.isNetworkAvailable
import io.legado.app.utils.normalizeFileName
import io.legado.app.utils.replaceReservedChar
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.toJson
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.ui.root.screenModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

/**
 * AppWebDav 业务流程的 KMP 共享版。
 *
 * # 背景
 * app 端 `io.legado.app.help.AppWebDav` 单例依赖 Android-specific 类
 * (splitties.init.appCtx / appString / RemoteBookWebDav / Uri / isNetworkAvailable /
 * toastOnUi), 不能直接下沉 shared/commonMain。本 KMP 版抽掉 Android 专属依赖,
 * 保留 WebDav 认证、导出、云端书籍探测与阅读进度同步, 桌面端 / iOS 端可直接复用。
 *
 * # 与 app 端 [io.legado.app.help.AppWebDav] 的差异
 * - **不依赖 appCtx / SharedPreferences**: 配置读走 [AppConfigProviders] /
 *   [PreferenceProviders] (与 AppConfigAccessor 同语义, webDavDir/webDavDeviceName 走
 *   PreferenceProviders 直接读 PreferKey)。
 * - **不依赖 appString / toastOnUi**: 错误信息改为通过 [AppLog.put] 输出, 由宿主
 *   AppLogHost 决定是否 toast/落盘。
 * - **不下沉 RemoteBookWebDav**: 依赖 `RemoteBookWebDav` 的 defaultBookWebDav 保留在
 *   app 端 [io.legado.app.help.AppWebDav]; 其 `exportWebDav(Uri)` 在此以路径版
 *   [exportWebDav] 下沉 (Uri → 本地路径)。
 * - **复用 [isNetworkAvailable]**: 与 app 端原版一致, 未配置 / 断网时静默 return
 *   (见 [uploadBookProgress] / [downloadAllBookProgress])。
 *
 * # 命名后缀 Shared
 * 与 app 端 [io.legado.app.help.AppWebDav] 同包同名会与 app 模块类冲突
 * (shared androidMain target 被 app 模块依赖), 故加 `Shared` 后缀避免歧义,
 * 同时表明这是 KMP 共享版本。
 *
 * # 模式参考
 * - app 端 [io.legado.app.help.AppWebDav] (业务对照原型)
 * - shared/commonMain `io.legado.app.model.webBook.WebBook` (KMP 业务编排层下沉先例)
 */
object AppWebDavShared {

    /** 默认 WebDav 服务地址 (坚果云), 与 app 端 [io.legado.app.help.AppWebDav] 一致。 */
    private const val DEFAULT_WEB_DAV_URL = "https://dav.jianguoyun.com/dav/"

    /** 书籍进度同步子目录名, 与 app 端一致。 */
    private const val PROGRESS_SUB_DIR = "bookProgress/"

    /** 导出书籍子目录名, 与 app 端一致 (桌面端暂不使用, 保留以备扩展)。 */
    private const val EXPORTS_SUB_DIR = "books/"

    /** 背景图片子目录名, 与 app 端一致 (桌面端暂不使用, 保留以备扩展)。 */
    private const val BG_SUB_DIR = "background/"

    /** 当前认证信息, null 表示未初始化 / 认证失败。 */
    @Volatile
    var authorization: Authorization? = null
        private set

    /**
     * 凭据重建专用作用域: 进程级, 不归任何一个页面的生命周期。
     *
     * 重建要发 PROPFIND 并建 4 个目录, 而配置页在退页动画跑完、
     * ScreenModelStore.retain 落定后就会取消它的作用域: 挂页面作用域会被抢断,
     * 而旧凭据已清空, 各读远端书的路径会静默失效。
     */
    private val reloadScope = screenModelScope("WebDav 凭据重建", Dispatchers.Default)

    /**
     * 认证串行化: [upConfig]、[reloadAuthorization] 与按需只读认证共用。
     * 串行后最后一次重建读到的必定是最新偏好, 不会被先启动、后完成的旧配置覆盖。
     */
    private val reloadMutex = Mutex()

    /** WebDav 配置批次的窄锁: 恢复写入与 [configSnapshot] 读取共用, 不涉及其它偏好。 */
    private val configBatchLock = SynchronizedObject()

    /** 云端书籍自动探测入架互斥: 同一时间只跑一轮。 */
    private val syncBooksMutex = Mutex()

    /** 配置是否就绪 (账号 + 密码均非空且 [upConfig] 成功)。 */
    val isOk: Boolean get() = authorization != null

    /**
     * 配置绑定客户端的动态认证: 每次真实发送按本次实际请求 URL 取当前凭据。
     *
     * 只放行落在当前根地址范围内的请求 (见 [isRequestUrlInScope]); 不在范围内返回 null,
     * 客户端据此不发请求。凭据与范围都来自同一次配置快照, 配置变更后新请求自动用新配置。
     */
    private val dynamicAuth = WebDavAuthProvider { requestUrl ->
        // 根地址/账号/密码取自同一次配置快照: 凭据与校验范围必须同源, 否则改配置期间会
        // 拿上一份配置的凭据去请求新配置的地址
        val snapshot = configSnapshot()
        when {
            snapshot.account.isEmpty() || snapshot.password.isEmpty() -> null
            !isRequestUrlInScope(snapshot.rootUrl, requestUrl) -> null
            else -> Authorization(snapshot.account, snapshot.password)
        }
    }

    /** 供其他模块构造配置绑定客户端时注入 (自定义服务器的固定认证不用它)。 */
    val authProvider: WebDavAuthProvider get() = dynamicAuth

    /**
     * 构造客户端: 显式传入的凭据 (自定义服务器) 固定使用; 未传则配置绑定 —— 每次真实发送按
     * 当前配置快照取凭据, 不用缓存的全局 [authorization] 直接发送。
     */
    private fun configBoundWebDav(
        url: String,
        auth: Authorization?,
        authProvider: WebDavAuthProvider? = null,
    ): WebDav = when {
        // 显式凭据 + provider: 默认配置实例, 实际发送按 provider 覆盖
        auth != null && authProvider != null -> WebDav(url, auth, authProvider)
        // 显式凭据 (自定义服务器): 固定认证
        auth != null -> WebDav(url, auth)
        // 未传凭据: 配置绑定客户端, 每次真实发送按当前配置快照取凭据
        else -> WebDav(
            url,
            authorization ?: throw NoStackTraceException(syncGetString("webdav_not_configured")),
            dynamicAuth
        )
    }

    /**
     * 默认配置绑定的客户端 (未配置账号密码时为 null)。
     *
     * 供"由路径解析不出 serverID"的调用方使用 (http 协议的书/EPUB/CBZ 等): 实际发送时按当前
     * 配置快照取凭据并校验范围, 不用构造时那份固定 Authorization 直接发送。
     */
    fun webDavForDefaultConfig(url: String): WebDav? =
        authorization?.let { WebDav(url, it, dynamicAuth) }

    /**
     * 按路径取客户端。
     *
     * 路径带 serverID 时必须按该服务器解析: 记录缺失、配置损坏、解析失败一律沿原异常失败,
     * 不降级到默认配置的凭据 (否则会把默认账号发到别人的服务器上)。只有确实没有 serverID
     * 的路径才回落默认配置 (未配置账号密码时为 null)。
     */
    fun webDavForPath(path: String): WebDav? =
        if (AnalyzeUrlCore(path).serverID != null) WebDav.fromPath(path)
        else webDavForDefaultConfig(path)

    /** 按路径取客户端；默认服务器首次访问前补一次只读配置认证 (不建目录), 随后复用 [webDavForDefaultConfig]。 */
    suspend fun webDavForPathAwait(path: String): WebDav? {
        val serverId = AnalyzeUrlCore(path).serverID
        if (serverId != null) {
            val config = AppDbProviders.get().serverDao.get(serverId)?.getWebDavConfig()
                ?: throw WebDavException("Unexpected WebDav Authorization")
            return WebDav(path, Authorization(config), serverAuthProvider(serverId))
        }
        if (authorization == null) {
            try {
                reloadMutex.withLock {
                    if (authorization != null) return@withLock
                    val snapshot = configSnapshot()
                    if (snapshot.account.isEmpty() || snapshot.password.isEmpty()) return@withLock
                    val mAuthorization = Authorization(snapshot.account, snapshot.password)
                    checkCredentials(snapshot.rootUrl, mAuthorization)
                    if (snapshot.isCurrent) authorization = mAuthorization
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return webDavForDefaultConfig(path)
    }

    /**
     * 一次配置快照 (账号 + 密码 + 根地址)。
     *
     * 校验要发网络请求, 期间用户可能又改了配置: 结果只对读到的那份配置有效,
     * 迟到的结果不得覆盖或清除更新配置的凭据。
     */
    private class ConfigSnapshot(val account: String, val password: String, val rootUrl: String) {
        /** 仍是最新配置: 用同一种一次读取重新取一份快照逐项比对。 */
        val isCurrent: Boolean
            get() {
                val now = configSnapshot()
                return now.account == account && now.password == password && now.rootUrl == rootUrl
            }
    }

    /**
     * 一次配置快照: 账号、密码、地址、子目录取自同一次偏好全量读取, 据此拼出根地址。
     *
     * 分次读取会拼出从未同时存在的组合 (上一份配置的凭据 + 这一份配置的地址), 那样的客户端
     * 会把一份配置的账号密码发到另一份配置的地址上。
     */
    private fun configSnapshot(): ConfigSnapshot = withConfigBatch {
        val prefs = PreferenceProviders.get().getAll()
        val dir = prefs.prefString(PreferKey.webDavDir, "legado").trim()
        ConfigSnapshot(
            account = prefs.prefString(PreferKey.webDavAccount),
            password = prefs.prefString(PreferKey.webDavPassword),
            rootUrl = buildRootWebDavUrl(prefs.prefString(PreferKey.webDavUrl), dir),
        )
    }

    /**
     * 以 WebDav 配置批次为单位执行 [block]: 恢复写入与配置快照读取共用这把窄锁。
     *
     * 只覆盖 WebDav 这几项配置, 不涉及其它偏好的写操作。
     */
    fun <T> withConfigBatch(block: () -> T): T = synchronized(configBatchLock, block)

    /**
     * 偏好值转字符串。各端存储类型不同: 安卓/桌面/iOS 为字符串, 鸿蒙端为 JSON 基元。
     *
     * JSON 基元取 [JsonPrimitive.content] (不带引号与转义的原文, 与鸿蒙端自身读取一致);
     * 其 toString() 对字符串会加双引号, 用于取值会把地址/账号/密码变成带引号的内容。
     * 数字/布尔同样取 content, 即真实字面值。键不存在 (含存成 JSON null) 时用默认值。
     */
    private fun Map<String, *>.prefString(key: String, default: String = ""): String =
        when (val value = this[key]) {
            null -> default
            is String -> value
            is JsonPrimitive -> if (value is JsonNull) default else value.content
            else -> value.toString()
        }

    /** 认证校验失败 + 失败所属的配置快照 (调用方据此判断这次失败是否仍然相关)。 */
    private class AuthCheckFailure(val snapshot: ConfigSnapshot, val error: Throwable)

    /**
     * 配置变更后后台重建凭据 (负责换库失效): 开始即清旧凭据, 复用 [verifyCredential] 实际校验。
     * 缺账号密码或过期快照不发布; 非取消失败返回 [AuthCheckFailure] 交后台入口回调, 取消原样向上抛。
     */
    private suspend fun reloadAuthorization(): AuthCheckFailure? {
        authorization = null
        val snapshot = configSnapshot()
        if (snapshot.account.isEmpty() || snapshot.password.isEmpty()) return null
        return try {
            verifyCredential(snapshot)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AuthCheckFailure(snapshot, e)
        }
    }

    /**
     * 两入口共用的实际校验: 根目录 PROPFIND 为 207 或明确 404 即通过, 异常与取消向上抛且不发布;
     * 成功且快照仍是当前配置时发布 [authorization] 返回 true, 快照已过期不发布返回 false。
     */
    private suspend fun verifyCredential(snapshot: ConfigSnapshot): Boolean {
        val auth = Authorization(snapshot.account, snapshot.password)
        checkCredentials(snapshot.rootUrl, auth)
        currentCoroutineContext().ensureActive()
        if (!snapshot.isCurrent) return false
        authorization = auth
        return true
    }

    /**
     * 严格预检认证并确认本次实际取得凭据 (不预清、不读缓存判成功):
     * 缺账号密码或当前快照被 401/403 拒绝时清空凭据并抛出; 断网/其它临时失败与取消保留既有凭据。
     * [target] 非空时先用本次配置快照核对根地址与账号, 不一致在发请求与清凭据前抛错终止。
     */
    @Throws(WebDavException::class, CancellationException::class)
    suspend fun checkAuthorization(target: Pair<String, String>? = null) {
        reloadMutex.withLock {
            val snapshot = configSnapshot()
            if (target != null) {
                val targetRoot = if (target.first.endsWith("/")) target.first else "${target.first}/"
                if (snapshot.rootUrl != targetRoot || snapshot.account != target.second) {
                    throw WebDavException(syncGetString("cloud_sync_auth_target_mismatch"))
                }
            }
            if (snapshot.account.isEmpty() || snapshot.password.isEmpty()) {
                authorization = null
                throw WebDavException(appString(AppStringKey.webdav_application_authorization_error))
            }
            try {
                if (!verifyCredential(snapshot)) {
                    throw WebDavException(syncGetString("cloud_sync_auth_config_changed"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw e
            }
        }
    }

    /**
     * 配置变更后重建凭据 (非挂起入口, 归本对象自己的进程级作用域)。
     *
     * 配置页在退页动画后就被取消, 重建必须活过页面; 这里用 [reloadScope],
     * 不再让每个页面各自建作用域 (那会随多次进出设置页泄漏)。
     *
     * @param onFailure 失败回调 (四端 Toaster 自带线程切换, 无需自己切主线程)
     */
    fun reloadAuthorizationInBackground(onFailure: ((Throwable) -> Unit)? = null) {
        reloadScope.launch {
            val failure = reloadMutex.withLock { reloadAuthorization() } ?: return@launch
            // 过期失败静默: 这次校验针对的配置已被改掉, 对新配置报错会误导 (新配置可能还没填完)
            if (!failure.snapshot.isCurrent) return@launch
            AppLog.put("WebDav 凭据重建失败\n${failure.error.message}", failure.error)
            onFailure?.invoke(failure.error)
        }
    }

    /** 是否使用坚果云 (用于特殊兼容, 例如坚果云的 PROPFIND 限制)。 */
    val isJianGuoYun: Boolean get() = rootWebDavUrl.startsWith(DEFAULT_WEB_DAV_URL, true)

    /** 书籍导出 URL (rootWebDavUrl + EXPORTS_SUB_DIR)。 */
    val exportsWebDavUrl: String get() = "${rootWebDavUrl}${EXPORTS_SUB_DIR}"

    /** 背景图片 URL (rootWebDavUrl + BG_SUB_DIR)。 */
    val bgWebDavUrl: String get() = "${rootWebDavUrl}${BG_SUB_DIR}"

    /**
     * WebDav 根 URL (含子目录, 末尾带 /)。
     *
     * 根地址末尾带 `/`，含 webDavDir 子目录:
     * - 配置 URL 为空时默认 [DEFAULT_WEB_DAV_URL]
     * - URL 不以 "/" 结尾自动补
     * - webDavDir 非空时追加为子目录
     *
     * public: app 端 [io.legado.app.help.AppWebDav] 委托本属性, 消除双份拼接逻辑。
     */
    val rootWebDavUrl: String
        get() = buildRootWebDavUrl(
            AppConfigProviders.get().webDavUrl,
            PreferenceProviders.get().getString(PreferKey.webDavDir, "legado").trim(),
        )

    /** 根地址拼装 (默认地址 / 补单个尾斜杠 / 追加子目录); 实时值与配置快照共用这一套语义。 */
    private fun buildRootWebDavUrl(configUrl: String, dir: String): String {
        var url = if (configUrl.isEmpty()) DEFAULT_WEB_DAV_URL else configUrl
        if (!url.endsWith("/")) url = "$url/"
        if (dir.isNotEmpty()) url = "$url$dir/"
        return url
    }

    /**
     * 刷新配置 + 校验认证 + 确保子目录存在。
     *
     * 与 app 端 [io.legado.app.help.AppWebDav.upConfig] 行为一致:
     * - account / password 任一为空直接跳过 (仅当前配置时清空已有凭据)
     * - 校验失败抛 [WebDavException] (由调用方 toast, 与原版 checkAuthorization 内 toast 等价)
     * - 校验成功确保 root / bookProgress / exports / bg 4 个子目录存在
     *
     * 账号/密码/根地址在开始时取一次快照: 建目录要发多次请求, 期间配置被改
     * 就不发布这份凭据 (否则迟到的旧凭据会压掉新配置)。
     * 与凭据重建共用 [reloadMutex] 串行; 校验前不预清 [authorization], 仅在当前配置
     * 校验失败或配置为空时清空, 避免打断同批正常请求。
     */
    @Throws(WebDavException::class, CancellationException::class)
    suspend fun upConfig() {
        reloadMutex.withLock {
            val snapshot = configSnapshot()
            if (snapshot.account.isEmpty() || snapshot.password.isEmpty()) {
                if (snapshot.isCurrent) authorization = null
                return@withLock
            }
            val mAuthorization = Authorization(snapshot.account, snapshot.password)
            try {
                checkCredentials(snapshot.rootUrl, mAuthorization)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (snapshot.isCurrent) authorization = null
                throw e
            }
            // 四个目录逐个确保, 不因前一个失败而跳过后面的。失败与凭据本身无关 (断网/无权限等), 不报错。
            val rootUrl = snapshot.rootUrl
            listOf(rootUrl, "$rootUrl$PROGRESS_SUB_DIR", "$rootUrl$EXPORTS_SUB_DIR", "$rootUrl$BG_SUB_DIR")
                .forEach { WebDav(it, mAuthorization).makeAsDir() }
            if (!snapshot.isCurrent) return@withLock
            val current = authorization
            if (current == null ||
                current.username != snapshot.account ||
                current.password != snapshot.password
            ) {
                authorization = mAuthorization
            }
        }
    }

    /**
     * 校验用户名密码是否有效。
     *
     * 校验失败只抛 [WebDavException] (文案走 [appString], 与 app 端
     * R.string.webdav_application_authorization_error 一致), 不改动已保存的配置:
     * 401 也可能来自临时断网/地址写错, 清掉密码会让用户丢失已填好的凭据。
     */
    @Throws(WebDavException::class, CancellationException::class)
    private suspend fun checkCredentials(rootUrl: String, authorization: Authorization) {
        if (!WebDav(rootUrl, authorization).check()) {
            throw WebDavException(appString(AppStringKey.webdav_application_authorization_error))
        }
    }

    /**
     * 导出的书籍文件上传到 WebDav `books/` 子目录 (对照 app 端 `AppWebDav.exportWebDav(Uri, String)`)。
     *
     * 与 app 端一致: 未配置 WebDav 直接跳过, 失败只 [AppLog.put] 不抛 (导出本身已成功)。
     *
     * @param localPath 已导出的本地文件路径
     * @param fileName 上传到远端的文件名
     */
    suspend fun exportWebDav(localPath: String, fileName: String) {
        if (!isNetworkAvailable()) return
        // app 端 AppWebDav 在 init 块里 upConfig, 本对象无 init, 首次导出时补一次认证
        if (authorization == null) {
            ignoreError { upConfig() }
            currentCoroutineContext().ensureActive()
        }
        val auth = authorization ?: return
        try {
            WebDav(exportsWebDavUrl + fileName, auth, dynamicAuth).upload(localPath, "text/plain")
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav导出失败\n${e.message}", e, true)
        }
    }

    /**
     * 上传整本书籍文件到 WebDav (对照 app 端 RemoteBookWebDav.upload + BookInfoViewModel.uploadBook)。
     *
     * 用 [LocalBookLocators] 取本地文件路径, 取不到时回退仓库现有的
     * [uploadLocalBook] 通道 (Android 实现自读 `content://` 流后按字节上传) —— 平台差异完全落在既有
     * expect/actual 内, 共享层不需要新的平台钩子。
     *
     * 上传成功后只更新**实际同书同来源**记录的 origin/lastCheckTime: 上传是网络操作,
     * 期间书可能已被换源/删除或其他写入改动; 按最新行核实来源后只改这两列,
     * 不用上传前快照整行覆盖并发字段。
     *
     * @param book 书籍实体 (须为本地书, 否则上传会失败报错)
     * @param serverID 远程服务器 ID (默认 null, 与 app 端 defaultBookWebDav 一致)
     * @param auth 目标 WebDav 凭据; 不传则用配置绑定客户端 (每次真实发送按当前配置快照取凭据,
     *   自定义服务器须显式传入, 否则会误传到默认坚果云)。
     */
    @Throws(Exception::class)
    suspend fun uploadBook(
        book: Book,
        serverID: Long? = null,
        auth: Authorization? = null,
    ) {
        val putUrl = "$exportsWebDavUrl${book.originName}"
        // 显式传入的凭据 (自定义服务器) 固定使用; 未传则走配置绑定客户端, 每次真实发送
        // 按当前配置快照取凭据, 不用缓存的全局 Authorization 直接发送
        val webDav = configBoundWebDav(putUrl, auth)
        val localPath = LocalBookLocators.get().getLocalPath(book)
        if (localPath != null) {
            webDav.upload(localPath)
        } else {
            // content:// 等无文件系统路径的引用: 走既有平台通道 (Android 自读流后按字节上传)
            webDav.uploadLocalBook(book.bookUrl)
        }
        commitUploadedBook(book, putUrl, serverID)
    }

    /** 各端上传文件后只改同一记录的来源和检查时间，现有目录仍属于这个本地文件。 */
    internal suspend fun commitUploadedBook(book: Book, putUrl: String, serverID: Long?) {
        BookSessionStore.updateLocalOrigin(book, FileBookRemoteImportShared.remoteOrigin(putUrl, serverID))
    }

    /**
     * 断言存在有效书籍保存位置
     * ([io.legado.app.help.book.effectiveBookSaveDir]: 用户已选 → 选定目录, 未选 → null)。
     *
     * 对照 app 端 RemoteBookWebDav.downloadRemoteBook 的前置检查:
     * 没设保存位置就下载会落不到地方, 故先报错而不是等着写文件时失败。
     *
     * # 异常类型 (对齐原版真正能走到"去设置目录"出口的那条链)
     * 原版同一件事有两处前置检查, 类型不同, 出口也不同:
     * - `FileBook.saveBookFile` 未设置时抛 `NoBooksDirException`
     *   (= `NoStackTraceException(appCtx.getString(R.string.no_books_dir))`),
     *   由 `BookInfoViewModel.importWebFile/downloadWebFile` 的
     *   `is NoBooksDirException -> actionLive.postValue("selectBooksDir")` 转成目录选择器;
     * - `RemoteBookWebDav.downloadRemoteBook` 未设置时抛裸 `NoStackTraceException`,
     *   其调用方 (`refreshWebDavBook` / `downloadToLocal`) 的 when 分支两个类型都匹配不上,
     *   只会 `AppLog.put` —— 用户看不到任何出口 (原版缺陷, 不复刻)。
     *
     * 故此处不抛裸 [NoStackTraceException], 而是按前者口径抛 [InvalidBooksDirException]
     * (本仓库中 NoBooksDirException 的共用等价类型: 四端"去设置目录"发出点匹配的都是它),
     * 文案取原版同一条资源 [AppStringKey.no_books_dir]。
     *
     * # 平台边界
     * 判定的是 [io.legado.app.help.book.effectiveBookSaveDir] 而非裸偏好: 保存位置须由用户在
     * "其它设置 → 书籍保存位置"选定 (四端一致, 无平台惯例默认目录), 未选时照旧报错,
     * 由调用方的"去设置目录"出口拉起目录选择器。Android 端选过的值是 SAF 树引用,
     * 本函数只判非空、不解析路径。
     */
    @Throws(InvalidBooksDirException::class)
    fun checkBookSaveDir() {
        requireBookSaveDir()
    }

    /**
     * 读取远端书籍条目元数据 (对照 app 端 RemoteBookWebDav.getRemoteBook)。
     *
     * @param auth 目标 WebDav 凭据; 不传则用配置绑定客户端 (每次真实发送按当前配置快照取凭据,
     *   自定义服务器须显式传入, 否则会误传到默认坚果云)
     * @return 远端不存在时为 null
     */
    @Throws(NoStackTraceException::class, CancellationException::class)
    suspend fun getRemoteBook(
        remoteBookUrl: String,
        auth: Authorization? = null,
        authProvider: WebDavAuthProvider? = null,
    ): RemoteBook? {
        if (!isNetworkAvailable()) {
            throw NoStackTraceException(syncGetString("network_connection_unavailable"))
        }
        val webDav = configBoundWebDav(remoteBookUrl, auth, authProvider)
        val webDavFile = webDav.getWebDavFile() ?: return null
        return RemoteBook.create(webDavFile)
    }

    /**
     * 下载远端书籍文件到本地保存位置 (对照 app 端 RemoteBookWebDav.downloadRemoteBook)。
     *
     * 下载走文件访问器的流式入口 [io.legado.app.model.fileBook.FileBookAccessor.saveBookFileFromWebDav]
     * (各端复用既有的 `WebDav.downloadTo(savedPath, replaceExisting)` 边下边写), 不再经
     * `saveBookFile(inputStream, fileName)`: native 端那个重载会把整份文件读进内存, 大文件会吃满内存。
     *
     * @param remoteBook 远端条目 ([getRemoteBook] 的返回值)
     * @param auth 目标 WebDav 凭据; 不传则用配置绑定客户端 (自定义服务器须显式传入)
     * @return 保存后的文件引用 (各端 accessor 决定: SAF 为 `content://`, 其余为路径/存储引用)
     */
    @Throws(Exception::class)
    suspend fun downloadRemoteBook(
        remoteBook: RemoteBook,
        auth: Authorization? = null,
        authProvider: WebDavAuthProvider? = null,
    ): String {
        checkBookSaveDir()
        if (!isNetworkAvailable()) {
            throw NoStackTraceException(syncGetString("network_connection_unavailable"))
        }
        val webDav = configBoundWebDav(remoteBook.path, auth, authProvider)
        return FileBookProviders.get().saveBookFileFromWebDav(webDav, remoteBook.filename)
    }

    /**
     * 从 WebDav 拉本地书的远端更新 (对照 app 端 BookInfoViewModel.refreshWebDavBook)。
     *
     * 仅依赖共享层: 远端条目读取 ([getRemoteBook]) + 下载 ([downloadRemoteBook]) + 数据库。
     * 保存引用转 `bookUrl` 走 [androidSaveRef] (平台分类: SAF 的 `content://` 原样保留,
     * 其余取文件路径), 对照 app 端 `if (uri.isContentScheme()) uri.toString() else uri.path!!`。
     *
     * @param auth 目标 WebDav 凭据; 不传则用配置绑定客户端 (每次真实发送按当前配置快照取凭据)
     */
    @Throws(Exception::class)
    suspend fun refreshWebDavBook(
        book: Book,
        auth: Authorization? = null,
        authProvider: WebDavAuthProvider? = null,
    ) {
        val remoteUrl = book.getRemoteUrl() ?: return
        val remoteBook = getRemoteBook(remoteUrl, auth, authProvider)
        if (remoteBook == null) {
            // 远端已删: 退回纯本地书 (保留已下载的本地文件)
            book.origin = BookType.localTag
            return
        }
        if (remoteBook.lastModify > book.lastCheckTime) {
            val savedRef = downloadRemoteBook(remoteBook, auth, authProvider)
            book.bookUrl = androidSaveRef(savedRef)
            book.lastCheckTime = remoteBook.lastModify
        }
    }

    /**
     * 上传单本书籍进度到 WebDav `bookProgress/`: 方向为 PUSH/BOTH 且本机更靠前时直接写入。
     * 仅实际写入成功时更新 [Book.syncTime] 并回调 [onSuccess]。
     */
    suspend fun uploadBookProgress(
        book: Book,
        toast: Boolean = false,
        onSuccess: (() -> Unit)? = null
    ) {
        val auth = authorization ?: return
        if (!PreferenceProviders.get().getBoolean(PreferKey.syncBookProgress, true)) return
        if (!isNetworkAvailable()) return
        val dir = CloudSync.direction(SyncCategory.PROGRESS)
        if (dir != SyncDirection.PUSH && dir != SyncDirection.BOTH) return
        try {
            val local = AppDbProviders.get().bookDao.getBook(book.bookUrl) ?: return
            if (local.isNotShelf || local.origin != book.origin ||
                local.name != book.name || local.author != book.author
            ) return
            val payload = BookProgress(local)
            if (uploadProgressIfNewer(auth, payload)) {
                val now = systemCurrentTimeMillis()
                AppDbProviders.get().bookDao.upSyncTime(
                    local.bookUrl, local.origin, local.name, local.author, now,
                )
                book.syncTime = now
                onSuccess?.invoke()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("上传进度失败\n${e.message}", e, toast)
        }
    }

    /**
     * 上传预制 [BookProgress] 实体到 WebDav `bookProgress/` (按阅读位置防回退)。
     */
    suspend fun uploadBookProgress(bookProgress: BookProgress, onSuccess: (() -> Unit)? = null) {
        val auth = authorization ?: return
        if (!PreferenceProviders.get().getBoolean(PreferKey.syncBookProgress, true)) return
        if (!isNetworkAvailable()) return
        val dir = CloudSync.direction(SyncCategory.PROGRESS)
        if (dir != SyncDirection.PUSH && dir != SyncDirection.BOTH) return
        try {
            if (uploadProgressIfNewer(auth, bookProgress)) {
                val local = AppDbProviders.get().bookDao.all().firstOrNull {
                    it.name == bookProgress.name && it.author == bookProgress.author &&
                        (bookProgress.origin == null || it.origin == bookProgress.origin)
                }
                if (local != null) {
                    val now = systemCurrentTimeMillis()
                    AppDbProviders.get().bookDao.upSyncTime(
                        local.bookUrl, local.origin, local.name, local.author, now,
                    )
                }
                onSuccess?.invoke()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("上传进度失败\n${e.message}", e)
        }
    }

    private suspend fun uploadProgressIfNewer(auth: Authorization, payload: BookProgress): Boolean {
        val url = progressUrlIn(rootWebDavUrl, payload.name, payload.author)
        val dav = WebDav(url, auth, dynamicAuth)
        val cloud = readCloudProgress(dav)
        if (cloud != null) {
            requireProgressIdentity(cloud, payload.name, payload.author)
            if (compareProgressPosition(
                    payload.durChapterIndex, payload.durChapterPos,
                    cloud.durChapterIndex, cloud.durChapterPos,
                ) <= 0
            ) return false
        }
        dav.upload(GSON.toJson(payload).encodeToByteArray(), "application/json")
        return true
    }

    private suspend fun readCloudProgress(dav: WebDav): BookProgress? =
        if (dav.exists()) decodeProgress(dav.download()) else null

    /** 进度目录 URL (相对传入根地址)。 */
    internal fun progressDirUrl(root: String): String =
        root.trimEnd('/') + "/" + PROGRESS_SUB_DIR

    /** 单文件 URL: 仅在拼 URL 时对未转义规范化文件名做保留字符转义。 */
    internal fun progressFileUrl(root: String, fileName: String): String =
        progressDirUrl(root) + replaceReservedChar(fileName)

    /** 按书名与作者拼接进度文档 URL。 */
    internal fun progressUrlIn(root: String, name: String, author: String): String =
        progressFileUrl(root, getProgressFileName(name, author))

    /** 进度文件名: 未转义的 normalizeFileName + .json (与解码后的 displayName 一致)。 */
    internal fun getProgressFileName(name: String, author: String): String =
        "${name}_${author}".normalizeFileName() + ".json"

    /** 严格解析进度 JSON (格式错误抛异常)。 */
    internal fun decodeProgress(bytes: ByteArray): BookProgress =
        GSON.decodeFromString(BookProgress.serializer(), bytes.decodeToString())

    /** 校验进度内容与目标书籍身份一致, 防止 normalizeFileName 同名转义冲突串书。 */
    internal fun requireProgressIdentity(progress: BookProgress, name: String, author: String) {
        if (progress.name != name || progress.author != author) {
            throw WebDavException(
                syncGetString("cloud_sync_progress_identity_mismatch", getProgressFileName(name, author))
            )
        }
    }

    /** 位置比较: 章号优先, 同章按章内位置绝对值 (负数表示末页标记)。 */
    internal fun compareProgressPosition(aIndex: Int, aPos: Int, bIndex: Int, bPos: Int): Int =
        if (aIndex != bIndex) aIndex.compareTo(bIndex) else abs(aPos).compareTo(abs(bPos))

    /** 仅 PATCH 本机进度列; [onlyNewer] 为 true 时仅云端位置更靠前落库。 */
    internal suspend fun applyCloudProgressToLocal(book: Book, progress: BookProgress, onlyNewer: Boolean) {
        val appDb = AppDbProviders.get()
        appDb.runInTransactionSuspending {
            val latest = appDb.bookDao.getBook(book.bookUrl) ?: return@runInTransactionSuspending
            if (latest.origin != book.origin || latest.isNotShelf ||
                latest.name != book.name || latest.author != book.author
            ) return@runInTransactionSuspending
            val shouldWrite = if (onlyNewer) {
                compareProgressPosition(
                    progress.durChapterIndex, progress.durChapterPos,
                    latest.durChapterIndex, latest.durChapterPos,
                ) > 0
            } else {
                latest.durChapterIndex != progress.durChapterIndex ||
                    latest.durChapterPos != progress.durChapterPos ||
                    latest.durChapterTitle != progress.durChapterTitle
            }
            if (shouldWrite) {
                appDb.bookDao.patchSyncedProgress(
                    bookUrl = latest.bookUrl,
                    origin = latest.origin,
                    index = progress.durChapterIndex,
                    pos = progress.durChapterPos,
                    title = progress.durChapterTitle,
                    time = progress.durChapterTime,
                    syncTime = systemCurrentTimeMillis(),
                )
            }
        }
    }

    /** 拉取单本书籍的云端进度 (方向为 PULL / BOTH 才读取)。 */
    suspend fun getBookProgress(book: Book): BookProgress? {
        if (authorization == null || !isNetworkAvailable()) return null
        return try {
            val direction = CloudSync.direction(SyncCategory.PROGRESS)
            if (direction != SyncDirection.PULL && direction != SyncDirection.BOTH) return null
            val url = progressUrlIn(rootWebDavUrl, book.name, book.author)
            val progress = readCloudProgress(configBoundWebDav(url, null, null)) ?: return null
            requireProgressIdentity(progress, book.name, book.author)
            progress
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("获取书籍进度失败\n${e.message}", e)
            null
        }
    }

    suspend fun syncHighFrequencyAuto(onStartup: Boolean = false) {
        val autoSyncEnabled = PreferenceProviders.get().getBoolean(PreferKey.syncBookProgress, true)
        if (authorization == null) {
            val snapshot = configSnapshot()
            if (snapshot.account.isEmpty() || snapshot.password.isEmpty()) return
        }
        if (!isNetworkAvailable()) return
        try {
            CloudSync.runAuto(onStartup = onStartup, dailyOnly = !autoSyncEnabled)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("自动同步失败\n${e.message}", e)
        }
    }

    /**
     * 双向进度比对: 按进度方向门控, 以章序与章内位置比较本地与云端进度。
     */
    suspend fun syncProgress(
        book: Book,
        manual: Boolean = false,
        onNewProgress: ((progress: BookProgress) -> Unit)? = null,
        onUploadSuccess: (() -> Unit)? = null,
        onSyncEqual: (() -> Unit)? = null,
    ) {
        if (!manual) {
            val prefs = PreferenceProviders.get()
            if (!prefs.getBoolean(PreferKey.syncBookProgress, true) ||
                !prefs.getBoolean(PreferKey.syncBookProgressPlus, false)
            ) return
        }
        if (!isNetworkAvailable()) return
        try {
            val direction = CloudSync.direction(SyncCategory.PROGRESS)
            if (direction == SyncDirection.OFF && !manual) {
                syncHighFrequencyAuto()
                return
            }
            val auth = authorization ?: return
            val canPull = manual || direction == SyncDirection.PULL || direction == SyncDirection.BOTH
            val canPush = manual || direction == SyncDirection.PUSH || direction == SyncDirection.BOTH
            val localRow = AppDbProviders.get().bookDao.getBook(book.bookUrl)
            if (localRow == null || localRow.isNotShelf || localRow.origin != book.origin ||
                localRow.name != book.name || localRow.author != book.author
            ) return
            val payload = BookProgress(localRow)
            val cloud = readCloudProgress(WebDav(progressFileUrl(rootWebDavUrl, getProgressFileName(payload.name, payload.author)), auth, dynamicAuth))
            if (cloud != null) requireProgressIdentity(cloud, payload.name, payload.author)
            val cmp = if (cloud == null) 1 else compareProgressPosition(
                payload.durChapterIndex, payload.durChapterPos,
                cloud.durChapterIndex, cloud.durChapterPos,
            )
            when {
                cmp > 0 && canPush -> {
                    if (uploadProgressIfNewer(auth, payload)) {
                        val now = systemCurrentTimeMillis()
                        AppDbProviders.get().bookDao.upSyncTime(
                            localRow.bookUrl, localRow.origin, localRow.name, localRow.author, now,
                        )
                        localRow.syncTime = now
                        book.syncTime = now
                        onUploadSuccess?.invoke()
                    }
                }
                cmp < 0 && canPull && cloud != null -> {
                    onNewProgress?.invoke(cloud)
                }
                cmp == 0 -> onSyncEqual?.invoke()
                else -> Unit
            }
            if (!manual) syncHighFrequencyAuto()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put(syncGetString("sync_progress_failed", e.message.orEmpty()), e, manual)
        }
    }

    /**
     * 自动探测云端书籍 (WebDav `books/` 目录) 并入架。
     *
     * 开关 [PreferKey.syncWebDavBooks] 关闭、断网、未认证或上一轮未结束时直接返回。
     * 每个候选按 origin / 文件名 / 书名+作者三路判重 (命中任一即跳过), 逐本导入;
     * 单本失败只记日志并继续下一本。
     */
    suspend fun syncWebDavBooks() {
        if (!PreferenceProviders.get().getBoolean(PreferKey.syncWebDavBooks, false)) return
        if (!isNetworkAvailable()) return
        val auth = authorization ?: return
        if (!syncBooksMutex.tryLock()) return
        try {
            val bookDao = AppDbProviders.get().bookDao
            val files = WebDav(exportsWebDavUrl, auth, dynamicAuth).listFiles()
            var invalidBooksDirLogged = false
            for (file in files) {
                if (file.isDir) continue
                val displayName = file.displayName
                if (!AppPattern.bookFileRegex.matches(displayName) &&
                    !AppPattern.archiveFileRegex.matches(displayName) &&
                    !AppPattern.videoFileRegex.matches(displayName) &&
                    !AppPattern.localAudioFileRegex.matches(displayName)
                ) continue
                val isVideo = AppPattern.videoFileRegex.matches(displayName)
                try {
                    val origin = FileBookRemoteImportShared.remoteOrigin(file.path, null)
                    if (bookDao.getBook(origin) != null) continue
                    if (!isVideo && bookDao.getBookByFile(displayName) != null) continue
                    val (name, author) = if (isVideo ||
                        AppPattern.localAudioFileRegex.matches(displayName) ||
                        displayName.endsWith(".cbz", ignoreCase = true) ||
                        displayName.endsWith(".epub", ignoreCase = true)
                    ) {
                        displayName.substringBeforeLast(".") to ""
                    } else {
                        FileBookProviders.get().analyzeNameAuthor(displayName)
                    }
                    if (bookDao.getBook(name, author) != null) continue
                    FileBookRemoteImportShared.importRemoteBook(
                        WebDav(file.path, auth, dynamicAuth),
                        serverID = null,
                        name = displayName,
                        path = file.path,
                        size = file.size,
                        lastModify = file.lastModify,
                        downloadFile = false,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: DuplicateBookException) {
                    // 已入架 / 同名同作者冲突: 跳过
                } catch (e: InvalidBooksDirException) {
                    if (!invalidBooksDirLogged) {
                        AppLog.put("同步云端书籍跳过: 未设置书籍保存位置\n${e.message}", e)
                        invalidBooksDirLogged = true
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    AppLog.put("同步云端书籍失败: $displayName\n${e.message}", e)
                }
            }
        } finally {
            syncBooksMutex.unlock()
        }
    }

    /**
     * 启动增量拉取云端进度写回本机 (方向为 PULL / BOTH 才访问 `bookProgress/`):
     * 以远端文件修改时间做增量筛选, 云端位置更靠前时仅 PATCH 本机进度列。
     */
    suspend fun downloadAllBookProgress() {
        val auth = authorization ?: return
        if (!isNetworkAvailable()) return
        val direction = CloudSync.direction(SyncCategory.PROGRESS)
        if (direction != SyncDirection.PULL && direction != SyncDirection.BOTH) return
        val dirDav = WebDav(progressDirUrl(rootWebDavUrl), auth, dynamicAuth)
        if (!dirDav.exists()) return
        val files = dirDav.listFiles()
            .filter { !it.isDir }
            .associate { it.displayName to it.lastModify }
        val appDb = AppDbProviders.get()
        appDb.bookDao.all().forEach { book ->
            currentCoroutineContext().ensureActive()
            if (book.isNotShelf) return@forEach
            val progressFileName = getProgressFileName(book.name, book.author)
            val lastModify = files[progressFileName] ?: return@forEach
            if (lastModify <= book.syncTime) return@forEach
            val progressDav = WebDav(progressFileUrl(rootWebDavUrl, progressFileName), auth, dynamicAuth)
            if (!progressDav.exists()) return@forEach
            val bookProgress = decodeProgress(progressDav.download())
            requireProgressIdentity(bookProgress, book.name, book.author)
            appDb.runInTransactionSuspending {
                val latest = appDb.bookDao.getBook(book.bookUrl)
                if (latest != null && latest.origin == book.origin && !latest.isNotShelf &&
                    latest.name == book.name && latest.author == book.author &&
                    lastModify > latest.syncTime &&
                    compareProgressPosition(
                        bookProgress.durChapterIndex, bookProgress.durChapterPos,
                        latest.durChapterIndex, latest.durChapterPos,
                    ) > 0
                ) {
                    appDb.bookDao.patchSyncedProgress(
                        bookUrl = latest.bookUrl,
                        origin = latest.origin,
                        index = bookProgress.durChapterIndex,
                        pos = bookProgress.durChapterPos,
                        title = bookProgress.durChapterTitle,
                        time = bookProgress.durChapterTime,
                        syncTime = systemCurrentTimeMillis(),
                    )
                }
            }
        }
    }

}
