package io.legado.app.ui.book.read

/*
 * 下沉自 app 端 `ReadMenu.kt`（12 个 @Composable + enums + TopMenuState + 缓动函数）。
 * app 端 `ReadMenu` 状态持有类保留（深度依赖 Activity/lifecycleScope/alert/Intent 等
 * Android 专属 API，属 L3 不可下沉），实现 shared 端 [ReadMenuState] 接口作为薄壳。
 *
 * # 资源访问替换
 *
 * - `stringResource(R.string.xxx)` → `stringResource(Res.string.xxx)` (key-based, 跨平台)
 * - `painterResource(R.drawable.xxx)` → `rememberPainter("xxx")` (key-based, 跨平台)
 * - `colorResource(R.color.xxx)` → `rememberColor("xxx")` (key-based, 跨平台)
 *
 * # ResourceProvider key 需求清单
 *
 * ## Painter (drawable, 新增)
 * - ic_exchange (换源) / ic_refresh_black_24dp (刷新) / ic_download_line (离线缓存)
 * - ic_translate (设置编码)
 * - ic_auto_page (自动翻页) / ic_auto_page_stop (停止自动翻页)
 * - ic_find_replace (替换规则)
 * - ic_daytime (日间主题) / ic_brightness (夜间主题)
 * - ic_toc (目录) / ic_read_aloud (朗读)
 * - ic_interface_setting (界面设置) / ic_settings (设置)
 *   (ic_arrow_back / ic_search / ic_more_vert 已存在于 ResourceProvider.jvm.kt)
 *
 * ## String (strings.xml, 新增)
 * - change_origin, chapter_change_source, book_change_source
 * - refresh, menu_refresh_dur, menu_refresh_after, menu_refresh_all
 * - offline_cache, set_charset, bookmark_add, edit_content
 * - sync_book_progress_t, simulated_reading
 * - replace_rule_title, same_title_removed, re_segment, review
 * - del_ruby_tag, del_h_tag, image_style, update_toc
 * - open_fun, use_browser_open, search_content
 * - auto_next_page_stop, auto_next_page, dark_theme
 * - previous_chapter, next_chapter, read_aloud
 * - interface_setting, setting
 * - chapter_pay, set_source_variable, set_book_variable
 * - edit_book_source, disable_book_source
 *   (book_source / more_menu / login / help / log / chapter_list / txt_toc_rule 已存在)
 *
 * ## Color (colors.xml, 新增)
 * - divider (eInk 模式下顶/底栏分隔线)
 *
 * # 复用已下沉的 shared 组件
 *
 * - ReadLayoutConfigScreen / BgTextConfigScreen / EffectiveReplacesDialog
 *   均为下沉的配置对话框 Composable，由 app 端 DialogFragment 薄壳包装。
 *   本文件的 ReadMenu 顶/底栏 clickFont/clickSetting/clickReplaceRule 等回调
 *   通过 [ReadMenuState] 桥接到 app 端 ReadBookActivity，由其 showDialogFragment
 *   展示对应 Dialog 薄壳，不在此重复实现配置 UI。
 */

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.Bookmark
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isLocalTxt
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.HelpVersion
import io.legado.app.help.config.LocalConfigKeys
import io.legado.app.help.config.LocalConfigProviders
import io.legado.app.help.config.LocalConfigShared
import io.legado.app.help.config.ThemeConfigProviders
import io.legado.app.help.config.currentEInkMode
import io.legado.app.help.config.currentNightTheme
import io.legado.app.help.showSourceLogin
import io.legado.app.help.toast.Toasters
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.book.manage.discardUnshelvedAndExit
import io.legado.app.ui.book.manage.exitRoute
import io.legado.app.ui.compose.component.AppDropdownMenu
import io.legado.app.ui.compose.component.AppMenuCheckbox
import io.legado.app.ui.compose.component.AppSlider
import io.legado.app.ui.compose.component.blockInputWhile
import io.legado.app.ui.compose.component.listItemFocus
import io.legado.app.ui.compose.platform.BackLayerHandler
import io.legado.app.ui.compose.platform.platformNavigationBarPadding
import io.legado.app.ui.compose.platform.platformStatusBarPadding
import io.legado.app.ui.compose.platform.rememberColor
import io.legado.app.ui.compose.platform.rememberPainter
import io.legado.app.ui.compose.platform.rememberString
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.compose.theme.LocalEInk
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppOverlay
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.toRouteRef
import io.legado.app.utils.ColorUtils
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.dark_theme
import legado.ui.generated.resources.ic_arrow_back
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.more_menu
import legado.ui.generated.resources.next_chapter
import legado.ui.generated.resources.previous_chapter
import legado.ui.generated.resources.replace_rule_title
import legado.ui.generated.resources.search_content
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.PI
import kotlin.math.cos

/** 复刻 View 动画默认 AccelerateDecelerateInterpolator */
val AccelerateDecelerateEasing = Easing { x ->
    (cos((x + 1) * PI) / 2.0 + 0.5).toFloat()
}

/** 阅读页顶栏菜单动作(原 R.menu.book_read 及两个长按子菜单) */
enum class ReadMenuAction {
    CHANGE_SOURCE, CHAPTER_CHANGE_SOURCE, BOOK_CHANGE_SOURCE,
    REFRESH, REFRESH_DUR, REFRESH_AFTER, REFRESH_ALL,
    DOWNLOAD, TOC_REGEX, SET_CHARSET,
    ADD_BOOKMARK, EDIT_CONTENT, SYNC_PROGRESS, SIMULATED_READING,
    ENABLE_REPLACE, KEYWORD_HIGHLIGHT, SAME_TITLE_REMOVED, RE_SEGMENT, REVIEW,
    DEL_RUBY_TAG, DEL_H_TAG, IMAGE_STYLE, UPDATE_TOC, LOG, HELP,
}

/** 书源操作动作(原 book_read_source PopupMenu) */
enum class SourceAction {
    LOGIN, CHAPTER_PAY, SET_SOURCE_VARIABLE, SET_BOOK_VARIABLE, EDIT_SOURCE, DISABLE_SOURCE,
}

