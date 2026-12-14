package io.legado.app.ui.root

import io.legado.app.constant.SourceType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isRss
import io.legado.app.help.book.isVideo
import io.legado.app.ui.book.searchContent.SearchResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Transient
import kotlinx.serialization.Serializable

/** 应用内唯一类型化路由参数。平台入口不得再平行保存页面参数。 */
@Serializable
sealed interface AppRoute {
    @Serializable
    @SerialName("main")
    data class Main(val tab: MainTab = MainTab.BOOKSHELF) : AppRoute

    @Serializable
    @SerialName("search")
    data class Search(
        val key: String? = null,
        val searchScope: String? = null,
        val submit: Boolean = true,
    ) : AppRoute

    @Serializable
    @SerialName("book_info")
    data class BookInfo(val book: BookRef) : AppRoute

    @Serializable
    @SerialName("reader")
    data class Reader(
        val book: BookRef,
        val chapterIndex: Int? = null,
        val chapterPos: Int? = null,
        /** 详情页目录点击的章: 不持久化 (导航恢复后丢弃该次点击, 按路由书快照打开) */
        @Transient val tocSelection: ChapterSelection? = null,
    ) : AppRoute

    @Serializable
    @SerialName("book_source")
    data object BookSourceManage : AppRoute

    // 漫画插件管理 (取数走 PluginSourceDelegates 委派; 服务未注册端入口隐藏)
    @Serializable
    @SerialName("manga_extension")
    data object MangaExtension : AppRoute

    // TVBox 影视源管理 (站点以虚拟书源行进入书源体系; 服务未注册端入口隐藏)
    @Serializable
    @SerialName("tvbox")
    data object TvBox : AppRoute

    @Serializable
    @SerialName("explore_show")
    data class ExploreShow(
        val source: BookSource,
        val title: String,
        val exploreUrl: String? = null,
    ) : AppRoute

    /**
     * 发现show 外部入口 (对照 master ExploreShowActivity 冷启动直开):
     * 只带 sourceUrl/exploreUrl/exploreName extra, 书源对象未预取;
     * 查源下沉到路由内 (对照 master initData(intent): IntentData.source ?: DAO 查 sourceUrl),
     * 查源期间页面直接渲染加载态, 书架不进导航栈。
     * 应用内跳转 (已有 BookSource 对象) 走 [ExploreShow], 不查源。
     */
    @Serializable
    @SerialName("explore_show_by_url")
    data class ExploreShowByUrl(
        val sourceUrl: String,
        val title: String? = null,
        val exploreUrl: String? = null,
    ) : AppRoute

    /**
     * 单源搜索结果页 (搜索界面"按源分类"布局的二级页): 复用发现 show 界面,
     * 但数据走 [BookSource.searchUrl] 搜索规则 (isSearch=true, key=[keyword]),
     * 与 [ExploreShow] (explore 规则) 区分。
     */
    @Serializable
    @SerialName("source_search_show")
    data class SourceSearchShow(
        val source: BookSource,
        val keyword: String,
        /** 搜索页已选标签值: 随搜索请求注入, 与搜索页按源区块同条件; 无标签入口为空。 */
        val tagValues: List<String?> = emptyList(),
        /** 搜索页已选标签显示名: 仅用于界面展示 (无词时作标题), 不进入请求。 */
        val tagNames: List<String> = emptyList(),
    ) : AppRoute

    @Serializable
    @SerialName("my_config")
    data object MyConfig : AppRoute

    @Serializable
    @SerialName("remote_book")
    data object RemoteBook : AppRoute

    @Serializable
    @SerialName("replace_edit")
    data class ReplaceEdit(
        val ruleId: Long = -1L,
        val pattern: String? = null,
        val isRegex: Boolean = false,
        val scope: String? = null,
    ) : AppRoute

    // 三端合并: 书籍阅读类 (音频/视频/漫画/RSS/目录/换源/书签/书评/信息编辑)
    @Serializable
    @SerialName("audio_play")
    data class AudioPlay(
        val book: BookRef,
        val chapterIndex: Int? = null,
        val chapterPos: Int? = null,
        /** 详情页目录点击的章: 不持久化 (导航恢复后丢弃该次点击, 按路由书快照打开) */
        @Transient val tocSelection: ChapterSelection? = null,
    ) : AppRoute

