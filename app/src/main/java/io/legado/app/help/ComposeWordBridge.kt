package io.legado.app.help

import androidx.emoji2.text.EmojiCompat

/**
 * AndroidX ui-text 词边界的 emoji 桥接判定。
 *
 * 与 ui-text 1.13.0 起的 WordIterator.shouldBridgeEmojiBoundary 同义：边界两侧至少一侧
 * 是 emoji 时才继续向同侧桥接，纯字母、数字、汉字边界一律保留分词器结果。
 * 由 ComposeWordBoundaryFix 在打包时注入引用，模块内没有 Kotlin 调用点。
 */
object ComposeWordBridge {

    @JvmStatic
    fun shouldBridge(text: CharSequence, start: Int, end: Int, offset: Int): Boolean {
        if (offset <= start || offset >= end) return false
        if (!EmojiCompat.isConfigured()) return false
        val emoji = EmojiCompat.get()
        if (emoji.loadState != EmojiCompat.LOAD_STATE_SUCCEEDED) return false
        val leftEmoji = emoji.getEmojiStart(text, offset - 1) != -1
        val rightEmoji = emoji.getEmojiStart(text, offset) != -1
        if (!leftEmoji && !rightEmoji) return false
        return (leftEmoji || isLetterOrDigitAt(text, start, end, offset - 1)) &&
            (rightEmoji || isLetterOrDigitAt(text, start, end, offset))
    }

    /** 与 ui-text 的口径一致：低位代理回退到码点起点后判断。 */
    private fun isLetterOrDigitAt(text: CharSequence, start: Int, end: Int, offset: Int): Boolean {
        if (offset < start || offset >= end) return false
        val index = if (
            Character.isLowSurrogate(text[offset]) &&
            offset > start &&
            Character.isHighSurrogate(text[offset - 1])
        ) offset - 1 else offset
        return Character.isLetterOrDigit(Character.codePointAt(text, index))
    }
}
