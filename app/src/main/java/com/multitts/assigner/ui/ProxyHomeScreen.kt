package com.multitts.assigner.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BedtimeOff
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.inference.ModelHealthState
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoIconSegmentedBar
import com.multitts.assigner.ui.components.BentoMemoryProgressBar
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoStatusBadge
import com.multitts.assigner.ui.components.ScallopedPowerButton
import com.multitts.assigner.ui.theme.LocalBentoPalette
import kotlinx.coroutines.delay

@Composable
fun ProxyHomeScreen(
    viewModel: ProxyViewModel,
    onlineVoiceCount: Int = 0,
    onOpenDecisions: () -> Unit,
    onOpenSessionDetail: (Long?) -> Unit = { onOpenDecisions() },
    onOpenRolesTab: () -> Unit,
    onOpenLlmSettings: () -> Unit,
    onOpenAdvanced: () -> Unit,
    onOpenConfigCenter: () -> Unit = {},
    onGoBooksTab: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val books by viewModel.books.collectAsState()
    val isRunning by viewModel.serviceRunning.collectAsState()
    val startedAtMs by viewModel.serviceStartedAtMs.collectAsState()
    val probe by viewModel.probeResult.collectAsState()
    val statusMsg by viewModel.statusMessage.collectAsState()
    val roles by viewModel.roles.collectAsState()
    val logs by viewModel.liveLogs.collectAsState()
    val recentDecisionLogs by viewModel.recentDecisionLogs.collectAsState()
    val listeningSessions by viewModel.listeningSessions.collectAsState()
    val diagnostics by viewModel.diagnostics.collectAsState()
    val preloadStats by viewModel.preloadStats.collectAsState()
    val modelStatus by viewModel.modelRuntimeStatus.collectAsState()
    val ggufInfo by viewModel.ggufInfo.collectAsState()
    val mem by viewModel.memoryStats.collectAsState()
    val isAuditioning by viewModel.isAuditioning.collectAsState()

    var showBookPicker by remember { mutableStateOf(false) }
    var showKeepAliveDialog by remember { mutableStateOf(false) }

    var hasNotificationPermission by remember { mutableStateOf(checkNotificationGranted(context)) }
    var isIgnoringBatteryOpt by remember { mutableStateOf(checkBatteryOptIgnored(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotificationPermission = checkNotificationGranted(context)
                isIgnoringBatteryOpt = checkBatteryOptIgnored(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val requestNotificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val enabledNow = granted && NotificationManagerCompat.from(context).areNotificationsEnabled()
        hasNotificationPermission = enabledNow
        if (enabledNow) {
            viewModel.setNotificationKeepAlive(true)
        } else {
            openAppNotificationSettings(context)
        }
    }

    // v8.0.2 极致省电：不再在未开代理进入首页时自动拉起常驻前台服务
    val keepAliveReady = hasNotificationPermission && isIgnoringBatteryOpt

    val importRolesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importRolesZip(uri)
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // 严格绑定前台 STARTED 生命周期：切后台或熄屏立即挂起取消，实现夜间零唤醒
    LaunchedEffect(lifecycleOwner, isRunning, startedAtMs) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.syncForegroundSnapshot()
            if (!isRunning) return@repeatOnLifecycle
            var tick = 0
            while (true) {
                nowMs = System.currentTimeMillis()
                if (tick % 2 == 0) {
                    viewModel.syncForegroundSnapshot()
                }
                tick++
                delay(1000L)
            }
        }
    }

    val activeBook = remember(books, settings.activeBookId) {
        books.firstOrNull { it.id == settings.activeBookId } ?: books.firstOrNull()
    }
    val activeBookTitle = activeBook?.title
        ?: roles.firstOrNull { it.group.isNotBlank() }?.group
        ?: "疑难对话智能裁判"
    val activeBookRoles = remember(roles, activeBook) {
        if (activeBook != null) {
            roles.filter { it.group == activeBook.title }
        } else {
            roles
        }
    }

    val effectiveRecentLogs = remember(recentDecisionLogs, logs) {
        if (recentDecisionLogs.isNotEmpty()) recentDecisionLogs else logs
    }
    val todayDateKey = remember(listeningSessions) {
        com.multitts.assigner.data.repo.DecisionHistoryRepository.formatDateKey(System.currentTimeMillis())
    }
    val todayDialogueCount = remember(listeningSessions, todayDateKey) {
        listeningSessions.filter { it.sessionDate == todayDateKey }.sumOf { it.dialogueCount }
    }
    val driverReady = when (settings.downstreamMode) {
        DownstreamMode.HTTP_FORWARDER -> probe?.forwarderOnline == true
        DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH,
        DownstreamMode.DIRECT_ANDROID_TTS,
        DownstreamMode.ANCHOR_COMPAT ->
            probe?.systemMultiTtsInstalled == true || probe?.forwarderOnline == true || onlineVoiceCount > 0
    }
    val step1Ready = activeBook != null || roles.isNotEmpty()
    val step2Ready = driverReady && settings.legadoImportedOnce
    val step3Ready = settings.auditionVerifiedOnce
    val showGuide = !settings.onboardingDismissed && !(step1Ready && step2Ready && step3Ready)

    val runtimeStr = if (isRunning && startedAtMs != null) {
        formatDuration((nowMs - startedAtMs!!).coerceAtLeast(0L))
    } else {
        "00:00:00"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 顶部标题栏 + 真声试听 / 引导快捷圆钮
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "听书代理",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                Text(
                    text = statusMsg,
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = palette.card,
                    shadowElevation = if (palette.isDark) 0.dp else 1.dp,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (showGuide) viewModel.dismissOnboarding() else viewModel.resetOnboarding()
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.HelpOutline,
                            contentDescription = "新手引导",
                            tint = palette.textPrimary,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }
        }

        // 紧凑型「后台保活与权限」入口栏（电池优化、通知保活、阻止休眠）；全部激活后自动隐藏，权限被回收时自动重现
        if (!keepAliveReady) {
            BentoCard(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                onClick = { showKeepAliveDialog = true }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.NotificationsActive,
                            contentDescription = "后台保活",
                            tint = Color(0xFFE67E22),
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "后台保活与权限",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                BentoMiniTag(
                                    "待配置防杀",
                                    Color(0xFFFFF3E0),
                                    Color(0xFFE67E22)
                                )
                            }
                            Text(
                                text = buildString {
                                    append(if (hasNotificationPermission && settings.notificationKeepAlive) "通知保活已开" else "通知栏未开启")
                                    append(" · ")
                                    append(if (isIgnoringBatteryOpt) "电池无限制" else "电池优化未关")
                                    if (settings.preventCpuSleep) append(" · 防休眠已开")
                                },
                                fontSize = 11.sp,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = "配置保活权限",
                        tint = palette.textSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        // 当前听书卡片（与书库直通 + 外部 roles.zip 导入）
        BentoCard(contentPadding = PaddingValues(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("当前听书", fontSize = 12.sp, color = palette.textSecondary)
                        if (activeBook != null) {
                            BentoMiniTag("书库直通", palette.statusGreenBg, palette.statusGreen)
                        } else {
                            BentoMiniTag("智能兜底", palette.accentSoft, palette.accent)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = activeBook?.title ?: "未指定书籍（自动识别新角色）",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (activeBook != null) {
                            "${activeBook.roleCount} 个角色 · 已配音 ${activeBook.assignedCount} · 阅读 MD3 优先同名匹配"
                        } else {
                            "在「书库」或「阅读」分析书籍后设为当前听书，或导入外部 roles.zip"
                        },
                        fontSize = 11.sp,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton(
                        onClick = { if (books.isEmpty()) onGoBooksTab() else showBookPicker = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.SwapHoriz, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(if (books.isEmpty()) "去书库" else "切书", fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = { importRolesLauncher.launch(arrayOf("*/*")) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("导zip", fontSize = 11.sp)
                    }
                }
            }
            if (settings.preloadChapterCount > 0) {
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = palette.border, thickness = 0.6.dp)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val chapterLabel = preloadStats.activeChapterTitle.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    Text(
                        text = "预读${preloadStats.targetChapters}章：已缓存 ${preloadStats.cachedCount} 段 (${String.format("%.1f", preloadStats.cachedMb)}MB)$chapterLabel",
                        fontSize = 11.sp,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    val hitTotal = preloadStats.hitCount + preloadStats.missCount
                    val rateLabel = if (hitTotal > 0L) "命中 ${preloadStats.hitRatePercent}%" else preloadStats.statusText
                    BentoMiniTag(
                        rateLabel,
                        if (preloadStats.hitRatePercent >= 60 || preloadStats.isPrebuilding) palette.statusGreenBg else palette.accentSoft,
                        if (preloadStats.hitRatePercent >= 60 || preloadStats.isPrebuilding) palette.statusGreen else palette.accent
                    )
                }
            }
        }

        // 可折叠“3 步快速启用”新手引导卡
        AnimatedVisibility(visible = showGuide) {
            BentoCard(contentPadding = PaddingValues(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "3 步快速启用",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    TextButton(
                        onClick = { viewModel.dismissOnboarding() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("收起", fontSize = 12.sp, color = palette.textSecondary)
                    }
                }
                Spacer(Modifier.height(6.dp))
                OnboardingStepRow(
                    done = step1Ready,
                    title = "1. 选定书库书籍或导入 roles.zip",
                    actionText = if (books.isNotEmpty()) "切书(${books.size})" else "导入",
                    onAction = {
                        if (books.isNotEmpty()) showBookPicker = true
                        else importRolesLauncher.launch(arrayOf("*/*"))
                    }
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StepIndicatorDot(done = step2Ready)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "2. 导入并在阅读中选中本代理",
                                fontSize = 13.sp,
                                color = palette.textPrimary
                            )
                        }
                        Text(
                            text = "点「导阅读」后，需在阅读 MD3「朗读设置→朗读引擎」手动切换为本应用，并关闭阅读自带多角色",
                            fontSize = 11.sp,
                            color = palette.textSecondary,
                            modifier = Modifier.padding(start = 24.dp, top = 2.dp)
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        MiniActionPill("开MultiTTS") { viewModel.openOriginalMultiTts(context) }
                        MiniActionPill("导阅读") { viewModel.launchLegadoImport(context) }
                    }
                }
                Spacer(Modifier.height(6.dp))
                OnboardingStepRow(
                    done = step3Ready,
                    title = "3. 点试听验证无提示词对话出声",
                    actionText = if (isAuditioning) "停止" else if (step3Ready) "再听" else "试听",
                    onAction = {
                        if (isAuditioning) viewModel.stopAudition() else viewModel.auditionSampleDialogue()
                    }
                )
            }
        }

        // 顶部英雄状态大卡（12 瓣波浪电源大按钮）
        BentoCard(contentPadding = PaddingValues(0.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                palette.card,
                                palette.card,
                                if (isRunning) palette.accentSoft else palette.nestedTile
                            )
                        )
                    )
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("状态", fontSize = 13.sp, color = palette.textSecondary)
                            BentoStatusBadge(
                                text = if (isRunning) "运行中" else "未启动",
                                active = isRunning
                            )
                        }
                        Text(
                            text = activeBookTitle,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            BentoMiniTag("纯离线", palette.nestedTile, palette.textSecondary)
                            BentoMiniTag(
                                if (activeBookRoles.isNotEmpty()) "${activeBookRoles.size} 角色已加载" else "自动识别",
                                palette.accentSoft,
                                palette.accent
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Column {
                                Text("运行时长", fontSize = 11.sp, color = palette.textMuted)
                                Text(runtimeStr, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                            }
                            Column {
                                Text("今日判定对话", fontSize = 11.sp, color = palette.textMuted)
                                Text("$todayDialogueCount 次", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                            }
                        }
                    }

                    Spacer(Modifier.width(8.dp))
                    ScallopedPowerButton(
                        isRunning = isRunning,
                        onClick = { viewModel.toggleService() }
                    )
                }
            }
        }

        // 推理档位三段式切换条：轻量离线 | 智能切换（推荐） | 增强精准
        BentoIconSegmentedBar(
            options = listOf(
                "轻量离线" to Icons.Default.Bolt,
                "智能切换" to Icons.Default.Tune,
                "增强精准" to Icons.Default.AutoAwesome
            ),
            selectedIndex = when (settings.inferenceMode) {
                InferenceMode.LIGHT_ONNX -> 0
                InferenceMode.SMART_HYBRID -> 1
                InferenceMode.ENHANCED_LOCAL_LLM -> 2
            },
            onSelect = { idx ->
                val targetMode = when (idx) {
                    0 -> InferenceMode.LIGHT_ONNX
                    1 -> InferenceMode.SMART_HYBRID
                    else -> InferenceMode.ENHANCED_LOCAL_LLM
                }
                viewModel.switchInferenceMode(targetMode)
                if ((targetMode == InferenceMode.ENHANCED_LOCAL_LLM || targetMode == InferenceMode.SMART_HYBRID) &&
                    settings.ggufModelName.isBlank()
                ) {
                    onOpenLlmSettings()
                }
            }
        )

        // 首页端侧模型状态栏：一眼确认是否已完全卸载 / 暂停 / 正常运行，并提供快捷暂停/恢复/卸载与状态检测入口
        run {
            val (statusLabel, tagBg, tagFg) = when (modelStatus.healthState) {
                ModelHealthState.PAUSED -> Triple("已暂停", Color(0xFFFFF3E0), Color(0xFFE67E22))
                ModelHealthState.LOADED_READY -> Triple("运行中", palette.statusGreenBg, palette.statusGreen)
                ModelHealthState.ERROR -> Triple("加载异常", palette.dangerSoft, palette.danger)
                ModelHealthState.UNLOADED -> Triple("已完全卸载", palette.nestedTile, palette.textSecondary)
            }
            val modelNamePart = settings.ggufModelName.ifBlank { "未导入 GGUF" }
            val subLine = when (modelStatus.healthState) {
                ModelHealthState.PAUSED -> "已锁定暂停 · 不会自动加载 · Native ${mem.nativeModelMb}MB"
                ModelHealthState.ERROR -> modelStatus.lastLoadError ?: "模型加载失败，点击查看详情"
                ModelHealthState.LOADED_READY -> buildString {
                    val loaded = buildList {
                        if (modelStatus.localLlmLoadedInMemory) add(modelNamePart)
                        if (modelStatus.onnxNerLoaded) add("ONNX-NER")
                        if (modelStatus.onnxAttributorLoaded) add("ONNX-归属")
                    }.joinToString(" + ").ifBlank { "端侧引擎" }
                    append("已驻留：").append(loaded).append(" · Native ").append(mem.nativeModelMb).append("MB")
                }
                ModelHealthState.UNLOADED -> {
                    val patchHint = if (ggufInfo?.needsCompatPatch == true) " · 待自动适配" else ""
                    "$modelNamePart$patchHint · 0MB 驻留 · Native ${mem.nativeModelMb}MB"
                }
            }
            BentoCard(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                onClick = onOpenLlmSettings
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(tagFg)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "模型状态",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                BentoMiniTag(statusLabel, tagBg, tagFg)
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = subLine,
                                fontSize = 11.sp,
                                color = if (modelStatus.healthState == ModelHealthState.ERROR) palette.danger else palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (modelStatus.hasAnyModelInMemory) {
                            MiniActionPill("卸载") { viewModel.releaseLoadedModels() }
                        }
                        MiniActionPill(if (modelStatus.isPaused) "恢复" else "暂停") {
                            viewModel.toggleModelsPaused()
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "模型检测页",
                            tint = palette.textMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // 2×2 紧凑 Bento 卡片网格
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            BentoCard(
                modifier = Modifier.weight(1f),
                onClick = onOpenRolesTab,
                contentPadding = PaddingValues(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                        Text("代理角色表", fontSize = 13.sp, color = palette.textSecondary)
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (activeBookRoles.isEmpty()) "未装载角色" else activeBookTitle,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (activeBookRoles.isEmpty()) "可从书库选取或导zip" else "当前 ${activeBookRoles.size} 角色 · 共 ${roles.size}",
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(10.dp))
                FilledTonalButton(
                    onClick = onOpenRolesTab,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text("查看/纠偏", fontSize = 11.sp)
                }
            }

            BentoCard(
                modifier = Modifier.weight(1f),
                onClick = onOpenLlmSettings,
                contentPadding = PaddingValues(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Default.Memory, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                        Text("内存信息", fontSize = 13.sp, color = palette.textSecondary)
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "${mem.totalMb}",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Text("MB", fontSize = 12.sp, color = palette.textSecondary, modifier = Modifier.padding(bottom = 3.dp))
                }
                Spacer(Modifier.height(6.dp))
                BentoMemoryProgressBar(
                    appMb = mem.appJvmMb,
                    modelMb = mem.nativeModelMb,
                    budgetMb = mem.budgetMb
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            BentoCard(
                modifier = Modifier.weight(1f),
                onClick = { viewModel.launchLegadoImport(context) },
                contentPadding = PaddingValues(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Default.MenuBook, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                        Text("阅读接入", fontSize = 13.sp, color = palette.textSecondary)
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (settings.legadoImportedOnce) palette.statusGreen else palette.amber)
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "legado-MD3",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                Text(
                    text = if (settings.legadoImportedOnce) "已导入 · 点此重新导入" else "点击一键导入阅读",
                    fontSize = 12.sp,
                    color = palette.accent
                )
            }

            val (driverTitle, driverSubtitle) = when (settings.downstreamMode) {
                DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH -> {
                    when {
                        probe?.systemMultiTtsInstalled == true && onlineVoiceCount > 0 ->
                            "<<标注>> + 在线混播" to "离线整段直通 + ${onlineVoiceCount}在线直连"
                        probe?.systemMultiTtsInstalled == true ->
                            "MultiTTS <<标注>>" to "整段直通切音 · 点此自检"
                        onlineVoiceCount > 0 ->
                            "仅在线引擎直连" to "已加载 $onlineVoiceCount 个在线发音人"
                        else ->
                            "未装 MultiTTS" to "请装原版或导在线包"
                    }
                }
                DownstreamMode.DIRECT_ANDROID_TTS -> {
                    if (probe?.systemMultiTtsInstalled == true) {
                        val sub = if ((probe?.androidTtsVoiceCount ?: 0) > 0) {
                            "逐句切音 (${probe?.androidTtsVoiceCount}音色)"
                        } else {
                            "直控 MultiTTS 切音"
                        }
                        "直控 MultiTTS" to sub
                    } else {
                        "未装 MultiTTS" to "请安装原版 MultiTTS"
                    }
                }
                DownstreamMode.HTTP_FORWARDER -> {
                    if (probe?.forwarderOnline == true) {
                        "转发服务已连" to "HTTP 8774 通道 · 点此设置"
                    } else {
                        "待连接转发" to "建议改用直控 MultiTTS"
                    }
                }
                DownstreamMode.ANCHOR_COMPAT -> {
                    if (probe?.systemMultiTtsInstalled == true) {
                        "锚点兼容模式" to "零宽锚点切音 · 点此设置"
                    } else {
                        "未装 MultiTTS" to "请安装原版 MultiTTS"
                    }
                }
            }
            BentoCard(
                modifier = Modifier.weight(1f),
                onClick = onOpenAdvanced,
                contentPadding = PaddingValues(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Default.RecordVoiceOver, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                        Text("语音驱动", fontSize = 13.sp, color = palette.textSecondary)
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (driverReady) palette.statusGreen else palette.amber)
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = driverTitle,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                Text(
                    text = driverSubtitle,
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 对话判定记录（保持原格式预览最近 3 条全部对话；点击条目进本次二级菜单，点右上角胶囊进一级听书记录）
        BentoCard(contentPadding = PaddingValues(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "对话判定记录",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = palette.accentSoft,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onOpenDecisions)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = "历次听书记录",
                            tint = palette.accent,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "听书记录",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accent
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            // 实时链路诊断条
            val diagBg = when {
                diagnostics.serverError != null || diagnostics.lastError != null -> palette.dangerSoft
                diagnostics.totalRequests > 0L -> palette.statusGreenBg
                else -> palette.nestedTile
            }
            val diagTextColor = when {
                diagnostics.serverError != null || diagnostics.lastError != null -> palette.danger
                diagnostics.totalRequests > 0L -> palette.statusGreen
                else -> palette.textSecondary
            }
            val diagText = when {
                diagnostics.serverError != null -> "服务异常：${diagnostics.serverError}"
                diagnostics.lastError != null -> "请求异常：${diagnostics.lastError}"
                diagnostics.totalRequests == 0L ->
                    "已收请求 0 次 · 若听书无记录，请在阅读 MD3「朗读设置→朗读引擎」选中本代理"
                else -> {
                    val sfxInfo = if (diagnostics.lastSoundEffects.isNotBlank()) {
                        " · 音效：${diagnostics.lastSoundEffects}"
                    } else if (diagnostics.soundEffectHits > 0L) {
                        " · 音效 ${diagnostics.soundEffectHits} 次"
                    } else ""
                    "已收 ${diagnostics.totalRequests} 次 (${diagnostics.lastChannel}) · 切音命中 ${diagnostics.voiceSwitchHits} / 回落 ${diagnostics.voiceSwitchFallbacks}$sfxInfo"
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(diagBg)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = diagText,
                    fontSize = 11.sp,
                    color = diagTextColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(10.dp))

            val previewItems = effectiveRecentLogs.take(3)
            val fallbackSessionId = listeningSessions.firstOrNull()?.id
            if (previewItems.isEmpty()) {
                Text(
                    text = "开启电源并在阅读里听书，所有对话判定（含 xxx道 与无提示词对白）都会记录在这里，点一下即可纠偏。",
                    fontSize = 12.sp,
                    color = palette.textSecondary
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    previewItems.forEach { item ->
                        val targetSessionId = item.sessionId.takeIf { it > 0L } ?: fallbackSessionId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.nestedTile)
                                .clickable { onOpenSessionDetail(targetSessionId) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            BentoMiniTag(item.speakerName, palette.accentSoft, palette.accent)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "「${item.utteranceText}」",
                                    fontSize = 13.sp,
                                    color = palette.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.reason,
                                    fontSize = 11.sp,
                                    color = if (item.isManuallyCorrected) palette.statusGreen else palette.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }

    if (showBookPicker) {
        AlertDialog(
            onDismissRequest = { showBookPicker = false },
            title = { Text("选择当前听书书籍") },
            text = {
                if (books.isEmpty()) {
                    Text("书库暂无书籍，请先在「书库」或「阅读」导入书籍。", color = palette.textSecondary, fontSize = 13.sp)
                } else {
                    LazyColumn(
                        modifier = Modifier.height(280.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(books, key = { it.id }) { b ->
                            val isSelected = b.id == activeBook?.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (isSelected) palette.accentSoft else palette.nestedTile)
                                    .clickable {
                                        viewModel.setActiveListeningBook(b.id)
                                        showBookPicker = false
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(b.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${b.roleCount} 角色 · 已配 ${b.assignedCount} · ${b.format}", fontSize = 11.sp, color = palette.textSecondary)
                                }
                                if (isSelected) {
                                    BentoMiniTag("听书中", palette.statusGreenBg, palette.statusGreen)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBookPicker = false }) { Text("关闭") }
            }
        )
    }

    if (showKeepAliveDialog) {
        AlertDialog(
            onDismissRequest = { showKeepAliveDialog = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    text = "后台保活与系统权限",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // 1. 电池优化
                    KeepAliveToggleRow(
                        icon = Icons.Default.BatteryChargingFull,
                        title = "电池优化",
                        subtitle = if (isIgnoringBatteryOpt) {
                            "已关闭电池优化（后台无限制）"
                        } else {
                            "建议关闭电池优化，防止听书或跑小模型时被系统杀后台"
                        },
                        checked = isIgnoringBatteryOpt,
                        onCheckedChange = {
                            openBatteryOptimizationSettings(context)
                        }
                    )

                    HorizontalDivider(color = palette.border)

                    // 2. 听书期间通知保活
                    KeepAliveToggleRow(
                        icon = Icons.Default.NotificationsActive,
                        title = "听书通知栏保活（按需）",
                        subtitle = if (hasNotificationPermission) {
                            "仅在开启听书代理/扫描/预标注时展示通知，未开代理自动休眠零耗电"
                        } else {
                            "需授予系统通知权限才能在听书期间显示前台防杀通知"
                        },
                        checked = hasNotificationPermission && settings.notificationKeepAlive,
                        onCheckedChange = { wantEnable ->
                            if (wantEnable) {
                                if (!hasNotificationPermission) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        openAppNotificationSettings(context)
                                    }
                                } else {
                                    viewModel.setNotificationKeepAlive(true)
                                }
                            } else {
                                viewModel.setNotificationKeepAlive(false)
                            }
                        }
                    )

                    HorizontalDivider(color = palette.border)

                    // 3. 听书动态防休眠
                    KeepAliveToggleRow(
                        icon = Icons.Default.BedtimeOff,
                        title = "听书动态防休眠",
                        subtitle = "仅在收到真实听书请求期间动态持锁，无请求 5 分钟后自动释放唤醒锁与模型",
                        checked = settings.preventCpuSleep,
                        onCheckedChange = { enabled ->
                            viewModel.setPreventCpuSleep(enabled)
                        }
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { openAppNotificationSettings(context) }) {
                    Text("系统通知设置", color = palette.textSecondary)
                }
            },
            confirmButton = {
                TextButton(onClick = { showKeepAliveDialog = false }) {
                    Text("完成", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

@Composable
private fun KeepAliveToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val palette = LocalBentoPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = title,
            tint = if (checked) palette.accent else palette.textSecondary,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = palette.textSecondary
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = palette.accent
            )
        )
    }
}

private fun checkNotificationGranted(context: Context): Boolean {
    val runtimeOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    return runtimeOk && NotificationManagerCompat.from(context).areNotificationsEnabled()
}

private fun checkBatteryOptIgnored(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

@SuppressLint("BatteryLife")
private fun openBatteryOptimizationSettings(context: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:${context.packageName}")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val ok = runCatching { context.startActivity(direct); true }.getOrDefault(false)
    if (!ok) {
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }
}

private fun openAppNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
    if (!ok) {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }
}

@Composable
private fun OnboardingStepRow(
    done: Boolean,
    title: String,
    actionText: String,
    onAction: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            StepIndicatorDot(done = done)
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 13.sp, color = palette.textPrimary)
        }
        MiniActionPill(actionText, onAction)
    }
}

@Composable
private fun StepIndicatorDot(done: Boolean) {
    val palette = LocalBentoPalette.current
    if (done) {
        Icon(
            imageVector = Icons.Default.CheckCircle,
            contentDescription = "已完成",
            tint = palette.statusGreen,
            modifier = Modifier.size(16.dp)
        )
    } else {
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(CircleShape)
                .background(palette.accentSoft)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .align(Alignment.Center)
                    .clip(CircleShape)
                    .background(palette.accent)
            )
        }
    }
}

@Composable
private fun MiniActionPill(text: String, onClick: () -> Unit) {
    val palette = LocalBentoPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(palette.accentSoft)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = palette.accent)
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return "%02d:%02d:%02d".format(h, m, s)
}
