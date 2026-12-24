package io.legado.app.utils

data class CssDeclaration(
    val name: String,
    val value: String,
    val important: Boolean,
)

private val CSS_COMMENT_REGEX = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
private val CSS_IMPORTANT_SUFFIX = Regex("""!\s*important\s*$""", RegexOption.IGNORE_CASE)

fun splitCssImportant(rawValue: String): Pair<String, Boolean> {
    val match = CSS_IMPORTANT_SUFFIX.find(rawValue) ?: return rawValue.trim() to false
    return rawValue.substring(0, match.range.first).trim() to true
}

fun parseCssDeclarations(style: String): List<CssDeclaration> {
    if (style.isBlank()) return emptyList()
    val cleaned = CSS_COMMENT_REGEX.replace(style, "")
    val parts = ArrayList<String>()
    val sb = StringBuilder(cleaned.length)
    var quote = '\u0000'
    var depth = 0
    for (c in cleaned) {
        when {
            quote != '\u0000' -> {
                sb.append(c)
                if (c == quote) quote = '\u0000'
            }
            c == '"' || c == '\'' -> {
                quote = c
                sb.append(c)
            }
            c == '(' -> {
                depth++
                sb.append(c)
            }
            c == ')' -> {
                if (depth > 0) depth--
                sb.append(c)
            }
            c == ';' && depth == 0 -> {
                parts.add(sb.toString())
                sb.setLength(0)
            }
            else -> sb.append(c)
        }
    }
    if (sb.isNotEmpty()) parts.add(sb.toString())
    val out = ArrayList<CssDeclaration>(parts.size)
    for (part in parts) {
        val colon = part.indexOf(':')
        if (colon < 0) continue
        val name = part.substring(0, colon).trim().lowercase()
        if (name.isEmpty()) continue
        val (value, important) = splitCssImportant(part.substring(colon + 1))
        out.add(CssDeclaration(name, value, important))
    }
    return out
}

fun resolveCssDeclaration(
    declarations: List<CssDeclaration>,
    property: String,
): CssDeclaration? {
    var resolved: CssDeclaration? = null
    for (declaration in declarations) {
        if (declaration.name != property) continue
        if (resolved?.important == true && !declaration.important) continue
        resolved = declaration
    }
    return resolved
}

data class CssImageDimensions(
    val width: String?,
    val height: String?,
)

private val CSS_IMAGE_DIMENSION_NUMBER = Regex("""^\+?(?:\d+(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d+)?$""")
private val CSS_IMAGE_DIMENSION_KEYWORDS = setOf(
    "auto", "inherit", "initial", "unset", "revert", "revert-layer",
    "min-content", "max-content", "fit-content",
)

private fun isValidCssImageDimensionValue(value: String): Boolean {
    val v = value.trim().lowercase()
    if (v in CSS_IMAGE_DIMENSION_KEYWORDS) return true
    if (v.endsWith("%")) {
        val number = v.dropLast(1)
        if (!CSS_IMAGE_DIMENSION_NUMBER.matches(number)) return false
        val pct = number.toFloatOrNull() ?: return false
        return pct.isFinite() && pct > 0f && pct <= 100f
    }
    val number = if (v.endsWith("px")) v.dropLast(2) else v
    if (!CSS_IMAGE_DIMENSION_NUMBER.matches(number)) return false
    val px = number.toFloatOrNull() ?: return false
    return px.isFinite() && px > 0f
}

private fun resolvedCssImageDimension(
    declarations: List<CssDeclaration>,
    property: String,
): String? {
    val value = resolveCssDeclaration(declarations, property)?.value?.trim() ?: return null
    return value.takeUnless { it.lowercase() in CSS_IMAGE_DIMENSION_KEYWORDS }
}

fun resolveCssImageDimensions(style: String): CssImageDimensions {
    val declarations = parseCssDeclarations(style).filter {
        (it.name == "width" || it.name == "height") && isValidCssImageDimensionValue(it.value)
    }
    return CssImageDimensions(
        width = resolvedCssImageDimension(declarations, "width"),
        height = resolvedCssImageDimension(declarations, "height"),
    )
}
