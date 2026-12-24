package com.multitts.assigner.ui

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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Psychology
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.Gender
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

/**
 * 二级页：疑难判定中心
 *   - 疑难记录：展示并一键纠偏缺少“xx道/xx说”的难判对话（修改后自动双向写回书库）；
 *   - 代理角色表：查看当前代理使用的角色池与动态发现的新角色，支持导入/导出及重绑音色。
 */
@Composable
fun DecisionCenterScreen(
    viewModel: ProxyViewModel,
    initialSubTab: Int = 0,
    onBack: () -> Unit,
    onOpenLocalLlm: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalBentoPalette.current
    val logs by viewModel.liveLogs.collectAsState()
    val roles by viewModel.roles.collectAsState()
    val voices by viewModel.voices.collectAsState()
    val voiceEntities by viewModel.voiceEntities.collectAsState()
    val enabledEnginesFilter by viewModel.enabledEnginesFilter.collectAsState()
    val onlineVoiceIds by viewModel.onlineVoiceIds.collectAsState()
    val auditioningVoiceId by viewModel.auditioningVoiceId.collectAsState()
    val voiceEntityById = remember(voiceEntities) { voiceEntities.associateBy { it.id } }
    val voiceEntityByCode = remember(voiceEntities) {
        voiceEntities.filter { it.speakerCode.isNotBlank() }.associateBy { it.speakerCode }
    }

    var selectedTab by remember(initialSubTab) { mutableIntStateOf(initialSubTab) }
    var onlyDifficult by remember { mutableStateOf(true) }
    var editingLog by remember { mutableStateOf<AttributionLogItem?>(null) }
    var editingRole by remember { mutableStateOf<RoleEntry?>(null) }

    val importRolesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importRolesZip(uri)
    }
    val exportRolesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) viewModel.exportRolesZip(uri)
    }

    BentoSubPageScaffold(title = "疑难判定中心", onBack = onBack) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            BentoIconSegmentedBar(
                options = listOf(
                    "疑难记录" to Icons.Default.Psychology,
                    "代理角色表" to Icons.Default.People
                ),
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it }
            )

            if (selectedTab == 0) {
                val displayLogs = remember(logs, onlyDifficult) {
                    if (onlyDifficult) logs.filter { it.isDifficultCase } else logs
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = onlyDifficult,
                            onClick = { onlyDifficult = true },
                            leadingIcon = { Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text("仅看疑难对白") }
                        )
                        FilterChip(
                            selected = !onlyDifficult,
                            onClick = { onlyDifficult = false },
                            label = { Text("全部对白 (${logs.size})") }
                        )
                    }
                }

                if (displayLogs.isEmpty()) {
                    BentoCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = if (onlyDifficult && logs.isNotEmpty()) "当前暂无疑难句，全部都带明确提示词" else "暂无识别记录",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "听书时遇到无“xx道/xx说”的裸对话、长段独白或动作继承，系统推理依据都会记录在这里，点一下即可纠偏并写回书库。",
                            fontSize = 12.sp,
                            color = palette.textSecondary
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(displayLogs, key = { it.id }) { item ->
                            BentoCard(
                                modifier = Modifier.fillMaxWidth(),
                                borderColor = if (item.isAmbiguous) palette.amber else null,
                                onClick = { editingLog = item },
                                contentPadding = PaddingValues(14.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        BentoMiniTag(item.speakerName, palette.accentSoft, palette.accent)
                                        Text(
                                            text = item.assignedVoiceName,
                                            fontSize = 12.sp,
                                            color = palette.textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Text(
                                        text = "${(item.confidence * 100).toInt()}% · ${item.latencyMs}ms",
                                        fontSize = 11.sp,
                                        color = palette.textMuted
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "「${item.utteranceText}」",
                                    fontSize = 14.sp,
                                    color = palette.textPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "[${item.bookName}] ${item.reason}",
                                    fontSize = 11.sp,
                                    color = if (item.isAmbiguous) palette.amber else palette.textSecondary
                                )
                            }
                        }
                    }
                }

                if (displayLogs.isEmpty()) {
                    Spacer(Modifier.weight(1f))
                }

                // 疑难问题增强本地模型快捷下载引导（灰色小字，点击即复制）
                RecommendedGgufLinksBlock(
                    compact = true,
                    onCopyUrl = { url, title ->
                        viewModel.copyTextToClipboard(
                            context = context,
                            label = "gguf_download_url",
                            text = url,
                            toast = "已复制 $title 下载链接"
                        )
                    },
                    onOpenModelSettings = onOpenLocalLlm
                )
            } else {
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
                        verticalArrangement = Arrangement.spacedBy(8.dp)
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
                                            Text(
                                                text = "${role.group} · 音色：${role.speakerName.ifBlank { role.speakerId }}",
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
                            Text(
                                text = selectedVoice?.displayName ?: "点击搜索并指定音色（默认沿用角色音色）",
                                fontSize = 13.sp,
                                fontWeight = if (selectedVoice != null) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selectedVoice != null) palette.accent else palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (selectedVoice != null) {
                                Text(
                                    text = "${selectedVoice!!.speakerName} · ${selectedVoice!!.pool.label}",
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
