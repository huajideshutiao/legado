package io.legado.app.ui.config

import io.legado.app.help.AppWebDavShared
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.screenModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// ===== state / events =====

/**
 * 备份设置页 UI 状态 (immutable)。
 *
 * 5 个 summary (webDavUrl/Account/Password/Dir/DeviceName) 由宿主
 * 在 OnSharedPreferenceChangeListener 回调中通过 [BackupConfigScreenModel.dispatch]
 * 推入 [BackupConfigUiEvent.UpdateXxxSummary]; 宿主 Activity/桌面端负责解析平台资源
 * (R.string.web_dav_url_s 等) 后传字符串进来。
 *
 * @param webDavUrlSummary         WebDav 地址 summary
 * @param webDavAccountSummary     WebDav 账号 summary
 * @param webDavPasswordSummary    WebDav 密码 summary (宿主按长度补 "*")
 * @param webDavDirSummary         WebDav 子目录 summary
 * @param webDavDeviceNameSummary  WebDav 设备名 summary
 */
data class BackupConfigUiState(
    val webDavUrlSummary: String = "",
    val webDavAccountSummary: String = "",
    val webDavPasswordSummary: String = "",
    val webDavDirSummary: String = "",
    val webDavDeviceNameSummary: String = "",
)

/**
 * 备份设置页用户交互事件。
 *
 * - [UpdateWebDavUrlSummary] / [UpdateWebDavAccountSummary] / [UpdateWebDavPasswordSummary] /
 *   [UpdateWebDavDirSummary] / [UpdateWebDavDeviceNameSummary]:
 *   prefs 变更后宿主更新对应 summary
 * - [Backup]: 备份 (上传到 WebDav), [BackupLocal] 长按仅本地备份
 * - [Restore]: 从 WebDav 备份恢复, [RestoreFromLocal] 长按从本地 zip 恢复
 * - [RestoreIgnore]: 备份忽略项设置
 */
sealed interface BackupConfigUiEvent {
    data class UpdateWebDavUrlSummary(val summary: String) : BackupConfigUiEvent
    data class UpdateWebDavAccountSummary(val summary: String) : BackupConfigUiEvent
    data class UpdateWebDavPasswordSummary(val summary: String) : BackupConfigUiEvent
    data class UpdateWebDavDirSummary(val summary: String) : BackupConfigUiEvent
    data class UpdateWebDavDeviceNameSummary(val summary: String) : BackupConfigUiEvent
    object Backup : BackupConfigUiEvent
    object BackupLocal : BackupConfigUiEvent
    object Restore : BackupConfigUiEvent
    object RestoreFromLocal : BackupConfigUiEvent
    object RestoreIgnore : BackupConfigUiEvent

    /** WebDav 配置项 (地址/账号/密码/子目录) 已变更: 重建凭据。 */
    object WebDavConfigChanged : BackupConfigUiEvent
}

// ===== ScreenModel =====

/**
 * 备份设置页 shared ScreenModel: 托管 [BackupConfigUiState], 通过 [dispatch] 处理事件。
 *
 * 平台专属动作 (SAF 文档选取器/权限请求/WaitDialog/BackupConfigShared.ignoreConfig 弹窗) 经
 * 构造函数 lambda 注入, 由宿主实现; shared 端不持有 Android Context / FileDoc。
 *
 * @param onBackup          备份动作 (uploadToWebDav=true 上传 WebDav, false 仅本地)
 * @param onRestore         从 WebDav 备份恢复 (无备份文件时宿主回退到本地)
 * @param onRestoreFromLocal 从本地 zip 恢复 (长按)
 * @param onRestoreIgnore   备份忽略项设置
 */
class BackupConfigScreenModel(
    private val onBackup: (uploadToWebDav: Boolean) -> Unit,
    private val onRestore: () -> Unit,
    private val onRestoreFromLocal: () -> Unit,
    private val onRestoreIgnore: () -> Unit,
) : ScreenModel {

    /**
     * 页面级协程作用域 (对照 app 端 viewModelScope): 生命周期与 ScreenModel 绑定,
     * 由 ScreenModelStore.retain/clear → onCleared 取消。宿主 Route 的交互协程
     * (备份/恢复/选文件等) 全部跑在这里, 避免页面组合销毁后延迟回调再 launch 抛
     * ForgottenCoroutineScopeException。
     */
    val scope = screenModelScope("备份设置", Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(BackupConfigUiState())
    val state: StateFlow<BackupConfigUiState> = _state.asStateFlow()

    fun dispatch(event: BackupConfigUiEvent) {
        when (event) {
            is BackupConfigUiEvent.UpdateWebDavUrlSummary ->
                _state.update { it.copy(webDavUrlSummary = event.summary) }

            is BackupConfigUiEvent.UpdateWebDavAccountSummary ->
                _state.update { it.copy(webDavAccountSummary = event.summary) }

            is BackupConfigUiEvent.UpdateWebDavPasswordSummary ->
                _state.update { it.copy(webDavPasswordSummary = event.summary) }

            is BackupConfigUiEvent.UpdateWebDavDirSummary ->
                _state.update { it.copy(webDavDirSummary = event.summary) }

            is BackupConfigUiEvent.UpdateWebDavDeviceNameSummary ->
                _state.update { it.copy(webDavDeviceNameSummary = event.summary) }

            BackupConfigUiEvent.Backup -> onBackup(true)
            BackupConfigUiEvent.BackupLocal -> onBackup(false)
            BackupConfigUiEvent.Restore -> onRestore()
            BackupConfigUiEvent.RestoreFromLocal -> onRestoreFromLocal()
            BackupConfigUiEvent.RestoreIgnore -> onRestoreIgnore()
            // 重建归凭据持有者自己的进程级作用域: 挂本页作用域会在退页动画后取消,
            // 让凭据停在已清空且未重建的状态
            BackupConfigUiEvent.WebDavConfigChanged ->
                // 回调只在"这次校验针对的配置仍是当前配置"时才被调用 (过期失败已由持有者静默),
                // 故这里不必再读当前配置判断: 直接提示本次校验的结论。
                // 401 不区分账号错还是密码错, 文案要盖住两种; 密码不会被清空, 不能那样说。
                AppWebDavShared.reloadAuthorizationInBackground {
                    Toasters.get().toast("WebDav 认证失败，请核对账号与密码")
                }
        }
    }

    override fun onCleared() {
        scope.cancel()
    }
}
