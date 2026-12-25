package io.legado.app.model.fileBook

import kotlinx.coroutines.Job

import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.lib.webdav.WebDav
import io.legado.app.utils.InputStream
import kotlin.concurrent.Volatile

/**
 * 目录书目录项 (一级子项)。
 *
 * [ref] 为平台可访问、可播放的引用: Android 是 SAF 文档 content:// 地址 (持久树授权覆盖),
 * 其余端是 `file://` + 绝对路径。目录项自身也用同一形态回填, 递归列举直接把它传回 [FileBookAccessor.listDirChildren]。
 */
data class DirEntry(
    val name: String,
    val isDir: Boolean,
    val ref: String,
    val size: Long,
    val lastModified: Long,
)

/**
 * FileBook / BaseFileBook 跨平台只读访问接口。
 *
 * app 端 [io.legado.app.model.fileBook.FileBook] 与 [BaseFileBook] 重 Android 依赖
 * (android.net.Uri / DocumentFile / FileDoc / ArchiveUtils / AnalyzeUrl / WebDav /
 * GSON / BookHelp.formatBookAuthor / appCtx / FileUtils 等), 无法直接下沉
 * shared/commonMain。本接口把这些平台专属操作抽象为 commonMain 可用的方法签名
 * (Uri 改用 String 传递), 由各端 [io.legado.app.model.fileBook.FileBookAccessor] 实现
 * (app 端 [io.legado.app.model.fileBook.FileBookAccessorImpl] 包装原 FileBook 实现,
 * 在 App.onCreate 经 [FileBookProviders.register] 注册)。
 *
 * commonMain 中的 [FileBook] object / [BaseFileBook] interface 仅保留纯逻辑
 * (isBookFile / getChapterList / getContent / upBookInfo / getImage / WebFile),
 * Android 专属方法委托本接口实现。
 *
 * # 边界
 * 本接口只收平台文件原语 (文件读写/落点/权限/格式解析); 判型/阈值/解包/落库/合并/远端下载
 * 的跨端编排在 [FileBookRemoteImportShared] 与 [FileBookLocalImportShared], 由 [FileBook] 直接调,
 * 不经本接口分发。
 *
 * 模式参考 [io.legado.app.help.book.BookHelpProviders] /
 * [io.legado.app.model.AudioPlayCommanders]。
 */
interface FileBookAccessor {

    // ---- BaseFileBook 默认实现 ----

    /**
     * 获取书籍输入流 (对应 BaseFileBook.getBookInputStream 默认实现)。
     *
     * 内部走 Uri.inputStream(appCtx) + 失败回退 importFromArchive / downloadRemoteBook,
     * 重 Android 依赖 (appCtx / Uri.inputStream) 留 app 端。
     *
     * 本方法是**同步叶子** (返回 InputStream, 没有挂起上下文), 但失败回退里的"重新下载远端文件"
     * 和"重新解包"都是真请求: [parent] 让调用方把本页真实请求 Job 交进来, 取消即可停下这次回退。
     * 传 null = 调用方是纯解析入口 (如 TextFileCore 的 getChapterList/getContent), 本叶自己就是根,
     * 实现**不得**改成挂到任何页面外的 Job/全局作用域上。
     */
    fun getBookInputStream(book: Book, parent: Job? = null): InputStream

    /**
     * 获取书籍文件最后修改时间 (对应 BaseFileBook.getLastModified 默认实现)。
     *
     * 内部走 DocumentFile.fromSingleUri / File.lastModified, 重 Android 依赖留 app 端。
     */
    fun getLastModified(book: Book): Result<Long>

    // ---- FileBook 平台专属方法 ----

    /**
     * 获取书籍对应的文件解析器 (对应 `Book.getHandler()`)。
     *
     * 内部依据 [io.legado.app.data.entities.Book.isPdf] / isEpub / isLocal / isImage
     * (Book 扩展, app 端 BookExtensions.kt, 未下沉) 分派到 PdfFileShared / EpubFile / CbzFile / TextFile。
     */
    fun getHandler(book: Book): BaseFileBook

