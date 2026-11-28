package io.legado.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.AppLog
import io.legado.app.help.book.isAudio
import io.legado.app.help.config.AppConfig
import io.legado.app.model.AudioPlay
import io.legado.app.model.ReadAloud
import io.legado.app.service.AudioPlayService
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.book.read.HeadlessReadAloud
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.root.AppNavigatorProviders
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.isAudioPage
import io.legado.app.utils.LogUtils
import io.legado.app.utils.postEvent
import io.legado.app.utils.startForegroundServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch


/**
 * Created by GKF on 2018/1/6.
 * 监听耳机键
 */
class MediaButtonReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // false = 冷启动分派分支, 由 goAsync 的 PendingResult 在异步窗口结束后 abort;
        // 其余分支保持既有同步 abort 语义
        if (handleIntent(context, intent, coldStartDispatcher = ::dispatchColdStart) && isOrderedBroadcast) {
            abortBroadcast()
        }
    }

    /**
     * 媒体键冷启动分派: goAsync 短窗口内本地读偏好/按 URL 查书/按书配置选现有服务并立即
     * 分派, 书源/目录/正文/网络装载全部交目标 mediaPlayback 服务生命周期; 异步窗口内不做装载。
     * 返回后广播交互走 [PendingResult] (官方: finish 前可继续, ordered 用它 abort);
     * 本地查询/分派异常沿错误通道记录并撤销预登记, finish 恰好一次, 不重试不回退。
     */
    private fun dispatchColdStart(context: Context) {
        val ordered = isOrderedBroadcast
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            var token: Long? = null
            try {
                val book = HeadlessReadAloud.resolveColdStartBook() ?: return@launch
                val serviceIntent = if (book.isAudio) {
                    Intent(context, AudioPlayService::class.java)
                } else {
                    // 文本服务由 onCreate 识别发给本类的待接管项存活至接手; 服务类按目标书配置解析
                    val clazz = ReadAloud.aloudClassOf(book)
                    token = HeadlessReadAloud.registerServiceStart(book, clazz.name)
                    Intent(context, clazz)
                }
                context.startForegroundServiceCompat(serviceIntent.apply {
                    action = IntentAction.coldStart
                    putExtra("bookUrl", book.bookUrl)
                    token?.let { putExtra("token", it) }
                })
                if (ordered) pending.abortBroadcast()
            } catch (e: CancellationException) {
                token?.let { HeadlessReadAloud.unregisterServiceStart(it) }
                throw e
            } catch (e: Exception) {
                token?.let { HeadlessReadAloud.unregisterServiceStart(it) }
                AppLog.put("媒体键冷启动分派失败\n${e.message}", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {

        private const val TAG = "MediaButtonReceiver"

        fun handleIntent(
            context: Context,
            intent: Intent,
            coldStartDispatcher: ((Context) -> Unit)? = null,
        ): Boolean {
            val intentAction = intent.action
            if (Intent.ACTION_MEDIA_BUTTON == intentAction) {
                @Suppress("DEPRECATION")
                val keyEvent = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    ?: return false
                val keycode: Int = keyEvent.keyCode
                val action: Int = keyEvent.action
                if (action == KeyEvent.ACTION_DOWN) {
                    LogUtils.d(TAG, "Receive mediaButton event, keycode:$keycode")
                    return when (keycode) {
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> when {
                            AudioPlayService.isRun -> {
                                AudioPlay.prev()
                                true
                            }

                            BaseReadAloudService.isRun -> {
                                if (AppConfig.mediaButtonPerNext) {
                                    ReadAloud.prevChapter(context)
                                } else {
                                    ReadAloud.prevParagraph(context)
                                }
                                true
                            }

                            else -> readAloud(context, coldStartDispatcher = coldStartDispatcher)
                        }

                        KeyEvent.KEYCODE_MEDIA_NEXT -> when {
                            AudioPlayService.isRun -> {
                                AudioPlay.next()
                                true
                            }

                            BaseReadAloudService.isRun -> {
                                if (AppConfig.mediaButtonPerNext) {
                                    ReadAloud.nextChapter(context)
                                } else {
                                    ReadAloud.nextParagraph(context)
                                }
                                true
                            }

                            else -> readAloud(context, coldStartDispatcher = coldStartDispatcher)
                        }

                        KeyEvent.KEYCODE_MEDIA_STOP -> when {
                            AudioPlayService.isRun -> {
                                AudioPlay.stop()
                                true
                            }

                            BaseReadAloudService.isRun -> {
                                ReadAloud.stop(context)
                                true
                            }

                            else -> true
                        }

                        else -> readAloud(context, coldStartDispatcher = coldStartDispatcher)
                    }
                }
            }
            return true
        }

        fun readAloud(
            context: Context,
            isMediaKey: Boolean = true,
            coldStartDispatcher: ((Context) -> Unit)? = null,
        ): Boolean {
            return when {
                BaseReadAloudService.isRun -> {
                    if (BaseReadAloudService.isPlay()) {
                        ReadAloud.pause(context)
                        AudioPlay.pause()
                    } else {
                        ReadAloud.resume(context)
                        AudioPlay.resume()
                    }
                    true
                }

                AudioPlayService.isRun -> {
                    if (AudioPlayService.pause) {
                        AudioPlay.resume()
                    } else {
                        AudioPlay.pause()
                    }
                    true
                }

                isMediaKey && !AppConfig.readAloudByMediaButton -> true

                // AudioPlay/AudioDirect 在栈顶时由页面响应媒体键事件
                // getOrNull: 广播接收器在无界面 (仅前台服务) 时也会收到媒体键
                AppNavigatorProviders.getOrNull()?.currentRoute?.isAudioPage == true -> {
                    postEvent(EventBus.MEDIA_BUTTON, true)
                    true
                }

                // Reader 阅读页在栈顶时由页面响应媒体键事件 (对照原版 ReadBookActivity 分支
                // postEvent(EventBus.MEDIA_BUTTON, true) 语义, 桥接到 shared 阅读层处理)
                AppNavigatorProviders.getOrNull()?.currentRoute is AppRoute.Reader -> {
                    ReadBookEvents.postMediaButton(true)
                    true
                }

                else -> {
                    if (isMediaKey && coldStartDispatcher != null) {
                        // 无活动阅读页的媒体键冷启动: 交 receiver 的 goAsync 窗口本地选书并
                        // 立即分派现有媒体服务 (短暛本地查询, 不做装载); abort 交 PendingResult,
                        // 不由外层同步 abort
                        coldStartDispatcher(context)
                        return false
                    }
                    ReadAloud.upReadAloudClass()
                    // 无活动阅读页时从"最近媒体播放"记录的书无头起播 (朗读或有声书),
                    // 不打开阅读页; 阅读实例已挂接时由它接手开播/交页面切换
                    HeadlessReadAloud.start()
                    true
                }
            }
        }
    }

}
