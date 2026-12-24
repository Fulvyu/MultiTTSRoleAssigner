package com.multitts.assigner.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.multitts.assigner.engine.BookChapterLocator
import com.multitts.assigner.engine.ChapterOccurrenceSnippet
import com.multitts.assigner.engine.RoleChapterHit
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSearchField
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.StatusTagChip
import com.multitts.assigner.ui.theme.LocalBentoPalette

private enum class ChapterHitSort(val label: String) {
    CHAPTER_ORDER("按章节顺序"),
    OCCURRENCE_DESC("按出现次数")
}

/**
 * 全屏二级页：展示单个角色（含别名）在全书出现过的所有章节列表。
 *   - 每张章节卡片显示：第几章 + 章节名 + 右侧「出现 N 次」+ 下方一段高亮原文摘录；
 *   - 支持章节号/章名/原文关键词搜索，以及正序/按次数排序；
 *   - Legado 旧书无缓存时自动流式拉取并实时刷出命中章（带进度条与暂停按钮，边扫边看）；
 *   - 点击任意章节卡片弹出单章逐处出现详情弹窗，关闭即回到原列表位置。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoleChapterOccurrencesScreen(
    bookTitle: String,
    state: MainViewModel.RoleChapterListState,
    onBack: () -> Unit,
    onStopScan: () -> Unit,
    onResumeScan: () -> Unit,
    onRelinkBookSource: () -> Unit,
    onOpenChapter: (RoleChapterHit) -> Unit,
    onDismissChapter: () -> Unit
) {
    val palette = LocalBentoPalette.current
    var searchQuery by remember(state.bookId, state.roleName) { mutableStateOf("") }
    var sortMode by remember(state.bookId, state.roleName) { mutableStateOf(ChapterHitSort.CHAPTER_ORDER) }

    val highlightTerms = remember(state.roleName, state.aliases) {
        BookChapterLocator.normalizeSearchTerms(state.roleName, state.aliases)
    }

    val totalOccurrences = remember(state.hits) {
        state.hits.sumOf { it.occurrenceCount }
    }

    val displayedHits = remember(state.hits, searchQuery, sortMode) {
        val q = searchQuery.trim()
        val filtered = if (q.isEmpty()) {
            state.hits
        } else {
            state.hits.filter { hit ->
                "第${hit.chapterNumber}章".contains(q, ignoreCase = true) ||
                    hit.chapterNumber.toString() == q ||
                    hit.chapterTitle.contains(q, ignoreCase = true) ||
                    hit.previewExcerpt.contains(q, ignoreCase = true)
            }
        }
        when (sortMode) {
            ChapterHitSort.CHAPTER_ORDER -> filtered.sortedBy { it.chapterIndex }
            ChapterHitSort.OCCURRENCE_DESC -> filtered.sortedWith(
                compareByDescending<RoleChapterHit> { it.occurrenceCount }.thenBy { it.chapterIndex }
            )
        }
    }

    Scaffold(
        containerColor = palette.canvas,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = palette.canvas,
                    titleContentColor = palette.textPrimary
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回角色库")
                    }
                },
                title = {
                    Column {
                        Text(
                            text = "「${state.roleName}」全文出场章节",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = buildString {
                                append(bookTitle)
                                if (state.aliases.isNotEmpty()) {
                                    append(" · 含别名 ")
                                    append(state.aliases.joinToString("/"))
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    if (state.isScanning) {
                        TextButton(onClick = onStopScan) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = "暂停检索",
                                tint = palette.danger,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(3.dp))
                            Text("停止", color = palette.danger, fontWeight = FontWeight.Bold)
                        }
                    } else if (state.isIncompleteCache) {
                        TextButton(onClick = onResumeScan) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = "继续补扫",
                                tint = palette.accent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(3.dp))
                            Text("补扫", color = palette.accent, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 顶部汇总与扫描进度卡
            BentoCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 18.dp,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 11.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "共出现在 ${state.hits.size} 章 · 累计 $totalOccurrences 次",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    if (state.totalChapters > 0) {
                        StatusTagChip(
                            text = "${state.scannedChapters}/${state.totalChapters} 章",
                            containerColor = if (state.isScanning) palette.accentSoft else palette.statusGreenBg,
                            textColor = if (state.isScanning) palette.accent else palette.statusGreen
                        )
                    }
                }

                if (state.isScanning) {
                    Spacer(Modifier.height(6.dp))
                    val progress = if (state.totalChapters > 0) {
                        (state.scannedChapters.toFloat() / state.totalChapters.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    if (state.totalChapters > 0) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = palette.accent,
                            trackColor = palette.accentSoft
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = palette.accent,
                            trackColor = palette.accentSoft
                        )
                    }
                }

                if (state.statusHint.isNotBlank()) {
                    Spacer(Modifier.height(5.dp))
                    Text(
                        text = state.statusHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (state.isLegadoBook && (state.isScanning || state.isIncompleteCache)) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!state.isScanning && state.isIncompleteCache) {
                            Text(
                                text = "继续补扫剩余章节",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = palette.accent,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(palette.accentSoft)
                                    .clickable(onClick = onResumeScan)
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onRelinkBookSource)
                                .padding(horizontal = 6.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = palette.textSecondary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "关联本地 TXT/EPUB 秒建索引",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary
                            )
                        }
                    }
                }
            }

            // 搜索框与排序切换
            BentoSearchField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索第几章、章节名或出现片段..."
            )

            BentoSegmentedBar(
                items = ChapterHitSort.entries,
                selected = sortMode,
                labelProvider = { it.label },
                onSelect = { sortMode = it }
            )

            // 主体内容
            when {
                state.errorMessage != null && state.hits.isEmpty() -> {
                    BentoCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 18.dp,
                        contentPadding = PaddingValues(16.dp)
                    ) {
                        Text(
                            text = state.errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.danger
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onRelinkBookSource,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("关联本地 TXT / EPUB", maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                onClick = onResumeScan,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("重试", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }

                state.isLoading && state.hits.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = palette.accent)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = state.statusHint.ifBlank { "正在扫描全文出场章节..." },
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary
                            )
                        }
                    }
                }

                displayedHits.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (searchQuery.isNotBlank()) {
                                "未找到匹配「$searchQuery」的出场章节"
                            } else if (state.isScanning) {
                                "正在检索章节，命中后将实时显示在这里..."
                            } else {
                                "已检索章节中暂未发现「${state.roleName}」出现"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(displayedHits, key = { it.chapterIndex }) { hit ->
                            ChapterHitCard(
                                hit = hit,
                                highlightTerms = highlightTerms,
                                onClick = { onOpenChapter(hit) }
                            )
                        }
                    }
                }
            }
        }
    }

    // 第二级：点击任意章节卡片后弹出单章逐处出现弹窗（关闭回到原列表滚动位置）
    if (state.activeChapterIndex != null) {
        val activePosInList = displayedHits.indexOfFirst { it.chapterIndex == state.activeChapterIndex }
        val prevHit = if (activePosInList > 0) displayedHits[activePosInList - 1] else null
        val nextHit = if (activePosInList >= 0 && activePosInList + 1 < displayedHits.size) {
            displayedHits[activePosInList + 1]
        } else null
        val fallbackHit = displayedHits.getOrNull(activePosInList)
            ?: state.hits.firstOrNull { it.chapterIndex == state.activeChapterIndex }

        ChapterOccurrencesDialog(
            roleName = state.roleName,
            aliases = state.aliases,
            highlightTerms = highlightTerms,
            fallbackHit = fallbackHit,
            isLoading = state.activeChapterLoading,
            detail = state.activeChapterDetail,
            errorMessage = state.activeChapterError,
            hasPrevChapter = prevHit != null,
            hasNextChapter = nextHit != null,
            onPrevChapter = { prevHit?.let(onOpenChapter) },
            onNextChapter = { nextHit?.let(onOpenChapter) },
            onDismiss = onDismissChapter
        )
    }
}

@Composable
private fun ChapterHitCard(
    hit: RoleChapterHit,
    highlightTerms: List<String>,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val highlightedExcerpt = remember(hit.previewExcerpt, highlightTerms, palette.isDark) {
        buildHighlightedOccurrenceText(
            text = hit.previewExcerpt,
            terms = highlightTerms,
            highlightBg = palette.accentSoft,
            highlightFg = palette.accent
        )
    }

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 18.dp,
        onClick = onClick,
        contentPadding = PaddingValues(13.dp)
    ) {
        // 顶部行：左「第几章 + 章节名」，右「出现 N 次」
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusTagChip(
                text = "第 ${hit.chapterNumber} 章",
                containerColor = palette.accentSoft,
                textColor = palette.accent
            )
            Text(
                text = hit.chapterTitle,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            StatusTagChip(
                text = "出现 ${hit.occurrenceCount} 次",
                containerColor = palette.statusGreenBg,
                textColor = palette.statusGreen
            )
        }

        if (hit.previewExcerpt.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            BentoNestedTile(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 12.dp
            ) {
                Text(
                    text = highlightedExcerpt,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 19.sp,
                    color = palette.textSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ChapterOccurrencesDialog(
    roleName: String,
    aliases: List<String>,
    highlightTerms: List<String>,
    fallbackHit: RoleChapterHit?,
    isLoading: Boolean,
    detail: com.multitts.assigner.engine.ChapterOccurrenceDetail?,
    errorMessage: String?,
    hasPrevChapter: Boolean,
    hasNextChapter: Boolean,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val chapterKey = detail?.chapterIndex ?: fallbackHit?.chapterIndex ?: -1
    var selectedTab by remember(chapterKey) { mutableIntStateOf(0) } // 0=逐处出现, 1=整章正文
    var expandedOrdinals by remember(chapterKey) { mutableStateOf<Set<Int>>(emptySet()) }

    val chapterNumber = detail?.chapterNumber ?: fallbackHit?.chapterNumber ?: 1
    val chapterTitle = detail?.chapterTitle ?: fallbackHit?.chapterTitle ?: "第 $chapterNumber 章"

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .fillMaxWidth(0.94f)
            .widthIn(max = 560.dp),
        containerColor = palette.card,
        shape = RoundedCornerShape(22.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusTagChip(
                        text = "第 $chapterNumber 章",
                        containerColor = palette.accentSoft,
                        textColor = palette.accent
                    )
                    if (detail != null) {
                        StatusTagChip(
                            text = "本章 ${detail.totalOccurrences} 次 · ${detail.snippets.size} 处",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                    }
                }
                Text(
                    text = chapterTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "高亮角色：$roleName" +
                        if (aliases.isNotEmpty()) "（${aliases.joinToString(" / ")}）" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 240.dp, max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when {
                    isLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = palette.accent)
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    text = "正在加载本章逐处出现片段...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }

                    errorMessage != null -> {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.danger,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                    }

                    detail != null -> {
                        BentoSegmentedBar(
                            items = listOf(0, 1),
                            selected = selectedTab,
                            labelProvider = { idx ->
                                if (idx == 0) "逐处出现 (${detail.snippets.size})" else "整章正文"
                            },
                            onSelect = { selectedTab = it }
                        )

                        if (selectedTab == 0) {
                            if (detail.snippets.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(180.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "本章正文未匹配到该角色片段",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.textSecondary
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f, fill = false),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(detail.snippets, key = { it.ordinal }) { snippet ->
                                        val expanded = snippet.ordinal in expandedOrdinals
                                        OccurrenceSnippetCard(
                                            snippet = snippet,
                                            highlightTerms = highlightTerms,
                                            expanded = expanded,
                                            onToggleExpand = {
                                                expandedOrdinals = if (expanded) {
                                                    expandedOrdinals - snippet.ordinal
                                                } else {
                                                    expandedOrdinals + snippet.ordinal
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        } else {
                            val paragraphs = remember(detail.fullText) {
                                detail.fullText.lines().filter { it.isNotBlank() }
                            }
                            SelectionContainer {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f, fill = false)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(palette.nestedTile)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(paragraphs.size) { idx ->
                                        val para = paragraphs[idx]
                                        val highlighted = remember(para, highlightTerms, palette.isDark) {
                                            buildHighlightedOccurrenceText(
                                                text = para,
                                                terms = highlightTerms,
                                                highlightBg = palette.accentSoft,
                                                highlightFg = palette.accent
                                            )
                                        }
                                        Text(
                                            text = highlighted,
                                            fontSize = 13.5.sp,
                                            lineHeight = 21.sp,
                                            color = palette.textPrimary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = onPrevChapter,
                        enabled = hasPrevChapter && !isLoading,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text("上一章", maxLines = 1, softWrap = false)
                    }
                    TextButton(
                        onClick = onNextChapter,
                        enabled = hasNextChapter && !isLoading,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("下一章", maxLines = 1, softWrap = false)
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("关闭", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            }
        }
    )
}

@Composable
private fun OccurrenceSnippetCard(
    snippet: ChapterOccurrenceSnippet,
    highlightTerms: List<String>,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val hasContext = snippet.contextBefore.isNotEmpty() || snippet.contextAfter.isNotEmpty()
    val highlightedMain = remember(snippet.paragraphText, highlightTerms, palette.isDark) {
        buildHighlightedOccurrenceText(
            text = snippet.paragraphText,
            terms = highlightTerms,
            highlightBg = palette.accentSoft,
            highlightFg = palette.accent
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .let { if (hasContext) it.clickable(onClick = onToggleExpand) else it },
        shape = RoundedCornerShape(14.dp),
        color = palette.nestedTile,
        border = if (expanded) BorderStroke(1.dp, palette.accent.copy(alpha = 0.45f)) else null
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusTagChip(
                        text = "#${snippet.ordinal}",
                        containerColor = palette.card,
                        textColor = palette.accent
                    )
                    if (snippet.matchCountInParagraph > 1) {
                        StatusTagChip(
                            text = "本段×${snippet.matchCountInParagraph}",
                            containerColor = palette.accentSoft,
                            textColor = palette.accent
                        )
                    }
                }
                if (hasContext) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = if (expanded) "收起上下文" else "展开上下文",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.accent
                        )
                        Icon(
                            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }

            AnimatedVisibility(visible = expanded && snippet.contextBefore.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.card.copy(alpha = 0.65f))
                        .padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    snippet.contextBefore.forEach { para ->
                        Text(
                            text = para,
                            fontSize = 12.5.sp,
                            lineHeight = 18.5.sp,
                            color = palette.textSecondary
                        )
                    }
                }
            }

            SelectionContainer {
                Text(
                    text = highlightedMain,
                    fontSize = 13.8.sp,
                    lineHeight = 21.sp,
                    color = palette.textPrimary
                )
            }

            AnimatedVisibility(visible = expanded && snippet.contextAfter.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.card.copy(alpha = 0.65f))
                        .padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    snippet.contextAfter.forEach { para ->
                        Text(
                            text = para,
                            fontSize = 12.5.sp,
                            lineHeight = 18.5.sp,
                            color = palette.textSecondary
                        )
                    }
                }
            }
        }
    }
}

private fun buildHighlightedOccurrenceText(
    text: String,
    terms: List<String>,
    highlightBg: Color,
    highlightFg: Color
): AnnotatedString = buildAnnotatedString {
    if (text.isEmpty() || terms.isEmpty()) {
        append(text)
        return@buildAnnotatedString
    }
    var pos = 0
    while (pos < text.length) {
        var bestIdx = -1
        var bestLen = 0
        for (term in terms) {
            val found = text.indexOf(term, startIndex = pos)
            if (found >= 0 && (bestIdx < 0 || found < bestIdx || (found == bestIdx && term.length > bestLen))) {
                bestIdx = found
                bestLen = term.length
            }
        }
        if (bestIdx < 0 || bestLen <= 0) {
            append(text.substring(pos))
            break
        }
        if (bestIdx > pos) {
            append(text.substring(pos, bestIdx))
        }
        withStyle(
            SpanStyle(
                background = highlightBg,
                color = highlightFg,
                fontWeight = FontWeight.Bold
            )
        ) {
            append(text.substring(bestIdx, bestIdx + bestLen))
        }
        pos = bestIdx + bestLen
    }
}