/** 原 R.menu.book_read 的可见/勾选状态 */
class TopMenuState {
    var onLine by mutableStateOf(false)
    var isLocalTxt by mutableStateOf(false)
    var isEpub by mutableStateOf(false)
    var enableReplaceChecked by mutableStateOf(false)
    var reSegmentChecked by mutableStateOf(false)
    var delRubyChecked by mutableStateOf(false)
    var delHChecked by mutableStateOf(false)
    var syncProgressVisible by mutableStateOf(false)
    var sameTitleRemovedChecked by mutableStateOf(false)
    var reviewVisible by mutableStateOf(false)
}

/**
 * ReadMenu 状态接口：暴露 shared Composable 所需的状态属性 + 动作回调。
 *
 * 四端共用实现是 [BaseReadMenuState]（Android/桌面/iOS/鸿蒙的菜单状态均继承它），
 * 平台专属逻辑由各端子类覆盖；shared 端 [ReadMenuOverlay] 等 Composable 仅依赖本接口，达成 KMP 解耦。
 *
 * # 设计说明
 *
 * - 接口以只读 `val` 暴露状态，[BaseReadMenuState] 用 `mutableStateOf` / `MutableTransitionState` 等持有可变状态，
 *   写入口由 `protected set` 或方法约束
 * - `fun` 为动作回调，由 [BaseReadMenuState] 统一实现，平台差异由子类覆盖对应方法
 * - `openBookInfoActivity` / `supportFinishAfterTransition` / `onTopMenuAction` 三个
 *   方法原本是 Composable 直接访问 `state.activity.xxx`，下沉后改为接口方法桥接
 */
interface ReadMenuState {
    // ---- 显隐与动画 ----
    val visibleState: MutableTransitionState<Boolean>
    val animate: Boolean
    val isVisible: Boolean
    val canShowMenu: Boolean

    /**
     * 收起菜单, [onMenuOutEnd] 在收起动画结束后执行 (对照原版 `ReadMenu.runMenuOut`)。
     * 已收起状态立即执行: 收起态触发的菜单动作等不到动画结束回调。
     */
    fun runMenuOut(onMenuOutEnd: (() -> Unit)? = null)

    // ---- 沉浸式菜单色彩 ----
    val immersive: Boolean
    val bgColor: Int
    val textColor: Int

    // ---- 顶栏 ----
    val title: String?
    val chapterName: String?
    val chapterUrl: String?
    val chapterNameVisible: Boolean
    val chapterUrlVisible: Boolean
    val sourceActionText: String
    val sourceActionVisible: Boolean
    val titleBarAdditionVisible: Boolean
    val topMenu: TopMenuState

    // ---- 底栏 ----
    val seekMax: Int
    val seekValue: Int
    val prevEnabled: Boolean
    val nextEnabled: Boolean
    val autoPage: Boolean
    val isNightTheme: Boolean

    // ---- 动画生命周期回调 ----
    fun onTransitionIdle(shown: Boolean)
    fun onBgClick()

    // ---- 顶栏动作回调 ----
    fun onChapterViewClick()
    fun onChapterViewLongClick()
    fun onOverflowOpened()
    fun sourceLoginVisible(): Boolean
    fun sourcePayVisible(): Boolean
    fun onSourceAction(action: SourceAction)

    // ---- 宿主桥接（原 state.activity.xxx）----
    fun openBookInfoActivity()
    fun supportFinishAfterTransition()
    fun onTopMenuAction(action: ReadMenuAction)

    // ---- 底栏动作回调 ----
    fun onSeekStop(progress: Int)
    fun clickSearch()
    fun clickAutoPage()
    fun clickReplaceRule()
    fun clickNightTheme()
    fun clickPre()
    fun clickNext()
    fun clickCatalog()
    fun clickReadAloud()
    fun longClickReadAloud()
    fun clickFont()
    fun clickSetting()

    /** 刷新当前章节 (顶栏刷新图标短按) */
    fun onRefresh()

    // region ReadBookEvents 订阅回调 (对照 app 端 readMenu.reset/upSeekBar + upMenuView)

    /** 重建菜单/顶栏 (对照 app 端 actionBarChange → `readMenu.reset()`)。 */
    fun reset()

    /** 更新进度条 (对照 app 端 seekBarChange → `readMenu.upSeekBar()`)。 */
    fun upSeekBar()

    /** 刷新菜单数据 (对照 app 端 menuRefresh → `upMenuView()`)。 */
    fun refresh()

    /**
     * 同步日/夜模式 (对照 app 端 RECREATE → Activity 重启后重读 `AppConfig.isNightTheme`)。
     * 菜单其余状态与主题无关，故 RECREATE 只需本方法，不必整套 [reset]。
     */
    fun upNightTheme()
    // endregion
}

/**
 * 阅读/搜索菜单色彩配置。
 * 在 E-Ink 模式下成对设置 surface（白底）与 onSurface（深色高对比前景），避免浅色背景与浅色文字组合（白底浅色字）。
 */
data class ReadMenuPalette(
    val surface: Color,
    val onSurface: Color,
    val secondaryText: Color = onSurface,
)

@Composable
fun rememberReadMenuPalette(
    immersive: Boolean,
    bgColor: Int,
    textColor: Int,
): ReadMenuPalette {
    val eInk = LocalEInk.current
    val colors = AppTheme.colors
    return remember(eInk, immersive, bgColor, textColor, colors) {
        if (eInk) {
            ReadMenuPalette(
                surface = Color.White,
                onSurface = Color(0xDE000000),
                secondaryText = Color(0x99000000),
            )
        } else {
            val surface = if (immersive) Color(bgColor) else colors.bottomBackground
            val onSurface = if (immersive) Color(textColor) else colors.primaryText
            val secondaryText = if (immersive) {
                Color(ColorUtils.withAlpha(ColorUtils.lightenColor(textColor), 0.75f))
            } else {
                onSurface
            }
            ReadMenuPalette(
                surface = surface,
                onSurface = onSurface,
                secondaryText = secondaryText,
            )
        }
    }
}

/**
 * 阅读菜单状态基类：包含各端通用的状态快照（标题/章节/进度条/顶栏勾选/夜间态）与动作分发
 * （onTopMenuAction 的 20+ 项菜单动作、onSourceAction 的 6 项书源动作、基础跳转导航）。
 *
 * 各平台子类仅需覆盖平台特异性逻辑（如沉浸色计算 menuTheme、
 * 朗读重定位监听与自动翻页控制器）。
 */
