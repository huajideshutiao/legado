package io.legado.app.help.extension

/** 宿主与扩展交互的 API 及其方法签名类型只能保留一个类身份。扩展实现类仍从各自包解析。 */
fun isSharedExtensionClass(name: String): Boolean =
    SHARED_EXTENSION_PREFIXES.any(name::startsWith)

private val SHARED_EXTENSION_PREFIXES = listOf(
    "eu.kanade.tachiyomi.source.",
    "eu.kanade.tachiyomi.animesource.",
    "eu.kanade.tachiyomi.network.",
    "eu.kanade.tachiyomi.util.",
    "kotlin.",
    "kotlinx.coroutines.",
    "kotlinx.serialization.",
    "okhttp3.",
    "okio.",
    "uy.kohesive.injekt.",
    "org.jsoup.",
    "android.",
    "androidx.preference.",
    "app.cash.quickjs.",
)
