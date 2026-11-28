package io.legado.app.ui.book.audio

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.isNotShelf
import io.legado.app.model.AudioPlayShared
import io.legado.app.ui.root.BookContentKey
import kotlinx.coroutines.CancellationException

/**
 * "最近媒体播放"触发的无头有声书起播 (定位对照无头朗读 [io.legado.app.ui.book.read.HeadlessReadAloud]):
 * 复用音频页同一装载通路 ([BookChapterLoader.upBook] 对账书源+拉目录 → [AudioPlayShared] 接纳/重置 →
 * [AudioPlayShared.loadOrUpPlayUrl] 起服务), 无页面与 UI 态, 播放与进度回写由服务侧会话承载。
 *
 * 装载跑在调用方作用域 (无独立无父作用域): 快捷方式链挂在共享起播协程, Android 冷启动
 * 挂在音频服务作用域。目录拉取失败时本次不起播, "最近媒体播放"记录仍在, 下次按键重试
 * (对照无头朗读的未就绪处理)。
 *
 * @return false = 装载失败未发起起播 (调用方宿主按无任务收场)
 */
object HeadlessAudioPlay {

    suspend fun start(book: Book): Boolean {
        // 进程内残留同书会话: 直接续播/重拉 (服务未运行时 loadPlayUrl 会重启服务)
        if (AudioPlayShared.book?.bookUrl == book.bookUrl &&
            AudioPlayShared.chapterList?.firstOrNull()?.bookUrl == book.bookUrl
        ) {
            AudioPlayShared.loadOrUpPlayUrl()
            return true
        }
        // 接纳代次快照 (冷启动链中请求书登记已递增): 装载期间共享内容被接管 (页面/新请求
        // 换书) 时, 门内原子 compare+commit 拒绝旧结果 —— 不接纳、不改共享书、不写最近记录、不起播
        val epoch = AudioPlayShared.contentSessionEpoch
        val payload = try {
            BookChapterLoader.upBook(book)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("无头有声书: ${book.name} 装载失败\n${e.message}", e)
            return false
        }
        if (payload.chapterList.isEmpty()) {
            AppLog.put("无头有声书: ${payload.book.name} 目录为空")
            return false
        }
        // 门内原子 compare+commit (无分离的先查后写窗口); null = 已被新目标接管, 按让位收场
        AudioPlayShared.conditionalAcceptAndReset(
            expectedEpoch = epoch,
            key = BookContentKey(payload.book.bookUrl, payload.book.origin),
            book = payload.book,
            source = payload.source,
            loadedChapterList = payload.chapterList,
        ) ?: return false
        AudioPlayShared.loadOrUpPlayUrl()
        return true
    }
}
