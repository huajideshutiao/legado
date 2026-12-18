@file:Suppress("unused")

package io.legado.app.help.book

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BaseBook
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.LocalBookSourceFileDeleteException
import io.legado.app.help.RuleBigDataProviders
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.CacheBookShared
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.script.JsEngines
import io.legado.app.model.script.buildScriptBindings
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.model.session.sessionKey
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.encodeStringMap
import io.legado.app.utils.ignoreError
import io.legado.app.utils.normalizeFileName
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/*
 * Book 扩展函数下沉区 (shared jvmAndAndroidMain)。
 *
 * 仅放 shared 侧实体类 (Book/BaseBook 等) 自身依赖、且无 app 平台绑定的扩展。
 * 安卓侧绑定 (Uri/FileDoc/AppConfig 等) 留 app 端 BookExtensions.kt 同包合并。
 *
 * 跨模块同包名同签名扩展自动合并, 消费方 import 零改动。
 * 注意: 同包名同签名扩展函数不允许在两个模块同时定义, 需从 app 端删除已下沉的扩展。
 */

fun Book.getFolderNameNoCache(): String = bookCacheFolder(name, bookUrl, origin, type)

/** 本地书判定: 实体扩展与缓存清理查询共用。 */
internal fun isLocalBook(type: Int, origin: String): Boolean =
    if (type == 0) {
        origin == BookType.localTag || origin.startsWith(BookType.webDavTag)
    } else {
        type and BookType.local > 0
    }

/** 在线书同址换源时，正文、图片、媒体和迟到的旧下载必须落在不同目录。 */
internal fun bookCacheFolder(name: String, bookUrl: String, origin: String, type: Int): String {
    val identity = if (isLocalBook(type, origin)) bookUrl else "$bookUrl\u0000$origin"
    return name.replace(AppPattern.fileNameRegex, "").take(9) + MD5Utils.md5Encode16(identity)
}

/**
 * 判断书籍是否包含指定类型位 (BookType 位掩码)。
 *
 * 原 app 端 BookExtensions.kt 中的扩展, 下沉到 shared 以支持
 * isVideo/isAudio/isRss 等扩展在 shared 中使用。
 */
fun BaseBook.isType(bookType: Int): Boolean = type and bookType > 0

val BaseBook.isVideo: Boolean
    get() = isType(BookType.video)

val BaseBook.isAudio: Boolean
    get() = isType(BookType.audio)

/** 媒体书: 内容类型是音频或视频 (在线或本地均可)。 */
val BaseBook.isMediaBook: Boolean
    get() = isAudio || isVideo

val BaseBook.isImage: Boolean
    get() = isType(BookType.image)

val BaseBook.isRss: Boolean
    get() = isType(BookType.rss)

val BaseBook.isWebFile: Boolean
    get() = isType(BookType.webFile)

val BaseBook.isUpError: Boolean
    get() = isType(BookType.updateError)

val BaseBook.isArchive: Boolean
    get() = isType(BookType.archive)

val BaseBook.isNotShelf: Boolean
    get() = isType(BookType.notShelf)

val BaseBook.isLocal: Boolean
    get() = isLocalBook(type, origin)

/**
 * 目录书: 源文件是一整个目录 (每一集是目录里的文件), 目录本身绝不随下架删除。
 */
val BaseBook.isMediaDirBook: Boolean
    get() = isType(BookType.mediaDir)

/**
 * 远端引用书: bookUrl 是 webDav:: 引用或 http(s) 地址, 源文件不在本机。
 * 移出书架只删记录, 不发远端删除。
 */
val BaseBook.isRemoteRefBook: Boolean
    get() = bookUrl.startsWith(BookType.webDavTag) || bookUrl.startsWith("http")

/**
 * 书架移出/删除时是否允许删本地源文件 (四端共用的唯一资格判据)。
 *
 * 媒体/漫画目录书的 bookUrl 是整个目录的引用, 远端引用书 (webDav:: 引用或 http 地址)
 * 的源文件不在本机: 只能删记录与应用缓存/封面, 绝不删除目录或远端条目。
 * 已下载到本机的 WebDav 副本 bookUrl 已是本地引用, 按用户勾选可删; origin 不参与判据。
 */
fun BaseBook.canDeleteLocalSourceFile(): Boolean =
    isLocal && !isRemoteRefBook && !isMediaDirBook

