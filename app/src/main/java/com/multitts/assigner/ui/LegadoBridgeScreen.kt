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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.model.BookshelfLayoutMode
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoBridgeState
import com.multitts.assigner.data.model.LegadoConnectionMode
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.engine.BookExportOptions
import com.multitts.assigner.engine.LegadoClient
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSearchField
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BookCoverImage
import com.multitts.assigner.ui.components.GridBookTile
import com.multitts.assigner.ui.components.StatusTagChip
import com.multitts.assigner.ui.theme.LocalBentoPalette

/**
 * 阅读书架联动页：支持列表视图与 3×3 宫格视图；点击书籍打开阅读书籍详情底部抽屉完成提取、追更、查看角色、设为听书与资源导出。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LegadoBridgeScreen(
    state: LegadoBridgeState,
    localProjects: List<BookProjectEntity>,
    settings: AppSettings,
    activeBookId: Long? = null,
    layoutMode: BookshelfLayoutMode = BookshelfLayoutMode.LIST,
    externalSearchQuery: String = "",
    onSetActiveBook: (Long) -> Unit = {},
    onRefresh: () -> Unit,
    onUpdateConnection: (mode: LegadoConnectionMode, customPackage: String, httpBaseUrl: String) -> Unit,
    onStartExtract: (
        book: LegadoBookInfo,
        rangeMode: LegadoRangeMode,
        customStartOneBased: Int,
        customEndOneBased: Int,
        scanMode: ScanMode,
        voiceSourceScope: VoiceSourceScope
    ) -> Unit,
    onExportBook: (book: LegadoBookInfo, options: BookExportOptions) -> Unit = { _, _ -> },
    onOpenLinkedProject: (Long) -> Unit
) {
    val palette = LocalBentoPalette.current
    var localSearchQuery by remember { mutableStateOf("") }
    var inspectingBook by remember { mutableStateOf<LegadoBookInfo?>(null) }
    var pendingExtractBook by remember { mutableStateOf<LegadoBookInfo?>(null) }
    var pendingExportBook by remember { mutableStateOf<LegadoBookInfo?>(null) }
    var showConnectionDialog by remember { mutableStateOf(false) }

    val effectiveQuery = externalSearchQuery.ifBlank { localSearchQuery }

    val projectByLegadoUrl = remember(localProjects) {
        localProjects.filter { it.legadoBookUrl.isNotBlank() }
            .associateBy { it.legadoBookUrl }
    }

    val currentReadingBook = state.books.firstOrNull()
    val filteredAllBooks = remember(state.books, effectiveQuery) {
        if (effectiveQuery.isBlank()) {
            state.books
        } else {
            state.books.filter { b ->
                b.name.contains(effectiveQuery, ignoreCase = true) ||
                    b.author.contains(effectiveQuery, ignoreCase = true) ||
                    b.originName.contains(effectiveQuery, ignoreCase = true)
            }
        }
    }
    val filteredListRestBooks = remember(state.books, effectiveQuery) {
        if (effectiveQuery.isBlank()) {
            state.books.drop(1)
        } else {
            filteredAllBooks
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .padding(horizontal = 16.dp)
    ) {
        if (layoutMode == BookshelfLayoutMode.LIST) {
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "阅读联动",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { showConnectionDialog = true },
                        shape = RoundedCornerShape(12.dp),
                        color = palette.card,
                        border = BorderStroke(1.dp, palette.border)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Link,
                                contentDescription = "连接设置",
                                tint = palette.accent,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "连接",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textPrimary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !state.isLoading, onClick = onRefresh),
                        shape = RoundedCornerShape(12.dp),
                        color = palette.accent
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (state.isLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    color = Color.White,
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "刷新书架",
                                    tint = Color.White,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            Text(
                                text = "刷新",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            ConnectionStatusPill(
                state = state,
                mode = settings.legadoMode,
                onOpenConnectionSettings = { showConnectionDialog = true }
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (layoutMode == BookshelfLayoutMode.GRID) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (state.isLoading && state.books.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        LegadoLoadingCard()
                    }
                } else if (state.errorMessage != null && state.books.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        ErrorGuideCard(
                            message = state.errorMessage,
                            onRetry = onRefresh,
                            onOpenSettings = { showConnectionDialog = true }
                        )
                    }
                } else if (filteredAllBooks.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        LegadoEmptyShelfCard(isFiltered = state.books.isNotEmpty() && effectiveQuery.isNotBlank())
                    }
                } else {
                    items(filteredAllBooks, key = { it.bookUrl }) { item ->
                        val linked = projectByLegadoUrl[item.bookUrl]
                        val coverUrl = item.resolvedCoverUrl().ifBlank { linked?.coverUrl.orEmpty() }
                        GridBookTile(
                            title = item.name,
                            author = item.author,
                            localCoverPath = linked?.localCoverPath.orEmpty(),
                            coverUrl = coverUrl,
                            isActiveListening = (linked != null && linked.id == activeBookId),
                            onClick = { inspectingBook = item }
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (state.isLoading && state.books.isEmpty()) {
                    item { LegadoLoadingCard() }
                } else if (state.errorMessage != null && state.books.isEmpty()) {
                    item {
                        ErrorGuideCard(
                            message = state.errorMessage,
                            onRetry = onRefresh,
                            onOpenSettings = { showConnectionDialog = true }
                        )
                    }
                } else if (state.books.isEmpty()) {
                    item { LegadoEmptyShelfCard(isFiltered = false) }
                } else {
                    // 正在阅读主卡（搜索留空时展示，卡片简洁无按钮，点击打开详情抽屉）
                    if (effectiveQuery.isBlank() && currentReadingBook != null) {
                        item(key = "hero_${currentReadingBook.bookUrl}") {
                            val linked = projectByLegadoUrl[currentReadingBook.bookUrl]
                            CurrentReadingHeroCard(
                                book = currentReadingBook,
                                linkedProject = linked,
                                isActiveListening = (linked != null && linked.id == activeBookId),
                                onClick = { inspectingBook = currentReadingBook }
                            )
                        }
                    }

                    if (state.books.size > 1) {
                        item(key = "search_bar") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "全部阅读书架 (${state.books.size})",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.textSecondary
                                )
                                if (externalSearchQuery.isBlank()) {
                                    BentoSearchField(
                                        value = localSearchQuery,
                                        onValueChange = { localSearchQuery = it },
                                        placeholder = "搜索阅读书架的书名、作者或书源..."
                                    )
                                }
                            }
                        }

                        if (filteredListRestBooks.isEmpty()) {
                            item { LegadoEmptyShelfCard(isFiltered = true) }
                        } else {
                            items(filteredListRestBooks, key = { it.bookUrl }) { item ->
                                val linked = projectByLegadoUrl[item.bookUrl]
                                LegadoShelfBookCard(
                                    book = item,
                                    linkedProject = linked,
                                    isActiveListening = (linked != null && linked.id == activeBookId),
                                    onClick = { inspectingBook = item }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 阅读书籍详情底部抽屉
    inspectingBook?.let { targetBook ->
        val linked = projectByLegadoUrl[targetBook.bookUrl]
        val isActiveListening = linked != null && linked.id == activeBookId
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { inspectingBook = null },
            sheetState = sheetState,
            containerColor = palette.card,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            LegadoBookDetailSheetContent(
                book = targetBook,
                linkedProject = linked,
                isActiveListening = isActiveListening,
                onExtractClick = {
                    inspectingBook = null
                    pendingExtractBook = targetBook
                },
                onOpenLinked = { projId ->
                    inspectingBook = null
                    onOpenLinkedProject(projId)
                },
                onSetActiveBook = {
                    linked?.let { onSetActiveBook(it.id) }
                },
                onExportClick = {
                    inspectingBook = null
                    pendingExportBook = targetBook
                }
            )
        }
    }

    pendingExtractBook?.let { targetBook ->
        LegadoExtractRangeDialog(
            book = targetBook,
            linkedProject = projectByLegadoUrl[targetBook.bookUrl],
            defaultVoiceSourceScope = settings.defaultVoiceSourceScope,
            onDismiss = { pendingExtractBook = null },
            onConfirm = { rangeMode, customStart, customEnd, scanMode, sourceScope ->
                pendingExtractBook = null
                onStartExtract(targetBook, rangeMode, customStart, customEnd, scanMode, sourceScope)
            }
        )
    }

    pendingExportBook?.let { targetBook ->
        BookExportOptionsDialog(
            bookTitle = targetBook.name,
            isLegadoSource = true,
            totalChapters = targetBook.totalChapterNum,
            durChapterIndex = targetBook.durChapterIndex,
            onDismiss = { pendingExportBook = null },
            onConfirm = { options ->
                pendingExportBook = null
                onExportBook(targetBook, options)
            }
        )
    }

    if (showConnectionDialog) {
        LegadoConnectionDialog(
            settings = settings,
            onDismiss = { showConnectionDialog = false },
            onSaveAndReconnect = { mode, customPkg, httpUrl ->
                showConnectionDialog = false
                onUpdateConnection(mode, customPkg, httpUrl)
            }
        )
    }
}

@Composable
private fun LegadoLoadingCard() {
    val palette = LocalBentoPalette.current
    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        contentPadding = PaddingValues(vertical = 32.dp, horizontal = 20.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            CircularProgressIndicator(color = palette.accent, modifier = Modifier.size(28.dp))
            Text(
                text = "正在读取阅读书架与进度...",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary
            )
        }
    }
}

@Composable
private fun LegadoEmptyShelfCard(isFiltered: Boolean) {
    val palette = LocalBentoPalette.current
    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        contentPadding = PaddingValues(vertical = 30.dp, horizontal = 20.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(palette.accentSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.MenuBook,
                    contentDescription = null,
                    tint = palette.accent,
                    modifier = Modifier.size(26.dp)
                )
            }
            Text(
                text = if (isFiltered) "未找到匹配的阅读书籍" else "阅读书架暂时为空",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
            Text(
                text = if (isFiltered) {
                    "请尝试更换书名、作者或书源关键词"
                } else {
                    "先在阅读软件中添加本地小说或网文书架书籍，然后刷新即可同步读取。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )
        }
    }
}

@Composable
private fun LegadoBookDetailSheetContent(
    book: LegadoBookInfo,
    linkedProject: BookProjectEntity?,
    isActiveListening: Boolean,
    onExtractClick: () -> Unit,
    onOpenLinked: (Long) -> Unit,
    onSetActiveBook: () -> Unit,
    onExportClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val totalSafe = book.totalChapterNum.coerceAtLeast(1)
    val curChapNum = (book.durChapterIndex + 1).coerceIn(1, totalSafe)
    val progress = (curChapNum.toFloat() / totalSafe).coerceIn(0f, 1f)
    val coverUrl = book.resolvedCoverUrl().ifBlank { linkedProject?.coverUrl.orEmpty() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 顶部封面与元数据
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top
        ) {
            BookCoverImage(
                title = book.name,
                author = book.author,
                localCoverPath = linkedProject?.localCoverPath.orEmpty(),
                coverUrl = coverUrl,
                cornerRadius = 10.dp,
                modifier = Modifier
                    .width(82.dp)
                    .height(114.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = book.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "作者：${book.author.ifBlank { "未知作者" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusTagChip(
                        text = if (book.isLocal) "本地书籍" else book.originName.ifBlank { "网文书源" },
                        containerColor = palette.nestedTile,
                        textColor = palette.textSecondary
                    )
                    if (isActiveListening) {
                        StatusTagChip(
                            text = "🎧 听书中",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                    }
                }
                if (linkedProject != null) {
                    val scanned = linkedProject.effectiveScannedChapters()
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusTagChip(
                            text = if (scanned > 0) "已扫 $scanned 章" else "已联动",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                        StatusTagChip(
                            text = "已配 ${linkedProject.assignedCount}/${linkedProject.roleCount} 角",
                            containerColor = palette.accentSoft,
                            textColor = palette.accent
                        )
                    }
                }
            }
        }

        // 当前阅读进度卡片
        BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = book.durChapterTitle.ifBlank { "第 $curChapNum 章" },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "$curChapNum / $totalSafe 章",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.accent
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(palette.card)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(4.dp))
                            .background(palette.accent)
                    )
                }
                if (book.latestChapterTitle.isNotBlank()) {
                    Text(
                        text = "最新：${book.latestChapterTitle}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // 操作按钮区
        Button(
            onClick = onExtractClick,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accent,
                contentColor = Color.White
            ),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (linkedProject != null) "追更 / 提取角色" else "提取并自动配音",
                fontWeight = FontWeight.Bold
            )
        }

        if (linkedProject != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { onOpenLinked(linkedProject.id) },
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, palette.border),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.People,
                        contentDescription = null,
                        tint = palette.textPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "查看角色",
                        color = palette.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
                OutlinedButton(
                    onClick = onSetActiveBook,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, palette.border),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Headphones,
                        contentDescription = null,
                        tint = if (isActiveListening) palette.statusGreen else palette.accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (isActiveListening) "当前听书中" else "设为当前听书",
                        color = if (isActiveListening) palette.statusGreen else palette.accent,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }

        OutlinedButton(
            onClick = onExportClick,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.45f)),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Download, contentDescription = null, tint = palette.accent, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "导出 TXT / EPUB 或疑难预标注素材包",
                color = palette.accent,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ConnectionStatusPill(
    state: LegadoBridgeState,
    mode: LegadoConnectionMode,
    onOpenConnectionSettings: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val isConnected = state.connectedLabel != null && state.errorMessage == null
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onOpenConnectionSettings),
        shape = RoundedCornerShape(14.dp),
        color = palette.card,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                isConnected -> palette.statusGreen
                                state.isLoading -> palette.accent
                                else -> palette.danger
                            }
                        )
                )
                Text(
                    text = state.connectedLabel
                        ?: if (state.isLoading) "正在探测阅读接口..." else "未连接阅读软件（点右侧可切换模式）",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            StatusTagChip(
                text = if (mode == LegadoConnectionMode.PROVIDER) "直连通道" else "HTTP通道",
                containerColor = palette.accentSoft,
                textColor = palette.accent
            )
        }
    }
}

@Composable
private fun ErrorGuideCard(
    message: String,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val palette = LocalBentoPalette.current
    BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                imageVector = Icons.Default.WarningAmber,
                contentDescription = null,
                tint = palette.danger,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = "未能读取到阅读书架",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, palette.border),
                modifier = Modifier.weight(1f)
            ) {
                Text("连接设置 / 切HTTP", color = palette.textPrimary)
            }
            Button(
                onClick = onRetry,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                modifier = Modifier.weight(1f)
            ) {
                Text("重试读取")
            }
        }
    }
}

@Composable
private fun CurrentReadingHeroCard(
    book: LegadoBookInfo,
    linkedProject: BookProjectEntity?,
    isActiveListening: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val totalSafe = book.totalChapterNum.coerceAtLeast(1)
    val curChapNum = (book.durChapterIndex + 1).coerceIn(1, totalSafe)
    val progress = (curChapNum.toFloat() / totalSafe).coerceIn(0f, 1f)
    val coverUrl = book.resolvedCoverUrl().ifBlank { linkedProject?.coverUrl.orEmpty() }

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        onClick = onClick,
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusTagChip(
                text = "正在阅读",
                containerColor = palette.statusGreenBg,
                textColor = palette.statusGreen
            )
            StatusTagChip(
                text = if (book.isLocal) "本地书籍" else book.originName.ifBlank { "网文书源" },
                containerColor = palette.nestedTile,
                textColor = palette.textSecondary
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookCoverImage(
                title = book.name,
                author = book.author,
                localCoverPath = linkedProject?.localCoverPath.orEmpty(),
                coverUrl = coverUrl,
                cornerRadius = 9.dp,
                compactText = true,
                modifier = Modifier
                    .width(64.dp)
                    .height(88.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = book.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (book.author.isNotBlank()) {
                    Text(
                        text = "作者：${book.author}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (isActiveListening) {
                        StatusTagChip(
                            text = "🎧 听书中",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                    }
                    if (linkedProject != null) {
                        StatusTagChip(
                            text = "已配 ${linkedProject.assignedCount}/${linkedProject.roleCount} 角",
                            containerColor = palette.accentSoft,
                            textColor = palette.accent
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = book.durChapterTitle.ifBlank { "第 $curChapNum 章" },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "$curChapNum / $totalSafe 章",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.accent
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(palette.card)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(4.dp))
                            .background(palette.accent)
                    )
                }
            }
        }
    }
}

@Composable
private fun LegadoShelfBookCard(
    book: LegadoBookInfo,
    linkedProject: BookProjectEntity?,
    isActiveListening: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val totalSafe = book.totalChapterNum.coerceAtLeast(1)
    val curChapNum = (book.durChapterIndex + 1).coerceIn(1, totalSafe)
    val coverUrl = book.resolvedCoverUrl().ifBlank { linkedProject?.coverUrl.orEmpty() }

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(12.dp),
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookCoverImage(
                title = book.name,
                author = book.author,
                localCoverPath = linkedProject?.localCoverPath.orEmpty(),
                coverUrl = coverUrl,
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
                Text(
                    text = book.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildList {
                        if (book.author.isNotBlank()) add(book.author)
                        add(if (book.isLocal) "本地书" else book.originName.ifBlank { "网文" })
                        add("读至 $curChapNum/$totalSafe 章")
                    }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = book.durChapterTitle.ifBlank { "第 $curChapNum 章" },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (isActiveListening) {
                        StatusTagChip(
                            text = "🎧 听书中",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                    }
                    if (linkedProject != null) {
                        StatusTagChip(
                            text = "已配 ${linkedProject.assignedCount} 角",
                            containerColor = palette.accentSoft,
                            textColor = palette.accent
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LegadoExtractRangeDialog(
    book: LegadoBookInfo,
    linkedProject: BookProjectEntity?,
    defaultVoiceSourceScope: VoiceSourceScope,
    onDismiss: () -> Unit,
    onConfirm: (
        rangeMode: LegadoRangeMode,
        customStartOneBased: Int,
        customEndOneBased: Int,
        scanMode: ScanMode,
        voiceSourceScope: VoiceSourceScope
    ) -> Unit
) {
    val palette = LocalBentoPalette.current
    val totalSafe = book.totalChapterNum.coerceAtLeast(1)
    val curChapOneBased = (book.durChapterIndex + 1).coerceIn(1, totalSafe)
    val hasIncrementalHistory = linkedProject != null && linkedProject.legadoLastChapterIndex >= 0

    val availableModes = remember(hasIncrementalHistory) {
        if (hasIncrementalHistory) {
            listOf(
                LegadoRangeMode.INCREMENTAL,
                LegadoRangeMode.AROUND_CURRENT,
                LegadoRangeMode.READ_SO_FAR,
                LegadoRangeMode.CUSTOM,
                LegadoRangeMode.FULL_BOOK
            )
        } else {
            listOf(
                LegadoRangeMode.AROUND_CURRENT,
                LegadoRangeMode.READ_SO_FAR,
                LegadoRangeMode.CUSTOM,
                LegadoRangeMode.FULL_BOOK
            )
        }
    }

    var selectedRangeMode by remember(book.bookUrl, hasIncrementalHistory) {
        mutableStateOf(
            if (hasIncrementalHistory) LegadoRangeMode.INCREMENTAL else LegadoRangeMode.AROUND_CURRENT
        )
    }
    var customStartStr by remember { mutableStateOf(curChapOneBased.toString()) }
    var customEndStr by remember { mutableStateOf(minOf(totalSafe, curChapOneBased + 49).toString()) }
    var selectedScanMode by remember { mutableStateOf(ScanMode.DIALOGUE_WINDOW) }
    var selectedVoiceScope by remember { mutableStateOf(defaultVoiceSourceScope) }

    val customStartNum = (customStartStr.toIntOrNull() ?: 1).coerceIn(1, totalSafe)
    val customEndNum = (customEndStr.toIntOrNull() ?: totalSafe).coerceIn(1, totalSafe)

    val previewRange = remember(selectedRangeMode, totalSafe, book.durChapterIndex, linkedProject, customStartNum, customEndNum) {
        LegadoClient.resolveChapterRange(
            mode = selectedRangeMode,
            totalChapters = totalSafe,
            durChapterIndex = book.durChapterIndex,
            lastScannedIndex = linkedProject?.legadoLastChapterIndex ?: -1,
            customStartOneBased = customStartNum,
            customEndOneBased = customEndNum
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(24.dp),
        title = {
            Column {
                Text(
                    text = "提取《${book.name}》",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "阅读进度：第 $curChapOneBased 章 / 共 $totalSafe 章" +
                        (linkedProject?.let {
                            if (it.legadoLastChapterIndex >= 0) " · 上次扫至第 ${it.legadoLastChapterIndex + 1} 章" else ""
                        } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                availableModes.forEach { mode ->
                    val range = LegadoClient.resolveChapterRange(
                        mode = mode,
                        totalChapters = totalSafe,
                        durChapterIndex = book.durChapterIndex,
                        lastScannedIndex = linkedProject?.legadoLastChapterIndex ?: -1,
                        customStartOneBased = customStartNum,
                        customEndOneBased = customEndNum
                    )
                    val spanHint = if (range.isEmpty()) {
                        "已扫至最新章，暂无新增章节"
                    } else {
                        "第 ${range.first + 1} ~ ${range.last + 1} 章（共 ${range.last - range.first + 1} 章）"
                    }

                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp,
                        onClick = { selectedRangeMode = mode }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selectedRangeMode == mode,
                                onClick = { selectedRangeMode = mode },
                                colors = RadioButtonDefaults.colors(selectedColor = palette.accent)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = "$spanHint · ${mode.desc}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }
                }

                if (selectedRangeMode == LegadoRangeMode.CUSTOM) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = customStartStr,
                            onValueChange = { v -> customStartStr = v.filter { it.isDigit() } },
                            label = { Text("起始章 (1~$totalSafe)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = customEndStr,
                            onValueChange = { v -> customEndStr = v.filter { it.isDigit() } },
                            label = { Text("结束章 (1~$totalSafe)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                val targetCount = if (previewRange.isEmpty()) 0 else (previewRange.last - previewRange.first + 1)
                if (!book.isLocal && targetCount > 150) {
                    Surface(shape = RoundedCornerShape(12.dp), color = palette.accentSoft) {
                        Text(
                            text = "提示：网文书源一次拉取 $targetCount 章耗时较长，提取或识别途中随时可点击「停止并保留」立即完成当前部分配音。",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.accent,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "识别模式",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.textSecondary
                )
                BentoSegmentedBar(
                    items = listOf(ScanMode.DIALOGUE_WINDOW, ScanMode.FULL_TEXT),
                    selected = selectedScanMode,
                    labelProvider = { if (it == ScanMode.DIALOGUE_WINDOW) "智能对话（推荐）" else "全章深度扫" },
                    onSelect = { selectedScanMode = it }
                )

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "配音音色来源",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.textSecondary
                )
                BentoSegmentedBar(
                    items = VoiceSourceScope.entries,
                    selected = selectedVoiceScope,
                    labelProvider = { it.label },
                    onSelect = { selectedVoiceScope = it }
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !previewRange.isEmpty(),
                onClick = {
                    onConfirm(selectedRangeMode, customStartNum, customEndNum, selectedScanMode, selectedVoiceScope)
                }
            ) {
                Text(
                    text = if (previewRange.isEmpty()) "暂无新章" else "开始提取配音",
                    color = if (previewRange.isEmpty()) palette.textSecondary else palette.accent,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@Composable
internal fun LegadoConnectionDialog(
    settings: AppSettings,
    onDismiss: () -> Unit,
    onSaveAndReconnect: (mode: LegadoConnectionMode, customPackage: String, httpBaseUrl: String) -> Unit
) {
    val palette = LocalBentoPalette.current
    var mode by remember(settings.legadoMode) { mutableStateOf(settings.legadoMode) }
    var customPkg by remember(settings.legadoCustomPackage) { mutableStateOf(settings.legadoCustomPackage) }
    var httpUrl by remember(settings.legadoHttpBaseUrl) { mutableStateOf(settings.legadoHttpBaseUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = "阅读软件连接设置",
                fontWeight = FontWeight.Bold,
                color = palette.textPrimary
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BentoSegmentedBar(
                    items = LegadoConnectionMode.entries,
                    selected = mode,
                    labelProvider = { if (it == LegadoConnectionMode.PROVIDER) "免配置直连" else "HTTP Web服务" },
                    onSelect = { mode = it }
                )

                if (mode == LegadoConnectionMode.PROVIDER) {
                    Text(
                        text = "默认自动探测阅读 MD3（io.legato.kazusa）及常见原版阅读，无需打开阅读 Web 服务即可零配置直读。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    OutlinedTextField(
                        value = customPkg,
                        onValueChange = { customPkg = it },
                        label = { Text("自定义阅读包名（可选，留空自动识别）") },
                        placeholder = { Text("例如 io.legato.kazusa") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Text(
                        text = "需先在阅读软件中开启「Web 服务」，适合连接局域网另一台设备上的阅读或自定义魔改版。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    OutlinedTextField(
                        value = httpUrl,
                        onValueChange = { httpUrl = it },
                        label = { Text("Web 服务地址") },
                        placeholder = { Text("http://127.0.0.1:1122") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { httpUrl = "http://127.0.0.1:1122" },
                        shape = RoundedCornerShape(10.dp),
                        color = palette.accentSoft
                    ) {
                        Text(
                            text = "填入本机默认地址 http://127.0.0.1:1122",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSaveAndReconnect(mode, customPkg, httpUrl) }) {
                Text("保存并重连", color = palette.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
