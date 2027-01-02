package io.legado.app.ui.route

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.HttpTTS
import io.legado.app.help.DefaultDataShared
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.help.tts.OneShotTts
import io.legado.app.help.tts.SystemTtsVoice
import io.legado.app.help.tts.SystemTtsVoiceQuality
import io.legado.app.help.tts.SystemTtsVoiceSelector
import io.legado.app.help.tts.TtsEngineProvider
import io.legado.app.help.tts.saveSystemTtsVoiceId
import io.legado.app.help.tts.selectedSystemTtsVoiceId
import io.legado.app.model.ActiveReadBookRegistry
import io.legado.app.service.defaultTtsEngineConfig
import io.legado.app.ui.book.read.config.ReadAloudConfigScreen
import io.legado.app.ui.book.read.config.SpeakEngineDialog
import io.legado.app.ui.compose.component.AppDialogScaffold
import io.legado.app.ui.compose.component.AppDialogSizes
import io.legado.app.ui.compose.component.AppSelectorDialog
import io.legado.app.ui.root.FileFilter
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.pushExportDispatch
import io.legado.app.ui.association.DeepLinkImportRequest
import io.legado.app.ui.association.DeepLinkImportType
import io.legado.app.ui.association.LegadoDeepLinkHandler
import io.legado.app.ui.widget.dialog.OnlineImportUrlDialog
import io.legado.app.utils.GSON
import io.legado.app.utils.toJson
import io.legado.app.utils.isAbsUrl
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.aloud_config
import legado.ui.generated.resources.system_default
import legado.ui.generated.resources.system_tts
import legado.ui.generated.resources.system_voice
import legado.ui.generated.resources.text_default
import legado.ui.generated.resources.voice_quality_enhanced
import legado.ui.generated.resources.voice_quality_premium
import org.jetbrains.compose.resources.stringResource

/**
 * 朗读设置对话框形态 (公共对话框基类: 0.9 宽居中 + fillet 底色 + shapeDefault 8dp 圆角 +
 * 标准顶栏; 2026-10-11 用户拍板偏离原版 BasePrefDialogFragment 的
 * 无圆角/无标题形态, 对齐其他对话框)。由朗读控制面板"设置"按钮弹起。
 *
 * 顶栏进标准壳体 ([AppDialogScaffold] 的 title), 无底栏; 正文 = 设置条目列表。
 *
 * 暂无对应 ScreenModel, 电话暂停开关/朗读引擎摘要等状态用 remember { mutableStateOf } 暂存,
 * 待宿主下沉后替换为 ScreenModel 统一管理。
 *
 * onTtsEngine 弹出共享 [SpeakEngineDialog] (引擎列表来自 httpTTSDao.flowAll), 选中后等待保存成功，
 * 再同步当前活动书籍覆盖、写全局并通知平台重新选路; onSysTtsConfig 调用
 * [PlatformCapabilityProviders.get].openTtsSettings 跳转系统 TTS 设置。
 */
@Composable
fun ReadAloudConfigDialogHost(
    onDismiss: () -> Unit,
    onSaveReadConfig: suspend (Book, (Book.ReadConfig) -> Unit) -> Book?,
) {
    AppDialogScaffold(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.aloud_config),
        properties = AppDialogSizes.properties(),
        contentPadding = PaddingValues(0.dp),
    ) {
        ReadAloudConfigContent(
            onSysTtsConfig = { PlatformCapabilityProviders.get().openTtsSettings() },
            onSaveReadConfig = onSaveReadConfig,
        )
    }
}

