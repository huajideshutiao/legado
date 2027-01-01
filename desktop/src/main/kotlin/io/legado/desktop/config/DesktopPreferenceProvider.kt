package io.legado.desktop.config

import io.legado.app.constant.AppLog
import io.legado.app.help.config.PreferenceChangeNotifier
import io.legado.app.help.config.PreferenceProvider
import io.legado.app.help.config.decodePreferenceMap
import io.legado.app.help.storage.FilesJsonStore
import io.legado.app.utils.encodeAnyMap
import kotlinx.coroutines.CancellationException

class DesktopPreferenceProvider : PreferenceProvider {

    private val lock = Any()

    private val cachedValues: MutableMap<String, Any?> by lazy { loadValues() }

    override fun getString(key: String, default: String): String =
        asStringValue(key) ?: default

    override fun getStringOrNull(key: String): String? = asStringValue(key)

    override fun getInt(key: String, default: Int): Int {
        val value = valueOf(key)
        return when (value) {
            is Int -> value
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else default
            is String -> value.toIntOrNull() ?: default
            else -> default
        }
    }

    override fun getBoolean(key: String, default: Boolean): Boolean {
        val value = valueOf(key)
        return when (value) {
            is Boolean -> value
            is String -> when (value) {
                "true" -> true
                "false" -> false
                else -> default
            }
            else -> default
        }
    }

    override fun getLong(key: String, default: Long): Long {
        val value = valueOf(key)
        return when (value) {
            is Long -> value
            is Int -> value.toLong()
            is String -> value.toLongOrNull() ?: default
            else -> default
        }
    }

    override fun getFloat(key: String, default: Float): Float {
        val value = valueOf(key)
        return when {
            value is Float -> value
            value is Double -> value.toFloat()
            value is Int -> value.toFloat()
            value is Long -> value.toFloat()
            value is String -> value.toFloatOrNull() ?: default
            else -> default
        }
    }

    override fun putString(key: String, value: String?) {
        if (value == null) {
            remove(key)
            return
        }
        synchronized(lock) {
            cachedValues[key] = value
            persistLocked()
        }
        notifyChanged(key)
    }

    override fun putInt(key: String, value: Int) = putValue(key, value)

    override fun putBoolean(key: String, value: Boolean) = putValue(key, value)

    override fun putLong(key: String, value: Long) = putValue(key, value)

    override fun putFloat(key: String, value: Float) = putValue(key, value)

    override fun remove(key: String) {
        synchronized(lock) {
            if (cachedValues.remove(key) != null) {
                persistLocked()
            }
        }
        notifyChanged(key)
    }

    override fun contains(key: String): Boolean =
        valueOf(key) != null

    override fun getAll(): Map<String, *> = synchronized(lock) {
        cachedValues.toMap()
    }

    override fun addPreferenceChangeListener(listener: (key: String) -> Unit): () -> Unit {
        notifier.add(listener)
        return { notifier.remove(listener) }
    }

    private val notifier = PreferenceChangeNotifier()

    private fun notifyChanged(key: String) = notifier.notifyChanged(key)

    private fun putValue(key: String, value: Any) {
        synchronized(lock) {
            cachedValues[key] = value
            persistLocked()
        }
        notifyChanged(key)
    }

    private fun valueOf(key: String): Any? = synchronized(lock) {
        cachedValues[key]
    }

    /** 值的非字符串形态取字符串形 (数字/布尔 toString 即字面内容)。 */
    private fun asStringValue(key: String): String? {
        val value = valueOf(key) ?: return null
        return when (value) {
            is String -> value
            is Boolean, is Number -> value.toString()
            else -> null
        }
    }

    /** 键值文件不存在/读不出即空表启动 (首次运行本就无内容, 非异常状态)。 */
    private fun loadValues(): MutableMap<String, Any?> {
        val json = FilesJsonStore.readText(PREF_CONFIG_FILE_NAME) ?: return linkedMapOf()
        return try {
            decodePreferenceMap(json)
        } catch (e: IllegalArgumentException) {
            AppLog.put("配置文件解析失败, 按空配置启动: $PREF_CONFIG_FILE_NAME", e)
            linkedMapOf()
        }
    }

    /** 整份回写键值 JSON (调用方已持 [lock]; 失败由 FilesJsonStore 记日志, 此处不再抛)。 */
    private fun persistLocked() {
        try {
            FilesJsonStore.writeText(PREF_CONFIG_FILE_NAME, encodeAnyMap(cachedValues))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("配置写入失败: $PREF_CONFIG_FILE_NAME\n${e.message}", e)
        }
    }

    companion object {
        const val PREF_CONFIG_FILE_NAME = "pref_config.json"
    }
}