/**
 * 源文件在 WebDav 远端的视频书 (不落本地文件, 一集就是远端那个文件)。
 *
 * 这类书不能当“本地文件”处理: 刷新不拉文件、详情页不下载。
 * 移出书架是否可删源文件不看本标记, 按 bookUrl 资格判据 ([canDeleteLocalSourceFile])。
 */
val BaseBook.isRemoteVideo: Boolean
    get() = isVideo && origin.startsWith(BookType.webDavTag)

val BaseBook.isLocalTxt: Boolean
    get() = isLocal && originName.endsWith(".txt", true)

val BaseBook.isEpub: Boolean
    get() = isLocal && originName.endsWith(".epub", true)

val BaseBook.isPdf: Boolean
    get() = isLocal && originName.endsWith(".pdf", true)

val BaseBook.isOnLineTxt: Boolean
    get() = !isLocal && isType(BookType.text)

val BaseBook.archiveName: String
    get() {
        if (!isArchive) throw io.legado.app.exception.NoStackTraceException("Book is not deCompressed from archive")
        // local_book::archive.rar
        // webDav::https://...../archive.rar
        // 自定义服务器时来源串末尾还带 ,{"serverID":N} 属性尾巴: 不剔掉算出的包名与磁盘文件名
        // 不符, 本地副本永远找不到 (与 BookDao.getBookByFile 的判据同一套剔除规则)
        return CustomUrl(origin.substringAfter("::")).getUrl().substringAfterLast("/")
    }

fun BaseBook.getRemoteUrl(): String? {
    if (origin.startsWith(BookType.webDavTag)) {
        return origin.substring(BookType.webDavTag.length)
    }
    return null
}

/**
 * WebDav 书/文件引用 → 可交给播放器的 http 直链 + 认证头。
 *
 * 视频书不落本地文件: 章节地址就是 WebDav 引用 (`webDav::` + 路径 + serverID 属性),
 * 播放前需在这里换成播放器能直连的地址与凭据。凭据按引用里的 serverID 现场取
 * (默认坚果云没有 serverID), 不写进书籍记录。
 *
 * @return 直链 + 请求头; 非 WebDav 引用、服务器已不存在或未配置凭据时为 null
 */
suspend fun resolveWebDavPlayable(originUrl: String): Pair<String, Map<String, String>>? {
    if (!originUrl.startsWith(BookType.webDavTag)) return null
    val path = originUrl.substring(BookType.webDavTag.length)
    val serverId = (CustomUrl(path).getAttr()["serverID"] as? Number)?.toLong()
    val authorization = if (serverId != null) {
        withContext(IoDispatcher) {
            AppDbProviders.get().serverDao.get(serverId)?.getWebDavConfig()
        }?.let { Authorization(it) }
    } else {
        // 默认服务器: 进程级缓存可能因启动那次认证失败而为空, 按需补一次
        // (与 exportWebDav / syncBookProgressOnStartup 同一写法: 取消要重抛, 不得吞掉)
        if (AppWebDavShared.authorization == null) {
            ignoreError { AppWebDavShared.upConfig() }
            currentCoroutineContext().ensureActive()
        }
        AppWebDavShared.authorization
    } ?: return null
    val httpUrl = WebDav(path, authorization).httpUrl ?: return null
    return httpUrl to mapOf(authorization.name to authorization.data)
}

fun BaseBook.setType(vararg types: Int) {
    type = 0
    addType(*types)
}

fun BaseBook.addType(vararg types: Int) {
    types.forEach {
        type = type or it
    }
}

fun BaseBook.removeType(vararg types: Int) {
    types.forEach {
        type = type and it.inv()
    }
}

fun BaseBook.removeAllBookType() {
    removeType(BookType.allBookType)
}

fun BaseBook.clearType() {
    type = 0
}

fun BaseBook.upType() {
    if (type < 8) {
        type = when (type) {
            BookSourceType.video -> BookType.video
            BookSourceType.image -> BookType.image
            BookSourceType.audio -> BookType.audio
            BookSourceType.file -> BookType.webFile
            else -> BookType.text
        }
        if (origin == BookType.localTag || origin.startsWith(BookType.webDavTag)) {
            type = type or BookType.local
        }
    }
}

/**
 * 释放详情页/目录页 HTML 缓存字段。
 *
 * 搜索结果合并后, 短暂保留的原始 HTML 已无用, 置 null 让 GC 回收。
 * 原实现位于 app 端 BookExtensions.kt, 现下沉到 shared 供 SearchModel (shared) 调用。
 */
