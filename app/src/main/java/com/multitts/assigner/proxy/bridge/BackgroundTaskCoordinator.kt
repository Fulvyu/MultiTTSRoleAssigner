package com.multitts.assigner.proxy.bridge

import android.net.Uri
import com.multitts.assigner.MultiTtsApp
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.engine.BookExportOptions
import com.multitts.assigner.engine.BookExportResult
import com.multitts.assigner.engine.BookResourceExporter
import com.multitts.assigner.engine.LegadoConfig
import com.multitts.assigner.engine.ScriptPreannotateOptions
import com.multitts.assigner.engine.SmallModelVerifyOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程级后台长任务协调器（挂载于 Application 生命周期）：
 * 统一托管离线剧本预标注、小模型章节复核、本地全书扫描与阅读联动扫描，
 * 避免 Activity/ViewModel 因切后台或内存压力被回收而取消任务；
 * 重新打开界面时可无缝恢复实时进度与控制权。
 */
class BackgroundTaskCoordinator(
    private val app: MultiTtsApp
) {
    private val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _scanProgress = MutableStateFlow<ScanProgress?>(null)
    val scanProgress: StateFlow<ScanProgress?> = _scanProgress.asStateFlow()

    private val _scanMinimizedToBackground = MutableStateFlow(false)
    val scanMinimizedToBackground: StateFlow<Boolean> = _scanMinimizedToBackground.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    private val _bookSelectedEvents = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    val bookSelectedEvents: SharedFlow<Long> = _bookSelectedEvents.asSharedFlow()

    private val _scriptStatsRefreshEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val scriptStatsRefreshEvents: SharedFlow<String> = _scriptStatsRefreshEvents.asSharedFlow()

    data class SmallModelVerifyPrompt(
        val bookId: Long,
        val bookTitle: String
    )

    private val _exportReadyEvents = MutableSharedFlow<BookExportResult>(extraBufferCapacity = 4)
    val exportReadyEvents: SharedFlow<BookExportResult> = _exportReadyEvents.asSharedFlow()

    private val _smallModelVerifyPromptEvents = MutableSharedFlow<SmallModelVerifyPrompt>(extraBufferCapacity = 4)
    val smallModelVerifyPromptEvents: SharedFlow<SmallModelVerifyPrompt> = _smallModelVerifyPromptEvents.asSharedFlow()

    private val cancelFlag = AtomicBoolean(false)
    private val isTaskRunning = AtomicBoolean(false)

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    @Volatile
    private var lastNotificationStage: String = ""

    fun hasActiveTask(): Boolean = isTaskRunning.get() || activeJob?.isActive == true

    fun stopActiveTask() {
        cancelFlag.set(true)
        val stage = _scanProgress.value?.stage.orEmpty()
        val msg = when {
            stage.contains("预标注") -> "正在停止预标注并保留已完成章节..."
            stage.contains("复核") -> "正在停止章节复核并保留已处理结果..."
            stage.contains("抓取") || stage.contains("导出") || stage.contains("筛查") -> "正在停止导出并打包已抓取章节..."
            else -> "正在停止扫描并保留已识别角色..."
        }
        _toastEvents.tryEmit(msg)
    }

    fun minimizeToBackground() {
        _scanMinimizedToBackground.value = true
        val stage = _scanProgress.value?.stage.orEmpty()
        val msg = when {
            stage.contains("预标注") -> "离线剧本预标注已切入后台运行，可在通知栏查看进度"
            stage.contains("复核") -> "小模型复核已切入后台运行，可在通知栏查看进度"
            else -> "已切入后台运行，可在通知栏查看进度"
        }
        _toastEvents.tryEmit(msg)
    }

    fun restoreDialog() {
        _scanMinimizedToBackground.value = false
    }

    fun startBookScriptPreannotate(
        bookId: Long,
        bookTitle: String,
        options: ScriptPreannotateOptions
    ) {
        if (!tryAcquireTaskSlot()) return
        activeJob = taskScope.launch {
            val initProgress = ScanProgress("准备离线剧本预标注", 0.02f, "正在初始化本地推理引擎...", canStopEarly = true)
            beginForegroundSession(bookTitle, initProgress)

            val cfgSnapshot = app.settingsStore.settings.value
            val legadoCfg = LegadoConfig(
                mode = cfgSnapshot.legadoMode,
                customPackage = cfgSnapshot.legadoCustomPackage,
                httpBaseUrl = cfgSnapshot.legadoHttpBaseUrl
            )
            val result = try {
                app.bookScriptPreannotator.annotateBook(
                    bookId = bookId,
                    settings = app.proxySettingsStore.currentSettings(),
                    legadoConfig = legadoCfg,
                    options = options,
                    isCancelled = { cancelFlag.get() },
                    onHeartbeat = { BookScanForegroundService.pulseWakeLock() }
                ) { progress ->
                    _scanProgress.value = progress
                    updateNotificationThrottled(bookTitle, progress)
                }
            } finally {
                endForegroundSession()
            }

            result.onSuccess { summary ->
                app.chapterPreloader.clearCache()
                app.chapterAudioPreloader.invalidateCache()
                _scriptStatsRefreshEvents.tryEmit(bookTitle)
                val prefix = if (summary.stoppedEarly) "已停止并保存已完成章节：" else "剧本预标注完成："
                _toastEvents.tryEmit(
                    "$prefix 新标 ${summary.processedChapters} 章（跳过 ${summary.skippedChapters} 章，入库 ${summary.annotatedEntriesCount} 句）"
                )
            }.onFailure { err ->
                app.chapterPreloader.clearCache()
                app.chapterAudioPreloader.invalidateCache()
                _scriptStatsRefreshEvents.tryEmit(bookTitle)
                _toastEvents.tryEmit("离线剧本预标注失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun startSmallModelVerify(
        bookId: Long,
        bookTitle: String,
        options: SmallModelVerifyOptions
    ) {
        if (!tryAcquireTaskSlot()) return
        activeJob = taskScope.launch {
            val initProgress = ScanProgress("小模型章节复核", 0.02f, "正在准备端侧小模型与原文章节...", canStopEarly = true)
            beginForegroundSession(bookTitle, initProgress)

            val res = try {
                app.repository.verifyBookRolesWithSmallModel(
                    bookId = bookId,
                    options = options,
                    autoModeOnlyIfModelReady = false,
                    isCancelled = { cancelFlag.get() }
                ) { p ->
                    _scanProgress.value = p
                    updateNotificationThrottled(bookTitle, p)
                }
            } finally {
                endForegroundSession()
            }

            res.onSuccess { r ->
                val engineNote = if (r.usedLocalSmallModel) {
                    if (r.chaptersReadCount > 0) "（已回读 ${r.chaptersReadCount} 章）" else "（已联动端侧小模型）"
                } else {
                    "（未检测到端侧小模型，已执行规则深度净化）"
                }
                val prefix = if (r.stoppedEarly) "已停止并保留结果" else "章节复核完成"
                val parts = buildList {
                    if (r.mergedOrFixedCount > 0) add("修正/合并 ${r.mergedOrFixedCount} 个")
                    if (r.droppedCount > 0) add("剔除 ${r.droppedCount} 个误判")
                    if (r.profileAdjustedCount > 0) add("性别/年龄纠偏 ${r.profileAdjustedCount} 个")
                }
                val msg = if (parts.isEmpty()) {
                    "$prefix：未发现需要调整的角色$engineNote"
                } else {
                    "$prefix：${parts.joinToString("、")}$engineNote"
                }
                _toastEvents.tryEmit(msg)
            }.onFailure { err ->
                _toastEvents.tryEmit("章节复核失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun startImportBook(
        uri: Uri,
        existingBookId: Long?,
        notifTitle: String,
        scanMode: ScanMode,
        voiceSourceScope: VoiceSourceScope?,
        openAfter: Boolean
    ) {
        if (!tryAcquireTaskSlot()) return
        activeJob = taskScope.launch {
            val initProgress = ScanProgress("准备中", 0.02f, "正在打开文件...")
            beginForegroundSession(notifTitle, initProgress)

            val result = try {
                app.repository.importAndAnalyzeBook(
                    uri = uri,
                    existingBookId = existingBookId,
                    scanMode = scanMode,
                    voiceSourceScope = voiceSourceScope,
                    isCancelled = { cancelFlag.get() }
                ) { progress ->
                    _scanProgress.value = progress
                    updateNotificationThrottled(notifTitle, progress)
                }
            } finally {
                endForegroundSession()
            }

            val wasStopped = cancelFlag.get()
            result.onSuccess { bookId ->
                if (openAfter) {
                    _bookSelectedEvents.tryEmit(bookId)
                }
                val msg = when {
                    wasStopped -> "已保留中断前扫描出的角色并完成配音"
                    existingBookId != null -> "追更增量分析完成"
                    else -> "小说解析与自动配音完成"
                }
                _toastEvents.tryEmit(msg)
                if (app.repository.hasInstalledLocalSmallModel()) {
                    val savedTitle = runCatching { app.database.bookDao().getById(bookId)?.title }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: notifTitle
                    _smallModelVerifyPromptEvents.tryEmit(SmallModelVerifyPrompt(bookId, savedTitle))
                }
            }.onFailure { err ->
                _toastEvents.tryEmit("导入失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun startImportFromLegado(
        legadoBook: LegadoBookInfo,
        resolvedAuthority: String?,
        rangeMode: LegadoRangeMode,
        customStartOneBased: Int,
        customEndOneBased: Int,
        scanMode: ScanMode,
        voiceSourceScope: VoiceSourceScope?
    ) {
        if (!tryAcquireTaskSlot()) return
        activeJob = taskScope.launch {
            val initProgress = ScanProgress("准备联动阅读", 0.02f, "正在连接阅读书架...")
            beginForegroundSession(legadoBook.name, initProgress)

            val result = try {
                app.repository.importAndAnalyzeLegadoBook(
                    legadoBook = legadoBook,
                    resolvedAuthority = resolvedAuthority,
                    rangeMode = rangeMode,
                    customStartOneBased = customStartOneBased,
                    customEndOneBased = customEndOneBased,
                    scanMode = scanMode,
                    voiceSourceScope = voiceSourceScope,
                    isCancelled = { cancelFlag.get() },
                    onResetCancelForAnalysis = { cancelFlag.set(false) }
                ) { progress ->
                    _scanProgress.value = progress
                    updateNotificationThrottled(legadoBook.name, progress)
                }
            } finally {
                endForegroundSession()
            }

            val wasStopped = cancelFlag.get()
            result.onSuccess { bookId ->
                _bookSelectedEvents.tryEmit(bookId)
                val msg = if (wasStopped) "已保留中断前识别出的角色并完成配音"
                else "《${legadoBook.name}》提取与配音完成"
                _toastEvents.tryEmit(msg)
                if (app.repository.hasInstalledLocalSmallModel()) {
                    _smallModelVerifyPromptEvents.tryEmit(SmallModelVerifyPrompt(bookId, legadoBook.name))
                }
            }.onFailure { err ->
                _toastEvents.tryEmit("阅读联动提取失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun startExportFromLegado(
        legadoBook: LegadoBookInfo,
        resolvedAuthority: String?,
        options: BookExportOptions
    ) {
        if (!tryAcquireTaskSlot()) return
        activeJob = taskScope.launch {
            val initProgress = ScanProgress("准备导出阅读资源", 0.02f, "正在连接阅读获取《${legadoBook.name}》...", canStopEarly = true)
            beginForegroundSession(legadoBook.name, initProgress)

            val cfgSnapshot = app.settingsStore.settings.value
            val legadoCfg = LegadoConfig(
                mode = cfgSnapshot.legadoMode,
                customPackage = cfgSnapshot.legadoCustomPackage,
                httpBaseUrl = cfgSnapshot.legadoHttpBaseUrl
            )
            val linkedBook = runCatching { app.database.bookDao().getByLegadoUrl(legadoBook.bookUrl) }.getOrNull()
            val (rolesForYaml, genericForYaml) = runCatching {
                app.repository.buildRolesForExport(
                    bookId = linkedBook?.id,
                    legadoBookUrl = legadoBook.bookUrl,
                    bookTitleHint = legadoBook.name
                )
            }.getOrDefault(emptyList<com.multitts.assigner.data.model.RoleItem>() to emptyList())

            val result = try {
                BookResourceExporter.exportFromLegado(
                    context = app,
                    legadoBook = legadoBook,
                    legadoConfig = legadoCfg,
                    resolvedAuthority = resolvedAuthority,
                    options = options,
                    stateMachineModelData = app.nerModelData,
                    roleRegistry = app.roleRegistry,
                    rolesForYaml = rolesForYaml,
                    genericRolesForYaml = genericForYaml,
                    proxySettings = app.proxySettingsStore.currentSettings(),
                    commonBigrams = app.commonBigrams,
                    learningEngine = app.correctionLearningEngine,
                    bookScriptStore = app.bookScriptStore,
                    customAdRules = app.adFilterRepository.currentCustomRules(),
                    adWhitelist = app.adFilterRepository.currentWhitelist(),
                    lastScannedIndex = linkedBook?.legadoLastChapterIndex ?: -1,
                    isCancelled = { cancelFlag.get() }
                ) { progress ->
                    _scanProgress.value = progress
                    updateNotificationThrottled(legadoBook.name, progress)
                }
            } finally {
                endForegroundSession()
            }

            result.onSuccess { exportRes ->
                runCatching {
                    app.repository.ensureLegadoBookProject(
                        legadoBook = legadoBook,
                        exportedChaptersCount = exportRes.exportedChapters
                    )
                }
                _exportReadyEvents.tryEmit(exportRes)
            }.onFailure { err ->
                _toastEvents.tryEmit("导出阅读资源失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun startExportFromLocalBook(
        bookId: Long,
        bookTitle: String,
        options: BookExportOptions
    ) {
        if (!tryAcquireTaskSlot()) return
        activeJob = taskScope.launch {
            val initProgress = ScanProgress("准备导出预标注资源", 0.02f, "正在读取《$bookTitle》...", canStopEarly = true)
            beginForegroundSession(bookTitle, initProgress)

            val bookEntity = runCatching { app.database.bookDao().getById(bookId) }.getOrNull()
            if (bookEntity == null) {
                endForegroundSession()
                _toastEvents.tryEmit("未找到指定书籍工程")
                return@launch
            }

            val cfgSnapshot = app.settingsStore.settings.value
            val legadoCfg = LegadoConfig(
                mode = cfgSnapshot.legadoMode,
                customPackage = cfgSnapshot.legadoCustomPackage,
                httpBaseUrl = cfgSnapshot.legadoHttpBaseUrl
            )
            val (rolesForYaml, genericForYaml) = runCatching {
                app.repository.buildRolesForExport(bookId = bookId)
            }.getOrDefault(emptyList<com.multitts.assigner.data.model.RoleItem>() to emptyList())

            val result = try {
                BookResourceExporter.exportFromLocalBook(
                    context = app,
                    book = bookEntity,
                    legadoConfig = legadoCfg,
                    options = options,
                    stateMachineModelData = app.nerModelData,
                    roleRegistry = app.roleRegistry,
                    rolesForYaml = rolesForYaml,
                    genericRolesForYaml = genericForYaml,
                    proxySettings = app.proxySettingsStore.currentSettings(),
                    commonBigrams = app.commonBigrams,
                    learningEngine = app.correctionLearningEngine,
                    bookScriptStore = app.bookScriptStore,
                    customAdRules = app.adFilterRepository.currentCustomRules(),
                    adWhitelist = app.adFilterRepository.currentWhitelist(),
                    isCancelled = { cancelFlag.get() }
                ) { progress ->
                    _scanProgress.value = progress
                    updateNotificationThrottled(bookTitle, progress)
                }
            } finally {
                endForegroundSession()
            }

            result.onSuccess { exportRes ->
                _exportReadyEvents.tryEmit(exportRes)
            }.onFailure { err ->
                _toastEvents.tryEmit("导出素材包失败：${err.message ?: "未知错误"}")
            }
        }
    }

    private fun tryAcquireTaskSlot(): Boolean {
        if (!isTaskRunning.compareAndSet(false, true)) {
            _scanMinimizedToBackground.value = false
            _toastEvents.tryEmit("已有后台扫描、预标注或复核任务运行中")
            return false
        }
        return true
    }

    private fun beginForegroundSession(bookTitle: String, initProgress: ScanProgress) {
        cancelFlag.set(false)
        _scanMinimizedToBackground.value = false
        lastNotificationUpdateMs = 0L
        lastNotificationStage = ""
        BookScanForegroundService.onStopRequested = { stopActiveTask() }
        _scanProgress.value = initProgress
        updateNotificationThrottled(bookTitle, initProgress, force = true)
    }

    private fun endForegroundSession() {
        BookScanForegroundService.onStopRequested = null
        BookScanForegroundService.stop(app)
        _scanProgress.value = null
        _scanMinimizedToBackground.value = false
        activeJob = null
        isTaskRunning.set(false)
    }

    private fun updateNotificationThrottled(
        bookTitle: String,
        progress: ScanProgress,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && progress.stage == lastNotificationStage && now - lastNotificationUpdateMs < 400L) {
            BookScanForegroundService.pulseWakeLock()
            return
        }
        lastNotificationUpdateMs = now
        lastNotificationStage = progress.stage
        BookScanForegroundService.startOrUpdate(
            context = app,
            progress = progress.copy(
                stage = if (bookTitle.isNotBlank()) "《$bookTitle》· ${progress.stage}" else progress.stage
            )
        )
    }
}
