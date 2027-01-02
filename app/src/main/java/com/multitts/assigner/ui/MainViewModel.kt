package com.multitts.assigner.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.multitts.assigner.MultiTtsApp
import com.multitts.assigner.data.backup.AppBackupManager
import com.multitts.assigner.data.backup.BackupImportSummary
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.EngineStateEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.BookshelfLayoutMode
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
import com.multitts.assigner.data.model.VoicePoolCustomConfig
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.data.repo.BookSourceUnavailableException
import com.multitts.assigner.data.repo.ManualRoleDraft
import com.multitts.assigner.data.repo.ScriptMissingRole
import com.multitts.assigner.engine.BookExportOptions
import com.multitts.assigner.engine.BookExportResult
import com.multitts.assigner.engine.ChapterOccurrenceDetail
import com.multitts.assigner.engine.LlmRefiner
import com.multitts.assigner.engine.LocatedChapter
import com.multitts.assigner.engine.RoleChapterHit
import com.multitts.assigner.engine.ScriptPreannotateOptions
import com.multitts.assigner.proxy.attribution.BookScriptStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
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

    private val taskCoordinator = app.backgroundTaskCoordinator

    val scanProgress: StateFlow<ScanProgress?> = taskCoordinator.scanProgress

    val scanMinimizedToBackground: StateFlow<Boolean> = taskCoordinator.scanMinimizedToBackground

    private val _llmProgress = MutableStateFlow<String?>(null)
    val llmProgress: StateFlow<String?> = _llmProgress.asStateFlow()

    private val _toastEvent = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvent = _toastEvent.asSharedFlow()

    private val _legadoState = MutableStateFlow(LegadoBridgeState())
    val legadoState: StateFlow<LegadoBridgeState> = _legadoState.asStateFlow()

    private val _isSyncingMultiTtsDir = MutableStateFlow(false)
    val isSyncingMultiTtsDir: StateFlow<Boolean> = _isSyncingMultiTtsDir.asStateFlow()

    data class RoleChapterListState(
        val bookId: Long,
        val roleId: Long,
        val roleName: String,
        val aliases: List<String> = emptyList(),
        val isLegadoBook: Boolean = false,
        val isLoading: Boolean = false,
        val isScanning: Boolean = false,
        val scannedChapters: Int = 0,
        val totalChapters: Int = 0,
        val statusHint: String = "",
        val isIncompleteCache: Boolean = false,
        val hits: List<RoleChapterHit> = emptyList(),
        val errorMessage: String? = null,
        val isSourceUnavailable: Boolean = false,
        val activeChapterIndex: Int? = null,
        val activeChapterLoading: Boolean = false,
        val activeChapterDetail: ChapterOccurrenceDetail? = null,
        val activeChapterError: String? = null
    )

    private val _roleChapterList = MutableStateFlow<RoleChapterListState?>(null)
    val roleChapterList: StateFlow<RoleChapterListState?> = _roleChapterList.asStateFlow()

    private var roleChapterScanJob: Job? = null
    private var roleChapterScanStopFlag = AtomicBoolean(false)
    private var activeChapterDetailJob: Job? = null

    private val _unreadableLocalBookIds = MutableStateFlow<Set<Long>>(emptySet())
    val unreadableLocalBookIds: StateFlow<Set<Long>> = _unreadableLocalBookIds.asStateFlow()

    private val _backupImportSummary = MutableStateFlow<BackupImportSummary?>(null)
    val backupImportSummary: StateFlow<BackupImportSummary?> = _backupImportSummary.asStateFlow()

    private val _currentBookScriptStats = MutableStateFlow<BookScriptStats?>(null)
    val currentBookScriptStats: StateFlow<BookScriptStats?> = _currentBookScriptStats.asStateFlow()

    data class ScriptMissingRolesPrompt(
        val bookId: Long,
        val bookTitle: String,
        val missingRoles: List<ScriptMissingRole>
    )

    private val _scriptMissingRolesPrompt = MutableStateFlow<ScriptMissingRolesPrompt?>(null)
    val scriptMissingRolesPrompt: StateFlow<ScriptMissingRolesPrompt?> = _scriptMissingRolesPrompt.asStateFlow()

    private val _completedBookExport = MutableStateFlow<BookExportResult?>(null)
    val completedBookExport: StateFlow<BookExportResult?> = _completedBookExport.asStateFlow()

    private val _pendingSmallModelVerifyPrompt =
        MutableStateFlow<com.multitts.assigner.proxy.bridge.BackgroundTaskCoordinator.SmallModelVerifyPrompt?>(null)
    val pendingSmallModelVerifyPrompt: StateFlow<com.multitts.assigner.proxy.bridge.BackgroundTaskCoordinator.SmallModelVerifyPrompt?> =
        _pendingSmallModelVerifyPrompt.asStateFlow()

    private var lastLegadoAuthority: String? = null

    init {
        viewModelScope.launch {
            repo.ensureSeeded()
        }
        viewModelScope.launch {
            books.collect { list ->
                refreshUnreadableLocalBooks(list)
            }
        }
        viewModelScope.launch {
            currentBook.collect { book ->
                refreshCurrentBookScriptStats(book?.title)
            }
        }
        viewModelScope.launch {
            taskCoordinator.toastEvents.collect { msg ->
                _toastEvent.tryEmit(msg)
            }
        }
        viewModelScope.launch {
            taskCoordinator.bookSelectedEvents.collect { bookId ->
                _selectedBookId.value = bookId
            }
        }
        viewModelScope.launch {
            taskCoordinator.scriptStatsRefreshEvents.collect { title ->
                refreshCurrentBookScriptStats(title)
            }
        }
        viewModelScope.launch {
            taskCoordinator.exportReadyEvents.collect { result ->
                _completedBookExport.value = result
            }
        }
        viewModelScope.launch {
            taskCoordinator.smallModelVerifyPromptEvents.collect { prompt ->
                _pendingSmallModelVerifyPrompt.value = prompt
            }
        }
    }

    fun dismissSmallModelVerifyPrompt() {
        _pendingSmallModelVerifyPrompt.value = null
    }

    fun confirmSmallModelVerifyPrompt() {
        val prompt = _pendingSmallModelVerifyPrompt.value ?: return
        _pendingSmallModelVerifyPrompt.value = null
        taskCoordinator.startSmallModelVerify(
            bookId = prompt.bookId,
            bookTitle = prompt.bookTitle,
            options = com.multitts.assigner.engine.SmallModelVerifyOptions()
        )
    }

    fun setBookshelfLayoutMode(mode: BookshelfLayoutMode) {
        settingsStore.update { it.copy(bookshelfLayoutMode = mode) }
    }

    fun toggleBookshelfLayoutMode() {
        settingsStore.update { cur ->
            val next = if (cur.bookshelfLayoutMode == BookshelfLayoutMode.GRID) {
                BookshelfLayoutMode.LIST
            } else {
                BookshelfLayoutMode.GRID
            }
            cur.copy(bookshelfLayoutMode = next)
        }
    }

    fun setBooksSubTab(tab: Int) {
        settingsStore.update { it.copy(lastBooksSubTab = tab.coerceIn(0, 1)) }
    }

    fun updateBookMetadata(bookId: Long, title: String, author: String) {
        viewModelScope.launch {
            repo.updateBookMetadata(bookId, title, author)
            _toastEvent.tryEmit("书籍详情已更新")
        }
    }

    fun updateBookCoverFromUri(bookId: Long, imageUri: Uri) {
        viewModelScope.launch {
            repo.updateBookCustomCover(bookId, imageUri)
                .onSuccess { _toastEvent.tryEmit("书籍封面已更新") }
                .onFailure { err -> _toastEvent.tryEmit(err.message ?: "更新封面失败") }
        }
    }

    fun clearBookCustomCover(bookId: Long) {
        viewModelScope.launch {
            repo.clearBookCustomCover(bookId)
            _toastEvent.tryEmit("已恢复默认封面")
        }
    }

    fun dismissCompletedBookExport() {
        _completedBookExport.value = null
    }

    fun dismissMissingScriptRolesPrompt() {
        _scriptMissingRolesPrompt.value = null
    }

    fun dismissBackupImportSummary() {
        _backupImportSummary.value = null
    }

    private fun refreshUnreadableLocalBooks(bookList: List<BookProjectEntity>) {
        viewModelScope.launch(Dispatchers.IO) {
            val bad = bookList
                .filter { !repo.isLocalBookSourceReadable(it) }
                .mapTo(HashSet()) { it.id }
            _unreadableLocalBookIds.value = bad
        }
    }

    fun prepareBackupJson(onReady: (suggestedName: String, jsonContent: String) -> Unit) {
        viewModelScope.launch {
            runCatching {
                AppBackupManager.exportBackupJson(
                    db = app.database,
                    onlineStore = app.onlineEngineConfigStore,
                    proxySettingsStore = app.proxySettingsStore,
                    adFilterRepository = app.adFilterRepository,
                    settingsStore = app.settingsStore,
                    soundAndRuleRepository = app.soundAndRuleRepository
                )
            }.onSuccess { rawJson ->
                onReady(AppBackupManager.suggestedFileName(), rawJson)
            }.onFailure { err ->
                _toastEvent.tryEmit("导出备份失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun importBackupFromUri(uri: Uri) {
        viewModelScope.launch {
            val rawRes = runCatching {
                withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { stream ->
                        stream.readBytes().toString(StandardCharsets.UTF_8)
                    } ?: throw IllegalStateException("无法读取备份文件")
                }
            }
            if (rawRes.isFailure) {
                _toastEvent.tryEmit("读取备份失败：${rawRes.exceptionOrNull()?.message ?: "未知错误"}")
                return@launch
            }
            val rawJson = rawRes.getOrThrow()
            val importRes = runCatching {
                AppBackupManager.importBackupJson(
                    db = app.database,
                    repository = repo,
                    onlineStore = app.onlineEngineConfigStore,
                    proxySettingsStore = app.proxySettingsStore,
                    rawJson = rawJson,
                    adFilterRepository = app.adFilterRepository,
                    settingsStore = app.settingsStore,
                    soundAndRuleRepository = app.soundAndRuleRepository
                )
            }
            importRes.onSuccess { summary ->
                val curProxy = app.proxySettingsStore.currentSettings()
                app.modelLifecycleManager.updateLocalLlmTimeouts(
                    realtimeTimeoutMs = curProxy.localLlmTimeoutMs,
                    offlineTimeoutMs = curProxy.localLlmOfflineTimeoutMs
                )
                app.correctionLearningEngine.reloadFromDb()
                app.proxyBridgeSync.syncAllBooksToRegistry()
                app.chapterAudioPreloader.invalidateCache()
                refreshUnreadableLocalBooks(books.value)
                _backupImportSummary.value = summary
            }.onFailure { err ->
                _toastEvent.tryEmit("导入备份失败：${err.message ?: "JSON 格式无效"}")
            }
        }
    }

    fun reconcileMultiTtsVoices() {
        viewModelScope.launch {
            runCatching { repo.reconcileVoicesWithMultiTts() }
        }
    }

    fun deleteMissingMultiTtsVoices() {
        viewModelScope.launch {
            val deleted = repo.deleteMissingMultiTtsVoices()
            if (deleted > 0) {
                _toastEvent.tryEmit("已删除 $deleted 个未导入 MultiTTS 的声音")
            } else {
                _toastEvent.tryEmit("当前没有带 [未导入Multitts] 标记的声音")
            }
        }
    }

    fun openRoleChapterOccurrences(bookId: Long, role: RoleItem, fetchMissingFromLegado: Boolean = true) {
        roleChapterScanStopFlag.set(true)
        roleChapterScanJob?.cancel()
        activeChapterDetailJob?.cancel()

        val stopFlag = AtomicBoolean(false)
        roleChapterScanStopFlag = stopFlag
        val isLegado = books.value.firstOrNull { it.id == bookId }?.legadoBookUrl?.isNotBlank() == true

        _roleChapterList.value = RoleChapterListState(
            bookId = bookId,
            roleId = role.id,
            roleName = role.name,
            aliases = role.aliases,
            isLegadoBook = isLegado,
            isLoading = true,
            isScanning = true,
            statusHint = "正在检索全文出场章节..."
        )

        roleChapterScanJob = viewModelScope.launch {
            val res = repo.scanRoleAllChapterHits(
                bookId = bookId,
                roleName = role.name,
                aliases = role.aliases,
                fetchMissingFromLegado = fetchMissingFromLegado,
                isCancelled = { stopFlag.get() },
                onUpdate = { update ->
                    val cur = _roleChapterList.value
                    if (cur != null && cur.bookId == bookId && cur.roleName == role.name) {
                        _roleChapterList.value = cur.copy(
                            isLoading = false,
                            isScanning = update.isScanning,
                            scannedChapters = update.scannedChapters,
                            totalChapters = update.totalChapters,
                            statusHint = update.statusHint,
                            isIncompleteCache = update.isIncompleteCache,
                            hits = update.hits,
                            errorMessage = null,
                            isSourceUnavailable = false
                        )
                    }
                }
            )
            res.onFailure { err ->
                val cur = _roleChapterList.value
                if (cur != null && cur.bookId == bookId && cur.roleName == role.name) {
                    _roleChapterList.value = cur.copy(
                        isLoading = false,
                        isScanning = false,
                        errorMessage = err.message ?: "检索原文章节失败",
                        isSourceUnavailable = err is BookSourceUnavailableException
                    )
                }
            }
        }
    }

    fun stopRoleChapterScan() {
        roleChapterScanStopFlag.set(true)
    }

    fun resumeRoleChapterScan() {
        val cur = _roleChapterList.value ?: return
        val matchedRole = currentRoles.value.firstOrNull { it.id == cur.roleId || it.name == cur.roleName }
            ?: RoleItem(id = cur.roleId, bookId = cur.bookId, name = cur.roleName, aliases = cur.aliases)
        openRoleChapterOccurrences(cur.bookId, matchedRole, fetchMissingFromLegado = true)
    }

    fun openSingleChapterDetail(hit: RoleChapterHit) {
        val cur = _roleChapterList.value ?: return
        activeChapterDetailJob?.cancel()
        _roleChapterList.value = cur.copy(
            activeChapterIndex = hit.chapterIndex,
            activeChapterLoading = true,
            activeChapterDetail = null,
            activeChapterError = null
        )
        activeChapterDetailJob = viewModelScope.launch {
            val res = repo.loadRoleSingleChapterOccurrences(
                bookId = cur.bookId,
                chapterIndex = hit.chapterIndex,
                chapterNumber = hit.chapterNumber,
                chapterTitle = hit.chapterTitle,
                roleName = cur.roleName,
                aliases = cur.aliases
            )
            val latest = _roleChapterList.value
            if (latest == null || latest.activeChapterIndex != hit.chapterIndex) return@launch
            res.onSuccess { detail ->
                _roleChapterList.value = latest.copy(
                    activeChapterLoading = false,
                    activeChapterDetail = detail,
                    activeChapterError = null
                )
            }.onFailure { err ->
                _roleChapterList.value = latest.copy(
                    activeChapterLoading = false,
                    activeChapterError = err.message ?: "加载单章正文失败"
                )
            }
        }
    }

    fun dismissSingleChapterDetail() {
        activeChapterDetailJob?.cancel()
        val cur = _roleChapterList.value ?: return
        _roleChapterList.value = cur.copy(
            activeChapterIndex = null,
            activeChapterLoading = false,
            activeChapterDetail = null,
            activeChapterError = null
        )
    }

    fun dismissRoleChapterOccurrences() {
        roleChapterScanStopFlag.set(true)
        activeChapterDetailJob?.cancel()
        _roleChapterList.value = null
    }

    fun refreshCurrentBookScriptStats(bookTitle: String? = currentBook.value?.title) {
        val title = bookTitle?.trim()
        if (title.isNullOrEmpty()) {
            _currentBookScriptStats.value = null
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val resolved = app.proxyBridgeSync.resolveBookGroup(title).ifBlank { title }
            _currentBookScriptStats.value = app.bookScriptStore.getStats(resolved)
        }
    }

    fun startBookScriptPreannotate(bookId: Long, options: ScriptPreannotateOptions) {
        val targetBook = books.value.firstOrNull { it.id == bookId } ?: currentBook.value
        val bookTitle = targetBook?.title ?: "当前书籍"
        taskCoordinator.startBookScriptPreannotate(
            bookId = bookId,
            bookTitle = bookTitle,
            options = options
        )
    }

    fun prepareBookScriptExportJson(
        bookId: Long,
        useGzip: Boolean = false,
        onReady: (suggestedName: String, bytes: ByteArray, mimeType: String) -> Unit
    ) {
        viewModelScope.launch {
            val targetBook = books.value.firstOrNull { it.id == bookId } ?: currentBook.value
            val title = targetBook?.title
            if (title.isNullOrBlank()) {
                _toastEvent.tryEmit("请先打开要导出的书籍")
                return@launch
            }
            val payload = withContext(Dispatchers.IO) {
                val resolved = app.proxyBridgeSync.resolveBookGroup(title).ifBlank { title }
                if (useGzip) {
                    app.bookScriptStore.exportV2GzipBytes(resolved, preferFingerprintOnly = false)
                } else {
                    app.bookScriptStore.exportV2Json(resolved, preferFingerprintOnly = false)
                        ?.toByteArray(StandardCharsets.UTF_8)
                }
            }
            if (payload == null || payload.isEmpty()) {
                _toastEvent.tryEmit("该书尚无已标注剧本条目")
                return@launch
            }
            val safeFileTitle = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40)
            if (useGzip) {
                onReady("${safeFileTitle}-script-v2.json.gz", payload, "application/gzip")
            } else {
                onReady("${safeFileTitle}-script-v2.json", payload, "application/json")
            }
        }
    }

    fun importBookScriptFromUri(bookId: Long, uri: Uri, overwriteExisting: Boolean = true) {
        viewModelScope.launch {
            val targetBook = books.value.firstOrNull { it.id == bookId } ?: currentBook.value
            val targetTitle = targetBook?.title?.let { app.proxyBridgeSync.resolveBookGroup(it).ifBlank { it } }
            val rawRes = runCatching {
                withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { stream ->
                        stream.readBytes()
                    } ?: throw IllegalStateException("无法读取剧本文件")
                }
            }
            if (rawRes.isFailure) {
                _toastEvent.tryEmit("读取剧本失败：${rawRes.exceptionOrNull()?.message ?: "未知错误"}")
                return@launch
            }
            val importRes = runCatching {
                app.bookScriptStore.importBytesDetailed(
                    rawBytes = rawRes.getOrThrow(),
                    targetBookTitleOverride = targetTitle,
                    overwriteExisting = overwriteExisting
                )
            }
            importRes.onSuccess { report ->
                app.chapterPreloader.clearCache()
                app.chapterAudioPreloader.invalidateCache()
                refreshCurrentBookScriptStats(targetBook?.title ?: report.stats.bookTitle)
                val verTag = "v${report.detectedSchemaVersion}"
                val cleanNote = if (report.stats.cleanDirectiveCount > 0) "、${report.stats.cleanDirectiveCount} 条广告清洗" else ""
                _toastEvent.tryEmit(
                    "已导入 $verTag 剧本《${report.stats.bookTitle}》：共 ${report.stats.chapterCount} 章 ${report.stats.entryCount} 条台词归属$cleanNote"
                )
                val missing = repo.findMissingRolesFromScript(bookId, report.speakerCounts)
                if (missing.isNotEmpty()) {
                    _scriptMissingRolesPrompt.value = ScriptMissingRolesPrompt(
                        bookId = bookId,
                        bookTitle = targetBook?.title ?: report.stats.bookTitle,
                        missingRoles = missing
                    )
                }
            }.onFailure { err ->
                _toastEvent.tryEmit("导入剧本失败：${err.message ?: "格式无效"}")
            }
        }
    }

    fun importBookScriptFromShelfUri(uri: Uri) {
        viewModelScope.launch {
            val loaded = runCatching {
                withContext(Dispatchers.IO) {
                    val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("无法读取剧本文件")
                    val rawText = if (com.multitts.assigner.proxy.attribution.BookScriptStore.isGzipBytes(bytes)) {
                        com.multitts.assigner.proxy.attribution.BookScriptStore.gzipDecompress(bytes).toString(StandardCharsets.UTF_8)
                    } else {
                        bytes.toString(StandardCharsets.UTF_8)
                    }
                    val parsed = app.bookScriptStore.parseScriptJson(rawText)
                    val displayName = app.contentResolver.query(
                        uri,
                        arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null
                    )?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "预标注书籍"
                    val fallbackTitle = displayName
                        .removeSuffix(".gz")
                        .removeSuffix(".json")
                        .removeSuffix(".tsv")
                        .removeSuffix(".txt")
                        .removeSuffix("-script-v2")
                        .removeSuffix("-script")
                        .removeSuffix("_script")
                        .removeSuffix("_剧本")
                        .trim()
                        .ifEmpty { "预标注书籍" }
                    val finalTitle = parsed.bookTitle.ifBlank { fallbackTitle }
                    Triple(bytes, finalTitle, parsed.schemaVersion)
                }
            }
            if (loaded.isFailure) {
                _toastEvent.tryEmit("解析剧本失败：${loaded.exceptionOrNull()?.message ?: "格式无效"}")
                return@launch
            }
            val (bytes, title, _) = loaded.getOrThrow()
            val book = runCatching {
                repo.ensureBookProjectByTitle(title, sourceFormat = "外部剧本")
            }.getOrNull()
            if (book == null) {
                _toastEvent.tryEmit("创建书籍工程失败")
                return@launch
            }
            val importRes = runCatching {
                app.bookScriptStore.importBytesDetailed(
                    rawBytes = bytes,
                    targetBookTitleOverride = app.proxyBridgeSync.resolveBookGroup(book.title).ifBlank { book.title },
                    overwriteExisting = true
                )
            }
            importRes.onSuccess { report ->
                app.chapterPreloader.clearCache()
                app.chapterAudioPreloader.invalidateCache()
                _selectedBookId.value = book.id
                refreshCurrentBookScriptStats(book.title)
                val cleanNote = if (report.stats.cleanDirectiveCount > 0) "、${report.stats.cleanDirectiveCount} 条广告清洗" else ""
                _toastEvent.tryEmit(
                    "已导入 v${report.detectedSchemaVersion} 剧本至《${book.title}》：共 ${report.stats.chapterCount} 章 ${report.stats.entryCount} 条$cleanNote"
                )
                val missing = repo.findMissingRolesFromScript(book.id, report.speakerCounts)
                if (missing.isNotEmpty()) {
                    _scriptMissingRolesPrompt.value = ScriptMissingRolesPrompt(
                        bookId = book.id,
                        bookTitle = book.title,
                        missingRoles = missing
                    )
                }
            }.onFailure { err ->
                _toastEvent.tryEmit("导入剧本失败：${err.message ?: "格式无效"}")
            }
        }
    }

    fun confirmAddMissingScriptRoles(bookId: Long, selectedNames: Set<String>) {
        val prompt = _scriptMissingRolesPrompt.value ?: return
        _scriptMissingRolesPrompt.value = null
        if (selectedNames.isEmpty()) return
        val drafts = prompt.missingRoles
            .filter { it.name in selectedNames }
            .map { ManualRoleDraft(name = it.name, dialogueCountHint = it.count) }
        if (drafts.isEmpty()) return
        viewModelScope.launch {
            repo.batchAddManualRoles(bookId, drafts, autoAssignVoice = true).onSuccess { added ->
                _toastEvent.tryEmit("已将 $added 个表外角色补录入库并自动分配音色")
            }.onFailure { err ->
                _toastEvent.tryEmit("补录表外角色失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun clearCurrentBookScript(bookId: Long) {
        viewModelScope.launch {
            val targetBook = books.value.firstOrNull { it.id == bookId } ?: currentBook.value ?: return@launch
            val resolved = app.proxyBridgeSync.resolveBookGroup(targetBook.title).ifBlank { targetBook.title }
            val deleted = app.bookScriptStore.deleteScript(resolved)
            app.chapterPreloader.clearCache()
            app.chapterAudioPreloader.invalidateCache()
            refreshCurrentBookScriptStats(targetBook.title)
            _toastEvent.tryEmit(if (deleted) "已清空《${targetBook.title}》的离线预标注剧本" else "当前书籍暂无可清空的剧本")
        }
    }

    fun selectBook(bookId: Long?) {
        if (bookId == null || bookId != _roleChapterList.value?.bookId) {
            dismissRoleChapterOccurrences()
        }
        _selectedBookId.value = bookId
    }

    fun stopBookScan() {
        taskCoordinator.stopActiveTask()
    }

    fun minimizeScanToBackground() {
        taskCoordinator.minimizeToBackground()
    }

    fun restoreScanDialog() {
        taskCoordinator.restoreDialog()
    }

    fun setScanThreadCount(count: Int) {
        val clamped = count.coerceIn(1, 4)
        settingsStore.update { it.copy(scanThreadCount = clamped) }
        _toastEvent.tryEmit("后台扫描线程数已设为 $clamped 线程")
    }

    fun importBook(
        uri: Uri,
        existingBookId: Long? = null,
        scanMode: ScanMode = ScanMode.DIALOGUE_WINDOW,
        voiceSourceScope: VoiceSourceScope? = null,
        openAfter: Boolean = true
    ) {
        if (voiceSourceScope != null && voiceSourceScope != settings.value.defaultVoiceSourceScope) {
            settingsStore.update { it.copy(defaultVoiceSourceScope = voiceSourceScope) }
        }
        val notifTitle = existingBookId?.let { id -> books.value.firstOrNull { it.id == id }?.title } ?: "本地小说"
        taskCoordinator.startImportBook(
            uri = uri,
            existingBookId = existingBookId,
            notifTitle = notifTitle,
            scanMode = scanMode,
            voiceSourceScope = voiceSourceScope,
            openAfter = openAfter
        )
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

    fun reassignSingleRole(roleId: Long, voiceSourceScope: VoiceSourceScope? = null) {
        viewModelScope.launch {
            repo.reassignSingleRole(roleId, voiceSourceScope)
                .onSuccess { outcome ->
                    val v = outcome.voice
                    val opts = settingsStore.settings.value.voiceDisplayOptions
                    if (v != null && outcome.changed) {
                        val label = VoiceProfile.formatSingleLineLabel(
                            rawDisplayName = v.displayName,
                            speakerCode = v.speakerCode,
                            customName = v.customName,
                            engineName = v.engineName,
                            options = opts
                        )
                        _toastEvent.tryEmit("已为「${outcome.roleName}」重分音色：$label（${v.tier.badge}）")
                    } else if (v != null) {
                        val label = VoiceProfile.formatSingleLineLabel(
                            rawDisplayName = v.displayName,
                            speakerCode = v.speakerCode,
                            customName = v.customName,
                            engineName = v.engineName,
                            options = opts
                        )
                        _toastEvent.tryEmit("「${outcome.roleName}」当前池无其他可替换音色，保持：$label")
                    }
                }
                .onFailure { err ->
                    _toastEvent.tryEmit(err.message ?: "单角色重分音色失败")
                }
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

    fun addManualRole(
        bookId: Long,
        name: String,
        aliases: List<String>,
        gender: Gender,
        ageGroup: AgeGroup,
        selectedVoice: VoiceProfile?,
        autoAssignVoice: Boolean
    ) {
        viewModelScope.launch {
            repo.addManualRole(
                bookId = bookId,
                name = name,
                aliases = aliases,
                gender = gender,
                ageGroup = ageGroup,
                selectedVoice = selectedVoice,
                autoAssignVoice = autoAssignVoice
            ).onSuccess { created ->
                val voiceNote = created.speakerName?.let { "（已配音：$it）" } ?: "（待分配音色）"
                _toastEvent.tryEmit("已新增角色「${created.name}」$voiceNote")
            }.onFailure { err ->
                _toastEvent.tryEmit(err.message ?: "新增角色失败")
            }
        }
    }

    fun batchAddManualRoles(bookId: Long, rawLines: String, autoAssignVoice: Boolean = true) {
        viewModelScope.launch {
            val drafts = parseBatchRoleLines(rawLines)
            if (drafts.isEmpty()) {
                _toastEvent.tryEmit("未识别到有效角色名，请每行输入一个角色")
                return@launch
            }
            repo.batchAddManualRoles(bookId, drafts, autoAssignVoice = autoAssignVoice).onSuccess { count ->
                if (count > 0) {
                    _toastEvent.tryEmit("已批量新增 $count 个角色并完成音色分配")
                } else {
                    _toastEvent.tryEmit("所填角色均已存在于当前角色表")
                }
            }.onFailure { err ->
                _toastEvent.tryEmit("批量新增失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun editRoleDetails(
        roleId: Long,
        newName: String,
        newAliases: List<String>,
        gender: Gender,
        ageGroup: AgeGroup
    ) {
        viewModelScope.launch {
            val oldRole = currentRoles.value.firstOrNull { it.id == roleId }
            val activeTitle = currentBook.value?.title
            repo.editRoleDetails(roleId, newName, newAliases, gender, ageGroup).onSuccess {
                val trimmedNew = newName.trim()
                if (oldRole != null && oldRole.name != trimmedNew && !activeTitle.isNullOrBlank()) {
                    val resolved = app.proxyBridgeSync.resolveBookGroup(activeTitle).ifBlank { activeTitle }
                    app.bookScriptStore.renameSpeaker(resolved, oldRole.name, trimmedNew)
                }
                _toastEvent.tryEmit("已更新角色「$trimmedNew」")
            }.onFailure { err ->
                _toastEvent.tryEmit(err.message ?: "更新角色失败")
            }
        }
    }

    fun deleteRole(roleId: Long, addToBlacklist: Boolean) {
        viewModelScope.launch {
            repo.deleteRole(roleId, addToBlacklist).onSuccess { name ->
                val note = if (addToBlacklist) "并加入非人名黑名单" else ""
                _toastEvent.tryEmit("已彻底删除角色「$name」$note")
            }.onFailure { err ->
                _toastEvent.tryEmit(err.message ?: "删除角色失败")
            }
        }
    }

    fun batchDeleteRoles(bookId: Long, roleIds: Set<Long>, addToBlacklist: Boolean) {
        viewModelScope.launch {
            val count = repo.batchDeleteRoles(bookId, roleIds, addToBlacklist)
            val note = if (addToBlacklist) "并加入非人名黑名单" else ""
            _toastEvent.tryEmit("已批量删除 $count 个角色$note")
        }
    }

    fun batchSetRolesHidden(bookId: Long, roleIds: Set<Long>, hidden: Boolean) {
        viewModelScope.launch {
            val count = repo.batchSetRolesHidden(bookId, roleIds, hidden)
            val action = if (hidden) "屏蔽" else "恢复显示"
            _toastEvent.tryEmit("已批量$action $count 个角色")
        }
    }

    fun exportFromLegado(legadoBook: LegadoBookInfo, options: BookExportOptions) {
        taskCoordinator.startExportFromLegado(
            legadoBook = legadoBook,
            resolvedAuthority = lastLegadoAuthority,
            options = options
        )
    }

    fun exportFromLocalBook(bookId: Long, options: BookExportOptions) {
        val bookTitle = books.value.firstOrNull { it.id == bookId }?.title ?: "当前书籍"
        taskCoordinator.startExportFromLocalBook(
            bookId = bookId,
            bookTitle = bookTitle,
            options = options
        )
    }

    private fun parseBatchRoleLines(raw: String): List<ManualRoleDraft> {
        // 支持行格式：「角色名」或「角色名 别名1,别名2 [男/女] [少年/青年/中年/老年]」
        return raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val parts = line.split(Regex("[,，\\t/|]+")).map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.isEmpty()) return@mapNotNull null
                val name = parts[0]
                var gender = Gender.UNKNOWN
                var age = AgeGroup.YOUNG
                val aliases = mutableListOf<String>()
                for (token in parts.drop(1)) {
                    when (token) {
                        "男", "男性", "M", "m" -> gender = Gender.MALE
                        "女", "女性", "F", "f" -> gender = Gender.FEMALE
                        "童", "儿童", "小孩" -> age = AgeGroup.CHILD
                        "青", "青年", "少年" -> age = AgeGroup.YOUNG
                        "中", "中年", "成熟" -> age = AgeGroup.MATURE
                        "老", "老年" -> age = AgeGroup.ELDER
                        else -> aliases.add(token)
                    }
                }
                ManualRoleDraft(name = name, aliases = aliases, gender = gender, ageGroup = age)
            }
            .toList()
    }

    fun updateBookSourceUri(bookId: Long, uri: Uri) {
        viewModelScope.launch {
            repo.updateBookSourceUri(bookId, uri.toString())
            refreshUnreadableLocalBooks(books.value.map { if (it.id == bookId) it.copy(sourceUri = uri.toString()) else it })
            val curList = _roleChapterList.value
            if (curList != null && curList.bookId == bookId) {
                val matchedRole = currentRoles.value.firstOrNull { it.id == curList.roleId || it.name == curList.roleName }
                    ?: RoleItem(id = curList.roleId, bookId = bookId, name = curList.roleName, aliases = curList.aliases)
                openRoleChapterOccurrences(bookId, matchedRole, fetchMissingFromLegado = true)
            }
            _toastEvent.tryEmit("已关联原书文件，现在可查看原文章节并供预读/复核读取")
        }
    }

    fun runSmallModelVerifyForCurrentBook(
        options: com.multitts.assigner.engine.SmallModelVerifyOptions = com.multitts.assigner.engine.SmallModelVerifyOptions()
    ) {
        val bookId = _selectedBookId.value ?: return
        val notifTitle = books.value.firstOrNull { it.id == bookId }?.title ?: "当前书籍"
        taskCoordinator.startSmallModelVerify(
            bookId = bookId,
            bookTitle = notifTitle,
            options = options
        )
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
                    if (summary.removedCount > 0) add("标为未导入 ${summary.removedCount} 个（保留评级与调音）")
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
            val poolLabel = settingsStore.settings.value.voiceDisplayOptions.labelFor(pool)
            _toastEvent.tryEmit("已将「$displayName」移至 $poolLabel（刷新目录时保持此分组）")
        }
    }

    fun updateVoiceCustomName(voiceId: String, customName: String) {
        viewModelScope.launch {
            val cleaned = customName.trim().take(40)
            repo.updateVoiceCustomName(voiceId, cleaned)
            if (cleaned.isEmpty()) {
                _toastEvent.tryEmit("已恢复该音色默认名称")
            } else {
                _toastEvent.tryEmit("已将音色名称修改为「$cleaned」")
            }
        }
    }

    fun setShowVoiceDecorativeSymbols(show: Boolean) {
        settingsStore.update { it.copy(showVoiceDecorativeSymbols = show) }
    }

    fun setShowVoiceSource(show: Boolean) {
        settingsStore.update { it.copy(showVoiceSource = show) }
    }

    fun updateVoicePoolConfig(pool: VoicePool, customLabel: String, autoAssignEnabled: Boolean) {
        val cleanLabel = customLabel.trim().take(24)
        settingsStore.update { cur ->
            val nextMap = cur.voicePoolConfigs.toMutableMap()
            val normalizedLabel = if (cleanLabel == pool.label) "" else cleanLabel
            if (normalizedLabel.isEmpty() && autoAssignEnabled) {
                nextMap.remove(pool)
            } else {
                nextMap[pool] = VoicePoolCustomConfig(
                    customLabel = normalizedLabel,
                    autoAssignEnabled = autoAssignEnabled
                )
            }
            cur.copy(voicePoolConfigs = nextMap)
        }
        val finalLabel = cleanLabel.ifEmpty { pool.label }
        val modeNote = if (autoAssignEnabled) "参与自动配音" else "仅手动选用"
        _toastEvent.tryEmit("已更新分类「$finalLabel」（$modeNote）")
    }

    fun resetAllVoicePoolConfigs() {
        settingsStore.update { it.copy(voicePoolConfigs = emptyMap()) }
        _toastEvent.tryEmit("已恢复全部 8 个音色分类的默认名称与自动配音设置")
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
                            val removedSuffix = if (removed > 0) "，保留 $removed 个未导入音色（标为未导入）" else ""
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
                val removedSuffix = if (removed > 0) "，保留 $removed 个未导入音色（标为未导入）" else ""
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
                viewModelScope.launch {
                    runCatching { repo.syncLegadoMetadataForLinkedBooks(resp.books) }
                }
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
        if (voiceSourceScope != null && voiceSourceScope != settings.value.defaultVoiceSourceScope) {
            settingsStore.update { it.copy(defaultVoiceSourceScope = voiceSourceScope) }
        }
        taskCoordinator.startImportFromLegado(
            legadoBook = legadoBook,
            resolvedAuthority = lastLegadoAuthority,
            rangeMode = rangeMode,
            customStartOneBased = customStartOneBased,
            customEndOneBased = customEndOneBased,
            scanMode = scanMode,
            voiceSourceScope = voiceSourceScope
        )
    }
}