fun BaseBook.releaseHtmlData() {
    infoHtml = null
    tocHtml = null
}

/**
 * 书籍主键字符串 (origin + bookUrl), 用作 tocMap / bookMap 等 cache key。
 *
 * 原实现位于 app 端 BookExtensions.kt: `fun BaseBook.primaryStr(): String = origin + bookUrl`。
 * 下沉到 shared 供 [io.legado.app.ui.book.changesource.ChangeBookSourceViewModelShared] 使用,
 * 跨模块同包名同签名扩展自动合并, app 端调用方 import 零改动
 * (app 端 BookExtensions.kt 中同名扩展需删除以避免重复定义)。
 *
 * 注意与 [io.legado.app.data.entities.BookChapter.primaryStr] 区分:
 * - BaseBook.primaryStr() = `origin + bookUrl` (Book / SearchBook 用)
 * - BookChapter.primaryStr() = `bookUrl + url` (章节用, 成员方法)
 */
fun BaseBook.primaryStr(): String {
    return origin + bookUrl
}

/**
 * 上架/下架统一核心 (四端共用, 避免各端维护多份拷贝)。
 *
 * 对照原 app 端 [io.legado.app.base.BaseReadViewModel.addToBookshelf] → `Book.save()`
 * 与 `delBook` 的 DB 部分, 从桌面/iOS/鸿蒙的 toggleBookshelf 实现提炼下沉:
 * - 下架: 删章节 + 删书 (desktop/iOS/ohos 原有行为)
 * - 上架: 合并同名书阅读进度 + 去 notShelf 标记后按 bookUrl 存在性 update/insert
 *   (对照原 addToBookshelf; 去 notShelf 不可省略, 否则书架查询与发现页绿点会过滤掉该书)
 *
 * 事务与归属: 整个目录写与 [BookSessionStore.withCatalogWrite] 同锁, 库内一次事务提交;
 * 下架只在库中仍是同一书址、同一来源且同一种在架状态的行上删记录/章节 —— 临时书清理
 * 因此不会误删正式记录, 也不会删异源记录。上架仍在同一事务内做同名进度合并与远端视频
 * 同名冲突检查。目录事务提交后、writer 外才通知 [BookSessionStore.shelfChanged]。
 *
 * 平台专属行为 (删除确认弹窗 / 本地文件删除 / 缓存清理) 由各端在调用前后自行处理。
 *
 * @return null = 下架成功 (书已从书架删除); true = 上架成功; false = 操作失败
 */
suspend fun Book.toggleBookshelfCore(
    inBookshelf: Boolean,
    chapters: List<BookChapter>? = null,
): Boolean? {
    val appDb = AppDbProviders.get()
    var removed: Book? = null
    var added: Pair<Book, List<BookChapter>?>? = null
    val result = BookSessionStore.withCatalogWrite(bookUrl) {
        if (inBookshelf) {
            val latest = appDb.runInTransactionSuspending {
                val current = appDb.bookDao.getBook(bookUrl)
                    ?: return@runInTransactionSuspending this@toggleBookshelfCore.takeIf { it.isNotShelf }
                if (current.origin != origin || current.isNotShelf != isNotShelf) {
                    return@runInTransactionSuspending null
                }
                appDb.bookChapterDao.delByBook(bookUrl)
                appDb.bookDao.delete(current)
                current
            } ?: return@withCatalogWrite false
            removed = latest
            null
        } else {
            val merged = appDb.runInTransactionSuspending {
                // 冲突判定必须早于任何状态/进度/写库副作用 (对齐原版 addToBookshelf 的顺序)
                requireNoConflictingShelfBook()
                val stored = appDb.bookDao.getBook(bookUrl)
                check(stored == null || stored.origin == origin) { "同书址已属于另一来源" }
                val current = BookSessionStore.find(sessionKey)?.state?.value
                val candidate = (stored?.takeUnless { it.isNotShelf } ?: current?.book ?: this@toggleBookshelfCore)
                    .sessionCopy().apply { group = this@toggleBookshelfCore.group }
                appDb.bookDao.getBook(name, author)?.takeIf { it.bookUrl != bookUrl }?.let {
                    candidate.durChapterIndex = it.durChapterIndex
                    candidate.durChapterPos = it.durChapterPos
                    candidate.durChapterTitle = it.durChapterTitle
                }
                candidate.removeType(BookType.notShelf)
                if (stored != null) appDb.bookDao.update(candidate)
                else appDb.bookDao.insert(candidate)
                val full = current?.chapters?.takeIf { it.isNotEmpty() } ?: chapters
                full?.takeIf { it.isNotEmpty() && (stored == null || stored.isNotShelf) }?.let {
                    appDb.bookChapterDao.delByBook(bookUrl)
                    appDb.bookChapterDao.insert(*it.toTypedArray())
                }
                candidate to full
            }
            added = merged
            true
        }
    }
    if (inBookshelf) {
        removed?.takeIf { !it.isNotShelf }?.let { book ->
            CacheBookShared.stopFor(book.sessionKey)
            BookSessionStore.shelfChanged(book, null, false)
        }
    } else if (result == true) {
        val (saved, full) = checkNotNull(added)
        copyProgressFrom(saved)
        removeType(BookType.notShelf)
        BookSessionStore.shelfChanged(saved, full, true)
    }
    return result
}

