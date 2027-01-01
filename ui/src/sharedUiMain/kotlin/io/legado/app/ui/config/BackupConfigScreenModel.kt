package io.legado.app.ui.config

import io.legado.app.constant.AppLog
import io.legado.app.constant.DirUsage
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.effectiveBookSaveDir
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.storage.BackupShared
import io.legado.app.help.storage.RestoreMode
import io.legado.app.help.storage.RestoreShared
import io.legado.app.help.sync.CloudHistory
import io.legado.app.help.sync.CloudSync
import io.legado.app.help.sync.SyncAction
import io.legado.app.help.sync.SyncCategory
import io.legado.app.help.sync.SyncDataTarget
import io.legado.app.help.sync.SyncDirection
import io.legado.app.help.sync.SyncResult
import io.legado.app.help.sync.SyncSelection
import io.legado.app.help.sync.selectableSyncCategories
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.ui.root.FileFilter
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.reselectBookSaveDir
import io.legado.app.ui.root.screenModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface RestoreSource {
    data class LocalZip(val path: String) : RestoreSource
    data class HistoryZip(val name: String) : RestoreSource
}

fun SyncDataTarget.direction(directions: Map<SyncCategory, SyncDirection>): SyncDirection =
    directions[categories.first()] ?: SyncDirection.OFF

data class BackupConfigUiState(
    val selection: Map<SyncCategory, SyncSelection> = emptyMap(),
    val busyMessage: String? = null,
    val results: List<SyncResult>? = null,
    val historyNames: List<String>? = null,
    val historyEmptyPrompt: Boolean = false,
    val pendingRestore: RestoreSource? = null,
    val restoreMode: RestoreMode = RestoreMode.MERGE,
    val manualSyncPicker: Boolean = false,
    val draftSelection: Map<SyncCategory, SyncSelection>? = null,
    val globalError: String? = null,
) {
    val isBusy: Boolean get() = busyMessage != null
    val directions: Map<SyncCategory, SyncDirection>
        get() = selection.mapValues { (_, s) -> if (s.enabled) s.direction else SyncDirection.OFF }
    val selectedCategories: Set<SyncCategory>
        get() = selectableSyncCategories.filterTo(mutableSetOf()) {
            selection[it]?.enabled == true
        }
}

class BackupConfigScreenModel : ScreenModel {

    val scope = screenModelScope("备份设置", Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(BackupConfigUiState())
    val state: StateFlow<BackupConfigUiState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var refreshJob: Job? = null
    private var lastTarget: Pair<String, String>? = null

    fun onWebDavConfigChanged() {
        AppWebDavShared.reloadAuthorizationInBackground {
            Toasters.get().toast(syncGetString("cloud_sync_webdav_auth_failed"))
        }
    }

    fun refreshDirections() {
        val target = CloudSync.currentTarget()
        val targetChanged = lastTarget != target
        lastTarget = target
        if (targetChanged) {
            _state.update {
                it.copy(
                    selection = emptyMap(),
                    results = null,
                    globalError = null,
                    historyEmptyPrompt = false,
                    manualSyncPicker = false,
                    draftSelection = null,
                )
            }
        }
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val selection = withContext(IoDispatcher) {
                CloudSync.selectionSnapshot(target)
            }
            currentCoroutineContext().ensureActive()
            if (lastTarget != target) return@launch
            _state.update { it.copy(selection = selection) }
        }
    }

    fun requestSyncData() {
        if (state.value.selection.isEmpty() || state.value.isBusy) return
        _state.update { it.copy(draftSelection = it.selection) }
    }

    fun dismissSyncData() {
        _state.update { it.copy(draftSelection = null) }
    }

    fun setDraftDataTargetEnabled(dataTarget: SyncDataTarget, enabled: Boolean) {
        if (state.value.isBusy) return
        _state.update { s ->
            val draft = s.draftSelection ?: return@update s
            val next = LinkedHashMap(draft)
            for (category in dataTarget.categories) {
                val current = next[category] ?: SyncSelection()
                next[category] = current.copy(enabled = enabled)
            }
            if (!enabled && dataTarget == SyncDataTarget.Category(SyncCategory.BOOK_SOURCE)) {
                next[SyncCategory.SOURCE_LOGIN] = next[SyncCategory.SOURCE_LOGIN]
                    ?.copy(enabled = false) ?: SyncSelection(enabled = false)
            }
            s.copy(draftSelection = next)
        }
    }

    fun setDraftDataTargetDirection(dataTarget: SyncDataTarget, direction: SyncDirection) {
        if (state.value.isBusy || direction == SyncDirection.OFF) return
        _state.update { s ->
            val draft = s.draftSelection ?: return@update s
            val next = LinkedHashMap(draft)
            for (category in dataTarget.categories) {
                val current = next[category] ?: SyncSelection()
                next[category] = current.copy(direction = direction)
            }
            s.copy(draftSelection = next)
        }
    }