    /** 导入压缩包内的书籍 (对应 `FileBook.importFromArchive`)。Uri 传 String 形式。 */
    fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String? = null,
        filter: ((String) -> Boolean)? = null
    ): List<Book>

    fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        parent: Job?,
        filter: ((String) -> Boolean)?,
    ): List<Book> = importFromArchive(archiveFileUri, saveFileName, filter)

    /**
     * 归档解包的逐条写盘钩子 (仅实际本地导入传入; 重新解包恢复走四参重载, 不传钩子)。
     *
     * [beforeSave] 在每本书 `saveBookFile` 之前调用, 携带按保存 API 同一目标解析规则得到的
     * 目标引用 (将新建文档时为 null): 命中本请求已写目标或已上架书时抛出拒绝, 在覆盖之前中止。
     * [afterSave] 带 `saveBookFile` 实际返回的存储引用, 供调用方做请求内目标占用跟踪
     * (不依赖落库/导入时机)。
     */
    interface ArchiveSaveHook {
        fun beforeSave(saveFileName: String, targetRef: String?)
        fun afterSave(saveFileName: String, savedRef: String)
    }

    /**
     * 带逐条写盘钩子的归档导入: 只由本地导入路径传 [hook]; 重新解包恢复用四参重载 (hook=null),
     * 语义不变。默认实现忽略钩子并退回四参重载 (本端同包目标冲突已由选书 filter/落库前判重覆盖);
     * Android SAF 的覆写在每条 `saveBookFile` 前后调用钩子。
     */
    fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        parent: Job?,
        filter: ((String) -> Boolean)?,
        hook: ArchiveSaveHook?,
    ): List<Book> = importFromArchive(archiveFileUri, saveFileName, parent, filter)

    /** 导入本地文件 (对应 `FileBook.importLocalFile`)。Uri 传 String 形式。 */
    fun importLocalFile(uriStr: String): Book

    /** 带真实调用方 Job 的导入入口; 各端覆盖后把 parent 接到内部 runBlocking/批次。 */
    fun importLocalFile(uriStr: String, parent: Job?): Book = importLocalFile(uriStr)

    /** 以未入架临时书打开本地文件 (若同书址已在书架则直接返回在架书, 否则不写库)。 */
    suspend fun openTemporaryLocalFile(uriStr: String, parent: Job? = null): Book

    /** 确认入架前按需持久化临时源 (仅对重启后不可持久访问的来源拷贝; 可持久源原样返回)。 */
    suspend fun persistTransientBookIfNeeded(book: Book, parent: Job? = null): Book = book

    /** 释放临时书关联的暂存副本或进程内临时访问许可 (绝不删用户原文件)。 */
    fun releaseTransientBook(book: Book) {
        TempBookPersistence.deleteStagedTemporary(book.bookUrl)
    }

    /** 登记本进程正在投递的临时来源 (冷启动残留清理跳过)。 */
    fun retainTransientFile(ref: String) = Unit

    /** 冷启动清理平台自管的未入架残留副本 (如 iOS Inbox), 默认无操作。 */
    suspend fun cleanOrphanedTransientFiles() = Unit

    /** 删除书籍 (对应 `FileBook.deleteBook`)。 */
    fun deleteBook(book: Book, deleteOriginal: Boolean)

    /**
     * 下载并保存在线文件 (对应 `FileBook.saveBookFile(str, fileName, source)`)。
     * 原 Uri 返回值改为 String (uri.toString())。
     */
    suspend fun saveBookFile(
        str: String,
        fileName: String,
        source: BaseSource? = null
    ): String

    /**
     * 保存输入流到文件 (对应 `FileBook.saveBookFile(inputStream, fileName)`)。
     * 原 Uri 返回值改为 String (uri.toString())。
     *
     * [parent] 是发起这次保存的请求 Job: 实现必须在**进入正式提交前**核它的资格
     * (取消即抛 [kotlinx.coroutines.CancellationException]), 已开始的原语级短提交按平台实际能力
     * 保终态 (不改 SAF documentId、不夺调用方流所有权)。传 null = 调用方没有可归属的请求
     * (如 web API 的单次上传通道)。
     */
    fun saveBookFile(
        inputStream: InputStream,
        fileName: String,
        parent: kotlinx.coroutines.Job? = null,
    ): String

    /**
     * 保存引用 → 书籍存储引用 (book.bookUrl) 的归一化。
     *
     * app 端非 SAF 保存位置返回 file:// URI, 需去前缀为文件路径 (原版
     * `FileDoc.fromUri(fileUri, false).toString()` 语义); SAF 返回 content:// 本身即存储引用。
     * 其余端保存返回值已是存储引用, 默认恒等。
     */
    fun normalizeBookRef(uriStr: String): String = uriStr

    /**
     * 保存文件名对应的现有书籍引用 (仅用于写前判重, 不创建/不截断文件)。
     *
     * 返回可直接与 `Book.bookUrl` / `bookDao.getBook(bookUrl)` 比较的存储引用；
     * 文件尚不存在且平台能给出确定性落点时也可返回预测引用。
     * 返回 null 只表示"确定无法查到同名目标" (未设置保存位置, 或 SAF 确实没有同名文档);
     * 查找/权限/Provider 异常必须原样上抛, 不得折叠成 null —— 否则写前判重的 bookUrl 键会被绕过,
     * 落盘可能先覆盖已上架书籍的目标。
     * 本地导入的写前判重在 null 时改用落盘文件名的 name+author 键
     * ([FileBookRemoteImportShared.requireNoDuplicateBeforeSave]); 保存后仍由统一判重收口。
     */
    fun bookFileRef(fileName: String): String? = null

    /**
     * 目标引用的稳定身份 (仅用于**本请求内**的目标占用比较, 不落库、不参与判重键/文案)。
     * 默认即引用本身 (路径形态的各端保存返回与查找构造同一字符串);
     * Android SAF 覆写为 authority + documentId, 把同一文档的 tree/非 tree 两种 content URI 归一
     * (保存返回值的 URI 形态由 Provider 决定, 与查找构造的 tree URI 字符串不同但指向同一文档)。
     */
    fun bookRefIdentity(ref: String): String = ref

    /**
     * 保存本地文件路径到书籍文件 (对应 `FileBook.saveBookFile(File(filePath).inputStream(), fileName)`)。
     *
     * BookController.addLocalBook web API 下沉新增: 原 app 端调用
     * `FileBook.saveBookFile(File(fileData).inputStream(), fileName)`, 其中 fileData 是 web 上传
     * 临时文件路径。commonMain 无法直接 `File(path).inputStream()` (java.io.File / kotlin.io
     * inputStream 扩展均为 JVM-only, 且 expect InputStream 与 java.io.FileInputStream 类型不兼容),
     * 故新增本重载, 由各平台 actual 自行完成 "路径 -> InputStream -> saveBookFile" 转换。
     *
     * 已实现: app 端 `FileBookAccessorImpl` / 桌面 `DesktopFileBookAccessor` / 鸿蒙
     * `OhosAuthorizedFileBookAccessor` (先激活用户已选目录的授权再写, 不弹界面)。
     *
     * default 实现抛 [UnsupportedOperationException]: iOS 没有网页服务, web 上传入口不可达,
     * 不需要这条通道; 调用方据此把"本端没有这条通道"当作明确原因回报给请求方。
     *
     * @param filePath web 上传临时文件路径 (原 addLocalBook 的 files["fileData"])
     * @param fileName 保存文件名
     * @return 保存后的文件 Uri 字符串 (uri.toString())
     */
    fun saveBookFileFromPath(filePath: String, fileName: String): String =
        throw UnsupportedOperationException("saveBookFileFromPath not supported on this platform")

    /**
     * 流式保存 WebDav 远端书籍文件 (边下边写)。
     *
     * 与 [saveBookFile] (inputStream 重载) 同语义: 保存目录与返回引用形式完全一致。
     * 区别只在"不再把整份文件经 InputStream 读进内存": 各端都用既有的
     * [io.legado.app.lib.webdav.WebDav.downloadTo] (savedPath, replaceExisting)
     * 直接流式写盘, 大文件峰值内存与文件大小无关。
     *
     * 供 [io.legado.app.help.AppWebDavShared.downloadRemoteBook] ("下载到本地" /
     * "刷新远端更新") 使用 —— 该链路原先走 [saveBookFile] (inputStream 重载), 而 native 端
     * 的 inputStream 重载内部 `readFully()` 会把整份文件读进内存。
     *
     * 契约: 落盘走目标同目录的唯一临时件 + 原子改名就位 ([io.legado.app.lib.webdav.WebDav.downloadTo]),
     * 传输中途失败 (含取消) 时目标名上不会留下半截内容 (否则会被后续导入当成本地书读入)。
     *
     * @param webDav 已构造好的远端客户端 (含凭据)
     * @param fileName 保存文件名
     * @return 保存后的文件引用 (各端 accessor 决定: SAF 为 `content://`, 其余为路径/存储引用)
     */
    suspend fun saveBookFileFromWebDav(webDav: WebDav, fileName: String): String

    /** 获取封面缓存路径 (对应 `FileBook.getCoverPath`)。 */
    fun getCoverPath(bookUrl: String): String

    /**
     * 从本地媒体文件生成书籍封面 (内嵌封面优先, 视频无内嵌时取首帧), 写成 [destPath] 的 JPEG。
     *
     * 只做图片提取与编码: 封面路径、落库与默认封面回退归
     * [io.legado.app.model.fileBook.FileBook.upMediaCover]。默认实现即"本端无媒体封面能力",
     * 恒返回 false (这些端的媒体书按默认封面显示)。
     */
    fun extractMediaCover(fileRef: String, destPath: String): Boolean = false

    /**
     * 从**远端媒体** (直链 + 请求头) 生成书籍封面: 内嵌封面优先, 视频无内嵌时取首帧, 写成 [destPath] 的 JPEG。
     *
     * 与 [extractMediaCover] 同一产物、同一回退界面, 区别只在于数据源是带认证头的远端地址:
     * 实现走平台媒体框架的 URL 入口, 按需区间读取 (不下载整份文件)。
     * 默认实现即"本端没有远端媒体取图入口", 恒返回 false (远端视频书按默认封面显示)。
     */
    fun extractRemoteMediaCover(
        url: String,
        headers: Map<String, String>,
        destPath: String,
    ): Boolean = false

    /** 从文件名分析书名与作者 (对应 `FileBook.analyzeNameAuthor`, 原 private 方法)。 */
    fun analyzeNameAuthor(fileName: String): Pair<String, String>

    /**
     * 列出本地目录一级子项 (目录书章节遍历用)。
     *
     * 与 [getBookInputStream] 等普通书文件入口分开: 目录书访问按目录引用走, 不放宽普通文件定位。
     * 外部目录 (iOS security-scoped / 鸿蒙持久授权) 的具体授权由各端实现自己包在这一次列举里。
     *
     * @return null = 目录不可读 (不存在/授权失效/不是目录)
     */
    fun listDirChildren(dirRef: String): List<DirEntry>? = null

    /** 目录显示名 (目录书书名)。默认按路径末段取, Android SAF 由实现覆写。 */
    fun dirDisplayName(dirRef: String): String? =
        dirRef.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }

    /** 打开目录书里的文件引用 (漫画页/媒体文件), 引用形态同 [DirEntry.ref]。 */
    fun openLocalFileRef(ref: String): InputStream? = null

    /**
     * 同目录同名侧车文件 (如音频的 `.lrc`) 的引用。
     *
     * @param mediaRef 章节媒体文件引用 (形态同 [DirEntry.ref])
     * @param suffix 侧车后缀 (不带点)
     * @return 与 [mediaRef] 同形态的引用; 不存在返回 null
     */
    fun findSidecarRef(mediaRef: String, suffix: String): String? = null

    /**
     * 获取合法的文件后缀 (对应 `UrlUtil.getSuffix(name)`)。
     *
     * UrlUtil 在 jvmAndAndroidMain (依赖 CustomUrl + 正则), 未下沉 commonMain。
     * 供 [FileBook.WebFile] 计算后缀用。
     */
    fun getUrlSuffix(name: String): String
}

/**
 * [FileBookAccessor] provider 容器。宿主启动早期注册一次。
 *
 * shared 内访问点用 `FileBookProviders.get().importLocalFile(...)` 替代
 * 原 `FileBook.importLocalFile(...)`, 行为完全一致, 仅多一层 provider 间接。
 *
 * 模式参考 [io.legado.app.help.book.BookHelpProviders]。
 */
object FileBookProviders {

    @Volatile
    private var impl: FileBookAccessor? = null

    /** 宿主启动早期注册一次 (任何 FileBook 调用之前)。 */
    fun register(impl: FileBookAccessor) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): FileBookAccessor = impl ?: error("FileBookProviders not registered")
}
