package com.multitts.assigner.ui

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.proxy.rules.AdFilterLogEntry
import com.multitts.assigner.proxy.rules.AdWhitelistEntry
import com.multitts.assigner.proxy.rules.CustomAdFilterRule
import com.multitts.assigner.proxy.rules.NoiseAction
import com.multitts.assigner.proxy.rules.NoiseConfidence
import com.multitts.assigner.proxy.rules.NoiseFilterResult
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoMiniTag
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoSubPageScaffold
import com.multitts.assigner.ui.components.BentoSwitchRow
import com.multitts.assigner.ui.theme.LocalBentoPalette
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class AdSettingsTab(val label: String) {
    RULES("规则与白名单"),
    LOGS("拦截记录"),
    TESTER("试测台")
}

/**
 * 二级页（更多 -> 广告与非正文过滤）：
 *   1. 总开关与 4 项精细分类开关（盗版网址广告 / 作者话术 / 标题感谢后缀 / 本地 LLM 灰色复核）；
 *   2. 自定义屏蔽规则（支持正则、整段跳过或局部删减）与防误杀白名单管理；
 *   3. 实时拦截/局部删减记录回看，支持一键「误杀加白」；
 *   4. 粘贴任意小说段落或章节标题的实时试测框，立即预览分级与清洗前后效果。
 */
