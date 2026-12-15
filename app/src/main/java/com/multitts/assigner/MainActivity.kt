package com.multitts.assigner

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.ui.BooksScreen
import com.multitts.assigner.ui.LegadoBridgeScreen
import com.multitts.assigner.ui.MainViewModel
import com.multitts.assigner.ui.RolesScreen
import com.multitts.assigner.ui.ScanProgressDialog
import com.multitts.assigner.ui.SettingsScreen
import com.multitts.assigner.ui.VoicesScreen
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.theme.LocalBentoPalette
import com.multitts.assigner.ui.theme.MultiTtsAssignerTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val settings by viewModel.settings.collectAsState()

            MultiTtsAssignerTheme(themeMode = settings.themeMode) {
                val palette = LocalBentoPalette.current
                val books by viewModel.books.collectAsState()
                val currentBook by viewModel.currentBook.collectAsState()
                val currentRoles by viewModel.currentRoles.collectAsState()
                val voices by viewModel.voices.collectAsState()
                val engines by viewModel.engines.collectAsState()
                val scanProgress by viewModel.scanProgress.collectAsState()
                val llmProgress by viewModel.llmProgress.collectAsState()
                val legadoState by viewModel.legadoState.collectAsState()

                val snackbarHostState = remember { SnackbarHostState() }
                var selectedTab by remember { mutableIntStateOf(0) }
                var pendingIncrementalBookId by remember { mutableStateOf<Long?>(null) }
                var pendingScanChoice by remember { mutableStateOf<Pair<Uri, Long?>?>(null) }
                var pendingExportBytes by remember { mutableStateOf<ByteArray?>(null) }

                LaunchedEffect(Unit) {
                    viewModel.toastEvent.collect { msg ->
                        snackbarHostState.showSnackbar(msg)
                    }
                }

                // 首次切到「阅读」Tab 时自动刷新书架，免去手动点一次刷新
                LaunchedEffect(selectedTab) {
                    if (selectedTab == 1 &&
                        legadoState.books.isEmpty() &&
                        !legadoState.isLoading &&
                        legadoState.errorMessage == null
                    ) {
                        viewModel.refreshLegadoBookshelf()
                    }
                }

                // 导入小说 (TXT / EPUB) -> 弹出扫描模式选择框
                val openBookLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        val targetId = pendingIncrementalBookId
                        pendingIncrementalBookId = null
                        pendingScanChoice = uri to targetId
                    } else {
                        pendingIncrementalBookId = null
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
                if (activeBook != null) {
                    BackHandler {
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
                            excludeAllNarrators = settings.excludeAllNarrators,
                            onBack = { viewModel.selectBook(null) },
                            onExportZip = { launchExportZip(activeBook.id) },
                            onShareZip = { launchShareZip(activeBook.id) },
                            onReassign = { viewModel.reassignCurrentBook() },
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
                            }
                        )
                    }
                } else {
                    Scaffold(
                        containerColor = palette.canvas,
                        snackbarHost = { SnackbarHost(snackbarHostState) },
                        bottomBar = {
                            BentoBottomBar(
                                selectedTab = selectedTab,
                                onSelectTab = { selectedTab = it }
                            )
                        }
                    ) { innerPadding ->
                        Box(modifier = Modifier.padding(innerPadding)) {
                            when (selectedTab) {
                                0 -> BooksScreen(
                                    books = books,
                                    voices = voices,
                                    engines = engines,
                                    onImportBook = {
                                        pendingIncrementalBookId = null
                                        openBookLauncher.launch(
                                            arrayOf("text/plain", "application/epub+zip", "application/octet-stream", "*/*")
                                        )
                                    },
                                    onOpenBook = { id -> viewModel.selectBook(id) },
                                    onExportBookZip = { id -> launchExportZip(id) },
                                    onShareBookZip = { id -> launchShareZip(id) },
                                    onDeleteBook = { id -> viewModel.deleteBook(id) }
                                )

                                1 -> LegadoBridgeScreen(
                                    state = legadoState,
                                    localProjects = books,
                                    settings = settings,
                                    onRefresh = { viewModel.refreshLegadoBookshelf() },
                                    onUpdateConnection = { mode, customPkg, httpUrl ->
                                        viewModel.updateLegadoConnection(mode, customPkg, httpUrl)
                                    },
                                    onStartExtract = { lBook, rMode, start1, end1, sMode ->
                                        viewModel.importFromLegado(lBook, rMode, start1, end1, sMode)
                                    },
                                    onOpenLinkedProject = { bookId ->
                                        viewModel.selectBook(bookId)
                                    }
                                )

                                2 -> VoicesScreen(
                                    voices = voices,
                                    engines = engines,
                                    excludeAllNarrators = settings.excludeAllNarrators,
                                    tierCutoffs = settings.tierCutoffs,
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
                                    }
                                )

                                3 -> SettingsScreen(
                                    settings = settings,
                                    settingsStore = viewModel.settingsStore,
                                    onTestLlm = { viewModel.testLlmConnection() }
                                )
                            }
                        }
                    }
                }

                // 全局扫描进度弹窗（覆盖新书导入与书页内追更增量扫描）
                scanProgress?.let { progress ->
                    ScanProgressDialog(
                        scanProgress = progress,
                        onStopScan = { viewModel.stopBookScan() }
                    )
                }

                // 扫描模式选择弹窗（Bento 大圆角风格）
                pendingScanChoice?.let { (uri, targetBookId) ->
                    var chosenMode by remember { mutableStateOf(ScanMode.DIALOGUE_WINDOW) }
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
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingScanChoice = null
                                viewModel.importBook(
                                    uri = uri,
                                    existingBookId = targetBookId,
                                    scanMode = chosenMode,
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
}

@Composable
private fun BentoBottomBar(
    selectedTab: Int,
    onSelectTab: (Int) -> Unit
) {
    val palette = LocalBentoPalette.current
    val tabs = listOf(
        Triple(0, "仪表盘", Icons.AutoMirrored.Filled.MenuBook),
        Triple(1, "阅读", Icons.Default.Sync),
        Triple(2, "音色库", Icons.Default.RecordVoiceOver),
        Triple(3, "设置", Icons.Default.Settings)
    )
    Surface(color = palette.card) {
        Column {
            HorizontalDivider(thickness = 1.dp, color = palette.border)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                tabs.forEach { (idx, title, icon) ->
                    val active = selectedTab == idx
                    BentoNavPill(
                        icon = icon,
                        label = title,
                        active = active,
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
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) palette.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) palette.accent else palette.textSecondary
        )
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