/** 朗读设置正文 (Screen + 内嵌对话框), 路由/弹窗两形态共用 */
@Composable
private fun ReadAloudConfigContent(
    onSysTtsConfig: () -> Unit,
    onSaveReadConfig: suspend (Book, (Book.ReadConfig) -> Unit) -> Book?,
) {
    // 对照 app 端 pausePhoneCallsEnabled = AppConfig.ignoreAudioFocus
    val pref = PreferenceProviders.get()
    val pausePhoneCallsEnabled = remember { pref.getBoolean(PreferKey.ignoreAudioFocus) }

    val appConfig = remember { AppConfigProviders.get() }
    val appDb = remember { AppDbProviders.get() }
    val scope = rememberCoroutineScope()

    // 朗读引擎列表 (对照 app 端 SpeakEngineDialog.LaunchedEffect { flowAll().collect })
    var engines by remember { mutableStateOf(emptyList<HttpTTS>()) }
    LaunchedEffect(Unit) {
        appDb.httpTTSDao.flowAll()
            .catch { /* 对照 app 端 catch 记日志, 此处静默 */ }
            .flowOn(IoDispatcher)
            .conflate()
            .collect { engines = it }
    }

    // 当前选中的 TTS 引擎 id 字符串 (null=系统默认); 书籍覆盖优先，其次全局配置
    var selectedEngineUrl by remember {
        mutableStateOf(defaultTtsEngineConfig())
    }
    var showSpeakEngineDialog by remember { mutableStateOf(false) }
    var showTtsUrlInput by remember { mutableStateOf(false) }

    // 朗读试听器 (行/编辑器测试共用; 关闭对话框时停声)
    // 一次性朗读器 (行/编辑器试听共用, 强制指定引擎不走配置; 关闭对话框时停声)
    val oneShotTts = remember { OneShotTts() }
    DisposableEffect(Unit) {
        onDispose { oneShotTts.stop() }
    }
    // 试听文本 = 固定双语探针 (中文+英文, 先中文, 不随应用语言)
    val testSpeakText = OneShotTts.TEST_TEXT

    // 统一 TTS 源导入入口: 文本/URL 交共享勾选导入对话框 (深链导入同一条链)
    fun showTtsImport(sourceText: String) {
        LegadoDeepLinkHandler.enqueue(DeepLinkImportRequest(DeepLinkImportType.HTTP_TTS, sourceText))
    }

    val systemTtsStr = stringResource(Res.string.system_tts)
    // 朗读引擎摘要 (对照 app 端 ReadAloudConfigDialog.speakEngineSummary)
    val speakEngineSummary = remember(engines, selectedEngineUrl, systemTtsStr) {
        val url = selectedEngineUrl
        when {
            url.isNullOrBlank() -> systemTtsStr
            // 对照 app 端 StringUtils.isNumeric(ttsEngine) → appDb.httpTTSDao.getName(id)
            url.toLongOrNull() != null ->
                engines.firstOrNull { it.id.toString() == url }?.name ?: systemTtsStr
            // 对照 app 端 GSON.fromJsonObject<SelectItem<String>>(ttsEngine).getOrNull()?.title
            else -> try {
                Json.parseToJsonElement(url).jsonObject["title"]?.jsonPrimitive?.content
                    ?: systemTtsStr
            } catch (e: Exception) {
                systemTtsStr
            }
        }
    }

    val voiceSelector = remember { TtsEngineProvider.get() as? SystemTtsVoiceSelector }
    var systemVoiceSummary: String? = null
    var onSystemVoice: (() -> Unit)? = null
    if (voiceSelector != null) {
        val systemDefaultStr = stringResource(Res.string.system_default)
        val textDefaultStr = stringResource(Res.string.text_default)
        val enhancedStr = stringResource(Res.string.voice_quality_enhanced)
        val premiumStr = stringResource(Res.string.voice_quality_premium)

        fun voiceLabel(voice: SystemTtsVoice): String {
            val detail = listOfNotNull(
                voice.locale?.takeIf { it.isNotBlank() },
                when (voice.quality) {
                    SystemTtsVoiceQuality.DEFAULT -> textDefaultStr
                    SystemTtsVoiceQuality.ENHANCED -> enhancedStr
                    SystemTtsVoiceQuality.PREMIUM -> premiumStr
                    else -> null
                },
            ).joinToString(" · ")
            return if (detail.isEmpty()) voice.name else "${voice.name} ($detail)"
        }

        var summaryText by remember {
            val id = selectedSystemTtsVoiceId()
            val lookup = voiceSelector.voiceById
            val voice = if (id != null && lookup != null) lookup(id) else null
            mutableStateOf(
                when {
                    voice != null -> voiceLabel(voice)
                    id == null || lookup != null -> systemDefaultStr
                    else -> null
                }
            )
        }
        var showVoiceDialog by remember { mutableStateOf(false) }
        systemVoiceSummary = summaryText
        onSystemVoice = { showVoiceDialog = true }

        if (showVoiceDialog) {
            var voices by remember { mutableStateOf<List<SystemTtsVoice>>(emptyList()) }
            LaunchedEffect(voiceSelector) {
                val loaded = withContext(IoDispatcher) {
                    voiceSelector.availableVoices()
                        .distinctBy { it.id }
                        .sortedWith(compareBy<SystemTtsVoice>({ it.locale }, { it.name }, { it.quality }))
                }
                voices = loaded
                val currentId = selectedSystemTtsVoiceId()
                val matched = currentId?.let { id -> loaded.firstOrNull { it.id == id } }
                summaryText = if (matched != null) voiceLabel(matched) else systemDefaultStr
            }
            AppSelectorDialog(
                onDismissRequest = { showVoiceDialog = false },
                title = stringResource(Res.string.system_voice),
                items = listOf(systemDefaultStr) + voices.map { voiceLabel(it) },
                onItemSelected = { index ->
                    val chosen = if (index == 0) null else voices[index - 1]
                    saveSystemTtsVoiceId(chosen?.id)
                    summaryText = chosen?.let { voiceLabel(it) } ?: systemDefaultStr
                },
            )
        }
    }

    ReadAloudConfigScreen(
        pausePhoneCallsEnabled = pausePhoneCallsEnabled,
        speakEngineSummary = speakEngineSummary,
        onTtsEngine = { showSpeakEngineDialog = true },
        onSysTtsConfig = onSysTtsConfig,
        systemVoiceSummary = systemVoiceSummary,
        onSystemVoice = onSystemVoice,
    )

    if (showSpeakEngineDialog) {
        SpeakEngineDialog(
            engines = engines,
            selectedEngineUrl = selectedEngineUrl,
            onSelectEngine = { url ->
                // 在任何悬挂前抓取当前活动书籍；保存只针对这一本
                val activeBook = ActiveReadBookRegistry.current?.bookValue
                scope.launch {
                    if (activeBook != null) {
                        val saved = onSaveReadConfig(activeBook) { config ->
                            config.ttsEngine = null
                        }
                        if (saved == null) return@launch
                        // 保存成功后先同步内存覆盖，再写全局并重选路，避免读到旧覆盖
                        activeBook.config.ttsEngine = saved.config.ttsEngine
                    }
                    // 写全局并同步当前选择；无活动书（预览/无书场景）到此结束，不启动朗读
                    appConfig.setTtsEngine(url)
                    selectedEngineUrl = url
                    if (activeBook != null) {
                        PlatformCapabilityProviders.get().onTtsEngineChanged()
                    }
                }
            },
            // 新增/编辑引擎走平台能力 (app 端 HttpTtsEditDialog, engine=null 新增)
            onEditEngines = { engine ->
                PlatformCapabilityProviders.get().showHttpTtsEditDialog(engine)
            },
            onDeleteEngine = { httpTTS ->
                scope.launch(IoDispatcher) {
                    appDb.httpTTSDao.delete(httpTTS)
                }
            },
            // 统一登录入口: URL 登录直开 WebView, 表单登录弹登录表单 (与 TTS 编辑器同一条链)
            onLogin = { engine -> engine.showLoginDialog() },
            onTestSpeak = { engine -> oneShotTts.speakWith(engine, testSpeakText) },
            onImportLocal = {
                scope.launch {
                    val path = withContext(IoDispatcher) {
                        PlatformServiceProviders.get().files.pickFile(FileFilter.Text)
                    } ?: return@launch
                    val text = withContext(IoDispatcher) { BackupFileOps.readText(path) }
                    showTtsImport(text)
                }
            },
            onImportOnline = { showTtsUrlInput = true },
            onImportDefault = {
                scope.launch(IoDispatcher) {
                    DefaultDataShared.importDefaultHttpTTS()
                }
            },
            onExport = {
                // 与其余导出入口同形制: 交共享导出分发框 (上传 URL / 保存到文件 → 导出成功框)
                pushExportDispatch("httpTts.json", GSON.toJson(engines), "application/json")
            },
            onDismiss = { showSpeakEngineDialog = false },
        )
    }

    // 在线导入 URL 输入 (历史记录键对照原版 ttsUrlKey)
    if (showTtsUrlInput) {
        OnlineImportUrlDialog(
            recordKey = "ttsUrlKey",
            onConfirm = { url ->
                showTtsUrlInput = false
                if (url.isAbsUrl()) showTtsImport(url)
            },
            onDismiss = { showTtsUrlInput = false },
        )
    }
}
