package com.multitts.assigner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.ui.AdvancedSubScreen
import com.multitts.assigner.ui.BookExportCompletedDialog
import com.multitts.assigner.ui.BooksScreen
import com.multitts.assigner.ui.DecisionCenterScreen
import com.multitts.assigner.ui.LegadoBridgeScreen
import com.multitts.assigner.ui.LocalLlmSubScreen
import com.multitts.assigner.ui.MainViewModel
import com.multitts.assigner.ui.MoreHubScreen
import com.multitts.assigner.ui.ProxyHomeScreen
import com.multitts.assigner.ui.ProxyViewModel
import com.multitts.assigner.ui.RoleChapterOccurrencesScreen
import com.multitts.assigner.ui.RolesScreen
import com.multitts.assigner.ui.SandboxScreen
import com.multitts.assigner.ui.ScanProgressDialog
import com.multitts.assigner.ui.ScriptMissingRolesDialog
import com.multitts.assigner.ui.SettingsScreen
import com.multitts.assigner.ui.SoundEffectsAndRulesScreen
import com.multitts.assigner.ui.SoundEffectsLibraryScreen
import com.multitts.assigner.ui.AdFilterSettingsScreen
import com.multitts.assigner.ui.TextRulesSubScreen
import com.multitts.assigner.ui.VoicesScreen
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.theme.LocalBentoPalette
import com.multitts.assigner.ui.theme.MultiTtsAssignerTheme
import kotlinx.coroutines.launch

private enum class ProxySubPage {
    NONE,
    DECISIONS,
    SANDBOX,
    TEXT_RULES,
    AD_FILTER,
    LOCAL_LLM,
    ADVANCED,
    SOUND_RULES,
    SOUND_EFFECTS,
    ASSIGNER_SETTINGS
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private val proxyViewModel: ProxyViewModel by viewModels()
    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        handleIncomingZipIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsState()

            MultiTtsAssignerTheme(themeMode = settings.themeMode) {
                val palette = LocalBentoPalette.current
                val books by viewModel.books.collectAsState()
                val currentBook by viewModel.currentBook.collectAsState()
                val currentRoles by viewModel.currentRoles.collectAsState()
                val voices by viewModel.voices.collectAsState()
                val engines by viewModel.engines.collectAsState()
                val onlineVoiceIds by viewModel.onlineVoiceIds.collectAsState()
                val scanProgress by viewModel.scanProgress.collectAsState()
                val scanMinimizedToBackground by viewModel.scanMinimizedToBackground.collectAsState()
                val llmProgress by viewModel.llmProgress.collectAsState()
                val legadoState by viewModel.legadoState.collectAsState()
                val isSyncingMultiTtsDir by viewModel.isSyncingMultiTtsDir.collectAsState()
                val shizukuStatus by viewModel.shizukuStatus.collectAsState()
                val proxySettings by proxyViewModel.settings.collectAsState()
                val auditioningVoiceId by proxyViewModel.auditioningVoiceId.collectAsState()
                val failedAuditionPrompt by proxyViewModel.failedAuditionPrompt.collectAsState()
                val userSoundEffects by proxyViewModel.userSoundEffects.collectAsState()
                val packAudioAssets by proxyViewModel.packAudioAssets.collectAsState()
                val roleChapterList by viewModel.roleChapterList.collectAsState()
                val unreadableLocalBookIds by viewModel.unreadableLocalBookIds.collectAsState()
                val backupImportSummary by viewModel.backupImportSummary.collectAsState()
                val currentBookScriptStats by viewModel.currentBookScriptStats.collectAsState()
                val scriptMissingRolesPrompt by viewModel.scriptMissingRolesPrompt.collectAsState()
                val completedBookExport by viewModel.completedBookExport.collectAsState()
                val pendingSmallModelVerifyPrompt by viewModel.pendingSmallModelVerifyPrompt.collectAsState()
                val pendingNewVoiceCount = remember(voices) { voices.count { it.isPendingReview } }

                val activeBookId = remember(books, proxySettings.activeBookId) {
                    books.firstOrNull { it.id == proxySettings.activeBookId }?.id
                        ?: books.firstOrNull()?.id
                }

                val snackbarHostState = remember { SnackbarHostState() }
                var selectedTab by remember { mutableIntStateOf(0) }
                var subPage by remember { mutableStateOf(ProxySubPage.NONE) }
                var decisionsInitialSubTab by remember { mutableIntStateOf(0) }
                var decisionsInitialSessionId by remember { mutableStateOf<Long?>(null) }
                var pendingIncrementalBookId by remember { mutableStateOf<Long?>(null) }
                var pendingScanChoice by remember { mutableStateOf<Pair<Uri, Long?>?>(null) }
                var pendingExportBytes by remember { mutableStateOf<ByteArray?>(null) }
                var pendingBackupJson by remember { mutableStateOf<String?>(null) }
                var pendingBookScriptBytes by remember { mutableStateOf<ByteArray?>(null) }
                var pendingBookScriptImportBookId by remember { mutableStateOf<Long?>(null) }
                var pendingExportFileToSave by remember { mutableStateOf<java.io.File?>(null) }

                LaunchedEffect(Unit) {
                    viewModel.refreshShizukuStatus()
                    launch {
                        viewModel.toastEvent.collect { msg ->
                            snackbarHostState.showSnackbar(msg)
                        }
                    }
                    launch {
                        proxyViewModel.toastEvent.collect { msg ->
                            snackbarHostState.showSnackbar(msg)
                        }
                    }
                }

                // 导入小说 (TXT / EPUB) -> 弹出扫描模式选择框
                val openBookLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        runCatching {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        val targetId = pendingIncrementalBookId
                        pendingIncrementalBookId = null
                        pendingScanChoice = uri to targetId
                    } else {
                        pendingIncrementalBookId = null
                    }
                }

