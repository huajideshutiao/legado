package io.legado.app.model

import io.legado.app.constant.PreferKey
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.resolveImagePath
import io.legado.app.help.config.sha256Hex
import io.legado.app.help.file.AppFilesDirs

private fun wallpaperDerivedDir(resolvedAbsPath: String): String {
    val cacheBase = AppFilesDirs.get().externalCacheDir ?: AppFilesDirs.get().cacheDir
    return FileUtilsCommon.getPath(
        cacheBase,
        "customImg",
        sha256Hex(resolvedAbsPath.encodeToByteArray()),
    )
}

/** 清晰烘焙产物路径: 缓存根 `customImg/<原图绝对路径摘要>/clear.webp` (纯派生物, 不进备份)。 */
fun bakedImagePath(resolvedAbsPath: String): String =
    FileUtilsCommon.getPath(wallpaperDerivedDir(resolvedAbsPath), "clear.webp")

/** 指定模糊半径的产物路径: `customImg/<原图绝对路径摘要>/blur_<radiusPx>.webp`。 */
fun blurredImageVariantPath(resolvedAbsPath: String, radiusPx: Int): String =
    FileUtilsCommon.getPath(wallpaperDerivedDir(resolvedAbsPath), "blur_$radiusPx.webp")

/** 只删单张原图对应的烘焙派生子目录, 不动原图。 */
fun deleteBakedImages(resolvedAbsPath: String) {
    FileUtilsCommon.delete(wallpaperDerivedDir(resolvedAbsPath))
}

/**
 * 四键引用保护下清理原图/派生缓存: 除 [excludeKey] 外四个设置键仍有解析到 [absPath] 时保留;
 * [withFile] 为 true 时连原图一并删除, 否则只清派生目录。
 */
fun deleteImageIfUnreferenced(
    absPath: String,
    withFile: Boolean = false,
    excludeKey: String? = null,
) {
    val prefs = PreferenceProviders.get()
    val keys = listOf(
        PreferKey.welcomeImage, PreferKey.welcomeImageDark,
        PreferKey.bgImage, PreferKey.bgImageN,
    )
    val stillUsed = keys.any {
        it != excludeKey && resolveImagePath(prefs.getString(it)) == absPath
    }
    if (stillUsed) return
    if (withFile) FileUtilsCommon.delete(absPath, deleteRootDir = false)
    deleteBakedImages(absPath)
}

/**
 * 封面原图图集目录: `{文件根}/customImg/covers`。
 *
 * 手动封面与默认封面图集的原图都保留在此 (内容小写 SHA-256 摘要命名 `<摘要>.<ext>` 或裸摘要,
 * 同内容复用), 随备份 zip 打包; 备份恢复后相对引用自动有效。
 */
fun coverOriginalDir(): String {
    val base = AppFilesDirs.get().externalFilesDir ?: AppFilesDirs.get().filesDir
    return FileUtilsCommon.getPath(base, "customImg", "covers")
}

/**
 * 封面烘焙产物缓存目录: `{缓存根}/customImg/covers`。
 *
 * 产物是派生物 (随时可由原图重烘焙), 不进备份 zip, 缓存可被系统清理;
 * 缺产物时渲染端直接回落原图 (封面加载高频, 不做现场重烘焙避免书架批量卡顿)。
 */
fun coverBakedCacheDir(): String {
    val base = AppFilesDirs.get().externalCacheDir ?: AppFilesDirs.get().cacheDir
    return FileUtilsCommon.getPath(base, "customImg", "covers")
}

/**
 * 封面展示路径: 普通图 = 缓存烘焙产物 `<id>_<ratio>.webp`;
 * .9 图 = 图集原图 `<id>.9.png` (九宫格标记框必须读原图, 不烘焙)。
 */
fun defaultCoverDisplayPath(
    entry: BookCoverShared.DefaultCoverEntry,
    ratio: BookCoverShared.CoverRatio,
): String =
    if (entry.ninePatch) {
        FileUtilsCommon.getPath(coverOriginalDir(), "${entry.id}.9.png")
    } else {
        FileUtilsCommon.getPath(coverBakedCacheDir(), "${entry.id}_${ratio.fileTag}.webp")
    }