package com.multitts.assigner.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.data.db.ListeningSessionEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoiceDisplayOptions
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.engine.VoiceTierResolver
import com.multitts.assigner.proxy.compat.AttributionLogItem
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.compat.toVoiceSpeaker
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoIconSegmentedBar
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.components.UnifiedVoicePickerDialog
import com.multitts.assigner.ui.theme.LocalBentoPalette
import com.multitts.assigner.ui.theme.tierContainerColor
import com.multitts.assigner.ui.theme.tierTextColor
import kotlinx.coroutines.flow.flowOf
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class SessionLogFilter {
    ALL,
    DIFFICULT,
    CORRECTED
}

private val SESSION_TIME_HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val LOG_TIME_HMS: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/**
 * 对话判定记录中心（一级听书记录 → 二级全部对话明细）与代理角色表：
 *   - 一级菜单：按「日期 + 书名」聚合展示每次听书记录，含「判定对话 xxx 次」「人工修正 xxx 次」，支持删单条/清空；
 *   - 二级菜单：展示该次听书的全部非旁白对话（包含带 xxx道/xxx说 的显式记录），支持筛选、搜索与一键纠偏写回书库；
 *   - 代理角色表：查看当前代理使用的角色池与动态发现的新角色，支持导入/导出及重绑音色。
 */