    fun confirmSyncData() {
        val current = state.value
        val draft = current.draftSelection ?: return
        val target = lastTarget ?: return
        val changed = draft.any { (category, item) -> current.selection[category] != item }
        val progressTurnedOn = current.directions[SyncCategory.PROGRESS].let {
            it == null || it == SyncDirection.OFF
        } && draft[SyncCategory.PROGRESS]?.enabled == true
        _state.update { it.copy(draftSelection = null) }
        if (!changed) return
        scope.launch {
            withContext(IoDispatcher) {
                CloudSync.setSelection(selection = draft, target = target)
            }
            if (progressTurnedOn && !AppWebDavShared.isOk) {
                AppWebDavShared.reloadAuthorizationInBackground {
                    Toasters.get().toast(syncGetString("cloud_sync_webdav_auth_failed"))
                }
            }
            refreshDirections()
        }
    }

    fun requestManualSync() {
        if (state.value.directions.isEmpty() || state.value.isBusy) return
        if (state.value.selectedCategories.isEmpty()) {
            requestSyncData()
        } else {
            _state.update { it.copy(manualSyncPicker = true) }
        }
    }

    fun dismissManualSync() {
        _state.update { it.copy(manualSyncPicker = false) }
    }

    fun confirmManualSync(action: SyncAction) {
        if (state.value.isBusy) return
        _state.update { it.copy(manualSyncPicker = false) }
        launchCloudSync(
            categories = state.value.selectedCategories,
            action = action,
            preferLocal = null,
            mergeIntoResults = false,
        )
    }

    fun resolveConflict(category: SyncCategory, preferLocal: Boolean, forceBoth: Boolean = false) {
        if (state.value.directions.isEmpty() || state.value.isBusy) return
        val dir = if (forceBoth) SyncDirection.BOTH else state.value.directions[category] ?: SyncDirection.OFF
        if ((preferLocal && dir != SyncDirection.PUSH && dir != SyncDirection.BOTH) ||
            (!preferLocal && dir != SyncDirection.PULL && dir != SyncDirection.BOTH)
        ) return
        val includeProgress = category == SyncCategory.BOOKSHELF &&
            state.value.results?.any { it.category == SyncCategory.PROGRESS } == true
        launchCloudSync(
            categories = if (includeProgress) {
                setOf(SyncCategory.BOOKSHELF, SyncCategory.PROGRESS)
            } else {
                setOf(category)
            },
            action = if (forceBoth) SyncAction.BOTH else SyncAction.SYNC,
            preferLocal = preferLocal,
            mergeIntoResults = true,
        )
    }

