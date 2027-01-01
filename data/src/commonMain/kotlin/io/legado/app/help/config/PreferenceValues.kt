package io.legado.app.help.config

import io.legado.app.constant.PreferKey
import io.legado.app.utils.KS_JSON
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject

// JSON 不区分 Int 和 Long；这些键即使值很小，Android 也按 Long 读取。
internal fun preferenceInteger(key: String, value: Long): Number = when (key) {
    PreferKey.remoteServerId, LocalConfigKeys.appVersionCode,
    LocalConfigKeys.lastBackup, LocalConfigKeys.lastCacheCleanup -> value
    else -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else value
}

internal fun preferenceValue(key: String, value: Any?): Any? = when (value) {
    is String, is Boolean, is Float -> value
    is Int -> preferenceInteger(key, value.toLong())
    is Long -> preferenceInteger(key, value)
    is Double -> value.toFloat()
    JsonNull -> null
    is JsonPrimitive -> when {
        value.isString -> value.content
        else -> value.booleanOrNull ?: value.content.toLongOrNull()?.let { preferenceInteger(key, it) }
            ?: value.float
    }
    else -> null
}

fun decodePreferenceMap(json: String): MutableMap<String, Any?> {
    val result = linkedMapOf<String, Any?>()
    for ((key, value) in KS_JSON.parseToJsonElement(json).jsonObject) {
        preferenceValue(key, value)?.let { result[key] = it }
    }
    return result
}

internal fun PreferenceProvider.putPrefByType(key: String, value: Any?) {
    when (value) {
        is String -> putString(key, value)
        is Boolean -> putBoolean(key, value)
        is Int -> putInt(key, value)
        is Long -> putLong(key, value)
        is Float -> putFloat(key, value)
    }
}
