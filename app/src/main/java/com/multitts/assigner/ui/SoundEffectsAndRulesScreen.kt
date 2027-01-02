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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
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
import com.multitts.assigner.proxy.compat.SoundEffectPosition
import com.multitts.assigner.proxy.rules.EditableReadingRule
import com.multitts.assigner.proxy.rules.EditableSoundTriggerRule
import com.multitts.assigner.proxy.rules.ReadingRuleBucket
import com.multitts.assigner.proxy.rules.UserSoundEffectItem
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.components.BentoSwitchRow
import com.multitts.assigner.ui.theme.LocalBentoPalette
import kotlin.math.roundToInt

private enum class RuleFilterMode(val label: String) {
    ALL("全部"),
    ENABLED("已启用"),
    POLYPHONE("多音词"),
    DATETIME("日期/金额"),
    CUSTOM("自定义")
}

/**
 * 二级页（更多 -> 朗读修正与多音词规则）：
 * 按需导入 .zip / .yaml 规则或新建自定义纠偏，支持按分组/关键词搜索并逐条查看、开关、编辑和删除细则。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SoundEffectsAndRulesScreen(
    viewModel: ProxyViewModel,
    onBack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val stats by viewModel.soundRuleStats.collectAsState()
    val allRules by viewModel.readingRules.collectAsState()
    val misplacedCount by viewModel.misplacedReadingRuleCount.collectAsState()
    val preview by viewModel.rulePreview.collectAsState()
    val importing by viewModel.importingRules.collectAsState()
    val isAuditioning by viewModel.isAuditioning.collectAsState()

    var searchQuery by remember { mutableStateOf("") }
    var filterMode by remember { mutableStateOf(RuleFilterMode.ALL) }
    var selectedGroup by remember { mutableStateOf<String?>(null) }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<EditableReadingRule?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showPreviewPanel by remember { mutableStateOf(false) }
    var sampleText by remember {
        mutableStateOf(
            "请务必在2026-12-16 3:30pm前检查走廊上的摄像头，口袋里还剩￥500，他不禁叹了口气，转身走进了银行。"
        )
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importReadingRuleUris(uris)
        }
    }

    val distinctGroups = remember(allRules) {
        allRules.map { it.group.trim() }.filter { it.isNotEmpty() }.distinct().take(24)
    }

    val filteredRules = remember(allRules, searchQuery, filterMode, selectedGroup) {
        val q = searchQuery.trim()
        allRules.filter { r ->
            val matchFilter = when (filterMode) {
                RuleFilterMode.ALL -> true
                RuleFilterMode.ENABLED -> r.activate
                RuleFilterMode.POLYPHONE -> r.bucket == ReadingRuleBucket.POLYPHONE
                RuleFilterMode.DATETIME -> r.bucket == ReadingRuleBucket.DATETIME
                RuleFilterMode.CUSTOM -> r.bucket == ReadingRuleBucket.CUSTOM
            }
            val matchGroup = selectedGroup == null || r.group.trim() == selectedGroup
            val matchQuery = q.isEmpty() ||
                r.name.contains(q, ignoreCase = true) ||
                r.group.contains(q, ignoreCase = true) ||
                r.source.contains(q, ignoreCase = true) ||
                r.target.contains(q, ignoreCase = true)
            matchFilter && matchGroup && matchQuery
        }
    }

    val enabledCount = remember(allRules) { allRules.count { it.activate } }

    BentoSubPageScaffold(
        title = "朗读修正与多音词规则",
        onBack = onBack
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                BentoCard {
                    BentoSwitchRow(
                        title = "启用朗读修正与多音词规则",
                        subtitle = if (allRules.isEmpty()) {
                            "当前暂无规则，可导入 replaces.yaml / .zip 或手动新增"
                        } else {
                            "共 ${allRules.size} 条细则 · 已启用 $enabledCount 条（拦截高危空格 ${stats.polyphoneBlockedSpaceCount} 条）"
                        },
                        checked = settings.enableReadingRules,
                        onCheckedChange = { enabled ->
                            viewModel.setReadingRulesEnabled(enabled)
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { importLauncher.launch(arrayOf("*/*")) },
                            enabled = !importing,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = if (importing) "导入中..." else "导入规则",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        OutlinedButton(
                            onClick = { showAddRuleDialog = true },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("新增规则", maxLines = 1)
                        }
                        if (allRules.isNotEmpty() || stats.polyphoneSource != "未导入" || stats.datetimeSource != "未导入") {
                            OutlinedButton(
                                onClick = { showClearConfirm = true },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Text("清空", color = palette.danger, maxLines = 1)
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider(color = palette.border, thickness = 0.8.dp)
                    Spacer(Modifier.height(6.dp))
                    BentoSwitchRow(
                        title = "启用带声调拼音多音词",
                        subtitle = "关闭可避免部分 TTS 引擎将拼音字母逐个拼读",
                        checked = settings.allowLatinPinyinRules,
                        onCheckedChange = { enabled ->
                            viewModel.setAllowLatinPinyinRules(enabled)
                        }
                    )
                }
            }

            // 历史中招自救横幅：若检测到旧版本将多音字替换规则误归入音效触发规则，支持一键迁回或直接清空
            if (misplacedCount > 0) {
                item {
                    BentoCard(borderColor = palette.amber) {
                        Text(
                            text = "检测到 $misplacedCount 条疑似被旧版误归入「音效触发规则」的文本替换规则",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.amber
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "这些规则此前因文件内含“音效)”字样被错放进音效库导致本页显示为空且受音效开关控制。可一键迁回本页多音词列表统一管理，或直接清空。",
                            fontSize = 12.sp,
                            color = palette.textSecondary
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(
                                onClick = { viewModel.migrateMisplacedReadingRulesFromSoundTriggers() },
                                enabled = !importing,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("一键迁回多音词", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { viewModel.clearMisplacedSoundTriggerRules() },
                                enabled = !importing,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("直接清空", color = palette.danger, maxLines = 1)
                            }
                        }
                    }
                }
            }

            // 长句防变调保护（稳妥默认 45 字均衡拆片 + 逗号转句号 + 静音裁剪无缝拼接）
            item {
                BentoCard {
                    val thresholdOptions = listOf(35, 45, 60)
                    val currentThreshold = if (settings.longSentenceSplitThreshold in thresholdOptions) {
                        settings.longSentenceSplitThreshold
                    } else {
                        45
                    }
                    BentoSwitchRow(
                        title = "长句防变调保护（防尾音怪音）",
                        subtitle = "针对离线神经音色（如 BDeTTS 等）在长连续逗号句中段出现音调陡升或发飘：超过阈值时按逗号均衡拆片并以句号收尾，同时裁剪多余静音无缝拼接",
                        checked = settings.enableLongSentenceProsodyProtection,
                        onCheckedChange = { enabled ->
                            viewModel.updateSettings { it.copy(enableLongSentenceProsodyProtection = enabled) }
                        }
                    )
                    if (settings.enableLongSentenceProsodyProtection) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "单句触发拆片字数阈值（当前 > $currentThreshold 字时才均衡拆分）",
                            fontSize = 11.5.sp,
                            color = palette.textSecondary
                        )
                        Spacer(Modifier.height(6.dp))
                        BentoSegmentedBar(
                            items = thresholdOptions,
                            selected = currentThreshold,
                            labelProvider = { chars ->
                                when (chars) {
                                    35 -> "35 字 (精细)"
                                    45 -> "45 字 (推荐)"
                                    else -> "60 字 (宽松)"
                                }
                            },
                            onSelect = { chars ->
                                viewModel.updateSettings { it.copy(longSentenceSplitThreshold = chars) }
                            }
                        )
                    }
                }
            }

            // 可折叠：单句实时预演诊断
            item {
                BentoCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showPreviewPanel = !showPreviewPanel },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "单句规则预演与试听",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = palette.textPrimary
                            )
                            Text(
                                text = "输入包含多音词/日期/金额的句子，即时核对替换结果",
                                fontSize = 11.sp,
                                color = palette.textSecondary
                            )
                        }
                        Icon(
                            imageVector = if (showPreviewPanel) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = palette.textSecondary
                        )
                    }

                    if (showPreviewPanel) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = sampleText,
                            onValueChange = { sampleText = it },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2,
                            maxLines = 4,
                            label = { Text("测试文本") },
                            shape = RoundedCornerShape(12.dp)
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { viewModel.runRulePreview(sampleText) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("运行预演")
                            }
                            FilledTonalButton(
                                onClick = {
                                    if (isAuditioning) {
                                        viewModel.stopAudition()
                                    } else {
                                        viewModel.auditionCustomNovel(sampleText)
                                    }
                                },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    imageVector = if (isAuditioning) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (isAuditioning) "停止" else "试听")
                            }
                        }

                        preview?.let { p ->
                            Spacer(Modifier.height(8.dp))
                            BentoNestedTile {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "命中 ${p.traces.size} 条规则（耗时 ${p.elapsedMs}ms）",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.accent
                                    )
                                    Text(
                                        text = p.readingSegments.joinToString("") { it.second }.ifBlank { p.cleanedText },
                                        fontSize = 12.sp,
                                        color = palette.textPrimary
                                    )
                                    if (p.longSentenceSubChunks.size > 1) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = "长句防变调已均衡拆分为 ${p.longSentenceSubChunks.size} 片无缝合成：",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = palette.statusGreen
                                        )
                                        p.longSentenceSubChunks.forEachIndexed { idx, (chunkText, fromComma) ->
                                            val tag = if (fromComma) " [逗号→句号防翘调]" else ""
                                            Text(
                                                text = "  片${idx + 1} (${chunkText.length}字)$tag：$chunkText",
                                                fontSize = 11.sp,
                                                color = palette.textSecondary
                                            )
                                        }
                                    }
                                    if (p.traces.isNotEmpty()) {
                                        Spacer(Modifier.height(2.dp))
                                        p.traces.take(8).forEach { tr ->
                                            Text(
                                                text = "· [${tr.stage}] ${tr.ruleName}: ${tr.beforeSnippet} → ${tr.afterSnippet}",
                                                fontSize = 11.sp,
                                                color = palette.textSecondary,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 搜索框 + 分类与分组筛选
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        placeholder = { Text("搜索规则名、原词、替换词或分组...", fontSize = 13.sp) },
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

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(RuleFilterMode.entries) { mode ->
                            val selected = filterMode == mode && selectedGroup == null
                            Surface(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        filterMode = mode
                                        selectedGroup = null
                                    },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) palette.accent else palette.card,
                                border = BorderStroke(1.dp, if (selected) palette.accent else palette.border)
                            ) {
                                Text(
                                    text = mode.label,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) androidx.compose.ui.graphics.Color.White else palette.textSecondary
                                )
                            }
                        }
                        if (distinctGroups.size > 1) {
                            items(distinctGroups) { grp ->
                                val selected = selectedGroup == grp
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            selectedGroup = if (selected) null else grp
                                            if (!selected) filterMode = RuleFilterMode.ALL
                                        },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) palette.statusGreen else palette.card,
                                    border = BorderStroke(1.dp, if (selected) palette.statusGreen else palette.border)
                                ) {
                                    Text(
                                        text = grp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        color = if (selected) androidx.compose.ui.graphics.Color.White else palette.textSecondary
                                    )
                                }
                            }
                        }
                    }

                    if (allRules.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "显示 ${filteredRules.size} / ${allRules.size} 条细则 · 点击可修改",
                                fontSize = 11.sp,
                                color = palette.textSecondary,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 2.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (filteredRules.isNotEmpty()) {
                                Spacer(Modifier.width(8.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Surface(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable {
                                                viewModel.batchSetReadingRulesActive(filteredRules, true)
                                            },
                                        shape = RoundedCornerShape(10.dp),
                                        color = palette.accentSoft
                                    ) {
                                        Text(
                                            text = "本栏全开",
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = palette.accent
                                        )
                                    }
                                    Surface(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable {
                                                viewModel.batchSetReadingRulesActive(filteredRules, false)
                                            },
                                        shape = RoundedCornerShape(10.dp),
                                        color = palette.card,
                                        border = BorderStroke(1.dp, palette.border)
                                    ) {
                                        Text(
                                            text = "本栏全关",
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = palette.textSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (filteredRules.isEmpty()) {
                item {
                    BentoCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (allRules.isEmpty()) "暂无朗读修正与多音词规则" else "没有匹配的规则细则",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = palette.textPrimary
                            )
                            Text(
                                text = if (allRules.isEmpty()) {
                                    "支持导入 MultiTTS 的多音词 / 时间日期金额规则包（.zip 或 replaces.yaml），导入后可在此逐条查看与修改。"
                                } else {
                                    "请尝试更换搜索关键词或切换筛选分组。"
                                },
                                fontSize = 12.sp,
                                color = palette.textSecondary
                            )
                        }
                    }
                }
            } else {
                items(filteredRules, key = { it.id }) { rule ->
                    ReadingRuleDetailRow(
                        rule = rule,
                        onToggle = { viewModel.toggleReadingRule(rule) },
                        onEdit = { editingRule = rule },
                        onDelete = { viewModel.deleteReadingRule(rule) }
                    )
                }
            }
        }
    }

    if (showAddRuleDialog) {
        AddReadingRuleDialog(
            onDismiss = { showAddRuleDialog = false },
            onConfirm = { name, source, target, isRegex ->
                viewModel.addCustomReadingRule(name, source, target, isRegex)
                showAddRuleDialog = false
            }
        )
    }

    editingRule?.let { targetRule ->
        EditReadingRuleDialog(
            rule = targetRule,
            onDismiss = { editingRule = null },
            onSave = { name, group, source, target, isRegex, activate ->
                viewModel.updateReadingRule(targetRule, name, group, source, target, isRegex, activate)
                editingRule = null
            },
            onDelete = {
                viewModel.deleteReadingRule(targetRule)
                editingRule = null
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空全部朗读规则？") },
            text = {
                Text(
                    "将删除所有已导入的多音词规则、日期金额规则和自定义纠偏规则（不影响本地音效库与音色库）。",
                    fontSize = 13.sp,
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        viewModel.clearAllReadingRules()
                    }
                ) {
                    Text("确认清空", color = palette.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadingRuleDetailRow(
    rule: EditableReadingRule,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onEdit() },
        shape = RoundedCornerShape(16.dp),
        color = palette.card,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = rule.name.ifBlank { "${rule.source} → ${rule.target}" },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (rule.activate) palette.textPrimary else palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(3.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        BentoMiniTag(
                            text = rule.bucket.label,
                            bgColor = palette.accentSoft,
                            textColor = palette.accent
                        )
                        if (rule.group.isNotBlank() && rule.group != rule.bucket.label) {
                            BentoMiniTag(
                                text = rule.group,
                                bgColor = palette.nestedTile,
                                textColor = palette.textSecondary
                            )
                        }
                        if (rule.isRegex) {
                            BentoMiniTag(
                                text = "正则",
                                bgColor = palette.amberSoft,
                                textColor = palette.amber
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onEdit, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = "编辑",
                            tint = palette.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Default.DeleteOutline,
                            contentDescription = "删除",
                            tint = palette.danger,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    Switch(
                        checked = rule.activate,
                        onCheckedChange = { onToggle() }
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.nestedTile)
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "原文：${rule.source}",
                        fontSize = 11.5.sp,
                        color = palette.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "替换：${rule.target.ifEmpty { "(留空/删除)" }}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun AddReadingRuleDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, source: String, target: String, isRegex: Boolean) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var isRegex by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新增朗读修正规则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("规则名称（选填）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text("匹配原文 / 正则") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("替换为（读音或同音字）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("使用正则表达式", fontSize = 13.sp)
                    Switch(checked = isRegex, onCheckedChange = { isRegex = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = source.isNotEmpty(),
                onClick = { onConfirm(name.trim(), source, target, isRegex) }
            ) {
                Text("添加", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun EditReadingRuleDialog(
    rule: EditableReadingRule,
    onDismiss: () -> Unit,
    onSave: (name: String, group: String, source: String, target: String, isRegex: Boolean, activate: Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val palette = LocalBentoPalette.current
    var name by remember(rule.id) { mutableStateOf(rule.name) }
    var group by remember(rule.id) { mutableStateOf(rule.group) }
    var source by remember(rule.id) { mutableStateOf(rule.source) }
    var target by remember(rule.id) { mutableStateOf(rule.target) }
    var isRegex by remember(rule.id) { mutableStateOf(rule.isRegex) }
    var activate by remember(rule.id) { mutableStateOf(rule.activate) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑规则细则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("规则名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (rule.bucket != ReadingRuleBucket.CUSTOM) {
                    OutlinedTextField(
                        value = group,
                        onValueChange = { group = it },
                        label = { Text("分组") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text("匹配原文 / 正则") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("替换为") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("正则表达式", fontSize = 13.sp)
                    Switch(checked = isRegex, onCheckedChange = { isRegex = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("启用此规则", fontSize = 13.sp)
                    Switch(checked = activate, onCheckedChange = { activate = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = source.isNotEmpty(),
                onClick = { onSave(name.trim(), group.trim(), source, target, isRegex, activate) }
            ) {
                Text("保存", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDelete) {
                    Text("删除", color = palette.danger)
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}

private enum class SoundLibraryTab(val label: String) {
    AUDIO("音效音频"),
    TRIGGER_RULES("触发规则")
}

/**
 * 二级页（更多 -> 音效库）：
 * 统一管理独立导入的音效文件、音效包与触发规则（.zip / .yaml），支持逐条查看/编辑规则与按名称自动兜底匹配。
 */
@Composable
fun SoundEffectsLibraryScreen(
    viewModel: ProxyViewModel,
    onBack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val userSoundEffects by viewModel.userSoundEffects.collectAsState()
    val packAudioAssets by viewModel.packAudioAssets.collectAsState()
    val soundTriggerRules by viewModel.soundTriggerRules.collectAsState()
    val auditioningVoiceId by viewModel.auditioningVoiceId.collectAsState()
    val importing by viewModel.importingRules.collectAsState()

    var activeTab by remember { mutableStateOf(SoundLibraryTab.AUDIO) }
    var searchQuery by remember { mutableStateOf("") }
    var editTarget by remember { mutableStateOf<UserSoundEffectItem?>(null) }
    var onlyEnabledRules by remember { mutableStateOf(false) }
    var selectedRuleGroup by remember { mutableStateOf<String?>(null) }
    var showAddTriggerRuleDialog by remember { mutableStateOf(false) }
    var editingTriggerRule by remember { mutableStateOf<EditableSoundTriggerRule?>(null) }
    var showClearTriggerRulesConfirm by remember { mutableStateOf(false) }

    val importSfxLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importSoundEffectFiles(uris)
        }
    }

    val totalAudioCount = userSoundEffects.size + packAudioAssets.size
    val enabledRuleCount = remember(soundTriggerRules) { soundTriggerRules.count { it.activate } }
    val ruleGroups = remember(soundTriggerRules) {
        soundTriggerRules.map { it.group.trim() }.filter { it.isNotEmpty() }.distinct().take(24)
    }
    val filteredTriggerRules = remember(soundTriggerRules, searchQuery, onlyEnabledRules, selectedRuleGroup) {
        val q = searchQuery.trim()
        soundTriggerRules.filter { r ->
            val matchEnabled = !onlyEnabledRules || r.activate
            val matchGroup = selectedRuleGroup == null || r.group.trim() == selectedRuleGroup
            val matchQuery = q.isEmpty() ||
                r.name.contains(q, ignoreCase = true) ||
                r.group.contains(q, ignoreCase = true) ||
                r.source.contains(q, ignoreCase = true) ||
                r.target.contains(q, ignoreCase = true)
            matchEnabled && matchGroup && matchQuery
        }
    }

    BentoSubPageScaffold(
        title = "音效库",
        onBack = onBack
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            BentoSegmentedBar(
                items = SoundLibraryTab.entries,
                selected = activeTab,
                labelProvider = { tab ->
                    when (tab) {
                        SoundLibraryTab.AUDIO -> "${tab.label} ($totalAudioCount)"
                        SoundLibraryTab.TRIGGER_RULES -> "${tab.label} (${soundTriggerRules.size})"
                    }
                },
                onSelect = { activeTab = it }
            )

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                placeholder = {
                    Text(
                        if (activeTab == SoundLibraryTab.AUDIO) "搜索音效名称、触发词或文件名..."
                        else "搜索触发规则名称、分组、原文或目标音效...",
                        fontSize = 13.sp
                    )
                },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "清空", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            )

            BentoCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "音效相对音量 ${(settings.soundEffectVolume * 100).roundToInt()}%",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary
                    )
                    Text(
                        text = if (settings.soundEffectPosition == SoundEffectPosition.SENTENCE_START) "句首触发" else "句末触发",
                        fontSize = 11.sp,
                        color = palette.textSecondary
                    )
                }
                Slider(
                    value = settings.soundEffectVolume,
                    onValueChange = { v ->
                        viewModel.updateSettings { it.copy(soundEffectVolume = v.coerceIn(0.2f, 1.5f)) }
                    },
                    valueRange = 0.2f..1.5f
                )
                BentoSegmentedBar(
                    items = SoundEffectPosition.entries,
                    selected = settings.soundEffectPosition,
                    labelProvider = { pos ->
                        if (pos == SoundEffectPosition.SENTENCE_START) "句首触发" else "句末触发"
                    },
                    onSelect = { pos ->
                        viewModel.updateSettings { it.copy(soundEffectPosition = pos) }
                    }
                )
                Spacer(Modifier.height(8.dp))
                BentoSwitchRow(
                    title = "按音效名称自动匹配（兜底）",
                    subtitle = "轻量与增强模式均生效：无显式触发规则命中时，按音效名称关键词自动触发",
                    checked = settings.enableAutoSoundNameMatch,
                    onCheckedChange = { enabled ->
                        viewModel.updateSettings { it.copy(enableAutoSoundNameMatch = enabled) }
                    }
                )
            }

            if (activeTab == SoundLibraryTab.AUDIO) {
                Box(modifier = Modifier.weight(1f)) {
                    SoundEffectsLibrarySection(
                        userSoundEffects = userSoundEffects,
                        packAudioAssets = packAudioAssets,
                        searchQuery = searchQuery,
                        soundEffectsEnabled = settings.enableSoundEffects,
                        auditioningVoiceId = auditioningVoiceId,
                        onToggleSoundEffectsEnabled = { enabled ->
                            viewModel.updateSettings { it.copy(enableSoundEffects = enabled) }
                        },
                        onImportSoundEffects = { importSfxLauncher.launch(arrayOf("*/*")) },
                        onAuditionSoundEffect = { mp3, name -> viewModel.auditionSoundEffect(mp3, name) },
                        onStopAudition = { viewModel.stopAudition() },
                        onEditUserSoundEffect = { item -> editTarget = item },
                        onToggleUserSoundEffect = { item ->
                            viewModel.updateUserSoundEffect(
                                id = item.id,
                                displayName = item.displayName,
                                triggerKeywords = item.triggerKeywords,
                                enabled = !item.enabled
                            )
                        },
                        onDeleteUserSoundEffect = { id, name -> viewModel.deleteUserSoundEffect(id, name) },
                        onClearImportedSoundPack = { viewModel.clearImportedSoundPack() }
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                            Text(
                                text = if (soundTriggerRules.isEmpty()) {
                                    "当前未导入外部触发规则（仍可通过上方名称自动匹配或自由音效关键词触发）"
                                } else {
                                    "共 ${soundTriggerRules.size} 条触发规则 · 已启用 $enabledRuleCount 条"
                                },
                                fontSize = 12.sp,
                                color = palette.textSecondary
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilledTonalButton(
                                    onClick = { importSfxLauncher.launch(arrayOf("*/*")) },
                                    enabled = !importing,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                ) {
                                    Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        text = if (importing) "导入中..." else "导入触发规则",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                OutlinedButton(
                                    onClick = { showAddTriggerRuleDialog = true },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("新增规则", maxLines = 1)
                                }
                                if (soundTriggerRules.isNotEmpty()) {
                                    OutlinedButton(
                                        onClick = { showClearTriggerRulesConfirm = true },
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                    ) {
                                        Text("清空", color = palette.danger, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }

                    if (soundTriggerRules.isNotEmpty()) {
                        item {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item {
                                    FilterPillChip(
                                        label = "全部",
                                        selected = !onlyEnabledRules && selectedRuleGroup == null,
                                        onClick = {
                                            onlyEnabledRules = false
                                            selectedRuleGroup = null
                                        }
                                    )
                                }
                                item {
                                    FilterPillChip(
                                        label = "仅看已启用",
                                        selected = onlyEnabledRules,
                                        onClick = { onlyEnabledRules = !onlyEnabledRules }
                                    )
                                }
                                items(ruleGroups, key = { it }) { grp ->
                                    FilterPillChip(
                                        label = grp,
                                        selected = selectedRuleGroup == grp,
                                        onClick = {
                                            selectedRuleGroup = if (selectedRuleGroup == grp) null else grp
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (filteredTriggerRules.isEmpty()) {
                        item {
                            BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                                Text(
                                    text = if (soundTriggerRules.isEmpty()) {
                                        "可点上方「导入触发规则」选择 .zip / .yaml 规则文件（支持同时导入音效角色表与替换规则），或点「新增规则」手动编写。"
                                    } else {
                                        "未搜索到匹配的触发规则"
                                    },
                                    fontSize = 12.sp,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    } else {
                        items(filteredTriggerRules, key = { it.id }) { rule ->
                            SoundTriggerRuleRow(
                                rule = rule,
                                onToggle = { viewModel.toggleSoundTriggerRule(rule) },
                                onEdit = { editingTriggerRule = rule },
                                onDelete = { viewModel.deleteSoundTriggerRule(rule) }
                            )
                        }
                    }
                }
            }
        }
    }

    editTarget?.let { target ->
        EditSoundEffectDialog(
            item = target,
            onDismiss = { editTarget = null },
            onConfirm = { name, keywords ->
                viewModel.updateUserSoundEffect(target.id, name, keywords, target.enabled)
                editTarget = null
            }
        )
    }

    if (showAddTriggerRuleDialog) {
        AddSoundTriggerRuleDialog(
            onDismiss = { showAddTriggerRuleDialog = false },
            onConfirm = { name, group, source, target, isRegex ->
                viewModel.addSoundTriggerRule(name, group, source, target, isRegex)
                showAddTriggerRuleDialog = false
            }
        )
    }

    editingTriggerRule?.let { target ->
        EditSoundTriggerRuleDialog(
            rule = target,
            onDismiss = { editingTriggerRule = null },
            onSave = { name, group, source, targetText, isRegex, activate ->
                viewModel.updateSoundTriggerRule(target, name, group, source, targetText, isRegex, activate)
                editingTriggerRule = null
            },
            onDelete = {
                viewModel.deleteSoundTriggerRule(target)
                editingTriggerRule = null
            }
        )
    }

    if (showClearTriggerRulesConfirm) {
        AlertDialog(
            onDismissRequest = { showClearTriggerRulesConfirm = false },
            title = { Text("清空音效触发规则？") },
            text = { Text("将删除所有已导入和自定义的音效触发替换规则（不会删除已导入的音效音频文件）。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearTriggerRulesConfirm = false
                    viewModel.clearSoundTriggerRules()
                }) {
                    Text("确认清空", color = palette.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearTriggerRulesConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun FilterPillChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) palette.accentSoft else palette.card,
        border = BorderStroke(1.dp, if (selected) palette.accent else palette.border)
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) palette.accent else palette.textSecondary,
            maxLines = 1
        )
    }
}

@Composable
private fun SoundTriggerRuleRow(
    rule: EditableSoundTriggerRule,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = palette.card,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = rule.name,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (rule.activate) palette.textPrimary else palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        BentoMiniTag(text = rule.group)
                        if (rule.isRegex) {
                            BentoMiniTag(text = "正则", bgColor = palette.accentSoft, textColor = palette.accent)
                        }
                    }
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = "编辑", modifier = Modifier.size(16.dp), tint = palette.accent)
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.DeleteOutline, contentDescription = "删除", modifier = Modifier.size(16.dp), tint = palette.danger)
                }
                Switch(checked = rule.activate, onCheckedChange = { onToggle() })
            }
            Text(
                text = "匹配：${rule.source}",
                fontSize = 11.sp,
                color = palette.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "目标：${rule.target}",
                fontSize = 11.sp,
                color = palette.statusGreen,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun AddSoundTriggerRuleDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, group: String, source: String, target: String, isRegex: Boolean) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var group by remember { mutableStateOf("自定义触发") }
    var source by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var isRegex by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新增音效触发规则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("规则名称（如 雷声触发）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = group,
                    onValueChange = { group = it },
                    label = { Text("分组") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text("匹配文本 / 正则") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("替换为（如 \$0(雷声音效)）") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("正则表达式", fontSize = 13.sp)
                    Switch(checked = isRegex, onCheckedChange = { isRegex = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = source.isNotEmpty(),
                onClick = { onConfirm(name.trim(), group.trim(), source, target, isRegex) }
            ) {
                Text("添加", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun EditSoundTriggerRuleDialog(
    rule: EditableSoundTriggerRule,
    onDismiss: () -> Unit,
    onSave: (name: String, group: String, source: String, target: String, isRegex: Boolean, activate: Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val palette = LocalBentoPalette.current
    var name by remember(rule.id) { mutableStateOf(rule.name) }
    var group by remember(rule.id) { mutableStateOf(rule.group) }
    var source by remember(rule.id) { mutableStateOf(rule.source) }
    var target by remember(rule.id) { mutableStateOf(rule.target) }
    var isRegex by remember(rule.id) { mutableStateOf(rule.isRegex) }
    var activate by remember(rule.id) { mutableStateOf(rule.activate) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑音效触发规则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("规则名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = group,
                    onValueChange = { group = it },
                    label = { Text("分组") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text("匹配文本 / 正则") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("替换为") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("正则表达式", fontSize = 13.sp)
                    Switch(checked = isRegex, onCheckedChange = { isRegex = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("启用此规则", fontSize = 13.sp)
                    Switch(checked = activate, onCheckedChange = { activate = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = source.isNotEmpty(),
                onClick = { onSave(name.trim(), group.trim(), source, target, isRegex, activate) }
            ) {
                Text("保存", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDelete) {
                    Text("删除", color = palette.danger)
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
