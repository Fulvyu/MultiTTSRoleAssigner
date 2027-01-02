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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.EngineStateEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.BookshelfLayoutMode
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoBridgeState
import com.multitts.assigner.data.model.LegadoConnectionMode
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoSearchField
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoStatusHeroCard
import com.multitts.assigner.ui.components.BookCoverImage
import com.multitts.assigner.ui.components.GridBookTile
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
    unreadableLocalBookIds: Set<Long> = emptySet(),
    layoutMode: BookshelfLayoutMode = BookshelfLayoutMode.LIST,
    onToggleLayoutMode: () -> Unit = {},
    selectedSubTab: Int = 0,
    onSelectSubTab: (Int) -> Unit = {},
    // 阅读书架联动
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
    val booksSubTab = selectedSubTab.coerceIn(0, 1)
    var searchExpanded by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showLegadoConnectionDialog by remember { mutableStateOf(false) }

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

    val filteredBooks = remember(books, searchQuery) {
        if (searchQuery.isBlank()) {
            books
        } else {
            books.filter { b ->
                b.title.contains(searchQuery, ignoreCase = true) ||
                    b.author.contains(searchQuery, ignoreCase = true) ||
                    b.fileName.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Spacer(modifier = Modifier.height(10.dp))

            // 顶栏：左侧书库标题，右侧布局切换 / 搜索 / 更多菜单
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "书库",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onToggleLayoutMode) {
                        Icon(
                            imageVector = if (layoutMode == BookshelfLayoutMode.GRID) {
                                Icons.AutoMirrored.Filled.ViewList
                            } else {
                                Icons.Default.GridView
                            },
                            contentDescription = if (layoutMode == BookshelfLayoutMode.GRID) {
                                "切换为列表视图"
                            } else {
                                "切换为宫格视图"
                            },
                            tint = palette.textPrimary
                        )
                    }
                    IconButton(onClick = {
                        if (searchExpanded) {
                            searchExpanded = false
                            searchQuery = ""
                        } else {
                            searchExpanded = true
                        }
                    }) {
                        Icon(
                            imageVector = if (searchExpanded) Icons.Default.Close else Icons.Default.Search,
                            contentDescription = if (searchExpanded) "关闭搜索" else "搜索书库",
                            tint = if (searchExpanded) palette.accent else palette.textPrimary
                        )
                    }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "更多操作",
                                tint = palette.textPrimary
                            )
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                            containerColor = palette.card
                        ) {
                            DropdownMenuItem(
                                text = { Text("导入本地小说 (TXT/EPUB)", color = palette.textPrimary) },
                                leadingIcon = {
                                    Icon(Icons.Default.Add, contentDescription = null, tint = palette.accent)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onImportBook()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("导入外部预标注剧本", color = palette.textPrimary) },
                                leadingIcon = {
                                    Icon(Icons.Default.Download, contentDescription = null, tint = palette.accent)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onImportScriptToShelf()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("刷新阅读书架", color = palette.textPrimary) },
                                leadingIcon = {
                                    Icon(Icons.Default.Refresh, contentDescription = null, tint = palette.textSecondary)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onRefreshLegado()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("阅读连接设置", color = palette.textPrimary) },
                                leadingIcon = {
                                    Icon(Icons.Default.Link, contentDescription = null, tint = palette.textSecondary)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    showLegadoConnectionDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (layoutMode == BookshelfLayoutMode.GRID) "切换为列表视图" else "切换为宫格视图",
                                        color = palette.textPrimary
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (layoutMode == BookshelfLayoutMode.GRID) {
                                            Icons.AutoMirrored.Filled.ViewList
                                        } else {
                                            Icons.Default.GridView
                                        },
                                        contentDescription = null,
                                        tint = palette.textSecondary
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onToggleLayoutMode()
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            BentoSegmentedBar(
                items = listOf(0, 1),
                selected = booksSubTab,
                labelProvider = { idx ->
                    if (idx == 0) {
                        "我的书库 (${books.size})"
                    } else if (legadoState.books.isNotEmpty()) {
                        "阅读书架 (${legadoState.books.size})"
                    } else {
                        "阅读书架"
                    }
                },
                onSelect = { onSelectSubTab(it) }
            )

            if (searchExpanded) {
                Spacer(modifier = Modifier.height(10.dp))
                BentoSearchField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = if (booksSubTab == 0) "搜索书名、作者或文件名..." else "搜索阅读书架的书名、作者或书源..."
                )
            }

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
                    layoutMode = layoutMode,
                    externalSearchQuery = searchQuery,
                    onSetActiveBook = onSetActiveBook,
                    onRefresh = onRefreshLegado,
                    onUpdateConnection = onUpdateLegadoConnection,
                    onStartExtract = onStartLegadoExtract,
                    onExportBook = onExportLegadoBook,
                    onOpenLinkedProject = onOpenBook
                )
            }
        } else if (layoutMode == BookshelfLayoutMode.GRID) {
            // 3×3 宫格视图：精简纯净的封面书架
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 16.dp),
                contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (filteredBooks.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        EmptyBooksPlaceholderCard(
                            isFilteredEmpty = books.isNotEmpty() && searchQuery.isNotBlank(),
                            onImportBook = onImportBook
                        )
                    }
                } else {
                    items(filteredBooks, key = { it.id }) { book ->
                        GridBookTile(
                            title = book.title,
                            author = book.author,
                            localCoverPath = book.localCoverPath,
                            coverUrl = book.coverUrl,
                            isActiveListening = (book.id == activeBookId),
                            onClick = { onOpenBook(book.id) }
                        )
                    }
                }
            }
        } else {
            // 列表视图：保留统计卡片与简洁带封面的书籍列表
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 16.dp),
                contentPadding = PaddingValues(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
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

                if (filteredBooks.isEmpty()) {
                    item {
                        EmptyBooksPlaceholderCard(
                            isFilteredEmpty = books.isNotEmpty() && searchQuery.isNotBlank(),
                            onImportBook = onImportBook
                        )
                    }
                } else {
                    items(filteredBooks, key = { it.id }) { book ->
                        BentoBookCard(
                            book = book,
                            isActiveListening = (book.id == activeBookId),
                            isSourceMissing = book.id in unreadableLocalBookIds,
                            onClick = { onOpenBook(book.id) }
                        )
                    }
                }
            }
        }
    }

    if (showLegadoConnectionDialog) {
        LegadoConnectionDialog(
            settings = appSettings,
            onDismiss = { showLegadoConnectionDialog = false },
            onSaveAndReconnect = { mode, customPkg, httpUrl ->
                showLegadoConnectionDialog = false
                onUpdateLegadoConnection(mode, customPkg, httpUrl)
            }
        )
    }
}

