package com.multitts.assigner.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.multitts.assigner.MultiTtsApp
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.EngineStateEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoBridgeState
import com.multitts.assigner.data.model.LegadoConnectionMode
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.engine.LlmRefiner
import com.multitts.assigner.proxy.bridge.BookScanForegroundService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as MultiTtsApp
    private val repo = app.repository
    val settingsStore = app.settingsStore

    val books: StateFlow<List<BookProjectEntity>> = repo.observeBooks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val voices: StateFlow<List<VoiceProfileEntity>> = repo.observeVoices()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val engines: StateFlow<List<EngineStateEntity>> = repo.observeEngines()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val onlineVoiceIds: StateFlow<Set<String>> = app.onlineEngineConfigStore.state
        .map { it.onlineVoiceIds }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val settings: StateFlow<AppSettings> = settingsStore.settings

    private val _selectedBookId = MutableStateFlow<Long?>(null)
    val selectedBookId: StateFlow<Long?> = _selectedBookId.asStateFlow()

    val currentBook: StateFlow<BookProjectEntity?> = _selectedBookId
        .flatMapLatest { id -> if (id == null) flowOf(null) else repo.observeBook(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val currentRoles: StateFlow<List<RoleItem>> = _selectedBookId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else repo.observeRoles(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _scanProgress = MutableStateFlow<ScanProgress?>(null)
    val scanProgress: StateFlow<ScanProgress?> = _scanProgress.asStateFlow()

    private val _scanMinimizedToBackground = MutableStateFlow(false)
    val scanMinimizedToBackground: StateFlow<Boolean> = _scanMinimizedToBackground.asStateFlow()

    private val cancelScanFlag = AtomicBoolean(false)

    private var lastNotificationUpdateMs = 0L
    private var lastNotificationStage = ""

    private val _llmProgress = MutableStateFlow<String?>(null)
    val llmProgress: StateFlow<String?> = _llmProgress.asStateFlow()

    private val _toastEvent = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvent = _toastEvent.asSharedFlow()

    private val _legadoState = MutableStateFlow(LegadoBridgeState())
    val legadoState: StateFlow<LegadoBridgeState> = _legadoState.asStateFlow()

    private val _isSyncingMultiTtsDir = MutableStateFlow(false)
    val isSyncingMultiTtsDir: StateFlow<Boolean> = _isSyncingMultiTtsDir.asStateFlow()

    private var lastLegadoAuthority: String? = null

    init {
        viewModelScope.launch {
            repo.ensureSeeded()
        }
    }

    fun selectBook(bookId: Long?) {
        _selectedBookId.value = bookId
    }

    fun stopBookScan() {
        cancelScanFlag.set(true)
        _toastEvent.tryEmit("正在停止扫描并保留已识别角色...")
    }

    fun minimizeScanToBackground() {
        _scanMinimizedToBackground.value = true
        val stage = _scanProgress.value?.stage.orEmpty()
        val msg = if (stage.contains("复核")) {
            "小模型复核已切入后台运行，可在通知栏查看进度"
        } else {
            "已切入后台低占用扫描，可在通知栏查看进度"
        }
        _toastEvent.tryEmit(msg)
    }

    fun restoreScanDialog() {
        _scanMinimizedToBackground.value = false
    }

    fun setScanThreadCount(count: Int) {
        val clamped = count.coerceIn(1, 4)
        settingsStore.update { it.copy(scanThreadCount = clamped) }
        _toastEvent.tryEmit("后台扫描线程数已设为 $clamped 线程")
    }

    private fun updateScanNotificationThrottled(
        bookTitle: String,
        progress: ScanProgress,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && progress.stage == lastNotificationStage && now - lastNotificationUpdateMs < 400L) {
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

    fun importBook(
        uri: Uri,
        existingBookId: Long? = null,
        scanMode: ScanMode = ScanMode.DIALOGUE_WINDOW,
        voiceSourceScope: VoiceSourceScope? = null,
        openAfter: Boolean = true
    ) {
        viewModelScope.launch {
            if (voiceSourceScope != null && voiceSourceScope != settings.value.defaultVoiceSourceScope) {
                settingsStore.update { it.copy(defaultVoiceSourceScope = voiceSourceScope) }
            }
            cancelScanFlag.set(false)
            _scanMinimizedToBackground.value = false
            lastNotificationUpdateMs = 0L
            lastNotificationStage = ""
            BookScanForegroundService.onStopRequested = { stopBookScan() }
            val initProgress = ScanProgress("准备中", 0.02f, "正在打开文件...")
            _scanProgress.value = initProgress
            val notifTitle = existingBookId?.let { id -> books.value.firstOrNull { it.id == id }?.title } ?: "本地小说"
            updateScanNotificationThrottled(notifTitle, initProgress, force = true)
            val result = try {
                repo.importAndAnalyzeBook(
                    uri = uri,
                    existingBookId = existingBookId,
                    scanMode = scanMode,
                    voiceSourceScope = voiceSourceScope,
                    isCancelled = { cancelScanFlag.get() }
                ) { progress ->
                    _scanProgress.value = progress
                    updateScanNotificationThrottled(notifTitle, progress)
                }
            } finally {
                BookScanForegroundService.onStopRequested = null
                BookScanForegroundService.stop(app)
                _scanProgress.value = null
                _scanMinimizedToBackground.value = false
            }
            val wasStopped = cancelScanFlag.get()
            result.onSuccess { bookId ->
                if (openAfter) {
                    _selectedBookId.value = bookId
                }
                val msg = when {
                    wasStopped -> "已保留中断前扫描出的角色并完成配音"
                    existingBookId != null -> "追更增量分析完成"
                    else -> "小说解析与自动配音完成"
                }
                _toastEvent.tryEmit(msg)
            }.onFailure { err ->
                _toastEvent.tryEmit("导入失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun deleteBook(bookId: Long) {
        viewModelScope.launch {
            if (_selectedBookId.value == bookId) _selectedBookId.value = null
            repo.deleteBook(bookId)
            _toastEvent.tryEmit("已删除书籍项目")
        }
    }

    fun reassignCurrentBook(voiceSourceScope: VoiceSourceScope? = null) {
        val bookId = _selectedBookId.value ?: return
        viewModelScope.launch {
            if (voiceSourceScope != null && voiceSourceScope != settings.value.defaultVoiceSourceScope) {
                settingsStore.update { it.copy(defaultVoiceSourceScope = voiceSourceScope) }
            }
            repo.reassignBook(bookId, voiceSourceScope)
            _toastEvent.tryEmit("已按最新策略顺延重分音色")
        }
    }

    fun updateVoiceSourceScope(scope: VoiceSourceScope, reassignActive: Boolean = false) {
        viewModelScope.launch {
            settingsStore.update { it.copy(defaultVoiceSourceScope = scope) }
            if (reassignActive) {
                val bookId = _selectedBookId.value
                if (bookId != null) {
                    repo.reassignBook(bookId, scope)
                    _toastEvent.tryEmit("已按「${scope.label}」重分当前书籍未锁定角色")
                    return@launch
                }
            }
            _toastEvent.tryEmit("默认配音音色来源已设为：${scope.label}")
        }
    }

    fun updateBookOptions(
        bookId: Long,
        title: String? = null,
        sortMetric: SortMetric? = null,
        minThreshold: Int? = null,
        exclusiveHeroes: Int? = null,
        includeGeneric: Boolean? = null
    ) {
        viewModelScope.launch {
            repo.updateBookConfig(
                bookId = bookId,
                title = title,
                sortMetric = sortMetric,
                minThreshold = minThreshold,
                exclusiveHeroes = exclusiveHeroes,
                includeGeneric = includeGeneric,
                autoReassign = (sortMetric != null || minThreshold != null || exclusiveHeroes != null)
            )
        }
    }

    fun updateRoleGenderAndAge(roleId: Long, gender: Gender, ageGroup: AgeGroup) {
        viewModelScope.launch {
            repo.updateRoleGenderAndAge(roleId, gender, ageGroup)
        }
    }

    fun updateRoleVoice(roleId: Long, voice: VoiceProfile) {
        viewModelScope.launch {
            repo.updateRoleVoice(roleId, voice, lock = true)
        }
    }

    fun toggleRoleLock(roleId: Long) {
        viewModelScope.launch {
            repo.toggleRoleLock(roleId)
        }
    }

    fun toggleRoleHidden(roleId: Long) {
        viewModelScope.launch {
            repo.toggleRoleHidden(roleId)
        }
    }

    fun mergeRoleInto(sourceRoleId: Long, targetRoleId: Long) {
        viewModelScope.launch {
            repo.mergeRoleInto(sourceRoleId, targetRoleId)
            _toastEvent.tryEmit("已合并角色别名正则")
        }
    }

    fun updateBookSourceUri(bookId: Long, uri: Uri) {
        viewModelScope.launch {
            repo.updateBookSourceUri(bookId, uri.toString())
            _toastEvent.tryEmit("已关联原书文件，小模型现在可直接回读对应章节")
        }
    }

    fun runSmallModelVerifyForCurrentBook(
        options: com.multitts.assigner.engine.SmallModelVerifyOptions = com.multitts.assigner.engine.SmallModelVerifyOptions()
    ) {
        val bookId = _selectedBookId.value ?: return
        if (_scanProgress.value != null) {
            _scanMinimizedToBackground.value = false
            _toastEvent.tryEmit("已有后台扫描或复核任务运行中")
            return
        }
        viewModelScope.launch {
            cancelScanFlag.set(false)
            _scanMinimizedToBackground.value = false
            lastNotificationUpdateMs = 0L
            lastNotificationStage = ""
            BookScanForegroundService.onStopRequested = { stopBookScan() }

            val notifTitle = books.value.firstOrNull { it.id == bookId }?.title ?: "当前书籍"
            val initProgress = ScanProgress("小模型章节复核", 0.02f, "正在准备端侧小模型与原文章节...", canStopEarly = true)
            _scanProgress.value = initProgress
            updateScanNotificationThrottled(notifTitle, initProgress, force = true)

            val res = try {
                repo.verifyBookRolesWithSmallModel(
                    bookId = bookId,
                    options = options,
                    autoModeOnlyIfModelReady = false,
                    isCancelled = { cancelScanFlag.get() }
                ) { p ->
                    _scanProgress.value = p
                    updateScanNotificationThrottled(notifTitle, p)
                }
            } finally {
                BookScanForegroundService.onStopRequested = null
                BookScanForegroundService.stop(app)
                _scanProgress.value = null
                _scanMinimizedToBackground.value = false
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
                _toastEvent.tryEmit(msg)
            }.onFailure { err ->
                _toastEvent.tryEmit("章节复核失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun runLlmRefineForCurrentBook() {
        val bookId = _selectedBookId.value ?: return
        viewModelScope.launch {
            _llmProgress.value = "正在请求 AI 精修..."
            val res = repo.refineBookWithLlm(bookId) { msg ->
                _llmProgress.value = msg
            }
            _llmProgress.value = null
            res.onSuccess { count ->
                _toastEvent.tryEmit("AI 精修完成并已重新分配 $count 个角色")
            }.onFailure { err ->
                _toastEvent.tryEmit("AI 精修失败：${err.message ?: "请检查网络或配置"}")
            }
        }
    }

    fun testLlmConnection() {
        viewModelScope.launch {
            _llmProgress.value = "正在测试 API 连通性..."
            val res = LlmRefiner.testConnection(settingsStore.currentLlmConfig())
            _llmProgress.value = null
            res.onSuccess { msg ->
                _toastEvent.tryEmit(msg)
            }.onFailure { err ->
                _toastEvent.tryEmit("连通测试失败：${err.message ?: "请检查 URL 或 Key"}")
            }
        }
    }

    fun prepareExportZipBytes(bookId: Long, onReady: (suggestedName: String, bytes: ByteArray) -> Unit) {
        viewModelScope.launch {
            runCatching { repo.buildBookZipBytes(bookId) }
                .onSuccess { (name, bytes) -> onReady(name, bytes) }
                .onFailure { _toastEvent.tryEmit("导出准备失败：${it.message}") }
        }
    }

    fun prepareShareZipFile(bookId: Long, onReady: (File) -> Unit) {
        viewModelScope.launch {
            runCatching { repo.writeBookZipToCacheForShare(bookId) }
                .onSuccess { file -> onReady(file) }
                .onFailure { _toastEvent.tryEmit("分享准备失败：${it.message}") }
        }
    }

    fun setVoicePinned(voiceId: String, pinned: Boolean) {
        viewModelScope.launch { repo.setVoicePinned(voiceId, pinned) }
    }

    fun setVoiceBlacklisted(voiceId: String, blacklisted: Boolean) {
        viewModelScope.launch { repo.setVoiceBlacklisted(voiceId, blacklisted) }
    }

    fun setVoiceNarratorExcluded(voiceId: String, excluded: Boolean) {
        viewModelScope.launch { repo.setVoiceNarratorExcluded(voiceId, excluded) }
    }

    fun setEngineEnabled(engineCode: String, enabled: Boolean) {
        viewModelScope.launch { repo.setEngineEnabled(engineCode, enabled) }
    }

    fun savePoolOrder(orderedVoiceIds: List<String>) {
        viewModelScope.launch { repo.savePoolOrder(orderedVoiceIds) }
    }

    fun moveVoiceToRank(
        poolVoices: List<VoiceProfileEntity>,
        voiceId: String,
        targetRankOneBased: Int
    ) {
        viewModelScope.launch {
            repo.moveVoiceToRank(poolVoices, voiceId, targetRankOneBased)
            _toastEvent.tryEmit("已调整至该池第 $targetRankOneBased 名")
        }
    }

    fun resetPoolOrder(poolName: String) {
        viewModelScope.launch {
            repo.resetPoolOrder(poolName)
            _toastEvent.tryEmit("已恢复默认拟人度排序")
        }
    }

    fun moveVoiceToTier(poolName: String, voiceId: String, targetTier: VoiceTier) {
        viewModelScope.launch {
            val wasPendingReview = voices.value.firstOrNull { it.id == voiceId }?.isPendingReview == true
            val newRank = repo.moveVoiceToTier(poolName, voiceId, targetTier)
            if (newRank > 0) {
                if (wasPendingReview) {
                    _toastEvent.tryEmit("已评为 ${targetTier.badge} 级并移入声音池")
                } else {
                    _toastEvent.tryEmit("已调整为 ${targetTier.badge} 级")
                }
            } else {
                _toastEvent.tryEmit("当前音色已被禁用或拉黑，暂不参与池内分级")
            }
        }
    }

    fun updateRecycleSettings(enabled: Boolean, safeGapChars: Int, reassignCurrent: Boolean) {
        viewModelScope.launch {
            settingsStore.update {
                it.copy(
                    enableIntervalRecycle = enabled,
                    recycleSafeGapChars = safeGapChars
                )
            }
            val activeBookId = _selectedBookId.value
            if (reassignCurrent && activeBookId != null) {
                repo.reassignBook(activeBookId)
                val msg = if (enabled) {
                    "已按 ${safeGapChars.coerceIn(10_000, 500_000) / 10_000}万字 安全间隔重分音色"
                } else {
                    "已关闭区间回收并重分未锁定角色"
                }
                _toastEvent.tryEmit(msg)
            }
        }
    }

    fun importVoicePack(uri: Uri) {
        viewModelScope.launch {
            val res = repo.importVoicePack(uri)
            res.onSuccess { count ->
                _toastEvent.tryEmit("成功提取并合并 $count 个发音人配置（新增音色已放入 NEW 栏）")
            }.onFailure { err ->
                _toastEvent.tryEmit("语音包导入失败：${err.message ?: "格式不支持"}")
            }
        }
    }

    fun linkAndSyncMultiTtsDirectory(treeUri: Uri) {
        syncMultiTtsDirectory(treeUri, silentOnNoChange = false)
    }

    fun refreshLinkedMultiTtsDirectory() {
        val uriStr = settingsStore.settings.value.multiTtsDirUri
        if (uriStr.isBlank()) {
            _toastEvent.tryEmit("请先点击「链接目录」选择 MultiTTS 语音文件夹")
            return
        }
        syncMultiTtsDirectory(Uri.parse(uriStr), silentOnNoChange = false)
    }

    private fun syncMultiTtsDirectory(treeUri: Uri, silentOnNoChange: Boolean) {
        if (_isSyncingMultiTtsDir.value) return
        viewModelScope.launch {
            _isSyncingMultiTtsDir.value = true
            val res = repo.syncMultiTtsDirectory(treeUri)
            _isSyncingMultiTtsDir.value = false
            res.onSuccess { summary ->
                val parts = buildList {
                    add("已同步「${summary.dirName}」共 ${summary.totalVoices} 个音色")
                    if (summary.newCount > 0) add("新增 ${summary.newCount} 个进 NEW 栏")
                    if (summary.removedCount > 0) add("清理已删 ${summary.removedCount} 个")
                }
                if (!silentOnNoChange || summary.newCount > 0 || summary.removedCount > 0) {
                    _toastEvent.tryEmit(parts.joinToString("，"))
                }
            }.onFailure { err ->
                if (!silentOnNoChange) {
                    _toastEvent.tryEmit("同步 MultiTTS 目录失败：${err.message ?: "请重新授权目录"}")
                }
            }
        }
    }

    fun approveNewVoice(voiceId: String, displayName: String) {
        viewModelScope.launch {
            repo.approveNewVoice(voiceId)
            _toastEvent.tryEmit("已留下「$displayName」，可参与自动配音")
        }
    }

    fun approveAllNewVoices() {
        viewModelScope.launch {
            repo.approveAllNewVoices()
            _toastEvent.tryEmit("已全部留下 NEW 栏音色")
        }
    }

    fun updateVoiceGrouping(
        voiceId: String,
        displayName: String,
        pool: VoicePool,
        gender: Gender,
        isNarrator: Boolean
    ) {
        viewModelScope.launch {
            repo.updateVoiceGrouping(voiceId, pool, gender, isNarrator)
            _toastEvent.tryEmit("已将「$displayName」移至 ${pool.label}（刷新目录时保持此分组）")
        }
    }

    fun updateVoiceAudioParams(
        voiceId: String,
        speed: Float,
        pitch: Float,
        volume: Float
    ) {
        viewModelScope.launch {
            repo.updateVoiceAudioParams(voiceId, speed, pitch, volume)
            (getApplication<Application>() as? MultiTtsApp)?.chapterAudioPreloader?.invalidateCache()
        }
    }

    fun resetAllVoiceAudioParams() {
        viewModelScope.launch {
            repo.resetAllVoiceAudioParams()
            (getApplication<Application>() as? MultiTtsApp)?.chapterAudioPreloader?.invalidateCache()
            _toastEvent.tryEmit("已重置全部音色的独立语速/音调/音量")
        }
    }

    private val _shizukuStatus = MutableStateFlow<com.multitts.assigner.engine.ShizukuMultiTtsBridge.ShizukuStatus?>(null)
    val shizukuStatus: StateFlow<com.multitts.assigner.engine.ShizukuMultiTtsBridge.ShizukuStatus?> = _shizukuStatus.asStateFlow()

    fun refreshShizukuStatus() {
        com.multitts.assigner.engine.ShizukuMultiTtsBridge.registerCallbacks(
            onBinderChanged = {
                viewModelScope.launch {
                    _shizukuStatus.value = com.multitts.assigner.engine.ShizukuMultiTtsBridge.inspectStatus(getApplication())
                }
            },
            onPermissionResult = { granted ->
                viewModelScope.launch {
                    _shizukuStatus.value = com.multitts.assigner.engine.ShizukuMultiTtsBridge.inspectStatus(getApplication())
                    if (granted) {
                        _toastEvent.tryEmit("Shizuku 授权成功，正在镜像同步 MultiTTS 音色...")
                        val res = com.multitts.assigner.engine.ShizukuMultiTtsBridge.readMultiTtsVoices(getApplication())
                        if (res.success && res.voices.isNotEmpty()) {
                            val (synced, removed) = repo.syncShizukuVoicesMirror(res)
                            getApplication<MultiTtsApp>().downstreamClient.clearCachedVoiceCatalog()
                            val removedSuffix = if (removed > 0) "，清理 $removed 个已删音色" else ""
                            _toastEvent.tryEmit("已镜像同步 $synced 个 MultiTTS 音色$removedSuffix")
                        } else {
                            _toastEvent.tryEmit(res.message)
                        }
                    } else {
                        _toastEvent.tryEmit("Shizuku 授权未通过")
                    }
                }
            }
        )
        viewModelScope.launch {
            _shizukuStatus.value = com.multitts.assigner.engine.ShizukuMultiTtsBridge.inspectStatus(getApplication())
        }
    }

    fun requestShizukuPermission() {
        refreshShizukuStatus()
        viewModelScope.launch {
            val (_, msg) = com.multitts.assigner.engine.ShizukuMultiTtsBridge.requestPermissionOrOpenManager(getApplication())
            _toastEvent.tryEmit(msg)
            _shizukuStatus.value = com.multitts.assigner.engine.ShizukuMultiTtsBridge.inspectStatus(getApplication())
        }
    }

    fun syncVoicesFromShizuku() {
        refreshShizukuStatus()
        viewModelScope.launch {
            val status = com.multitts.assigner.engine.ShizukuMultiTtsBridge.inspectStatus(getApplication())
            _shizukuStatus.value = status
            if (!status.canDirectRead) {
                val (_, msg) = com.multitts.assigner.engine.ShizukuMultiTtsBridge.requestPermissionOrOpenManager(getApplication())
                _toastEvent.tryEmit(msg)
                return@launch
            }
            val res = com.multitts.assigner.engine.ShizukuMultiTtsBridge.readMultiTtsVoices(getApplication())
            _shizukuStatus.value = com.multitts.assigner.engine.ShizukuMultiTtsBridge.inspectStatus(getApplication())
            if (res.success && res.voices.isNotEmpty()) {
                val (synced, removed) = repo.syncShizukuVoicesMirror(res)
                getApplication<MultiTtsApp>().downstreamClient.clearCachedVoiceCatalog()
                val removedSuffix = if (removed > 0) "，清理 $removed 个已删音色" else ""
                _toastEvent.tryEmit("已镜像同步 $synced 个 MultiTTS 音色$removedSuffix")
            } else {
                _toastEvent.tryEmit(res.message)
            }
        }
    }

    fun syncAudioParamsToMultiTts(
        globalSpeed: Float,
        globalPitch: Float,
        globalVolume: Float
    ) {
        viewModelScope.launch {
            val voices = voices.value.map { it.toProfile() }
            val yaml = com.multitts.assigner.engine.ShizukuMultiTtsBridge.buildAudioParamsYaml(
                voices = voices,
                globalSpeed = globalSpeed,
                globalPitch = globalPitch,
                globalVolume = globalVolume
            )
            val (_, msg) = com.multitts.assigner.engine.ShizukuMultiTtsBridge.syncAudioParamsToMultiTtsDir(
                getApplication(),
                yaml
            )
            _toastEvent.tryEmit(msg)
        }
    }

    fun deleteVoice(voiceId: String, alsoDeleteSourceFile: Boolean) {
        viewModelScope.launch {
            val res = repo.deleteVoice(voiceId, alsoDeleteSourceFile)
            res.onSuccess { msg ->
                _toastEvent.tryEmit(msg)
            }.onFailure { err ->
                _toastEvent.tryEmit("删除音色失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun excludeAndDeleteVoiceFromMultiTts(voiceId: String) {
        deleteVoice(voiceId = voiceId, alsoDeleteSourceFile = true)
    }

    fun deleteCustomVoicePack(engineCode: String, engineName: String) {
        viewModelScope.launch {
            val deleted = repo.deleteCustomVoicePack(engineCode)
            _toastEvent.tryEmit("已移除「$engineName」导入的 $deleted 个发音人")
        }
    }

    fun clearAllVoices() {
        viewModelScope.launch {
            val count = repo.clearAllVoicesAndEngines()
            _toastEvent.tryEmit("已清空全部已导入声音（共移除 $count 个音色，书库工程已保留）")
        }
    }

    fun refreshLegadoBookshelf() {
        viewModelScope.launch {
            _legadoState.value = _legadoState.value.copy(isLoading = true, errorMessage = null)
            val res = repo.fetchLegadoBookshelf()
            res.onSuccess { resp ->
                lastLegadoAuthority = resp.resolvedAuthority
                _legadoState.value = LegadoBridgeState(
                    isLoading = false,
                    connectedLabel = resp.channelLabel,
                    errorMessage = null,
                    books = resp.books
                )
            }.onFailure { err ->
                _legadoState.value = _legadoState.value.copy(
                    isLoading = false,
                    connectedLabel = null,
                    errorMessage = err.message ?: "连接阅读失败"
                )
            }
        }
    }

    fun updateLegadoConnection(
        mode: LegadoConnectionMode,
        customPackage: String,
        httpBaseUrl: String
    ) {
        settingsStore.update {
            it.copy(
                legadoMode = mode,
                legadoCustomPackage = customPackage,
                legadoHttpBaseUrl = httpBaseUrl
            )
        }
        refreshLegadoBookshelf()
    }

    fun importFromLegado(
        legadoBook: LegadoBookInfo,
        rangeMode: LegadoRangeMode,
        customStartOneBased: Int,
        customEndOneBased: Int,
        scanMode: ScanMode,
        voiceSourceScope: VoiceSourceScope? = null
    ) {
        viewModelScope.launch {
            if (voiceSourceScope != null && voiceSourceScope != settings.value.defaultVoiceSourceScope) {
                settingsStore.update { it.copy(defaultVoiceSourceScope = voiceSourceScope) }
            }
            cancelScanFlag.set(false)
            _scanMinimizedToBackground.value = false
            lastNotificationUpdateMs = 0L
            lastNotificationStage = ""
            BookScanForegroundService.onStopRequested = { stopBookScan() }
            val initProgress = ScanProgress("准备联动阅读", 0.02f, "正在连接阅读书架...")
            _scanProgress.value = initProgress
            updateScanNotificationThrottled(legadoBook.name, initProgress, force = true)
            val result = try {
                repo.importAndAnalyzeLegadoBook(
                    legadoBook = legadoBook,
                    resolvedAuthority = lastLegadoAuthority,
                    rangeMode = rangeMode,
                    customStartOneBased = customStartOneBased,
                    customEndOneBased = customEndOneBased,
                    scanMode = scanMode,
                    voiceSourceScope = voiceSourceScope,
                    isCancelled = { cancelScanFlag.get() },
                    onResetCancelForAnalysis = { cancelScanFlag.set(false) }
                ) { progress ->
                    _scanProgress.value = progress
                    updateScanNotificationThrottled(legadoBook.name, progress)
                }
            } finally {
                BookScanForegroundService.onStopRequested = null
                BookScanForegroundService.stop(app)
                _scanProgress.value = null
                _scanMinimizedToBackground.value = false
            }
            val wasStopped = cancelScanFlag.get()
            result.onSuccess { bookId ->
                _selectedBookId.value = bookId
                val msg = if (wasStopped) "已保留中断前识别出的角色并完成配音"
                else "《${legadoBook.name}》提取与配音完成"
                _toastEvent.tryEmit(msg)
            }.onFailure { err ->
                _toastEvent.tryEmit("阅读联动提取失败：${err.message ?: "未知错误"}")
            }
        }
    }
}