    /**
     * 外部交给我们的可直接播放音频 (本地文件 / content URI): 没有书、不查书源、
     * 不拉目录、不落进度、不写书签。需要书源规则解析的网页地址不走这里。
     *
     * [url] 必须是已归一化的可播 URI (带 http/https/file/content scheme)。
     */
    @Serializable
    @SerialName("audio_direct")
    data class AudioDirect(
        val url: String,
        val title: String? = null,
    ) : AppRoute {
        /** 标题栏显示名: 显式标题优先, 否则取地址末段 (先切掉 fragment/query)。 */
        val displayTitle: String
            get() = title?.takeIf { it.isNotBlank() }
                ?: url.substringBefore('#').substringBefore('?')
                    .substringAfterLast('/').substringAfterLast('\\')
                    .takeIf { it.isNotBlank() }
                ?: url
    }

    @Serializable
    @SerialName("video_play")
    data class VideoPlay(
        val target: VideoPlayTarget? = null,
        /**
         * 旧快照字段: origin/master 及更早的版本只写 `book`。已发布版本的 saveable state
         * (Android 进程被杀重建 / 窗口恢复) 恢复时会走到这里，只用于读出，新快照不再写出。
         * 不能把它当“可选就完事”: 缺字段会让整份快照解码抛 MissingFieldException，所以这里
         * 必须能容纳旧形态，否则更新后回到前台整个导航栈会弹回书架。
         *
         * 旧形态恒为“由书进入” → 等价于 [VideoPlayTarget.FromBook] (见 [playTarget])。
         */
        @SerialName("book")
        val legacyBook: BookRef? = null,
        val chapterIndex: Int? = null,
        val chapterPos: Int? = null,
        /**
         * 首次打开小窗意图: openVideoPlayer JS 直投为 true 时宿主进现有系统小窗
         * (desktop 忽略小窗意图, 普通现有窗口播放)。
         */
        val isFloat: Boolean = false,
        /** 详情页目录点击的章: 不持久化 (导航恢复后丢弃该次点击, 按路由书快照打开) */
        @Transient val tocSelection: ChapterSelection? = null,
    ) : AppRoute {
        init {
            // 两个字段都没有 = 快照被写坏/伪造 (本项目两个 writer 都必带 target)。
            // 在解码期就抛, 让 decodeSnapshot 的 runCatching 接住并回落初始路由,
            // 而不是等到渲染时在 [playTarget] 里抛——那会是进页即崩
            require(target != null || legacyBook != null) { "video_play 快照既无 target 也无 book" }
        }

        /**
         * 归一后的播放目标: 新快照走 [target], 旧快照 (只有 [legacyBook]) 等价于
         * [VideoPlayTarget.FromBook]。非空由上面的 init 保证。
         */
        val playTarget: VideoPlayTarget
            get() = target ?: VideoPlayTarget.FromBook(legacyBook!!)

        /**
         * 由书进入时的书籍引用; 外部直投 ([VideoPlayTarget.Direct]) 没有书, 返回 null。
         *
         * 转场身份等"需要书"的逻辑读到 null 即自然不参与 (外部播放器不是书卡片)。
         */
        val book: BookRef? get() = (playTarget as? VideoPlayTarget.FromBook)?.book

        companion object {
            /**
             * 书籍入口的既有构造形态 (等价于 [VideoPlay] + [VideoPlayTarget.FromBook]):
             * 阅读类分流 ([BookRef.toReadRoute]) 与详情页/搜索/发现等 8 处入口都只有一本
             * 书, 不该在调用点重复包一层 FromBook。
             */
            operator fun invoke(
                book: BookRef,
                chapterIndex: Int? = null,
                chapterPos: Int? = null,
                tocSelection: ChapterSelection? = null,
            ): VideoPlay = VideoPlay(
                target = VideoPlayTarget.FromBook(book),
                chapterIndex = chapterIndex,
                chapterPos = chapterPos,
                tocSelection = tocSelection,
            )
        }
    }

    @Serializable
    @SerialName("manga_reader")
    data class MangaReader(
        val book: BookRef,
        val chapterIndex: Int? = null,
        val chapterPos: Int? = null,
        /** 详情页目录点击的章: 不持久化 (导航恢复后丢弃该次点击, 按路由书快照打开) */
        @Transient val tocSelection: ChapterSelection? = null,
    ) : AppRoute

    @Serializable
    @SerialName("toc")
    data class Toc(val book: BookRef) : AppRoute

