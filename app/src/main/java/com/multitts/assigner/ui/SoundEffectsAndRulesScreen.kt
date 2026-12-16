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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SoundEffectPosition
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.components.BentoSwitchRow
import com.multitts.assigner.ui.theme.LocalBentoPalette
import kotlin.math.roundToInt

/**
 * 二级页：音效与朗读规则管理、断句保护与单句实时预演诊断。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SoundEffectsAndRulesScreen(
    viewModel: ProxyViewModel,
    onOpenAdvanced: () -> Unit,
    onBack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val stats by viewModel.soundRuleStats.collectAsState()
    val customRules by viewModel.customReadingRules.collectAsState()
    val preview by viewModel.rulePreview.collectAsState()
    val importing by viewModel.importingRules.collectAsState()
    val isAuditioning by viewModel.isAuditioning.collectAsState()

    var showAddRuleDialog by remember { mutableStateOf(false) }
    var sampleText by remember {
        mutableStateOf(
            "第12章 午夜异变\n【叮！系统检测到走廊上的“摄像头”正在工作，请务必在2026-12-16 3:30pm前完成检查！】\n他轻轻推开沉重的木门，轻手轻脚地走了进去，门外突然传来一阵急促的脚步声，窗外雷声轰鸣，口袋里还剩￥500。“谁在门口？”她低声问道。"
        )
    }

    val multiImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importSoundOrRuleUris(uris)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.runRulePreview(sampleText)
    }

    BentoSubPageScaffold(title = "音效与朗读规则", onBack = onBack) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. 原版 MultiTTS 防冲突提示卡片
            BentoCard(contentPadding = PaddingValues(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.Shield, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                        Text("防冲突提示（旁白跟随原版主发音人时）", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                    }
                    TextButton(onClick = onOpenAdvanced) {
                        Text("旁白设置", fontSize = 12.sp)
                    }
                }
                Text(
                    text = "本应用已完整内置并接管 1,239 个 Audios 音效、多音词和日期金额规则。建议在原版 MultiTTS 的「角色管理 / 替换规则」里取消勾选同类 Audios、多音词（如「头/tóu 」）规则，避免两边重复替换导致旁白断句异常。",
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    lineHeight = 17.sp
                )
            }

            // 2. Audios 音效引擎控制卡
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.GraphicEq, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                    Text("Audios 音效引擎控制", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                    Spacer(Modifier.weight(1f))
                    BentoMiniTag(
                        text = "${stats.audioAssetsCount} 音效",
                        bgColor = palette.statusGreenBg,
                        textColor = palette.statusGreen
                    )
                }
                Spacer(Modifier.height(8.dp))
                BentoSwitchRow(
                    title = "开启小说场景音效植入",
                    subtitle = "推门、脚步、打斗、雷雨等自动本地直解 MP3 混入语音流",
                    checked = settings.enableSoundEffects,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableSoundEffects = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = palette.border)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("音效音量", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                    Text("${(settings.soundEffectVolume * 100).roundToInt()}%", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = palette.accent)
                }
                Slider(
                    value = settings.soundEffectVolume.coerceIn(0.3f, 1.2f),
                    onValueChange = { v -> viewModel.updateSettings { it.copy(soundEffectVolume = v) } },
                    valueRange = 0.3f..1.2f,
                    enabled = settings.enableSoundEffects
                )

                Text("音效触发位置", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                BentoSegmentedBar(
                    items = listOf(SoundEffectPosition.SENTENCE_START, SoundEffectPosition.SENTENCE_END),
                    selected = settings.soundEffectPosition,
                    labelProvider = {
                        when (it) {
                            SoundEffectPosition.SENTENCE_START -> "句首触发（默认）"
                            SoundEffectPosition.SENTENCE_END -> "句末触发"
                        }
                    },
                    onSelect = { pos -> viewModel.updateSettings { it.copy(soundEffectPosition = pos) } }
                )

                Spacer(Modifier.height(10.dp))
                Text("单段最大音效数量", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                BentoSegmentedBar(
                    items = listOf(0, 2, 3),
                    selected = settings.maxSoundEffectsPerParagraph,
                    labelProvider = { if (it == 0) "不限制" else "最多 $it 个" },
                    onSelect = { cap -> viewModel.updateSettings { it.copy(maxSoundEffectsPerParagraph = cap) } }
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = palette.border)
                BentoSwitchRow(
                    title = "章节转场与标题衔接音效",
                    subtitle = "第X章自动触发转场音效并剥离 <<标题>> 标记",
                    checked = settings.enableChapterTransitionEffects,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableChapterTransitionEffects = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "系统文提示音效与专属音色衔接",
                    subtitle = "【任务：…】自动配系统音效并切为系统提示音色",
                    checked = settings.enableSystemPromptEffects,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableSystemPromptEffects = v) } }
                )
            }

            // 3. 朗读修正与断句保护卡
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("朗读修正与断句保护", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(8.dp))
                BentoSwitchRow(
                    title = "安全断句保护（防“摄像头”拆词停顿）",
                    subtitle = "屏蔽头/tóu 等带尾随空格拆词规则，保护短引号不误切对白",
                    checked = settings.enableProsodyProtection,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableProsodyProtection = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "启用朗读替换规则",
                    subtitle = "仅在分离音效后作用于人声正文，绝不破坏音效标记",
                    checked = settings.enableReadingRules,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableReadingRules = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "日期 / 时间 / 金额规范朗读",
                    subtitle = "自动转换 2026-12-16、3:30pm、￥500、℃、% 等主规则",
                    checked = settings.enableDatetimeRules,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableDatetimeRules = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "新多音词替换（默认仅安全同音字）",
                    subtitle = "已启用 ${stats.polyphoneSafeCount} 条安全同音字；已拦截 ${stats.polyphoneBlockedSpaceCount} 条高危空格规则",
                    checked = settings.enablePolyphoneRules,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enablePolyphoneRules = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "允许拉丁拼音多音词（${stats.polyphonePinyinCount} 条）",
                    subtitle = "关闭可防非微软音色遇 dōu/fà 异常停顿；若纯用微软离线可按需开启",
                    checked = settings.allowLatinPinyinRules,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(allowLatinPinyinRules = v) } }
                )
            }

            // 4. 5 套配置包状态与导入更新卡
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("内置与导入配置包状态", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(8.dp))
                PackStatusRow("Audios 音效音频库", "${stats.audioAssetsCount} 个 MP3", stats.enginePackSource)
                PackStatusRow("Audios 配套角色映射", "${stats.soundRolesCount} 条", stats.soundRolesSource)
                PackStatusRow("Audios 音效植入规则", "${stats.soundReplaceActiveCount} 条", stats.soundReplacesSource)
                PackStatusRow("日期/时间/金额规则", "${stats.datetimeActiveCount} 条主规则", stats.datetimeSource)
                PackStatusRow("多音词替换规则", "${stats.polyphoneSafeCount}+${stats.polyphonePinyinCount} 条", stats.polyphoneSource)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            multiImportLauncher.launch(arrayOf("application/zip", "text/yaml", "application/x-yaml", "*/*"))
                        },
                        enabled = !importing,
                        modifier = Modifier.weight(1.4f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (importing) "导入中..." else "导入新版配置 (.zip)")
                    }
                    OutlinedButton(
                        onClick = { viewModel.resetSoundAndRulesToBuiltin() },
                        enabled = !importing,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("恢复内置")
                    }
                }
            }

            // 5. 自定义断句 / 读音纠偏词表
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("自定义断句 / 读音纠偏", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                        Text("最高优先级执行，专治个别顽固断句或读音", fontSize = 11.sp, color = palette.textSecondary)
                    }
                    FilledTonalButton(
                        onClick = { showAddRuleDialog = true },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("添加", fontSize = 12.sp)
                    }
                }
                if (customRules.isEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("暂无自定义纠偏规则。", fontSize = 12.sp, color = palette.textMuted)
                } else {
                    Spacer(Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        customRules.forEach { r ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.nestedTile)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("${r.name}${if (r.isRegex) " [正则]" else ""}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                                    Text("${r.source}  →  ${r.target}", fontSize = 11.sp, color = palette.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Switch(checked = r.enabled, onCheckedChange = { viewModel.toggleCustomReadingRule(r.id) })
                                IconButton(onClick = { viewModel.deleteCustomReadingRule(r.id) }) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "删除", tint = palette.danger, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }

            // 6. 单句实时预演诊断 + 真声试听卡
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("单句实时预演诊断与真声试听", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = sampleText,
                    onValueChange = { sampleText = it },
                    label = { Text("输入测试文本（验证音效、摄像头断句、日期金额）") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { viewModel.runRulePreview(sampleText) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("解析诊断")
                    }
                    Button(
                        onClick = {
                            if (isAuditioning) viewModel.stopAudition() else viewModel.auditionCustomNovel(sampleText)
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = if (isAuditioning) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(if (isAuditioning) "停止试听" else "真声试听")
                    }
                }

                preview?.let { p ->
                    Spacer(Modifier.height(10.dp))
                    Text("诊断耗时 ${p.elapsedMs} ms · 命中音效 ${p.extractedEffects.size} 个", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.accent)
                    if (p.extractedEffects.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            p.extractedEffects.forEach { ef ->
                                BentoMiniTag("${ef.displayName} (${ef.mp3FileName})", palette.statusGreenBg, palette.statusGreen)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("最终切分与发送给 TTS 的内容：", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                    Spacer(Modifier.height(4.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        p.readingSegments.forEachIndexed { idx, (type, segText) ->
                            val tag = when (type) {
                                SegmentType.SOUND_EFFECT -> "音效"
                                SegmentType.NARRATION -> "旁白"
                                SegmentType.DIALOGUE -> "对白"
                                SegmentType.SYSTEM -> "系统"
                                SegmentType.THOUGHT -> "独白"
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(palette.nestedTile)
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = "${idx + 1}. [$tag] $segText",
                                    fontSize = 11.sp,
                                    color = if (type == SegmentType.SOUND_EFFECT) palette.statusGreen else palette.textPrimary
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddRuleDialog) {
        var rName by remember { mutableStateOf("") }
        var rSource by remember { mutableStateOf("") }
        var rTarget by remember { mutableStateOf("") }
        var rRegex by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showAddRuleDialog = false },
            title = { Text("添加自定义断句/读音纠偏") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = rName, onValueChange = { rName = it }, label = { Text("规则备注（可选）") }, singleLine = true)
                    OutlinedTextField(value = rSource, onValueChange = { rSource = it }, label = { Text("原文本 / 正则表达式") }, singleLine = true)
                    OutlinedTextField(value = rTarget, onValueChange = { rTarget = it }, label = { Text("替换为（可留空消音）") }, singleLine = true)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { rRegex = !rRegex }) {
                        Switch(checked = rRegex, onCheckedChange = { rRegex = it })
                        Spacer(Modifier.width(8.dp))
                        Text("使用正则表达式", fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (rSource.isNotEmpty()) {
                            viewModel.addCustomReadingRule(rName, rSource, rTarget, rRegex)
                            showAddRuleDialog = false
                        }
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showAddRuleDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun PackStatusRow(title: String, countText: String, sourceLabel: String) {
    val palette = LocalBentoPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 13.sp, color = palette.textPrimary, modifier = Modifier.weight(1f))
        Text(countText, fontSize = 12.sp, color = palette.textSecondary, modifier = Modifier.padding(end = 8.dp))
        BentoMiniTag(
            text = sourceLabel,
            bgColor = if (sourceLabel.contains("导入")) palette.accentSoft else palette.nestedTile,
            textColor = if (sourceLabel.contains("导入")) palette.accent else palette.textSecondary
        )
    }
}