@Composable
private fun EmptyBooksPlaceholderCard(
    isFilteredEmpty: Boolean,
    onImportBook: () -> Unit
) {
    val palette = LocalBentoPalette.current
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
                text = if (isFilteredEmpty) "未找到匹配的书籍" else "还没有导入任何小说",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isFilteredEmpty) {
                    "请尝试更换书名或作者关键词"
                } else {
                    "点击右上角菜单或导入按钮选择 TXT / EPUB\n12 层本地中文 NER 将自动识别人物并匹配音色"
                },
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )
            if (!isFilteredEmpty) {
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onImportBook,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.5f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("导入本地小说", color = palette.accent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun BentoBookCard(
    book: BookProjectEntity,
    isActiveListening: Boolean,
    isSourceMissing: Boolean = false,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    val isOnlineLegado = book.legadoBookUrl.isNotBlank() ||
        book.format.equals("LEGADO", ignoreCase = true) ||
        book.format.startsWith("阅读")
    val scannedCount = book.effectiveScannedChapters()

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        onClick = onClick,
        contentPadding = PaddingValues(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookCoverImage(
                title = book.title,
                author = book.author,
                localCoverPath = book.localCoverPath,
                coverUrl = book.coverUrl,
                cornerRadius = 8.dp,
                compactText = true,
                modifier = Modifier
                    .width(54.dp)
                    .height(74.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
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
                    StatusTagChip(
                        text = if (isOnlineLegado) "阅读" else "离线",
                        containerColor = if (isOnlineLegado) palette.accentSoft else palette.nestedTile,
                        textColor = if (isOnlineLegado) palette.accent else palette.textSecondary
                    )
                }

                val metaSummary = buildList {
                    if (book.author.isNotBlank()) add(book.author)
                    if (scannedCount > 0 && book.totalChapters > 0) {
                        add("已扫 $scannedCount/${book.totalChapters}章")
                    } else if (scannedCount > 0) {
                        add("已扫 ${scannedCount}章")
                    }
                    if (book.totalChars > 0L) add(formatCharCount(book.totalChars))
                    add(dateFmt.format(Date(book.updatedAt)))
                }.joinToString(" · ")

                Text(
                    text = metaSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusTagChip(
                        text = "已配 ${book.assignedCount} / ${book.roleCount} 角",
                        containerColor = palette.accentSoft,
                        textColor = palette.accent
                    )
                    if (isActiveListening) {
                        StatusTagChip(
                            text = "🎧 听书中",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                    }
                    if (!isOnlineLegado && isSourceMissing) {
                        StatusTagChip(
                            text = "原文待关联",
                            containerColor = palette.amberSoft,
                            textColor = palette.amber
                        )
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

internal fun formatCharCount(chars: Long): String {
    return if (chars >= 10000) {
        String.format(Locale.US, "%.1f万字", chars / 10000.0)
    } else {
        "${chars}字"
    }
}
