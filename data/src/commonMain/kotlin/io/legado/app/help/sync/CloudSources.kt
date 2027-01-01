package io.legado.app.help.sync

import io.legado.app.data.AppDbAccessor
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Cookie
import io.legado.app.data.readSnapshot
import io.legado.app.help.config.SourceConfig
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.source.SourceCacheProviders
import io.legado.app.help.storage.BackupAES
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.NetworkUtils
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal object CloudSources {

    private const val SOURCES_KEY = "sources"
    private const val VARIABLES_KEY = "variables"
    private const val COOKIES_KEY = "cookies"
    private const val USER_INFO_KEY = "userInfo"
    private const val LOGIN_HEADER_KEY = "loginHeader"
    private const val EXTENSION_PREFS_KEY = "extensionPrefs"

    internal class DecodedLogin(
        val sourcesObj: JsonObject,
        val cookiesObj: JsonObject,
        val bundles: Map<String, JsonObject>,
        val cookies: Map<String, String>,
        /** sourceId → {key: value} 明文 JSON (值带类型标签)。 */
        val extensionPrefs: Map<String, String>,
    )

    suspend fun snapshot(login: Boolean): JsonObject = withContext(IoDispatcher) {
        AppDbProviders.get().readSnapshot {
            val sources = bookSourceDao.all().sortedBy { it.bookSourceUrl }
            val aes = BackupAES()
            if (!login) buildSourceDocument(sources, aes) else buildLoginDocument(this, sources, aes)
        }
    }

    private fun buildVariables(sources: List<BookSource>, aes: BackupAES): JsonObject {
        val variables = LinkedHashMap<String, JsonElement>()
        for (source in sources) {
            val variable = source.getVariable().takeIf { it.isNotBlank() } ?: continue
            variables[source.bookSourceUrl] = JsonPrimitive(aes.encryptBase64(variable))
        }
        return JsonObject(variables)
    }

    private fun buildSourceDocument(sources: List<BookSource>, aes: BackupAES): JsonObject {
        return JsonObject(
            mapOf(
                SOURCES_KEY to syncJson.encodeToJsonElement(ListSerializer(BookSource.serializer()), sources),
                VARIABLES_KEY to buildVariables(sources, aes),
            )
        )
    }

    private suspend fun buildLoginDocument(
        db: AppDbAccessor,
        sources: List<BookSource>,
        aes: BackupAES,
    ): JsonObject {
        val loginSources = LinkedHashMap<String, JsonElement>()
        val cookies = LinkedHashMap<String, JsonElement>()
        for (source in sources) {
            val userInfo = source.getLoginInfo()
            val loginHeader = source.getLoginHeader()
            if (!userInfo.isNullOrBlank() || !loginHeader.isNullOrBlank()) {
                val bundle = JsonObject(
                    buildMap {
                        if (!userInfo.isNullOrBlank()) put(USER_INFO_KEY, JsonPrimitive(userInfo))
                        if (!loginHeader.isNullOrBlank()) put(LOGIN_HEADER_KEY, JsonPrimitive(loginHeader))
                    }
                )
                loginSources[source.bookSourceUrl] =
                    JsonPrimitive(aes.encryptBase64(bundle.toString()))
            }
            for (domain in domainsOf(source)) {
                val cookie = db.cookieDao.get(domain)?.cookie
                if (!cookie.isNullOrBlank() && domain !in cookies) {
                    cookies[domain] = JsonPrimitive(aes.encryptBase64(cookie))
                }
            }
        }
        return JsonObject(
            buildMap {
                put(SOURCES_KEY, JsonObject(loginSources))
                put(COOKIES_KEY, JsonObject(cookies))
                encodeExtensionPrefs(PluginBackupProviders.get()?.readExtensionPrefs().orEmpty(), aes)
                    ?.let { put(EXTENSION_PREFS_KEY, it) }
            }
        )
    }

    private fun encodeExtensionPrefs(prefs: Map<String, String>, aes: BackupAES): JsonObject? =
        prefs.takeIf { it.isNotEmpty() }?.let { p ->
            JsonObject(p.mapValues { JsonPrimitive(aes.encryptBase64(it.value)) })
        }

    suspend fun snapshotVariables(sources: List<BookSource>, aes: BackupAES): JsonObject =
        withContext(IoDispatcher) { buildVariables(sources, aes) }

    suspend fun snapshotLogin(sources: List<BookSource>, aes: BackupAES): JsonObject =
        withContext(IoDispatcher) {
            AppDbProviders.get().readSnapshot { buildLoginDocument(this, sources, aes) }
        }

    fun decodeVariables(target: JsonObject, aes: BackupAES): Map<String, String> {
        val variables = LinkedHashMap<String, String>()
        for ((url, value) in target) {
            val cipher = (value as? JsonPrimitive)?.contentOrNull
                ?: throw IllegalArgumentException(syncGetString("cloud_sources_invalid_variable", url))
            variables[url] = aes.decryptStr(cipher)
        }
        return variables
    }

    suspend fun applyVariables(variables: Map<String, String>, clearMissing: Boolean) =
        withContext(IoDispatcher) {
            for (source in AppDbProviders.get().bookSourceDao.all()) {
                val variable = variables[source.bookSourceUrl]
                if (variable != null) source.setVariable(variable)
                else if (clearMissing) source.setVariable(null)
            }
        }

    fun decodeLogin(
        target: JsonObject,
        aes: BackupAES?,
    ): DecodedLogin {
        val sourcesEl = target[SOURCES_KEY]
        val cookiesEl = target[COOKIES_KEY]
        val prefsEl = target[EXTENSION_PREFS_KEY]
        if (sourcesEl != null && sourcesEl !is JsonObject) {
            throw IllegalArgumentException(syncGetString("cloud_sources_invalid_login_cipher", SOURCES_KEY))
        }
        if (cookiesEl != null && cookiesEl !is JsonObject) {
            throw IllegalArgumentException(syncGetString("cloud_sources_invalid_cookie_cipher", COOKIES_KEY))
        }
        if (prefsEl != null && prefsEl !is JsonObject) {
            throw IllegalArgumentException(syncGetString("cloud_sources_invalid_login_cipher", EXTENSION_PREFS_KEY))
        }
        val sourcesObj = sourcesEl ?: JsonObject(emptyMap())
        val cookiesObj = cookiesEl ?: JsonObject(emptyMap())
        val prefsObj = prefsEl ?: JsonObject(emptyMap())
        val bundles = LinkedHashMap<String, JsonObject>()
        val cookies = LinkedHashMap<String, String>()
        val extensionPrefs = LinkedHashMap<String, String>()
        if (sourcesObj.isNotEmpty() || cookiesObj.isNotEmpty() || prefsObj.isNotEmpty()) {
            val aesInstance = aes ?: BackupAES()
            for ((url, value) in sourcesObj) {
                val cipher = (value as? JsonPrimitive)?.contentOrNull
                    ?: throw IllegalArgumentException(syncGetString("cloud_sources_invalid_login_cipher", url))
                val plain = syncJson.parseToJsonElement(aesInstance.decryptStr(cipher)) as? JsonObject
                    ?: throw IllegalArgumentException(syncGetString("cloud_sources_login_decrypt_failed", url))
                for (field in listOf(USER_INFO_KEY, LOGIN_HEADER_KEY)) {
                    val fieldValue = plain[field]
                    if (fieldValue != null && (fieldValue !is JsonPrimitive || !fieldValue.isString)) {
                        throw IllegalArgumentException(syncGetString("cloud_sources_login_decrypt_failed", url))
                    }
                }
                bundles[url] = plain
            }
            for ((domain, value) in cookiesObj) {
                val cipher = (value as? JsonPrimitive)?.contentOrNull
                    ?: throw IllegalArgumentException(
                        syncGetString("cloud_sources_invalid_cookie_cipher", domain)
                    )
                cookies[domain] = aesInstance.decryptStr(cipher)
            }
            for ((pkgName, value) in prefsObj) {
                val cipher = (value as? JsonPrimitive)?.contentOrNull
                    ?: throw IllegalArgumentException(syncGetString("cloud_sources_invalid_login_cipher", pkgName))
                val plain = aesInstance.decryptStr(cipher)
                if (syncJson.parseToJsonElement(plain) !is JsonObject) {
                    throw IllegalArgumentException(syncGetString("cloud_sources_login_decrypt_failed", pkgName))
                }
                extensionPrefs[pkgName] = plain
            }
        }
        return DecodedLogin(sourcesObj, cookiesObj, bundles, cookies, extensionPrefs)
    }

    suspend fun applyLogin(
        data: DecodedLogin,
        clearMissing: Boolean,
    ): JsonObject = withContext(IoDispatcher) {
        applyLoginDocument(AppDbProviders.get(), data, clearMissing)
    }

    suspend fun apply(target: JsonObject, login: Boolean): JsonObject = withContext(IoDispatcher) {
        val db = AppDbProviders.get()
        if (login) {
            val data = decodeLogin(target, aes = null)
            return@withContext applyLoginDocument(db, data, clearMissing = true)
        }
        applySourceDocument(db, target)
        target
    }

    private suspend fun applySourceDocument(
        db: AppDbAccessor,
        target: JsonObject,
    ) {
        val sourcesEl = target[SOURCES_KEY] as? JsonArray
            ?: throw IllegalArgumentException(syncGetString("cloud_sources_missing_sources"))
        val rows = syncJson.decodeFromJsonElement(ListSerializer(BookSource.serializer()), sourcesEl)
        require(rows.distinctBy { it.bookSourceUrl }.size == rows.size) {
            syncGetString("cloud_sources_duplicate_url")
        }
        val variablesEl = target[VARIABLES_KEY]
        if (variablesEl != null && variablesEl !is JsonObject) {
            throw IllegalArgumentException(syncGetString("cloud_sources_invalid_variable", VARIABLES_KEY))
        }
        val variablesObj = variablesEl ?: JsonObject(emptyMap())
        val variables = LinkedHashMap<String, String>()
        val aes = BackupAES()
        for (row in rows) {
            val value = variablesObj[row.bookSourceUrl] ?: continue
            val cipher = (value as? JsonPrimitive)?.contentOrNull
                ?: throw IllegalArgumentException(
                    syncGetString("cloud_sources_invalid_variable", row.bookSourceUrl)
                )
            variables[row.bookSourceUrl] = aes.decryptStr(cipher)
        }

        val keepUrls = rows.mapTo(HashSet()) { it.bookSourceUrl }
        val toRemove = db.bookSourceDao.all()
            .filter { it.bookSourceUrl !in keepUrls }

        db.runInTransactionSuspending {
            for (chunk in toRemove.map { it.bookSourceUrl }.chunked(999)) {
                if (chunk.isNotEmpty()) db.bookSourceDao.deleteIn(chunk)
            }
            if (rows.isNotEmpty()) db.bookSourceDao.insert(*rows.toTypedArray())
        }

        for (source in toRemove) {
            source.setVariable(null)
            SourceConfig.removeSource(source.bookSourceUrl)
        }
        for (row in rows) {
            row.setVariable(variables[row.bookSourceUrl])
        }
        SourceCacheProviders.impl?.clearMemoryByPrefixes(listOf("sourceVariable_"))
    }

    private suspend fun applyLoginDocument(
        db: AppDbAccessor,
        data: DecodedLogin,
        clearMissing: Boolean,
    ): JsonObject {
        val allSources = db.bookSourceDao.all()
        for (source in allSources) {
            val bundle = data.bundles[source.bookSourceUrl]
            if (bundle == null) {
                if (clearMissing) {
                    source.removeLoginInfo()
                    source.removeLoginHeader()
                }
            } else {
                val userInfo = (bundle[USER_INFO_KEY] as? JsonPrimitive)?.contentOrNull
                val header = (bundle[LOGIN_HEADER_KEY] as? JsonPrimitive)?.contentOrNull
                if (userInfo != null) {
                    if (!source.putLoginInfo(userInfo)) {
                        throw IllegalStateException("保存书源登录信息失败: ${source.bookSourceUrl}")
                    }
                } else if (clearMissing) source.removeLoginInfo()
                if (header != null) source.putLoginHeader(header)
                else if (clearMissing) source.removeLoginHeader()
            }
        }

        val domains = allSources.flatMapTo(HashSet()) { domainsOf(it) }
        db.runInTransactionSuspending {
            for (domain in domains + data.cookies.keys) {
                val cookie = data.cookies[domain]
                if (cookie == null) {
                    if (clearMissing) db.cookieDao.delete(domain)
                } else db.cookieDao.insert(Cookie(domain, cookie))
            }
        }
        val urls = allSources.mapTo(HashSet()) { it.bookSourceUrl }
        val appliedPrefs = PluginBackupProviders.get()?.let { provider ->
            provider.writeExtensionPrefs(data.extensionPrefs, clearMissing)
            provider.readExtensionPrefs()
        }.orEmpty()
        return JsonObject(
            buildMap {
                put(SOURCES_KEY, JsonObject(data.sourcesObj.filterKeys { it in urls }))
                put(COOKIES_KEY, JsonObject(data.cookiesObj.filterKeys { it in domains }))
                encodeExtensionPrefs(appliedPrefs, BackupAES())?.let { put(EXTENSION_PREFS_KEY, it) }
            }
        )
    }

    private fun domainsOf(source: BookSource): List<String> {
        val result = mutableListOf<String>()
        NetworkUtils.getSubDomainOrNull(source.bookSourceUrl)?.takeIf { it.isNotBlank() }?.let(result::add)
        val loginUrl = source.loginUrl
        if (loginUrl != null && (loginUrl.startsWith("http://") || loginUrl.startsWith("https://"))) {
            NetworkUtils.getSubDomainOrNull(loginUrl)?.takeIf { it.isNotBlank() }?.let(result::add)
        }
        return result.distinct()
    }
}
