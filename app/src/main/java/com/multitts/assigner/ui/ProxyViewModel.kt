package com.multitts.assigner.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Debug
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.multitts.assigner.MultiTtsApp
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.ListeningSessionEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AssignOptions
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.engine.VoiceAssigner
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.AudioPreloadStats
import com.multitts.assigner.proxy.bridge.AuditionPlayer
import com.multitts.assigner.proxy.bridge.DownstreamProbeResult
import com.multitts.assigner.proxy.bridge.LegadoHttpTtsServer
import com.multitts.assigner.proxy.bridge.LongSentenceProsodyStabilizer
import com.multitts.assigner.proxy.bridge.MultiTtsMarkupInjector
import com.multitts.assigner.proxy.bridge.SmartProxyForegroundService
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.AttributionLogItem
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.ProxyDiagnosticsSnapshot
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.RolesZipCodec
import com.multitts.assigner.proxy.compat.SandboxComparisonRow
import com.multitts.assigner.proxy.compat.MemoryStats
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.compat.VoiceSwitchStatus
import com.multitts.assigner.proxy.compat.toVoiceSpeaker
import com.multitts.assigner.proxy.inference.GgufCompatPatcher
import com.multitts.assigner.proxy.inference.GgufHeaderInspector
import com.multitts.assigner.proxy.inference.GgufInspection
import com.multitts.assigner.proxy.inference.LlmSelfTestResult
import com.multitts.assigner.proxy.inference.ModelRuntimeStatus
import com.multitts.assigner.proxy.rules.AudioEffectAssetEntry
import com.multitts.assigner.proxy.rules.CustomReadingRule
import com.multitts.assigner.proxy.rules.EditableReadingRule
import com.multitts.assigner.proxy.rules.EditableSoundTriggerRule
import com.multitts.assigner.proxy.rules.ImportedPackKind
import com.multitts.assigner.proxy.rules.SoundAndRuleStats
import com.multitts.assigner.proxy.rules.TextPipelinePreview
import com.multitts.assigner.proxy.rules.UserSoundEffectItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

enum class SpecialVoiceSlot(val label: String) {
    NARRATOR("默认旁白"),
    PROTAGONIST("第一人称主角"),
    SYSTEM("系统提示")
}

data class RecommendedGgufModel(
    val title: String,
    val spec: String,
    val officialUrl: String,
    val mirrorUrl: String
)

data class FailedAuditionPrompt(
    val voiceId: String,
    val displayName: String,
    val reason: String
)

class ProxyViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as MultiTtsApp

    val settings: StateFlow<ProxySettings> = app.proxySettingsStore.settingsFlow
    val liveLogs: StateFlow<List<AttributionLogItem>> = app.coordinator.liveLogs
    val listeningSessions: StateFlow<List<ListeningSessionEntity>> = app.decisionHistoryRepository.observeSessions()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val recentDecisionLogs: StateFlow<List<AttributionLogItem>> = app.decisionHistoryRepository.observeRecentLogs(50)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val diagnostics: StateFlow<ProxyDiagnosticsSnapshot> = app.diagnostics.state
    val preloadStats: StateFlow<AudioPreloadStats> = app.chapterAudioPreloader.stats
    val modelRuntimeStatus: StateFlow<ModelRuntimeStatus> = app.modelLifecycleManager.runtimeStatus
    val soundRuleStats: StateFlow<SoundAndRuleStats> = app.soundAndRuleRepository.stats
    val customReadingRules: StateFlow<List<CustomReadingRule>> = app.soundAndRuleRepository.customRules
    val readingRules: StateFlow<List<EditableReadingRule>> = app.soundAndRuleRepository.readingRules
    val soundTriggerRules: StateFlow<List<EditableSoundTriggerRule>> = app.soundAndRuleRepository.soundTriggerRules
    val userSoundEffects: StateFlow<List<UserSoundEffectItem>> = app.soundAndRuleRepository.userSoundEffects
    val packAudioAssets: StateFlow<List<AudioEffectAssetEntry>> = app.soundAndRuleRepository.packAudioAssets
    val misplacedReadingRuleCount: StateFlow<Int> = app.soundAndRuleRepository.misplacedReadingRuleCount
    val adCustomRules: StateFlow<List<com.multitts.assigner.proxy.rules.CustomAdFilterRule>> = app.adFilterRepository.customRules
    val adWhitelist: StateFlow<List<com.multitts.assigner.proxy.rules.AdWhitelistEntry>> = app.adFilterRepository.whitelist
    val adRecentLogs: StateFlow<List<com.multitts.assigner.proxy.rules.AdFilterLogEntry>> = app.adFilterRepository.recentLogs

    private val _rulePreview = MutableStateFlow<TextPipelinePreview?>(null)
    val rulePreview: StateFlow<TextPipelinePreview?> = _rulePreview.asStateFlow()

    private val _importingRules = MutableStateFlow(false)
    val importingRules: StateFlow<Boolean> = _importingRules.asStateFlow()

    val books: StateFlow<List<BookProjectEntity>> = app.repository.observeBooks()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val voices: StateFlow<List<VoiceSpeaker>> = kotlinx.coroutines.flow.combine(
        app.repository.observeVoices(),
        app.onlineEngineConfigStore.state
    ) { entities, _ ->
        app.onlineEngineConfigStore.applyOnlineFlags(entities.map { it.toProfile() }).map { it.toVoiceSpeaker() }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, app.roleRegistry.getAllVoices())

    val voiceEntities: StateFlow<List<VoiceProfileEntity>> = app.repository.observeVoices()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val enabledEnginesFilter: StateFlow<Set<String>?> = app.repository.observeEngines()
        .map { list ->
            if (list.isEmpty()) null
            else list.filter { it.isEnabled }.map { it.engineCode }.toSet()
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val onlineVoiceIds: StateFlow<Set<String>> = kotlinx.coroutines.flow.combine(
        app.repository.observeVoices(),
        app.onlineEngineConfigStore.state
    ) { entities, _ ->
        app.onlineEngineConfigStore.applyOnlineFlags(entities.map { it.toProfile() })
            .filter { it.isOnline }
            .map { it.id }
            .toSet()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val blacklistWords: StateFlow<List<String>> = app.repository.observeBlacklist()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val appSettings: StateFlow<AppSettings> = app.settingsStore.settings

    private val _serviceRunning = MutableStateFlow(app.httpServer.isRunning)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _serviceStartedAtMs = MutableStateFlow<Long?>(if (app.httpServer.isRunning) System.currentTimeMillis() else null)
    val serviceStartedAtMs: StateFlow<Long?> = _serviceStartedAtMs.asStateFlow()

    private val _probeResult = MutableStateFlow<DownstreamProbeResult?>(null)
    val probeResult: StateFlow<DownstreamProbeResult?> = _probeResult.asStateFlow()

    private val _diagnosticReport = MutableStateFlow<String?>(null)
    val diagnosticReport: StateFlow<String?> = _diagnosticReport.asStateFlow()

    private val _failedAuditionPrompt = MutableStateFlow<FailedAuditionPrompt?>(null)
    val failedAuditionPrompt: StateFlow<FailedAuditionPrompt?> = _failedAuditionPrompt.asStateFlow()

    private var auditionJob: Job? = null
    private val auditionGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    fun dismissFailedAuditionPrompt() {
        _failedAuditionPrompt.value = null
    }

    private val _statusMessage = MutableStateFlow("准备就绪，一键启动即可配合阅读 MD3 听书。")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _toastEvent = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val toastEvent = _toastEvent.asSharedFlow()

    private val _roles = MutableStateFlow(app.roleRegistry.getAllRoles())
    val roles: StateFlow<List<RoleEntry>> = _roles.asStateFlow()

    private val _ggufInfo = MutableStateFlow<GgufInspection?>(null)
    val ggufInfo: StateFlow<GgufInspection?> = _ggufInfo.asStateFlow()

    private val _selfTestResult = MutableStateFlow<LlmSelfTestResult?>(null)
    val selfTestResult: StateFlow<LlmSelfTestResult?> = _selfTestResult.asStateFlow()

    private val _isRunningSelfTest = MutableStateFlow(false)
    val isRunningSelfTest: StateFlow<Boolean> = _isRunningSelfTest.asStateFlow()

    private val _ggufOperationProgress = MutableStateFlow<String?>(null)
    val ggufOperationProgress: StateFlow<String?> = _ggufOperationProgress.asStateFlow()

    private val _sandboxResults = MutableStateFlow<List<SandboxComparisonRow>>(emptyList())
    val sandboxResults: StateFlow<List<SandboxComparisonRow>> = _sandboxResults.asStateFlow()

    private val _isTestingSandbox = MutableStateFlow(false)
    val isTestingSandbox: StateFlow<Boolean> = _isTestingSandbox.asStateFlow()

    private val _isAuditioning = MutableStateFlow(false)
    val isAuditioning: StateFlow<Boolean> = _isAuditioning.asStateFlow()

    private val _auditioningVoiceId = MutableStateFlow<String?>(null)
    val auditioningVoiceId: StateFlow<String?> = _auditioningVoiceId.asStateFlow()

    private val _memoryStats = MutableStateFlow(readMemorySnapshot())
    val memoryStats: StateFlow<MemoryStats> = _memoryStats.asStateFlow()

    init {
        refreshRolesSnapshot()
        probeDownstream(silent = true)
        inspectImportedGgufAsync()
        viewModelScope.launch {
            books.collect {
                delay(150L)
                _roles.value = app.roleRegistry.getAllRoles()
            }
        }
        viewModelScope.launch {
            liveLogs.collect {
                _roles.value = app.roleRegistry.getAllRoles()
            }
        }
        viewModelScope.launch {
            modelRuntimeStatus.collect {
                _memoryStats.value = readMemorySnapshot()
            }
        }
    }

    /** 仅在界面处于前台（STARTED）时由 Compose 生命周期驱动刷新，切后台/熄屏绝对零唤醒 */
    fun syncForegroundSnapshot() {
        _memoryStats.value = readMemorySnapshot()
        val running = app.httpServer.isRunning
        if (_serviceRunning.value != running) {
            _serviceRunning.value = running
            if (running && _serviceStartedAtMs.value == null) {
                _serviceStartedAtMs.value = System.currentTimeMillis()
            } else if (!running) {
                _serviceStartedAtMs.value = null
            }
        }
    }

    private fun postNotice(msg: String, showToast: Boolean = false) {
        _statusMessage.value = msg
        if (showToast) {
            _toastEvent.tryEmit(msg)
        }
    }

    fun toggleService() {
        if (app.httpServer.isRunning) {
            SmartProxyForegroundService.stopProxyOnly(app)
            app.httpServer.stop()
            app.chapterAudioPreloader.pausePrebuildingForIdle()
            app.chapterPreloader.pauseForIdle()
            app.downstreamClient.release()
            _serviceRunning.value = false
            _serviceStartedAtMs.value = null
            postNotice("智能配音服务已暂停（已停止后台预读并释放 MultiTTS 连接）", showToast = true)
        } else {
            SmartProxyForegroundService.start(app)
            _serviceRunning.value = true
            _serviceStartedAtMs.value = System.currentTimeMillis()
            postNotice("智能配音服务已启动，请打开阅读 App 开始听书", showToast = true)
        }
        refreshMemoryStats()
    }

    fun setNotificationKeepAlive(enabled: Boolean) {
        app.proxySettingsStore.update { it.copy(notificationKeepAlive = enabled) }
        if (app.httpServer.isRunning) {
            SmartProxyForegroundService.ensureKeepAlive(app)
        } else {
            SmartProxyForegroundService.stop(app)
        }
        postNotice(
            if (enabled) "已开启听书期间通知保活（未开代理时自动休眠不耗电）" else "已关闭通知保活",
            showToast = true
        )
    }

    fun setPreventCpuSleep(enabled: Boolean) {
        app.proxySettingsStore.update { it.copy(preventCpuSleep = enabled) }
        if (app.httpServer.isRunning) {
            SmartProxyForegroundService.ensureKeepAlive(app)
        }
        val msg = if (enabled) {
            "已开启听书动态防休眠（仅播放期间生效，无请求 5 分钟自动释放）"
        } else {
            "已关闭防休眠唤醒锁"
        }
        postNotice(msg, showToast = true)
    }

    fun syncKeepAliveOnStartup() {
        // v8.0.2 极致省电：代理未运行时绝不自动拉起前台保活服务
        if (app.httpServer.isRunning) {
            SmartProxyForegroundService.ensureKeepAlive(app)
        }
    }

    fun ensureServiceStarted() {
        if (!app.httpServer.isRunning) {
            SmartProxyForegroundService.start(app)
            _serviceRunning.value = true
            _serviceStartedAtMs.value = System.currentTimeMillis()
        }
    }

    fun setActiveListeningBook(bookId: Long) {
        viewModelScope.launch {
            val book = app.proxyBridgeSync.setActiveListeningBook(bookId)
            refreshRolesSnapshot()
            if (book != null) {
                postNotice("已设为当前听书：《${book.title}》", showToast = true)
            }
        }
    }

    fun probeDownstream(silent: Boolean = false) {
        viewModelScope.launch {
            val st = settings.value
            val res = app.downstreamClient.probeStatus(st)
            _probeResult.value = res
            // 代理未开启时，静默探测完毕立即解绑临时 MultiTTS 连接，防止后台拖着 MultiTTS 常驻耗电
            if (silent && !app.httpServer.isRunning) {
                app.downstreamClient.release()
            }
            if (res.forwarderOnline) {
                val baseUrl = "http://${st.downstreamHost}:${st.downstreamPort}"
                val synced = app.downstreamClient.fetchForwarderVoices(baseUrl)
                if (!synced.isNullOrEmpty()) {
                    app.repository.importForwarderVoices(synced)
                    if (!silent) {
                        postNotice("已同步 MultiTTS 转发器 ${synced.size} 个实时音色", showToast = true)
                    }
                } else if (!silent) {
                    postNotice(res.message, showToast = true)
                }
            } else if (!silent) {
                postNotice(res.message, showToast = true)
            }
            refreshMemoryStats()
        }
    }

    fun syncVoicesFromForwarder() {
        viewModelScope.launch {
            val st = settings.value
            val baseUrl = "http://${st.downstreamHost}:${st.downstreamPort}"
            val synced = app.downstreamClient.fetchForwarderVoices(baseUrl)
            if (!synced.isNullOrEmpty()) {
                val count = app.repository.importForwarderVoices(synced)
                postNotice("已从转发器同步并写入统一音色库 $count 个实时发音人", showToast = true)
            } else {
                val installedIds = app.downstreamClient.fetchInstalledAndroidTtsVoiceIds()
                if (installedIds.isNotEmpty()) {
                    postNotice("直控通道已检测到 MultiTTS ${installedIds.size} 个真实音色（可直接按角色精准切音）", showToast = true)
                } else {
                    postNotice("未检测到 HTTP /voices 接口；若已安装原版 MultiTTS 可直接使用「直控 MultiTTS」通道", showToast = true)
                }
            }
        }
    }

    fun setDownstreamMode(mode: DownstreamMode) {
        app.proxySettingsStore.update {
            it.copy(
                downstreamMode = mode,
                useDownstreamForwarder = (mode == DownstreamMode.HTTP_FORWARDER || mode == DownstreamMode.DIRECT_ANDROID_TTS)
            )
        }
        probeDownstream(silent = true)
        val desc = when (mode) {
            DownstreamMode.DIRECT_ANDROID_TTS -> "已切为逐句直控切音（推荐 · 请关闭 MultiTTS 合成对话）"
            DownstreamMode.HTTP_FORWARDER -> "已切为纯本地 HTTP 转发器模式"
            DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH -> "已切为 MultiTTS <<角色名>> 标注直通（需开启合成对话）"
            DownstreamMode.ANCHOR_COMPAT -> "已切为老版隐形锚点兼容模式"
        }
        postNotice(desc, showToast = true)
    }

    fun setNarratorFollowsMultiTts(follow: Boolean) {
        app.proxySettingsStore.update { it.copy(narratorFollowsMultiTtsDefault = follow) }
        postNotice(
            if (follow) "旁白已设为跟随原版 MultiTTS 当前主发音人" else "旁白已改为使用本应用指定的默认旁白音色",
            showToast = true
        )
    }

    fun runMultiTtsSelfDiagnostic() {
        viewModelScope.launch {
            postNotice("正在自检原版 MultiTTS 切音链路...")
            val activeBook = app.proxyBridgeSync.getActiveBookSnapshot()
            val roleSamples = if (activeBook != null) {
                app.roleRegistry.getRolesForBook(activeBook.title)
                    .filter { it.speakerId.isNotBlank() }
                    .take(2)
                    .map { r ->
                        val v = app.roleRegistry.findVoice(r.speakerId)
                        (v?.id ?: r.speakerId) to (v?.effectiveVoiceKey() ?: r.speakerId)
                    }
            } else {
                emptyList()
            }.ifEmpty {
                val st = settings.value
                listOf(
                    st.defaultMaleSpeakerId to (app.roleRegistry.findVoice(st.defaultMaleSpeakerId)?.effectiveVoiceKey() ?: st.defaultMaleSpeakerId),
                    st.defaultFemaleSpeakerId to (app.roleRegistry.findVoice(st.defaultFemaleSpeakerId)?.effectiveVoiceKey() ?: st.defaultFemaleSpeakerId)
                )
            }
            val report = app.downstreamClient.runSelfDiagnostic(roleSamples, settings.value)
            val text = buildString {
                appendLine(report.summary)
                if (report.voiceTests.isNotEmpty()) {
                    report.voiceTests.forEach { appendLine("• $it") }
                }
                append("8774 HTTP转发探活：${if (report.forwarderOnline) "在线" else "未响应（直控模式不依赖它）"}")
            }.trim()
            _diagnosticReport.value = text
            probeDownstream(silent = true)
            postNotice(report.summary, showToast = true)
        }
    }

    fun switchInferenceMode(mode: InferenceMode) {
        app.proxySettingsStore.setInferenceMode(mode)
        app.modelLifecycleManager.onModeChanged(mode)
        refreshMemoryStats()
        postNotice(
            when (mode) {
                InferenceMode.LIGHT_ONNX ->
                    "已切换至轻量离线模式：网文专精 NER + 轻量双向 ONNX 对白归属，省电零卡顿"
                InferenceMode.SMART_HYBRID ->
                    "已切换至智能切换模式：音效与有归属对话走轻量，无归属/心理/路人自动切精准（ONNX+GGUF 协同常驻）"
                InferenceMode.ENHANCED_LOCAL_LLM ->
                    "已切换至增强精准模式：复杂多人对白启用端侧 0.5B 专项小模型 + 滑动预读"
            }
        )
    }

    fun updateSettings(transform: (ProxySettings) -> ProxySettings) {
        app.proxySettingsStore.update(transform)
        app.chapterAudioPreloader.invalidateCache()
    }

    fun refreshMemoryStats() {
        _memoryStats.value = readMemorySnapshot()
    }

    fun releaseLoadedModels() {
        viewModelScope.launch(Dispatchers.IO) {
            app.chapterPreloader.pauseForIdle()
            val report = app.modelLifecycleManager.unloadAllWithReport("已手动卸载全部端侧模型")
            if (!app.httpServer.isRunning) {
                app.downstreamClient.release()
            }
            refreshMemoryStats()
            val msg = if (report.hadLoadedModels) {
                if (report.freedNativeMb > 0) {
                    "已彻底卸载模型：Native 内存 ${report.beforeNativeMb}MB → ${report.afterNativeMb}MB（释放 ${report.freedNativeMb}MB）"
                } else {
                    "已彻底卸载全部模型句柄（当前 Native ${report.afterNativeMb}MB）"
                }
            } else {
                "所有模型均已处于未加载状态（0MB 驻留）"
            }
            postNotice(msg, showToast = true)
        }
    }

    fun setModelsPaused(paused: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            app.proxySettingsStore.update { it.copy(modelsPaused = paused) }
            if (paused) {
                app.chapterPreloader.pauseForIdle()
                val report = app.modelLifecycleManager.pauseAllModels()
                if (!app.httpServer.isRunning) {
                    app.downstreamClient.release()
                }
                refreshMemoryStats()
                val suffix = if (report.hadLoadedModels) {
                    "（Native ${report.beforeNativeMb}MB → ${report.afterNativeMb}MB）"
                } else {
                    "（当前 0MB 驻留）"
                }
                postNotice("已暂停端侧模型并锁定，听书与后台不会自动重载$suffix", showToast = true)
            } else {
                app.modelLifecycleManager.resumeModels()
                refreshMemoryStats()
                postNotice("已恢复端侧模型，将在需要时按需自动加载", showToast = true)
            }
        }
    }

    fun toggleModelsPaused() {
        setModelsPaused(!app.modelLifecycleManager.isModelPaused())
    }

    fun inspectImportedGgufAsync() {
        viewModelScope.launch(Dispatchers.IO) {
            val path = settings.value.ggufModelPath
            if (path.isBlank()) {
                _ggufInfo.value = null
                return@launch
            }
            val file = File(path)
            _ggufInfo.value = GgufHeaderInspector.inspect(file)
            app.modelLifecycleManager.refreshRuntimeStatus()
            refreshMemoryStats()
        }
    }

    /** 彻底移除已导入的本地 .gguf 文件（先卸载内存，再删除私有目录文件并清空配置） */
    fun removeImportedGgufModel() {
        viewModelScope.launch(Dispatchers.IO) {
            app.chapterPreloader.pauseForIdle()
            app.modelLifecycleManager.unloadAllWithReport("移除已导入 GGUF 模型")
            val oldPath = settings.value.ggufModelPath
            val ggufDir = File(app.filesDir, "gguf")
            var freedFileMb = 0L
            if (oldPath.isNotBlank()) {
                val target = File(oldPath)
                runCatching {
                    val canonicalDir = ggufDir.canonicalPath
                    val canonicalTarget = target.canonicalPath
                    if (canonicalTarget.startsWith(canonicalDir + File.separator) && target.exists()) {
                        freedFileMb = target.length() / (1024L * 1024L)
                        target.delete()
                    }
                    File(target.parentFile, "${target.name}.compat.tmp").delete()
                    File(target.parentFile, "${target.name}.orig.bak").delete()
                }
            }
            app.proxySettingsStore.update {
                it.copy(
                    ggufModelPath = "",
                    ggufModelName = "",
                    ggufModelSizeMb = 0L
                )
            }
            _ggufInfo.value = null
            _selfTestResult.value = null
            app.modelLifecycleManager.refreshRuntimeStatus("已移除本地 GGUF 模型文件并清空内存")
            refreshMemoryStats()
            val sizeNote = if (freedFileMb > 0L) "（已释放 ${freedFileMb}MB 存储空间）" else ""
            postNotice("已卸载并彻底移除本地 GGUF 模型文件$sizeNote", showToast = true)
        }
    }

    /** 一键检测并实测本地 GGUF 模型（必要时先自动无损适配 Qwen3.5 融合张量，再真加载跑一条对白推理） */
    fun runLlmDiagnosticSelfTest() {
        if (_isRunningSelfTest.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isRunningSelfTest.value = true
            _selfTestResult.value = null
            try {
                if (app.modelLifecycleManager.isModelPaused()) {
                    app.proxySettingsStore.update { it.copy(modelsPaused = false) }
                    app.modelLifecycleManager.resumeModels()
                }
                val st = settings.value
                val path = st.ggufModelPath
                if (path.isNotBlank()) {
                    val file = File(path)
                    _ggufOperationProgress.value = "正在检视 GGUF 架构与张量布局..."
                    val preInfo = GgufCompatPatcher.inspectDeep(file)
                    _ggufInfo.value = preInfo
                    if (!preInfo.isValid) {
                        val fail = LlmSelfTestResult(ok = false, errorDetail = preInfo.advice)
                        _selfTestResult.value = fail
                        postNotice("模型检测未通过：${preInfo.advice}", showToast = true)
                        return@launch
                    }
                    if (preInfo.needsCompatPatch) {
                        // 先卸载可能存在的旧句柄再原地零损转换
                        app.modelLifecycleManager.unloadAllWithReport("准备兼容适配 Qwen3.5 融合张量")
                        val patchRes = GgufCompatPatcher.ensureEngineCompatible(file) { _, msg ->
                            _ggufOperationProgress.value = msg
                        }
                        if (!patchRes.success) {
                            val fail = LlmSelfTestResult(ok = false, errorDetail = patchRes.message)
                            _selfTestResult.value = fail
                            postNotice("兼容适配失败：${patchRes.message}", showToast = true)
                            return@launch
                        }
                        _ggufInfo.value = GgufCompatPatcher.inspectDeep(file)
                    }
                }
                _ggufOperationProgress.value = "正在加载模型并执行真实对白推理自检..."
                val backend = app.modelLifecycleManager.acquireLocalLlmOrNull(
                    settings = settings.value,
                    allowCoResideWithOnnx = (settings.value.inferenceMode == InferenceMode.SMART_HYBRID),
                    ignorePauseForDiagnostic = true
                )
                if (backend == null) {
                    val fail = LlmSelfTestResult(ok = false, errorDetail = "未获取到端侧 LLM 实例")
                    _selfTestResult.value = fail
                    postNotice("模型实测失败：未获取到端侧 LLM 实例", showToast = true)
                    return@launch
                }
                val res = backend.runSelfTest()
                _selfTestResult.value = res
                app.modelLifecycleManager.refreshRuntimeStatus(
                    note = if (res.ok) {
                        "模型实测正常：加载 ${res.loadMs}ms · 推理 ${res.inferMs}ms · 判定 ${res.parsedSpeaker}"
                    } else {
                        "模型实测失败：${res.errorDetail ?: "未知原因"}"
                    }
                )
                refreshMemoryStats()
                if (res.ok) {
                    val patchTag = if (res.compatPatched) "（已完成 Qwen3.5 零损兼容适配）" else ""
                    postNotice("模型实测通过$patchTag：加载 ${res.loadMs}ms，推理 ${res.inferMs}ms", showToast = true)
                } else {
                    postNotice("模型实测失败：${res.errorDetail ?: "请检查模型文件"}", showToast = true)
                }
            } finally {
                _ggufOperationProgress.value = null
                _isRunningSelfTest.value = false
            }
        }
    }

    private fun readMemorySnapshot(): MemoryStats {
        val rt = Runtime.getRuntime()
        val jvmUsedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt().coerceAtLeast(12)
        val nativeMb = (Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)).toInt().coerceAtLeast(0)
        val total = jvmUsedMb + nativeMb
        val mode = settings.value.inferenceMode
        val budget = when (mode) {
            InferenceMode.LIGHT_ONNX -> 360
            InferenceMode.SMART_HYBRID -> 1080
            InferenceMode.ENHANCED_LOCAL_LLM -> 960
        }
        return MemoryStats(
            totalMb = total,
            appJvmMb = jvmUsedMb,
            nativeModelMb = nativeMb,
            budgetMb = maxOf(budget, total + 32),
            engineSummary = app.modelLifecycleManager.activeEngineSummary()
        )
    }

    fun openOriginalMultiTts(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage("org.nobody.multitts")
        return if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(launch) }.isSuccess
        } else {
            postNotice("本机未检测到原版 MultiTTS (org.nobody.multitts)，请先安装", showToast = true)
            false
        }
    }

    fun openSystemTtsSettings(context: Context) {
        val intent = Intent("com.android.settings.TTS_SETTINGS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            postNotice("无法打开系统 TTS 设置页，请前往手机设置搜索“文字转语音”", showToast = true)
        }
    }

    /** 一键唤起 HapeLee/legado-with-MD3 导入 HTTP TTS 配置（先同步绑定本地端口避免导入竞态） */
    fun launchLegadoImport(context: Context) {
        viewModelScope.launch {
            val port = settings.value.httpServerPort
            val bindErr = withContext(Dispatchers.IO) {
                runCatching {
                    app.httpServer.start(port)
                    app.diagnostics.recordServerError(null)
                }.exceptionOrNull()
            }
            if (bindErr != null) {
                val msg = "本地 HTTP 端口 $port 启动失败：${bindErr.message}"
                app.diagnostics.recordServerError(msg)
                postNotice(msg, showToast = true)
                return@launch
            }
            SmartProxyForegroundService.start(app)
            _serviceRunning.value = true
            if (_serviceStartedAtMs.value == null) {
                _serviceStartedAtMs.value = System.currentTimeMillis()
            }

            val uriStr = LegadoHttpTtsServer.buildLegadoImportUri(port)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                context.startActivity(intent)
                app.proxySettingsStore.update { it.copy(legadoImportedOnce = true) }
                postNotice("已唤起阅读导入：点确定后请在阅读「朗读设置→朗读引擎」选中本代理", showToast = true)
            }.onFailure {
                copyLegadoJsonToClipboard(context)
            }
        }
    }

    fun copyLegadoJsonToClipboard(context: Context) {
        val json = LegadoHttpTtsServer.buildLegadoHttpTtsJson(settings.value.httpServerPort)
        copyTextToClipboard(
            context = context,
            label = "legado_http_tts",
            text = json,
            toast = "已复制阅读配置 JSON，可在阅读 App 朗读引擎右上角粘贴导入"
        )
        app.proxySettingsStore.update { it.copy(legadoImportedOnce = true) }
    }

    fun copyTextToClipboard(context: Context, label: String, text: String, toast: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        postNotice(toast, showToast = true)
    }

    fun dismissOnboarding() {
        app.proxySettingsStore.update { it.copy(onboardingDismissed = true) }
    }

    fun resetOnboarding() {
        app.proxySettingsStore.update { it.copy(onboardingDismissed = false) }
        postNotice("已重新开启首页“3 步快速启用”引导", showToast = true)
    }

    /** 真声试听统一音色库单条 VoiceProfile */
    fun auditionSingleVoice(profile: VoiceProfile) {
        auditionSingleVoice(profile.toVoiceSpeaker())
    }

    /** 真声试听单个发音人 */
    fun auditionSingleVoice(voice: VoiceSpeaker) {
        val gen = auditionGeneration.incrementAndGet()
        auditionJob?.cancel()
        app.downstreamClient.cancelActiveSynthesis()
        AuditionPlayer.stop()
        _failedAuditionPrompt.value = null

        auditionJob = viewModelScope.launch {
            _isAuditioning.value = true
            _auditioningVoiceId.value = voice.id
            val opts = app.settingsStore.settings.value.voiceDisplayOptions
            val shownName = VoiceProfile.formatDisplayTitle(
                rawDisplayName = voice.displayName,
                speakerCode = voice.speakerCode,
                customName = voice.customName,
                showSymbols = opts.showDecorativeSymbols
            )
            val cleanSpeakName = VoiceProfile.cleanShortName(voice.customName.ifBlank { voice.displayName }, voice.speakerCode)
            val resolvedOnline = voice.isOnline ||
                app.onlineEngineConfigStore.isVoiceOnline(voice.id, voice.engineCode, voice.speakerCode)
            postNotice(
                if (resolvedOnline) "正在通过原生在线引擎合成「$shownName」..."
                else "正在通过原版 MultiTTS 合成「$shownName」..."
            )
            val curSettings = settings.value
            val effSpeed = (50f * curSettings.globalVoiceSpeed * voice.speed).toInt().coerceIn(25, 100)
            val effPitch = (curSettings.globalVoicePitch * voice.pitch).coerceIn(0.5f, 2.0f)
            val effVolume = (curSettings.globalVoiceVolume * voice.volume).coerceIn(0.2f, 2.0f)
            val outcome = try {
                withContext(Dispatchers.IO) {
                    app.downstreamClient.synthesizeSegmentWithDiagnostics(
                        text = "你好，我是${cleanSpeakName}，正在为你智能配音朗读小说。",
                        voiceId = voice.id,
                        voiceCode = voice.effectiveVoiceKey(),
                        voiceDisplayName = voice.displayName,
                        isNarration = false,
                        speed = effSpeed,
                        settings = curSettings,
                        allowDefaultFallback = false,
                        pitch = effPitch,
                        volume = effVolume,
                        synthTimeoutMs = com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient.AUDITION_SYNTH_TIMEOUT_MS
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            }
            if (gen != auditionGeneration.get()) return@launch
            if (outcome.status == VoiceSwitchStatus.VOICE_REJECTED_FALLBACK || outcome.wavBytes.size <= 120) {
                _isAuditioning.value = false
                _auditioningVoiceId.value = null
                val reason = when {
                    resolvedOnline -> "在线引擎暂无响应，请检查网络连接或引擎配置"
                    outcome.detail.isNotBlank() -> "「$shownName」试听失败：${outcome.detail}"
                    else -> "未收到音频响应，请先打开一次原版 MultiTTS 确认已安装该语音包"
                }
                postNotice(reason, showToast = false)
                _failedAuditionPrompt.value = FailedAuditionPrompt(
                    voiceId = voice.id,
                    displayName = shownName,
                    reason = reason
                )
                return@launch
            }
            postNotice("「$shownName」${outcome.detail}，正在播放...")
            AuditionPlayer.playWavBytes(app, outcome.wavBytes) { ok, err ->
                if (gen != auditionGeneration.get()) return@playWavBytes
                _isAuditioning.value = false
                _auditioningVoiceId.value = null
                if (!ok && err != null) {
                    postNotice("试听播放失败：$err", showToast = true)
                } else if (outcome.status != VoiceSwitchStatus.VOICE_REJECTED_FALLBACK) {
                    postNotice("「$shownName」试听完成（${outcome.detail}）")
                }
            }
        }
    }

    /** 首页“3 步快速启用”一键试听：优先采用当前听书真实角色生成测试对话，验证 <<角色名>> 标注与在线/离线混播 */
    fun auditionSampleDialogue() {
        val activeBook = app.proxyBridgeSync.getActiveBookSnapshot()
        val explicitRoles = if (activeBook != null) {
            app.roleRegistry.getRolesForBook(activeBook.title).filter { !it.isDynamic && it.speakerId.isNotBlank() }
        } else {
            emptyList()
        }
        val femaleRole = explicitRoles.firstOrNull { it.gender == com.multitts.assigner.data.model.Gender.FEMALE }?.name ?: "苏晴"
        val maleRole = explicitRoles.firstOrNull { it.gender == com.multitts.assigner.data.model.Gender.MALE }?.name ?: "林深"

        val sample = """
            $femaleRole 翻开调查记录，眉头微微皱起。
            “记录显示现场的时间线有几处对不上，你那边查到什么线索了吗？”
            “先把出入名单和监控节点核对一遍，保持联络。”${maleRole}道。
            “明白，我们分头排查。”
        """.trimIndent()
        auditionCustomNovel(sample, markVerifiedOnSuccess = true, bookTitleOverride = activeBook?.title)
    }

    /** 真声试听任意小说文本（自动识别旁白、对话与音效，按设置执行标注直通或在线/离线混合路由拼接） */
    fun auditionCustomNovel(
        novelText: String,
        markVerifiedOnSuccess: Boolean = false,
        bookTitleOverride: String? = null
    ) {
        if (novelText.isBlank()) return
        viewModelScope.launch {
            _isAuditioning.value = true
            _auditioningVoiceId.value = "__CUSTOM__"
            postNotice("正在识别角色、注入标注并合成音频...")
            val (mergedWav, switchSummary, hasFallback) = withContext(Dispatchers.IO) {
                app.soundAndRuleRepository.ensureInitialized()
                val paragraphs = novelText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val st = settings.value
                val bookKey = bookTitleOverride?.takeIf { it.isNotBlank() }
                    ?: app.proxyBridgeSync.getActiveBookSnapshot()?.title
                    ?: "__AUDITION_PREVIEW__"
                val tempReg = RoleRegistry(
                    app.nerModelData,
                    initialVoices = app.roleRegistry.getAllVoices(),
                    initialRoles = app.roleRegistry.getAllRoles()
                ).apply {
                    defaultVoiceSourceScope = app.roleRegistry.defaultVoiceSourceScope
                }
                val tempSm = DialogueStateMachine(app.nerModelData, tempReg).apply {
                    commonBigrams = app.stateMachine.commonBigrams
                }
                val tempCoord = AttributionCoordinator(
                    roleRegistry = tempReg,
                    stateMachine = tempSm,
                    modelLifecycleManager = app.modelLifecycleManager,
                    soundAndRuleEngine = app.soundAndRuleRepository.engine
                )
                val synthParts = ArrayList<Pair<ByteArray, Int>>()
                var totalDialogue = 0
                var totalHits = 0
                var totalSfx = 0
                var lastFallback: String? = null
                val injectedPreviews = ArrayList<String>()

                for (i in paragraphs.indices) {
                    val para = paragraphs[i]
                    val decs = tempCoord.attributeParagraph(
                        bookName = bookKey,
                        paragraph = para,
                        settings = st,
                        lookaheadParagraph = paragraphs.getOrNull(i + 1),
                        recordToLiveLog = false
                    )
                    if (st.downstreamMode == DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH) {
                        val preview = MultiTtsMarkupInjector.injectRoleMarkup(para, decs, tempReg, bookKey, st)
                        if (preview.injectedTags.isNotEmpty()) {
                            injectedPreviews.addAll(preview.injectedTags)
                        }
                    }
                    val synth = app.downstreamClient.synthesizeDecisionsWav(
                        decisions = decs,
                        bookKey = bookKey,
                        speed = 50,
                        settings = st,
                        roleRegistry = tempReg,
                        diagnostics = null,
                        originalParagraph = para
                    )
                    if (synth.wavBytes.size > 44) {
                        synthParts.add(synth.wavBytes to st.pauseBetweenRolesMs)
                    }
                    totalDialogue += synth.dialogueTotal
                    totalHits += synth.dialogueHits
                    totalSfx += synth.soundEffectsTriggered
                    if (synth.lastFallbackDetail != null) lastFallback = synth.lastFallbackDetail
                }
                val combinedWav = if (synthParts.size == 1) synthParts.first().first else WavAudioUtils.mergeWavsWithGaps(synthParts)
                val sfxNote = if (totalSfx > 0) " · 触发音效 ${totalSfx} 个" else ""
                val tagNote = if (injectedPreviews.isNotEmpty()) " [已注: ${injectedPreviews.distinct().take(3).joinToString("/")}]" else ""
                val summary = if (totalDialogue > 0) {
                    if (lastFallback != null && totalHits < totalDialogue) {
                        "对话命中 ${totalHits}/${totalDialogue}（部分回落：${lastFallback}）$sfxNote$tagNote"
                    } else {
                        "对话命中 ${totalHits}/${totalDialogue}$sfxNote$tagNote"
                    }
                } else {
                    "旁白合成完成$sfxNote"
                }
                Triple(combinedWav, summary, lastFallback != null && totalHits == 0)
            }
            refreshMemoryStats()
            if (mergedWav.size <= 4096) {
                _isAuditioning.value = false
                _auditioningVoiceId.value = null
                postNotice("未能从 MultiTTS 获取有效语音，请确认已安装原版 MultiTTS 或导入可用在线音色", showToast = true)
                return@launch
            }
            if (markVerifiedOnSuccess) {
                app.proxySettingsStore.update { it.copy(auditionVerifiedOnce = true) }
            }
            postNotice("播放中 · $switchSummary", showToast = hasFallback)
            AuditionPlayer.playWavBytes(app, mergedWav) { ok, err ->
                _isAuditioning.value = false
                _auditioningVoiceId.value = null
                postNotice(
                    if (ok) "试听完成 · $switchSummary" else "播放失败：${err.orEmpty()}",
                    showToast = !ok
                )
            }
        }
    }

    fun stopAudition() {
        auditionGeneration.incrementAndGet()
        auditionJob?.cancel()
        auditionJob = null
        app.downstreamClient.cancelActiveSynthesis()
        AuditionPlayer.stop()
        _isAuditioning.value = false
        _auditioningVoiceId.value = null
        postNotice("已停止试听")
    }

    /** 在音色库中直接将音色设为默认旁白 / 第一人称主角 / 系统提示 */
    fun setDefaultSpecialVoice(slot: SpecialVoiceSlot, profile: VoiceProfile) {
        app.proxySettingsStore.update {
            when (slot) {
                SpecialVoiceSlot.NARRATOR -> it.copy(narratorSpeakerId = profile.id)
                SpecialVoiceSlot.PROTAGONIST -> it.copy(protagonistSpeakerId = profile.id)
                SpecialVoiceSlot.SYSTEM -> it.copy(systemSpeakerId = profile.id)
            }
        }
        val shown = VoiceProfile.formatSingleLineLabel(
            rawDisplayName = profile.displayName,
            speakerCode = profile.speakerCode,
            customName = profile.customName,
            engineName = profile.engineName,
            options = app.settingsStore.settings.value.voiceDisplayOptions
        )
        postNotice("已将${slot.label}设为「$shown」", showToast = true)
    }

    fun setNarratorVoice(voice: VoiceSpeaker) {
        app.proxySettingsStore.update { it.copy(narratorSpeakerId = voice.id) }
        val shown = VoiceProfile.formatSingleLineLabel(
            rawDisplayName = voice.displayName,
            speakerCode = voice.speakerCode,
            customName = voice.customName,
            engineName = voice.engineName,
            options = app.settingsStore.settings.value.voiceDisplayOptions
        )
        postNotice("已将默认旁白设为「$shown」", showToast = true)
    }

    /** 在角色表中直接为指定角色修改并锁定音色（自动双向回写 Room 书库） */
    fun updateRoleVoice(role: RoleEntry, voice: VoiceSpeaker) {
        viewModelScope.launch(Dispatchers.IO) {
            app.roleRegistry.lockRoleVoice(role.group, role.name, voice)
            refreshRolesSnapshot()
            val shown = VoiceProfile.formatSingleLineLabel(
                rawDisplayName = voice.displayName,
                speakerCode = voice.speakerCode,
                customName = voice.customName,
                engineName = voice.engineName,
                options = app.settingsStore.settings.value.voiceDisplayOptions
            )
            postNotice("已为「${role.name}」锁定音色：$shown", showToast = true)
        }
    }

    /** 在代理角色表中对单个角色重新随机分配音色（不改动其他角色，保留原锁定状态，尽量避开当前音色） */
    fun reassignSingleRole(role: RoleEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            val appSettings = app.settingsStore.settings.value
            val dbRoleId = app.repository.findRoleIdInBookGroup(role.group, role.name)
            if (dbRoleId != null) {
                app.repository.reassignSingleRole(dbRoleId, appSettings.defaultVoiceSourceScope)
                    .onSuccess { outcome ->
                        val v = outcome.voice
                        // 立即同步对应书到 RoleRegistry 后刷新页面快照
                        val entity = app.database.roleDao().getById(dbRoleId)
                        if (entity != null) {
                            app.proxyBridgeSync.syncBookToRegistry(entity.bookId)
                        }
                        refreshRolesSnapshot()
                        if (v != null && outcome.changed) {
                            val label = VoiceProfile.formatSingleLineLabel(
                                rawDisplayName = v.displayName,
                                speakerCode = v.speakerCode,
                                customName = v.customName,
                                engineName = v.engineName,
                                options = appSettings.voiceDisplayOptions
                            )
                            postNotice("已为「${outcome.roleName}」重分音色：$label（${v.tier.badge}）", showToast = true)
                        } else if (v != null) {
                            val label = VoiceProfile.formatSingleLineLabel(
                                rawDisplayName = v.displayName,
                                speakerCode = v.speakerCode,
                                customName = v.customName,
                                engineName = v.engineName,
                                options = appSettings.voiceDisplayOptions
                            )
                            postNotice("「${outcome.roleName}」当前池无其他可替换音色，保持：$label", showToast = true)
                        }
                    }
                    .onFailure { err ->
                        postNotice(err.message ?: "单角色重分音色失败", showToast = true)
                    }
                return@launch
            }

            // 内存角色（如通用路人桶或未落库组）按同规则在 RoleRegistry 中单角色重分
            val allEntities = app.database.voiceDao().getAll()
            val profiles = app.onlineEngineConfigStore.applyOnlineFlags(allEntities.map { it.toProfile() })
            val prefs = allEntities.associate { it.id to it.toPreference() }
            val enabledEngines = app.database.voiceDao().getEngines()
                .filter { it.isEnabled }
                .map { it.engineCode }
                .toSet()
            val groupRoles = app.roleRegistry.getRolesForBook(role.group)
            val domainRoles = groupRoles.map { entry ->
                RoleItem(
                    name = entry.name,
                    aliases = entry.aliases,
                    dialogueCount = entry.dialogueCount,
                    totalCount = entry.mentionCount.coerceAtLeast(entry.dialogueCount),
                    gender = entry.gender,
                    ageGroup = entry.ageGroup.toAssignerAgeGroup(),
                    speakerId = entry.speakerId.ifBlank { null },
                    speakerName = entry.speakerName.ifBlank { null },
                    isLocked = entry.isLocked,
                    isHidden = !entry.activate,
                    isDynamic = entry.isDynamic
                )
            }
            val targetDomain = domainRoles.firstOrNull { it.name == role.name } ?: RoleItem(
                name = role.name,
                aliases = role.aliases,
                dialogueCount = role.dialogueCount,
                totalCount = role.mentionCount.coerceAtLeast(role.dialogueCount),
                gender = role.gender,
                ageGroup = role.ageGroup.toAssignerAgeGroup(),
                speakerId = role.speakerId.ifBlank { null },
                speakerName = role.speakerName.ifBlank { null },
                isLocked = role.isLocked,
                isHidden = !role.activate,
                isDynamic = role.isDynamic
            )
            val options = AssignOptions(
                sortMetric = appSettings.defaultSortMetric,
                minSpeakThreshold = appSettings.defaultMinSpeakThreshold,
                exclusiveHeroCount = appSettings.defaultExclusiveHeroCount,
                includeGenericRoles = appSettings.defaultIncludeGenericRoles,
                excludeAllNarrators = appSettings.excludeAllNarrators,
                enabledEngines = enabledEngines,
                enableIntervalRecycle = appSettings.enableIntervalRecycle,
                recycleSafeGapChars = appSettings.recycleSafeGapChars,
                tierCutoffs = appSettings.tierCutoffs,
                voiceSourceScope = appSettings.defaultVoiceSourceScope,
                excludedAutoAssignPools = appSettings.voiceDisplayOptions.excludedAutoAssignPools
            )
            val res = VoiceAssigner.reassignSingleRole(
                targetRole = targetDomain,
                allRoles = domainRoles,
                voices = profiles,
                preferences = prefs,
                options = options,
                avoidCurrentVoice = true
            )
            val assigned = res.assignedVoice
            if (assigned == null) {
                postNotice("当前筛选条件下暂无可用音色，请检查音色库与引擎开关", showToast = true)
                return@launch
            }
            app.roleRegistry.updateRoleVoicePreservingLock(
                bookGroup = role.group,
                roleName = role.name,
                voice = assigned.toVoiceSpeaker(),
                persistToDb = true
            )
            refreshRolesSnapshot()
            val assignedLabel = VoiceProfile.formatSingleLineLabel(
                rawDisplayName = assigned.displayName,
                speakerCode = assigned.speakerCode,
                customName = assigned.customName,
                engineName = assigned.engineName,
                options = appSettings.voiceDisplayOptions
            )
            if (res.changed) {
                postNotice("已为「${role.name}」重分音色：$assignedLabel（${assigned.tier.badge}）", showToast = true)
            } else {
                postNotice("「${role.name}」当前池无其他可替换音色，保持：$assignedLabel", showToast = true)
            }
        }
    }

    /** 导入原版 MultiTTS 语音包 (.zip / config.yaml) 到全应用统一音色库 */
    fun importVoicePack(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            app.repository.importVoicePack(uri)
                .onSuccess { count ->
                    postNotice("语音包导入成功：新增/更新 $count 个发音人到统一音色库", showToast = true)
                }
                .onFailure { err ->
                    postNotice("语音包导入失败：${errMsg(err)}", showToast = true)
                }
        }
    }

    /** 导入外部或分享过来的 roles.zip / roles.yaml：自动落库并设为当前听书 */
    fun importRolesZip(uri: Uri) {
        viewModelScope.launch {
            app.proxyBridgeSync.importRolesZipToLibrary(uri)
                .onSuccess { (book, count) ->
                    refreshRolesSnapshot()
                    postNotice("已导入《${book.title}》($count 个角色) 并设为当前听书", showToast = true)
                }
                .onFailure { err ->
                    postNotice("角色包导入失败：${errMsg(err)}", showToast = true)
                }
        }
    }

    /** 回写导出标准原版 roles.zip */
    fun exportRolesZip(uri: Uri, bookGroup: String = "默认小说") {
        viewModelScope.launch(Dispatchers.IO) {
            val activeBook = app.proxyBridgeSync.getActiveBookSnapshot()
            val targetGroup = if (bookGroup == "默认小说" && activeBook != null) activeBook.title else bookGroup
            val list = if (targetGroup == "全部") {
                app.roleRegistry.getAllRoles()
            } else {
                app.roleRegistry.getRolesForBook(targetGroup).ifEmpty { app.roleRegistry.getAllRoles() }
            }
            val result = runCatching {
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    RolesZipCodec.writeRolesZip(out, targetGroup, list, includeMasterCast = true)
                } ?: error("无法打开输出文件")
            }
            postNotice(
                result.fold(
                    onSuccess = { "已导出标准 MultiTTS roles.zip（包含 ${list.size} 个角色）" },
                    onFailure = { "导出 roles.zip 失败：${errMsg(it)}" }
                ),
                showToast = true
            )
        }
    }

    /** 导入并深度检视外置 GGUF 小模型文件（检测到新版 Qwen3.5 融合张量时自动零损适配） */
    fun importGgufModel(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _ggufOperationProgress.value = "正在复制 GGUF 模型文件到私有目录..."
            try {
                app.modelLifecycleManager.unloadAllWithReport("切换导入新的 GGUF 模型")
                _selfTestResult.value = null
                val fileName = queryFileName(uri) ?: "local_llm.gguf"
                val dir = File(app.filesDir, "gguf")
                if (!dir.exists()) dir.mkdirs()
                val target = File(dir, fileName)
                val copyRes = runCatching {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(target).use { out -> input.copyTo(out, bufferSize = 256 * 1024) }
                    } ?: error("无法读取 GGUF 文件")
                    _ggufOperationProgress.value = "正在校验 GGUF 架构与张量兼容性..."
                    var info = GgufCompatPatcher.inspectDeep(target)
                    var compatNote = ""
                    if (info.isValid && info.needsCompatPatch) {
                        val patchRes = GgufCompatPatcher.ensureEngineCompatible(target) { _, msg ->
                            _ggufOperationProgress.value = msg
                        }
                        if (patchRes.success) {
                            compatNote = patchRes.message
                            info = GgufCompatPatcher.inspectDeep(target)
                        } else {
                            compatNote = "注意：${patchRes.message}"
                        }
                    }
                    info to compatNote
                }
                copyRes.onSuccess { (info, compatNote) ->
                    _ggufInfo.value = info
                    if (info.isValid) {
                        app.proxySettingsStore.update {
                            it.copy(
                                ggufModelPath = target.absolutePath,
                                ggufModelName = info.fileName,
                                ggufModelSizeMb = info.fileSizeMb
                            )
                        }
                        app.modelLifecycleManager.refreshRuntimeStatus(
                            note = if (compatNote.isNotBlank()) "已导入 ${info.fileName} · $compatNote" else "已导入 ${info.fileName}（按需加载）"
                        )
                        val toastMsg = buildString {
                            append("模型导入成功：")
                            if (compatNote.isNotBlank()) {
                                append(compatNote)
                            } else {
                                append(info.compatSummary.ifBlank { info.advice })
                            }
                        }
                        postNotice(toastMsg, showToast = true)
                    } else {
                        target.delete()
                        postNotice("模型校验未通过：${info.advice}", showToast = true)
                    }
                }.onFailure { err ->
                    postNotice("导入 GGUF 失败：${errMsg(err)}", showToast = true)
                }
            } finally {
                _ggufOperationProgress.value = null
                refreshMemoryStats()
            }
        }
    }

    /** 导出无转发器老版 MultiTTS 兜底隐形锚点兼容包 (含 roles.yaml 与 replaces.yaml) */
    fun exportAnchorCompatBundle(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val activeBook = app.proxyBridgeSync.getActiveBookSnapshot()
            val targetRoles = if (activeBook != null) {
                app.roleRegistry.getRolesForBook(activeBook.title).ifEmpty { app.roleRegistry.getAllRoles() }
            } else {
                app.roleRegistry.getAllRoles()
            }
            val pair = RolesZipCodec.buildAnchorCompatPair(activeBook?.title ?: "智能锚点兼容", targetRoles)
            val res = runCatching {
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    java.util.zip.ZipOutputStream(out).use { zos ->
                        zos.putNextEntry(java.util.zip.ZipEntry("roles.yaml"))
                        zos.write(pair.first.toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                        zos.putNextEntry(java.util.zip.ZipEntry("replaces.yaml"))
                        zos.write(pair.second.toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                    }
                } ?: error("无法写入目标文件")
            }
            postNotice(
                res.fold(
                    onSuccess = { "已导出隐形锚点兼容包（含 roles.yaml + replaces.yaml），共 ${targetRoles.size} 个角色" },
                    onFailure = { "导出锚点兼容包失败：${errMsg(it)}" }
                ),
                showToast = true
            )
        }
    }

    /** 查询某条对话前后 5000 字内出现的所有候选角色（按字距由近到远） */
    fun getNearbySpeakersForLog(logItem: AttributionLogItem, windowChars: Int = 5000): List<String> {
        return app.coordinator.getNearbySpeakersForLog(logItem, windowChars)
    }

    /** 观察某次听书记录（一级）下的全部对话判定明细（二级） */
    fun observeLogsForSession(sessionId: Long): kotlinx.coroutines.flow.Flow<List<AttributionLogItem>> {
        return app.decisionHistoryRepository.observeLogsForSession(sessionId)
    }

    /** 删除单次听书记录（自动级联删除其下的对话判定明细） */
    fun deleteListeningSession(sessionId: Long, label: String) {
        viewModelScope.launch(Dispatchers.IO) {
            app.decisionHistoryRepository.deleteSession(sessionId)
            postNotice("已删除听书记录「$label」", showToast = true)
        }
    }

    /** 清空全部听书与对话判定历史记录 */
    fun clearAllListeningHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            app.decisionHistoryRepository.clearAllHistory()
            postNotice("已清空全部听书判定记录", showToast = true)
        }
    }

    /** 实时/历史日志一键纠偏：指定正确说话人与音色，自动双向回写书库、更新听书记录统计并即时在线学习入库 */
    fun correctLogSpeaker(logItem: AttributionLogItem, targetSpeakerName: String, voice: VoiceSpeaker?) {
        viewModelScope.launch(Dispatchers.IO) {
            val st = settings.value
            val chosenVoice = voice ?: app.roleRegistry.resolveOrAssignVoice(
                logItem.bookName, targetSpeakerName, st
            ).let { r -> app.roleRegistry.findVoice(r.voiceId) }
            if (chosenVoice != null) {
                app.roleRegistry.lockRoleVoice(logItem.bookName, targetSpeakerName, chosenVoice)
            }
            // 找出本句之前最近一位真实发言人，辅助在线学习判断“误判换人 vs 误判续说”
            val prevSpeaker = app.stateMachine.getRecentHistory(logItem.bookName)
                .asReversed()
                .firstOrNull {
                    it.utteranceText != logItem.utteranceText &&
                        it.segmentType == com.multitts.assigner.proxy.compat.SegmentType.DIALOGUE &&
                        !it.speakerKey.isNullOrBlank() &&
                        it.speakerKey != com.multitts.assigner.proxy.compat.SpecialRoles.NARRATOR_KEY
                }?.speakerKey
            val learnedTotal = app.correctionLearningEngine.recordCorrection(
                bookKey = logItem.bookName,
                utteranceText = logItem.utteranceText,
                contextSnippet = logItem.contextSnippet,
                segmentType = logItem.segmentType,
                predictedSpeaker = logItem.speakerKey,
                correctedSpeaker = targetSpeakerName,
                prevSpeakerBeforeThis = prevSpeaker
            )
            app.stateMachine.overrideLastSpeaker(logItem.bookName, targetSpeakerName)
            val resolvedVoiceName = chosenVoice?.speakerName ?: targetSpeakerName
            val resolvedVoiceId = chosenVoice?.effectiveVoiceKey() ?: logItem.assignedVoiceId
            app.coordinator.refreshLogEntryCorrection(
                logId = logItem.id,
                newSpeakerName = targetSpeakerName,
                newVoiceName = resolvedVoiceName,
                newVoiceId = resolvedVoiceId
            )
            app.decisionHistoryRepository.recordManualCorrection(
                logId = logItem.id,
                sessionIdHint = logItem.sessionId,
                newSpeakerName = targetSpeakerName,
                newVoiceName = resolvedVoiceName,
                newVoiceId = resolvedVoiceId
            )
            val anchoredChapter = app.coordinator.getAnchoredScriptChapter(logItem.bookName) ?: -1
            app.bookScriptStore.updateSingleEntry(
                bookTitle = logItem.bookName,
                utteranceText = logItem.utteranceText,
                newSpeaker = targetSpeakerName,
                chapterIndexHint = anchoredChapter,
                segmentType = if (logItem.segmentType == com.multitts.assigner.proxy.compat.SegmentType.THOUGHT) "THOUGHT" else "DIALOGUE",
                paragraphText = logItem.contextSnippet
            )
            // 纠错即联动失效后续预加载缓存，防止一步错引起后续连续串音
            app.chapterPreloader.clearCache()
            app.chapterAudioPreloader.invalidateCache()
            refreshRolesSnapshot()
            postNotice(
                "已纠偏为 $targetSpeakerName 并学习入库（累计学习 ${learnedTotal} 条，双引擎已即时生效）",
                showToast = true
            )
        }
    }

    fun blacklistWord(word: String, bookGroup: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            app.roleRegistry.addBlacklistWord(word, bookGroup)
            refreshRolesSnapshot()
            postNotice("已将误判词「$word」加入全局黑名单，后续不再识别为人名", showToast = true)
        }
    }

    fun removeBlacklistWord(word: String) {
        viewModelScope.launch(Dispatchers.IO) {
            app.repository.removeBlacklistWord(word)
            postNotice("已从黑名单移除「$word」", showToast = true)
        }
    }

    /** 试测台：同一文本对比运行 轻量档 vs 增强档 */
    fun runSandboxComparison(novelText: String, alsoRunEnhanced: Boolean) {
        if (novelText.isBlank()) return
        viewModelScope.launch {
            _isTestingSandbox.value = true
            val paragraphs = novelText.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val current = settings.value

            val rows = withContext(Dispatchers.Default) {
                val sandboxBook = "__SANDBOX_PREVIEW__"
                val isolatedRegistry = RoleRegistry(
                    app.nerModelData,
                    initialVoices = app.roleRegistry.getAllVoices(),
                    initialRoles = app.roleRegistry.getAllRoles()
                )
                val smLight = DialogueStateMachine(app.nerModelData, isolatedRegistry).apply {
                    commonBigrams = app.stateMachine.commonBigrams
                }
                val coordLight = AttributionCoordinator(
                    isolatedRegistry, smLight, app.modelLifecycleManager, soundAndRuleEngine = app.soundAndRuleRepository.engine
                )

                val lightList = ArrayList<AttributionDecision>()
                val lightSettings = current.copy(inferenceMode = InferenceMode.LIGHT_ONNX)
                for (i in paragraphs.indices) {
                    val next = paragraphs.getOrNull(i + 1)
                    lightList.addAll(
                        coordLight.attributeParagraph(
                            bookName = sandboxBook,
                            paragraph = paragraphs[i],
                            settings = lightSettings,
                            lookaheadParagraph = next,
                            recordToLiveLog = false
                        )
                    )
                }

                val enhancedList = if (alsoRunEnhanced) {
                    val regEnh = RoleRegistry(
                        app.nerModelData,
                        initialVoices = app.roleRegistry.getAllVoices(),
                        initialRoles = app.roleRegistry.getAllRoles()
                    )
                    val smEnh = DialogueStateMachine(app.nerModelData, regEnh).apply {
                        commonBigrams = app.stateMachine.commonBigrams
                    }
                    val coordEnh = AttributionCoordinator(
                        regEnh, smEnh, app.modelLifecycleManager, soundAndRuleEngine = app.soundAndRuleRepository.engine
                    )
                    val out = ArrayList<AttributionDecision>()
                    val enhSettings = current.copy(inferenceMode = InferenceMode.ENHANCED_LOCAL_LLM)
                    for (i in paragraphs.indices) {
                        val next = paragraphs.getOrNull(i + 1)
                        out.addAll(
                            coordEnh.attributeParagraph(
                                bookName = sandboxBook,
                                paragraph = paragraphs[i],
                                settings = enhSettings,
                                lookaheadParagraph = next,
                                recordToLiveLog = false
                            )
                        )
                    }
                    out
                } else emptyList()

                lightList.mapIndexed { idx, lDec ->
                    val typeLabel = when (lDec.segment.type) {
                        SegmentType.NARRATION -> "旁白"
                        SegmentType.DIALOGUE -> "对白"
                        SegmentType.SYSTEM -> "系统"
                        SegmentType.THOUGHT -> "独白"
                        SegmentType.SOUND_EFFECT -> "音效"
                    }
                    SandboxComparisonRow(
                        text = lDec.segment.text,
                        segmentTypeLabel = typeLabel,
                        lightResult = lDec,
                        enhancedResult = enhancedList.getOrNull(idx)
                    )
                }
            }
            _sandboxResults.value = rows
            _isTestingSandbox.value = false
            refreshMemoryStats()
        }
    }

    /** 按指定槽位导入单类配置包 (.zip / .yaml) 并自动激活对应总开关 */
    fun importRulePackForKind(kind: ImportedPackKind, uri: Uri) {
        viewModelScope.launch {
            _importingRules.value = true
            val fileName = queryFileName(uri) ?: "config.zip"
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.openInputStream(uri)?.use { stream ->
                        app.soundAndRuleRepository.importPackForKind(kind, fileName, stream)
                    } ?: error("无法读取所选文件")
                }
            }
            app.audioEffectDecoder.clearCache()
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            res.onSuccess { imported ->
                when (imported.kind) {
                    ImportedPackKind.AUDIOS_ENGINE,
                    ImportedPackKind.AUDIOS_ROLES,
                    ImportedPackKind.AUDIOS_REPLACES -> {
                        if (!settings.value.enableSoundEffects) {
                            updateSettings { it.copy(enableSoundEffects = true) }
                        }
                    }
                    ImportedPackKind.READING_DATETIME,
                    ImportedPackKind.READING_POLYPHONE -> {
                        if (!settings.value.enableReadingRules) {
                            updateSettings { it.copy(enableReadingRules = true) }
                        }
                    }
                }
                postNotice(imported.message, showToast = true)
            }.onFailure { err ->
                postNotice("导入失败（$fileName）：${errMsg(err)}", showToast = true)
            }
        }
    }

    /** 独立清空指定槽位配置包 */
    fun clearRulePack(kind: ImportedPackKind) {
        viewModelScope.launch {
            _importingRules.value = true
            app.soundAndRuleRepository.clearPack(kind)
            app.audioEffectDecoder.clearCache()
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            postNotice("已清空「${kind.label}」", showToast = true)
        }
    }

    /** 专供「朗读修正与多音词规则」页导入，强制归入朗读规则，绝不误分流到音效触发规则 */
    fun importReadingRuleUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _importingRules.value = true
            val summaries = ArrayList<String>()
            val errors = ArrayList<String>()
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val fileName = queryFileName(uri) ?: "replaces.yaml"
                    val res = runCatching {
                        app.contentResolver.openInputStream(uri)?.use { stream ->
                            app.soundAndRuleRepository.importReadingRulesZipOrYaml(fileName, stream)
                        } ?: error("无法打开文件")
                    }
                    res.onSuccess { summaries.add(it.message) }
                        .onFailure { errors.add("$fileName: ${errMsg(it)}") }
                }
            }
            if (summaries.isNotEmpty()) {
                updateSettings { it.copy(enableReadingRules = true) }
            }
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            val finalMsg = buildString {
                if (summaries.isNotEmpty()) append(summaries.joinToString("；"))
                if (errors.isNotEmpty()) {
                    if (isNotEmpty()) append(" | 失败：")
                    append(errors.joinToString("；"))
                }
            }.ifBlank { "未导入任何朗读规则" }
            postNotice(finalMsg, showToast = true)
        }
    }

    /** 一键将旧版误归类到音效触发规则里的非音效文本替换规则迁回多音词规则列表 */
    fun migrateMisplacedReadingRulesFromSoundTriggers() {
        viewModelScope.launch {
            _importingRules.value = true
            val (moved, shouldDisableSfx) = app.soundAndRuleRepository.migrateMisplacedSoundTriggerRulesToPolyphone()
            if (moved > 0) {
                updateSettings {
                    it.copy(
                        enableReadingRules = true,
                        enableSoundEffects = if (shouldDisableSfx) false else it.enableSoundEffects
                    )
                }
            }
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            if (moved > 0) {
                val extra = if (shouldDisableSfx) "（已同步关闭误开启的音效开关）" else ""
                postNotice("已将 $moved 条规则迁回「多音词」列表，现在可自由开关与删除$extra", showToast = true)
            } else {
                postNotice("未检测到可迁移的误归类规则", showToast = true)
            }
        }
    }

    /** 一键清空旧版误归类到音效触发规则里的非音效文本替换规则 */
    fun clearMisplacedSoundTriggerRules() {
        viewModelScope.launch {
            _importingRules.value = true
            val (removed, shouldDisableSfx) = app.soundAndRuleRepository.clearMisplacedSoundTriggerRules()
            if (shouldDisableSfx) {
                updateSettings { it.copy(enableSoundEffects = false) }
            }
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            if (removed > 0) {
                postNotice("已清理 $removed 条误归类的文本替换规则", showToast = true)
            } else {
                postNotice("未检测到误归类规则", showToast = true)
            }
        }
    }

    fun setReadingRulesEnabled(enabled: Boolean) {
        updateSettings { it.copy(enableReadingRules = enabled) }
        app.chapterAudioPreloader.invalidateCache()
    }

    fun setAllowLatinPinyinRules(enabled: Boolean) {
        updateSettings { it.copy(allowLatinPinyinRules = enabled) }
        app.chapterAudioPreloader.invalidateCache()
    }

    /** 热更新端侧大模型实时与离线/后台推理超时（毫秒），不重载已驻留内存的模型 */
    fun updateLocalLlmTimeouts(realtimeMs: Long, offlineMs: Long) {
        val clampedRealtime = realtimeMs.coerceIn(
            com.multitts.assigner.proxy.inference.LocalLlamaServerBackend.MIN_REALTIME_TIMEOUT_MS,
            com.multitts.assigner.proxy.inference.LocalLlamaServerBackend.MAX_REALTIME_TIMEOUT_MS
        )
        val clampedOffline = offlineMs.coerceIn(
            com.multitts.assigner.proxy.inference.LocalLlamaServerBackend.MIN_OFFLINE_TIMEOUT_MS,
            com.multitts.assigner.proxy.inference.LocalLlamaServerBackend.MAX_OFFLINE_TIMEOUT_MS
        )
        updateSettings {
            it.copy(
                localLlmTimeoutMs = clampedRealtime,
                localLlmOfflineTimeoutMs = clampedOffline
            )
        }
        app.modelLifecycleManager.updateLocalLlmTimeouts(clampedRealtime, clampedOffline)
    }

    /** 批量导入 MultiTTS 音效引擎 / 音效角色 / 音效替换 / 日期时间 / 多音词 配置包 (.zip / .yaml) */
    fun importSoundOrRuleUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _importingRules.value = true
            val summaries = ArrayList<String>()
            val errors = ArrayList<String>()
            val importedKinds = HashSet<ImportedPackKind>()
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val fileName = queryFileName(uri) ?: "config.zip"
                    val res = runCatching {
                        app.contentResolver.openInputStream(uri)?.use { stream ->
                            app.soundAndRuleRepository.importZipOrYaml(fileName, stream)
                        } ?: error("无法打开文件")
                    }
                    res.onSuccess {
                        summaries.add(it.message)
                        importedKinds.add(it.kind)
                    }.onFailure { errors.add("$fileName: ${errMsg(it)}") }
                }
            }
            if (importedKinds.any { it == ImportedPackKind.AUDIOS_ENGINE || it == ImportedPackKind.AUDIOS_ROLES || it == ImportedPackKind.AUDIOS_REPLACES }) {
                updateSettings { it.copy(enableSoundEffects = true) }
            }
            if (importedKinds.any { it == ImportedPackKind.READING_DATETIME || it == ImportedPackKind.READING_POLYPHONE }) {
                updateSettings { it.copy(enableReadingRules = true) }
            }
            app.audioEffectDecoder.clearCache()
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            val finalMsg = buildString {
                if (summaries.isNotEmpty()) append(summaries.joinToString("；"))
                if (errors.isNotEmpty()) {
                    if (isNotEmpty()) append(" | 失败：")
                    append(errors.joinToString("；"))
                }
            }.ifBlank { "未导入任何配置" }
            postNotice(finalMsg, showToast = true)
        }
    }

    fun clearAllSoundAndRulePacks() {
        viewModelScope.launch {
            _importingRules.value = true
            app.soundAndRuleRepository.clearAllPacks()
            app.audioEffectDecoder.clearCache()
            updateSettings { it.copy(enableSoundEffects = false, enableReadingRules = false) }
            _importingRules.value = false
            postNotice("已清空全部外部音效与朗读规则包", showToast = true)
        }
    }

    /** 音色库 -> 音效库：自由导入任意音频文件 (.mp3/.wav/.ogg/.m4a) 或 MultiTTS 音效包 (.zip/.yaml) */
    fun importSoundEffectFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _importingRules.value = true
            var singleCount = 0
            val packSummaries = ArrayList<String>()
            val errors = ArrayList<String>()
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val fileName = queryFileName(uri) ?: "sound.mp3"
                    val lower = fileName.lowercase()
                    val isAudioFile = lower.endsWith(".mp3") || lower.endsWith(".wav") ||
                        lower.endsWith(".ogg") || lower.endsWith(".m4a")
                    val res = runCatching {
                        app.contentResolver.openInputStream(uri)?.use { stream ->
                            if (isAudioFile) {
                                app.soundAndRuleRepository.importSingleSoundEffect(fileName, stream)
                                singleCount++
                            } else {
                                val r = app.soundAndRuleRepository.importZipOrYaml(fileName, stream)
                                packSummaries.add(r.message)
                            }
                        } ?: error("无法读取文件")
                    }
                    res.onFailure { errors.add("$fileName: ${errMsg(it)}") }
                }
            }
            if (singleCount > 0 || packSummaries.isNotEmpty()) {
                updateSettings { it.copy(enableSoundEffects = true) }
            }
            app.audioEffectDecoder.clearCache()
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            val msg = buildString {
                if (singleCount > 0) append("已导入 $singleCount 个独立音效")
                if (packSummaries.isNotEmpty()) {
                    if (isNotEmpty()) append("；")
                    append(packSummaries.joinToString("；"))
                }
                if (errors.isNotEmpty()) {
                    if (isNotEmpty()) append(" | 失败：")
                    append(errors.joinToString("；"))
                }
            }.ifBlank { "未导入任何音效" }
            postNotice(msg, showToast = true)
        }
    }

    fun updateUserSoundEffect(id: String, displayName: String, triggerKeywords: String, enabled: Boolean) {
        viewModelScope.launch {
            app.soundAndRuleRepository.updateUserSoundEffect(id, displayName, triggerKeywords, enabled)
            postNotice("已更新音效「$displayName」配置")
        }
    }

    fun deleteUserSoundEffect(id: String, displayName: String) {
        viewModelScope.launch {
            app.soundAndRuleRepository.deleteUserSoundEffect(id)
            app.audioEffectDecoder.clearCache()
            postNotice("已删除音效「$displayName」", showToast = true)
        }
    }

    fun clearImportedSoundPack() {
        viewModelScope.launch {
            app.soundAndRuleRepository.clearImportedSoundPack()
            app.audioEffectDecoder.clearCache()
            postNotice("已清空导入的 MultiTTS 音效包", showToast = true)
        }
    }

    fun addSoundTriggerRule(name: String, group: String, source: String, target: String, isRegex: Boolean) {
        viewModelScope.launch {
            app.soundAndRuleRepository.addSoundTriggerRule(name, group, source, target, isRegex)
            app.chapterAudioPreloader.invalidateCache()
            postNotice("已新增音效触发规则「${name.ifBlank { source }}」", showToast = true)
        }
    }

    fun toggleSoundTriggerRule(rule: EditableSoundTriggerRule) {
        viewModelScope.launch {
            app.soundAndRuleRepository.toggleSoundTriggerRule(rule)
            app.chapterAudioPreloader.invalidateCache()
        }
    }

    fun updateSoundTriggerRule(
        rule: EditableSoundTriggerRule,
        name: String,
        group: String,
        source: String,
        target: String,
        isRegex: Boolean,
        activate: Boolean
    ) {
        viewModelScope.launch {
            app.soundAndRuleRepository.updateSoundTriggerRule(rule, name, group, source, target, isRegex, activate)
            app.chapterAudioPreloader.invalidateCache()
            postNotice("已更新触发规则「$name」", showToast = true)
        }
    }

    fun deleteSoundTriggerRule(rule: EditableSoundTriggerRule) {
        viewModelScope.launch {
            app.soundAndRuleRepository.deleteSoundTriggerRule(rule)
            app.chapterAudioPreloader.invalidateCache()
            postNotice("已删除触发规则「${rule.name}」", showToast = true)
        }
    }

    fun clearSoundTriggerRules() {
        viewModelScope.launch {
            _importingRules.value = true
            app.soundAndRuleRepository.clearSoundTriggerRules()
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            postNotice("已清空音效触发规则", showToast = true)
        }
    }

    fun auditionSoundEffect(mp3FileName: String, displayName: String) {
        viewModelScope.launch {
            _isAuditioning.value = true
            _auditioningVoiceId.value = "sfx:$mp3FileName"
            val wav = withContext(Dispatchers.IO) {
                val raw = app.soundAndRuleRepository.readAudioEffectMp3Bytes(mp3FileName) ?: return@withContext null
                app.audioEffectDecoder.decodeAudioBytesToWav(mp3FileName, raw, settings.value.soundEffectVolume)
            }
            if (wav == null || wav.size <= 44) {
                _isAuditioning.value = false
                _auditioningVoiceId.value = null
                postNotice("音效「$displayName」解码失败或音频文件损坏", showToast = true)
                return@launch
            }
            AuditionPlayer.playWavBytes(app, wav) { ok, err ->
                _isAuditioning.value = false
                _auditioningVoiceId.value = null
                if (!ok && err != null) {
                    postNotice("音效播放失败：$err", showToast = true)
                }
            }
        }
    }

    fun addCustomReadingRule(name: String, source: String, target: String, isRegex: Boolean) {
        viewModelScope.launch {
            app.soundAndRuleRepository.addCustomRule(name, source, target, isRegex)
            val autoEnabled = if (!settings.value.enableReadingRules) {
                app.proxySettingsStore.update { it.copy(enableReadingRules = true) }
                true
            } else {
                false
            }
            app.chapterAudioPreloader.invalidateCache()
            val suffix = if (autoEnabled) "（已自动开启朗读修正开关并刷新缓存）" else "（已刷新预读缓存）"
            postNotice("已添加自定义纠偏规则：$source -> $target$suffix", showToast = true)
        }
    }

    fun toggleCustomReadingRule(id: String) {
        viewModelScope.launch {
            app.soundAndRuleRepository.toggleCustomRule(id)
            app.chapterAudioPreloader.invalidateCache()
        }
    }

    fun deleteCustomReadingRule(id: String) {
        viewModelScope.launch {
            app.soundAndRuleRepository.deleteCustomRule(id)
            app.chapterAudioPreloader.invalidateCache()
        }
    }

    fun toggleReadingRule(rule: EditableReadingRule) {
        viewModelScope.launch {
            app.soundAndRuleRepository.toggleReadingRule(rule)
            app.chapterAudioPreloader.invalidateCache()
        }
    }

    fun batchSetReadingRulesActive(rules: List<EditableReadingRule>, activate: Boolean) {
        viewModelScope.launch {
            val changed = app.soundAndRuleRepository.batchSetReadingRulesActive(rules, activate)
            app.chapterAudioPreloader.invalidateCache()
            val action = if (activate) "开启" else "关闭"
            if (changed > 0) {
                postNotice("已一键$action $changed 条规则（已刷新预读缓存）", showToast = true)
            } else {
                postNotice("当前筛选下的规则已全部$action", showToast = true)
            }
        }
    }

    fun updateReadingRule(
        rule: EditableReadingRule,
        name: String,
        group: String,
        source: String,
        target: String,
        isRegex: Boolean,
        activate: Boolean
    ) {
        viewModelScope.launch {
            app.soundAndRuleRepository.updateReadingRule(rule, name, group, source, target, isRegex, activate)
            app.chapterAudioPreloader.invalidateCache()
            postNotice("已更新规则「$name」（已刷新预读缓存）", showToast = true)
        }
    }

    fun deleteReadingRule(rule: EditableReadingRule) {
        viewModelScope.launch {
            app.soundAndRuleRepository.deleteReadingRule(rule)
            app.chapterAudioPreloader.invalidateCache()
            postNotice("已删除规则「${rule.name}」（已刷新预读缓存）", showToast = true)
        }
    }

    fun clearAllReadingRules() {
        viewModelScope.launch {
            _importingRules.value = true
            app.soundAndRuleRepository.clearAllReadingRules()
            updateSettings { it.copy(enableReadingRules = false) }
            app.chapterAudioPreloader.invalidateCache()
            _importingRules.value = false
            postNotice("已清空全部朗读修正与多音词规则", showToast = true)
        }
    }

    fun runRulePreview(sampleText: String) {
        if (sampleText.isBlank()) return
        viewModelScope.launch(Dispatchers.Default) {
            app.soundAndRuleRepository.ensureInitialized()
            val st = settings.value
            val basePreview = app.soundAndRuleRepository.engine.previewParagraph(sampleText, st)
            val lines = sampleText.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val activeBook = app.proxyBridgeSync.getActiveBookSnapshot()?.title ?: "__PREVIEW__"
            val tempReg = RoleRegistry(
                app.nerModelData,
                initialVoices = app.roleRegistry.getAllVoices(),
                initialRoles = app.roleRegistry.getAllRoles()
            )
            val tempSm = DialogueStateMachine(app.nerModelData, tempReg).apply {
                commonBigrams = app.stateMachine.commonBigrams
            }
            val tempCoord = AttributionCoordinator(
                roleRegistry = tempReg,
                stateMachine = tempSm,
                modelLifecycleManager = app.modelLifecycleManager,
                soundAndRuleEngine = app.soundAndRuleRepository.engine
            )
            val annotatedLines = lines.map { line ->
                val decs = tempCoord.attributeParagraph(
                    bookName = activeBook,
                    paragraph = line,
                    settings = st,
                    recordToLiveLog = false
                )
                val injected = MultiTtsMarkupInjector.injectRoleMarkup(line, decs, tempReg, activeBook, st)
                if (st.enableReadingRules && app.soundAndRuleRepository.hasAnyReadingRulesReady()) {
                    app.soundAndRuleRepository.engine.applyReadingRulesToSpeechText(
                        text = injected.annotatedText,
                        settings = st,
                        preserveRoleMarkup = true
                    ).first
                } else {
                    injected.annotatedText
                }
            }
            val longSubChunks = basePreview.readingSegments
                .filter { it.first != SegmentType.SOUND_EFFECT }
                .flatMap { (_, segText) ->
                    LongSentenceProsodyStabilizer.splitForOfflineTts(
                        text = segText,
                        enabled = st.enableLongSentenceProsodyProtection,
                        thresholdChars = st.longSentenceSplitThreshold
                    )
                }
                .map { it.text to it.convertedFromComma }
            _rulePreview.value = basePreview.copy(
                markupAnnotatedText = annotatedLines.joinToString("\n"),
                longSentenceSubChunks = longSubChunks
            )
        }
    }

    fun updateAdFilterSettings(transform: (ProxySettings) -> ProxySettings) {
        updateSettings(transform)
        app.coordinator.clearLocalLlmNoiseCache()
        app.chapterAudioPreloader.invalidateCache()
    }

    fun addCustomAdRule(name: String, pattern: String, isRegex: Boolean, wholeParagraph: Boolean) {
        viewModelScope.launch {
            runCatching {
                app.adFilterRepository.addCustomRule(name, pattern, isRegex, wholeParagraph)
            }.onSuccess {
                app.coordinator.clearLocalLlmNoiseCache()
                app.chapterAudioPreloader.invalidateCache()
                postNotice("已添加自定义屏蔽规则：${it.name}")
            }.onFailure { e ->
                postNotice("添加失败：${errMsg(e)}")
            }
        }
    }

    fun updateCustomAdRule(rule: com.multitts.assigner.proxy.rules.CustomAdFilterRule) {
        viewModelScope.launch {
            runCatching {
                app.adFilterRepository.updateCustomRule(rule)
            }.onSuccess {
                app.coordinator.clearLocalLlmNoiseCache()
                app.chapterAudioPreloader.invalidateCache()
                postNotice("已更新屏蔽规则：${rule.name}")
            }.onFailure { e ->
                postNotice("更新失败：${errMsg(e)}")
            }
        }
    }

    fun toggleCustomAdRule(id: String, enabled: Boolean) {
        viewModelScope.launch {
            app.adFilterRepository.toggleCustomRule(id, enabled)
            app.coordinator.clearLocalLlmNoiseCache()
            app.chapterAudioPreloader.invalidateCache()
        }
    }

    fun deleteCustomAdRule(id: String) {
        viewModelScope.launch {
            app.adFilterRepository.deleteCustomRule(id)
            app.coordinator.clearLocalLlmNoiseCache()
            app.chapterAudioPreloader.invalidateCache()
            postNotice("已删除自定义屏蔽规则")
        }
    }

    fun addAdWhitelist(phrase: String, isRegex: Boolean = false) {
        viewModelScope.launch {
            runCatching {
                app.adFilterRepository.addWhitelistEntry(phrase, isRegex)
            }.onSuccess {
                app.coordinator.clearLocalLlmNoiseCache()
                app.chapterAudioPreloader.invalidateCache()
                postNotice("已加入防误杀白名单：${it.phrase.take(18)}")
            }.onFailure { e ->
                postNotice("添加白名单失败：${errMsg(e)}")
            }
        }
    }

    fun toggleAdWhitelist(id: String, enabled: Boolean) {
        viewModelScope.launch {
            app.adFilterRepository.toggleWhitelistEntry(id, enabled)
            app.coordinator.clearLocalLlmNoiseCache()
            app.chapterAudioPreloader.invalidateCache()
        }
    }

    fun deleteAdWhitelist(id: String) {
        viewModelScope.launch {
            app.adFilterRepository.deleteWhitelistEntry(id)
            app.coordinator.clearLocalLlmNoiseCache()
            app.chapterAudioPreloader.invalidateCache()
            postNotice("已移出白名单")
        }
    }

    fun clearAdFilterLogs() {
        app.adFilterRepository.clearRecentLogs()
    }

    fun previewAdFilterLines(
        rawMultiLine: String,
        treatAsChapterBoundary: Boolean
    ): List<com.multitts.assigner.proxy.rules.NoiseFilterResult> {
        val st = settings.value
        val activeBook = st.activeBookTitle.ifBlank { "默认小说" }
        val custom = app.adFilterRepository.currentCustomRules()
        val white = app.adFilterRepository.currentWhitelist()
        return rawMultiLine.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                val scriptDir = app.bookScriptStore.lookupCleanDirective(activeBook, line)
                com.multitts.assigner.proxy.rules.AdAndNoiseFilterEngine.evaluateParagraph(
                    rawParagraph = line,
                    settings = st,
                    customRules = custom,
                    whitelist = white,
                    scriptDirective = scriptDir,
                    isChapterBoundary = treatAsChapterBoundary
                )
            }
            .toList()
    }

    fun refreshRolesSnapshot() {
        _roles.value = app.roleRegistry.getAllRoles()
    }

    private fun errMsg(t: Throwable): String = t.message ?: "未知错误"

    private fun queryFileName(uri: Uri): String? {
        return runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    override fun onCleared() {
        AuditionPlayer.stop()
        super.onCleared()
    }

    companion object {
        val RECOMMENDED_GGUF_MODELS = listOf(
            RecommendedGgufModel(
                title = "Qwen3.5-2B Q4_K_M",
                spec = "~1.3GB，12GB+ 内存推荐，新一代高性价比底座",
                officialUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
                mirrorUrl = "https://hf-mirror.com/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf"
            ),
            RecommendedGgufModel(
                title = "Qwen3-4B-Instruct-2507 Q4_K_M",
                spec = "~2.5GB，非思考高速指令版（无<think>延迟，适合预标注）",
                officialUrl = "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
                mirrorUrl = "https://hf-mirror.com/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf"
            ),
            RecommendedGgufModel(
                title = "Qwen3.5-4B Q4_K_M",
                spec = "~2.7GB，大内存设备推荐，适合离线剧本预标注",
                officialUrl = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
                mirrorUrl = "https://hf-mirror.com/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf"
            ),
            RecommendedGgufModel(
                title = "Qwen2.5-1.5B-Instruct Q4_K_M",
                spec = "~986MB，12GB 内存流畅均衡",
                officialUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
                mirrorUrl = "https://hf-mirror.com/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf"
            ),
            RecommendedGgufModel(
                title = "Qwen2.5-0.5B-Instruct Q4_K_M",
                spec = "~398MB，8GB 内存轻量快速",
                officialUrl = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
                mirrorUrl = "https://hf-mirror.com/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"
            )
        )
    }
}
