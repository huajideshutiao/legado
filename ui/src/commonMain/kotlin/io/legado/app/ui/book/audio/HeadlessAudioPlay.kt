package io.legado.app.ui.book.audio

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.model.AudioPlayShared
import io.legado.app.ui.root.contentKey
import io.legado.app.ui.root.toRouteRef
import kotlinx.coroutines.CancellationException

/**
 * "最近媒体播放"触发的无头有声书起播 (定位对照无头朗读 [io.legado.app.ui.book.read.HeadlessReadAloud]):
 * 先按书登记内容会话并装载目录 ([AudioPlayShared.openPlayback] → 会话 ensureLoaded),
 * 再把地址交播放会话 ([AudioPlayShared.loadOrUpPlayUrl] 起服务), 无页面与 UI 态,
 * 播放与进度回写由服务侧会话承载。
 *
 * 会话终结解绑后重按时走同一条"先接后放", 同书复用已装载目标不重复拉取。
 *
 * 装载失败时本次不起播, "最近媒体播放"记录仍在, 下次按键重试
 * (对照无头朗读的未就绪处理)。
 *
 * @return false = 装载失败未发起起播 (调用方宿主按无任务收场)
 */
object HeadlessAudioPlay {

    suspend fun start(book: Book): Boolean {
        val ref = book.toRouteRef()
        // 进程内已有同书已接纳目标: 直接续播/重拉 (服务未运行时 loadPlayUrl 会重启服务)
        if (AudioPlayShared.acceptedIdentity == ref.contentKey &&
            !AudioPlayShared.chapterList.isNullOrEmpty()
        ) {
            // 绑定可能已随会话/页面释放: 起播前按当前目标确认接通
            AudioPlayShared.ensurePlaybackBinding()
            AudioPlayShared.loadOrUpPlayUrl()
            return true
        }
        // 先接: 登记内容会话并装载目录 (失败抛出, 取消必须重抛)
        val payload = try {
            AudioPlayShared.openPlayback(ref)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 无页面回写错误; 仅当绑定仍是本书时才解绑 (不杀后来请求的绑定)
            AudioPlayShared.releasePlaybackIfBoundTo(ref)
            AppLog.put("无头有声书: ${book.name} 装载失败\n${e.message}", e)
            return false
        }
        // null = 装载期间已被页面/新请求接管: 旧任务不得再起播或改状态
        if (payload == null) return false
        if (payload.chapterList.isEmpty()) {
            // 空目录不播: 同上只解自己的绑定
            AudioPlayShared.releasePlaybackIfBoundTo(ref)
            AppLog.put("无头有声书: ${payload.book.name} 目录为空")
            return false
        }
        // 后放: 页面可能并发退出并释放了绑定, 起播前再按当前目标确认接通 (同书复用已装载目标)
        AudioPlayShared.ensurePlaybackBinding()
        AudioPlayShared.loadOrUpPlayUrl()
        return true
    }
}