    @Serializable
    @SerialName("read_rss")
    data class ReadRss(
        val book: BookRef,
        /** 详情目录点击的章: 不持久化 (导航恢复后丢弃该次点击, 按路由书快照打开) */
        @Transient val tocSelection: ChapterSelection? = null,
    ) : AppRoute

    @Serializable
    @SerialName("book_info_edit")
    data class BookInfoEdit(val book: BookRef) : AppRoute

    @Serializable
    @SerialName("bookmark")
    data class Bookmark(val book: BookRef? = null) : AppRoute

    // 段评/书评列表页 (发布入口为弹窗形态 ReviewPostDialogHost, 对照原版 ReviewPostActivity)
    @Serializable
    @SerialName("review_list")
    data class ReviewList(val book: BookRef) : AppRoute

    // 三端合并: 书源/规则编辑类 (仅传稳定 ID/URL)
    @Serializable
    @SerialName("book_source_edit")
    data class BookSourceEdit(val sourceUrl: String) : AppRoute

    @Serializable
    @SerialName("book_source_debug")
    data class BookSourceDebug(val sourceUrl: String) : AppRoute

    @Serializable
    @SerialName("replace_rule")
    data object ReplaceRule : AppRoute

    @Serializable
    @SerialName("dict_rule")
    data object DictRule : AppRoute

    @Serializable
    @SerialName("txt_toc_rule")
    data object TxtTocRule : AppRoute

    @Serializable
    @SerialName("source_filter_rule")
    data object SourceFilterRule : AppRoute

    // 关键词高亮管理 (规则默认作用范围 = 本书, 故带上阅读页当前书)
    @Serializable
    @SerialName("keyword_highlight")
    data class KeywordHighlight(val book: BookRef? = null) : AppRoute

    @Serializable
    @SerialName("rule_sub")
    data object RuleSub : AppRoute

    /**
     * 弹窗预览: 逐个列出全部对话框/弹层形制并就地弹出, 供改界面时逐项对照。
     *
     * 纯调试页面, 无业务语义: 入口只在桌面端「我的」页提供 (其余端不传回调, 条目不渲染)。
     * 页面内所有弹窗读写的都是数据副本 (桌面端入口会先把真实数据只读复制到独立数据根再重启进入),
     * 不影响正式数据。
     */
    @Serializable
    @SerialName("dialog_preview")
    data object DialogPreview : AppRoute

    // 三端合并: 书架/搜索/导入类
    @Serializable
    @SerialName("bookshelf_manage")
    data class BookshelfManage(val groupId: Long = -1L) : AppRoute

    @Serializable
    @SerialName("search_content")
    data class SearchContent(
        val index: Int = 0,
        val word: String? = null,
        val initialResults: List<SearchResult>? = null,
        // 当前书籍 (阅读页全文搜索入口传入; 修复: SearchContent 页面 book 曾依赖
        // IntentData.book 全局槽, 路由跳转未设置 → book 恒 null → 只跳界面不搜索, 2026-08-06)
        val book: BookRef? = null,
    ) : AppRoute

    @Serializable
    @SerialName("import_book")
    data object ImportBook : AppRoute

    // 三端合并: 配置类 (MY 子项)
    @Serializable
    @SerialName("about")
    data object About : AppRoute

    @Serializable
    @SerialName("read_record")
    data object ReadRecord : AppRoute

    // 书源工具箱: 请求特殊格式 URL + 按阶段绑定书源环境跑规则/JS, 编写书源的调试工作台
    @Serializable
    @SerialName("source_toolbox")
    data object SourceToolbox : AppRoute

    @Serializable
    @SerialName("backup_config")
    data object BackupConfig : AppRoute

    @Serializable
    @SerialName("other_config")
    data object OtherConfig : AppRoute

    @Serializable
    @SerialName("theme_config")
    data object ThemeConfig : AppRoute

    @Serializable
    @SerialName("cover_config")
    data object CoverConfig : AppRoute

    @Serializable
    @SerialName("welcome_config")
    data object WelcomeConfig : AppRoute

    // 三端合并: 工具类 (WebView/登录/JS/关联)
    // 字段对应原 app 端 WebViewActivity 的 intent extras:
    // title/sourceName/sourceKey/sourceType (initData 取书源 headerMap 用),
    // saveResult/refetchAfterSuccess (原 sourceVerificationEnable/refetchAfterSuccess, 验证回传用),
    // isLogin (原登录模式: 回传 cookie 到书源)。
    @Serializable
    @SerialName("web_view")
    data class WebView(
        val url: String,
        val title: String = "",
        val sourceName: String = "",
        val sourceKey: String = "",
        val sourceType: Int = SourceType.book,
        val isLogin: Boolean = false,
        val saveResult: Boolean = false,
        val refetchAfterSuccess: Boolean = true,
    ) : AppRoute

}

