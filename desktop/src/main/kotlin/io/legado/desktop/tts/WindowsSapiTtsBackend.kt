package io.legado.desktop.tts

import com.sun.jna.Function
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.COM.COMException
import com.sun.jna.platform.win32.COM.COMInvokeException
import com.sun.jna.platform.win32.COM.COMLateBindingObject
import com.sun.jna.platform.win32.COM.COMUtils
import com.sun.jna.platform.win32.COM.IDispatch
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.OaIdl
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.OleAuto
import com.sun.jna.platform.win32.Variant
import com.sun.jna.platform.win32.Variant.VARIANT
import com.sun.jna.platform.win32.WinDef
import io.legado.app.constant.AppLog
import io.legado.app.help.tts.SystemTtsVoice
import io.legado.app.utils.ignoreError
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Windows 系统 TTS 后端: JNA 直调 SAPI 自动化接口 (`SAPI.SpVoice` / ISpeechVoice)。
 *
 * 相比原先每句起一个 powershell 进程, 这里全程复用一个 COM 对象: 无进程启动开销、
 * 能真暂停、能用 Status.InputWordPosition 拿词边界进度。
 *
 * SAPI 的 SpVoice 是 `[local]` 对象, 不能跨 apartment 调用, 所以所有 COM 调用都串行
 * 派发到本类自己的 [comThread] 上执行。
 */
internal class WindowsSapiTtsBackend : DesktopTtsBackend {

    override val id: String = "sapi"
    override val supportsPause: Boolean = true
    override val supportsWordProgress: Boolean = true

    /** COM 调用队列, 每个任务都在 [comThread] 上跑。 */
    private val tasks = ArrayBlockingQueue<Runnable>(64)

    private val alive = AtomicBoolean(true)

    /** SpVoice 包装, 只允许在 [comThread] 上访问; 建不出来时为 null, 下次用到时重试。 */
    private var voice: SpVoice? = null

    /** 当前朗读代号, 每次 speak 自增; 轮询线程用它判断自己是否已过期。 */
    private val generation = AtomicLong(0)

    private val comThread = Thread({ comLoop() }, "sapi-tts-com").apply {
        isDaemon = true
        start()
    }

