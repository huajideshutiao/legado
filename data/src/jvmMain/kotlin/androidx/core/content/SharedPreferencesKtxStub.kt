package androidx.core.content

import android.content.SharedPreferences

/** JVM 源集对 AndroidX Core KTX SharedPreferences.edit 扩展的兼容实现。 */
inline fun SharedPreferences.edit(
    commit: Boolean = false,
    action: SharedPreferences.Editor.() -> Unit,
) {
    val editor = edit()
    action(editor)
    if (commit) {
        editor.commit()
    } else {
        editor.apply()
    }
}
