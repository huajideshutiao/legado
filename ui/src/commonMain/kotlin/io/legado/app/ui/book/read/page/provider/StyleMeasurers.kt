package io.legado.app.ui.book.read.page.provider

import io.legado.app.ui.book.read.page.entities.column.InlineStyle

class StyleMeasurers(
    private val textSizePx: Float,
    private val letterSpacingPx: Float,
    private val fontPath: String,
    private val weight: Int,
) {
    private data class Key(val bold: Boolean, val scale: Float)

    private val cache = HashMap<Key, TextMeasurer>()

    operator fun get(style: InlineStyle?): TextMeasurer {
        val bold = style?.bold ?: false
        val scale = style?.scale ?: 1f
        return cache.getOrPut(Key(bold, scale)) {
            val size = textSizePx * scale
            val spacing = letterSpacingPx * scale
            TextMeasurerProviders.createOrNull(
                size, spacing, fontPath, if (bold) 700 else weight,
            ) ?: SimpleTextMeasurer(
                textSizePx = size,
                letterSpacingPx = spacing,
                descent = size * 0.2f,
            )
        }
    }
}