open class BaseReadMenuState(
    val navigator: AppNavigator,
    val screenModel: ReaderScreenModel,
) : ReadMenuState {

    override val visibleState = MutableTransitionState(false)
    override var animate: Boolean = true
        protected set
    override val isVisible: Boolean get() = visibleState.currentState || visibleState.targetState
    override val canShowMenu: Boolean get() = true

    override val immersive: Boolean get() = false
    override val bgColor: Int get() = 0
    override val textColor: Int get() = 0

    override var title: String? by mutableStateOf(null)
        protected set
    override var chapterName: String? by mutableStateOf(null)
        protected set
    override var chapterUrl: String? by mutableStateOf(null)
        protected set
    override var chapterNameVisible: Boolean by mutableStateOf(false)
        protected set
    override var chapterUrlVisible: Boolean by mutableStateOf(false)
        protected set
    override var sourceActionText: String by mutableStateOf("")
        protected set
    override var sourceActionVisible: Boolean by mutableStateOf(false)
        protected set
    override var titleBarAdditionVisible: Boolean by mutableStateOf(true)
        protected set
    override val topMenu: TopMenuState = TopMenuState()

    override var seekMax: Int by mutableStateOf(0)
        protected set
    override var seekValue: Int by mutableStateOf(0)
        protected set
    override var prevEnabled: Boolean by mutableStateOf(false)
        protected set
    override var nextEnabled: Boolean by mutableStateOf(false)
        protected set
    override var autoPage: Boolean by mutableStateOf(false)
    override var isNightTheme: Boolean by mutableStateOf(currentNightTheme())
        protected set

    /** 待执行的收起完成回调 (对照原版 ReadMenu.onMenuOutEnd) */
    private var onMenuOutEnd: (() -> Unit)? = null

    /** 由 ReaderRoute 绑定的统一退出回调（与系统返回键复用停自动翻页/停朗读/防重入/退出确认）。 */
    var onExitRequest: (() -> Unit)? = null

    open fun show() {
        animate = !currentEInkMode()
        refresh()
        visibleState.targetState = true
    }

    open fun hide() {
        visibleState.targetState = false
    }

    /**
     * 收起菜单, [onMenuOutEnd] 在收起动画结束后执行 (对照原版 ReadMenu.runMenuOut)。
     *
     * 已收起状态立即执行: MutableTransitionState 在 targetState 已为 false 时重复置值
     * 不触发 onTransitionIdle, 收起态触发的菜单动作拿不到回调。
     * 收起动画进行中早退, 不覆盖先前待执行的回调 (对照原版 isMenuOutAnimating 守卫)。
     */
    override fun runMenuOut(onMenuOutEnd: (() -> Unit)?) {
        if (!visibleState.isIdle && !visibleState.targetState) return
        this.onMenuOutEnd = onMenuOutEnd
        if (!visibleState.isIdle || visibleState.targetState) {
            // 入场中被打断/展开中: 反向滑出, 回调在 onTransitionIdle(false) 执行
            hide()
        } else {
            this.onMenuOutEnd = null
            onMenuOutEnd?.invoke()
        }
    }

    override fun onTransitionIdle(shown: Boolean) {
        if (shown) {
            // 首启阅读菜单帮助 (对照原版 ReadMenu.menuInListener.onAnimationEnd:
            // !LocalConfig.readMenuHelpVersionIsLast → callBack.showHelp())。
            // 原版 E-Ink 无动画分支 (runMenuIn anim=false) 也手动调 onAnimationEnd, 同一时机。
            // 版本标记由 isLastVersion 在判定时写入, 与原版同一点触发, 关闭后再开菜单不重弹
            val local = LocalConfigProviders.get()
            val isLastHelp = LocalConfigShared.isLastVersion(
                lastVersion = HelpVersion.readMenuHelp,
                versionKey = LocalConfigKeys.readMenuHelpVersion,
                firstOpenKey = LocalConfigKeys.firstReadMenu,
                getInt = local::getInt,
                getBoolean = local::getBoolean,
                putInt = local::putInt,
            )
            if (!isLastHelp) screenModel.postDialogEvent(ReaderDialogEvent.ReadMenuHelp)
            return
        }
        val onEnd = onMenuOutEnd
        onMenuOutEnd = null
        onEnd?.invoke()
    }

    override fun onBgClick() = runMenuOut()

    override fun onChapterViewClick() {
        val book = screenModel.viewModel.book.value ?: return
        if (book.isLocal) return
        val url = chapterUrl.orEmpty()
        navigator.push(
            AppRoute.WebView(
                url = url,
                sourceKey = book.origin,
                sourceName = book.originName,
            )
        )
    }

    override fun onChapterViewLongClick() = Unit

    override fun onOverflowOpened() {
        screenModel.updateSourceMenu()
    }

    override fun sourceLoginVisible(): Boolean = screenModel.sourceLoginVisible()
    override fun sourcePayVisible(): Boolean = screenModel.sourcePayVisible()

    override fun onSourceAction(action: SourceAction) {
        when (action) {
            SourceAction.LOGIN -> {
                val source = screenModel.viewModel.bookSource.value ?: return
                showSourceLogin(
                    source.getKey(),
                    source,
                    screenModel.currentBook,
                    screenModel.currentChapter,
                )
            }

            SourceAction.EDIT_SOURCE -> {
                val origin = screenModel.viewModel.book.value?.origin ?: return
                navigator.push(AppRoute.BookSourceEdit(origin), RouteResults.BOOK_SOURCE_EDIT)
            }

            SourceAction.DISABLE_SOURCE -> screenModel.viewModel.disableSource()
            SourceAction.CHAPTER_PAY -> screenModel.postDialogEvent(ReaderDialogEvent.ChapterPay)
            SourceAction.SET_SOURCE_VARIABLE -> screenModel.showSourceVariableDialog()
            SourceAction.SET_BOOK_VARIABLE -> screenModel.showBookVariableDialog()
        }
    }

    override fun openBookInfoActivity() {
        screenModel.currentBook?.let {
            navigator.push(AppRoute.BookInfo(it.toRouteRef()), RouteResults.BOOK_INFO)
        }
    }

    override fun supportFinishAfterTransition() {
        onExitRequest?.let {
            it()
            return
        }
        val book = screenModel.currentBook
        if (book == null || !book.isNotShelf) {
            exitRoute(navigator)
        } else if (AppConfigProviders.get().showAddToShelfAlert) {
            screenModel.postDialogEvent(ReaderDialogEvent.AddToShelfConfirm)
        } else {
            book.sessionCopy().discardUnshelvedAndExit(
                navigator = navigator,
                onBeforeExit = { screenModel.viewModel.clearDiscardedCurrentBook(book.bookUrl) },
            )
        }
    }

    override fun onTopMenuAction(action: ReadMenuAction) {
        when (action) {
            // 弹对话框/翻配置前先收菜单, 收起动画播完后再弹 (对照原版各菜单项的 runMenuOut 语义)
            ReadMenuAction.CHANGE_SOURCE,
            ReadMenuAction.BOOK_CHANGE_SOURCE -> {
                runMenuOut {
                    screenModel.postDialogEvent(ReaderDialogEvent.ChangeSource)
                }
            }

            ReadMenuAction.CHAPTER_CHANGE_SOURCE -> {
                runMenuOut {
                    screenModel.postDialogEvent(ReaderDialogEvent.ChangeChapterSource)
                }
            }

            ReadMenuAction.REFRESH_DUR -> screenModel.viewModel.refreshCurrentChapter()
            // 对照原版 addBookmark: 弹书签对话框, 不收菜单 (对话框盖在菜单上)
            ReadMenuAction.ADD_BOOKMARK -> {
                val book = screenModel.viewModel.book.value ?: return
                val page = screenModel.viewModel.curTextPage.value
                val bookmark = Bookmark(bookName = book.name, bookAuthor = book.author).apply {
                    chapterIndex = screenModel.viewModel.durChapterIndex.value
                    chapterPos = screenModel.viewModel.durChapterPos.value
                    chapterName = page?.title ?: screenModel.currentChapter?.title ?: ""
                    bookText = page?.text?.trim() ?: ""
                }
                screenModel.postDialogEvent(ReaderDialogEvent.AddBookmark(bookmark))
            }

            ReadMenuAction.EDIT_CONTENT -> screenModel.postDialogEvent(ReaderDialogEvent.EditContent)
            ReadMenuAction.LOG -> screenModel.postDialogEvent(ReaderDialogEvent.Log)

            ReadMenuAction.REFRESH_AFTER -> {
                val book = screenModel.viewModel.book.value ?: return
                screenModel.viewModel.refreshContentAfter(book)
            }

            ReadMenuAction.REFRESH_ALL -> screenModel.viewModel.refreshContentAll()
            ReadMenuAction.DOWNLOAD -> {
                if (screenModel.currentBook?.isNotShelf == true) {
                    Toasters.get().toast("请先把书籍加入书架")
                } else {
                    screenModel.postDialogEvent(ReaderDialogEvent.Download)
                }
            }
            ReadMenuAction.TOC_REGEX -> navigator.push(AppRoute.TxtTocRule)
            ReadMenuAction.SET_CHARSET -> screenModel.postDialogEvent(ReaderDialogEvent.SetCharset)
            ReadMenuAction.SIMULATED_READING -> {
                screenModel.postDialogEvent(ReaderDialogEvent.SimulatedReading)
            }

            ReadMenuAction.ENABLE_REPLACE -> {
                screenModel.viewModel.toggleUseReplaceRule()
                upTopMenu()
            }
            ReadMenuAction.KEYWORD_HIGHLIGHT -> navigator.push(
                AppRoute.KeywordHighlight(book = screenModel.viewModel.book.value?.toRouteRef())
            )
            ReadMenuAction.SAME_TITLE_REMOVED -> screenModel.viewModel.reverseRemoveSameTitle()
            ReadMenuAction.RE_SEGMENT -> {
                screenModel.viewModel.toggleReSegment()
                upTopMenu()
            }
            ReadMenuAction.IMAGE_STYLE -> screenModel.postDialogEvent(ReaderDialogEvent.ImageStyle)
            ReadMenuAction.UPDATE_TOC -> screenModel.updateToc()
            ReadMenuAction.SYNC_PROGRESS -> screenModel.viewModel.syncProgressManual(
                uploadSuccessAction = { Toasters.get().toast(syncGetString("upload_book_success")) },
                syncSuccessAction = { Toasters.get().toast(syncGetString("sync_book_progress_success")) },
            )

            ReadMenuAction.REVIEW -> screenModel.currentBook?.let { book ->
                val chapter = screenModel.currentChapter
                if (!PlatformCapabilityProviders.get().showReviewListDialog(book, chapter, 0)) {
                    Toasters.get().toast("暂不支持段评")
                }
            }

            // 帮助 (对照原版 menu_help → showHelp("readMenuHelp"): help Overlay 读 web/help/md 渲染)
            ReadMenuAction.HELP -> navigator.showOverlay(
                AppOverlay.Dialog(key = "help", payload = "readMenuHelp")
            )

            ReadMenuAction.DEL_RUBY_TAG -> {
                screenModel.viewModel.toggleDelTag(Book.rubyTag)
                upTopMenu()
            }

            ReadMenuAction.DEL_H_TAG -> {
                screenModel.viewModel.toggleDelTag(Book.hTag)
                upTopMenu()
            }
            else -> Unit
        }
    }

    override fun onSeekStop(progress: Int) {
        // page 直接跳页 / chapter 首次拖动弹确认 (确认框由 ReaderRoute 渲染 ChapterJumpConfirm,
        // 确认标志/进度快照在 ReaderScreenModel.onSeekStop 内, 对照原版 onStopTrackingTouch)
        screenModel.onSeekStop(progress)
    }

    override fun clickSearch() {
        // 对照原版 fabSearch 的 `runMenuOut { callBack.openSearchActivity(null) }`：收起动画播完
        // 再开搜索页。漏收时 menuState.isVisible 恒为 true，搜索页回传后搜索菜单与仍展开的
        // 阅读菜单同屏叠加，且方向键/音量键翻页被 isVisible 判定禁掉
        runMenuOut {
            val initialResults = screenModel.searchResultList
                ?.takeIf { results -> results.firstOrNull()?.query == screenModel.searchContentQuery }
            navigator.push(
                AppRoute.SearchContent(
                    index = screenModel.searchResultIndex,
                    word = screenModel.searchContentQuery.takeIf { it.isNotEmpty() },
                    initialResults = initialResults,
                    book = screenModel.viewModel.book.value?.toRouteRef(),
                ),
                resultKey = RouteResults.SEARCH_CONTENT,
            )
        }
    }

    override fun clickAutoPage() {
        autoPage = !autoPage
        if (autoPage) showAutoPagePanel()
    }

    /**
     * 开启自动翻页后收菜单并弹控制面板 (面板在收起动画播完后弹出)。
     *
     * 原版 `fabAutoPage` 走 `runMenuOut { callBack.autoPage() }`（只收菜单不弹面板，
     * 面板要再点一下屏幕才从 `showActionMenu` 出来），本处一次做完：收菜单 + 弹出面板。
     *
     * 顺序要求：调用前 [autoPage] 必须已置 true——ReaderRoute 的
     * `LaunchedEffect(autoPageActive)` 在 autoPage=false 时会立即 clearDialogEvent，
     * 先 post 后置位会把刚发的事件清掉。
     */
    protected fun showAutoPagePanel() {
        runMenuOut {
            screenModel.postDialogEvent(ReaderDialogEvent.AutoRead)
        }
    }

    override fun clickReplaceRule() {
        runMenuOut {
            screenModel.postDialogEvent(ReaderDialogEvent.EffectiveReplaces)
        }
    }

    override fun clickNightTheme() {
        val newNight = !isNightTheme
        ThemeConfigProviders.get().applyDayNight(newNight)
        // 以参数为准立即置位（applyDayNight 内部发的 RECREATE 会驱动画布/页眉页脚重建，
        // 不额外发 ReadConfigChange —— 切日/夜只换颜色分支，排版参数没变）
        isNightTheme = newNight
    }

    override fun clickPre() {
        // 切章按钮一律落到章首: 上一章不取上一章末页, 滚动模式偏移也归零
        screenModel.viewModel.moveToPrevChapter(toLast = false, resetOffset = true)
    }

    override fun clickNext() {
        screenModel.viewModel.moveToNextChapter(resetOffset = true)
    }

    override fun clickCatalog() {
        runMenuOut {
            screenModel.postDialogEvent(ReaderDialogEvent.Toc)
        }
    }

    override fun clickReadAloud() {
        autoPage = false
    }

    override fun longClickReadAloud() {
        screenModel.postDialogEvent(ReaderDialogEvent.ReadAloud)
    }

    override fun clickFont() {
        runMenuOut {
            screenModel.postDialogEvent(ReaderDialogEvent.ReadStyle)
        }
    }

    override fun clickSetting() {
        runMenuOut {
            screenModel.postDialogEvent(ReaderDialogEvent.MoreConfig)
        }
    }

    override fun onRefresh() {
        screenModel.viewModel.refreshCurrentChapter()
    }

    protected open fun upSourceAction() {
        val book = screenModel.viewModel.book.value
        val source = screenModel.viewModel.bookSource.value
        sourceActionText = source?.bookSourceName ?: syncGetString("book_source")
        sourceActionVisible = book?.let { !it.isLocal } ?: false
    }

    protected open fun upTopMenu() {
        val book = screenModel.viewModel.book.value ?: return
        topMenu.onLine = !book.isLocal
        topMenu.isLocalTxt = book.isLocalTxt
        topMenu.isEpub = book.isEpub
        topMenu.enableReplaceChecked = book.getUseReplaceRule()
        topMenu.reSegmentChecked = book.config.reSegment
        topMenu.delRubyChecked = book.config.delTag and Book.rubyTag == Book.rubyTag
        topMenu.delHChecked = book.config.delTag and Book.hTag == Book.hTag
        topMenu.sameTitleRemovedChecked =
            screenModel.viewModel.curTextChapter.value?.sameTitleRemoved == true
        topMenu.syncProgressVisible = !book.isNotShelf && AppWebDavShared.isOk
    }

    protected open fun upMenuView() {
        val book = screenModel.viewModel.book.value
        title = book?.name
        val curChapter = screenModel.currentChapter
        chapterName = curChapter?.title
        chapterUrl = book?.let { curChapter?.getAbsoluteURL(it) }
        chapterNameVisible = !chapterName.isNullOrEmpty()
        chapterUrlVisible = !chapterUrl.isNullOrEmpty() && book?.isLocal == false
        prevEnabled = screenModel.viewModel.canMoveToPrevChapter()
        nextEnabled = screenModel.viewModel.canMoveToNextChapter()
        upSeekBar()
    }

    override fun refresh() {
        upNightTheme()
        upTopMenu()
        upMenuView()
        upSourceAction()
    }

    override fun upSeekBar() {
        val viewModel = screenModel.viewModel
        if (isProgressBarPageBehavior()) {
            seekMax = (viewModel.curTextChapter.value?.pageSize?.minus(1) ?: -1).coerceAtLeast(0)
            seekValue = viewModel.durPageIndex.value
        } else {
            seekMax = (viewModel.simulatedChapterSize - 1).coerceAtLeast(0)
            seekValue = viewModel.durChapterIndex.value
        }
    }

    override fun reset() {
        upNightTheme()
        upTopMenu()
        upMenuView()
    }

    override fun upNightTheme() {
        isNightTheme = currentNightTheme()
    }
}

