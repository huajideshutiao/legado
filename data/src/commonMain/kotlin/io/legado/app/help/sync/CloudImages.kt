package io.legado.app.help.sync

import io.legado.app.constant.AppPattern
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.config.LEGACY_COVER_CACHE_REF_SEGMENT
import io.legado.app.help.config.OLD_COVERS_REF_SEGMENT
import io.legado.app.help.config.ReadStyleConfig
import io.legado.app.help.config.preferenceValue
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.extension.isValidExtensionPackageName
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.help.storage.newWorkDir
import io.legado.app.help.writeBytesAtomically
import io.legado.app.lib.webdav.DEFAULT_CONTENT_TYPE
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.isAtomicWriteTempName
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal object CloudImages {

    const val MANIFEST_FIELD = "images"

    private const val PREFIX_CUSTOM_IMG = "customImg"
    private const val PREFIX_BG = "bg"
    private const val PREFIX_OLD_COVERS = OLD_COVERS_REF_SEGMENT
    private const val PREFIX_EXTENSIONS = "extensions"
    private const val PREFIX_TVBOX = "tvbox"
    private const val APK_SUFFIX = ".apk"
    private const val LEGACY_COVER_CACHE = LEGACY_COVER_CACHE_REF_SEGMENT
    private const val SUB_COVERS = "covers"
    private const val SUB_NOVEL_BG = "novelBg"
    private const val CLOUD_IMAGES_DIR = "sync/images"
    private const val NOVEL_BG_KEY_PREFIX = "$PREFIX_CUSTOM_IMG/$SUB_NOVEL_BG/"
    private val PREFIXES = setOf(PREFIX_CUSTOM_IMG, PREFIX_BG, PREFIX_OLD_COVERS)
    private val GALLERY_FILE_REGEX = Regex("""^(?:\d+(?:\.[^.]+)?|[0-9a-f]{64}(?:\.[A-Za-z0-9]+)?)$""")
    private val NOVEL_BG_FILE_REGEX = Regex("""^[0-9a-f]{32}\.[^.]+$""")
    private val IMAGE_CATEGORIES = setOf(
        SyncCategory.BOOKSHELF,
        SyncCategory.READ_CONFIG,
        SyncCategory.SETTINGS,
    )
    private val ATTACHMENT_CATEGORIES = IMAGE_CATEGORIES + SyncCategory.BOOK_SOURCE
    private val SETTINGS_IMAGE_KEYS = setOf(
        PreferKey.bgImage,
        PreferKey.bgImageN,
        PreferKey.welcomeImage,
        PreferKey.welcomeImageDark,
    )
    private val STYLE_BG_FIELDS = listOf(
        "bgType" to "bgStr",
        "bgTypeNight" to "bgStrNight",
        "bgTypeEInk" to "bgStrEInk",
    )

    suspend fun attachManifest(category: SyncCategory, data: JsonObject): JsonObject =
        withContext(IoDispatcher) {
            if (category !in ATTACHMENT_CATEGORIES) return@withContext data
            val images = LinkedHashMap<String, JsonElement>()
            val attachments = if (category == SyncCategory.BOOK_SOURCE) {
                pluginAttachments()
            } else {
                referencedKeys(category, data).sorted().map { it to localPathForKey(it) }
            }
            for ((key, path) in attachments) {
                if (FileUtilsCommon.exist(path)) {
                    images[key] = JsonPrimitive(BackupFileOps.fileSize(path))
                }
            }
            if (images.isEmpty()) data else JsonObject(data + (MANIFEST_FIELD to JsonObject(images)))
        }

    /** 书源分类的附件: 已装扩展 apk 与存在的 TVBox 文件 (key → 本地路径, 键有序)。 */
    private suspend fun pluginAttachments(): List<Pair<String, String>> {
        val provider = PluginBackupProviders.get() ?: return emptyList()
        return (
            provider.installedApks().map { "$PREFIX_EXTENSIONS/${it.pkgName}$APK_SUFFIX" to it.path } +
                TVBOX_BACKUP_FILES.map { "$PREFIX_TVBOX/$it" to provider.tvBoxFile(it) }
            ).sortedBy { it.first }
    }

    fun exportBooks(books: List<Book>, keys: MutableSet<String>? = null): List<Book> = books.map { book ->
        val cover = mapManagedRef(book.coverUrl, novelBgBare = false)
        val custom = mapManagedRef(book.customCoverUrl, novelBgBare = false)
        val coverRef = cover?.first ?: book.coverUrl
        val customRef = custom?.first ?: book.customCoverUrl
        cover?.let { keys?.add(it.second) }
        custom?.let { keys?.add(it.second) }
        if (coverRef == book.coverUrl && customRef == book.customCoverUrl) {
            book
        } else {
            book.copy(coverUrl = coverRef, customCoverUrl = customRef)
        }
    }

    fun exportGroups(groups: List<BookGroup>, keys: MutableSet<String>? = null): List<BookGroup> =
        groups.map { group ->
            val mapped = mapManagedRef(group.cover, novelBgBare = false)
            mapped?.let { keys?.add(it.second) }
            val cover = mapped?.first ?: group.cover
            if (cover == group.cover) group else group.copy(cover = cover)
        }

    fun exportStyles(styles: List<ReadStyleConfig>, keys: MutableSet<String>? = null): List<ReadStyleConfig> =
        styles.map { exportStyles(it, keys) }

    fun exportStyles(style: ReadStyleConfig, keys: MutableSet<String>? = null): ReadStyleConfig {
        val day = if (style.bgType == 2) mapManagedRef(style.bgStr, novelBgBare = true) else null
        val night = if (style.bgTypeNight == 2) mapManagedRef(style.bgStrNight, novelBgBare = true) else null
        val eInk = if (style.bgTypeEInk == 2) mapManagedRef(style.bgStrEInk, novelBgBare = true) else null
        day?.let { keys?.add(it.second) }
        night?.let { keys?.add(it.second) }
        eInk?.let { keys?.add(it.second) }
        val bgStr = day?.first ?: style.bgStr
        val bgStrNight = night?.first ?: style.bgStrNight
        val bgStrEInk = eInk?.first ?: style.bgStrEInk
        return if (bgStr == style.bgStr && bgStrNight == style.bgStrNight && bgStrEInk == style.bgStrEInk) {
            style
        } else {
            style.copy(bgStr = bgStr, bgStrNight = bgStrNight, bgStrEInk = bgStrEInk)
        }
    }

    fun exportSettings(values: Map<String, Any>, keys: MutableSet<String>? = null): Map<String, Any> {
        var result: MutableMap<String, Any>? = null
        for (key in SETTINGS_IMAGE_KEYS) {
            val raw = preferenceValue(key, values[key]) as? String ?: continue
            val mapped = mapManagedRef(raw, novelBgBare = false) ?: continue
            keys?.add(mapped.second)
            if (mapped.first != raw) {
                if (result == null) result = LinkedHashMap(values)
                result[key] = mapped.first
            }
        }
        return result ?: values
    }

    suspend fun uploadAttachments(root: String, data: JsonObject): Unit = withContext(IoDispatcher) {
        val imagesObj = data[MANIFEST_FIELD] as? JsonObject ?: return@withContext
        val targetSizes = parseIndex(imagesObj)
        if (targetSizes.isEmpty()) return@withContext
        val normalizedRoot = root.trimEnd('/') + "/"
        val createdDirs = HashSet<String>()
        for ((key, size) in targetSizes.entries.sortedBy { it.key }) {
            currentCoroutineContext().ensureActive()
            val localPath = localPathForKey(key)
            check(FileUtilsCommon.exist(localPath) && BackupFileOps.fileSize(localPath) == size) {
                syncGetString("cloud_images_incomplete", key)
            }
            val url = "$normalizedRoot$CLOUD_IMAGES_DIR/$key"
            if (remoteSize(url) == size) continue
            ensureRemoteParent(normalizedRoot, key, createdDirs)
            syncWebDav(url).upload(localPath, DEFAULT_CONTENT_TYPE)
        }
    }

    /**
     * 下载缺失/大小不符的附件并落地; APK 不直接落位 (须等信任记录就位后再安装),
     * 暂存到 [apkStagingDir]/<key> 并以 key → 暂存路径返回。
     */
    suspend fun downloadAttachments(
        root: String,
        category: SyncCategory,
        userDoc: JsonObject,
        manifestElement: JsonElement?,
        changedImages: MutableSet<String>,
        apkStagingDir: String? = null,
    ): Map<String, String> = withContext(IoDispatcher) {
        val manifestObj = when (manifestElement) {
            null -> return@withContext emptyMap()
            is JsonObject -> manifestElement
            else -> throw IllegalArgumentException(syncGetString("cloud_images_invalid_size", MANIFEST_FIELD))
        }
        val targetSizes = parseIndex(manifestObj)
        val provider = PluginBackupProviders.get()
        val referenced = if (category == SyncCategory.BOOK_SOURCE) {
            targetSizes.keys
        } else {
            referencedKeys(category, userDoc)
        }
        val toDownload = targetSizes.filterKeys { it in referenced }.entries.sortedBy { it.key }
            .filter { (key, size) ->
                if (isPluginKey(key) && provider == null) return@filter false
                val localPath = localPathForKey(key)
                !FileUtilsCommon.exist(localPath) || BackupFileOps.fileSize(localPath) != size
            }
        if (toDownload.isEmpty()) return@withContext emptyMap()

        val normalizedRoot = root.trimEnd('/') + "/"
        val workDir = newWorkDir("cloud-images-")
        val stagedApks = LinkedHashMap<String, String>()
        try {
            val stagedPaths = LinkedHashMap<String, String>()
            for ((key, size) in toDownload) {
                currentCoroutineContext().ensureActive()
                val dav = syncWebDav("$normalizedRoot$CLOUD_IMAGES_DIR/$key")
                val bytes = dav.downloadIfExists()
                if (bytes == null || bytes.size.toLong() != size) {
                    throw WebDavException(syncGetString("cloud_images_incomplete", key))
                }
                val apk = isApkKey(key)
                val tempPath = if (apk) {
                    FileUtilsCommon.getPath(apkStagingDir!!, *key.split('/').toTypedArray())
                } else {
                    FileUtilsCommon.getPath(workDir, MD5Utils.md5Encode(key))
                }
                if (!writeBytesAtomically(tempPath, bytes)) {
                    throw IllegalStateException(syncGetString("cloud_images_stage_failed"))
                }
                if (apk) stagedApks[key] = tempPath else stagedPaths[key] = tempPath
            }

            for ((key, staged) in stagedPaths) {
                currentCoroutineContext().ensureActive()
                val localPath = localPathForKey(key)
                BackupFileOps.copyFile(staged, localPath, currentCoroutineContext()[Job])
                changedImages.add(localPath)
            }
        } finally {
            FileUtilsCommon.delete(workDir)
        }
        stagedApks
    }

    suspend fun stageBackupImages(workDir: String, keys: Set<String>): List<String> =
        withContext(IoDispatcher) {
            val roots = LinkedHashSet<String>()
            val job = currentCoroutineContext()[Job]
            for (key in keys.sorted()) {
                currentCoroutineContext().ensureActive()
                val srcPath = localPathForKey(key)
                if (!FileUtilsCommon.exist(srcPath)) continue
                val destPath = FileUtilsCommon.getPath(workDir, *key.split('/').toTypedArray())
                BackupFileOps.copyFile(srcPath, destPath, job)
                roots.add(key.substringBefore('/'))
            }
            roots.sorted().map { rootName -> FileUtilsCommon.getPath(workDir, rootName) }
        }

    private fun referencedKeys(category: SyncCategory, userDoc: JsonObject): Set<String> = when (category) {
        SyncCategory.BOOKSHELF -> {
            val keys = LinkedHashSet<String>()
            (userDoc["groups"] as? JsonArray)?.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                refKey(stringValue(obj["cover"]), novelBgBare = false)?.let(keys::add)
            }
            (userDoc["books"] as? JsonArray)?.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                refKey(stringValue(obj["coverUrl"]), novelBgBare = false)?.let(keys::add)
                refKey(stringValue(obj["customCoverUrl"]), novelBgBare = false)?.let(keys::add)
            }
            keys
        }
        SyncCategory.READ_CONFIG -> readConfigImageKeys(
            userDoc["configList"] as? JsonArray,
            userDoc["shareConfig"] as? JsonObject,
        )
        SyncCategory.SETTINGS -> {
            val prefs = userDoc["prefs"] as? JsonObject
            val keys = LinkedHashSet<String>()
            if (prefs != null) {
                for (key in SETTINGS_IMAGE_KEYS) {
                    val entry = prefs[key] as? JsonObject ?: continue
                    if (stringValue(entry["t"]) != "string") continue
                    refKey(stringValue(entry["v"]), novelBgBare = false)?.let(keys::add)
                }
            }
            keys
        }
        else -> emptySet()
    }

    private fun readConfigImageKeys(configList: JsonArray?, shareConfig: JsonObject?): Set<String> {
        val keys = LinkedHashSet<String>()
        if (configList != null) {
            for (element in configList) {
                (element as? JsonObject)?.let { keys.addAll(styleImageKeys(it)) }
            }
        }
        if (shareConfig != null) keys.addAll(styleImageKeys(shareConfig))
        return keys
    }

    private fun styleImageKeys(style: JsonObject): List<String> {
        val keys = ArrayList<String>(3)
        for ((typeKey, strKey) in STYLE_BG_FIELDS) {
            if ((style[typeKey] as? JsonPrimitive)?.intOrNull != 2) continue
            refKey(stringValue(style[strKey]), novelBgBare = true)?.let(keys::add)
        }
        return keys
    }

    private fun mapManagedRef(ref: String?, novelBgBare: Boolean): Pair<String, String>? {
        val key = refKey(ref, novelBgBare) ?: return null
        val exportRef = if (novelBgBare) {
            if (!key.startsWith(NOVEL_BG_KEY_PREFIX)) return null
            key.removePrefix(NOVEL_BG_KEY_PREFIX)
        } else {
            key.removePrefix("$PREFIX_CUSTOM_IMG/")
        }
        return exportRef to key
    }

    private fun refKey(ref: String?, novelBgBare: Boolean): String? {
        if (ref.isNullOrBlank() || "://" in ref) return null
        val normalized = ref.replace('\\', '/')
        val isAbs = normalized.startsWith('/') || (normalized.length > 1 && normalized[1] == ':')
        val candidate = if (!isAbs && '/' !in normalized) {
            if (novelBgBare) "$NOVEL_BG_KEY_PREFIX$normalized" else "$PREFIX_CUSTOM_IMG/$normalized"
        } else if (!isAbs) {
            val segments = normalized.split('/').filter { it.isNotEmpty() }
            when (segments.firstOrNull()) {
                PREFIX_OLD_COVERS, LEGACY_COVER_CACHE ->
                    if (segments.size == 2) "$PREFIX_OLD_COVERS/${segments[1]}" else return null
                SUB_COVERS ->
                    if (segments.size == 2) "$PREFIX_CUSTOM_IMG/$SUB_COVERS/${segments[1]}" else return null
                else -> return null
            }
        } else {
            val filesBase = (AppFilesDirs.get().externalFilesDir ?: AppFilesDirs.get().filesDir)
                .replace('\\', '/').trimEnd('/')
            val coversDir = AppFilesDirs.get().coversDir?.replace('\\', '/')?.trimEnd('/')
            when {
                normalized.startsWith("$filesBase/$PREFIX_CUSTOM_IMG/") ->
                    normalized.removePrefix("$filesBase/")
                coversDir != null && normalized.startsWith("$coversDir/") ->
                    "$PREFIX_OLD_COVERS/${normalized.removePrefix("$coversDir/")}"
                else -> return null
            }
        }
        return candidate.takeIf(::isSyncableKey)
    }

    private fun stringValue(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private suspend fun ensureRemoteParent(
        normalizedRoot: String,
        key: String,
        createdDirs: MutableSet<String>,
    ) {
        val segments = validateKey(key)
        var relativeDir = "$CLOUD_IMAGES_DIR/"
        val dirsToEnsure = ArrayList<String>()
        dirsToEnsure.add(relativeDir)
        for (segment in segments.dropLast(1)) {
            relativeDir += "$segment/"
            dirsToEnsure.add(relativeDir)
        }
        for (dir in dirsToEnsure) {
            val fullUrl = "$normalizedRoot$dir"
            if (!createdDirs.add(fullUrl)) continue
            if (!syncWebDav(fullUrl).makeAsDir()) {
                createdDirs.remove(fullUrl)
                throw WebDavException(syncGetString("cloud_images_create_dir_failed", dir))
            }
        }
    }

    private suspend fun remoteSize(url: String): Long? {
        val dav = syncWebDav(url)
        return if (dav.exists()) dav.getWebDavFile()?.size else null
    }

    private fun parseIndex(doc: JsonObject): Map<String, Long> {
        val out = linkedMapOf<String, Long>()
        for ((key, value) in doc) {
            validateKey(key)
            val size = (value as? JsonPrimitive)?.longOrNull
                ?: throw IllegalArgumentException(syncGetString("cloud_images_invalid_size", key))
            require(size >= 0L) { syncGetString("cloud_images_negative_size", key) }
            out[key] = size
        }
        return out
    }

    private fun validateKey(key: String): List<String> {
        if (!isSyncableKey(key)) throw IllegalArgumentException(syncGetString("cloud_images_invalid_path"))
        return key.split('/')
    }

    private fun isSyncableKey(key: String): Boolean {
        val segments = key.split('/')
        if (segments.size < 2 || !segments.all(::isSafeSegment)) return false
        val name = segments.last()
        return when (segments[0]) {
            PREFIX_EXTENSIONS -> segments.size == 2 && name.endsWith(APK_SUFFIX) &&
                isValidExtensionPackageName(name.removeSuffix(APK_SUFFIX))
            PREFIX_TVBOX -> segments.size == 2 && name in TVBOX_BACKUP_FILES
            PREFIX_CUSTOM_IMG -> when {
                segments.size == 2 || (segments.size == 3 && segments[1] == "covers") ->
                    AppPattern.imgFileRegex.matches(name) || GALLERY_FILE_REGEX.matches(name)

                segments.size == 3 && segments[1] == "novelBg" -> isNovelBgFileName(name)

                else -> false
            }

            else -> segments[0] in PREFIXES && segments.size == 2 && AppPattern.imgFileRegex.matches(name)
        }
    }

    private fun isApkKey(key: String): Boolean = key.startsWith("$PREFIX_EXTENSIONS/")

    private fun isPluginKey(key: String): Boolean =
        isApkKey(key) || key.startsWith("$PREFIX_TVBOX/")

    private fun isNovelBgFileName(name: String): Boolean =
        isSafeSegment(name) &&
            (AppPattern.imgFileRegex.matches(name) || NOVEL_BG_FILE_REGEX.matches(name))

    private fun isSafeSegment(name: String): Boolean =
        name.isNotEmpty() && !name.startsWith(".") && !isAtomicWriteTempName(name) &&
            '\\' !in name && ':' !in name && '/' !in name &&
            name.none { it.code < 32 }

    private fun localPathForKey(key: String): String {
        val segments = validateKey(key)
        if (segments[0] == PREFIX_EXTENSIONS || segments[0] == PREFIX_TVBOX) {
            val provider = checkNotNull(PluginBackupProviders.get())
            return if (segments[0] == PREFIX_EXTENSIONS) {
                provider.apkPathOf(segments[1].removeSuffix(APK_SUFFIX))
            } else {
                provider.tvBoxFile(segments[1])
            }
        }
        val rootDir = when (segments[0]) {
            PREFIX_OLD_COVERS -> AppFilesDirs.get().coversDir
                ?: throw IllegalStateException(syncGetString("cloud_images_covers_dir_unavailable"))
            else -> {
                val filesBase = AppFilesDirs.get().externalFilesDir ?: AppFilesDirs.get().filesDir
                FileUtilsCommon.getPath(filesBase, segments[0])
            }
        }
        return FileUtilsCommon.getPath(rootDir, *segments.drop(1).toTypedArray())
    }
}
