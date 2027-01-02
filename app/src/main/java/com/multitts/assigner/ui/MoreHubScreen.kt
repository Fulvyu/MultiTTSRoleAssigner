package com.multitts.assigner.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Rule
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.inference.ModelHealthState
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoMenuItemRow
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.components.BentoSwitchRow
import com.multitts.assigner.ui.theme.LocalBentoPalette

/**
 * Tab 4：更多工具与设置中心（合并代理进阶工具与配角/外观设置）。
 */
@Composable
fun MoreHubScreen(
    viewModel: ProxyViewModel,
    appSettings: AppSettings,
    voiceCount: Int = 0,
    onOpenDecisions: () -> Unit,
    onOpenSandbox: () -> Unit,
    onOpenTextRules: () -> Unit,
    onOpenAdFilter: () -> Unit = {},
    onOpenSoundRules: () -> Unit,
    onOpenSoundEffects: () -> Unit,
    onOpenLocalLlm: () -> Unit,
    onOpenAdvanced: () -> Unit,
    onOpenAssignerSettings: () -> Unit,
    onUpdateScanThreadCount: (Int) -> Unit = {},
    onClearAllVoices: () -> Unit = {},
    onExportBackup: () -> Unit = {},
    onImportBackup: () -> Unit = {}
) {
    val context = LocalContext.current
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val mem by viewModel.memoryStats.collectAsState()
    val sessions by viewModel.listeningSessions.collectAsState()
    val readingRules by viewModel.readingRules.collectAsState()
    val soundTriggerRules by viewModel.soundTriggerRules.collectAsState()
    val userSoundEffects by viewModel.userSoundEffects.collectAsState()
    val packAudioAssets by viewModel.packAudioAssets.collectAsState()
    val adCustomRules by viewModel.adCustomRules.collectAsState()
    val adWhitelist by viewModel.adWhitelist.collectAsState()
    val adRecentLogs by viewModel.adRecentLogs.collectAsState()
    val blacklist by viewModel.blacklistWords.collectAsState()
    var showBlacklistDialog by remember { mutableStateOf(false) }
    var showClearVoicesDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "更多",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = palette.textPrimary
        )

        // 全量轻量 JSON 备份与智能合并恢复
        BentoCard {
            Text(
                text = "数据备份与恢复",
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = palette.textPrimary
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "导出音色库 S/A/B/C/D 评级、语速/音调/音量调音、全书库角色分配、黑名单与纠错学习记录（轻量 JSON，不含正文）。换机导入时未装语音将自动标为 [未导入Multitts]。",
                fontSize = 12.sp,
                color = palette.textSecondary
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onExportBackup,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("导出备份", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = onImportBackup,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("导入备份", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }
        }

        val enabledReadingRules = remember(readingRules) { readingRules.count { it.activate } }
        val totalSoundEffects = userSoundEffects.size + packAudioAssets.size

        BentoCard(contentPadding = PaddingValues(0.dp)) {
            BentoMenuItemRow(
                icon = Icons.Default.FilterAlt,
                iconTint = palette.accent,
                iconBg = palette.accentSoft,
                title = "广告与非正文过滤",
                subtitle = if (!settings.enableAdAndNoiseFilter) {
                    "已关闭 · 支持跳过盗版网址、作者求票与标题感谢后缀"
                } else {
                    "已开启 · 自定义 ${adCustomRules.size} · 白名单 ${adWhitelist.size} · 最近拦截 ${adRecentLogs.size} 条"
                },
                onClick = onOpenAdFilter
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.RecordVoiceOver,
                iconTint = palette.accent,
                iconBg = palette.accentSoft,
                title = "朗读修正与多音词规则",
                subtitle = if (readingRules.isEmpty()) {
                    "暂未导入规则 · 支持多音词/时间日期/自定义纠偏与细则编辑"
                } else {
                    "共 ${readingRules.size} 条细则 · 已启用 $enabledReadingRules 条（点击查看与修改）"
                },
                onClick = onOpenSoundRules
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.GraphicEq,
                iconTint = palette.statusGreen,
                iconBg = palette.statusGreenBg,
                title = "音效库",
                subtitle = if (totalSoundEffects == 0 && soundTriggerRules.isEmpty()) {
                    "暂无音效 · 可导入音频、音效包与触发规则"
                } else {
                    "音频 $totalSoundEffects 个 · 触发规则 ${soundTriggerRules.size} 条 · ${if (settings.enableSoundEffects) "已开启" else "已关闭"}"
                },
                onClick = onOpenSoundEffects
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            val totalSessionDialogues = remember(sessions) { sessions.sumOf { it.dialogueCount } }
            val totalSessionCorrections = remember(sessions) { sessions.sumOf { it.manualCorrectionCount } }
            BentoMenuItemRow(
                icon = Icons.Default.Psychology,
                iconTint = palette.accent,
                iconBg = palette.accentSoft,
                title = "对话判定记录与角色纠偏",
                subtitle = if (sessions.isEmpty()) {
                    "按日期与书名记录全部对话判定（含 xxx道）· 纠偏实时同步书库"
                } else {
                    "共 ${sessions.size} 次听书 · 判定 $totalSessionDialogues 次 · 人工修正 $totalSessionCorrections 次"
                },
                onClick = onOpenDecisions
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.Science,
                iconTint = palette.statusGreen,
                iconBg = palette.statusGreenBg,
                title = "真声试听与疑难试测台",
                subtitle = "粘贴任意小说片段现场试听多角色切换效果",
                onClick = onOpenSandbox
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.Rule,
                iconTint = palette.accent,
                iconBg = palette.accentSoft,
                title = "特殊文体识别规则",
                subtitle = "第一人称“我”、系统面板、心理独白与转述隔离",
                onClick = onOpenTextRules
            )
        }

        // 后台扫描资源占用控制（可调推理线程数）
        BentoCard {
            val threadOptions = listOf(1, 2, 4)
            val currentThreads = if (appSettings.scanThreadCount in threadOptions) appSettings.scanThreadCount else 1
            Text(
                text = "全书后台扫描线程数",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = palette.textPrimary
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "扫描默认以低优先级在后台运行并显示通知栏进度；设为 1 线程可大幅降低 CPU 与内存占用，切出用其他软件不卡顿。",
                fontSize = 12.sp,
                color = palette.textSecondary
            )
            Spacer(Modifier.height(10.dp))
            BentoSegmentedBar(
                items = threadOptions,
                selected = currentThreads,
                labelProvider = { t ->
                    when (t) {
                        1 -> "1 线程 (低占)"
                        2 -> "2 线程 (均衡)"
                        else -> "4 线程 (高速)"
                    }
                },
                onSelect = { t -> onUpdateScanThreadCount(t) }
            )
        }

        // 听书音频预加载章节数（0 ~ 5 章可调，默认 2 章）
        BentoCard {
            val preloadOptions = listOf(0, 1, 2, 3, 4, 5)
            val currentPreload = settings.preloadChapterCount.coerceIn(0, 5)
            Text(
                text = "听书音频预加载章节数",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = palette.textPrimary
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = when (currentPreload) {
                    0 -> "已关闭音频预加载（仅实时合成当前句，内存占用最低）"
                    1 -> "提前预加载当前章剩余段落（热内存+本地磁盘二级缓存，实时听书优先抢占）"
                    else -> "提前预加载当前章 + 后续 ${currentPreload - 1} 章（共 $currentPreload 章，热内存+最高250MB磁盘二级缓存，换书/调音自动清理）"
                },
                fontSize = 12.sp,
                color = palette.textSecondary
            )
            Spacer(Modifier.height(10.dp))
            BentoSegmentedBar(
                items = preloadOptions,
                selected = currentPreload,
                labelProvider = { c ->
                    if (c == 0) "关闭" else "${c}章"
                },
                onSelect = { c ->
                    viewModel.updateSettings { it.copy(preloadChapterCount = c) }
                }
            )
        }

        BentoCard(contentPadding = PaddingValues(0.dp)) {
            BentoMenuItemRow(
                icon = Icons.Default.Memory,
                iconTint = palette.amber,
                iconBg = palette.amberSoft,
                title = "增强档端侧大模型 (GGUF)",
                subtitle = "当前内存 ${mem.totalMb}MB · ${if (settings.ggufModelName.isNotBlank()) settings.ggufModelName else "未导入外置模型（含可复制下载链接）"}",
                onClick = onOpenLocalLlm
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.Build,
                iconTint = palette.textSecondary,
                iconBg = palette.nestedTile,
                title = "高级连接与老版兼容",
                subtitle = "默认旁白、语音包导入、端口与系统 TTS 兜底设置",
                onClick = onOpenAdvanced
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.Block,
                iconTint = palette.danger,
                iconBg = palette.dangerSoft,
                title = "全局非人名黑名单",
                subtitle = "已过滤 ${blacklist.size} 个误判词（同时作用于扫描与听书代理）",
                onClick = { showBlacklistDialog = true }
            )
        }

        BentoCard(contentPadding = PaddingValues(0.dp)) {
            BentoMenuItemRow(
                icon = Icons.Default.Tune,
                iconTint = palette.accent,
                iconBg = palette.accentSoft,
                title = "配角策略、音色梯队与外观设置",
                subtitle = "当前主题：${appSettings.themeMode.label} · 区间回收 / 梯队比例 / AI 精修",
                onClick = onOpenAssignerSettings
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.ContentCopy,
                iconTint = palette.statusGreen,
                iconBg = palette.statusGreenBg,
                title = "复制阅读 (legado-MD3) JSON 配置",
                subtitle = "若一键跳转无响应，可手动粘贴到阅读朗读引擎",
                onClick = { viewModel.copyLegadoJsonToClipboard(context) }
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.HelpOutline,
                iconTint = palette.textSecondary,
                iconBg = palette.nestedTile,
                title = "重新显示首页“3 步快速启用”引导",
                subtitle = "随时核对选书、MultiTTS 连通与真声试听状态",
                onClick = { viewModel.resetOnboarding() }
            )
            HorizontalDivider(color = palette.border, thickness = 0.8.dp)
            BentoMenuItemRow(
                icon = Icons.Default.DeleteSweep,
                iconTint = palette.danger,
                iconBg = palette.dangerSoft,
                title = "清空声音（重设纯外部音色库）",
                subtitle = if (voiceCount > 0) {
                    "当前共有 $voiceCount 个音色 · 一键清空后按需重新导入（保留书库）"
                } else {
                    "当前音色库为空（0 个声音）"
                },
                onClick = { showClearVoicesDialog = true }
            )
        }
    }

    if (showClearVoicesDialog) {
        AlertDialog(
            onDismissRequest = { showClearVoicesDialog = false },
            title = { Text("确认清空声音库？") },
            text = {
                Text(
                    "此操作将移除全部已加载的离线/在线音色与引擎配置（当前 $voiceCount 个声音），以便你重新按需从外部语音包或 voice_pool.yaml 导入。\n\n你的书库、章节进度及角色列表不会被删除。",
                    fontSize = 13.sp,
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearVoicesDialog = false
                        onClearAllVoices()
                    }
                ) {
                    Text("确认清空", color = palette.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearVoicesDialog = false }) { Text("取消") }
            }
        )
    }

    if (showBlacklistDialog) {
        AlertDialog(
            onDismissRequest = { showBlacklistDialog = false },
            title = { Text("全局非人名黑名单") },
            text = {
                if (blacklist.isEmpty()) {
                    Text("暂无黑名单词。在「疑难判定」里把误判词拉黑后会显示在此。", fontSize = 13.sp, color = palette.textSecondary)
                } else {
                    LazyColumn(
                        modifier = Modifier.height(240.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(blacklist, key = { it }) { word ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.nestedTile)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(word, fontSize = 14.sp, color = palette.textPrimary)
                                TextButton(onClick = { viewModel.removeBlacklistWord(word) }) {
                                    Text("移除", fontSize = 12.sp, color = palette.danger)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBlacklistDialog = false }) { Text("关闭") }
            }
        )
    }
}

/** 二级页：特殊文体识别规则 */
@Composable
fun TextRulesSubScreen(
    viewModel: ProxyViewModel,
    onBack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    BentoSubPageScaffold(title = "特殊文体识别规则", onBack = onBack) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                BentoSwitchRow(
                    title = "第一人称“我”专属主角音色",
                    subtitle = "开启后把主角“我”的对话与旁白音色区分开",
                    checked = settings.enableFirstPersonProtagonist,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableFirstPersonProtagonist = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = palette.border)
                BentoSwitchRow(
                    title = "系统提示 / 属性面板音色",
                    subtitle = "自动识别【叮！…】、[系统提示] 等框体提示",
                    checked = settings.enableSystemVoice,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableSystemVoice = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = palette.border)
                BentoSwitchRow(
                    title = "心理独白归属对应角色",
                    subtitle = "把段外‘…’、（…）心理活动判给当前焦点角色",
                    checked = settings.enableThoughtAttribution,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableThoughtAttribution = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = palette.border)
                BentoSwitchRow(
                    title = "对话内嵌转述隔离",
                    subtitle = "防止“张三说：‘李四……’”被内嵌的李四抢麦",
                    checked = settings.enableNestedQuoteIsolation,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableNestedQuoteIsolation = v) } }
                )
            }
        }
    }
}

