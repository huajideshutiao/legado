package io.legado.app.ui.book.read.page.entities.column

data class InlineStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val script: Int = 0,
    val scale: Float = 1f,
    val color: Int? = null,
)
