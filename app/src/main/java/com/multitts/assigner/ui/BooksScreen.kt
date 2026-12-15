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
import androidx.compose.material.icons.filled.CheckCircle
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
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoNestedTile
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
    onOpenBook: (Long) -> Unit,
    onExportBookZip: (Long) -> Unit,
    onShareBookZip: (Long) -> Unit,
    onDeleteBook: (Long) -> Unit
) {
    val palette = LocalBentoPalette.current
    var pendingDeleteBook by remember { mutableStateOf<BookProjectEntity?>(null) }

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
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "配角仪表盘",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
            Surface(
                shape = CircleShape,
                color = palette.statusGreenBg
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = "状态正常",
                    tint = palette.statusGreen,
                    modifier = Modifier
                        .padding(6.dp)
                        .size(18.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. 顶部 Bento 状态主卡
            item {
                BentoStatusHeroCard(
                    availableVoiceCount = availableVoiceCount,
                    enabledEngineCount = enabledEngineCodes.size,
                    totalEngineCount = engines.size.coerceAtLeast(1),
                    onImportClick = onImportBook
                )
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
                        onSetActiveBook = { onSetActiveBook(book.id) },
                        onClick = { onOpenBook(book.id) },
                        onExport = { onExportBookZip(book.id) },
                        onShare = { onShareBookZip(book.id) },
                        onDelete = { pendingDeleteBook = book }
                    )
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
    onSetActiveBook: () -> Unit,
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
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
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
    onStopScan: () -> Unit
) {
    val palette = LocalBentoPalette.current
    AlertDialog(
        onDismissRequest = {},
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
                    StatusTagChip(
                        text = "已累计发现 ${scanProgress.discoveredRoles} 个候选人物",
                        containerColor = palette.accentSoft,
                        textColor = palette.accent
                    )
                }
            }
        },
        confirmButton = {
            if (scanProgress.canStopEarly) {
                TextButton(onClick = onStopScan) {
                    Text("停止并保留已扫结果", color = palette.accent, fontWeight = FontWeight.SemiBold)
                }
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