/**
 * 远程 WebDav 文件视频入架前的唯一性检查: 同名同作者已属于另一个来源时拒绝入架。
 *
 * books 表对 (name, author) 唯一, 写入会顶掉另一来源的同名行; 视频没有作者,
 * 两个不同来源的同名视频因此会互相覆盖, 这里如实拒绝而不是替换。
 *
 * 只限这类视频: 网络视频沿用原版的同名合并进度/替换行为。
 */
@Throws(
    io.legado.app.exception.NoStackTraceException::class,
    CancellationException::class,
)
suspend fun Book.requireNoConflictingShelfBook() {
    if (!isRemoteVideo) return
    val existing = AppDbProviders.get().bookDao.getBook(name, author) ?: return
    if (existing.bookUrl == bookUrl) return
    throw io.legado.app.exception.NoStackTraceException(
        "书架已有同名同作者的另一来源视频, 不能同时上架"
    )
}

/**
 * 静默删除书籍核心 (四端共用): 删章节 + 删书 + 标记 notShelf, 本地书按需删源文件。
 *
 * 对照 app 端 [io.legado.app.base.BaseReadViewModel.delBook] 与 `Book.delete()`: 不弹确认框,
 * 供未入架临时书清理 (目录页返回未选章节) 与确认后的下架共用。
 * 应用缓存/封面由统一删除入口一并清理, 源文件按需删除。
 *
 * 正式记录/章节只在库中仍是同书址、同来源的在架行时由 [toggleBookshelfCore] 删除;
 * 临时书清理最多删同书址同来源的临时残留行, 不删正式记录, 也不删异源记录,
 * 普通临时书可以没有库行。来源或归属已改变时，记录、缓存与原件都不动。
 *
 * 本地书源文件删不掉时抛 [LocalBookSourceFileDeleteException], 供调用方如实提示。
 * 是否删源文件按 [canDeleteLocalSourceFile] 与勾选判定: 远端 bookUrl 只清应用缓存/封面,
 * 不发远端删除; 本地 bookUrl (含已下载的 WebDav 副本) 尊重用户勾选。
 */
suspend fun Book.delBookCore(deleteOriginal: Boolean = false) {
    if (toggleBookshelfCore(inBookshelf = true) == false) {
        if (isNotShelf && !deleteOriginal) return
        error("书籍已移除或归属已改变")
    }
    // 对照 Book.delete(): 删库后内存对象要标记回临时书
    addType(BookType.notShelf)
    if (!isLocal) return
    // 库里的记录已删: 路径记忆只关缓存, 不碰文件 (与书架删除同一口径)
    LocalBookLocators.get().removeLocalPathCache(this)
    try {
        FileBook.deleteBook(this, deleteOriginal && canDeleteLocalSourceFile())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // 访问器的删除失败只有源文件一种 (缓存与封面在它内部尽力而为), 包成专门类型供调用方如实提示
        throw LocalBookSourceFileDeleteException(e.message.orEmpty(), e)
    }
}

/**
 * 同名同作者判断 (原 app 端 BookExtensions.kt, 纯逻辑下沉)。
 */
fun BaseBook.isSameNameAuthor(other: Any?): Boolean {
    if (other is BaseBook) {
        return name == other.name && author == other.author
    }
    return false
}