/**
 * 阅读菜单 Overlay：出入场动画语义对齐原 anim_readbook_top_in/out(200ms)、bottom_in(150ms)/out(200ms)，
 * 无动画(E-Ink)时 snap。菜单完全隐藏时除过渡簿记外零组合。
 */
@Composable
fun ReadMenuOverlay(state: ReadMenuState) {
    val vs = state.visibleState
    LaunchedEffect(vs.isIdle, vs.currentState) {
        if (vs.isIdle) state.onTransitionIdle(vs.currentState)
    }
    if (!vs.currentState && !vs.targetState) {
        return
    }
    // 顶层覆盖物返回拦截: 阅读菜单可见期间 (含出入场动画期) 返回键 (桌面端 ESC /
    // 统一链) 优先收起菜单, 不落到页面/出栈。对齐原版语义: 菜单是自绘覆盖层,
    // 原版靠点击背景收起; 桌面端 ESC 等价返回键, 用户拍板"无对话框时 ESC 关阅读菜单".
    // 用 onBgClick (菜单背景点击同款收起路径, 含 bgClickEnabled 判断)。
    BackLayerHandler(enabled = true) { state.onBgClick() }
    fun spec(duration: Int): FiniteAnimationSpec<IntOffset> =
        if (state.animate) tween(duration, easing = AccelerateDecelerateEasing) else snap()
    // 出入场动画期间整层不派生输入 (原版 menuOutListener.onAnimationStart 先置
    // isMenuOutAnimating 并摘掉 vwMenuBg 点击监听, 动画结束才装回)
    Box(Modifier.fillMaxSize().blockInputWhile(!vs.isIdle)) {
        // 原 vw_menu_bg：菜单期间全屏拦截触摸，点击(在允许时)收起菜单
        Box(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { state.onBgClick() }
        )
        AnimatedVisibility(
            visibleState = vs,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = slideInVertically(spec(200)) { -it },
            exit = slideOutVertically(spec(200)) { -it },
        ) {
            ReadMenuTopBar(state)
        }
        AnimatedVisibility(
            visibleState = vs,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(spec(150)) { it },
            exit = slideOutVertically(spec(200)) { it },
        ) {
            ReadMenuBottom(state)
        }
    }
}