/** 二级页：增强档端侧大模型 (GGUF) 管理与实时状态检测中心 */
@Composable
fun LocalLlmSubScreen(
    viewModel: ProxyViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val ggufInfo by viewModel.ggufInfo.collectAsState()
    val mem by viewModel.memoryStats.collectAsState()
    val modelStatus by viewModel.modelRuntimeStatus.collectAsState()
    val selfTestResult by viewModel.selfTestResult.collectAsState()
    val isTesting by viewModel.isRunningSelfTest.collectAsState()
    val opProgress by viewModel.ggufOperationProgress.collectAsState()
    var showRemoveConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.inspectImportedGgufAsync()
            viewModel.syncForegroundSnapshot()
        }
    }

    val importGgufLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importGgufModel(uri)
    }

    val hasImportedGguf = settings.ggufModelPath.isNotBlank() && settings.ggufModelName.isNotBlank()
    val (badgeLabel, badgeBg, badgeFg) = when (modelStatus.healthState) {
        ModelHealthState.PAUSED -> Triple("已手动暂停", Color(0xFFFFF3E0), Color(0xFFE67E22))
        ModelHealthState.LOADED_READY -> Triple("已驻留内存", palette.statusGreenBg, palette.statusGreen)
        ModelHealthState.ERROR -> Triple("加载异常", palette.dangerSoft, palette.danger)
        ModelHealthState.UNLOADED -> Triple("已完全卸载 (0MB)", palette.nestedTile, palette.textSecondary)
    }

    BentoSubPageScaffold(title = "端侧模型管理与状态检测", onBack = onBack) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 卡片 1：实时状态检测与三动作控制（暂停模型 / 卸载内存 / 移除模型文件）
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(badgeFg)
                        )
                        Text("实时运行与卸载状态", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                    }
                    BentoMiniTag(badgeLabel, badgeBg, badgeFg)
                }
                Spacer(Modifier.height(10.dp))

                ModelStatusDetailRow(
                    label = "ONNX 人名识别 (NER)",
                    value = if (modelStatus.onnxNerLoaded) "已加载驻留" else "已卸载 (0MB)",
                    active = modelStatus.onnxNerLoaded
                )
                ModelStatusDetailRow(
                    label = "ONNX 对白归属分类器",
                    value = if (modelStatus.onnxAttributorLoaded) "已加载驻留" else "已卸载 (0MB)",
                    active = modelStatus.onnxAttributorLoaded
                )
                ModelStatusDetailRow(
                    label = "端侧大模型 (GGUF)",
                    value = when {
                        modelStatus.localLlmLoadedInMemory -> "已加载驻留内存"
                        modelStatus.isPaused -> "已暂停（禁止自动重载）"
                        hasImportedGguf -> "已导入未加载 (0MB)"
                        else -> "未导入"
                    },
                    active = modelStatus.localLlmLoadedInMemory
                )
                ModelStatusDetailRow(
                    label = "原生内存 / 应用总内存",
                    value = "Native ${mem.nativeModelMb} MB / 总计 ${mem.totalMb} MB",
                    active = modelStatus.hasAnyModelInMemory
                )

                if (modelStatus.lastActionNote.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.nestedTile)
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = modelStatus.lastActionNote,
                            fontSize = 12.sp,
                            color = palette.textSecondary
                        )
                    }
                }

                if (!modelStatus.lastLoadError.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.dangerSoft)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = palette.danger,
                            modifier = Modifier.size(16.dp).padding(top = 1.dp)
                        )
                        Text(
                            text = "最近异常：${modelStatus.lastLoadError}",
                            fontSize = 12.sp,
                            color = palette.danger
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { viewModel.toggleModelsPaused() },
                        enabled = !isTesting && opProgress == null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = if (modelStatus.isPaused) Icons.Default.PlayCircle else Icons.Default.PauseCircle,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(if (modelStatus.isPaused) "恢复模型" else "暂停模型", fontSize = 13.sp)
                    }
                    OutlinedButton(
                        onClick = { viewModel.releaseLoadedModels() },
                        enabled = !isTesting && opProgress == null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteSweep,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("卸载内存", fontSize = 13.sp)
                    }
                }
                if (hasImportedGguf) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { showRemoveConfirm = true },
                        enabled = !isTesting && opProgress == null,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.danger)
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteForever,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("移除已导入模型文件（释放 ${settings.ggufModelSizeMb} MB 存储）", fontSize = 13.sp)
                    }
                }
            }

            // 卡片 2：模型兼容性检测与一键实测推理
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("模型可用性检测与一键实测", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (hasImportedGguf) {
                        "当前模型：${settings.ggufModelName} (${settings.ggufModelSizeMb} MB)"
                    } else {
                        "尚未导入本地 .gguf 模型（已内置 arm64 llama.cpp 推理引擎，导入即可离线直跑）"
                    },
                    fontSize = 12.sp,
                    color = palette.textSecondary
                )
                ggufInfo?.let { info ->
                    Spacer(Modifier.height(6.dp))
                    if (info.compatSummary.isNotBlank()) {
                        Text(
                            text = info.compatSummary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (!info.isValid) palette.danger else if (info.needsCompatPatch) Color(0xFFE67E22) else palette.statusGreen
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(info.advice, fontSize = 11.sp, color = palette.textSecondary)
                }

                if (opProgress != null) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(4.dp))
                    Text(opProgress.orEmpty(), fontSize = 12.sp, color = palette.accent)
                }

                selfTestResult?.let { test ->
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (test.ok) palette.statusGreenBg else palette.dangerSoft)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = if (test.ok) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = if (test.ok) palette.statusGreen else palette.danger,
                            modifier = Modifier.size(16.dp).padding(top = 1.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (test.ok) {
                                    "实测通过 · 加载 ${test.loadMs}ms · 推理 ${test.inferMs}ms"
                                } else {
                                    "实测失败 · ${test.errorDetail ?: "模型未能返回有效结果"}"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (test.ok) palette.statusGreen else palette.danger
                            )
                            if (test.ok && test.rawOutput.isNotBlank()) {
                                Text(
                                    text = "对白归属样测结果：${test.rawOutput}",
                                    fontSize = 11.sp,
                                    color = palette.textSecondary
                                )
                            }
                            if (test.compatMessage.isNotBlank()) {
                                Text(
                                    text = test.compatMessage,
                                    fontSize = 11.sp,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { viewModel.runLlmDiagnosticSelfTest() },
                    enabled = !isTesting && opProgress == null && (hasImportedGguf || settings.localLlmEndpoint.isNotBlank()),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = when {
                            isTesting -> "正在检测与实测推理..."
                            modelStatus.isPaused -> "恢复并一键实测推理"
                            ggufInfo?.needsCompatPatch == true -> "自动适配兼容格式并实测"
                            else -> "一键检测并实测推理"
                        },
                        fontSize = 13.sp
                    )
                }
            }

            // 卡片 3：导入新模型与推理参数配置
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("导入模型与参数配置", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "支持 0.5B~4B GGUF 模型；导入新版 Qwen3.5 融合权重时将自动无损转换适配内置引擎。",
                    fontSize = 12.sp,
                    color = palette.textSecondary
                )
                Spacer(Modifier.height(10.dp))
                FilledTonalButton(
                    onClick = { importGgufLauncher.launch(arrayOf("*/*")) },
                    enabled = !isTesting && opProgress == null,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("导入本地 .gguf 模型（支持 0.5B~4B，推荐 Qwen3.5-2B/4B）")
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = settings.localLlmEndpoint,
                    onValueChange = { v -> viewModel.updateSettings { it.copy(localLlmEndpoint = v) } },
                    label = { Text("本机离线推理地址（兜底 llama-server）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = palette.border)
                Spacer(Modifier.height(10.dp))

                // 实时听书推理超时（秒，0.3 ~ 120s，热生效不重载模型）
                LocalLlmTimeoutEditorBlock(
                    title = "实时听书推理超时（秒）",
                    subtitle = "覆盖智能协同与纯端侧实时对白归属、噪音复核（0.3 ~ 120 秒）；调大时自动放宽本地代理连接等待",
                    currentMs = settings.localLlmTimeoutMs,
                    minSec = 0.3,
                    maxSec = 120.0,
                    allowDecimal = true,
                    presetsSec = listOf(1.0, 2.0, 5.0, 15.0, 30.0),
                    onCommitMs = { newRealtimeMs ->
                        viewModel.updateLocalLlmTimeouts(
                            realtimeMs = newRealtimeMs,
                            offlineMs = settings.localLlmOfflineTimeoutMs
                        )
                    }
                )

                Spacer(Modifier.height(12.dp))

                // 离线与后台任务单次推理超时（秒，5 ~ 600s，热生效不重载模型）
                LocalLlmTimeoutEditorBlock(
                    title = "离线与后台推理超时（秒）",
                    subtitle = "覆盖章节后台预读、全书剧本预标注、人物复核与一键实测（5 ~ 600 秒）",
                    currentMs = settings.localLlmOfflineTimeoutMs,
                    minSec = 5.0,
                    maxSec = 600.0,
                    allowDecimal = false,
                    presetsSec = listOf(15.0, 30.0, 60.0, 120.0, 300.0),
                    onCommitMs = { newOfflineMs ->
                        viewModel.updateLocalLlmTimeouts(
                            realtimeMs = settings.localLlmTimeoutMs,
                            offlineMs = newOfflineMs
                        )
                    }
                )

                Spacer(Modifier.height(6.dp))
                Text(
                    text = "提示：修改超时即时热生效，不会重新加载已驻留内存的 GGUF 模型。",
                    fontSize = 11.sp,
                    color = palette.textSecondary
                )
            }

            // 推荐端侧本地模型下载链接（灰色小字，可自由选中且点击一键复制）
            RecommendedGgufLinksBlock(
                compact = false,
                onCopyUrl = { url, title ->
                    viewModel.copyTextToClipboard(
                        context = context,
                        label = "gguf_download_url",
                        text = url,
                        toast = "已复制 $title 下载链接"
                    )
                }
            )
        }
    }

    if (showRemoveConfirm) {
        AlertDialog(
            onDismissRequest = { showRemoveConfirm = false },
            title = { Text("确认移除已导入的模型文件？") },
            text = {
                Text(
                    "将立即卸载内存中的模型句柄，并从应用私有目录永久删除「${settings.ggufModelName}」（释放约 ${settings.ggufModelSizeMb} MB 存储空间）。你保存在外部存储的原始文件不受影响。",
                    fontSize = 13.sp,
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRemoveConfirm = false
                        viewModel.removeImportedGgufModel()
                    }
                ) {
                    Text("确认移除", color = palette.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun LocalLlmTimeoutEditorBlock(
    title: String,
    subtitle: String,
    currentMs: Long,
    minSec: Double,
    maxSec: Double,
    allowDecimal: Boolean,
    presetsSec: List<Double>,
    onCommitMs: (Long) -> Unit
) {
    val palette = LocalBentoPalette.current
    fun formatSec(ms: Long): String {
        val sec = ms / 1000.0
        return if (kotlin.math.abs(sec - kotlin.math.round(sec)) < 0.005) {
            kotlin.math.round(sec).toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", sec)
        }
    }

    var draftText by remember(currentMs) { mutableStateOf(formatSec(currentMs)) }
    val parsedSec = draftText.trim().toDoubleOrNull()
    val isValidDraft = parsedSec != null && parsedSec in minSec..maxSec
    val currentDisplay = formatSec(currentMs)
    val isDirty = draftText.trim() != currentDisplay

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
            BentoMiniTag("当前 ${currentDisplay}s", palette.accentSoft, palette.accent)
        }
        Text(subtitle, fontSize = 11.5.sp, color = palette.textSecondary)

        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(presetsSec) { sec ->
                val targetMs = kotlin.math.round(sec * 1000.0).toLong()
                val selected = kotlin.math.abs(currentMs - targetMs) <= 50L
                val label = if (kotlin.math.abs(sec - kotlin.math.round(sec)) < 0.01) {
                    "${sec.toInt()}秒"
                } else {
                    "${sec}秒"
                }
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            draftText = formatSec(targetMs)
                            onCommitMs(targetMs)
                        },
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) palette.accent else palette.nestedTile,
                    border = if (selected) null else BorderStroke(1.dp, palette.border)
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) Color.White else palette.textSecondary
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = draftText,
                onValueChange = { raw ->
                    val filtered = raw.filter { ch -> ch.isDigit() || (allowDecimal && ch == '.') }
                    if (filtered.count { it == '.' } <= 1 && filtered.length <= 7) {
                        draftText = filtered
                    }
                },
                label = {
                    val minStr = if (allowDecimal) "$minSec" else "${minSec.toInt()}"
                    Text("自定义秒数 ($minStr ~ ${maxSec.toInt()})")
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (allowDecimal) KeyboardType.Decimal else KeyboardType.Number
                ),
                isError = draftText.isNotBlank() && !isValidDraft,
                modifier = Modifier.weight(1f)
            )
            FilledTonalButton(
                enabled = isValidDraft && isDirty,
                onClick = {
                    val v = parsedSec ?: return@FilledTonalButton
                    val clampedMs = kotlin.math.round(v.coerceIn(minSec, maxSec) * 1000.0).toLong()
                    draftText = formatSec(clampedMs)
                    onCommitMs(clampedMs)
                },
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("应用", fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun ModelStatusDetailRow(
    label: String,
    value: String,
    active: Boolean
) {
    val palette = LocalBentoPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 12.sp, color = palette.textSecondary)
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) palette.statusGreen else palette.textPrimary
        )
    }
}

