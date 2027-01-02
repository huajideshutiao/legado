package io.legado.desktop.tts

import io.legado.app.help.tts.SystemTtsVoice

/**
 * 后端朗读事件, 每次 [DesktopTtsBackend.speak] 必须恰好触发一次终止事件 (done/error)。
 */
interface TtsBackendListener {
    fun onStart(utteranceId: String)

    /** 词边界进度, 偏移基于传入 speak 的文本; 仅 Windows SAPI 提供。 */
    fun onWord(utteranceId: String, start: Int, end: Int)

    fun onDone(utteranceId: String)

    fun onError(utteranceId: String, code: Int)
}

/**
 * 平台 TTS 后端: 探测可用性 → 枚举音色 → 异步朗读。
 *
 * [speak] 立即返回, 朗读在后端自有线程进行。
 */
interface DesktopTtsBackend {

    /** 后端标识, 用于日志与错误提示。 */
    val id: String

    /** 是否支持真暂停 (Windows SAPI 支持; 命令行后端只能停止后重读)。 */
    val supportsPause: Boolean

    /** 是否提供词边界进度。 */
    val supportsWordProgress: Boolean

    /** 实时枚举可选音色并刷新缓存。 */
    fun voices(): List<SystemTtsVoice>

    /** 异步朗读一段文本 (voiceId 为本段选中的音色快照, null 为系统默认), 内部先中止上一段。 */
    fun speak(text: String, rate: Float, voiceId: String?, utteranceId: String, listener: TtsBackendListener)

    /** 暂停, 返回 false 表示本后端不支持 (调用方应降级为 stop)。 */
    fun pause(): Boolean

    /** 恢复, 返回 false 表示本后端不支持。 */
    fun resume(): Boolean

    /** 立即停止, 不触发终止回调。 */
    fun stop()

    /** 释放资源。 */
    fun shutdown()
}