/**
 * 是否包含指定变量 (variableMap + RuleBigDataProviders 大变量存储)。
 * 原 app 端 BookExtensions.kt, 依赖均已下沉 commonMain, 整体下沉。
 */
fun Book.hasVariable(key: String): Boolean {
    return variableMap.contains(key)
        || RuleBigDataProviders.impl?.hasBookVariable(bookUrl, key) == true
}

/**
 * 将当前书籍的阅读进度/分组/自定义信息迁移到 newBook (纯字段操作)。
 * 原 app 端 BookExtensions.kt, 依赖 encodeStringMap/hasVariable 均在 commonMain, 整体下沉。
 */
fun Book.updateTo(newBook: Book): Book {
    newBook.durChapterIndex = durChapterIndex
    newBook.durChapterTitle = durChapterTitle
    newBook.durChapterPos = durChapterPos
    newBook.durChapterTime = durChapterTime
    newBook.group = group
    newBook.pinned = pinned
    newBook.customCoverUrl = customCoverUrl
    newBook.customIntro = customIntro
    newBook.customTag = customTag
    newBook.canUpdate = canUpdate
    newBook.readConfig = readConfig
    val variableMap = variableMap.toMutableMap()
    variableMap.keys.removeAll {
        newBook.hasVariable(it)
    }
    newBook.variableMap.putAll(variableMap)
    newBook.variable = encodeStringMap(newBook.variableMap)
    return newBook
}

/** 用另一份书籍实体的最新进度覆盖当前进度字段, 供整行写入前合并 DB 当前值。 */
fun Book.copyProgressFrom(other: Book) {
    durChapterIndex = other.durChapterIndex
    durChapterPos = other.durChapterPos
    durChapterTitle = other.durChapterTitle
    durChapterTime = other.durChapterTime
    lastCheckCount = other.lastCheckCount
}

/**
 * 导出文件名 (整本, js 表达式来自 AppConfigProviders.bookExportFileName)。
 * 原 app 端 BookExtensions.kt, AppConfig → AppConfigProviders, 其余依赖均在 commonMain。
 */
fun Book.getExportFileName(suffix: String): String {
    val default = "$name 作者：${getRealAuthor()}.$suffix"
    val jsStr = AppConfigProviders.get().bookExportFileName
    if (jsStr.isBlank()) {
        return default.normalizeFileName()
    }
    val bindings = buildScriptBindings { bindings ->
        bindings["epubIndex"] = ""// 兼容老版本,修复可能存在的错误
        bindings["name"] = name
        bindings["author"] = getRealAuthor()
    }
    return kotlin.runCatching {
        JsEngines.get().eval(jsStr, bindings).toString() + "." + suffix
    }.onFailure {
        AppLog.put("导出书名规则错误,使用默认规则\n${it.message}", it)
    }.getOrDefault(default).normalizeFileName()
}

/**
 * 导出文件名 (分卷, js 表达式来自 AppConfigProviders.episodeExportFileName)。
 * 原 app 端 BookExtensions.kt, AppConfig → AppConfigProviders, 其余依赖均在 commonMain。
 */
fun Book.getExportFileName(
    suffix: String,
    epubIndex: Int,
    jsStr: String? = AppConfigProviders.get().episodeExportFileName
): String {
    // 默认规则
    val default = "$name 作者：${getRealAuthor()} [${epubIndex}].$suffix"
    if (jsStr.isNullOrBlank()) {
        return default
    }
    val bindings = buildScriptBindings { bindings ->
        bindings["name"] = name
        bindings["author"] = getRealAuthor()
        bindings["epubIndex"] = epubIndex
    }
    return kotlin.runCatching {
        JsEngines.get().eval(jsStr, bindings).toString() + "." + suffix
    }.onFailure {
        AppLog.put("导出书名规则错误,使用默认规则\n${it.message}", it)
    }.getOrDefault(default).normalizeFileName()
}

/**
 * 校验导出文件名 js 表达式是否可执行。
 * 原 app 端 BookExtensions.kt, 依赖 JsEngines/buildScriptBindings 均在 commonMain, 整体下沉。
 */
fun tryParesExportFileName(jsStr: String): Boolean {
    val bindings = buildScriptBindings { bindings ->
        bindings["name"] = "name"
        bindings["author"] = "author"
        bindings["epubIndex"] = "epubIndex"
    }
    return runCatching {
        JsEngines.get().eval(jsStr, bindings)
        true
    }.getOrDefault(false)
}