/**
 * 疑难问题增强本地 GGUF 模型下载链接提示区（灰色小字，支持长按选中与点击一键复制）。
 */
@Composable
fun RecommendedGgufLinksBlock(
    compact: Boolean = false,
    onCopyUrl: (url: String, title: String) -> Unit,
    onOpenModelSettings: (() -> Unit)? = null
) {
    val palette = LocalBentoPalette.current
    val mutedColor = palette.textSecondary.copy(alpha = 0.85f)

    SelectionContainer {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "疑难对话增强模型下载链接（点击链接即可复制，下载后导入 .gguf）：",
                    fontSize = 11.sp,
                    color = palette.textMuted,
                    modifier = Modifier.weight(1f)
                )
                if (onOpenModelSettings != null) {
                    Text(
                        text = "配置模型 >",
                        fontSize = 11.sp,
                        color = palette.accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onOpenModelSettings)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            ProxyViewModel.RECOMMENDED_GGUF_MODELS.forEach { model ->
                Text(
                    text = "${model.title}（${model.spec}）",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = mutedColor
                )
                CopyableGrayLinkRow(
                    tag = "镜像",
                    url = model.mirrorUrl,
                    onClick = { onCopyUrl(model.mirrorUrl, "${model.title} 国内镜像") }
                )
                if (!compact) {
                    CopyableGrayLinkRow(
                        tag = "官方",
                        url = model.officialUrl,
                        onClick = { onCopyUrl(model.officialUrl, "${model.title} 官方") }
                    )
                }
            }
        }
    }
}