@Composable
private fun ReadMenuTopBar(state: ReadMenuState) {
    val eInk = LocalEInk.current
    // 顶栏取与底栏同一 surface, 不折阅读背景透明度; 纯色阅读背景取到背景色时恒不透明
    // (解析失败回落主题色, 随主题自身透明度), 正文不透过顶栏显形
    // 配色经 [rememberReadMenuPalette] 成对解析, E-Ink 下成对固定白底与深色前景, 避免白底浅色字。
    val palette = rememberReadMenuPalette(
        immersive = state.immersive,
        bgColor = state.bgColor,
        textColor = state.textColor,
    )
    val topBg = palette.surface
    val topText = palette.onSurface
    val chapterText = palette.secondaryText
    Column(
        Modifier
            .fillMaxWidth()
            // 下缘真阴影(与底栏同源 4dp): 光源默认在上方, 阴影落在栏下方;
            // 全宽贴屏幕顶, 左右/顶部阴影在屏外, 只露出下缘一条。
            // E-Ink 下灰阶晕影会糊屏, 不加阴影, 用栏内 1dp 分隔线。
            .then(if (eInk) Modifier else Modifier.shadow(4.dp))
            .background(topBg)
            // 浮层顶栏逐帧跟随状态栏 insets (对齐原版 TitleBar insets listener 语义):
            // 菜单滑入与系统栏显隐动画并行时 padding 平滑增长, 无离散跳变;
            // 不逐帧跟随的事件化变体仅用于正文内容区 (占位避让, 动画期间零重排)。
            .platformStatusBarPadding()
    ) {
        // toolbar 行：点击空白处打开书籍详情(原 toolbar click)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = DesignTokens.viewHeightXl)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { state.openBookInfoActivity() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.supportFinishAfterTransition() }) {
                Icon(
                    painter = painterResource(Res.drawable.ic_arrow_back),
                    contentDescription = null,
                    tint = topText,
                )
            }
            Text(
                text = state.title.orEmpty(),
                color = topText,
                fontSize = 20.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val menu = state.topMenu
            val onAction = state::onTopMenuAction
            if (menu.onLine) {
                TopBarActionIcon(
                    iconKey = "ic_exchange",
                    descKey = "change_origin",
                    tint = topText,
                    onClick = { onAction(ReadMenuAction.CHANGE_SOURCE) },
                    longPressMenu = listOf(
                        "chapter_change_source" to ReadMenuAction.CHAPTER_CHANGE_SOURCE,
                        "book_change_source" to ReadMenuAction.BOOK_CHANGE_SOURCE,
                    ),
                    onAction = onAction,
                )
                TopBarActionIcon(
                    iconKey = "ic_refresh_black_24dp",
                    descKey = "refresh",
                    tint = topText,
                    onClick = { state.onRefresh() },
                    longPressMenu = listOf(
                        "menu_refresh_dur" to ReadMenuAction.REFRESH_DUR,
                        "menu_refresh_after" to ReadMenuAction.REFRESH_AFTER,
                        "menu_refresh_all" to ReadMenuAction.REFRESH_ALL,
                    ),
                    onAction = onAction,
                )
                TopBarActionIcon(
                    iconKey = "ic_download_line",
                    descKey = "offline_cache",
                    tint = topText,
                    onClick = { onAction(ReadMenuAction.DOWNLOAD) },
                )
            }
            if (menu.isLocalTxt) {
                TopBarActionIcon(
                    iconKey = "ic_exchange",
                    descKey = "txt_toc_rule",
                    tint = topText,
                    onClick = { onAction(ReadMenuAction.TOC_REGEX) },
                )
            }
            if (!menu.onLine) {
                TopBarActionIcon(
                    iconKey = "ic_translate",
                    descKey = "set_charset",
                    tint = topText,
                    onClick = { onAction(ReadMenuAction.SET_CHARSET) },
                )
            }
            TopOverflowMenu(state, topText)
        }
        if (state.titleBarAdditionVisible) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 章节名 + 章节链接共用一个点击层: 整个区域一个 hover 高亮/点击行为
                // (两文本原各自 combinedClickable, 桌面 hover 拆成两块灰色提示; 行为本就相同
                //  —— onChapterViewClick: 在线书开 WebView 加载章节 URL, 本地书无动作)
                Column(
                    Modifier
                        .weight(1f)
                        .combinedClickable(
                            onClick = { state.onChapterViewClick() },
                            onLongClick = { state.onChapterViewLongClick() },
                        )
                        .padding(horizontal = DesignTokens.spacingLg),
                ) {
                    if (state.chapterNameVisible) {
                        Text(
                            text = state.chapterName.orEmpty(),
                            color = chapterText,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (state.chapterUrlVisible) {
                        Text(
                            text = state.chapterUrl.orEmpty(),
                            color = chapterText,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (state.sourceActionVisible) {
                    SourceActionButton(state)
                }
            }
        }
        if (eInk) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(rememberColor("divider"))
            )
        }
    }
}

