package androidx.core.net

import android.net.Uri

/** JVM 源集对 AndroidX Core KTX 的 String.toUri 扩展兼容实现。 */
inline fun String.toUri(): Uri = Uri.parse(this)
