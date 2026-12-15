package com.multitts.assigner.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.proxy.compat.AttributionLogItem
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoIconSegmentedBar
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.theme.LocalBentoPalette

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
                                            if (role.isDynamic) {
                                                BentoMiniTag("动态发现", palette.accentSoft, palette.accent)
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
                                    if (matchedVoice != null) {
                                        IconButton(
                                            onClick = { viewModel.auditionSingleVoice(matchedVoice) },
                                            modifier = Modifier
                                                .size(34.dp)
                                                .clip(CircleShape)
                                                .background(palette.accentSoft)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.VolumeUp,
                                                contentDescription = "试听",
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
        QuickCorrectLogDialog(
            item = logTarget,
            knownRoleNames = roles.filter { it.group == logTarget.bookName }.map { it.name }.distinct().take(8),
            voices = voices.take(12),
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
        PickVoiceForRoleDialog(
            role = roleTarget,
            voices = voices.take(30),
            onDismiss = { editingRole = null },
            onSelect = { voice ->
                viewModel.updateRoleVoice(roleTarget, voice)
                editingRole = null
            }
        )
    }
}

@Composable
private fun QuickCorrectLogDialog(
    item: AttributionLogItem,
    knownRoleNames: List<String>,
    voices: List<VoiceSpeaker>,
    onDismiss: () -> Unit,
    onConfirm: (String, VoiceSpeaker?) -> Unit,
    onBlacklist: (String) -> Unit
) {
    val palette = LocalBentoPalette.current
    var correctedName by remember { mutableStateOf(item.speakerName) }
    var selectedVoice by remember { mutableStateOf<VoiceSpeaker?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("纠偏说话人（同步写回书库）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("「${item.utteranceText.take(60)}」", fontSize = 12.sp, color = palette.textSecondary)
                OutlinedTextField(
                    value = correctedName,
                    onValueChange = { correctedName = it },
                    label = { Text("正确说话人") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (knownRoleNames.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        knownRoleNames.take(3).forEach { name ->
                            AssistChip(onClick = { correctedName = name }, label = { Text(name) })
                        }
                    }
                }
                if (voices.isNotEmpty()) {
                    Text("指定音色（可选）：", fontSize = 11.sp, color = palette.textSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        voices.take(3).forEach { v ->
                            AssistChip(onClick = { selectedVoice = v }, label = { Text(v.displayName) })
                        }
                    }
                }
                if (!item.speakerName.startsWith("__") && item.speakerName != "旁白") {
                    OutlinedButton(onClick = { onBlacklist(item.speakerName) }, modifier = Modifier.fillMaxWidth()) {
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
}

@Composable
private fun PickVoiceForRoleDialog(
    role: RoleEntry,
    voices: List<VoiceSpeaker>,
    onDismiss: () -> Unit,
    onSelect: (VoiceSpeaker) -> Unit
) {
    val palette = LocalBentoPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("更换「${role.name}」的发音人") },
        text = {
            LazyColumn(
                modifier = Modifier.height(280.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(voices, key = { it.id }) { v ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.nestedTile)
                            .clickable { onSelect(v) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(v.displayName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                            Text(v.speakerName, fontSize = 11.sp, color = palette.textSecondary)
                        }
                        Text(if (v.gender == Gender.FEMALE) "女声" else "男声", fontSize = 11.sp, color = palette.accent)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}