    private fun comLoop() {
        Ole32.INSTANCE.CoInitializeEx(Pointer.NULL, Ole32.COINIT_APARTMENTTHREADED)
        try {
            while (alive.get()) {
                val task = tasks.poll(200, TimeUnit.MILLISECONDS) ?: continue
                try {
                    task.run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.put("SAPI COM 任务执行失败", e)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            ignoreError { voice?.release() }
            voice = null
            Ole32.INSTANCE.CoUninitialize()
        }
    }

    /**
     * 取 COM 对象, 没有就现建 (只在 [comThread] 上调用)。
     *
     * 建不出来不记死: COM 对象只管一份, 失败后下次用到时再建 —— SAPI 对象建不出来常是一次性的
     * 环境原因 (COM 未就绪 / 系统忙), 记死会让本次运行内再也读不出声。
     */
    private fun voiceOrCreate(): SpVoice? {
        voice?.let { return it }
        return runCatching { SpVoice() }.onFailure {
            AppLog.put("SAPI 语音对象创建失败", it)
        }.getOrNull()?.also { voice = it }
    }

    /** 把任务派到 COM 线程并等结果; 取不到 COM 对象/没排上队/超时返回 null。 */
    private fun <T> onCom(timeoutMs: Long = 5000, block: (SpVoice) -> T): T? {
        if (!alive.get()) return null
        var result: T? = null
        val done = CountDownLatch(1)
        val ok = tasks.offer(Runnable {
            try {
                voiceOrCreate()?.let { result = runCatching { block(it) }.getOrNull() }
            } finally {
                done.countDown()
            }
        })
        if (!ok) return null
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        return result
    }

    /**
     * 不等结果地派发到 COM 线程; 返回 false 表示任务没进队列 (已关闭 / 队列满)。
     *
     * COM 对象建不出来、或任务执行里抛了异常时调 [onFailed]: 每段朗读必须恰好有一次终止事件,
     * 不得静默丢掉 (被后一次朗读顶掉的段落不会走到这里, 它本来就不该再报事件)。
     */
    private fun offerCom(onFailed: () -> Unit, block: (SpVoice) -> Unit): Boolean {
        if (!alive.get()) return false
        return tasks.offer(Runnable {
            val sp = voiceOrCreate()
            if (sp == null) {
                onFailed()
            } else {
                try {
                    block(sp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.put("SAPI 朗读任务执行失败", e)
                    onFailed()
                }
            }
        })
    }

    /** 不等结果地派发 (用于 stop/pause 这类要求低延迟的路径)。 */
    private fun postCom(block: (SpVoice) -> Unit) {
        if (!alive.get()) return
        tasks.offer(Runnable { voice?.let { ignoreError { block(it) } } })
    }

    /** 探测: COM 对象能建出来就算可用 (建不出来不记死, 下次调用再试)。 */
    // 最长阻塞 5s, 只应在后台线程调 (DesktopSystemTtsEngine 启动或用到时探, 不落 EDT)
    fun isAvailable(): Boolean = onCom { true } == true

    override fun voices(): List<SystemTtsVoice> = onCom { it.enumVoices() } ?: emptyList()

    override fun speak(text: String, rate: Float, voiceId: String?, utteranceId: String, listener: TtsBackendListener) {
        val gen = generation.incrementAndGet()
        val accepted = offerCom(
            onFailed = {
                if (generation.get() == gen) listener.onError(utteranceId, ERROR_SPEAK_FAILED)
            },
        ) { sp ->
            if (generation.get() != gen) return@offerCom
            // 对照原版 Android TTS: 段间串行推进用 QUEUE_ADD 追加队列, 只有主动跳段才 flush。
            // 这里同样不在 speak 里带 PURGEBEFORESPEAK —— 实测带 PURGE 时 SAPI 每次 speak
            // 都复用同一个 stream 号, Status.CurrentStreamNumber 在新段开读前短暂停留在上一段
            // 的 DONE 值, 新段的轮询线程会把"还没开始读"误判成"已读完"并提前 onDone,
            // 段被瞬间 purge 跳过 (现象: 只听到章节标题, 正文全部被静默消费)。
            // 需要打断当前段的路径 (stop / nextParagraph / prevParagraph / 切章重开) 都先经
            // [stop] 显式 purge, 串行推进的上一段已 DONE, 新段自然排在队尾且 stream 号递增。
            // IS_NOT_XML 避免正文里的尖括号被当标记
            sp.applyVoice(voiceId)
            if (generation.get() != gen) return@offerCom
            sp.setRate(rateToSapi(rate))
            listener.onStart(utteranceId)
            val flags = SPF_ASYNC or SPF_IS_NOT_XML
            val stream = runCatching { sp.speak(text, flags) }.getOrNull()
            if (stream == null) {
                listener.onError(utteranceId, ERROR_SPEAK_FAILED)
            } else {
                startProgressPoll(gen, stream, text.length, utteranceId, listener)
            }
        }
        // 任务没排上队 (已关闭 / 队列满): 如实上报, 不让这一段静默消失
        if (!accepted) listener.onError(utteranceId, ERROR_SPEAK_FAILED)
    }

    /**
     * 轮询 Status 推进词边界并侦测朗读结束。
     *
     * SAPI 自动化接口没有回调事件可用 (事件走 ISpNotifySource, 需要窗口消息或原始 vtable),
     * 所以用 50ms 轮询: 对跟读高亮足够, 每次只读几个整型属性开销很低。
     *
     * RunningState 实测三态: 2=朗读中, 0=已暂停, 1=读完。必须判 DONE 位而非"非朗读中",
     * 否则暂停会被误判成读完, 上层直接跳去下一段。
     */
    private fun startProgressPoll(
        gen: Long,
        streamNumber: Int,
        textLength: Int,
        utteranceId: String,
        listener: TtsBackendListener,
    ) {
        Thread({
            var lastStart = -1
            // 本段是否已被观察到进入"朗读中"状态。实测 SAPI 段末有 IS_SPEAKING|DONE 同时置位
            // 的过渡态 (RunningState=3), 且段间切换时上一段的 DONE 残留可能被新段轮询读到 ——
            // 必须等本段真正开始朗读后才接受 DONE, 且 DONE 时须已离开朗读中状态, 否则段落会
            // 被提前判完 (表现: 第一段标题读完, 其余段落全部被瞬间跳过)。
            var startedSpeaking = false
            while (alive.get() && generation.get() == gen) {
                val st = onCom(timeoutMs = 2000) { it.status() } ?: break
                if (generation.get() != gen) return@Thread
                // 本段已被后来的 speak 顶掉 (stop/跳段 purge 或新段 stream 接管)
                if (st.currentStream > streamNumber) break
                // currentStream 追上本段才说明 SAPI 已经开始读它
                if (st.currentStream == streamNumber) {
                    if ((st.running and SPRS_IS_SPEAKING) != 0) {
                        startedSpeaking = true
                    }
                    if (st.wordLength > 0 && st.wordPos != lastStart) {
                        lastStart = st.wordPos
                        val end = (st.wordPos + st.wordLength).coerceAtMost(textLength)
                        listener.onWord(utteranceId, st.wordPos, end)
                    }
                    if (startedSpeaking && (st.running and SPRS_DONE) != 0 &&
                        (st.running and SPRS_IS_SPEAKING) == 0
                    ) {
                        if (generation.get() == gen) listener.onDone(utteranceId)
                        return@Thread
                    }
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
        }, "sapi-tts-poll-$utteranceId").apply {
            isDaemon = true
            start()
        }
    }

    override fun pause(): Boolean {
        postCom { it.pause() }
        return true
    }

    override fun resume(): Boolean {
        postCom { it.resume() }
        return true
    }

    override fun stop() {
        // 先让轮询线程失效, 再 purge, 保证不会漏出 onDone
        generation.incrementAndGet()
        postCom { it.purge() }
    }

    override fun shutdown() {
        if (!alive.compareAndSet(true, false)) return
        generation.incrementAndGet()
        tasks.offer(Runnable { voice?.let { ignoreError { it.purge() } } })
        comThread.interrupt()
    }

    /**
     * 倍率 → SAPI Rate。
     *
     * SAPI Rate 是指数刻度 (实测本机 Rate 3≈1.42x, 6≈1.96x, 10≈3.03x, -6≈0.53x),
     * 所以按 `rate = log2(倍率) * 10 / log2(3.03)` 反解, 而非线性映射。
     */
    private fun rateToSapi(multiplier: Float): Int {
        val m = multiplier.coerceIn(0.1f, 4.0f)
        if (m == 1.0f) return 0
        val steps = (Math.log(m.toDouble()) / Math.log(2.0)) * (10.0 / (Math.log(3.03) / Math.log(2.0)))
        return Math.round(steps).toInt().coerceIn(-10, 10)
    }

    /** Status 快照 (在 COM 线程读出, 跨线程传值)。 */
    private class StatusSnapshot(
        val running: Int,
        val wordPos: Int,
        val wordLength: Int,
        val currentStream: Int,
    )

    /**
     * `SAPI.SpVoice` 的 IDispatch 晚绑定包装。
     */
    private class SpVoice : COMLateBindingObject("SAPI.SpVoice", false) {

        private var selectedVoiceId: String? = null
        private var missingVoiceId: String? = null

        fun speak(text: String, flags: Int): Int =
            invoke("Speak", VARIANT(text), VARIANT(flags))?.intValue() ?: -1

        fun setRate(rate: Int) = setProperty("Rate", rate)

        fun pause() = invokeNoReply("Pause")

        fun resume() = invokeNoReply("Resume")

        /** 空文本 + PURGEBEFORESPEAK 是 SAPI 的标准取消手法。 */
        fun purge() {
            invoke("Speak", VARIANT(""), VARIANT(SPF_ASYNC or SPF_PURGEBEFORESPEAK))
        }

        fun status(): StatusSnapshot {
            val st = getAutomationProperty("Status")
            val w = Wrapped(st)
            return try {
                StatusSnapshot(
                    running = w.int("RunningState"),
                    wordPos = w.int("InputWordPosition"),
                    wordLength = w.int("InputWordLength"),
                    currentStream = w.int("CurrentStreamNumber"),
                )
            } finally {
                ignoreError { w.release() }
            }
        }

        fun enumVoices(): List<SystemTtsVoice> {
            val col = Wrapped(getAutomationProperty("GetVoices"))
            val list = try {
                val n = col.int("Count")
                (0 until n).mapNotNull { i ->
                    val tok = Wrapped(col.item(i) ?: return@mapNotNull null)
                    try {
                        val tokenId = try { tok.str("Id") } catch (_: COMException) { return@mapNotNull null }
                        val desc = try { tok.str("GetDescription") } catch (_: COMException) { null }
                        val lang = try { tok.strCall("GetAttribute", "Language") } catch (_: COMException) { null }
                        SystemTtsVoice(
                            id = tokenId,
                            name = desc ?: tokenId.substringAfterLast('\\'),
                            locale = lang?.let { lcidToLocale(it) },
                        )
                    } finally {
                        ignoreError { tok.release() }
                    }
                }
            } finally {
                ignoreError { col.release() }
            }
            selectedVoiceId?.let { sel ->
                if (list.none { it.id == sel }) missingVoiceId = sel
            }
            missingVoiceId?.let { miss ->
                if (list.any { it.id == miss }) missingVoiceId = null
            }
            return list
        }

        fun applyVoice(voiceId: String?) {
            val target = voiceId?.takeIf { it != missingVoiceId }
            if (target == selectedVoiceId) return
            if (target != null) {
                if (applyToken(target)) {
                    selectedVoiceId = target
                    return
                }
                missingVoiceId = target
            }
            if (selectedVoiceId != null) {
                restoreDefault()
            }
            selectedVoiceId = null
        }

        private fun applyToken(id: String): Boolean {
            val token = SpeechObjectToken()
            try {
                try {
                    token.setId(id)
                } catch (e: COMException) {
                    if (!isTokenMissing(e)) throw e
                    return false
                }
                putRefVoice(token.getIDispatch())
                return true
            } finally {
                ignoreError { token.release() }
            }
        }

        private fun restoreDefault() {
            val voiceToken = getAutomationProperty("Voice")
                ?: throw COMException("SAPI voice token unavailable")
            val cur = Wrapped(voiceToken)
            try {
                val currentId = cur.str("Id")
                val category = cur.obj("Category")
                    ?: throw COMException("SAPI voice category unavailable")
                val cat = Wrapped(category)
                val defaultId = try {
                    cat.str("Default")
                } finally {
                    ignoreError { cat.release() }
                }
                if (currentId != defaultId && !applyToken(defaultId)) {
                    throw COMException("Failed to restore SAPI default voice")
                }
            } finally {
                ignoreError { cur.release() }
            }
        }

        /**
         * `Voice` 是 by-reference 属性, 必须用 DISPATCH_PROPERTYPUTREF 且带
         * DISPID_PROPERTYPUT 具名实参, 普通 setProperty 会报 0x80020003。
         */
        private fun putRefVoice(token: IDispatch) {
            val disp = getIDispatch()
            val dispId = OaIdl.DISPIDByReference()
            val lcid = WinDef.LCID(0x0409L)
            val hr = disp.GetIDsOfNames(
                Guid.REFIID(Guid.IID_NULL),
                arrayOf(WString("Voice")),
                1,
                lcid,
                dispId,
            )
            COMUtils.checkRC(hr)
            val arg = VARIANT().apply { setValue(Variant.VT_DISPATCH, token) }
            val params = OleAuto.DISPPARAMS.ByReference().apply {
                setArgs(arrayOf(arg))
                setRgdispidNamedArgs(arrayOf(OaIdl.DISPID_PROPERTYPUT))
                write()
            }
            val invoked = disp.Invoke(
                dispId.value,
                Guid.REFIID(Guid.IID_NULL),
                lcid,
                WinDef.WORD(OleAuto.DISPATCH_PROPERTYPUTREF.toLong()),
                params,
                null,
                null,
                null,
            )
            COMUtils.checkRC(invoked)
        }
    }

    private class Wrapped(val dispatch: IDispatch) : COMLateBindingObject(dispatch) {
        fun int(name: String): Int = getIntProperty(name)
        fun str(name: String): String = getStringProperty(name)
        fun obj(name: String): IDispatch? = getAutomationProperty(name)
        fun item(index: Int): IDispatch? = getAutomationProperty("Item", VARIANT(index))

        fun strCall(name: String, arg: String): String? {
            val input = VARIANT(arg)
            try {
                val result = invoke(name, input)
                return try {
                    result.stringValue()
                } finally {
                    OleAuto.INSTANCE.VariantClear(result)
                }
            } finally {
                OleAuto.INSTANCE.VariantClear(input)
            }
        }
    }

    private class SpeechObjectToken : COMLateBindingObject(Guid.CLSID(CLSID_SPOBJECT_TOKEN), false) {
        fun setId(id: String) {
            val arg = VARIANT(id)
            try {
                invokeNoReply("SetId", arg)
            } finally {
                OleAuto.INSTANCE.VariantClear(arg)
            }
        }
    }

    private companion object {
        const val SPF_ASYNC = 0x0001
        const val SPF_PURGEBEFORESPEAK = 0x0002
        const val SPF_IS_NOT_XML = 0x0010

        /** RunningState 位: 1=读完, 2=朗读中; 暂停时两位都不置 (实测为 0);
         * 段末过渡时可能 3=朗读中|读完 同时置位。 */
        const val SPRS_DONE = 0x1
        const val SPRS_IS_SPEAKING = 0x2
        const val POLL_INTERVAL_MS = 50L

        /** 本段没能交给系统语音: COM 对象建不出来 / 任务未排上队列 / 调用失败。 */
        const val ERROR_SPEAK_FAILED = -3

        private const val CLSID_SPOBJECT_TOKEN = "{EF411752-3736-4CB4-9C8C-8EF4CCB58EFE}"
        private const val LOCALE_NAME_MAX_LENGTH = 85

        private val TOKEN_MISSING_CODES = setOf(
            0x8004503AL.toInt(), // SPERR_NOT_FOUND
            0x80045045L.toInt(), // SPERR_TOKEN_DELETED
            0x80045041L.toInt(), // SPERR_INVALID_TOKEN_ID
            0x80070002L.toInt(), // HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND)
        )

        private val lcidToLocaleName = NativeLibrary.getInstance("kernel32")
            .getFunction("LCIDToLocaleName", Function.ALT_CONVENTION)

        private fun isTokenMissing(e: COMException): Boolean {
            val scode = (e as? COMInvokeException)?.getScode()
            return TOKEN_MISSING_CODES.any { e.matchesErrorCode(it) || (scode != null && scode == it) }
        }

        fun lcidToLocale(hex: String): String? {
            val lcid = hex.trim().substringBefore(';').toIntOrNull(16) ?: return null
            val buffer = CharArray(LOCALE_NAME_MAX_LENGTH)
            val length = lcidToLocaleName.invokeInt(arrayOf(lcid, buffer, LOCALE_NAME_MAX_LENGTH, 0))
            return if (length > 0) buffer.concatToString(0, length - 1) else null
        }
    }
}
