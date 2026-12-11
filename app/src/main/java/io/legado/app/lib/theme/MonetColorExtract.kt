package io.legado.app.lib.theme

import android.app.WallpaperManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.ColorInt
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import com.google.material.colorutilities.hct.Hct
import com.google.material.colorutilities.dynamiccolor.MaterialDynamicColors
import com.google.material.colorutilities.scheme.SchemeContent
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.MonetColorPalette
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.ThemeConfigProviders
import io.legado.app.help.config.currentEInkMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 莫奈取色 (Android 12+): 取系统壁纸主色作种子, 经随仓 vendor 的 Google 官方
 * material-color-utilities 源码 (com.google.material.colorutilities, 见同包 README)
 * 派生日/夜两组 SchemeContent 色板。
 *
 * 派生色写独立色层 [MonetColorPalette], 用户主题色八键全程不被改写:
 * 关闭跟随删掉色层即回落到用户主题色; 壁纸变化时只更新色层。
 * 读壁纸颜色是 IPC, 一律在后台线程执行, 主线程只做派生、写盘与刷新。
 *
 * 映射依据 (拍板): accent←scheme.primary, background←scheme.surface,
 * bottomBackground←scheme.surfaceContainer, cPrimary 维持"与背景同值"语义
 * (派生色层不含 cPrimary, 主题读取层不读该键)。
 * 文字色不落盘, 仍由 AppTheme.readAppColors 按背景亮度反推; eInk 读取层强制白底黑字,
 * 与本类写入的派生色无关。
 *
 * 壁纸取不到 (无壁纸主色或系统异常) 时: 回调 onWallpaperMissing (调用方 toast),
 * 不写任何 pref、不挂监听、不触发刷新。
 */
object MonetColorExtract {

    private val dynamicColors = MaterialDynamicColors()

    /** 壁纸取色入口的产品门控: 取色与颜色监听 API 自 24/27 提供, 本类按产品决策限定 S(12)+ 启用。 */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /**
     * App 级监听单实例;非 null 表示当前已注册,是防重注册的唯一判据。
     * 类型故意存为 [Any]:[WallpaperManager.OnColorsChangedListener] 本身是 API 27+ 类型,
     * 而本 object 在所有 API 等级 (minSdk 24) 无条件加载——采用标准 Any?-holder 惯例,
     * 不在无条件加载的类里让高版本专属类型出现在字段签名中,只在
     * [registerListener]/[unregisterListener] (均内建 SDK_INT 门)
     * 内部按需强转。
     */
    @Volatile
    private var listener: Any? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 壁纸色读取走后台 (官方文档: 该 API 走 IPC 且可能较慢, 不建议在主线程调用)。 */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class SchemeColors(
        val primary: Int,
        val surface: Int,
        val surfaceContainer: Int,
    )