                // 为旧书补选并持久关联原书文件（供小模型回读原文章节）
                var pendingRelinkBookId by remember { mutableStateOf<Long?>(null) }
                val relinkBookSourceLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    val targetId = pendingRelinkBookId
                    pendingRelinkBookId = null
                    if (uri != null && targetId != null) {
                        runCatching {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        viewModel.updateBookSourceUri(targetId, uri)
                    }
                }

                // 从相册选择自定义书籍封面
                var pendingCoverBookId by remember { mutableStateOf<Long?>(null) }
                val pickBookCoverLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    val targetId = pendingCoverBookId
                    pendingCoverBookId = null
                    if (uri != null && targetId != null) {
                        viewModel.updateBookCoverFromUri(targetId, uri)
                    }
                }

                // 导入语音包 (ZIP / YAML)
                val openVoicePackLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.importVoicePack(uri)
                    }
                }

                // 自由导入音效文件（MP3/WAV/OGG/M4A）或 MultiTTS 音效包（ZIP/YAML）
                val openSoundEffectsLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        proxyViewModel.importSoundEffectFiles(uris)
                    }
                }

                // 授权并链接 MultiTTS 语音目录（持久读写权限，启动自动同步）
                val openMultiTtsDirLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocumentTree()
                ) { treeUri ->
                    if (treeUri != null) {
                        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        runCatching { contentResolver.takePersistableUriPermission(treeUri, flags) }
                        viewModel.linkAndSyncMultiTtsDirectory(treeUri)
                    }
                }

                // 另存为 MultiTTS .zip
                val createZipLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("application/zip")
                ) { uri ->
                    val bytes = pendingExportBytes
                    pendingExportBytes = null
                    if (uri != null && bytes != null) {
                        runCatching {
                            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        }.onSuccess {
                            snackbarHostState.tryShow(this, "已导出 MultiTTS 配置包")
                        }
                    }
                }

                // 导出 / 导入全量轻量 JSON 备份
                val exportBackupLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("application/json")
                ) { uri ->
                    val raw = pendingBackupJson
                    pendingBackupJson = null
                    if (uri != null && raw != null) {
                        runCatching {
                            contentResolver.openOutputStream(uri)?.use {
                                it.write(raw.toByteArray(Charsets.UTF_8))
                            }
                        }.onSuccess {
                            snackbarHostState.tryShow(this, "已导出全量配置备份 JSON")
                        }.onFailure { err ->
                            snackbarHostState.tryShow(this, "写出备份失败：${err.message}")
                        }
                    }
                }

                val importBackupLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.importBackupFromUri(uri)
                    }
                }

                // 导出 / 导入单本书籍的离线预标注剧本（支持 v2 紧凑 JSON 与 .gz 压缩流）
                val exportBookScriptLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("*/*")
                ) { uri ->
                    val raw = pendingBookScriptBytes
                    pendingBookScriptBytes = null
                    if (uri != null && raw != null) {
                        runCatching {
                            contentResolver.openOutputStream(uri)?.use { it.write(raw) }
                        }.onSuccess {
                            snackbarHostState.tryShow(this, "已导出本书预标注剧本")
                        }.onFailure { err ->
                            snackbarHostState.tryShow(this, "导出剧本失败：${err.message}")
                        }
                    }
                }

                val importBookScriptLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    val bookId = pendingBookScriptImportBookId
                    pendingBookScriptImportBookId = null
                    if (uri != null && bookId != null) {
                        viewModel.importBookScriptFromUri(bookId, uri, overwriteExisting = true)
                    }
                }

                val importBookScriptFromShelfLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.importBookScriptFromShelfUri(uri)
                    }
                }

                // 另存为阅读/本地导出的 TXT / EPUB / 预标注素材包 (.zip)
                val saveExportedResourceLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("*/*")
                ) { uri ->
                    val srcFile = pendingExportFileToSave
                    pendingExportFileToSave = null
                    if (uri != null && srcFile != null && srcFile.exists()) {
                        runCatching {
                            contentResolver.openOutputStream(uri)?.use { out ->
                                srcFile.inputStream().use { inp -> inp.copyTo(out) }
                            }
                        }.onSuccess {
                            snackbarHostState.tryShow(this, "已保存到手机目录")
                        }.onFailure { err ->
                            snackbarHostState.tryShow(this, "保存失败：${err.message}")
                        }
                    }
                }

                fun launchExportZip(bookId: Long) {
                    viewModel.prepareExportZipBytes(bookId) { suggestedName, bytes ->
                        pendingExportBytes = bytes
                        createZipLauncher.launch(suggestedName)
                    }
                }

                fun launchShareZip(bookId: Long) {
                    viewModel.prepareShareZipFile(bookId) { file ->
                        val uri = FileProvider.getUriForFile(
                            this,
                            "$packageName.fileprovider",
                            file
                        )
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/zip"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(intent, "分享到 MultiTTS 或其他应用"))
                    }
                }

                val activeBook = currentBook
                val activeChapterList = roleChapterList
                when {
                    activeChapterList != null && activeBook != null -> {
                        BackHandler {
                            if (activeChapterList.activeChapterIndex != null) {
                                viewModel.dismissSingleChapterDetail()
                            } else {
                                viewModel.dismissRoleChapterOccurrences()
                            }
                        }
                        Scaffold(
                            containerColor = palette.canvas,
                            snackbarHost = { SnackbarHost(snackbarHostState) }
                        ) { _ ->
                            RoleChapterOccurrencesScreen(
                                bookTitle = activeBook.title,
                                state = activeChapterList,
                                onBack = { viewModel.dismissRoleChapterOccurrences() },
                                onStopScan = { viewModel.stopRoleChapterScan() },
                                onResumeScan = { viewModel.resumeRoleChapterScan() },
                                onRelinkBookSource = {
                                    pendingRelinkBookId = activeBook.id
                                    relinkBookSourceLauncher.launch(
                                        arrayOf("text/plain", "application/epub+zip", "application/octet-stream", "*/*")
                                    )
                                },
                                onOpenChapter = { hit -> viewModel.openSingleChapterDetail(hit) },
                                onDismissChapter = { viewModel.dismissSingleChapterDetail() }
                            )
                        }
                    }

                    activeBook != null -> {
                        BackHandler {
                            proxyViewModel.stopAudition()
                            viewModel.selectBook(null)
                        }
                        val enabledEngineSet = remember(engines) {
                            engines.filter { it.isEnabled }.map { it.engineCode }.toSet()
                        }
                        Scaffold(
                            containerColor = palette.canvas,
                            snackbarHost = { SnackbarHost(snackbarHostState) }
                        ) { _ ->
                            RolesScreen(
                                book = activeBook,
                                roles = currentRoles,
                                voices = voices,
                                llmProgress = llmProgress,
                                hasLlmApiKey = settings.llmApiKey.isNotBlank(),
                                enableIntervalRecycle = settings.enableIntervalRecycle,
                                recycleSafeGapChars = settings.recycleSafeGapChars,
                                tierCutoffs = settings.tierCutoffs,
                                enabledEngines = enabledEngineSet,
                                hasEngineFilter = engines.isNotEmpty(),
                                onlineVoiceIds = onlineVoiceIds,
                                auditioningVoiceId = auditioningVoiceId,
                                excludeAllNarrators = settings.excludeAllNarrators,
                                voiceDisplayOptions = settings.voiceDisplayOptions,
                                voiceSourceScope = settings.defaultVoiceSourceScope,
                                isActiveListening = (activeBook.id == activeBookId),
                                onSetActiveBook = { proxyViewModel.setActiveListeningBook(activeBook.id) },
                                onBack = {
                                    proxyViewModel.stopAudition()
                                    viewModel.selectBook(null)
                                },
                                onExportZip = { launchExportZip(activeBook.id) },
                                onShareZip = { launchShareZip(activeBook.id) },
                                onReassign = { viewModel.reassignCurrentBook(settings.defaultVoiceSourceScope) },
                                onReassignRole = { rid ->
                                    viewModel.reassignSingleRole(rid, settings.defaultVoiceSourceScope)
                                },
                                onAuditionVoice = { vp -> proxyViewModel.auditionSingleVoice(vp) },
                                onStopAudition = { proxyViewModel.stopAudition() },
                                onUpdateVoiceSourceScope = { scope ->
                                    viewModel.updateVoiceSourceScope(scope, reassignActive = true)
                                },
                                onRunSmallModelVerify = { options ->
                                    viewModel.runSmallModelVerifyForCurrentBook(options)
                                },
                                onRelinkBookSource = {
                                    pendingRelinkBookId = activeBook.id
                                    relinkBookSourceLauncher.launch(
                                        arrayOf("text/plain", "application/epub+zip", "application/octet-stream", "*/*")
                                    )
                                },
                                backgroundTaskProgress = if (scanMinimizedToBackground) scanProgress else null,
                                onRestoreBackgroundTask = { viewModel.restoreScanDialog() },
                                onRunLlmRefine = { viewModel.runLlmRefineForCurrentBook() },
                                onIncrementalUpdate = {
                                    pendingIncrementalBookId = activeBook.id
                                    openBookLauncher.launch(
                                        arrayOf("text/plain", "application/epub+zip", "application/octet-stream", "*/*")
                                    )
                                },
                                onUpdateBookOptions = { title, sort, minT, gen ->
                                    viewModel.updateBookOptions(
                                        bookId = activeBook.id,
                                        title = title,
                                        sortMetric = sort,
                                        minThreshold = minT,
                                        includeGeneric = gen
                                    )
                                },
                                onUpdateRecycleConfig = { enabled, safeGap, reassign ->
                                    viewModel.updateRecycleSettings(enabled, safeGap, reassign)
                                },
                                onUpdateRoleGenderAndAge = { rid, g, a ->
                                    viewModel.updateRoleGenderAndAge(rid, g, a)
                                },
                                onUpdateRoleVoice = { rid, vp ->
                                    viewModel.updateRoleVoice(rid, vp)
                                },
                                onToggleRoleLock = { rid ->
                                    viewModel.toggleRoleLock(rid)
                                },
                                onToggleRoleHidden = { rid ->
                                    viewModel.toggleRoleHidden(rid)
                                },
                                onMergeRoleInto = { src, tgt ->
                                    viewModel.mergeRoleInto(src, tgt)
                                },
                                onAddManualRole = { name, aliases, g, a, voice, autoAssign ->
                                    viewModel.addManualRole(activeBook.id, name, aliases, g, a, voice, autoAssign)
                                },
                                onBatchAddManualRoles = { rawLines, autoAssign ->
                                    viewModel.batchAddManualRoles(activeBook.id, rawLines, autoAssign)
                                },
                                onEditRoleDetails = { rid, newName, newAliases, g, a ->
                                    viewModel.editRoleDetails(rid, newName, newAliases, g, a)
                                },
                                onDeleteRole = { rid, addBlacklist ->
                                    viewModel.deleteRole(rid, addBlacklist)
                                },
                                onBatchDeleteRoles = { ids, addBlacklist ->
                                    viewModel.batchDeleteRoles(activeBook.id, ids, addBlacklist)
                                },
                                onBatchSetRolesHidden = { ids, hidden ->
                                    viewModel.batchSetRolesHidden(activeBook.id, ids, hidden)
                                },
                                isLocalSourceReadable = activeBook.id !in unreadableLocalBookIds,
                                onViewRoleChapter = { role ->
                                    viewModel.openRoleChapterOccurrences(activeBook.id, role)
                                },
                                bookScriptStats = currentBookScriptStats,
                                onStartBookScriptPreannotate = { options ->
                                    viewModel.startBookScriptPreannotate(activeBook.id, options)
                                },
                                onExportBookScript = { useGzip ->
                                    viewModel.prepareBookScriptExportJson(activeBook.id, useGzip = useGzip) { suggestedName, bytes, _ ->
                                        pendingBookScriptBytes = bytes
                                        exportBookScriptLauncher.launch(suggestedName)
                                    }
                                },
                                onImportBookScript = {
                                    pendingBookScriptImportBookId = activeBook.id
                                    importBookScriptLauncher.launch(
                                        arrayOf("application/json", "application/gzip", "application/x-gzip", "application/octet-stream", "text/plain", "*/*")
                                    )
                                },
                                onClearBookScript = {
                                    viewModel.clearCurrentBookScript(activeBook.id)
                                },
                                onExportBookResource = { options ->
                                    viewModel.exportFromLocalBook(activeBook.id, options)
                                },
                                onUpdateBookMetadata = { title, author ->
                                    viewModel.updateBookMetadata(activeBook.id, title, author)
                                },
                                onPickBookCover = {
                                    pendingCoverBookId = activeBook.id
                                    pickBookCoverLauncher.launch(arrayOf("image/*"))
                                },
                                onClearBookCover = {
                                    viewModel.clearBookCustomCover(activeBook.id)
                                },
                                onDeleteBook = {
                                    proxyViewModel.stopAudition()
                                    viewModel.deleteBook(activeBook.id)
                                }
                            )
                        }
                    }

                    subPage != ProxySubPage.NONE -> {
                        BackHandler {
                            subPage = ProxySubPage.NONE
                        }
                        Box(modifier = Modifier) {
                            when (subPage) {
                                ProxySubPage.DECISIONS -> DecisionCenterScreen(
                                    viewModel = proxyViewModel,
                                    initialSubTab = decisionsInitialSubTab,
                                    initialSessionId = decisionsInitialSessionId,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.SANDBOX -> SandboxScreen(
                                    viewModel = proxyViewModel,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.TEXT_RULES -> TextRulesSubScreen(
                                    viewModel = proxyViewModel,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.AD_FILTER -> AdFilterSettingsScreen(
                                    viewModel = proxyViewModel,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.LOCAL_LLM -> LocalLlmSubScreen(
                                    viewModel = proxyViewModel,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.ADVANCED -> AdvancedSubScreen(
                                    viewModel = proxyViewModel,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.SOUND_RULES -> SoundEffectsAndRulesScreen(
                                    viewModel = proxyViewModel,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.SOUND_EFFECTS -> SoundEffectsLibraryScreen(
                                    viewModel = proxyViewModel,
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.ASSIGNER_SETTINGS -> SettingsScreen(
                                    settings = settings,
                                    settingsStore = viewModel.settingsStore,
                                    onTestLlm = { viewModel.testLlmConnection() },
                                    onBack = { subPage = ProxySubPage.NONE }
                                )
                                ProxySubPage.NONE -> Unit
                            }
                            SnackbarHost(
                                hostState = snackbarHostState,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .padding(12.dp)
                            )
                        }
                    }

                    else -> {
                        Scaffold(
                            containerColor = palette.canvas,
                            snackbarHost = { SnackbarHost(snackbarHostState) },
                            bottomBar = {
                                BentoBottomBar(
                                    selectedTab = selectedTab,
                                    pendingNewVoiceCount = pendingNewVoiceCount,
                                    onSelectTab = { selectedTab = it }
                                )
                            }
                        ) { innerPadding ->
                            Box(modifier = Modifier.padding(innerPadding)) {
                                when (selectedTab) {
                                    0 -> ProxyHomeScreen(
                                        viewModel = proxyViewModel,
                                        onlineVoiceCount = onlineVoiceIds.size,
                                        onOpenDecisions = {
                                            decisionsInitialSubTab = 0
                                            decisionsInitialSessionId = null
                                            subPage = ProxySubPage.DECISIONS
                                        },
                                        onOpenSessionDetail = { sid ->
                                            decisionsInitialSubTab = 0
                                            decisionsInitialSessionId = sid
                                            subPage = ProxySubPage.DECISIONS
                                        },
                                        onOpenRolesTab = {
                                            decisionsInitialSubTab = 1
                                            decisionsInitialSessionId = null
                                            subPage = ProxySubPage.DECISIONS
                                        },
                                        onOpenLlmSettings = { subPage = ProxySubPage.LOCAL_LLM },
                                        onOpenAdvanced = { subPage = ProxySubPage.ADVANCED },
                                        onOpenConfigCenter = { subPage = ProxySubPage.SOUND_RULES },
                                        onGoBooksTab = { selectedTab = 1 }
                                    )

                                    1 -> BooksScreen(
                                        books = books,
                                        voices = voices,
                                        engines = engines,
                                        activeBookId = activeBookId,
                                        onSetActiveBook = { id -> proxyViewModel.setActiveListeningBook(id) },
                                        onImportBook = {
                                            pendingIncrementalBookId = null
                                            openBookLauncher.launch(
                                                arrayOf("text/plain", "application/epub+zip", "application/octet-stream", "*/*")
                                            )
                                        },
                                        onImportScriptToShelf = {
                                            importBookScriptFromShelfLauncher.launch(
                                                arrayOf("application/json", "application/gzip", "application/x-gzip", "application/octet-stream", "text/plain", "*/*")
                                            )
                                        },
                                        onOpenBook = { id -> viewModel.selectBook(id) },
                                        unreadableLocalBookIds = unreadableLocalBookIds,
                                        layoutMode = settings.bookshelfLayoutMode,
                                        onToggleLayoutMode = { viewModel.toggleBookshelfLayoutMode() },
                                        selectedSubTab = settings.lastBooksSubTab,
                                        onSelectSubTab = { tab -> viewModel.setBooksSubTab(tab) },
                                        legadoState = legadoState,
                                        appSettings = settings,
                                        onRefreshLegado = { viewModel.refreshLegadoBookshelf() },
                                        onUpdateLegadoConnection = { mode, customPkg, httpUrl ->
                                            viewModel.updateLegadoConnection(mode, customPkg, httpUrl)
                                        },
                                        onStartLegadoExtract = { lBook, rMode, start1, end1, sMode, vScope ->
                                            viewModel.importFromLegado(lBook, rMode, start1, end1, sMode, vScope)
                                        },
                                        onExportLegadoBook = { lBook, options ->
                                            viewModel.exportFromLegado(lBook, options)
                                        },
                                        backgroundScanProgress = if (scanMinimizedToBackground) scanProgress else null,
                                        onRestoreScanDialog = { viewModel.restoreScanDialog() },
                                        onStopBackgroundScan = { viewModel.stopBookScan() }
                                    )

                                    2 -> VoicesScreen(
                                        voices = voices,
                                        engines = engines,
                                        onlineVoiceIds = onlineVoiceIds,
                                        excludeAllNarrators = settings.excludeAllNarrators,
                                        tierCutoffs = settings.tierCutoffs,
                                        voiceDisplayOptions = settings.voiceDisplayOptions,
                                        onToggleShowVoiceSymbols = { show ->
                                            viewModel.setShowVoiceDecorativeSymbols(show)
                                        },
                                        onToggleShowVoiceSource = { show ->
                                            viewModel.setShowVoiceSource(show)
                                        },
                                        onUpdatePoolConfig = { pool, customLabel, autoEnabled ->
                                            viewModel.updateVoicePoolConfig(pool, customLabel, autoEnabled)
                                        },
                                        onResetAllPoolConfigs = {
                                            viewModel.resetAllVoicePoolConfigs()
                                        },
                                        onUpdateVoiceCustomName = { id, customName ->
                                            viewModel.updateVoiceCustomName(id, customName)
                                        },
                                        auditioningVoiceId = auditioningVoiceId,
                                        failedAuditionPrompt = failedAuditionPrompt,
                                        onDismissFailedAuditionPrompt = { proxyViewModel.dismissFailedAuditionPrompt() },
                                        proxySettings = proxySettings,
                                        linkedMultiTtsDirName = settings.multiTtsDirName,
                                        isSyncingMultiTtsDir = isSyncingMultiTtsDir,
                                        userSoundEffects = userSoundEffects,
                                        packAudioAssets = packAudioAssets,
                                        soundEffectsEnabled = proxySettings.enableSoundEffects,
                                        onToggleSoundEffectsEnabled = { enabled ->
                                            proxyViewModel.updateSettings { it.copy(enableSoundEffects = enabled) }
                                        },
                                        onImportSoundEffects = {
                                            openSoundEffectsLauncher.launch(
                                                arrayOf("audio/*", "application/zip", "text/yaml", "*/*")
                                            )
                                        },
                                        onAuditionSoundEffect = { mp3, name ->
                                            proxyViewModel.auditionSoundEffect(mp3, name)
                                        },
                                        onUpdateUserSoundEffect = { id, name, keywords, enabled ->
                                            proxyViewModel.updateUserSoundEffect(id, name, keywords, enabled)
                                        },
                                        onDeleteUserSoundEffect = { id, name ->
                                            proxyViewModel.deleteUserSoundEffect(id, name)
                                        },
                                        onClearImportedSoundPack = {
                                            proxyViewModel.clearImportedSoundPack()
                                        },
                                        onLinkMultiTtsDir = { openMultiTtsDirLauncher.launch(null) },
                                        onRefreshMultiTtsDir = { viewModel.refreshLinkedMultiTtsDirectory() },
                                        onApproveNewVoice = { id, name -> viewModel.approveNewVoice(id, name) },
                                        onApproveAllNewVoices = { viewModel.approveAllNewVoices() },
                                        onUpdateVoiceGrouping = { id, name, pool, gender, isNarr ->
                                            viewModel.updateVoiceGrouping(id, name, pool, gender, isNarr)
                                        },
                                        onDeleteVoice = { id, deleteSource ->
                                            viewModel.deleteVoice(id, deleteSource)
                                        },
                                        onExcludeAndDeleteMultiTtsFile = { id ->
                                            viewModel.excludeAndDeleteVoiceFromMultiTts(id)
                                        },
                                        onAuditionVoice = { vp -> proxyViewModel.auditionSingleVoice(vp) },
                                        onStopAudition = { proxyViewModel.stopAudition() },
                                        onSyncForwarderVoices = { proxyViewModel.syncVoicesFromForwarder() },
                                        onSetSpecialVoice = { slot, vp -> proxyViewModel.setDefaultSpecialVoice(slot, vp) },
                                        onUpdateTierCutoffs = { next ->
                                            viewModel.settingsStore.update { it.copy(tierCutoffs = next) }
                                        },
                                        onToggleExcludeNarrators = { ex ->
                                            viewModel.settingsStore.update { it.copy(excludeAllNarrators = ex) }
                                        },
                                        onToggleEngine = { code, en ->
                                            viewModel.setEngineEnabled(code, en)
                                        },
                                        onTogglePin = { id, pin ->
                                            viewModel.setVoicePinned(id, pin)
                                        },
                                        onToggleBlacklist = { id, bl ->
                                            viewModel.setVoiceBlacklisted(id, bl)
                                        },
                                        onToggleNarratorExcluded = { id, ex ->
                                            viewModel.setVoiceNarratorExcluded(id, ex)
                                        },
                                        onSavePoolOrder = { orderedIds ->
                                            viewModel.savePoolOrder(orderedIds)
                                        },
                                        onMoveVoiceToRank = { poolVoices, vid, rank ->
                                            viewModel.moveVoiceToRank(poolVoices, vid, rank)
                                        },
                                        onMoveVoiceToTier = { poolName, vid, tier ->
                                            viewModel.moveVoiceToTier(poolName, vid, tier)
                                        },
                                        onResetPoolOrder = { poolName ->
                                            viewModel.resetPoolOrder(poolName)
                                        },
                                        onImportVoicePack = {
                                            openVoicePackLauncher.launch(
                                                arrayOf("application/zip", "text/yaml", "application/x-yaml", "*/*")
                                            )
                                        },
                                        onDeleteCustomVoicePack = { code, name ->
                                            viewModel.deleteCustomVoicePack(code, name)
                                        },
                                        shizukuStatus = shizukuStatus,
                                        onChangeVoiceSyncMode = { mode ->
                                            proxyViewModel.updateSettings { it.copy(voiceSyncMode = mode) }
                                            if (mode == com.multitts.assigner.proxy.compat.VoiceSyncMode.SHIZUKU_DIRECT) {
                                                viewModel.refreshShizukuStatus()
                                            }
                                        },
                                        onRequestShizukuPermission = {
                                            viewModel.requestShizukuPermission()
                                        },
                                        onSyncVoicesFromShizuku = {
                                            viewModel.syncVoicesFromShizuku()
                                        },
                                        onUpdateVoiceAudioParams = { id, spd, pit, vol ->
                                            viewModel.updateVoiceAudioParams(id, spd, pit, vol)
                                        },
                                        onUpdateGlobalAudioParams = { spd, pit, vol ->
                                            proxyViewModel.updateSettings {
                                                it.copy(
                                                    globalVoiceSpeed = spd,
                                                    globalVoicePitch = pit,
                                                    globalVoiceVolume = vol
                                                )
                                            }
                                        },
                                        onResetAllVoiceAudioParams = {
                                            viewModel.resetAllVoiceAudioParams()
                                        },
                                        onSyncAudioParamsToMultiTts = {
                                            viewModel.syncAudioParamsToMultiTts(
                                                globalSpeed = proxySettings.globalVoiceSpeed,
                                                globalPitch = proxySettings.globalVoicePitch,
                                                globalVolume = proxySettings.globalVoiceVolume
                                            )
                                        },
                                        onReconcileMultiTtsVoices = {
                                            viewModel.reconcileMultiTtsVoices()
                                        },
                                        onDeleteMissingVoices = {
                                            viewModel.deleteMissingMultiTtsVoices()
                                        }
                                    )

                                    3 -> MoreHubScreen(
                                        viewModel = proxyViewModel,
                                        appSettings = settings,
                                        voiceCount = voices.size,
                                        onOpenDecisions = {
                                            decisionsInitialSubTab = 0
                                            decisionsInitialSessionId = null
                                            subPage = ProxySubPage.DECISIONS
                                        },
                                        onOpenSandbox = { subPage = ProxySubPage.SANDBOX },
                                        onOpenTextRules = { subPage = ProxySubPage.TEXT_RULES },
                                        onOpenAdFilter = { subPage = ProxySubPage.AD_FILTER },
                                        onOpenSoundRules = { subPage = ProxySubPage.SOUND_RULES },
                                        onOpenSoundEffects = { subPage = ProxySubPage.SOUND_EFFECTS },
                                        onOpenLocalLlm = { subPage = ProxySubPage.LOCAL_LLM },
                                        onOpenAdvanced = { subPage = ProxySubPage.ADVANCED },
                                        onOpenAssignerSettings = { subPage = ProxySubPage.ASSIGNER_SETTINGS },
                                        onUpdateScanThreadCount = { count -> viewModel.setScanThreadCount(count) },
                                        onClearAllVoices = { viewModel.clearAllVoices() },
                                        onExportBackup = {
                                            viewModel.prepareBackupJson { suggestedName, jsonStr ->
                                                pendingBackupJson = jsonStr
                                                exportBackupLauncher.launch(suggestedName)
                                            }
                                        },
                                        onImportBackup = {
                                            importBackupLauncher.launch(arrayOf("application/json", "*/*"))
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // 扫描完成后（仅在已安装端侧小模型时弹出）询问是否执行小模型章节复核
                pendingSmallModelVerifyPrompt?.let { prompt ->
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissSmallModelVerifyPrompt() },
                        containerColor = palette.card,
                        shape = RoundedCornerShape(24.dp),
                        title = {
                            Text(
                                text = "使用端侧小模型复核？",
                                fontWeight = FontWeight.Bold,
                                color = palette.textPrimary
                            )
                        },
                        text = {
                            Text(
                                text = "《${prompt.bookTitle}》人物扫描已完成。检测到本机已安装端侧小模型，是否立即对疑似吞字、称谓别名与角色性别年龄进行章节复核？",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.textSecondary
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { viewModel.confirmSmallModelVerifyPrompt() }) {
                                Text("立即复核", color = palette.accent, fontWeight = FontWeight.Bold)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { viewModel.dismissSmallModelVerifyPrompt() }) {
                                Text("暂不复核", color = palette.textSecondary)
                            }
                        }
                    )
                }

                // 全局扫描进度弹窗（支持点击“后台运行”切入通知栏继续扫描）
                val activeScanProgress = scanProgress
                if (activeScanProgress != null && !scanMinimizedToBackground) {
                    ScanProgressDialog(
                        scanProgress = activeScanProgress,
                        onMinimizeToBackground = { viewModel.minimizeScanToBackground() },
                        onStopScan = { viewModel.stopBookScan() }
                    )
                }

                // 导出 TXT / EPUB / 预标注素材包完成弹窗
                completedBookExport?.let { exportResult ->
                    BookExportCompletedDialog(
                        result = exportResult,
                        onSaveToDevice = {
                            pendingExportFileToSave = exportResult.outputFile
                            saveExportedResourceLauncher.launch(exportResult.suggestedFileName)
                        },
                        onShare = {
                            runCatching {
                                val uri = FileProvider.getUriForFile(
                                    this@MainActivity,
                                    "$packageName.fileprovider",
                                    exportResult.outputFile
                                )
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = exportResult.mimeType
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(intent, "分享导出文件"))
                            }.onFailure { err ->
                                snackbarHostState.tryShow(this@MainActivity, "分享失败：${err.message}")
                            }
                        },
                        onDismiss = { viewModel.dismissCompletedBookExport() }
                    )
                }

                // 导入外部预标注脚本后，检测出表外新角色时弹出确认补录并自动配音窗口
                scriptMissingRolesPrompt?.let { prompt ->
                    ScriptMissingRolesDialog(
                        prompt = prompt,
                        onConfirmAdd = { selectedNames ->
                            viewModel.confirmAddMissingScriptRoles(prompt.bookId, selectedNames)
                        },
                        onDismiss = { viewModel.dismissMissingScriptRolesPrompt() }
                    )
                }

                // 全量备份导入结果摘要弹窗
                backupImportSummary?.let { summary ->
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissBackupImportSummary() },
                        containerColor = palette.card,
                        shape = RoundedCornerShape(24.dp),
                        title = { Text("备份恢复完成", fontWeight = FontWeight.Bold, color = palette.textPrimary) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("· 恢复音色配置：${summary.restoredVoicesCount} 个（含 S/A/B/C/D 评级与调音）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                                if (summary.missingInMultiTtsCount > 0) {
                                    Text("· 未装入 MultiTTS：${summary.missingInMultiTtsCount} 个（已在音色库标注 [未导入Multitts] 并跳过自动配音）", style = MaterialTheme.typography.bodySmall, color = palette.amber)
                                }
                                Text("· 智能合并书库：${summary.restoredBooksCount} 本书、共 ${summary.restoredRolesCount} 个角色", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                                if (summary.reboundLegadoBooksCount > 0) {
                                    Text("· 自动重绑阅读书架：${summary.reboundLegadoBooksCount} 本", style = MaterialTheme.typography.bodySmall, color = palette.statusGreen)
                                }
                                if (summary.localBooksNeedingRelink.isNotEmpty()) {
                                    Text(
                                        "· 待关联本地原书 (${summary.localBooksNeedingRelink.size} 本)：${summary.localBooksNeedingRelink.joinToString("、")}\n请在书库卡片或角色页点击「关联原文」补选原 TXT/EPUB。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.amber
                                    )
                                }
                                Text("· 同步黑名单 ${summary.mergedBlacklistCount} 条 · 纠错记录 ${summary.mergedCorrectionsCount} 条", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { viewModel.dismissBackupImportSummary() }) {
                                Text("知道了", color = palette.accent, fontWeight = FontWeight.Bold)
                            }
                        }
                    )
                }

                // 扫描模式与音色来源选择弹窗
                pendingScanChoice?.let { (uri, targetBookId) ->
                    var chosenMode by remember { mutableStateOf(ScanMode.DIALOGUE_WINDOW) }
                    var chosenVoiceScope by remember { mutableStateOf(settings.defaultVoiceSourceScope) }
                    AlertDialog(
                        onDismissRequest = { pendingScanChoice = null },
                        containerColor = palette.card,
                        shape = RoundedCornerShape(24.dp),
                        title = {
                            Text(
                                "选择 12 层 BERT 识别范围",
                                fontWeight = FontWeight.Bold,
                                color = palette.textPrimary
                            )
                        },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                ScanMode.entries.forEach { mode ->
                                    BentoNestedTile(
                                        modifier = Modifier.fillMaxWidth(),
                                        cornerRadius = 14.dp,
                                        onClick = { chosenMode = mode }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 10.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            RadioButton(
                                                selected = chosenMode == mode,
                                                onClick = { chosenMode = mode },
                                                colors = RadioButtonDefaults.colors(selectedColor = palette.accent)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Column {
                                                Text(
                                                    mode.label,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = palette.textPrimary
                                                )
                                                Text(
                                                    text = mode.desc,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = palette.textSecondary
                                                )
                                            }
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "配音音色来源",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.textSecondary
                                )
                                BentoSegmentedBar(
                                    items = VoiceSourceScope.entries,
                                    selected = chosenVoiceScope,
                                    labelProvider = { it.label },
                                    onSelect = { chosenVoiceScope = it }
                                )
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingScanChoice = null
                                viewModel.importBook(
                                    uri = uri,
                                    existingBookId = targetBookId,
                                    scanMode = chosenMode,
                                    voiceSourceScope = chosenVoiceScope,
                                    openAfter = true
                                )
                            }) {
                                Text("开始深度识别", color = palette.accent, fontWeight = FontWeight.Bold)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingScanChoice = null }) {
                                Text("取消")
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingZipIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingZipIntent(intent: Intent?) {
        if (intent == null) return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null && uri.scheme.equals("content", ignoreCase = true)) {
            proxyViewModel.importRolesZip(uri)
        }
    }
}

@Composable
private fun BentoBottomBar(
    selectedTab: Int,
    pendingNewVoiceCount: Int = 0,
    onSelectTab: (Int) -> Unit
) {
    val palette = LocalBentoPalette.current
    val tabs = listOf(
        Triple(0, "听书", Icons.Default.Headphones),
        Triple(1, "书库", Icons.AutoMirrored.Filled.MenuBook),
        Triple(2, "音色库", Icons.Default.RecordVoiceOver),
        Triple(3, "更多", Icons.Default.Apps)
    )
    Surface(color = palette.card) {
        Column {
            HorizontalDivider(thickness = 1.dp, color = palette.border)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                tabs.forEach { (idx, title, icon) ->
                    val active = selectedTab == idx
                    BentoNavPill(
                        icon = icon,
                        label = title,
                        active = active,
                        badgeCount = if (idx == 2) pendingNewVoiceCount else 0,
                        onClick = { onSelectTab(idx) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun BentoNavPill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    badgeCount: Int = 0,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) palette.accentSoft else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) palette.accent else palette.textSecondary
            )
            if (badgeCount > 0) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFFE67E22)
                ) {
                    Text(
                        text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 0.5.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) palette.accent else palette.textSecondary,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun SnackbarHostState.tryShow(activity: ComponentActivity, message: String) {
    android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
}