@Composable
private fun CopyableGrayLinkRow(
    tag: String,
    url: String,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$tag：$url",
            fontSize = 10.sp,
            color = palette.textMuted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(6.dp))
        IconButton(
            onClick = onClick,
            modifier = Modifier.size(22.dp)
        ) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = "复制链接",
                tint = palette.textMuted,
                modifier = Modifier.size(13.dp)
            )
        }
    }
}

/** 二级页：高级连接与老版兼容 */
@Composable
fun AdvancedSubScreen(
    viewModel: ProxyViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val appSettings by viewModel.appSettings.collectAsState()
    val voiceDisplayOptions = appSettings.voiceDisplayOptions
    val voices by viewModel.voices.collectAsState()
    val probe by viewModel.probeResult.collectAsState()
    val diagnostics by viewModel.diagnostics.collectAsState()
    val diagnosticReport by viewModel.diagnosticReport.collectAsState()
    var showNarratorPicker by remember { mutableStateOf(false) }

    val importVoicePackLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importVoicePack(uri)
    }
    val exportAnchorLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) viewModel.exportAnchorCompatBundle(uri)
    }

    val currentNarrator = remember(voices, settings.narratorSpeakerId) {
        voices.firstOrNull { it.id == settings.narratorSpeakerId || it.effectiveVoiceKey() == settings.narratorSpeakerId }
    }

    BentoSubPageScaffold(title = "高级连接与老版兼容", onBack = onBack) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("旁白与原版语音包", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                BentoSwitchRow(
                    title = "旁白跟随原版 MultiTTS 当前主发音人",
                    subtitle = "推荐开启：旁白由 MultiTTS 里勾选的音色朗读，仅角色对话切换专属音色",
                    checked = settings.narratorFollowsMultiTtsDefault,
                    onCheckedChange = { v -> viewModel.setNarratorFollowsMultiTts(v) }
                )
                Spacer(Modifier.height(6.dp))
                val narratorLabel = currentNarrator?.let {
                    VoiceProfile.formatSingleLineLabel(
                        rawDisplayName = it.displayName,
                        speakerCode = it.speakerCode,
                        customName = it.customName,
                        engineName = it.engineName,
                        options = voiceDisplayOptions
                    )
                } ?: settings.narratorSpeakerId
                Text(
                    text = if (settings.narratorFollowsMultiTtsDefault) {
                        "当前旁白：跟随 MultiTTS 主发音人 · 统一音色库共 ${voices.size} 个"
                    } else {
                        "当前指定旁白：$narratorLabel · 共 ${voices.size} 个音色"
                    },
                    fontSize = 12.sp,
                    color = palette.textSecondary
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!settings.narratorFollowsMultiTtsDefault) {
                        Button(
                            onClick = { showNarratorPicker = true },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("切换旁白音色")
                        }
                    }
                    FilledTonalButton(
                        onClick = { importVoicePackLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("导入语音包.zip")
                    }
                }
            }

            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("幕后 MultiTTS 驱动模式与自检", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                val modeOptions = listOf(
                    Triple(
                        DownstreamMode.DIRECT_ANDROID_TTS,
                        "逐句直控切音（推荐 · 关闭 MultiTTS 合成对话）",
                        "优先走 MultiTTS 本地 HTTP 转发，自动降级 setVoice 逐句切音；试听与听书完全一致，免导出 roles.zip"
                    ),
                    Triple(
                        DownstreamMode.HTTP_FORWARDER,
                        "纯 HTTP 转发服务 (8774)",
                        "强制仅通过 MultiTTS 本地 HTTP 转发接口按 ?voice= 参数切音"
                    ),
                    Triple(
                        DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH,
                        "MultiTTS <<角色名>> 标注整段直通（需开启合成对话）",
                        "保留原文引号注入 “<<角色名>>台词”，需在 MultiTTS 开启「合成对话」并导出 roles.zip（开启后单音色 setVoice 试听会被拦截）"
                    ),
                    Triple(
                        DownstreamMode.ANCHOR_COMPAT,
                        "隐形锚点兼容模式",
                        "为不支持切音的老版 MultiTTS 注入零宽锚点配合 roles.yaml"
                    )
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    modeOptions.forEach { (mode, title, desc) ->
                        val selected = settings.downstreamMode == mode
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) palette.accentSoft else palette.nestedTile)
                                .clickable { viewModel.setDownstreamMode(mode) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = { viewModel.setDownstreamMode(mode) }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                                Text(desc, fontSize = 11.sp, color = palette.textSecondary)
                            }
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = palette.border)
                BentoSwitchRow(
                    title = "未登记临时龙套回落通用路人桶",
                    subtitle = "开启时临时角色注 <<青年男/青年女>> 等命中导出 roles.zip；关闭时直接注识别出的人名",
                    checked = settings.fallbackDynamicRoleToGenericBucket,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(fallbackDynamicRoleToGenericBucket = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "系统提示段也注入 <<系统提示>>",
                    subtitle = "默认关闭以免和原版系统面板替换规则冲突；若你的 MultiTTS 角色池专门建了“系统提示”可开启",
                    checked = settings.injectSystemMarkup,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(injectSystemMarkup = v) } }
                )

                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { viewModel.runMultiTtsSelfDiagnostic() },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("一键自检 MultiTTS 切音能力")
                }

                val reportBoxText = buildString {
                    appendLine("实时链路：已收请求 ${diagnostics.totalRequests} 次（${diagnostics.lastChannel}） · 切音命中 ${diagnostics.voiceSwitchHits} / 回落 ${diagnostics.voiceSwitchFallbacks}")
                    if (diagnostics.lastTextPreview.isNotBlank()) {
                        appendLine("最近句：[${diagnostics.lastBookName}] 「${diagnostics.lastTextPreview}」 -> ${diagnostics.lastVoiceAction}")
                    }
                    diagnostics.serverError?.let { appendLine("端口异常：$it") }
                    diagnostics.lastError?.let { appendLine("最近报错：$it") }
                    probe?.let {
                        appendLine("驱动探活：${it.message}")
                    }
                    diagnosticReport?.let {
                        appendLine()
                        append(it)
                    }
                }.trim()
                if (reportBoxText.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = reportBoxText,
                        fontSize = 11.sp,
                        color = palette.textSecondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.nestedTile)
                            .padding(10.dp)
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = settings.downstreamPort.toString(),
                        onValueChange = { v ->
                            val p = v.toIntOrNull() ?: return@OutlinedTextField
                            viewModel.updateSettings { it.copy(downstreamPort = p.coerceIn(1024, 65535)) }
                        },
                        label = { Text("MultiTTS 转发端口") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = settings.httpServerPort.toString(),
                        onValueChange = { v ->
                            val p = v.toIntOrNull() ?: return@OutlinedTextField
                            viewModel.updateSettings { it.copy(httpServerPort = p.coerceIn(1024, 65535)) }
                        },
                        label = { Text("本代理端口") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.openOriginalMultiTts(context) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("打开原版 MultiTTS")
                    }
                    OutlinedButton(
                        onClick = { viewModel.openSystemTtsSettings(context) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("系统 TTS 设置")
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { exportAnchorLauncher.launch("multitts_anchor_compat.zip") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("导出老版无转发器隐形锚点兼容包")
                }
            }
        }
    }

    if (showNarratorPicker) {
        AlertDialog(
            onDismissRequest = { showNarratorPicker = false },
            title = { Text("选择默认旁白音色") },
            text = {
                LazyColumn(modifier = Modifier.height(300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(voices.take(40), key = { it.id }) { v ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.nestedTile)
                                .clickable {
                                    viewModel.setNarratorVoice(v)
                                    showNarratorPicker = false
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                val title = VoiceProfile.formatDisplayTitle(
                                    rawDisplayName = v.displayName,
                                    speakerCode = v.speakerCode,
                                    customName = v.customName,
                                    showSymbols = voiceDisplayOptions.showDecorativeSymbols
                                )
                                val sub = buildList {
                                    if (voiceDisplayOptions.showVoiceSource && v.engineName.isNotBlank()) add(v.engineName)
                                    add(voiceDisplayOptions.labelFor(v.pool))
                                }.joinToString(" · ")
                                Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                                if (sub.isNotBlank()) {
                                    Text(sub, fontSize = 11.sp, color = palette.textSecondary)
                                }
                            }
                            Text(if (v.gender == Gender.FEMALE) "女" else "男", fontSize = 11.sp, color = palette.accent)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showNarratorPicker = false }) { Text("关闭") }
            }
        )
    }
}
