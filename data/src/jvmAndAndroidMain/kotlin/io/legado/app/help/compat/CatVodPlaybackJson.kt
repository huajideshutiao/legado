package io.legado.app.help.compat

import androidx.core.net.toUri
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking

/** JVM/Android Node callback 对 TVBox getPlayInfo schema 的适配。 */
object CatVodPlaybackJson {

    private const val FAILURE_RESPONSE = "{\"success\":false,\"code\":-1}"

    fun get(flag: String, id: String): String {
        val snapshot = runBlocking { CatVodPlaybackProviders.snapshot() } ?: return FAILURE_RESPONSE
        val fileName = if (id.isNotEmpty()) fileName(id) else fileName(snapshot.url)
        return JsonObject().apply {
            addProperty("title", snapshot.title)
            addProperty("episodeName", snapshot.episodeName)
            addProperty("fileName", fileName)
            addProperty("flag", flag)
            addProperty("id", id)
            addProperty("url", snapshot.url)
            addProperty("key", snapshot.key)
            addProperty("position", snapshot.position)
            addProperty("duration", snapshot.duration)
        }.toString()
    }

    private fun fileName(value: String): String {
        if (value.isEmpty()) return ""
        return try {
            value.toUri().getLastPathSegment()?.takeIf { it.isNotEmpty() } ?: value
        } catch (_: Exception) {
            value
        }
    }
}
