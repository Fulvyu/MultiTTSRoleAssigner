package com.multitts.assigner.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.EngineStateEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoBridgeState
import com.multitts.assigner.data.model.LegadoConnectionMode
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoStatusHeroCard
import com.multitts.assigner.ui.components.StatusTagChip
import com.multitts.assigner.ui.theme.LocalBentoPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BooksScreen(
    books: List<BookProjectEntity>,
    voices: List<VoiceProfileEntity>,
    engines: List<EngineStateEntity>,
    activeBookId: Long? = null,
    onSetActiveBook: (Long) -> Unit = {},
    onImportBook: () -> Unit,
    onImportScriptToShelf: () -> Unit = {},
    onOpenBook: (Long) -> Unit,
    onExportBookZip: (Long) -> Unit,
    onShareBookZip: (Long) -> Unit,
    onDeleteBook: (Long) -> Unit,
    unreadableLocalBookIds: Set<Long> = emptySet(),
    onRelinkBookSource: (Long) -> Unit = {},
    // 合并「阅读」书架联动
    legadoState: LegadoBridgeState = LegadoBridgeState(),
    appSettings: AppSettings = AppSettings(),
    onRefreshLegado: () -> Unit = {},
    onUpdateLegadoConnection: (LegadoConnectionMode, String, String) -> Unit = { _, _, _ -> },
    onStartLegadoExtract: (LegadoBookInfo, LegadoRangeMode, Int, Int, ScanMode, VoiceSourceScope) -> Unit = { _, _, _, _, _, _ -> },
    onExportLegadoBook: (LegadoBookInfo, com.multitts.assigner.engine.BookExportOptions) -> Unit = { _, _ -> },
    // 后台扫描进行中横幅
    backgroundScanProgress: ScanProgress? = null,
    onRestoreScanDialog: () -> Unit = {},
    onStopBackgroundScan: () -> Unit = {}
) {
    val palette = LocalBentoPalette.current
    var pendingDeleteBook by remember { mutableStateOf<BookProjectEntity?>(null) }
    var booksSubTab by remember { mutableStateOf(0) } // 0 = 我的书库, 1 = 阅读书架

    androidx.compose.runtime.LaunchedEffect(booksSubTab) {
        if (booksSubTab == 1 &&
            legadoState.books.isEmpty() &&
            !legadoState.isLoading &&
            legadoState.errorMessage == null
        ) {
            onRefreshLegado()
        }
    }

    val enabledEngineCodes = remember(engines) {
        engines.filter { it.isEnabled }.map { it.engineCode }.toSet()
    }
    val availableVoiceCount = remember(voices, enabledEngineCodes) {
        voices.count { it.engineCode in enabledEngineCodes && !it.isBlacklisted }
    }
    val totalRoles = remember(books) { books.sumOf { it.roleCount } }
    val totalAssigned = remember(books) { books.sumOf { it.assignedCount } }
    val assignedRatio = if (totalRoles > 0) (totalAssigned.toFloat() / totalRoles).coerceIn(0f, 1f) else 0f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "书库",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )

            Spacer(modifier = Modifier.height(10.dp))
            BentoSegmentedBar(
                items = listOf(0, 1),
                selected = booksSubTab,
                labelProvider = { idx -> if (idx == 0) "我的书库 (${books.size})" else "阅读书架" },
                onSelect = { booksSubTab = it }
            )

            backgroundScanProgress?.let { prog ->
                Spacer(modifier = Modifier.height(10.dp))
                BentoCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 16.dp,
                    borderColor = palette.accent,
                    onClick = onRestoreScanDialog,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "后台低占用扫描中：${prog.stage} ${(prog.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = palette.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = prog.detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(onClick = onStopBackgroundScan, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("停止", color = palette.danger, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { prog.progress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = palette.accent,
                        trackColor = palette.nestedTile
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (booksSubTab == 1) {
            Box(modifier = Modifier.weight(1f)) {
                LegadoBridgeScreen(
                    state = legadoState,
                    localProjects = books,
                    settings = appSettings,
                    activeBookId = activeBookId,
                    onSetActiveBook = onSetActiveBook,
                    onRefresh = onRefreshLegado,
                    onUpdateConnection = onUpdateLegadoConnection,
                    onStartExtract = onStartLegadoExtract,
                    onExportBook = onExportLegadoBook,
                    onOpenLinkedProject = onOpenBook
                )
            }
        } else {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. 顶部 Bento 状态主卡 + 外部预标注剧本直导快捷入口
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BentoStatusHeroCard(
                        availableVoiceCount = availableVoiceCount,
                        enabledEngineCount = enabledEngineCodes.size,
                        totalEngineCount = engines.size.coerceAtLeast(1),
                        onImportClick = onImportBook
                    )
                    OutlinedButton(
                        onClick = onImportScriptToShelf,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.45f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "导入外部 AI 预标注剧本（自动建书并补录角色配音）",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accent
                        )
                    }
                }
            }

            // 2. 双栏统计指标卡片（书库数量 + 累计配角进度）
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    BentoCard(
                        modifier = Modifier.weight(1f),
                        cornerRadius = 20.dp,
                        contentPadding = PaddingValues(14.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.MenuBook,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "独立书库",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textSecondary
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = "${books.size}",
                                fontSize = 26.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = palette.textPrimary
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "本小说",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "一书一档互不串音",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary
                        )
                    }

                    BentoCard(
                        modifier = Modifier.weight(1f),
                        cornerRadius = 20.dp,
                        contentPadding = PaddingValues(14.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.People,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "累计配角",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textSecondary
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = "$totalAssigned",
                                fontSize = 26.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = palette.textPrimary
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "/ $totalRoles",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(palette.nestedTile)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(assignedRatio)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(palette.accent)
                            )
                        }
                    }
                }
            }

            // 3. 书籍列表或空态提示卡
            if (books.isEmpty()) {
                item {
                    BentoCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 22.dp,
                        contentPadding = PaddingValues(vertical = 32.dp, horizontal = 20.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(CircleShape)
                                    .background(palette.accentSoft),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.MenuBook,
                                    contentDescription = null,
                                    tint = palette.accent,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "还没有导入任何小说",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.textPrimary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "点击上方蓝色「导入小说」按钮选择 TXT 或 EPUB\n12 层本地中文 NER 将自动识别人物并匹配音色",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary
                            )
                        }
                    }
                }
            } else {
                items(books, key = { it.id }) { book ->
                    BentoBookCard(
                        book = book,
                        isActiveListening = (book.id == activeBookId),
                        isSourceMissing = book.id in unreadableLocalBookIds,
                        onSetActiveBook = { onSetActiveBook(book.id) },
                        onRelinkSource = { onRelinkBookSource(book.id) },
                        onClick = { onOpenBook(book.id) },
                        onExport = { onExportBookZip(book.id) },
                        onShare = { onShareBookZip(book.id) },
                        onDelete = { pendingDeleteBook = book }
                    )
                }
            }
        }
        }
    }

    pendingDeleteBook?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteBook = null },
            title = { Text("确认删除") },
            text = { Text("确定要删除《${target.title}》及其全部角色配置吗？此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteBook(target.id)
                    pendingDeleteBook = null
                }) {
                    Text("删除", color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteBook = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun BentoBookCard(
    book: BookProjectEntity,
    isActiveListening: Boolean,
    isSourceMissing: Boolean = false,
    onSetActiveBook: () -> Unit,
    onRelinkSource: () -> Unit = {},
    onClick: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        borderColor = if (isActiveListening) palette.statusGreen else null,
        onClick = onClick,
        contentPadding = PaddingValues(15.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isActiveListening) palette.statusGreenBg else palette.accentSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isActiveListening) Icons.Default.Headphones else Icons.AutoMirrored.Filled.MenuBook,
                    contentDescription = null,
                    tint = if (isActiveListening) palette.statusGreen else palette.accent,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = book.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    val isOnlineLegado = book.legadoBookUrl.isNotBlank() ||
                        book.format.equals("LEGADO", ignoreCase = true) ||
                        book.format.startsWith("阅读")
                    StatusTagChip(
                        text = if (isOnlineLegado) "阅读" else "离线",
                        containerColor = if (isOnlineLegado) palette.accentSoft else palette.nestedTile,
                        textColor = if (isOnlineLegado) palette.accent else palette.textSecondary
                    )
                    if (!isOnlineLegado && isSourceMissing) {
                        StatusTagChip(
                            text = "原文待关联",
                            containerColor = palette.amberSoft,
                            textColor = palette.amber
                        )
                    }
                    if (isActiveListening) {
                        StatusTagChip(
                            text = "听书中",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${book.format} · ${formatCharCount(book.totalChars)} · ${dateFmt.format(Date(book.updatedAt))}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!isActiveListening) {
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onSetActiveBook),
                    shape = RoundedCornerShape(10.dp),
                    color = palette.accentSoft
                ) {
                    Text(
                        text = "设为听书",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accent
                    )
                }
                Spacer(modifier = Modifier.width(2.dp))
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Default.DeleteOutline,
                    contentDescription = "删除",
                    tint = palette.textSecondary
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (isSourceMissing && book.legadoBookUrl.isBlank() && !book.format.startsWith("阅读")) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.amberSoft)
                    .clickable(onClick = onRelinkSource)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "本地原书权限已失效，点此关联原 TXT/EPUB",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.amber,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "关联原文",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = palette.accent
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        BentoNestedTile(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 14.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusTagChip(
                    text = "已配 ${book.assignedCount} / ${book.roleCount} 角",
                    containerColor = palette.accentSoft,
                    textColor = palette.accent
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onExport,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, palette.border),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            Icons.Default.Download,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = palette.textPrimary
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("保存Zip", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                    }
                    Button(
                        onClick = onShare,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("分享", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
fun ScanProgressDialog(
    scanProgress: ScanProgress,
    onMinimizeToBackground: () -> Unit = {},
    onStopScan: () -> Unit
) {
    val palette = LocalBentoPalette.current
    AlertDialog(
        onDismissRequest = { onMinimizeToBackground() },
        containerColor = palette.card,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                "正在深度识别小说人物",
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        },
        text = {
            Column {
                Text(
                    scanProgress.stage,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary
                )
                Spacer(modifier = Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { scanProgress.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(7.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = palette.accent,
                    trackColor = palette.nestedTile
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = scanProgress.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
                if (scanProgress.discoveredRoles > 0) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val badgeLabel = if (scanProgress.stage.contains("复核")) {
                        "已累计修正/优化 ${scanProgress.discoveredRoles} 项"
                    } else {
                        "已累计发现 ${scanProgress.discoveredRoles} 个候选人物"
                    }
                    StatusTagChip(
                        text = badgeLabel,
                        containerColor = palette.accentSoft,
                        textColor = palette.accent
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (scanProgress.stage.contains("复核")) {
                        "可点击「后台运行」切入通知栏继续复核，随时停止并保留已完成结果"
                    } else {
                        "已开启低优先级低占用扫描，可切至后台并在通知栏查看实时进度"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
            }
        },
        confirmButton = {
            if (scanProgress.canStopEarly) {
                TextButton(onClick = onStopScan) {
                    Text("停止并保留结果", color = palette.danger, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onMinimizeToBackground) {
                Text("后台运行", color = palette.accent, fontWeight = FontWeight.SemiBold)
            }
        }
    )
}

private fun formatCharCount(chars: Long): String {
    return if (chars >= 10000) {
        String.format(Locale.US, "%.1f万字", chars / 10000.0)
    } else {
        "${chars}字"
    }
}
