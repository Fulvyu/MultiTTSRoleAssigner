package com.multitts.assigner.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.RecordVoiceOver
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
import androidx.compose.material3.Surface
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
import com.multitts.assigner.proxy.rules.ImportedPackKind
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.components.BentoSwitchRow
import com.multitts.assigner.ui.theme.LocalBentoPalette
import kotlin.math.roundToInt

/**
 * 二级页：配置导入中心（6 项独立分项按需外部导入 + 开关/清空 + 实时诊断预演）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SoundEffectsAndRulesScreen(
    viewModel: ProxyViewModel,
    voiceCount: Int = 0,
    onlineVoiceCount: Int = 0,
    onImportVoicePack: () -> Unit = {},
    onGoVoicesTab: () -> Unit = {},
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

    var pendingImportKind by remember { mutableStateOf<ImportedPackKind?>(null) }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    var sampleText by remember {
        mutableStateOf(
            "第12章 午夜异变\n【叮！系统检测到走廊上的“摄像头”正在工作，请务必在2026-12-16 3:30pm前完成检查！】\n他轻轻推开沉重的木门，轻手轻脚地走了进去，门外突然传来一阵急促的脚步声，窗外雷声轰鸣，口袋里还剩￥500。“谁在门口？”刘小雨低声问道。"
        )
    }

    val singleKindLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val kind = pendingImportKind
        pendingImportKind = null
        if (uri != null && kind != null) {
            viewModel.importRulePackForKind(kind, uri)
        }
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

    BentoSubPageScaffold(title = "配置导入中心", onBack = onBack) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. 零内置说明与防冲突提示
            BentoCard(contentPadding = PaddingValues(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.Shield, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                        Text("零内置 · 全部按需外部导入", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                    }
                    TextButton(onClick = onOpenAdvanced) {
                        Text("驱动设置", fontSize = 12.sp)
                    }
                }
                Text(
                    text = "应用自身不内置任何音效包、朗读规则或语音引擎。未导入前默认全部不干预，保留原版 MultiTTS 自带规则；下面 6 个按钮可按需单独导入、开关或清空。",
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                    lineHeight = 17.sp
                )
            }

            // 2. 6 个独立分项导入卡片
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("独立分项导入 (6 项)", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                    OutlinedButton(
                        onClick = {
                            multiImportLauncher.launch(arrayOf("application/zip", "text/yaml", "application/x-yaml", "*/*"))
                        },
                        enabled = !importing,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(if (importing) "处理中..." else "多选自动识别", fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 1) Audios 音效引擎包
                    IndependentImportItemCard(
                        title = "1. 导入音效引擎包",
                        desc = "对应 Audios引擎音效*.zip（含 config.yaml 与 MP3 音频）",
                        countBadge = if (stats.audioAssetsCount > 0) "已导 ${stats.audioAssetsCount} 个音效" else "未导入",
                        isLoaded = stats.audioAssetsCount > 0,
                        enabled = settings.enableSoundEffects,
                        onToggleEnabled = { v -> viewModel.updateSettings { it.copy(enableSoundEffects = v) } },
                        onImportClick = {
                            pendingImportKind = ImportedPackKind.AUDIOS_ENGINE
                            singleKindLauncher.launch(arrayOf("application/zip", "text/yaml", "*/*"))
                        },
                        onClearClick = { viewModel.clearRulePack(ImportedPackKind.AUDIOS_ENGINE) },
                        importing = importing
                    )

                    // 2) Audios 配套音效角色
                    IndependentImportItemCard(
                        title = "2. 导入音效角色",
                        desc = "对应 Audios配套角色*.zip / roles.yaml（咒语与音频映射）",
                        countBadge = if (stats.soundRolesCount > 0) "已导 ${stats.soundRolesCount} 条角色" else "未导入",
                        isLoaded = stats.soundRolesCount > 0,
                        enabled = settings.enableSoundEffects,
                        onToggleEnabled = { v -> viewModel.updateSettings { it.copy(enableSoundEffects = v) } },
                        onImportClick = {
                            pendingImportKind = ImportedPackKind.AUDIOS_ROLES
                            singleKindLauncher.launch(arrayOf("application/zip", "text/yaml", "*/*"))
                        },
                        onClearClick = { viewModel.clearRulePack(ImportedPackKind.AUDIOS_ROLES) },
                        importing = importing
                    )

                    // 3) Audios 配套替换规则
                    IndependentImportItemCard(
                        title = "3. 导入音效替换规则",
                        desc = "对应 Audios配套替换*.zip / replaces.yaml（识别正文音效场景）",
                        countBadge = if (stats.soundReplaceActiveCount > 0) "已导 ${stats.soundReplaceActiveCount} 条规则" else "未导入",
                        isLoaded = stats.soundReplaceActiveCount > 0,
                        enabled = settings.enableSoundEffects,
                        onToggleEnabled = { v -> viewModel.updateSettings { it.copy(enableSoundEffects = v) } },
                        onImportClick = {
                            pendingImportKind = ImportedPackKind.AUDIOS_REPLACES
                            singleKindLauncher.launch(arrayOf("application/zip", "text/yaml", "*/*"))
                        },
                        onClearClick = { viewModel.clearRulePack(ImportedPackKind.AUDIOS_REPLACES) },
                        importing = importing
                    )

                    // 4) 时间/日期/金额朗读规则
                    IndependentImportItemCard(
                        title = "4. 导入时间/日期/金额规则",
                        desc = "规范 2026-12-16、3:30pm、￥500、百分比等朗读",
                        countBadge = if (stats.datetimeActiveCount > 0) "已导 ${stats.datetimeActiveCount} 条主规则" else "未导入",
                        isLoaded = stats.datetimeActiveCount > 0,
                        enabled = settings.enableReadingRules && settings.enableDatetimeRules,
                        onToggleEnabled = { v ->
                            viewModel.updateSettings {
                                it.copy(
                                    enableReadingRules = if (v) true else it.enableReadingRules,
                                    enableDatetimeRules = v
                                )
                            }
                        },
                        onImportClick = {
                            pendingImportKind = ImportedPackKind.READING_DATETIME
                            singleKindLauncher.launch(arrayOf("application/zip", "text/yaml", "*/*"))
                        },
                        onClearClick = { viewModel.clearRulePack(ImportedPackKind.READING_DATETIME) },
                        importing = importing
                    )

                    // 5) 多音词替换规则
                    val polyTotal = stats.polyphoneSafeCount + stats.polyphonePinyinCount
                    IndependentImportItemCard(
                        title = "5. 导入多音词替换规则",
                        desc = "内置防“摄像头”拆词停顿与 <<角色名>> 保护",
                        countBadge = if (polyTotal > 0) "已导 $polyTotal 条" else "未导入",
                        isLoaded = polyTotal > 0,
                        enabled = settings.enableReadingRules && settings.enablePolyphoneRules,
                        onToggleEnabled = { v ->
                            viewModel.updateSettings {
                                it.copy(
                                    enableReadingRules = if (v) true else it.enableReadingRules,
                                    enablePolyphoneRules = v
                                )
                            }
                        },
                        onImportClick = {
                            pendingImportKind = ImportedPackKind.READING_POLYPHONE
                            singleKindLauncher.launch(arrayOf("application/zip", "text/yaml", "*/*"))
                        },
                        onClearClick = { viewModel.clearRulePack(ImportedPackKind.READING_POLYPHONE) },
                        importing = importing
                    )

                    // 6) MultiTTS 语音包 / 声音池（离线 + 在线）
                    BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "6. 导入语音包 / 声音池",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.textPrimary
                                    )
                                    Text(
                                        text = "支持 MultiTTS 离线/在线 .zip、config.yaml、voice_pool.yaml",
                                        fontSize = 11.sp,
                                        color = palette.textSecondary
                                    )
                                }
                                BentoMiniTag(
                                    text = if (voiceCount > 0) "共 $voiceCount（在线 $onlineVoiceCount）" else "0 音色",
                                    bgColor = if (voiceCount > 0) palette.statusGreenBg else palette.card,
                                    textColor = if (voiceCount > 0) palette.statusGreen else palette.textSecondary
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(
                                    onClick = onImportVoicePack,
                                    modifier = Modifier.weight(1.3f),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("导入语音包", fontSize = 12.sp)
                                }
                                OutlinedButton(
                                    onClick = onGoVoicesTab,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.RecordVoiceOver, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("管理音色池", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            // 3. Audios 音效行为细节控制卡
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.GraphicEq, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                    Text("音效触发与音量调节", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                }
                Spacer(Modifier.height(8.dp))
                BentoSwitchRow(
                    title = "总开关：启用本地导入音效植入",
                    subtitle = "关闭或未导入时直接整段直通原版 MultiTTS，不破坏原版内置音效",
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

            // 4. 朗读修正与断句保护卡
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("朗读修正与断句保护", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(8.dp))
                BentoSwitchRow(
                    title = "安全断句保护（防“摄像头”拆词停顿）",
                    subtitle = "屏蔽头/tóu 等带尾随空格拆词规则，保护短引号与 <<角色名>>",
                    checked = settings.enableProsodyProtection,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableProsodyProtection = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "启用外部导入朗读替换规则",
                    subtitle = "仅在你导入时间/多音词规则后生效，且自动保护 <<角色名>> 标签",
                    checked = settings.enableReadingRules,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(enableReadingRules = v) } }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.border)
                BentoSwitchRow(
                    title = "允许拉丁拼音多音词（${stats.polyphonePinyinCount} 条）",
                    subtitle = "关闭可防非微软音色遇 dōu/fà 异常停顿；若纯用微软离线可按需开启",
                    checked = settings.allowLatinPinyinRules,
                    onCheckedChange = { v -> viewModel.updateSettings { it.copy(allowLatinPinyinRules = v) } }
                )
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

            // 6. 单句实时预演诊断 + <<角色名>> 标注输出验证
            BentoCard(contentPadding = PaddingValues(16.dp)) {
                Text("单句实时预演与 <<角色名>> 标注验证", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = sampleText,
                    onValueChange = { sampleText = it },
                    label = { Text("输入测试文本（验证角色标注、音效、摄像头断句、日期金额）") },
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
                    Text("诊断耗时 ${p.elapsedMs} ms · 命中本地音效 ${p.extractedEffects.size} 个", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.accent)
                    if (p.markupAnnotatedText.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text("直通 MultiTTS 的原生标注预览：", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                        Spacer(Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.accentSoft)
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = p.markupAnnotatedText,
                                fontSize = 12.sp,
                                color = palette.textPrimary,
                                lineHeight = 18.sp
                            )
                        }
                    }
                    if (p.extractedEffects.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            p.extractedEffects.forEach { ef ->
                                BentoMiniTag("${ef.displayName} (${ef.mp3FileName})", palette.statusGreenBg, palette.statusGreen)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("逐片角色拆分明细：", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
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
private fun IndependentImportItemCard(
    title: String,
    desc: String,
    countBadge: String,
    isLoaded: Boolean,
    enabled: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onImportClick: () -> Unit,
    onClearClick: () -> Unit,
    importing: Boolean
) {
    val palette = LocalBentoPalette.current
    BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = palette.textPrimary)
                    Text(desc, fontSize = 11.sp, color = palette.textSecondary)
                }
                Spacer(Modifier.width(6.dp))
                BentoMiniTag(
                    text = countBadge,
                    bgColor = if (isLoaded) palette.accentSoft else palette.card,
                    textColor = if (isLoaded) palette.accent else palette.textSecondary
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = onImportClick,
                    enabled = !importing,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (isLoaded) "替换导入" else "选择导入", fontSize = 12.sp)
                }
                if (isLoaded) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = palette.card,
                        border = BorderStroke(1.dp, palette.border),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onClearClick)
                    ) {
                        Text(
                            text = "清空",
                            fontSize = 12.sp,
                            color = palette.danger,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (enabled) "启用" else "停用",
                    fontSize = 11.sp,
                    color = if (enabled) palette.accent else palette.textMuted
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled
                )
            }
        }
    }
}