@Composable
fun AdFilterSettingsScreen(
    viewModel: ProxyViewModel,
    onBack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val settings by viewModel.settings.collectAsState()
    val customRules by viewModel.adCustomRules.collectAsState()
    val whitelist by viewModel.adWhitelist.collectAsState()
    val recentLogs by viewModel.adRecentLogs.collectAsState()

    var activeTab by remember { mutableStateOf(AdSettingsTab.RULES) }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<CustomAdFilterRule?>(null) }
    var showAddWhitelistDialog by remember { mutableStateOf(false) }
    var quickWhitelistSeed by remember { mutableStateOf<String?>(null) }

    var testInput by remember {
        mutableStateOf(
            "第128章 午夜来电（感谢盟主清风的打赏，求月票！）\n" +
                "他猛地推开房门，走廊里一片漆黑。请记住本书首发域名：www.rulianshi.cc。入殓师灵异录手机版阅读网址：m.rulianshi.cc\n" +
                "杨间皱眉道：“我在 www.ghostforum.com 上看到过这张照片。”"
        )
    }
    var testResults by remember { mutableStateOf<List<NoiseFilterResult>>(emptyList()) }
    var treatAsBoundary by remember { mutableStateOf(false) }

    BentoSubPageScaffold(
        title = "广告与非正文过滤",
        onBack = onBack
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. 总开关与分项控制
            item {
                BentoCard {
                    BentoSwitchRow(
                        title = "启用广告与非正文自动过滤",
                        subtitle = "听书时自动跳过广告段、局部剥离正文插播网址与标题感谢后缀；已导入预标注剧本中的清洗表 c 优先命中",
                        checked = settings.enableAdAndNoiseFilter,
                        onCheckedChange = { checked ->
                            viewModel.updateAdFilterSettings { it.copy(enableAdAndNoiseFilter = checked) }
                        }
                    )
                    if (settings.enableAdAndNoiseFilter) {
                        HorizontalDivider(color = palette.border, thickness = 0.8.dp, modifier = Modifier.padding(vertical = 8.dp))
                        BentoSwitchRow(
                            title = "盗版网址 / 域名 / 推广引流广告",
                            subtitle = "识别 www / m. / 混淆拆字域名、“首发域名”“手机版阅读网址”“笔趣阁”等，支持整段跳过与段内子句剥离",
                            checked = settings.enableAdUrlFilter,
                            onCheckedChange = { checked ->
                                viewModel.updateAdFilterSettings { it.copy(enableAdUrlFilter = checked) }
                            }
                        )
                        HorizontalDivider(color = palette.border, thickness = 0.8.dp, modifier = Modifier.padding(vertical = 8.dp))
                        BentoSwitchRow(
                            title = "作者非剧情话术（求票 / 感言 / 本章完）",
                            subtitle = "跳过或剥离 PS、作者有话说、求月票/订阅/推荐、感谢打赏与书友群号（引号剧情内保守送灰区）",
                            checked = settings.enableAuthorNoteFilter,
                            onCheckedChange = { checked ->
                                viewModel.updateAdFilterSettings { it.copy(enableAuthorNoteFilter = checked) }
                            }
                        )
                        HorizontalDivider(color = palette.border, thickness = 0.8.dp, modifier = Modifier.padding(vertical = 8.dp))
                        BentoSwitchRow(
                            title = "章节标题感谢 / 加更后缀净化",
                            subtitle = "剥离标题括号内外附加的“感谢盟主 / 感谢礼物 / 白银盟加更 / 求月票 / 二合一”，保留干净章节名",
                            checked = settings.enableChapterTitleSuffixFilter,
                            onCheckedChange = { checked ->
                                viewModel.updateAdFilterSettings { it.copy(enableChapterTitleSuffixFilter = checked) }
                            }
                        )
                        HorizontalDivider(color = palette.border, thickness = 0.8.dp, modifier = Modifier.padding(vertical = 8.dp))
                        val hasInstalledGguf = remember(settings.ggufModelPath) {
                            val p = settings.ggufModelPath.trim()
                            p.isNotEmpty() && runCatching { File(p).let { it.exists() && it.isFile && it.length() > 0L } }.getOrDefault(false)
                        }
                        BentoSwitchRow(
                            title = "本地 GGUF 模型复核灰色可疑句",
                            subtitle = if (hasInstalledGguf) {
                                "已检测到本地模型（${settings.ggufModelName.ifBlank { File(settings.ggufModelPath).name }}），灰色可疑句将顺带复核（超时则保守朗读）"
                            } else {
                                "检测到未安装本地小模型（GGUF），当前自动跳过本地复核，仅使用内置规则与预标注"
                            },
                            checked = settings.enableLocalLlmNoiseReview,
                            onCheckedChange = { checked ->
                                viewModel.updateAdFilterSettings { it.copy(enableLocalLlmNoiseReview = checked) }
                            }
                        )
                    }
                }
            }

            // 2. 分页切换栏
            item {
                BentoSegmentedBar(
                    items = AdSettingsTab.entries,
                    selected = activeTab,
                    labelProvider = { tab ->
                        when (tab) {
                            AdSettingsTab.RULES -> "规则 (${customRules.size + whitelist.size})"
                            AdSettingsTab.LOGS -> "拦截记录 (${recentLogs.size})"
                            AdSettingsTab.TESTER -> "实时试测"
                        }
                    },
                    onSelect = { activeTab = it }
                )
            }

            when (activeTab) {
                AdSettingsTab.RULES -> {
                    // 自定义屏蔽规则区
                    item {
                        BentoCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "自定义屏蔽规则",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp,
                                        color = palette.textPrimary
                                    )
                                    Text(
                                        text = "遇到特定站点的冷门广告模板，可手动补充关键词或正则",
                                        fontSize = 12.sp,
                                        color = palette.textSecondary
                                    )
                                }
                                FilledTonalButton(
                                    onClick = { showAddRuleDialog = true },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("新增", fontSize = 12.sp)
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            if (customRules.isEmpty()) {
                                BentoNestedTile(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        text = "暂无自定义屏蔽规则（内置规则已覆盖常见盗版域名、混淆网址、作者求票与标题感谢后缀）",
                                        fontSize = 12.sp,
                                        color = palette.textSecondary,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    customRules.forEach { rule ->
                                        BentoNestedTile(modifier = Modifier.fillMaxWidth()) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Text(
                                                            text = rule.name.ifBlank { rule.pattern },
                                                            fontWeight = FontWeight.SemiBold,
                                                            fontSize = 13.sp,
                                                            color = palette.textPrimary,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        BentoMiniTag(
                                                            text = if (rule.wholeParagraph) "整段跳过" else "局部删减",
                                                            bgColor = palette.accentSoft,
                                                            textColor = palette.accent
                                                        )
                                                        if (rule.isRegex) {
                                                            BentoMiniTag(text = "正则")
                                                        }
                                                    }
                                                    Spacer(Modifier.height(2.dp))
                                                    Text(
                                                        text = rule.pattern,
                                                        fontSize = 11.sp,
                                                        color = palette.textSecondary,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                Switch(
                                                    checked = rule.enabled,
                                                    onCheckedChange = { en -> viewModel.toggleCustomAdRule(rule.id, en) }
                                                )
                                                IconButton(
                                                    onClick = { editingRule = rule },
                                                    modifier = Modifier.size(32.dp)
                                                ) {
                                                    Icon(Icons.Default.Edit, contentDescription = "编辑", modifier = Modifier.size(16.dp), tint = palette.textSecondary)
                                                }
                                                IconButton(
                                                    onClick = { viewModel.deleteCustomAdRule(rule.id) },
                                                    modifier = Modifier.size(32.dp)
                                                ) {
                                                    Icon(Icons.Default.DeleteOutline, contentDescription = "删除", modifier = Modifier.size(16.dp), tint = palette.danger)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 防误杀白名单区
                    item {
                        BentoCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "防误杀白名单",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp,
                                        color = palette.textPrimary
                                    )
                                    Text(
                                        text = "命中白名单词组或正则的段落将无条件保留原文，永不被自动删减",
                                        fontSize = 12.sp,
                                        color = palette.textSecondary
                                    )
                                }
                                FilledTonalButton(
                                    onClick = {
                                        quickWhitelistSeed = null
                                        showAddWhitelistDialog = true
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("添加", fontSize = 12.sp)
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            if (whitelist.isEmpty()) {
                                BentoNestedTile(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        text = "暂无白名单条目。若在「拦截记录」中发现正常剧情被误删，可一键加入白名单。",
                                        fontSize = 12.sp,
                                        color = palette.textSecondary,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    whitelist.forEach { wl ->
                                        BentoNestedTile(modifier = Modifier.fillMaxWidth()) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Text(
                                                            text = wl.phrase,
                                                            fontWeight = FontWeight.Medium,
                                                            fontSize = 13.sp,
                                                            color = palette.textPrimary,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        if (wl.isRegex) {
                                                            BentoMiniTag(text = "正则")
                                                        }
                                                    }
                                                }
                                                Switch(
                                                    checked = wl.enabled,
                                                    onCheckedChange = { en -> viewModel.toggleAdWhitelist(wl.id, en) }
                                                )
                                                IconButton(
                                                    onClick = { viewModel.deleteAdWhitelist(wl.id) },
                                                    modifier = Modifier.size(32.dp)
                                                ) {
                                                    Icon(Icons.Default.DeleteOutline, contentDescription = "删除", modifier = Modifier.size(16.dp), tint = palette.danger)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                AdSettingsTab.LOGS -> {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "最近实时拦截与局部删减记录（最多保留 80 条）",
                                fontSize = 12.sp,
                                color = palette.textSecondary
                            )
                            if (recentLogs.isNotEmpty()) {
                                TextButton(onClick = { viewModel.clearAdFilterLogs() }) {
                                    Text("清空记录", fontSize = 12.sp, color = palette.danger)
                                }
                            }
                        }
                    }
                    if (recentLogs.isEmpty()) {
                        item {
                            BentoCard {
                                Text(
                                    text = "暂未触发拦截记录",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    color = palette.textPrimary
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "听书过程中凡是自动跳过的广告、剥离的正文网址或标题感谢后缀，都会实时记录到这里方便核对与一键加白。",
                                    fontSize = 12.sp,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    } else {
                        items(recentLogs, key = { it.id }) { log ->
                            AdFilterLogCard(
                                log = log,
                                onWhitelistClick = {
                                    quickWhitelistSeed = log.rawText.take(40)
                                    showAddWhitelistDialog = true
                                }
                            )
                        }
                    }
                }

                AdSettingsTab.TESTER -> {
                    item {
                        BentoCard {
                            Text(
                                text = "实时粘贴试测台",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = palette.textPrimary
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "每行按一个独立段落评估，可同时测试章节标题、段尾/正文插播广告与灰色可疑句分流效果。",
                                fontSize = 12.sp,
                                color = palette.textSecondary
                            )
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(
                                value = testInput,
                                onValueChange = { testInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 4,
                                maxLines = 8,
                                label = { Text("粘贴测试文本（按行分段）") }
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { treatAsBoundary = !treatAsBoundary },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = treatAsBoundary,
                                    onCheckedChange = { treatAsBoundary = it },
                                    colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                )
                                Text(
                                    text = "模拟位于章节开头/结尾（激活章末作者碎碎念灰区检测）",
                                    fontSize = 12.sp,
                                    color = palette.textSecondary
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = {
                                    testResults = viewModel.previewAdFilterLines(testInput, treatAsBoundary)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("运行检测预览", fontWeight = FontWeight.Bold)
                            }

                            if (testResults.isNotEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    testResults.forEachIndexed { idx, res ->
                                        BentoNestedTile(modifier = Modifier.fillMaxWidth()) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        text = "第 ${idx + 1} 段",
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 12.sp,
                                                        color = palette.textPrimary
                                                    )
                                                    val tagBg = when {
                                                        res.action == NoiseAction.SKIP -> palette.danger.copy(alpha = 0.14f)
                                                        res.action == NoiseAction.TRIM -> palette.amber.copy(alpha = 0.18f)
                                                        res.isSuspectForReview -> palette.accentSoft
                                                        else -> palette.statusGreenBg
                                                    }
                                                    val tagColor = when {
                                                        res.action == NoiseAction.SKIP -> palette.danger
                                                        res.action == NoiseAction.TRIM -> palette.amber
                                                        res.isSuspectForReview -> palette.accent
                                                        else -> palette.statusGreen
                                                    }
                                                    val badgeText = when {
                                                        res.action == NoiseAction.SKIP -> "整段跳过"
                                                        res.action == NoiseAction.TRIM -> "局部删减"
                                                        res.isSuspectForReview -> "灰色可疑（交大模型复核）"
                                                        else -> "保留原文"
                                                    }
                                                    BentoMiniTag(text = badgeText, bgColor = tagBg, textColor = tagColor)
                                                }
                                                Text(
                                                    text = "原文：${res.rawText}",
                                                    fontSize = 12.sp,
                                                    color = palette.textSecondary
                                                )
                                                if (res.action == NoiseAction.TRIM) {
                                                    Text(
                                                        text = "朗读：${res.cleanedText}",
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = palette.statusGreen
                                                    )
                                                } else if (res.action == NoiseAction.SKIP) {
                                                    Text(
                                                        text = "朗读：（已整段静音跳过）",
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = palette.danger
                                                    )
                                                }
                                                if (res.reason.isNotBlank() || res.suspectReason.isNotBlank()) {
                                                    Text(
                                                        text = "依据：${listOf(res.reason, res.suspectReason).filter { it.isNotBlank() }.distinct().joinToString("；")}",
                                                        fontSize = 11.sp,
                                                        color = palette.textMuted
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
        }
    }

    if (showAddRuleDialog || editingRule != null) {
        CustomAdRuleEditorDialog(
            initial = editingRule,
            onDismiss = {
                showAddRuleDialog = false
                editingRule = null
            },
            onSave = { name, pattern, isRegex, wholePara ->
                val cur = editingRule
                if (cur == null) {
                    viewModel.addCustomAdRule(name, pattern, isRegex, wholePara)
                } else {
                    viewModel.updateCustomAdRule(
                        cur.copy(
                            name = name,
                            pattern = pattern,
                            isRegex = isRegex,
                            wholeParagraph = wholePara
                        )
                    )
                }
                showAddRuleDialog = false
                editingRule = null
            }
        )
    }

    if (showAddWhitelistDialog) {
        WhitelistEditorDialog(
            initialPhrase = quickWhitelistSeed.orEmpty(),
            onDismiss = {
                showAddWhitelistDialog = false
                quickWhitelistSeed = null
            },
            onSave = { phrase, isRegex ->
                viewModel.addAdWhitelist(phrase, isRegex)
                showAddWhitelistDialog = false
                quickWhitelistSeed = null
            }
        )
    }
}

@Composable
private fun AdFilterLogCard(
    log: AdFilterLogEntry,
    onWhitelistClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val timeStr = remember(log.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(log.timestampMs))
    }
    BentoCard(contentPadding = PaddingValues(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                BentoMiniTag(
                    text = log.action.label,
                    bgColor = if (log.action == NoiseAction.SKIP) palette.danger.copy(alpha = 0.14f) else palette.amber.copy(alpha = 0.18f),
                    textColor = if (log.action == NoiseAction.SKIP) palette.danger else palette.amber
                )
                BentoMiniTag(text = log.source)
                Text(
                    text = "${log.bookName} · $timeStr",
                    fontSize = 11.sp,
                    color = palette.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                onClick = onWhitelistClick,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(Icons.Default.VerifiedUser, contentDescription = null, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(4.dp))
                Text("误杀加白", fontSize = 11.sp)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "原文：${log.rawText}",
            fontSize = 12.sp,
            color = palette.textSecondary
        )
        if (log.action == NoiseAction.TRIM && log.cleanedText.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = "留存：${log.cleanedText}",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = palette.statusGreen
            )
        }
        if (log.reason.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = "原因：${log.reason}",
                fontSize = 11.sp,
                color = palette.textMuted
            )
        }
    }
}

@Composable
private fun CustomAdRuleEditorDialog(
    initial: CustomAdFilterRule?,
    onDismiss: () -> Unit,
    onSave: (name: String, pattern: String, isRegex: Boolean, wholeParagraph: Boolean) -> Unit
) {
    val palette = LocalBentoPalette.current
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var pattern by remember(initial) { mutableStateOf(initial?.pattern.orEmpty()) }
    var isRegex by remember(initial) { mutableStateOf(initial?.isRegex ?: false) }
    var wholeParagraph by remember(initial) { mutableStateOf(initial?.wholeParagraph ?: false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(22.dp),
        title = {
            Text(
                text = if (initial == null) "新增自定义屏蔽规则" else "编辑自定义屏蔽规则",
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        },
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
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = { Text(if (isRegex) "正则表达式" else "需屏蔽的关键词 / 网址片段") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { wholeParagraph = !wholeParagraph },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = wholeParagraph,
                        onCheckedChange = { wholeParagraph = it },
                        colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                    )
                    Text("命中后整段跳过（不勾选则仅删去匹配片段）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { isRegex = !isRegex },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = isRegex,
                        onCheckedChange = { isRegex = it },
                        colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                    )
                    Text("使用正则表达式匹配", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = pattern.isNotBlank(),
                onClick = { onSave(name, pattern, isRegex, wholeParagraph) }
            ) {
                Text("保存", color = palette.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun WhitelistEditorDialog(
    initialPhrase: String,
    onDismiss: () -> Unit,
    onSave: (phrase: String, isRegex: Boolean) -> Unit
) {
    val palette = LocalBentoPalette.current
    var phrase by remember(initialPhrase) { mutableStateOf(initialPhrase) }
    var isRegex by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(22.dp),
        title = {
            Text("添加防误杀白名单", fontWeight = FontWeight.Bold, color = palette.textPrimary)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "只要段落中包含该词组或命中正则，听书与导出都将无条件保留原文。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
                OutlinedTextField(
                    value = phrase,
                    onValueChange = { phrase = it },
                    label = { Text(if (isRegex) "白名单正则表达式" else "受保护的关键词或片段") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { isRegex = !isRegex },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = isRegex,
                        onCheckedChange = { isRegex = it },
                        colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                    )
                    Text("按正则表达式匹配", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = phrase.isNotBlank(),
                onClick = { onSave(phrase, isRegex) }
            ) {
                Text("加入白名单", color = palette.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