@Composable
fun DecisionCenterScreen(
    viewModel: ProxyViewModel,
    initialSubTab: Int = 0,
    initialSessionId: Long? = null,
    onBack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val sessions by viewModel.listeningSessions.collectAsState()
    val roles by viewModel.roles.collectAsState()
    val voices by viewModel.voices.collectAsState()
    val voiceEntities by viewModel.voiceEntities.collectAsState()
    val appSettings by viewModel.appSettings.collectAsState()
    val voiceDisplayOptions = appSettings.voiceDisplayOptions
    val enabledEnginesFilter by viewModel.enabledEnginesFilter.collectAsState()
    val onlineVoiceIds by viewModel.onlineVoiceIds.collectAsState()
    val auditioningVoiceId by viewModel.auditioningVoiceId.collectAsState()
    val voiceEntityById = remember(voiceEntities) { voiceEntities.associateBy { it.id } }
    val voiceEntityByCode = remember(voiceEntities) {
        voiceEntities.filter { it.speakerCode.isNotBlank() }.associateBy { it.speakerCode }
    }

    var selectedTab by remember(initialSubTab) { mutableIntStateOf(initialSubTab) }
    var activeSessionId by remember(initialSessionId) { mutableStateOf(initialSessionId) }
    var enteredFromSessionList by remember(initialSessionId) { mutableStateOf(initialSessionId == null) }

    var logFilter by remember(activeSessionId) { mutableStateOf(SessionLogFilter.ALL) }
    var searchQuery by remember(activeSessionId) { mutableStateOf("") }
    var editingLog by remember { mutableStateOf<AttributionLogItem?>(null) }
    var editingRole by remember { mutableStateOf<RoleEntry?>(null) }
    var pendingDeleteSession by remember { mutableStateOf<ListeningSessionEntity?>(null) }
    var showClearAllConfirm by remember { mutableStateOf(false) }

    val activeSession = remember(sessions, activeSessionId) {
        activeSessionId?.let { id -> sessions.firstOrNull { it.id == id } }
    }
    val sessionLogsFlow = remember(activeSessionId) {
        val sid = activeSessionId
        if (sid != null) viewModel.observeLogsForSession(sid) else flowOf(emptyList())
    }
    val sessionLogs by sessionLogsFlow.collectAsState(initial = emptyList())

    val importRolesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importRolesZip(uri)
    }
    val exportRolesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) viewModel.exportRolesZip(uri)
    }

    val isInDetailView = selectedTab == 0 && activeSessionId != null

    // 从一级列表点进二级详情时，系统返回键先退回一级列表；从首页直达二级详情时则直接返回首页
    BackHandler(enabled = isInDetailView && enteredFromSessionList) {
        activeSessionId = null
    }

    val scaffoldTitle = if (isInDetailView) {
        activeSession?.let { "${it.bookName} · ${it.sessionDate}" } ?: "本次对话判定记录"
    } else {
        "对话判定记录"
    }

    BentoSubPageScaffold(
        title = scaffoldTitle,
        onBack = {
            if (isInDetailView && enteredFromSessionList) {
                activeSessionId = null
            } else {
                onBack()
            }
        },
        actions = {
            if (isInDetailView) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = palette.accentSoft,
                    modifier = Modifier
                        .padding(end = 12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            enteredFromSessionList = true
                            activeSessionId = null
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = "历次听书",
                            tint = palette.accent,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "历次听书",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accent
                        )
                    }
                }
            } else if (selectedTab == 0 && sessions.isNotEmpty()) {
                TextButton(
                    onClick = { showClearAllConfirm = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("清空", fontSize = 13.sp, color = palette.danger, fontWeight = FontWeight.Medium)
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!isInDetailView) {
                BentoIconSegmentedBar(
                    options = listOf(
                        "听书记录" to Icons.Default.History,
                        "代理角色表" to Icons.Default.People
                    ),
                    selectedIndex = selectedTab,
                    onSelect = { selectedTab = it }
                )
            }

            if (selectedTab == 0 && activeSessionId == null) {
                // 一级菜单：每次听书记录（按 日期 + 书名 聚合，展示判定对话次数与人工修正次数）
                if (sessions.isEmpty()) {
                    BentoCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "暂无听书记录",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "听书时产生的所有对话判定（包含带“xx道/xx说”的记录和无提示词对白）都会按「日期 + 书名」自动聚合保存在这里，默认保留最近 60 天。",
                            fontSize = 12.sp,
                            color = palette.textSecondary
                        )
                    }
                } else {
                    Text(
                        text = "共 ${sessions.size} 次听书记录 · 按日期与书名自动聚合（自动保留近 60 天）",
                        fontSize = 11.sp,
                        color = palette.textMuted,
                        modifier = Modifier.padding(horizontal = 2.dp)
                    )
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 16.dp)
                    ) {
                        items(sessions, key = { it.id }) { session ->
                            ListeningSessionCard(
                                session = session,
                                onClick = {
                                    enteredFromSessionList = true
                                    activeSessionId = session.id
                                },
                                onDelete = { pendingDeleteSession = session }
                            )
                        }
                    }
                }
            } else if (isInDetailView) {
                // 二级菜单：该次听书的全部对话判定记录（默认展示全部，含 xxx道）
                val difficultCount = remember(sessionLogs) { sessionLogs.count { it.isDifficultCase } }
                val correctedCount = remember(sessionLogs) { sessionLogs.count { it.isManuallyCorrected } }
                val displayLogs = remember(sessionLogs, logFilter, searchQuery, voiceEntityById, voiceEntityByCode, voiceDisplayOptions) {
                    val q = searchQuery.trim()
                    sessionLogs.filter { item ->
                        val passFilter = when (logFilter) {
                            SessionLogFilter.ALL -> true
                            SessionLogFilter.DIFFICULT -> item.isDifficultCase
                            SessionLogFilter.CORRECTED -> item.isManuallyCorrected
                        }
                        val matchedEnt = voiceEntityById[item.assignedVoiceId] ?: voiceEntityByCode[item.assignedVoiceId]
                        val liveVoiceLabel = matchedEnt?.let {
                            VoiceProfile.formatSingleLineLabel(
                                rawDisplayName = it.displayName,
                                speakerCode = it.speakerCode,
                                customName = it.customName,
                                engineName = it.engineName,
                                options = voiceDisplayOptions
                            )
                        }
                        val passQuery = q.isEmpty() ||
                            item.utteranceText.contains(q, ignoreCase = true) ||
                            item.speakerName.contains(q, ignoreCase = true) ||
                            item.reason.contains(q, ignoreCase = true) ||
                            item.assignedVoiceName.contains(q, ignoreCase = true) ||
                            (matchedEnt?.customName?.contains(q, ignoreCase = true) == true) ||
                            (liveVoiceLabel?.contains(q, ignoreCase = true) == true)
                        passFilter && passQuery
                    }
                }

                // 顶部统计标签
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BentoMiniTag(
                        text = "判定对话 ${activeSession?.dialogueCount ?: sessionLogs.size} 次",
                        bgColor = palette.accentSoft,
                        textColor = palette.accent
                    )
                    BentoMiniTag(
                        text = "人工修正 ${activeSession?.manualCorrectionCount ?: correctedCount} 次",
                        bgColor = if ((activeSession?.manualCorrectionCount ?: correctedCount) > 0) {
                            palette.statusGreenBg
                        } else {
                            palette.nestedTile
                        },
                        textColor = if ((activeSession?.manualCorrectionCount ?: correctedCount) > 0) {
                            palette.statusGreen
                        } else {
                            palette.textSecondary
                        }
                    )
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    placeholder = { Text("搜索台词、角色名或判定依据...", fontSize = 13.sp) },
                    leadingIcon = {
                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "清空搜索", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = logFilter == SessionLogFilter.ALL,
                        onClick = { logFilter = SessionLogFilter.ALL },
                        label = { Text("全部对话 (${sessionLogs.size})", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = logFilter == SessionLogFilter.DIFFICULT,
                        onClick = { logFilter = SessionLogFilter.DIFFICULT },
                        leadingIcon = {
                            Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(14.dp))
                        },
                        label = { Text("仅疑难 ($difficultCount)", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = logFilter == SessionLogFilter.CORRECTED,
                        onClick = { logFilter = SessionLogFilter.CORRECTED },
                        label = { Text("已修正 ($correctedCount)", fontSize = 12.sp) }
                    )
                }

                if (displayLogs.isEmpty()) {
                    BentoCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = if (sessionLogs.isEmpty()) "该次听书暂无对话记录" else "当前筛选或搜索条件下无匹配对话",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (sessionLogs.isEmpty()) {
                                "在阅读中继续听书后，对话判定会实时记录到这里，点一下即可人工纠偏。"
                            } else {
                                "可切换回「全部对话」或清空搜索关键词查看完整记录。"
                            },
                            fontSize = 12.sp,
                            color = palette.textSecondary
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 16.dp)
                    ) {
                        items(displayLogs, key = { it.id }) { item ->
                            val matchedEnt = voiceEntityById[item.assignedVoiceId] ?: voiceEntityByCode[item.assignedVoiceId]
                            val formattedVoiceName = when {
                                matchedEnt != null -> VoiceProfile.formatSingleLineLabel(
                                    rawDisplayName = matchedEnt.displayName,
                                    speakerCode = matchedEnt.speakerCode,
                                    customName = matchedEnt.customName,
                                    engineName = matchedEnt.engineName,
                                    options = voiceDisplayOptions
                                )
                                item.assignedVoiceName.isNotBlank() -> VoiceProfile.formatFallbackSpeakerLabel(
                                    storedSpeakerName = item.assignedVoiceName,
                                    speakerIdFallback = item.assignedVoiceId,
                                    options = voiceDisplayOptions
                                )
                                else -> ""
                            }
                            DialogueDecisionLogCard(
                                item = item,
                                displayVoiceName = formattedVoiceName,
                                onClick = { editingLog = item }
                            )
                        }
                    }
                }
            } else {
                // 代理角色表 Tab
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { importRolesLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("导入 roles.zip")
                    }
                    OutlinedButton(
                        onClick = { exportRolesLauncher.launch("roles_智能纠偏回写.zip") },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("回写导出 zip")
                    }
                }

                if (roles.isEmpty()) {
                    BentoCard(modifier = Modifier.fillMaxWidth()) {
                        Text("暂无已装载角色", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "在「书库」或「阅读」分析小说并设为当前听书，或导入外部 roles.zip，角色都会实时同步到这里。",
                            fontSize = 12.sp,
                            color = palette.textSecondary
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 16.dp)
                    ) {
                        items(roles, key = { "${it.group}:${it.name}" }) { role ->
                            val matchedVoice = voices.firstOrNull { it.effectiveVoiceKey() == role.speakerId || it.id == role.speakerId }
                            val matchedEntity = voiceEntityById[role.speakerId] ?: voiceEntityByCode[role.speakerId]
                            val matchedTier = matchedEntity?.let { VoiceTierResolver.resolveEntityTier(it) } ?: matchedVoice?.tier
                            val isAuditioningThis = matchedVoice != null && auditioningVoiceId == matchedVoice.id
                            BentoCard(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { editingRole = role },
                                contentPadding = PaddingValues(14.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(role.name, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                                            val gText = when (role.gender) {
                                                Gender.FEMALE -> "女"
                                                Gender.MALE -> "男"
                                                else -> "未定"
                                            }
                                            BentoMiniTag(gText, palette.nestedTile, palette.textSecondary)
                                            BentoMiniTag(
                                                role.ageGroup.toAssignerAgeGroup().label,
                                                palette.nestedTile,
                                                palette.textSecondary
                                            )
                                            if (role.isDynamic) {
                                                BentoMiniTag("动态发现", palette.accentSoft, palette.accent)
                                            }
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            if (matchedTier != null) {
                                                Surface(
                                                    color = tierContainerColor(matchedTier, palette.isDark),
                                                    shape = RoundedCornerShape(6.dp)
                                                ) {
                                                    Text(
                                                        text = matchedTier.badge,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                        color = tierTextColor(matchedTier, palette.isDark),
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }
                                            }
                                            val formattedRoleVoice = when {
                                                matchedEntity != null -> VoiceProfile.formatSingleLineLabel(
                                                    rawDisplayName = matchedEntity.displayName,
                                                    speakerCode = matchedEntity.speakerCode,
                                                    customName = matchedEntity.customName,
                                                    engineName = matchedEntity.engineName,
                                                    options = voiceDisplayOptions
                                                )
                                                matchedVoice != null -> VoiceProfile.formatSingleLineLabel(
                                                    rawDisplayName = matchedVoice.displayName,
                                                    speakerCode = matchedVoice.speakerCode,
                                                    customName = matchedVoice.customName,
                                                    engineName = matchedVoice.engineName,
                                                    options = voiceDisplayOptions
                                                )
                                                else -> VoiceProfile.formatFallbackSpeakerLabel(
                                                    storedSpeakerName = role.speakerName,
                                                    speakerIdFallback = role.speakerId,
                                                    options = voiceDisplayOptions
                                                )
                                            }
                                            Text(
                                                text = "${role.group} · 音色：$formattedRoleVoice",
                                                fontSize = 12.sp,
                                                color = palette.textSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (matchedVoice != null) {
                                            Box(
                                                modifier = Modifier
                                                    .size(32.dp)
                                                    .clip(CircleShape)
                                                    .let {
                                                        if (isAuditioningThis) it.background(palette.danger.copy(alpha = 0.14f)) else it
                                                    }
                                                    .clickable {
                                                        if (isAuditioningThis) viewModel.stopAudition()
                                                        else viewModel.auditionSingleVoice(matchedVoice)
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = if (isAuditioningThis) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
                                                    contentDescription = if (isAuditioningThis) "停止试听" else "试听",
                                                    tint = if (isAuditioningThis) palette.danger else palette.accent,
                                                    modifier = Modifier.size(19.dp)
                                                )
                                            }
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(CircleShape)
                                                .clickable { viewModel.reassignSingleRole(role) },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Refresh,
                                                contentDescription = "单独重分此角色音色",
                                                tint = palette.accent,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDeleteSession?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteSession = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("删除该次听书记录？", fontWeight = FontWeight.Bold, color = palette.textPrimary) },
            text = {
                Text(
                    "将删除「${target.bookName}（${target.sessionDate}）」及其下 ${target.dialogueCount} 条对话判定明细（不影响已学习入库的纠偏记忆和书库角色音色）。",
                    fontSize = 13.sp,
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = target.id
                        val label = "${target.bookName} · ${target.sessionDate}"
                        pendingDeleteSession = null
                        if (activeSessionId == id) activeSessionId = null
                        viewModel.deleteListeningSession(id, label)
                    }
                ) {
                    Text("确认删除", color = palette.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSession = null }) { Text("取消") }
            }
        )
    }

    if (showClearAllConfirm) {
        AlertDialog(
            onDismissRequest = { showClearAllConfirm = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("清空全部听书判定记录？", fontWeight = FontWeight.Bold, color = palette.textPrimary) },
            text = {
                Text(
                    "将删除所有历次听书记录与对话判定明细（已写回书库的角色音色和纠错学习记忆不会被删除）。",
                    fontSize = 13.sp,
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearAllConfirm = false
                        activeSessionId = null
                        viewModel.clearAllListeningHistory()
                    }
                ) {
                    Text("确认清空", color = palette.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllConfirm = false }) { Text("取消") }
            }
        )
    }

    val logTarget = editingLog
    if (logTarget != null) {
        val nearbySpeakers = remember(logTarget.id, roles) {
            viewModel.getNearbySpeakersForLog(logTarget, 5000)
        }
        val logGroupUsage = remember(roles, logTarget.bookName) {
            roles.filter { it.group == logTarget.bookName && it.speakerId.isNotBlank() }
                .groupingBy { it.speakerId }
                .eachCount()
        }
        QuickCorrectLogDialog(
            item = logTarget,
            nearbySpeakers = nearbySpeakers,
            allVoiceEntities = voiceEntities,
            enabledEngines = enabledEnginesFilter,
            onlineVoiceIds = onlineVoiceIds,
            speakerUsageCounts = logGroupUsage,
            auditioningVoiceId = auditioningVoiceId,
            voiceDisplayOptions = voiceDisplayOptions,
            onAuditionVoice = { viewModel.auditionSingleVoice(it) },
            onStopAudition = { viewModel.stopAudition() },
            onDismiss = { editingLog = null },
            onConfirm = { newName, voice ->
                viewModel.correctLogSpeaker(logTarget, newName, voice)
                editingLog = null
            },
            onBlacklist = { badWord ->
                viewModel.blacklistWord(badWord, logTarget.bookName)
                editingLog = null
            }
        )
    }

    val roleTarget = editingRole
    if (roleTarget != null) {
        val latestRole = roles.firstOrNull { it.group == roleTarget.group && it.name == roleTarget.name } ?: roleTarget
        val groupUsageCounts = remember(roles, latestRole.group) {
            roles.filter { it.group == latestRole.group && it.speakerId.isNotBlank() }
                .groupingBy { it.speakerId }
                .eachCount()
        }
        UnifiedVoicePickerDialog(
            title = "更换「${latestRole.name}」的发音人",
            voices = voiceEntities,
            enabledEngines = enabledEnginesFilter,
            onlineVoiceIds = onlineVoiceIds,
            preferredGender = latestRole.gender,
            preferredAgeGroup = latestRole.ageGroup.toAssignerAgeGroup(),
            selectedVoiceId = latestRole.speakerId.ifBlank { null },
            speakerUsageCounts = groupUsageCounts,
            auditioningVoiceId = auditioningVoiceId,
            displayOptions = voiceDisplayOptions,
            onAuditionVoice = { vp -> viewModel.auditionSingleVoice(vp) },
            onStopAudition = { viewModel.stopAudition() },
            onReassignRole = {
                viewModel.reassignSingleRole(latestRole)
                editingRole = null
            },
            onDismiss = { editingRole = null },
            onSelect = { vp ->
                viewModel.updateRoleVoice(latestRole, vp.toVoiceSpeaker())
                editingRole = null
            }
        )
    }
}

@Composable
private fun ListeningSessionCard(
    session: ListeningSessionEntity,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val lastTimeStr = remember(session.lastUpdatedAtMs) {
        runCatching {
            Instant.ofEpochMilli(session.lastUpdatedAtMs)
                .atZone(ZoneId.systemDefault())
                .format(SESSION_TIME_HM)
        }.getOrDefault("")
    }

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = session.bookName,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    BentoMiniTag(
                        text = if (lastTimeStr.isNotEmpty()) "${session.sessionDate} $lastTimeStr" else session.sessionDate,
                        bgColor = palette.nestedTile,
                        textColor = palette.textSecondary
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BentoMiniTag(
                        text = "判定对话 ${session.dialogueCount} 次",
                        bgColor = palette.accentSoft,
                        textColor = palette.accent
                    )
                    BentoMiniTag(
                        text = "人工修正 ${session.manualCorrectionCount} 次",
                        bgColor = if (session.manualCorrectionCount > 0) palette.statusGreenBg else palette.nestedTile,
                        textColor = if (session.manualCorrectionCount > 0) palette.statusGreen else palette.textSecondary
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "删除记录",
                        tint = palette.textMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "查看对话明细",
                    tint = palette.textMuted,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun DialogueDecisionLogCard(
    item: AttributionLogItem,
    displayVoiceName: String = item.assignedVoiceName,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val timeText = remember(item.timestampMs) {
        runCatching {
            Instant.ofEpochMilli(item.timestampMs)
                .atZone(ZoneId.systemDefault())
                .format(LOG_TIME_HMS)
        }.getOrDefault("")
    }

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = when {
            item.isManuallyCorrected -> palette.statusGreen.copy(alpha = 0.6f)
            item.isAmbiguous -> palette.amber
            else -> null
        },
        onClick = onClick,
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BentoMiniTag(item.speakerName, palette.accentSoft, palette.accent)
                if (item.isManuallyCorrected) {
                    BentoMiniTag("已修正", palette.statusGreenBg, palette.statusGreen)
                } else if (item.isDifficultCase) {
                    BentoMiniTag("疑难", palette.amberSoft, palette.amber)
                }
                Text(
                    text = displayVoiceName,
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = buildString {
                    if (timeText.isNotEmpty()) append(timeText).append(" · ")
                    append("${(item.confidence * 100).toInt()}%")
                },
                fontSize = 11.sp,
                color = palette.textMuted
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "「${item.utteranceText}」",
            fontSize = 14.sp,
            color = palette.textPrimary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = item.reason,
            fontSize = 11.sp,
            color = when {
                item.isManuallyCorrected -> palette.statusGreen
                item.isAmbiguous -> palette.amber
                else -> palette.textSecondary
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickCorrectLogDialog(
    item: AttributionLogItem,
    nearbySpeakers: List<String>,
    allVoiceEntities: List<VoiceProfileEntity>,
    enabledEngines: Set<String>?,
    onlineVoiceIds: Set<String>,
    speakerUsageCounts: Map<String, Int>,
    auditioningVoiceId: String?,
    voiceDisplayOptions: VoiceDisplayOptions = VoiceDisplayOptions(),
    onAuditionVoice: (VoiceProfile) -> Unit,
    onStopAudition: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (String, VoiceSpeaker?) -> Unit,
    onBlacklist: (String) -> Unit
) {
    val palette = LocalBentoPalette.current
    var correctedName by remember(item.id) { mutableStateOf(item.speakerName) }
    var selectedVoice by remember(item.id) { mutableStateOf<VoiceSpeaker?>(null) }
    var showVoiceSearchPicker by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(22.dp),
        title = {
            Text(
                "纠偏说话人（同步写回书库）",
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "「${item.utteranceText.take(80)}」",
                    fontSize = 12.sp,
                    color = palette.textSecondary
                )
                OutlinedTextField(
                    value = correctedName,
                    onValueChange = { correctedName = it },
                    label = { Text("正确说话人") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (nearbySpeakers.isNotEmpty()) {
                    Text(
                        "前后 5000 字内出现的角色（按距离由近到远，共 ${nearbySpeakers.size} 人）：",
                        fontSize = 11.sp,
                        color = palette.textSecondary
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        nearbySpeakers.forEach { name ->
                            FilterChip(
                                selected = correctedName == name,
                                onClick = { correctedName = name },
                                label = { Text(name, fontSize = 12.sp) }
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "指定音色（按 S/A/B/C/D 梯队与音色池筛选）：",
                        fontSize = 11.sp,
                        color = palette.textSecondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.nestedTile)
                            .clickable { showVoiceSearchPicker = true }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val chosenVoice = selectedVoice
                            Text(
                                text = chosenVoice?.let {
                                    VoiceProfile.formatDisplayTitle(
                                        rawDisplayName = it.displayName,
                                        speakerCode = it.speakerCode,
                                        customName = it.customName,
                                        showSymbols = voiceDisplayOptions.showDecorativeSymbols
                                    )
                                } ?: "点击搜索并指定音色（默认沿用角色音色）",
                                fontSize = 13.sp,
                                fontWeight = if (chosenVoice != null) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (chosenVoice != null) palette.accent else palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (chosenVoice != null) {
                                val chosenSubtitle = buildList {
                                    if (voiceDisplayOptions.showVoiceSource && chosenVoice.engineName.isNotBlank()) {
                                        add(chosenVoice.engineName)
                                    }
                                    add(voiceDisplayOptions.labelFor(chosenVoice.pool))
                                }.joinToString(" · ")
                                Text(
                                    text = chosenSubtitle,
                                    fontSize = 11.sp,
                                    color = palette.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (selectedVoice != null) {
                            IconButton(
                                onClick = { selectedVoice = null },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "清除指定音色",
                                    tint = palette.textSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = "搜索音色",
                                tint = palette.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
                if (!item.speakerName.startsWith("__") && item.speakerName != "旁白") {
                    OutlinedButton(
                        onClick = { onBlacklist(item.speakerName) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("「${item.speakerName}」不是人名，拉黑")
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val clean = correctedName.trim()
                if (clean.isNotEmpty()) onConfirm(clean, selectedVoice)
            }) {
                Text("确认纠偏")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )

    if (showVoiceSearchPicker) {
        UnifiedVoicePickerDialog(
            title = "在可用音色中搜索并指定",
            voices = allVoiceEntities,
            enabledEngines = enabledEngines,
            onlineVoiceIds = onlineVoiceIds,
            preferredGender = Gender.UNKNOWN,
            selectedVoiceId = selectedVoice?.id,
            speakerUsageCounts = speakerUsageCounts,
            auditioningVoiceId = auditioningVoiceId,
            displayOptions = voiceDisplayOptions,
            onAuditionVoice = onAuditionVoice,
            onStopAudition = onStopAudition,
            onReassignRole = null,
            onDismiss = { showVoiceSearchPicker = false },
            onSelect = { vp ->
                selectedVoice = vp.toVoiceSpeaker()
                showVoiceSearchPicker = false
            }
        )
    }
}