/**
 * 视频播放页的播放目标 (对照 [AppRoute.VideoPlay])。
 *
 * - [FromBook]: 书源体系内的视频书 —— 必须有书 + 书源 + 章节目录, 装载链走
 *   [io.legado.app.help.book.BookChapterLoader] (原路径, 行为零变化)。
 * - [Direct]: 外部交给我们的**已经可播的地址** (直链 / 本地文件 / content URI) ——
 *   没有书、不查书源、不拉目录、不落进度、不写书签, 页面按"最小播放器"渲染。
 *   需要书源规则解析的网页地址不走这里 (那条路必须先进书, 见
 *   [io.legado.app.ui.association.SchemeImportOps.resolveRoute])。
 */
@Serializable
sealed interface VideoPlayTarget {

    @Serializable
    @SerialName("book")
    data class FromBook(val book: BookRef) : VideoPlayTarget

    @Serializable
    @SerialName("direct")
    data class Direct(
        /** 已归一化的可播地址 (带 scheme: http/https/file/content) */
        val url: String,
        /** 起播请求头 (Referer/Cookie/UA 等), 由四端渲染层带给播放器 */
        val headers: Map<String, String> = emptyMap(),
        /** 外部给的显示标题 (文件名/分享文案), 空则从 [url] 推导 */
        val title: String? = null,
        /**
         * 资源格式 MIME 线索, 供播放器选媒体源 (无后缀地址的格式依据), 未提供为 null。
         * 来源可为外部投递声明或对真实文件类型的确认, 不保证是投递原串 (平台可能归一)。
         */
        val mime: String? = null,
    ) : VideoPlayTarget {
        /** 标题栏显示名: 显式标题优先, 否则取地址末段 (先切掉 fragment/query) */
        val displayTitle: String
            get() = title?.takeIf { it.isNotBlank() }
                ?: url.substringBefore('#').substringBefore('?')
                    .substringAfterLast('/').substringAfterLast('\\')
                    .takeIf { it.isNotBlank() }
                ?: url
    }
}

@Serializable
enum class MainTab { HOME, BOOKSHELF, DISCOVERY, MY }

/**
 * 路由只持有可序列化业务快照，不持有 Activity、UIViewController 或平台文件句柄。
 * SearchBook 与 Book 均已位于 commonMain 且可序列化。
 */
@Serializable
sealed interface BookRef {
    val bookUrl: String

    @Serializable
    @SerialName("book")
    data class Stored(val value: Book) : BookRef {
        override val bookUrl: String get() = value.bookUrl
    }

    @Serializable
    @SerialName("search_book")
    data class Search(val value: SearchBook) : BookRef {
        override val bookUrl: String get() = value.bookUrl
    }
}

/**
 * 书籍来源标识: 内容身份 = 书址 + 来源 (单页导航/换内容判定用)。
 *
 * 搜索书与书架行都取自身 origin; 不从 Book 的可变字段反推。
 */
val BookRef.originKey: String
    get() = when (this) {
        is BookRef.Stored -> value.origin
        is BookRef.Search -> value.origin
    }

/** 内容身份 (书): 书址 + 来源。两个不可变值, 由路由快照拍下后冻结。 */
@Serializable
data class BookContentKey(val bookUrl: String, val origin: String)

/**
 * 目录选篇的点击受理项: 书键 + 点击时冻结的章址 + 章内位置。
 *
 * 只作本次点击的瞬态 (路由上 @Transient, 不随导航快照持久化): 目标页必须先在目标
 * 会话的完整目录里按 [chapterUrl] 定位, 已知章址不存在即拒绝该次选择, 不回退旧序号;
 * 首次进入/换书不得沿用旧目录。
 */
data class ChapterSelection(
    val bookKey: BookContentKey,
    val chapterUrl: String,
    val position: Int,
)

val BookRef.contentKey: BookContentKey get() = BookContentKey(bookUrl, originKey)