    /**
     * 打开跟随: 后台读壁纸主色, 主线程写派生色层、置跟随标记并注册壁纸变化监听。
     * @param onWallpaperMissing 壁纸主色取不到时的回调 (调用方负责 toast), 此时状态零改动
     */
    fun applyFromWallpaper(context: Context, onWallpaperMissing: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onWallpaperMissing()
            return
        }
        ioScope.launch {
            val seed = readWallpaperSeed(context)
            mainHandler.post {
                if (seed == null) {
                    onWallpaperMissing()
                    return@post
                }
                PreferenceProviders.get().putBoolean(PreferKey.monetWallpaperFollow, true)
                applySeed(seed)
                registerListener(context)
            }
        }
    }

    /** 关闭跟随: 清派生色层并立即按用户主题色刷新。 */
    @MainThread
    fun disableFollow(context: Context) {
        abandonFollowIfActive(context)
        ThemeConfigProviders.get().applyThemeMode()
    }

    /**
     * 手动改色/选预设/应用内置主题前拆除跟随机关: 注销监听、关闭跟随标记、清派生色层。
     * 颜色回落用户主题色由调用方随后的主题应用承担 (这些路径本身会写用户色并刷新)。
     * 幂等:跟随标记已为 false 时直接返回。
     */
    fun abandonFollowIfActive(context: Context) {
        if (!PreferenceProviders.get().getBoolean(PreferKey.monetWallpaperFollow, false)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            unregisterListener(context)
        }
        PreferenceProviders.get().putBoolean(PreferKey.monetWallpaperFollow, false)
        MonetColorPalette.clear()
    }

    /**
     * 冷启动恢复: 跟随仍开着则补挂监听, 并按当前壁纸色校正派生色层
     * (进程不在期间换过壁纸时, 派生色层仍是旧壁纸的色值)。
     * 壁纸没变时派生值等值拦截, 不写盘也不触发刷新。
     */
    fun restoreListenerIfNeeded(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!PreferenceProviders.get().getBoolean(PreferKey.monetWallpaperFollow, false)) return
        registerListener(context)
        refreshFromCurrentWallpaper(context)
    }

    /**
     * 备份恢复完成后按恢复后的偏好重挂/拆监听并校正派生色层。
     * 派生色层不随备份迁移, 恢复后须按本机壁纸重建; 否则跟随开着却读不到派生色, 会回落用户主题色。
     */
    @MainThread
    fun syncFollowAfterRestore(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (PreferenceProviders.get().getBoolean(PreferKey.monetWallpaperFollow, false)) {
            registerListener(context)
            refreshFromCurrentWallpaper(context)
        } else {
            unregisterListener(context)
            MonetColorPalette.clear()
        }
    }

    /** 后台读当前壁纸主色, 主线程按新色更新派生色层。 */
    private fun refreshFromCurrentWallpaper(context: Context) {
        ioScope.launch {
            val seed = readWallpaperSeed(context) ?: return@launch
            mainHandler.post {
                // 读取期间可能被用户关掉跟随, 以持久化标记为唯一真源
                if (!PreferenceProviders.get().getBoolean(PreferKey.monetWallpaperFollow, false)) {
                    return@post
                }
                applySeed(seed)
            }
        }
    }

    @MainThread
    private fun registerListener(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        // 监听单实例:已有实例直接返回,进程内至多一个监听。
        // @MainThread 约束 + @Volatile 保证 listener 可见性,不需额外同步。
        if (listener != null) return
        val appContext = context.applicationContext
        val l = WallpaperManager.OnColorsChangedListener { colors, which ->
            // 来源守卫:用户已关跟随 (或手动改色/选预设触发 abandonFollowIfActive) 后,
            // 残留回调不得改写派生色层 —— 以持久化跟随 pref 为唯一真源,重读而非缓存。
            if (!PreferenceProviders.get().getBoolean(PreferKey.monetWallpaperFollow, false)) {
                return@OnColorsChangedListener
            }
            // colors 为 null = 系统暂无可用的壁纸颜色; which 不含系统壁纸位 = 只换了锁屏壁纸
            if (colors == null) return@OnColorsChangedListener
            if (which and WallpaperManager.FLAG_SYSTEM == 0) return@OnColorsChangedListener
            applySeed(colors.primaryColor.toArgbInt())
        }
        // 整体包 try/catch: 本方法在 App.onCreate 冷启动路径上, 系统服务异常不得变成
        // 每次启动必崩的启动失败 (取不到监听只是不跟随壁纸, 不是致命错误)。
        try {
            WallpaperManager.getInstance(appContext)
                .addOnColorsChangedListener(l, mainHandler)
            listener = l
        } catch (e: Exception) {
            AppLog.put("壁纸颜色监听注册失败: ${e.message}", e)
        }
    }

    @MainThread
    private fun unregisterListener(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val l = listener ?: return
        try {
            WallpaperManager.getInstance(context.applicationContext)
                .removeOnColorsChangedListener(l as WallpaperManager.OnColorsChangedListener)
        } catch (_: Exception) {
        }
        listener = null
    }

    /** 取系统壁纸 (FLAG_SYSTEM) 主色;无壁纸颜色、系统异常或低于 Android 12 回 null。 */
    private fun readWallpaperSeed(context: Context): Int? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) try {
            WallpaperManager.getInstance(context)
                .getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
                ?.primaryColor
                ?.toArgbInt()
        } catch (_: Exception) {
            null
        } else null

    /**
     * 种子 → 日/夜两组派生 → 写派生色层 → 既有刷新管线。唯一色值写入点,
     * 打开跟随、壁纸变化回调、启动校正共用;派生值与已存色层相同时直接返回,防重复写与刷新风暴。
     */
    private fun applySeed(@ColorInt seed: Int) {
        // E-Ink 读取层强制白底黑字, 与派生色层无关; 写入 + 全局重建在 E-Ink 下是纯浪费
        if (currentEInkMode()) return
        val day = deriveScheme(seed, isDark = false)
        val night = deriveScheme(seed, isDark = true)
        val target = intArrayOf(
            day.primary, day.surface, day.surfaceContainer,
            night.primary, night.surface, night.surfaceContainer,
        )
        val current = MonetColorPalette.readValues()
        if (current != null && current.contentEquals(target)) return
        MonetColorPalette.save(
            dayAccent = day.primary,
            dayBackground = day.surface,
            dayBottomBackground = day.surfaceContainer,
            nightAccent = night.primary,
            nightBackground = night.surface,
            nightBottomBackground = night.surfaceContainer,
        )
        // 日/夜两套都已写好, 与当前 themeMode 无关, 直接按当前模式重算 ThemeStore
        // 并触发全局重组 (同 ThemeCustomizeDialog.saveToPrefs 的刷新管线, 不改 themeMode)
        ThemeConfigProviders.get().applyThemeMode()
    }

    /** 种子 → SchemeContent 派生 (Content 方案保持种子色相, 标准对比度 0.0)。 */
    private fun deriveScheme(@ColorInt seed: Int, isDark: Boolean): SchemeColors {
        val scheme = SchemeContent(Hct.fromInt(seed), isDark, 0.0)
        return SchemeColors(
            primary = dynamicColors.primary().getArgb(scheme),
            surface = dynamicColors.surface().getArgb(scheme),
            surfaceContainer = dynamicColors.surfaceContainer().getArgb(scheme),
        )
    }
}

/** android.graphics.Color 实例 → ARGB Int (core-ktx 无该扩展)。 */
@RequiresApi(Build.VERSION_CODES.O)
private fun android.graphics.Color.toArgbInt(): Int =
    android.graphics.Color.argb(alpha(), red(), green(), blue())
