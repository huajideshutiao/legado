package io.legado.app.ui.book.import.remote

import io.legado.app.data.entities.Book
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.ImportStageOwner
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.reselectBookSaveDir
import io.legado.app.ui.root.screenModelScope
import io.legado.app.ui.root.toReadRoute
import io.legado.app.ui.root.toRouteRef
import kotlinx.coroutines.cancel
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 远程书籍页的宿主持有者 (按路由 entry 从 [io.legado.app.ui.root.ScreenModelStore] 取)。
 *
 * 为什么需要它: 本页原先在组合里 `remember(scope) { RemoteBookViewModelShared(...) }`,
 * 业务协程挂的是组合期 `rememberCoroutineScope()` —— 配置重建/组合被放弃就全部作废, 也不存在
 * "页面请求真退出才撤"的持有者。这里把三样东西收到模型上 (随 entry 存活):
 * 1. **业务 scope**: 远程书列表/上传/上架的请求都归它, [onCleared] 才取消;
 * 2. **现有的 [RemoteBookViewModelShared]**: 业务逻辑不动, 只换成模型持有的 scope;
 * 3. **[ImportStageOwner]**: 本页的用户选择阶段 (压缩包缺包确认/候选), 归本页请求, 由本页组合呈现。
 *
 * 导航不保存 navigator 闭包: 模型只把"要去的路由"放进 [pendingNavigation], 由**当前**路由
 * 组合消费并 push —— 重建后用的是新 navigator, 不会 push 到旧闭包上。
 */
class RemoteBookScreenModel : ScreenModel {

    /** 本页业务请求作用域 (自管, 真清理见 [onCleared])。 */
    private val businessScope = screenModelScope("远程书籍")

    /** 本页请求作用域: 页面专属动作 (选目录等) 也归它, 真退出即撤。 */
    val scope get() = businessScope

    /** 本页用户选择阶段 (候选/确认): 归本页请求, 由本页组合呈现。 */
    val importStages = ImportStageOwner()

    /**
     * 一条待交导航: 要去的路由 + 发起它的远程条目路径。
     *
     * 路径随这条导航走, 返回时按同一导航身份交还本项, 供只重核刚打开的那一条;
     * 不用全局"最近路径", 多条同时待交也不会串项。
     */
    data class PendingNav(val route: AppRoute, val sourcePath: String)

    // 待交导航: 每请求一条 (id → 导航), 由当前 UI 按条交付并只消费本条 ——
    // 单槽会被后到的请求覆盖 (前一本书的阅读导航直接丢失), 与 BookInfoScreenModel 的
    // pendingReaderNavs 同一形状
    private val _pendingNavigation = MutableStateFlow<Map<Long, PendingNav>>(emptyMap())
    val pendingNavigation: StateFlow<Map<Long, PendingNav>> = _pendingNavigation.asStateFlow()
    // 发号用原子量: startRead 从 IO 回调 (onStartRead) 进入, 普通 ++ 会并发撞号;
    // 且在 update lambda 里自增会随 lambda 重试重复取号, 故发号放在 update 之外
    private val navSeq = atomic(0L)

    val shared = RemoteBookViewModelShared(
        scope = businessScope,
        // 已上架书点阅读: 交当前路由去 push (app 端 startReadBook / 桌面切 READER 路由同一语义)。
        // 按书类型分流 (音/视频/图片/RSS/文本) 由 toReadRoute 统一给出 —— 远程书里
        // 除文本外还有漫画与视频, 一律写死文本阅读路由会把它们送错页
        onStartRead = { book: Book, sourcePath: String ->
            requestNavigation(book.toRouteRef().toReadRoute(), sourcePath)
        },
        // 落盘前保存位置不可用: 强弹选择器重选 (已设不可写也走这里, 不重选就无路可走)。
        // 返回 true 仅当本次真的选定了新目录
        onPermissionDenied = {
            reselectBookSaveDir(currentCoroutineContext()[Job])
        },
        stages = importStages,
    )

    /** 视频长按播放: 与阅读导航同一待交机制 (不保存 navigator 闭包)。 */
    fun openVideo(book: Book, sourcePath: String) {
        requestNavigation(AppRoute.VideoPlay(book.toRouteRef()), sourcePath)
    }

    /** 已上架条目长按进详情: 返回时只重核这一条的上架状态。 */
    fun openBookInfo(book: Book, sourcePath: String) {
        requestNavigation(AppRoute.BookInfo(book.toRouteRef()), sourcePath)
    }

    private fun requestNavigation(route: AppRoute, sourcePath: String) {
        val id = navSeq.incrementAndGet()
        _pendingNavigation.update { it + (id to PendingNav(route, sourcePath)) }
    }

    /** 某条待交导航已真实分发: 只消费本条 (别的请求的待交结果不动)。 */
    fun consumeNavigation(id: Long) {
        _pendingNavigation.update { it - id }
    }

    override fun onCleared() {
        // 页面真退出: 本页业务请求与目录选择一起撤; 待交导航已无人消费, 一并清掉
        // (被覆盖/退后台时不清 —— 那时只是本页不可见, 结果要留给回来的 UI)
        _pendingNavigation.value = emptyMap()
        shared.clearDirectoryCache()
        businessScope.cancel()
    }
}