/** 顶栏图标动作，长按弹出子菜单(原 iconItemOnLongClick + PopupMenu) */
@Composable
private fun TopBarActionIcon(
    iconKey: String,
    descKey: String,
    tint: Color,
    onClick: () -> Unit,
    longPressMenu: List<Pair<String, ReadMenuAction>>? = null,
    onAction: ((ReadMenuAction) -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = longPressMenu?.let { { expanded = true } },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = rememberPainter(iconKey),
                contentDescription = rememberString(descKey),
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        }
        if (longPressMenu != null && onAction != null) {
            AppDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                longPressMenu.forEach { (textKey, action) ->
                    DropdownMenuItem(
                        onClick = {
                            expanded = false
                            onAction(action)
                        },
                    ) {
                        Text(rememberString(textKey), color = AppTheme.colors.primaryText)
                    }
                }
            }
        }
    }
}

/** 顶栏溢出菜单(原 book_read 菜单 showAsAction=never 项) */
@Composable
private fun TopOverflowMenu(state: ReadMenuState, tint: Color) {
    var expanded by remember { mutableStateOf(false) }
    val menu = state.topMenu
    val onAction = state::onTopMenuAction
    Box {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable {
                    state.onOverflowOpened()
                    expanded = true
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(Res.drawable.ic_more_vert),
                contentDescription = stringResource(Res.string.more_menu),
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        }
        AppDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val click: (ReadMenuAction) -> Unit = {
                expanded = false
                onAction(it)
            }
            OverflowItem("bookmark_add") { click(ReadMenuAction.ADD_BOOKMARK) }
            OverflowItem("edit_content") { click(ReadMenuAction.EDIT_CONTENT) }
            if (menu.syncProgressVisible) {
                OverflowItem("sync_book_progress_t") { click(ReadMenuAction.SYNC_PROGRESS) }
            }
            OverflowItem("simulated_reading") { click(ReadMenuAction.SIMULATED_READING) }
            OverflowCheckItem("replace_rule_title", menu.enableReplaceChecked) {
                click(ReadMenuAction.ENABLE_REPLACE)
            }
            OverflowItem("keyword_highlight") { click(ReadMenuAction.KEYWORD_HIGHLIGHT) }
            OverflowCheckItem("same_title_removed", menu.sameTitleRemovedChecked) {
                click(ReadMenuAction.SAME_TITLE_REMOVED)
            }
            OverflowCheckItem("re_segment", menu.reSegmentChecked) {
                click(ReadMenuAction.RE_SEGMENT)
            }
            if (menu.reviewVisible) {
                OverflowItem("review") { click(ReadMenuAction.REVIEW) }
            }
            if (menu.isEpub) {
                OverflowCheckItem("del_ruby_tag", menu.delRubyChecked) {
                    click(ReadMenuAction.DEL_RUBY_TAG)
                }
                OverflowCheckItem("del_h_tag", menu.delHChecked) {
                    click(ReadMenuAction.DEL_H_TAG)
                }
            }
            OverflowItem("image_style") { click(ReadMenuAction.IMAGE_STYLE) }
            OverflowItem("update_toc") { click(ReadMenuAction.UPDATE_TOC) }
            OverflowItem("log") { click(ReadMenuAction.LOG) }
            OverflowItem("help") { click(ReadMenuAction.HELP) }
        }
    }
}

