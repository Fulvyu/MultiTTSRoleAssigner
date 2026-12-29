package com.multitts.assigner.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.engine.BookExportFormat
import com.multitts.assigner.engine.BookExportOptions
import com.multitts.assigner.engine.BookExportResult
import com.multitts.assigner.engine.HardDialogueFilterMode
import com.multitts.assigner.engine.HardDialogueLayoutMode
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.StatusTagChip
import com.multitts.assigner.ui.theme.LocalBentoPalette

/**
 * 书籍资源与疑难对话定位包导出配置弹窗（阅读联动页与角色管理页共用）。
 */
@Composable
fun BookExportOptionsDialog(
    bookTitle: String,
    isLegadoSource: Boolean,
    totalChapters: Int,
    durChapterIndex: Int = 0,
    initialFormat: BookExportFormat = BookExportFormat.PREANNOTATE_BUNDLE,
    onDismiss: () -> Unit,
    onConfirm: (BookExportOptions) -> Unit
) {
    val palette = LocalBentoPalette.current
    val safeTotal = totalChapters.coerceAtLeast(1)
    val safeCur = (durChapterIndex + 1).coerceIn(1, safeTotal)

    var format by remember { mutableStateOf(initialFormat) }
    var rangeMode by remember { mutableStateOf(LegadoRangeMode.FULL_BOOK) }
    var customStartText by remember { mutableStateOf("1") }
    var customEndText by remember { mutableStateOf(if (totalChapters > 0) safeTotal.toString() else "100") }
    var includeTxt by remember { mutableStateOf(true) }
    var includeEpub by remember { mutableStateOf(false) }
    var includeRoles by remember { mutableStateOf(true) }
    var cleanAdAndTitleNoise by remember { mutableStateOf(true) }
    var includeNoiseSuspects by remember { mutableStateOf(true) }
    var filterMode by remember { mutableStateOf(HardDialogueFilterMode.STRICT_SAFE) }
    var layoutMode by remember { mutableStateOf(HardDialogueLayoutMode.BOTH) }
    var chunkSizeChapters by remember { mutableStateOf(0) }

    val availableRanges = remember(isLegadoSource) {
        if (isLegadoSource) {
            listOf(
                LegadoRangeMode.FULL_BOOK,
                LegadoRangeMode.AROUND_CURRENT,
                LegadoRangeMode.READ_SO_FAR,
                LegadoRangeMode.CUSTOM
            )
        } else {
            listOf(
                LegadoRangeMode.FULL_BOOK,
                LegadoRangeMode.CUSTOM
            )
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(24.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "导出资源与预标注定位包",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                Text(
                    text = if (isLegadoSource) {
                        "《$bookTitle》 · 直抓阅读净化正文（读至第 $safeCur/$safeTotal 章）"
                    } else {
                        "《$bookTitle》 · 本地原书导出与疑难定位"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "1. 导出内容",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                BookExportFormat.entries.forEach { item ->
                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp,
                        onClick = { format = item }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = format == item,
                                onClick = { format = item },
                                colors = RadioButtonDefaults.colors(selectedColor = palette.accent)
                            )
                            Column {
                                Text(
                                    text = item.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = item.desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "2. 章节范围",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                BentoSegmentedBar(
                    items = availableRanges,
                    selected = rangeMode,
                    labelProvider = { m ->
                        when (m) {
                            LegadoRangeMode.FULL_BOOK -> "全本"
                            LegadoRangeMode.AROUND_CURRENT -> "进度附近"
                            LegadoRangeMode.READ_SO_FAR -> "已读章节"
                            LegadoRangeMode.CUSTOM -> "自定义"
                            else -> m.label
                        }
                    },
                    onSelect = { rangeMode = it }
                )

                if (rangeMode == LegadoRangeMode.CUSTOM) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customStartText,
                            onValueChange = { s -> customStartText = s.filter { it.isDigit() } },
                            label = { Text("起始章") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        Text("~", color = palette.textSecondary)
                        OutlinedTextField(
                            value = customEndText,
                            onValueChange = { s -> customEndText = s.filter { it.isDigit() } },
                            label = { Text("结束章") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                if (format != BookExportFormat.PREANNOTATE_BUNDLE) {
                    Text(
                        text = "3. 广告与标题清洗",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { cleanAdAndTitleNoise = !cleanAdAndTitleNoise }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = cleanAdAndTitleNoise,
                                onCheckedChange = { cleanAdAndTitleNoise = it },
                                colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                            )
                            Text(
                                "同步清洗高置信广告链接、标题感谢后缀及已导入的预标注删减",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textPrimary
                            )
                        }
                    }
                }

                if (format == BookExportFormat.PREANNOTATE_BUNDLE) {
                    Text(
                        text = "3. 素材包内含资源",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                        Column(modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { includeTxt = !includeTxt },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = includeTxt,
                                    onCheckedChange = { includeTxt = it },
                                    colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                )
                                Text("纯净 TXT 正文（推荐，与阅读听书同源）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { includeEpub = !includeEpub },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = includeEpub,
                                    onCheckedChange = { includeEpub = it },
                                    colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                )
                                Text("标准 EPUB 电子书（带目录与分章）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { includeRoles = !includeRoles },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = includeRoles,
                                    onCheckedChange = { includeRoles = it },
                                    colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                )
                                Text("当前角色表 roles.yaml（如本书已识别角色）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { cleanAdAndTitleNoise = !cleanAdAndTitleNoise },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = cleanAdAndTitleNoise,
                                    onCheckedChange = { cleanAdAndTitleNoise = it },
                                    colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                )
                                Text("导出 TXT/EPUB 时同步清洗高置信广告与标题后缀", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { includeNoiseSuspects = !includeNoiseSuspects },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = includeNoiseSuspects,
                                    onCheckedChange = { includeNoiseSuspects = it },
                                    colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                )
                                Text("标出灰色难分清广告/作者话术 [#N章.序] 交大模型裁决", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                            }
                        }
                    }

                    Text(
                        text = "4. 疑难对话筛选严格度",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    BentoSegmentedBar(
                        items = HardDialogueFilterMode.entries,
                        selected = filterMode,
                        labelProvider = { m ->
                            when (m) {
                                HardDialogueFilterMode.STRICT_SAFE -> "严格稳妥"
                                HardDialogueFilterMode.HARD_ONLY -> "极速强疑难"
                                HardDialogueFilterMode.ALL_DIALOGUES -> "全量对话"
                            }
                        },
                        onSelect = { filterMode = it }
                    )
                    Text(
                        text = filterMode.desc,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )

                    Text(
                        text = "5. 定位文件呈现方式",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    HardDialogueLayoutMode.entries.forEach { layout ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { layoutMode = layout },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = layoutMode == layout,
                                onClick = { layoutMode = layout },
                                colors = RadioButtonDefaults.colors(selectedColor = palette.accent)
                            )
                            Column {
                                Text(
                                    text = layout.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = layout.desc,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }

                    Text(
                        text = "6. 定位文件按章分片（超长小说推荐）",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    BentoSegmentedBar(
                        items = listOf(0, 50, 100),
                        selected = chunkSizeChapters,
                        labelProvider = { sz -> if (sz == 0) "整本单文件" else "每 ${sz} 章一片" },
                        onSelect = { chunkSizeChapters = it }
                    )
                    Text(
                        text = if (chunkSizeChapters == 0) {
                            "所有章节合并输出在单个定位文件内（含内置提示词与 pack_v2_script.py）。"
                        } else {
                            "在 parts/ 目录下每 $chunkSizeChapters 章切为一个带提示词的小文件，方便多代理并行或拖入网页聊天框。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val start1 = customStartText.toIntOrNull()?.coerceAtLeast(1) ?: 1
                val end1 = customEndText.toIntOrNull()?.coerceAtLeast(start1) ?: maxOf(start1, safeTotal)
                onConfirm(
                    BookExportOptions(
                        format = format,
                        rangeMode = rangeMode,
                        customStartOneBased = start1,
                        customEndOneBased = end1,
                        bundleIncludeTxt = includeTxt,
                        bundleIncludeEpub = includeEpub,
                        bundleIncludeRoles = includeRoles,
                        filterMode = filterMode,
                        layoutMode = layoutMode,
                        chunkSizeChapters = chunkSizeChapters,
                        cleanAdAndTitleNoise = cleanAdAndTitleNoise,
                        includeNoiseSuspectsForPreannotate = includeNoiseSuspects
                    )
                )
            }) {
                Text("开始导出", color = palette.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/**
 * 资源/素材包导出完成弹窗：展示统计信息，并提供一键「另存为」和「直接分享」。
 */
@Composable
fun BookExportCompletedDialog(
    result: BookExportResult,
    onSaveToDevice: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val sizeBytes = remember(result.outputFile) {
        runCatching { result.outputFile.length() }.getOrDefault(0L)
    }
    val sizeLabel = remember(sizeBytes) {
        when {
            sizeBytes >= 1024L * 1024L -> "%.2f MB".format(sizeBytes / (1024.0 * 1024.0))
            sizeBytes >= 1024L -> "${(sizeBytes / 1024L).coerceAtLeast(1)} KB"
            else -> "$sizeBytes B"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = if (result.stoppedEarly) "已停止并导出已抓章节" else "资源导出完成",
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = result.suggestedFileName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        Text(
                            text = "文件体积：$sizeLabel · 成功导出 ${result.exportedChapters} 章" +
                                if (result.failedChapters > 0) "（跳过失败 ${result.failedChapters} 章）" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary
                        )
                        if (result.totalDialogues > 0) {
                            val savedPct = ((result.totalDialogues - result.hardDialogues) * 100 / result.totalDialogues)
                                .coerceIn(0, 100)
                            Text(
                                text = "疑难定位：筛出 ${result.hardDialogues} / ${result.totalDialogues} 条对白独白（跳过 ${savedPct}% 明确显式句）" +
                                    if (result.suspectNoiseCount > 0) " · 灰色可疑广告 ${result.suspectNoiseCount} 条" else "",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.accent
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onSaveToDevice,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, palette.border),
                        contentPadding = PaddingValues(vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp), tint = palette.textPrimary)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("保存到手机", color = palette.textPrimary, fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = onShare,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("直接分享", fontWeight = FontWeight.Bold)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = palette.textSecondary)
            }
        }
    )
}

/**
 * 导入外部预标注剧本后，若发现表外新角色（如新配角、网友1、羊皮纸等），弹出确认补录并自动配音窗口。
 */
@Composable
fun ScriptMissingRolesDialog(
    prompt: MainViewModel.ScriptMissingRolesPrompt,
    onConfirmAdd: (Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalBentoPalette.current
    var selected by remember(prompt) {
        mutableStateOf(prompt.missingRoles.map { it.name }.toSet())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = "发现 ${prompt.missingRoles.size} 个表外新角色",
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "导入的剧本中出现了《${prompt.bookTitle}》角色表尚未收录的说话人。勾选后将一键补录入库并按池自动分配不冲突音色：",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "已选 ${selected.size} / ${prompt.missingRoles.size}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accent
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(
                            onClick = { selected = prompt.missingRoles.map { it.name }.toSet() },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("全选", style = MaterialTheme.typography.labelMedium) }
                        TextButton(
                            onClick = { selected = emptySet() },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("全不选", style = MaterialTheme.typography.labelMedium) }
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(prompt.missingRoles, key = { it.name }) { item ->
                        val checked = item.name in selected
                        BentoNestedTile(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 12.dp,
                            onClick = {
                                selected = if (checked) selected - item.name else selected + item.name
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { next ->
                                            selected = if (next) selected + item.name else selected - item.name
                                        },
                                        colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                    )
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                StatusTagChip(text = "${item.count} 句")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected.isNotEmpty(),
                onClick = { onConfirmAdd(selected) }
            ) {
                Text("补录入库并配音 (${selected.size})", color = palette.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("暂不入库")
            }
        }
    )
}
