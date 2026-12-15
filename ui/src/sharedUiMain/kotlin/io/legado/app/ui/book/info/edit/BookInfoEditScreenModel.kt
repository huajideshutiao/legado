package io.legado.app.ui.book.info.edit

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.addType
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isRss
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.isWebFile
import io.legado.app.help.book.removeAllBookType
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.screenModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书籍信息编辑页 ScreenModel: 托管 [BookInfoEditUiState]、编辑事件分发与落库。
 *
 * 编辑对象是 [BookSession] 当前实体的**隔离草稿** (`state.book`): 改封面、改字段都只落草稿,
 * 取消或保存失败不污染 Session/路由/阅读页看到的对象; 保存时再取草稿的独立副本提交。
 * [updateCacheFolder] 由宿主注入 (app: BookHelp.updateCacheFolder; 桌面: BookStorageProviders.get().updateCacheFolder)。
 */
class BookInfoEditScreenModel(
    private val updateCacheFolder: (oldBook: Book, newBook: Book) -> Unit,
) : ScreenModel {

    private val scope = screenModelScope("书籍信息编辑")

    private val _state = MutableStateFlow(
        BookInfoEditUiState(
            book = null,
            name = "",
            author = "",
            typeIndex = 0,
            coverUrl = "",
            intro = "",
            bookUrl = "",
            coverTick = 0,
        )
    )
    val state: StateFlow<BookInfoEditUiState> = _state.asStateFlow()

    /** 本页绑定的 Session (页面销毁时成对释放)。 */
    private var session: BookSession? = null

    /** 当前编辑的书籍草稿 (隔离副本, 供封面 slot 读取)。 */
    val book: Book? get() = _state.value.book

    /** 加载书籍并初始化编辑态 (对照原 BookInfoEditActivity.upView)。 */
    fun loadBook(bookRef: BookRef) {
        // 绑定本页 owner: 同一本书的其他页面各自持有自己的绑定, 仅同书换源时跟随
        val bound = BookSessionStore.bind(this, bookRef)
        session = bound
        upView(bound.state.value.book)
    }

    override fun onCleared() {
        scope.cancel()
        if (session != null) {
            BookSessionStore.release(this)
            session = null
        }
    }

    private fun upView(book: Book) {
        _state.value = BookInfoEditUiState(
            book = book.sessionCopy(),
            name = book.name,
            author = book.author,
            typeIndex = when {
                book.isRss -> 5
                book.isVideo -> 4
                book.isWebFile -> 3
                book.isImage -> 2
                book.isAudio -> 1
                else -> 0
            },
            // 编辑框回显/回写的是**存储原值** (图集封面存相对引用), 不能用解析后的绝对路径,
            // 否则保存会把解析结果写回 customCoverUrl, 相对引用退化成绝对路径
            coverUrl = book.getDisplayCoverRef().orEmpty(),
            intro = book.getDisplayIntro().orEmpty(),
            bookUrl = book.bookUrl,
            coverTick = _state.value.coverTick + 1,
        )
    }

    fun dispatch(event: BookInfoEditUiEvent) {
        when (event) {
            is BookInfoEditUiEvent.NameChange ->
                _state.update { it.copy(name = event.value) }

            is BookInfoEditUiEvent.AuthorChange ->
                _state.update { it.copy(author = event.value) }

            is BookInfoEditUiEvent.TypeChange ->
                _state.update { it.copy(typeIndex = event.index) }

            is BookInfoEditUiEvent.CoverUrlChange ->
                _state.update { it.copy(coverUrl = event.value) }

            is BookInfoEditUiEvent.IntroChange ->
                _state.update { it.copy(intro = event.value) }

            is BookInfoEditUiEvent.BookUrlChange ->
                _state.update { it.copy(bookUrl = event.value) }

            BookInfoEditUiEvent.RefreshCover -> {
                val draft = _state.value.book ?: return
                draft.customCoverUrl = _state.value.coverUrl
                _state.update { it.copy(coverTick = it.coverTick + 1) }
            }

            is BookInfoEditUiEvent.CoverChangeTo -> {
                val draft = _state.value.book ?: return
                draft.customCoverUrl = event.coverUrl
                _state.update { it.copy(coverUrl = event.coverUrl, coverTick = it.coverTick + 1) }
            }

            is BookInfoEditUiEvent.Save -> save(event.success)
        }
    }

    /**
     * 组装提交内容 (对照原 BookInfoEditActivity.saveData): 表单写进草稿的**独立副本**,
     * 草稿本身保持提交前状态 —— 保存失败后再保存时旧书名/作者/书址仍在, 换缓存目录不会算错。
     */
    private fun save(success: (() -> Unit)?) {
        val bound = session ?: return
        val s = _state.value
        val draft = s.book ?: return
        val edited = draft.sessionCopy()
        edited.name = s.name
        edited.author = s.author
        edited.removeAllBookType()
        edited.addType(
            when (s.typeIndex) {
                5 -> BookType.rss
                4 -> BookType.video
                3 -> BookType.webFile
                2 -> BookType.image
                1 -> BookType.audio
                else -> BookType.text
            }
        )
        edited.customCoverUrl = if (s.coverUrl == edited.coverUrl) null else s.coverUrl
        edited.customIntro = if (s.intro == edited.intro) null else s.intro
        edited.bookUrl = s.bookUrl
        saveBook(bound, edited) { saved ->
            // 同址且实际缓存目录变化才迁移, 迁移返回后通知管理页失效旧计数并重扫新目录;
            // 改书址则保留旧目录为孤儿缓存, 不能把旧正文带到新书。
            if (draft.bookUrl == saved.bookUrl &&
                BookHelpShared.shouldUpdateCacheFolder(draft, saved)
            ) {
                updateCacheFolder(draft, saved)
                BookHelpShared.notifyCacheInvalidated(listOf(saved))
            }
            _state.update { it.copy(book = saved) }
            success?.invoke()
        }
    }

    /**
     * 保存书籍 (对照原 `BookInfoEditViewModel.saveBook`)。
     *
     * 1. [BookSession.editBook] 按最新态合并副本并落库 (书名/作者/类型/书址/封面/简介), 失败抛出;
     * 2. 成功回调 [success] (main 调度器, 参数为合并后的实体; app 端回调内 setResult/finish 必须在 Main);
     * 3. 取消重抛, 其余异常按 [isSQLiteConstraintException] 区分日志文案。
     *
     * @param bookSession 当前书籍绑定的 Session (合并与落库归它)
     * @param edited 已写入表单的隔离副本
     */
    private fun saveBook(bookSession: BookSession, edited: Book, success: ((Book) -> Unit)?) {
        scope.launch(IoDispatcher) {
            // 异常边界只包合并落库: 成功回调 (原版 onSuccess) 在外面, 自身异常不披成“保存失败”
            val saved = try {
                bookSession.editBook(edited)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 异常日志: 按 SQLiteConstraintException 区分文案 (类名匹配, 不直接引用 android.database.sqlite)
                if (isSQLiteConstraintException(e)) {
                    AppLog.put("书籍信息保存失败，存在相同书名作者书籍\n$e", e, true)
                } else {
                    AppLog.put("书籍信息保存失败\n$e", e, true)
                }
                return@launch
            }
            if (success != null) {
                withContext(mainDispatcher) { success(saved) }
            }
        }
    }

    /**
     * 判断异常是否为 SQLiteConstraintException (该类是 Android 专属, commonMain 不能直接 `is` 引用,
     * 故按运行时类名匹配; 非 Android 平台类名不符, 走通用失败文案)。
     */
    private fun isSQLiteConstraintException(e: Throwable): Boolean {
        val simpleName = e::class.simpleName
        val qualifiedName = e::class.qualifiedName
        return simpleName == "SQLiteConstraintException"
            || qualifiedName == "android.database.sqlite.SQLiteConstraintException"
    }
}

sealed interface BookInfoEditUiEvent {
    data class NameChange(val value: String) : BookInfoEditUiEvent
    data class AuthorChange(val value: String) : BookInfoEditUiEvent
    data class TypeChange(val index: Int) : BookInfoEditUiEvent
    data class CoverUrlChange(val value: String) : BookInfoEditUiEvent
    data class IntroChange(val value: String) : BookInfoEditUiEvent
    data class BookUrlChange(val value: String) : BookInfoEditUiEvent
    object RefreshCover : BookInfoEditUiEvent
    data class CoverChangeTo(val coverUrl: String) : BookInfoEditUiEvent
    data class Save(val success: (() -> Unit)?) : BookInfoEditUiEvent
}