@Composable
private fun OverflowItem(textKey: String, onClick: () -> Unit) {
    DropdownMenuItem(
        onClick = onClick,
    ) {
        Text(rememberString(textKey), color = AppTheme.colors.primaryText)
    }
}

@Composable
private fun OverflowCheckItem(textKey: String, checked: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        onClick = onClick,
    ) {
        // MD2 无 trailingIcon 槽，用 weight(1f) 占位 + 复选框复刻 MD3 text+trailingIcon 布局
        Text(rememberString(textKey), color = AppTheme.colors.primaryText, modifier = Modifier.weight(1f))
        AppMenuCheckbox(checked = checked)
    }
}

/** 书源操作按钮(原 ArcoButton Primary Small + book_read_source PopupMenu) */
@Composable
private fun SourceActionButton(state: ReadMenuState) {
    var expanded by remember { mutableStateOf(false) }
    var loginVisible by remember { mutableStateOf(false) }
    var payVisible by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier
                .padding(end = DesignTokens.spacingLg)
                .heightIn(min = DesignTokens.viewHeightDefault)
                .widthIn(max = 120.dp)
                .clip(DesignTokens.shapeDefault)
                .background(AppTheme.colors.accent)
                .clickable {
                    loginVisible = state.sourceLoginVisible()
                    payVisible = state.sourcePayVisible()
                    expanded = true
                }
                .padding(horizontal = DesignTokens.spacingMd),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = state.sourceActionText,
                color = if (ColorUtils.isColorLight(AppTheme.colors.accent.toArgb())) Color.Black else Color.White,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AppDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val click: (SourceAction) -> Unit = {
                expanded = false
                state.onSourceAction(it)
            }
            if (loginVisible) {
                OverflowItem("login") { click(SourceAction.LOGIN) }
            }
            if (payVisible) {
                OverflowItem("chapter_pay") { click(SourceAction.CHAPTER_PAY) }
            }
            OverflowItem("set_source_variable") {
                click(SourceAction.SET_SOURCE_VARIABLE)
            }
            OverflowItem("set_book_variable") {
                click(SourceAction.SET_BOOK_VARIABLE)
            }
            OverflowItem("edit_book_source") { click(SourceAction.EDIT_SOURCE) }
            OverflowItem("disable_book_source") {
                click(SourceAction.DISABLE_SOURCE)
            }
        }
    }
}

