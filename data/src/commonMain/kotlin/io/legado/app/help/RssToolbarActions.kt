package io.legado.app.help

/**
 * RSS 阅读窗口工具栏动作 (桌面端 RSS 直开浏览器窗口时注入, 2026-08-07)。
 *
 * 用户拍板: RSS 阅读页在桌面端去掉页面外壳, 收藏/朗读/分享/登录等操作全部移入
 * 浏览器窗口工具栏。窗口按钮动作经此类回调回 shared (书架操作/TTS/分享/登录),
 * 窗口工具条的星收藏态由 [onStarChanged] 反推更新 (平台实现挂接到工具栏)。
 *
 * 目录不在窗口工具栏 (2026-10-09 用户拍板): 目录弹层是主窗口里的 Compose 弹层,
 * 而桌面端 RSS 正文在独立窗口, 弹层会被 RSS 窗口遮挡 —— 与收藏删除确认弹窗同一取舍,
 * 桌面的 RSS 阅读不提供目录入口 (目录仍在详情页的目录按钮里)。
 *
 * 生命周期: 路由出栈时 shared 侧调用 [onDetach] 关闭窗口; 用户关闭窗口由平台通知导航返回。
 */
class RssToolbarActions(
    /** 初始收藏态 (星图标实心/空心)。 */
    var starred: Boolean,
    /** 收藏/取消收藏: shared 侧执行书架操作, 完成后更新 [starred] 并通知 [onStarChanged]。 */
    val onStarToggle: () -> Unit,
    /** 刷新当前文章: shared 侧发起一次明确加载 (结果经窗口内容更新回推原窗口)。 */
    val onRefresh: () -> Unit,
    /** 朗读: 平台窗口抓取当前页 outerHTML 后交回 (null = 抓取失败, shared 侧自行忽略)。 */
    val onReadAloud: (suspend () -> String?) -> Unit,
    /** 分享当前文章地址。 */
    val onShare: () -> Unit,
    /** 书源登录 (URL 登录时直接开登录窗口)。 */
    val onLogin: () -> Unit,
) {
    /** 收藏态变化通知: 平台实现挂接 → 更新窗口工具栏星图标。 */
    var onStarChanged: ((Boolean) -> Unit)? = null

    /**
     * 当前网页真实刷新 (平台实现挂接当前窗口的 reload; 网页模式刷新钮分流至此)。
     * 绑定为空表示本窗口已真正关闭, 调用方不动作; onClosed/onDetach 只解绑自己的该回调。
     */
    var onWebViewReload: (() -> Unit)? = null

    /** 路由出栈通知: shared 在 RSS 路由 dispose 时调用 → 平台关闭窗口。 */
    var onDetach: (() -> Unit)? = null

    /**
     * 平台窗口承载 (桌面 RSS 直开窗句柄): 平台实现持有与解读, shared 不解读; 移动端为 null。
     * 同一 RSS 路由用本实例定位窗口, 内容更新通过该窗口句柄下发。
     */
    var windowHandle: Any? = null
}