/**
 * Book → 路由可序列化快照。
 *
 * # 拷贝契约 (2026-08: 去掉内部 copy)
 * `toRouteRef`/`asBook` 不再拷贝, 直接共享调用方对象:
 * - **DB-flow 边界必须显式 `copy()`**: 书架列表/搜索页"书架"区块等来自
 *   `bookDao.observeAll()` flow 的实体, 进入路由前需 `book.copy().toRouteRef()`
 *   (否则路由与 flow 实体别名, DB 流无法正确捕捉修改)。
 * - **瞬态书直接共享**: 搜索结果/发现/深链抓取等一次性对象无别名风险, 零拷贝。
 */
fun Book.toRouteRef(): BookRef = BookRef.Stored(this)
fun SearchBook.toRouteRef(): BookRef = BookRef.Search(this)

// 按 app 端 startActivityForBook 逻辑分流阅读类路由 (Audio/Video/Manga/Rss/Reader)
fun Book.toReadRoute(): AppRoute = toRouteRef().toReadRoute()

// 由 BookRef 构造阅读类路由, 保留 chapterIndex/chapterPos (供 OpenBook/OpenReader 外部启动定位章节)
// 与 tocSelection (详情页目录点击, 不持久化, 进度写入归目标页)
fun BookRef.toReadRoute(
    chapterIndex: Int? = null,
    chapterPos: Int? = null,
    tocSelection: ChapterSelection? = null,
): AppRoute {
    val book = asBook()
    return when {
        book.isAudio -> AppRoute.AudioPlay(
            this, chapterIndex, chapterPos, tocSelection,
        )
        book.isVideo -> AppRoute.VideoPlay(
            this, chapterIndex, chapterPos, tocSelection,
        )
        book.isImage -> AppRoute.MangaReader(
            this, chapterIndex, chapterPos, tocSelection,
        )
        book.isRss -> AppRoute.ReadRss(this, tocSelection)
        else -> AppRoute.Reader(
            this, chapterIndex, chapterPos, tocSelection,
        )
    }
}

/** 路由自带的书籍恢复引用 (无书页面为 null)。 */
internal val AppRoute.restoreBookRef: BookRef?
    get() = when (this) {
        is AppRoute.BookInfo -> book
        is AppRoute.Reader -> book
        is AppRoute.AudioPlay -> book
        is AppRoute.VideoPlay -> when (val t = playTarget) {
            is VideoPlayTarget.FromBook -> t.book
            is VideoPlayTarget.Direct -> null
        }
        is AppRoute.MangaReader -> book
        is AppRoute.Toc -> book
        is AppRoute.ReadRss -> book
        is AppRoute.BookInfoEdit -> book
        is AppRoute.Bookmark -> book
        is AppRoute.ReviewList -> book
        is AppRoute.SearchContent -> book
        is AppRoute.KeywordHighlight -> book
        else -> null
    }

/**
 * 用 [ref] 替换路由的书籍恢复引用 (只供冷恢复快照使用); 已消费的瞬态选篇
 * ([tocSelection]) 一并丢弃。页面身份/转场 token 与普通定位 (chapterIndex/chapterPos) 不变。
 */
internal fun AppRoute.withRestoreBookRef(ref: BookRef): AppRoute = when (this) {
    is AppRoute.BookInfo -> copy(book = ref)
    is AppRoute.Reader -> copy(book = ref, tocSelection = null)
    is AppRoute.AudioPlay -> copy(book = ref, tocSelection = null)
    is AppRoute.VideoPlay -> when (target) {
        is VideoPlayTarget.FromBook -> copy(target = VideoPlayTarget.FromBook(ref), tocSelection = null)
        // 旧快照只写 legacyBook: 保持旧形态, 只替换书引用
        null -> copy(legacyBook = ref, tocSelection = null)
        is VideoPlayTarget.Direct -> this
    }
    is AppRoute.MangaReader -> copy(book = ref, tocSelection = null)
    is AppRoute.Toc -> copy(book = ref)
    is AppRoute.ReadRss -> copy(book = ref, tocSelection = null)
    is AppRoute.BookInfoEdit -> copy(book = ref)
    is AppRoute.Bookmark -> copy(book = ref)
    is AppRoute.ReviewList -> copy(book = ref)
    is AppRoute.SearchContent -> copy(book = ref)
    is AppRoute.KeywordHighlight -> copy(book = ref)
    else -> this
}

fun BookRef.asBook(): Book = when (this) {
    is BookRef.Stored -> value
    is BookRef.Search -> value.toBook()
}