    private fun launchCloudSync(
        categories: Set<SyncCategory>,
        action: SyncAction,
        preferLocal: Boolean?,
        mergeIntoResults: Boolean,
    ) {
        if (categories.isEmpty()) {
            Toasters.get().toast(syncGetString("cloud_sync_select_category_first"))
            return
        }
        if (state.value.isBusy) return
        val target = lastTarget
        if (target == null || state.value.directions.isEmpty()) return
        val busyText = when (action) {
            SyncAction.SYNC, SyncAction.BOTH -> syncGetString("cloud_sync_busy_sync")
            SyncAction.RESTORE -> syncGetString("cloud_sync_busy_restore")
            SyncAction.OVERWRITE -> syncGetString("cloud_sync_busy_overwrite")
        }
        activeJob = scope.launch {
            _state.update {
                it.copy(
                    busyMessage = busyText,
                    results = if (mergeIntoResults) it.results else null,
                    globalError = null,
                )
            }
            try {
                val list = withContext(IoDispatcher) {
                    CloudSync.run(categories, action, preferLocal, target = target)
                }
                if (lastTarget == target) {
                    _state.update { s ->
                        s.copy(
                            results = mergeResults(s.results, list, mergeIntoResults),
                            globalError = null,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("云同步失败\n${e.message}", e)
                if (lastTarget == target) {
                    val message = e.message?.takeIf { it.isNotBlank() }
                        ?: syncGetString("cloud_sync_failed")
                    _state.update { s ->
                        s.copy(
                            results = if (mergeIntoResults) s.results else emptyList(),
                            globalError = message,
                        )
                    }
                }
            } finally {
                _state.update { it.copy(busyMessage = null) }
            }
        }
    }

    private fun mergeResults(
        current: List<SyncResult>?,
        incoming: List<SyncResult>,
        mergeIntoResults: Boolean,
    ): List<SyncResult> = if (!mergeIntoResults || current == null) {
        incoming
    } else {
        val byCategory = incoming.associateBy { it.category }
        val oldCategories = current.mapTo(HashSet()) { it.category }
        current.map { byCategory[it.category] ?: it } + incoming.filter { it.category !in oldCategories }
    }

    fun dismissResults() {
        if (state.value.isBusy) return
        _state.update { it.copy(results = null, globalError = null) }
    }

    fun backupLocalZip() {
        if (state.value.isBusy) return
        activeJob = scope.launch {
            if (!BackupShared.isBackupEnabled()) {
                Toasters.get().toast(syncGetString("webdav_max_backup_count_off"))
                return@launch
            }
            _state.update { it.copy(busyMessage = syncGetString("backup_busy")) }
            try {
                val services = PlatformServiceProviders.get()
                val savedPath = effectiveBookSaveDir()
                val canWrite = savedPath != null && withContext(IoDispatcher) {
                    services.files.checkWrite(savedPath, DirUsage.BookTree)
                }
                val backupPath = when {
                    canWrite -> savedPath
                    else -> {
                        if (savedPath != null) {
                            Toasters.get().toast(syncGetString("local_backup_dir_unwritable"))
                        }
                        if (!reselectBookSaveDir(currentCoroutineContext()[Job])) return@launch
                        effectiveBookSaveDir()
                    }
                }
                if (backupPath == null) {
                    Toasters.get().toast(syncGetString("local_backup_no_dir"))
                    return@launch
                }
                withContext(IoDispatcher) {
                    BackupShared.backupLocked(backupPath)
                }
                Toasters.get().toast(syncGetString("local_backup_success"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("本地备份失败\n${e.message}", e)
                Toasters.get().toast(syncGetString("local_backup_failed", e.message.orEmpty()))
            } finally {
                _state.update { it.copy(busyMessage = null) }
            }
        }
    }

    fun pickLocalZipRestore() {
        if (state.value.isBusy) return
        activeJob = scope.launch {
            val path = try {
                withContext(IoDispatcher) {
                    PlatformServiceProviders.get().files.pickFile(FileFilter(extensions = listOf("zip")))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toasters.get().toast(syncGetString("local_restore_pick_failed", e.message.orEmpty()))
                null
            } ?: return@launch
            _state.update {
                it.copy(pendingRestore = RestoreSource.LocalZip(path), restoreMode = RestoreMode.MERGE)
            }
        }
    }

    fun openHistoryRestore() {
        if (state.value.isBusy) return
        activeJob = scope.launch {
            _state.update { it.copy(busyMessage = syncGetString("cloud_history_loading")) }
            try {
                val names = withContext(IoDispatcher) { CloudHistory.list() }
                if (names.isEmpty()) {
                    _state.update { it.copy(historyEmptyPrompt = true) }
                } else {
                    _state.update { it.copy(historyNames = names) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("读取云端历史备份失败\n${e.message}", e)
                Toasters.get().toast(syncGetString("cloud_history_load_failed", e.message.orEmpty()))
            } finally {
                _state.update { it.copy(busyMessage = null) }
            }
        }
    }

    fun dismissHistorySelector() {
        _state.update { it.copy(historyNames = null) }
    }

    fun dismissHistoryEmptyPrompt() {
        _state.update { it.copy(historyEmptyPrompt = false) }
    }

    fun confirmHistoryEmptyLocal() {
        _state.update { it.copy(historyEmptyPrompt = false) }
        pickLocalZipRestore()
    }

    fun selectHistoryName(index: Int) {
        val name = state.value.historyNames?.getOrNull(index) ?: return
        _state.update {
            it.copy(
                historyNames = null,
                pendingRestore = RestoreSource.HistoryZip(name),
                restoreMode = RestoreMode.MERGE,
            )
        }
    }

    fun setRestoreMode(mode: RestoreMode) {
        _state.update { it.copy(restoreMode = mode) }
    }

    fun dismissRestoreMode() {
        _state.update { it.copy(pendingRestore = null) }
    }

    fun confirmRestore() {
        val source = state.value.pendingRestore ?: return
        val mode = state.value.restoreMode
        _state.update { it.copy(pendingRestore = null) }
        activeJob = scope.launch {
            _state.update { it.copy(busyMessage = syncGetString("restore_busy")) }
            try {
                withContext(IoDispatcher) {
                    when (source) {
                        is RestoreSource.LocalZip -> RestoreShared.restoreFromZip(source.path, mode)
                        is RestoreSource.HistoryZip -> CloudHistory.restore(source.name, mode)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val message = syncGetString("restore_failed", e.message ?: e.toString())
                AppLog.put(message, e)
                Toasters.get().toast(message)
            } finally {
                _state.update { it.copy(busyMessage = null) }
            }
        }
    }

    fun cancelTask() {
        activeJob?.cancel()
        activeJob = null
    }

    override fun onCleared() {
        activeJob?.cancel()
        activeJob = null
        scope.cancel()
    }
}
