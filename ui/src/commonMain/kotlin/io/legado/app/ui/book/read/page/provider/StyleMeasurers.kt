package io.legado.app.ui.book.read.page.provider

import io.legado.app.ui.book.read.page.entities.column.InlineStyle

/**
 * 按 (粗体, 斜体, 字号档位) 分配独立 [TextMeasurer] 的缓存。
 *
 * **非线程安全**：内部 `HashMap` 无锁，且它持有的 [TextMeasurer] 底层是 `TextPaint` /
 * Skia `Font` 与 `BreakIterator`，这些都不是线程安全的（见 [TextMeasurer] 的并发契约）。
 * 因此约定「一个 worker 一个实例」，由 `SimpleChapterLayout` 在单次 `layout()` 内顺序使用；
 * 不要跨协程共享，也不要把它挂到并行排版的多个 worker 上，否则会损坏 HashMap 并让
 * 底层度量器/ICU 迭代器互相踩踏。
 */
class StyleMeasurers(
    private val textSizePx: Float,
    private val letterSpacingPx: Float,
    private val fontPath: String,
    private val weight: Int,
) {
    /** 规范化后的键: 粗体已折算进 [weight], 配置本身 700 时 bold 真假命中同一实例。 */
    private data class Key(val weight: Int, val italic: Boolean, val scale: Float)

    private val cache = HashMap<Key, TextMeasurer>()

    operator fun get(style: InlineStyle?): TextMeasurer {
        val bold = style?.bold ?: false
        val italic = style?.italic ?: false
        val scale = style?.scale ?: 1f
        val effectiveWeight = if (bold) BOLD_WEIGHT else weight
        return cache.getOrPut(Key(effectiveWeight, italic, scale)) {
            TextMeasurerProviders.createOrFallback(
                textSizePx * scale, letterSpacingPx * scale, fontPath, effectiveWeight, italic,
            )
        }
    }

    private companion object {
        const val BOLD_WEIGHT = 700
    }
}