@Composable
private fun ReadMenuBottom(state: ReadMenuState) {
    val eInk = LocalEInk.current
    // 底栏背景/文字: 沉浸式(纯色阅读背景)用阅读背景色/阅读文字色; 图片背景回落主题色;
    // E-Ink 模式统一由 [rememberReadMenuPalette] 成对固定为白底黑字, 消除白底浅色字。
    val palette = rememberReadMenuPalette(
        immersive = state.immersive,
        bgColor = state.bgColor,
        textColor = state.textColor,
    )
    val bg = palette.surface
    val text = palette.onSurface
    Column(Modifier.fillMaxWidth()) {
        // 悬浮按钮行(原 ll_floating_button，透明底，空白处点击穿透到 bg 收起菜单)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = DesignTokens.spacingLg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ReadMenuFab(
                iconKey = "ic_search",
                contentDescription = stringResource(Res.string.search_content),
                bg = bg, tint = text,
            ) { state.clickSearch() }
            Spacer(Modifier.weight(1f))
            ReadMenuFab(
                iconKey = if (state.autoPage) "ic_auto_page_stop" else "ic_auto_page",
                contentDescription = rememberString(
                    if (state.autoPage) "auto_next_page_stop" else "auto_next_page"
                ),
                bg = bg, tint = text,
            ) { state.runMenuOut { state.clickAutoPage() } }
            Spacer(Modifier.weight(1f))
            ReadMenuFab(
                iconKey = "ic_find_replace",
                contentDescription = stringResource(Res.string.replace_rule_title),
                bg = bg, tint = text,
            ) { state.clickReplaceRule() }
            Spacer(Modifier.weight(1f))
            ReadMenuFab(
                iconKey = if (state.isNightTheme) "ic_daytime" else "ic_brightness",
                contentDescription = stringResource(Res.string.dark_theme),
                bg = bg, tint = text,
            ) { state.clickNightTheme() }
        }
        // 底部设置栏(原 ll_bottom_bg)；4dp 阴影向上: 默认 shadow 光源在上方,
        // 先翻转 180° 加阴影再翻回, 阴影即投射到屏幕底部外侧的上方。
        // 注: 桌面端(Skiko) spot 阴影方向不随 layer 翻转反转, 底栏阴影偏淡属平台渲染行为, 非代码错误
        // shadow API, 保持与顶栏同源实现 (2026-08-06)。
        Column(
            Modifier
                .fillMaxWidth()
                .graphicsLayer { rotationX = 180f }
                .shadow(4.dp)
                .graphicsLayer { rotationX = 180f }
                .background(if (eInk) Color.White else bg)
                // 浮层底栏逐帧跟随导航栏 insets (与顶栏 platformStatusBarPadding 同理)
                .platformNavigationBarPadding(),
        ) {
            if (eInk) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(rememberColor("divider"))
                )
            }
            // 章节进度行
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DesignTokens.spacingLg, vertical = DesignTokens.spacingXs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChapterNavText(
                    text = stringResource(Res.string.previous_chapter),
                    color = text,
                    enabled = state.prevEnabled,
                ) { state.clickPre() }
                ReadSeekBar(state, Modifier.weight(1f))
                ChapterNavText(
                    text = stringResource(Res.string.next_chapter),
                    color = text,
                    enabled = state.nextEnabled,
                ) { state.clickNext() }
            }
            // 目录/朗读/界面/设置：均分底栏(原 Spacer 1:2:2:1 居中)，扩大可点击范围，样式不变
            Row(Modifier.fillMaxWidth()) {
                BottomMenuItem("ic_toc", "chapter_list", text, Modifier.weight(1f)) {
                    state.clickCatalog()
                }
                BottomMenuItem(
                    "ic_read_aloud", "read_aloud", text, Modifier.weight(1f),
                    // 短/长按均收菜单, 收起动画播完后才动作
                    // (对照原版 llReadAloud 短/长按均包 runMenuOut)
                    onLongClick = {
                        state.runMenuOut { state.longClickReadAloud() }
                    },
                ) {
                    state.runMenuOut { state.clickReadAloud() }
                }
                BottomMenuItem(
                    "ic_interface_setting",
                    "interface_setting",
                    text,
                    Modifier.weight(1f)
                ) {
                    state.clickFont()
                }
                BottomMenuItem("ic_settings", "setting", text, Modifier.weight(1f)) {
                    state.clickSetting()
                }
            }
        }
    }
}

@Composable
private fun ReadSeekBar(state: ReadMenuState, modifier: Modifier = Modifier) {
    // 拖动中位置由滑条自己持有, 抬手才跳转(原 SeekBarChangeListener 语义)
    AppSlider(
        value = state.seekValue,
        max = state.seekMax,
        onValueChangeFinished = {
            state.onSeekStop(it)
        },
        modifier = modifier,
    )
}

@Composable
private fun ChapterNavText(
    text: String,
    color: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    // 禁用时仍消费点击(原 View disabled 仍拦截触摸，不落到 bg 收起菜单)
    val interaction = remember { MutableInteractionSource() }
    Text(
        text = text,
        color = color,
        fontSize = 14.sp,
        modifier = Modifier
            .clickable(
                interactionSource = interaction,
                indication = if (enabled) LocalIndication.current else null,
            ) { if (enabled) onClick() }
            .padding(DesignTokens.spacingMd),
    )
}

/**
 * 复刻 mini FloatingActionButton：40dp 圆、底栏色底，按压用 Compose 默认指示。
 *
 * @param focusable 是否参与方向键/TV 焦点搜索 ([listItemFocus])。阅读菜单与阅读内搜索覆盖层的
 *   悬浮按钮需要; 搜索页的开始/停止按钮在原版是未设 `android:focusable` 的 Material FAB,
 *   传 false 保持该行为。
 */
@Composable
fun ReadMenuFab(
    iconKey: String,
    contentDescription: String?,
    bg: Color,
    tint: Color,
    modifier: Modifier = Modifier,
    iconModifier: Modifier = Modifier,
    focusable: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .padding(DesignTokens.spacingLg)
            .size(40.dp)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(bg)
            .then(if (focusable) Modifier.listItemFocus() else Modifier)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = rememberPainter(iconKey),
            contentDescription = contentDescription,
            tint = tint,
            modifier = iconModifier.size(24.dp),
        )
    }
}

/** 底栏图标+文字项(原 60dp 竖排按钮)；默认宽 60dp，可传 modifier 覆盖(如 weight 均分底栏) */
@Composable
fun BottomMenuItem(
    iconKey: String,
    labelKey: String,
    tint: Color,
    modifier: Modifier = Modifier.width(60.dp),
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(top = DesignTokens.spacingXs, bottom = DesignTokens.spacingDefault),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painter = rememberPainter(iconKey),
            contentDescription = rememberString(labelKey),
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = rememberString(labelKey),
            color = tint,
            fontSize = 12.sp,
            maxLines = 1,
            modifier = Modifier.padding(top = DesignTokens.spacingXs),
        )
    }
}
