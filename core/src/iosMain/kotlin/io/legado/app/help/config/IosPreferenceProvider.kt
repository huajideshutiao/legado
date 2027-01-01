package io.legado.app.help.config

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.Foundation.NSBundle
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDefaultsDidChangeNotification

class IosPreferenceProvider(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults
) : PreferenceProvider {

    override fun getString(key: String, default: String): String {
        return defaults.stringForKey(key) ?: default
    }

    override fun getStringOrNull(key: String): String? =
        // stringForKey 对不存在的 key 返回 null, 直接透传
        defaults.stringForKey(key)

    override fun getInt(key: String, default: Int): Int {
        // integerForKey 返回 NSInteger (Long), 截断为 Int; 不存在的 key 返回 0, 与 default 比较回退
        val value = defaults.integerForKey(key)
        return if (value == 0L && !defaults.objectHasKey(key)) default else value.toInt()
    }

    override fun getBoolean(key: String, default: Boolean): Boolean {
        // boolForKey 不存在的 key 返回 false, 需用 objectForKey 判断 key 是否存在再回退 default
        if (!defaults.objectHasKey(key)) return default
        return defaults.boolForKey(key)
    }

    override fun getLong(key: String, default: Long): Long {
        val value = defaults.integerForKey(key)
        return if (value == 0L && !defaults.objectHasKey(key)) default else value
    }

    override fun getFloat(key: String, default: Float): Float {
        if (!defaults.objectHasKey(key)) return default
        return defaults.floatForKey(key)
    }

    override fun putString(key: String, value: String?) {
        if (value == null) {
            // null 等价于移除 (与 SharedPreferences.Editor.remove 行为一致)
            defaults.removeObjectForKey(key)
        } else {
            defaults.setObject(value, forKey = key)
        }
        defaults.synchronize()
        notifyChanged(key)
    }

    override fun putInt(key: String, value: Int) {
        // NSUserDefaults 无 setIntegerForKey (在 Kotlin/Native 中通过 setObject(NSNumber) 传整数)
        // 但标准 API 有 `setInteger(value, forKey)`; 这里用 setObject 兼容 (NSInteger 自动装箱)
        defaults.setObject(value, forKey = key)
        defaults.synchronize()
        notifyChanged(key)
    }

    override fun putBoolean(key: String, value: Boolean) {
        defaults.setBool(value, forKey = key)
        defaults.synchronize()
        notifyChanged(key)
    }

    override fun putLong(key: String, value: Long) {
        defaults.setObject(value, forKey = key)
        defaults.synchronize()
        notifyChanged(key)
    }

    override fun putFloat(key: String, value: Float) {
        defaults.setFloat(value, forKey = key)
        defaults.synchronize()
        notifyChanged(key)
    }

    override fun remove(key: String) {
        defaults.removeObjectForKey(key)
        defaults.synchronize()
        notifyChanged(key)
    }

    override fun contains(key: String): Boolean {
        return defaults.objectHasKey(key)
    }

    // 整域含系统写入的非原始对象 (如 NSData), 只保留本 provider 能写的类型
    @OptIn(ExperimentalForeignApi::class)
    override fun getAll(): Map<String, *> = buildMap<String, Any> {
        val appId = requireNotNull(NSBundle.mainBundle.bundleIdentifier)
        defaults.persistentDomainForName(appId).orEmpty().forEach { (key, value) ->
            val raw = when (value) {
                is NSNumber -> when (value.objCType?.toKString()) {
                    "B", "c" -> value.boolValue
                    "f", "d" -> value.floatValue
                    else -> value.longLongValue
                }
                is String -> value
                else -> return@forEach
            }
            put(key as String, raw)
        }
    }

    /**
     * 判断 key 是否存在于 NSUserDefaults (非系统默认键)。
     *
     * NSUserDefaults 无 containsKey API, 用 objectForKey 返回 nil 判断。
     * 注意: boolForKey/integerForKey 对不存在的 key 返回 false/0, 无法区分 "key 不存在" 与 "值为 0",
     * 需用 objectForKey 判断后再读取, 避免 default 参数失效。
     */
    private fun NSUserDefaults.objectHasKey(key: String): Boolean {
        return this.objectForKey(key) != null
    }

    /**
     * 注册变更监听。两条通道 (见 [PreferenceChangeNotifier]):
     * - 本实例写入路径同步自通知;
     * - NSUserDefaults 通知: 覆盖不经本实例的直写路径。通知不含变更 key, 回调空串
     *   由监听方按"任意 key 变更"处理。
     */
    override fun addPreferenceChangeListener(listener: (key: String) -> Unit): () -> Unit {
        notifier.add(listener)
        val observer = NSNotificationCenter.defaultCenter.addObserverForName(
            NSUserDefaultsDidChangeNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) {
            listener("")
        }
        return {
            notifier.remove(listener)
            NSNotificationCenter.defaultCenter.removeObserver(observer)
        }
    }

    private val notifier = PreferenceChangeNotifier()

    private fun notifyChanged(key: String) = notifier.notifyChanged(key)
}

/**
 * iOS 宿主启动早期注册 [PreferenceProvider] 的 NSUserDefaults 真实实现。
 *
 * 调用时机: iOS app 启动早期, 在任何 commonMain 代码访问 `PreferenceProviders.get()` 之前。
 *
 * 模式参考 `registerOhosPreferenceProvider`。
 */
fun registerIosPreferenceProvider() {
    PreferenceProviders.register(IosPreferenceProvider())
}
