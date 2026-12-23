package com.multitts.assigner.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CallMerge
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FactCheck
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Update
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.TierCutoffs
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.VoiceTierResolver
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoExpressiveSlider
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSearchField
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.StatusTagChip
import com.multitts.assigner.ui.theme.LocalBentoPalette
import com.multitts.assigner.ui.theme.tierContainerColor
import com.multitts.assigner.ui.theme.tierTextColor
import kotlin.math.roundToInt

private enum class RoleFilterTab(val label: String) {
    ALL("全部"),
    MALE("男"),
    FEMALE("女"),
    UNKNOWN("未知性别"),
    HIDDEN("已屏蔽")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RolesScreen(
    book: BookProjectEntity,
    roles: List<RoleItem>,
    voices: List<VoiceProfileEntity>,
    llmProgress: String?,
    hasLlmApiKey: Boolean,
    enableIntervalRecycle: Boolean,
    recycleSafeGapChars: Int,
    tierCutoffs: TierCutoffs,
    enabledEngines: Set<String>,
    excludeAllNarrators: Boolean,
    voiceSourceScope: VoiceSourceScope = VoiceSourceScope.ALL,
    isActiveListening: Boolean = false,
    onSetActiveBook: () -> Unit = {},
    onBack: () -> Unit,
    onExportZip: () -> Unit,
    onShareZip: () -> Unit,
    onReassign: () -> Unit,
    onUpdateVoiceSourceScope: (VoiceSourceScope) -> Unit = {},
    onRunSmallModelVerify: (com.multitts.assigner.engine.SmallModelVerifyOptions) -> Unit = {},
    onRelinkBookSource: () -> Unit = {},
    backgroundTaskProgress: com.multitts.assigner.data.model.ScanProgress? = null,
    onRestoreBackgroundTask: () -> Unit = {},
    onRunLlmRefine: () -> Unit,
    onIncrementalUpdate: () -> Unit,
    onUpdateBookOptions: (
        title: String?,
        sortMetric: SortMetric?,
        minThreshold: Int?,
        includeGeneric: Boolean?
    ) -> Unit,
    onUpdateRecycleConfig: (enabled: Boolean, safeGapChars: Int, autoReassign: Boolean) -> Unit,
    onUpdateRoleGenderAndAge: (Long, Gender, AgeGroup) -> Unit,
    onUpdateRoleVoice: (Long, VoiceProfile) -> Unit,
    onToggleRoleLock: (Long) -> Unit,
    onToggleRoleHidden: (Long) -> Unit,
    onMergeRoleInto: (sourceId: Long, targetId: Long) -> Unit,
    onAddManualRole: (
        name: String,
        aliases: List<String>,
        gender: Gender,
        ageGroup: AgeGroup,
        selectedVoice: VoiceProfile?,
        autoAssignVoice: Boolean
    ) -> Unit = { _, _, _, _, _, _ -> },
    onBatchAddManualRoles: (rawLines: String, autoAssignVoice: Boolean) -> Unit = { _, _ -> },
    onEditRoleDetails: (
        roleId: Long,
        newName: String,
        newAliases: List<String>,
        gender: Gender,
        ageGroup: AgeGroup
    ) -> Unit = { _, _, _, _, _ -> },
    onDeleteRole: (roleId: Long, addToBlacklist: Boolean) -> Unit = { _, _ -> },
    onBatchDeleteRoles: (roleIds: Set<Long>, addToBlacklist: Boolean) -> Unit = { _, _ -> },
    onBatchSetRolesHidden: (roleIds: Set<Long>, hidden: Boolean) -> Unit = { _, _ -> },
    isLocalSourceReadable: Boolean = true,
    roleChapterPreview: MainViewModel.RoleChapterPreviewState? = null,
    onViewRoleChapter: (RoleItem) -> Unit = {},
    onDismissRoleChapterPreview: () -> Unit = {},
    bookScriptStats: com.multitts.assigner.proxy.attribution.BookScriptStats? = null,
    onStartBookScriptPreannotate: (com.multitts.assigner.engine.ScriptPreannotateOptions) -> Unit = {},
    onExportBookScript: (useGzip: Boolean) -> Unit = {},
    onImportBookScript: () -> Unit = {},
    onClearBookScript: () -> Unit = {},
    onExportBookResource: (com.multitts.assigner.engine.BookExportOptions) -> Unit = {}
) {
    val palette = LocalBentoPalette.current
    var filterTab by remember { mutableStateOf(RoleFilterTab.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var editingBookTitle by remember { mutableStateOf(false) }
    var editingProfileRole by remember { mutableStateOf<RoleItem?>(null) }
    var pickingVoiceRole by remember { mutableStateOf<RoleItem?>(null) }
    var mergingSourceRole by remember { mutableStateOf<RoleItem?>(null) }
    var deletingRole by remember { mutableStateOf<RoleItem?>(null) }
    var showAddRoleDialog by remember { mutableStateOf(false) }
    var batchSelectionMode by remember { mutableStateOf(false) }
    var selectedRoleIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var showBookExportDialog by remember { mutableStateOf(false) }
    var showNoKeyHint by remember { mutableStateOf(false) }
    var showSmallModelVerifyDialog by remember { mutableStateOf(false) }
    var showScriptPreannotateDialog by remember { mutableStateOf(false) }
    var showRecycleSlider by remember { mutableStateOf(false) }
    var draftGapWan by remember(recycleSafeGapChars) {
        mutableFloatStateOf((recycleSafeGapChars / 10_000).coerceIn(1, 50).toFloat())
    }

    val voiceById = remember(voices) { voices.associateBy { it.id } }
    val dynamicTierMap = remember(voices, enabledEngines, excludeAllNarrators, tierCutoffs) {
        VoiceTierResolver.resolveEntityTiers(
            voices = voices,
            enabledEngines = enabledEngines,
            excludeAllNarrators = excludeAllNarrators,
            cutoffs = tierCutoffs
        )
    }
    val speakerUsageCounts = remember(roles) {
        roles.filter { !it.isHidden && !it.speakerId.isNullOrBlank() }
            .groupingBy { it.speakerId!! }
            .eachCount()
    }
    val currentSort = runCatching { SortMetric.valueOf(book.sortMetric) }.getOrDefault(SortMetric.DIALOGUE_COUNT)

    val filteredRoles = remember(roles, filterTab, searchQuery, currentSort) {
        roles.filter { r ->
            val matchTab = when (filterTab) {
                RoleFilterTab.ALL -> !r.isHidden
                RoleFilterTab.MALE -> !r.isHidden && r.gender == Gender.MALE
                RoleFilterTab.FEMALE -> !r.isHidden && r.gender == Gender.FEMALE
                RoleFilterTab.UNKNOWN -> !r.isHidden && r.gender == Gender.UNKNOWN
                RoleFilterTab.HIDDEN -> r.isHidden
            }
            val matchQuery = searchQuery.isBlank() ||
                r.name.contains(searchQuery, ignoreCase = true) ||
                r.aliases.any { it.contains(searchQuery, ignoreCase = true) } ||
                (r.speakerName?.contains(searchQuery, ignoreCase = true) == true)
            matchTab && matchQuery
        }.sortedWith(
            compareByDescending<RoleItem> {
                if (currentSort == SortMetric.DIALOGUE_COUNT) it.dialogueCount else it.totalCount
            }.thenByDescending { it.totalCount }
                .thenBy { it.name }
        )
    }

    Scaffold(
        containerColor = palette.canvas,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = palette.canvas,
                    titleContentColor = palette.textPrimary
                ),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { editingBookTitle = true }
                    ) {
                        Text(
                            text = book.title,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = "编辑组名",
                            tint = palette.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    Surface(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(onClick = onExportZip),
                        shape = CircleShape,
                        color = palette.card,
                        border = BorderStroke(1.dp, palette.border)
                    ) {
                        Icon(
                            Icons.Default.Download,
                            contentDescription = "保存Zip",
                            tint = palette.textPrimary,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(19.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        modifier = Modifier
                            .padding(end = 10.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onShareZip),
                        shape = CircleShape,
                        color = palette.accent
                    ) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = "分享给MultiTTS",
                            tint = Color.White,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(19.dp)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp)
        ) {
            // 快捷动作胶囊行
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    ActionPill(
                        icon = Icons.Default.PersonAdd,
                        label = "新增角色",
                        onClick = { showAddRoleDialog = true }
                    )
                }
                item {
                    ActionPill(
                        icon = if (batchSelectionMode) Icons.Default.Close else Icons.Default.Checklist,
                        label = if (batchSelectionMode) "退出批量" else "批量删减",
                        onClick = {
                            batchSelectionMode = !batchSelectionMode
                            if (!batchSelectionMode) selectedRoleIds = emptySet()
                        }
                    )
                }
                item {
                    ActionPill(
                        icon = Icons.Default.Headphones,
                        label = if (isActiveListening) "当前听书中" else "设为当前听书",
                        onClick = onSetActiveBook
                    )
                }
                item {
                    ActionPill(icon = Icons.Default.Refresh, label = "重分未锁定", onClick = onReassign)
                }
                item {
                    ActionPill(
                        icon = Icons.Default.AutoAwesome,
                        label = "AI精修合并",
                        onClick = { if (hasLlmApiKey) onRunLlmRefine() else showNoKeyHint = true }
                    )
                }
                item {
                    ActionPill(
                        icon = Icons.Default.FactCheck,
                        label = "小模型复核",
                        onClick = { showSmallModelVerifyDialog = true }
                    )
                }
                item {
                    ActionPill(icon = Icons.Default.Update, label = "追更增量", onClick = onIncrementalUpdate)
                }
                item {
                    val countTag = bookScriptStats?.entryCount ?: 0
                    ActionPill(
                        icon = Icons.Default.Description,
                        label = if (countTag > 0) "预标注剧本($countTag)" else "预标注剧本",
                        onClick = { showScriptPreannotateDialog = true }
                    )
                }
                item {
                    ActionPill(
                        icon = Icons.Default.Download,
                        label = "导出定位包",
                        onClick = { showBookExportDialog = true }
                    )
                }
            }

            if (!isLocalSourceReadable && book.legadoBookUrl.isBlank() && !book.format.startsWith("阅读")) {
                Spacer(modifier = Modifier.height(8.dp))
                BentoCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 14.dp,
                    borderColor = palette.amber,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "本地原书文件权限已失效，关联后即可预读与查看原文",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.amber,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(
                            onClick = onRelinkBookSource,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("重新关联原文", color = palette.accent, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            if (backgroundTaskProgress != null) {
                Spacer(modifier = Modifier.height(8.dp))
                BentoCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onRestoreBackgroundTask() },
                    cornerRadius = 16.dp,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${backgroundTaskProgress.stage}（后台运行中）",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accent
                        )
                        Text(
                            text = "点击展开",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.accent
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { backgroundTaskProgress.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent,
                        trackColor = palette.accentSoft
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = backgroundTaskProgress.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Bento 策略控制卡
            BentoCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 20.dp,
                contentPadding = PaddingValues(12.dp)
            ) {
                BentoSegmentedBar(
                    items = SortMetric.entries,
                    selected = currentSort,
                    labelProvider = { it.label },
                    onSelect = { m -> onUpdateBookOptions(null, m, null, null) }
                )

                Spacer(modifier = Modifier.height(6.dp))

                BentoSegmentedBar(
                    items = VoiceSourceScope.entries,
                    selected = voiceSourceScope,
                    labelProvider = { it.label },
                    onSelect = onUpdateVoiceSourceScope
                )

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "阈值 ${book.minSpeakThreshold}次",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textPrimary,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        MiniRoundStepButton("-1") {
                            if (book.minSpeakThreshold > 1) {
                                onUpdateBookOptions(null, null, book.minSpeakThreshold - 1, null)
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        MiniRoundStepButton("+1") {
                            onUpdateBookOptions(null, null, book.minSpeakThreshold + 1, null)
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "路人甲规则",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textSecondary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Switch(
                            checked = book.includeGenericRoles,
                            onCheckedChange = { onUpdateBookOptions(null, null, null, it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = palette.accent,
                                uncheckedThumbColor = Color.White,
                                uncheckedTrackColor = palette.border,
                                uncheckedBorderColor = Color.Transparent
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                // 区间回收开关与可展开间隔滑块
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { showRecycleSlider = !showRecycleSlider }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Autorenew,
                            contentDescription = null,
                            tint = if (enableIntervalRecycle) palette.accent else palette.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (enableIntervalRecycle) "区间回收 · ${recycleSafeGapChars / 10_000}万字" else "区间回收 · 已关闭",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = if (showRecycleSlider) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = "展开调节",
                            tint = palette.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Switch(
                        checked = enableIntervalRecycle,
                        onCheckedChange = { onUpdateRecycleConfig(it, recycleSafeGapChars, true) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = palette.accent,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = palette.border,
                            uncheckedBorderColor = Color.Transparent
                        )
                    )
                }

                if (showRecycleSlider) {
                    Spacer(modifier = Modifier.height(6.dp))
                    BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            val wan = draftGapWan.roundToInt().coerceIn(1, 50)
                            val approxChapters = (wan * 10_000 / 3000).coerceAtLeast(1)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "安全间隔：$wan 万字（约 $approxChapters 章）",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = "松手即重分",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.accent
                                )
                            }
                            BentoExpressiveSlider(
                                value = draftGapWan,
                                valueRange = 1f..50f,
                                stepSize = 1f,
                                enabled = enableIntervalRecycle,
                                onValueChange = { draftGapWan = it },
                                onValueChangeFinished = {
                                    val targetChars = draftGapWan.roundToInt().coerceIn(1, 50) * 10_000
                                    onUpdateRecycleConfig(enableIntervalRecycle, targetChars, true)
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            BentoSearchField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索角色名、别名或已配音色..."
            )

            Spacer(modifier = Modifier.height(8.dp))

            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(RoleFilterTab.entries.toTypedArray()) { tab ->
                    val cnt = remember(roles, tab) {
                        when (tab) {
                            RoleFilterTab.ALL -> roles.count { !it.isHidden }
                            RoleFilterTab.MALE -> roles.count { !it.isHidden && it.gender == Gender.MALE }
                            RoleFilterTab.FEMALE -> roles.count { !it.isHidden && it.gender == Gender.FEMALE }
                            RoleFilterTab.UNKNOWN -> roles.count { !it.isHidden && it.gender == Gender.UNKNOWN }
                            RoleFilterTab.HIDDEN -> roles.count { it.isHidden }
                        }
                    }
                    val selected = filterTab == tab
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { filterTab = tab },
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) palette.accent else palette.card,
                        border = if (selected) null else BorderStroke(1.dp, palette.border)
                    ) {
                        Text(
                            text = "${tab.label}($cnt)",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) Color.White else palette.textSecondary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (batchSelectionMode) {
                val visibleIds = remember(filteredRoles) { filteredRoles.map { it.id }.toSet() }
                val allVisibleSelected = visibleIds.isNotEmpty() && visibleIds.all { it in selectedRoleIds }
                BentoCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 16.dp,
                    borderColor = palette.accent,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "已选 ${selectedRoleIds.size} 个角色",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = palette.accent
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                onClick = {
                                    selectedRoleIds = if (allVisibleSelected) {
                                        selectedRoleIds - visibleIds
                                    } else {
                                        selectedRoleIds + visibleIds
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(if (allVisibleSelected) "取消全选" else "全选当前", style = MaterialTheme.typography.labelMedium)
                            }
                            TextButton(
                                enabled = selectedRoleIds.isNotEmpty(),
                                onClick = {
                                    val targetHidden = filterTab != RoleFilterTab.HIDDEN
                                    onBatchSetRolesHidden(selectedRoleIds, targetHidden)
                                    selectedRoleIds = emptySet()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = if (filterTab == RoleFilterTab.HIDDEN) "批量恢复" else "批量屏蔽",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.textPrimary
                                )
                            }
                            TextButton(
                                enabled = selectedRoleIds.isNotEmpty(),
                                onClick = { showBatchDeleteConfirm = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "彻底删除",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.danger,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(filteredRoles, key = { _, r -> r.id }) { idx, role ->
                    val voiceEntity = role.speakerId?.let { voiceById[it] }
                    val dynTier = role.speakerId?.let { dynamicTierMap[it] }
                    val isReused = role.speakerId != null && (speakerUsageCounts[role.speakerId] ?: 0) > 1
                    val isSelected = role.id in selectedRoleIds
                    BentoRoleCard(
                        rank = idx + 1,
                        role = role,
                        voiceEntity = voiceEntity,
                        dynamicTier = dynTier,
                        bookTotalChars = book.totalChars,
                        isIntervalReused = isReused,
                        batchSelectionMode = batchSelectionMode,
                        isSelected = isSelected,
                        onToggleSelect = {
                            selectedRoleIds = if (isSelected) selectedRoleIds - role.id else selectedRoleIds + role.id
                        },
                        onEditProfile = { editingProfileRole = role },
                        onPickVoice = { pickingVoiceRole = role },
                        onToggleLock = { onToggleRoleLock(role.id) },
                        onToggleHidden = { onToggleRoleHidden(role.id) },
                        onDelete = { deletingRole = role },
                        onMerge = { mergingSourceRole = role },
                        onViewChapter = { onViewRoleChapter(role) }
                    )
                }
            }
        }
    }

    // 修改 MultiTTS group 分组名弹窗
    if (editingBookTitle) {
        var draftTitle by remember(book.title) { mutableStateOf(book.title) }
        AlertDialog(
            onDismissRequest = { editingBookTitle = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("修改书名（MultiTTS group 名）", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdateBookOptions(draftTitle, null, null, null)
                    editingBookTitle = false
                }) { Text("保存", color = palette.accent, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { editingBookTitle = false }) { Text("取消") }
            }
        )
    }

    // 编辑角色完整信息（标准名、别名、性别与年龄段）弹窗
    editingProfileRole?.let { target ->
        var draftName by remember(target.id) { mutableStateOf(target.name) }
        var draftAliasesText by remember(target.id) { mutableStateOf(target.aliases.joinToString("、")) }
        var g by remember(target.id) { mutableStateOf(target.gender) }
        var a by remember(target.id) { mutableStateOf(target.ageGroup) }
        AlertDialog(
            onDismissRequest = { editingProfileRole = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("编辑角色「${target.name}」", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = draftName,
                        onValueChange = { draftName = it },
                        label = { Text("角色标准名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draftAliasesText,
                        onValueChange = { draftAliasesText = it },
                        label = { Text("别名/称呼（逗号、顿号或空格分隔，可选）") },
                        singleLine = false,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("性别", style = MaterialTheme.typography.labelLarge)
                    BentoSegmentedBar(
                        items = Gender.entries,
                        selected = g,
                        labelProvider = { it.label },
                        onSelect = { g = it }
                    )
                    Text("年龄段", style = MaterialTheme.typography.labelLarge)
                    BentoSegmentedBar(
                        items = AgeGroup.entries,
                        selected = a,
                        labelProvider = { it.label },
                        onSelect = { a = it }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = draftName.trim().isNotEmpty(),
                    onClick = {
                        val aliases = draftAliasesText
                            .split(Regex("[,，、\\s/|]+"))
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && it != draftName.trim() }
                            .distinct()
                        val nameOrAliasChanged = draftName.trim() != target.name || aliases != target.aliases
                        if (nameOrAliasChanged) {
                            onEditRoleDetails(target.id, draftName.trim(), aliases, g, a)
                        } else {
                            onUpdateRoleGenderAndAge(target.id, g, a)
                        }
                        editingProfileRole = null
                    }
                ) { Text("保存修改", color = palette.accent, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { editingProfileRole = null }) { Text("取消") }
            }
        )
    }

    // 手动新增角色（支持单条新增与多行批量粘贴新增）
    if (showAddRoleDialog) {
        var addTab by remember { mutableIntStateOf(0) } // 0=单条新增, 1=批量粘贴
        var draftName by remember { mutableStateOf("") }
        var draftAliases by remember { mutableStateOf("") }
        var draftGender by remember { mutableStateOf(Gender.UNKNOWN) }
        var draftAge by remember { mutableStateOf(AgeGroup.YOUNG) }
        var autoAssignVoice by remember { mutableStateOf(true) }
        var manualVoice by remember { mutableStateOf<VoiceProfile?>(null) }
        var showManualVoicePicker by remember { mutableStateOf(false) }
        var batchLines by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showAddRoleDialog = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("手动新增角色", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    BentoSegmentedBar(
                        items = listOf(0, 1),
                        selected = addTab,
                        labelProvider = { if (it == 0) "单条新增" else "批量粘贴" },
                        onSelect = { addTab = it }
                    )

                    if (addTab == 0) {
                        OutlinedTextField(
                            value = draftName,
                            onValueChange = { draftName = it },
                            label = { Text("角色标准名（必填）") },
                            placeholder = { Text("如：王小明、羊皮纸、网友1") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = draftAliases,
                            onValueChange = { draftAliases = it },
                            label = { Text("别名/称呼（逗号或顿号分隔，可选）") },
                            placeholder = { Text("如：王教授、小明") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("性别", style = MaterialTheme.typography.labelLarge)
                        BentoSegmentedBar(
                            items = Gender.entries,
                            selected = draftGender,
                            labelProvider = { it.label },
                            onSelect = { draftGender = it }
                        )
                        Text("年龄段", style = MaterialTheme.typography.labelLarge)
                        BentoSegmentedBar(
                            items = AgeGroup.entries,
                            selected = draftAge,
                            labelProvider = { it.label },
                            onSelect = { draftAge = it }
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { autoAssignVoice = !autoAssignVoice },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = autoAssignVoice && manualVoice == null,
                                onCheckedChange = {
                                    autoAssignVoice = it
                                    if (it) manualVoice = null
                                },
                                colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                            )
                            Text("保存后按池自动分配不冲突音色", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                        }
                        BentoNestedTile(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 12.dp,
                            onClick = { showManualVoicePicker = true }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = manualVoice?.let { "指定音色：${it.speakerName}" } ?: "或点此手动指定专属音色（可选）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (manualVoice != null) palette.accent else palette.textSecondary,
                                    fontWeight = if (manualVoice != null) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (manualVoice != null) {
                                    Text(
                                        text = "清除",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.danger,
                                        modifier = Modifier
                                            .clickable { manualVoice = null }
                                            .padding(start = 8.dp)
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "每行一个角色，支持附带别名、性别与年龄（用逗号或斜杠隔开）：\n示例：\n杨间,杨队,男,青年\n江艳,江姨,女\n羊皮纸",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary
                        )
                        OutlinedTextField(
                            value = batchLines,
                            onValueChange = { batchLines = it },
                            label = { Text("粘贴角色清单") },
                            minLines = 5,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { autoAssignVoice = !autoAssignVoice },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = autoAssignVoice,
                                onCheckedChange = { autoAssignVoice = it },
                                colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                            )
                            Text("批量新增后自动按池分配不冲突音色", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = if (addTab == 0) draftName.trim().isNotEmpty() else batchLines.isNotBlank(),
                    onClick = {
                        if (addTab == 0) {
                            val aliases = draftAliases
                                .split(Regex("[,，、\\s/|]+"))
                                .map { it.trim() }
                                .filter { it.isNotEmpty() && it != draftName.trim() }
                                .distinct()
                            onAddManualRole(
                                draftName.trim(),
                                aliases,
                                draftGender,
                                draftAge,
                                manualVoice,
                                autoAssignVoice
                            )
                        } else {
                            onBatchAddManualRoles(batchLines, autoAssignVoice)
                        }
                        showAddRoleDialog = false
                    }
                ) {
                    Text(
                        text = if (addTab == 0) "添加角色" else "批量添加",
                        color = palette.accent,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddRoleDialog = false }) { Text("取消") }
            }
        )

        if (showManualVoicePicker) {
            VoicePickerDialog(
                role = RoleItem(
                    name = draftName.ifBlank { "新角色" },
                    gender = draftGender,
                    ageGroup = draftAge
                ),
                voices = voices,
                dynamicTierMap = dynamicTierMap,
                onDismiss = { showManualVoicePicker = false },
                onSelect = { vp ->
                    manualVoice = vp
                    autoAssignVoice = false
                    showManualVoicePicker = false
                }
            )
        }
    }

    // 单条彻底删除确认弹窗（可选顺便加入全局非人名黑名单）
    deletingRole?.let { target ->
        var addToBlacklist by remember(target.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { deletingRole = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("彻底删除角色「${target.name}」", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "删除后将从当前书籍角色表中永久移除该条目（如需暂时隐藏可使用小眼睛屏蔽）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { addToBlacklist = !addToBlacklist },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = addToBlacklist,
                            onCheckedChange = { addToBlacklist = it },
                            colors = CheckboxDefaults.colors(checkedColor = palette.danger)
                        )
                        Text(
                            text = "同时加入全局非人名黑名单（防止后续追更/重扫再次识别出此词）",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textPrimary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteRole(target.id, addToBlacklist)
                    deletingRole = null
                }) { Text("彻底删除", color = palette.danger, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { deletingRole = null }) { Text("取消") }
            }
        )
    }

    // 批量彻底删除确认弹窗
    if (showBatchDeleteConfirm) {
        var batchBlacklist by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("批量彻底删除 (${selectedRoleIds.size} 个角色)", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "确定要从当前书籍角色表中永久删除已选中的 ${selectedRoleIds.size} 个角色吗？此操作不可撤销。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { batchBlacklist = !batchBlacklist },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = batchBlacklist,
                            onCheckedChange = { batchBlacklist = it },
                            colors = CheckboxDefaults.colors(checkedColor = palette.danger)
                        )
                        Text(
                            text = "同时全部加入全局非人名黑名单（防追更复出）",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textPrimary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onBatchDeleteRoles(selectedRoleIds, batchBlacklist)
                    selectedRoleIds = emptySet()
                    batchSelectionMode = false
                    showBatchDeleteConfirm = false
                }) { Text("彻底删除", color = palette.danger, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") }
            }
        )
    }

    if (showBookExportDialog) {
        BookExportOptionsDialog(
            bookTitle = book.title,
            isLegadoSource = book.legadoBookUrl.isNotBlank(),
            totalChapters = maxOf(book.legadoScannedChapters, book.legadoLastChapterIndex + 1, 1),
            durChapterIndex = book.legadoLastChapterIndex.coerceAtLeast(0),
            onDismiss = { showBookExportDialog = false },
            onConfirm = { options ->
                showBookExportDialog = false
                onExportBookResource(options)
            }
        )
    }

    // 更换音色弹窗
    pickingVoiceRole?.let { target ->
        VoicePickerDialog(
            role = target,
            voices = voices,
            dynamicTierMap = dynamicTierMap,
            onDismiss = { pickingVoiceRole = null },
            onSelect = { vp ->
                onUpdateRoleVoice(target.id, vp)
                pickingVoiceRole = null
            }
        )
    }

    // 合并角色别名弹窗
    mergingSourceRole?.let { src ->
        val candidates = remember(roles, src) {
            roles.filter { !it.isHidden && it.id != src.id }
        }
        var mergeSearch by remember { mutableStateOf("") }
        val filteredCands = remember(candidates, mergeSearch) {
            if (mergeSearch.isBlank()) candidates.take(40)
            else candidates.filter { it.name.contains(mergeSearch, ignoreCase = true) }.take(40)
        }
        AlertDialog(
            onDismissRequest = { mergingSourceRole = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("将「${src.name}」合并为他人别名", fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.height(340.dp)) {
                    BentoSearchField(
                        value = mergeSearch,
                        onValueChange = { mergeSearch = it },
                        placeholder = "搜索目标主名..."
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(filteredCands, key = { it.id }) { tgt ->
                            BentoNestedTile(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    onMergeRoleInto(src.id, tgt.id)
                                    mergingSourceRole = null
                                }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(tgt.name, fontWeight = FontWeight.SemiBold, color = palette.textPrimary)
                                    Text("发言 ${tgt.dialogueCount}次", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { mergingSourceRole = null }) { Text("取消") }
            }
        )
    }

    if (llmProgress != null) {
        AlertDialog(
            onDismissRequest = {},
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("AI 精修角色", fontWeight = FontWeight.Bold) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), color = palette.accent)
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(llmProgress)
                }
            },
            confirmButton = {}
        )
    }

    if (showSmallModelVerifyDialog) {
        var readMode by remember { mutableStateOf(com.multitts.assigner.engine.ChapterReadMode.SMART_WINDOW) }
        var verifyScope by remember { mutableStateOf(com.multitts.assigner.engine.VerifyScope.AI_ADAPTIVE) }
        var checkNamePurify by remember { mutableStateOf(true) }
        var checkTitleAlias by remember { mutableStateOf(true) }
        var checkGenderAge by remember { mutableStateOf(true) }
        val hasLocalSource = book.sourceUri.isNotBlank()
        val hasLegadoSource = book.legadoBookUrl.isNotBlank()

        AlertDialog(
            onDismissRequest = { showSmallModelVerifyDialog = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    "端侧小模型章节复核",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // 1. 原书正文关联状态
                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = when {
                                        hasLocalSource -> "已关联原书文件，可回读对应章节"
                                        hasLegadoSource -> "已关联阅读书籍，将直连拉取原章"
                                        else -> "未关联原书文件（旧书）"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (hasLocalSource || hasLegadoSource) palette.accent else palette.danger
                                )
                            }
                            if (!hasLegadoSource) {
                                Text(
                                    text = if (hasLocalSource) {
                                        "来源：${book.fileName}"
                                    } else {
                                        "补选一次原 TXT/EPUB 后，小模型即可回到定位章节通读剧情；也可直接用已存例句继续。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary
                                )
                                TextButton(
                                    onClick = onRelinkBookSource,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) {
                                    Text(
                                        text = if (hasLocalSource) "更换原书文件" else "补选原书文件（推荐）",
                                        color = palette.accent,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }

                    // 2. 章节阅读粒度
                    Text(
                        text = "章节阅读粒度",
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.textSecondary
                    )
                    com.multitts.assigner.engine.ChapterReadMode.entries.forEach { mode ->
                        BentoNestedTile(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 14.dp,
                            onClick = { readMode = mode }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = readMode == mode,
                                    onClick = { readMode = mode },
                                    colors = RadioButtonDefaults.colors(selectedColor = palette.accent)
                                )
                                Column {
                                    Text(
                                        text = mode.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.textPrimary
                                    )
                                    Text(
                                        text = mode.desc,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.textSecondary
                                    )
                                }
                            }
                        }
                    }

                    // 3. 复核范围
                    Text(
                        text = "复核角色范围",
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.textSecondary
                    )
                    BentoSegmentedBar(
                        items = com.multitts.assigner.engine.VerifyScope.entries,
                        selected = verifyScope,
                        labelProvider = { it.label },
                        onSelect = { verifyScope = it }
                    )

                    // 4. 复核项目勾选
                    Text(
                        text = "复核判断项目",
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.textSecondary
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { checkNamePurify = !checkNamePurify },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checkNamePurify,
                                onCheckedChange = { checkNamePurify = it },
                                colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                            )
                            Text("吞字与非人名净化（如「杨间道」→「杨间」）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { checkTitleAlias = !checkTitleAlias },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checkTitleAlias,
                                onCheckedChange = { checkTitleAlias = it },
                                colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                            )
                            Text("称谓与真实人名归并（如「张道长」=「张道流」）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { checkGenderAge = !checkGenderAge },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checkGenderAge,
                                onCheckedChange = { checkGenderAge = it },
                                colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                            )
                            Text("结合章节描写纠偏性别与年龄段（优化音色）", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = checkNamePurify || checkTitleAlias || checkGenderAge,
                    onClick = {
                        showSmallModelVerifyDialog = false
                        onRunSmallModelVerify(
                            com.multitts.assigner.engine.SmallModelVerifyOptions(
                                readMode = readMode,
                                scope = verifyScope,
                                checkNamePurify = checkNamePurify,
                                checkTitleAliasMerge = checkTitleAlias,
                                checkGenderAndAge = checkGenderAge
                            )
                        )
                    }
                ) {
                    Text("开始章节复核", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSmallModelVerifyDialog = false }) {
                    Text("取消")
                }
            }
        )
    }

    if (showScriptPreannotateDialog) {
        val dialogContext = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        var batteryOptIgnored by remember {
            mutableStateOf(isBatteryOptIgnoredInRoles(dialogContext))
        }
        DisposableEffect(lifecycleOwner, dialogContext) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    batteryOptIgnored = isBatteryOptIgnoredInRoles(dialogContext)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        var selectedRange by remember {
            mutableStateOf(com.multitts.assigner.engine.ScriptPreannotateRange.REMAINING_CHAPTERS)
        }
        var maxChapters by remember { mutableIntStateOf(50) }
        var skipAlreadyAnnotated by remember { mutableStateOf(true) }
        var overwriteExisting by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showScriptPreannotateDialog = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("离线全书剧本预标注", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "使用本地大模型在后台提前完成对白与心理归属，听书实时命中 0ms 零延迟且可直接导/入标准 JSON 剧本。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    if (!batteryOptIgnored) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = palette.amber.copy(alpha = 0.12f),
                            border = BorderStroke(0.8.dp, palette.amber.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "未关闭电池优化，长时间后台运行可能被系统暂停",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = { requestIgnoreBatteryOptInRoles(dialogContext) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "去设置",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.accent
                                    )
                                }
                            }
                        }
                    }
                    BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            val entries = bookScriptStats?.entryCount ?: 0
                            val chaps = bookScriptStats?.chapterCount ?: 0
                            if (entries > 0) {
                                Text(
                                    "当前已标注：$chaps 章 · $entries 条台词归属",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.accent
                                )
                                val sizeKb = (bookScriptStats?.fileSizeBytes ?: 0L) / 1024L
                                Text(
                                    "来源模型：${bookScriptStats?.modelName?.ifBlank { "默认" }} · 体积 ${sizeKb.coerceAtLeast(1)} KB",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textSecondary
                                )
                            } else {
                                Text(
                                    "当前书籍暂无已缓存剧本，可直接离线预标注或导入 JSON 剧本",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }

                    Text(
                        "标注范围",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        com.multitts.assigner.engine.ScriptPreannotateRange.entries.forEach { range ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectedRange = range },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = selectedRange == range,
                                    onClick = { selectedRange = range },
                                    colors = RadioButtonDefaults.colors(selectedColor = palette.accent)
                                )
                                Text(
                                    text = range.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textPrimary
                                )
                            }
                        }
                    }

                    if (selectedRange == com.multitts.assigner.engine.ScriptPreannotateRange.FIRST_N_CHAPTERS) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("前 N 章:", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                            listOf(20, 50, 100, 200).forEach { count ->
                                val active = maxChapters == count
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (active) palette.accent else palette.nestedTile,
                                    modifier = Modifier.clickable { maxChapters = count }
                                ) {
                                    Text(
                                        text = "${count}章",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (active) Color.White else palette.textPrimary,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { skipAlreadyAnnotated = !skipAlreadyAnnotated },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = skipAlreadyAnnotated,
                            onCheckedChange = { skipAlreadyAnnotated = it },
                            colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                        )
                        Text(
                            "跳过已标注章节（支持中途停止后续标）",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textPrimary
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val next = !overwriteExisting
                                overwriteExisting = next
                                if (next) skipAlreadyAnnotated = false
                            },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = overwriteExisting,
                            onCheckedChange = { next ->
                                overwriteExisting = next
                                if (next) skipAlreadyAnnotated = false
                            },
                            colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                        )
                        Text(
                            "覆盖已有台词标注（重刷时启用）",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textPrimary
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            showScriptPreannotateDialog = false
                            showBookExportDialog = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.5f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, tint = palette.accent, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            "导出外部 AI 疑难对话定位包 / 正文 (.zip/.txt/.epub)",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onImportBookScript() },
                            modifier = Modifier.weight(1.1f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Text("导入 v1/v2/.gz", style = MaterialTheme.typography.labelSmall)
                        }
                        OutlinedButton(
                            enabled = (bookScriptStats?.entryCount ?: 0) > 0,
                            onClick = { onExportBookScript(true) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Text("导出 v2.gz", style = MaterialTheme.typography.labelSmall)
                        }
                        OutlinedButton(
                            enabled = (bookScriptStats?.entryCount ?: 0) > 0,
                            onClick = { onExportBookScript(false) },
                            modifier = Modifier.weight(0.95f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Text("导出 JSON", style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(
                            enabled = (bookScriptStats?.entryCount ?: 0) > 0,
                            onClick = { onClearBookScript() },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                        ) {
                            Text("清空", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showScriptPreannotateDialog = false
                        onStartBookScriptPreannotate(
                            com.multitts.assigner.engine.ScriptPreannotateOptions(
                                range = selectedRange,
                                maxChapters = maxChapters,
                                skipAlreadyAnnotated = skipAlreadyAnnotated,
                                overwriteExisting = overwriteExisting
                            )
                        )
                    }
                ) {
                    Text("开始后台预标注", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showScriptPreannotateDialog = false }) {
                    Text("关闭")
                }
            }
        )
    }

    if (showNoKeyHint) {
        AlertDialog(
            onDismissRequest = { showNoKeyHint = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("尚未填写 AI API Key", fontWeight = FontWeight.Bold) },
            text = { Text("AI 精修是可选功能。如需使用大模型进一步合并别名或精修角色属性，请先到底部「设置」页填入你自己的 OpenAI / DeepSeek API Key。") },
            confirmButton = {
                TextButton(onClick = { showNoKeyHint = false }) {
                    Text("知道了", color = palette.accent)
                }
            }
        )
    }

    roleChapterPreview?.let { preview ->
        RoleChapterPreviewDialog(
            preview = preview,
            isLegadoBook = book.legadoBookUrl.isNotBlank(),
            onRelinkBookSource = onRelinkBookSource,
            onDismiss = onDismissRoleChapterPreview
        )
    }
}

@Composable
private fun ActionPill(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = palette.card,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = palette.accent)
            Spacer(modifier = Modifier.width(5.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = palette.textPrimary, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun MiniRoundStepButton(text: String, onClick: () -> Unit) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = palette.nestedTile
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = palette.accent
        )
    }
}

@Composable
private fun BentoRoleCard(
    rank: Int,
    role: RoleItem,
    voiceEntity: VoiceProfileEntity?,
    dynamicTier: VoiceTier?,
    bookTotalChars: Long,
    isIntervalReused: Boolean,
    batchSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelect: () -> Unit = {},
    onEditProfile: () -> Unit,
    onPickVoice: () -> Unit,
    onToggleLock: () -> Unit,
    onToggleHidden: () -> Unit,
    onDelete: () -> Unit = {},
    onMerge: () -> Unit,
    onViewChapter: () -> Unit = {}
) {
    val palette = LocalBentoPalette.current
    var expandedContext by remember { mutableStateOf(false) }
    val tier = dynamicTier ?: voiceEntity?.let { runCatching { VoiceTier.valueOf(it.tier) }.getOrNull() }
    val hasValidSpan = role.firstPos >= 0L && role.lastPos >= role.firstPos && bookTotalChars > 0L

    BentoCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        borderColor = if (batchSelectionMode && isSelected) palette.accent else null,
        onClick = if (batchSelectionMode) onToggleSelect else null,
        contentPadding = PaddingValues(13.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (batchSelectionMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onToggleSelect() },
                    colors = CheckboxDefaults.colors(checkedColor = palette.accent),
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            StatusTagChip(
                text = "#$rank",
                containerColor = palette.accentSoft,
                textColor = palette.accent
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = role.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    if (role.isDynamic) {
                        StatusTagChip(
                            text = "动态发现",
                            containerColor = palette.statusGreenBg,
                            textColor = palette.statusGreen
                        )
                    }
                }
                if (role.aliases.isNotEmpty()) {
                    Text(
                        text = "正则: ${role.buildRegex()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            StatusTagChip(text = "发言 ${role.dialogueCount} · 总 ${role.totalCount}")
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BentoNestedTile(
                modifier = Modifier,
                cornerRadius = 12.dp,
                onClick = onEditProfile
            ) {
                Text(
                    text = "${role.gender.label} · ${role.ageGroup.label}",
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary
                )
            }

            BentoNestedTile(
                modifier = Modifier.weight(1f),
                cornerRadius = 12.dp,
                onClick = onPickVoice
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (tier != null) {
                        Surface(
                            color = tierContainerColor(tier, palette.isDark),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = tier.badge,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                color = tierTextColor(tier, palette.isDark),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = role.speakerName ?: "未分配（低于阈值）",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        if (hasValidSpan || isIntervalReused) {
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasValidSpan) {
                    val startPct = ((role.firstPos * 100.0) / bookTotalChars).roundToInt().coerceIn(0, 100)
                    val endPct = ((role.lastPos * 100.0) / bookTotalChars).roundToInt().coerceIn(startPct, 100)
                    StatusTagChip(
                        text = if (startPct == endPct) "出场 ${startPct}%" else "出场 ${startPct}%~${endPct}%"
                    )
                }
                if (isIntervalReused) {
                    StatusTagChip(
                        text = "区间复用",
                        containerColor = palette.statusGreenBg,
                        textColor = palette.statusGreen
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (expandedContext) "收起语境" else "查看语境 (${role.sampleContexts.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { expandedContext = !expandedContext }
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                )
                Text(
                    text = "查看原文章节",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.accentSoft)
                        .clickable(onClick = onViewChapter)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }

            Row {
                IconButton(onClick = onEditProfile, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "编辑名称、别名与性别年龄",
                        modifier = Modifier.size(17.dp),
                        tint = palette.textSecondary
                    )
                }
                IconButton(onClick = onToggleLock, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = if (role.isLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                        contentDescription = "锁定音色",
                        modifier = Modifier.size(17.dp),
                        tint = if (role.isLocked) palette.accent else palette.textSecondary
                    )
                }
                IconButton(onClick = onMerge, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.CallMerge,
                        contentDescription = "合并为他人别名",
                        modifier = Modifier.size(17.dp),
                        tint = palette.textSecondary
                    )
                }
                IconButton(onClick = onToggleHidden, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = if (role.isHidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                        contentDescription = if (role.isHidden) "恢复显示" else "屏蔽此条目",
                        modifier = Modifier.size(17.dp),
                        tint = palette.textSecondary
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "彻底删除此角色",
                        modifier = Modifier.size(17.dp),
                        tint = palette.danger
                    )
                }
            }
        }

        if (expandedContext && role.sampleContexts.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            BentoNestedTile(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 12.dp
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    role.sampleContexts.forEach { ctx ->
                        Text("· $ctx", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun VoicePickerDialog(
    role: RoleItem,
    voices: List<VoiceProfileEntity>,
    dynamicTierMap: Map<String, VoiceTier>,
    onDismiss: () -> Unit,
    onSelect: (VoiceProfile) -> Unit
) {
    val palette = LocalBentoPalette.current
    var query by remember { mutableStateOf("") }
    val preferredPool = VoicePool.from(role.gender, role.ageGroup)
    val candidates = remember(voices, query, preferredPool) {
        voices.filter { !it.isBlacklisted }
            .filter {
                query.isBlank() ||
                    it.speakerName.contains(query, ignoreCase = true) ||
                    it.desc.contains(query, ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<VoiceProfileEntity> { preferredPool != null && it.pool == preferredPool.name }
                    .thenByDescending { it.isPinned }
                    .thenBy { if (it.customOrder >= 0) 0 else 1 }
                    .thenBy { if (it.customOrder >= 0) it.customOrder else Int.MAX_VALUE }
                    .thenByDescending { it.naturalnessScore }
            )
            .take(80)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(22.dp),
        title = { Text("为「${role.name}」选音色", fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.height(380.dp)) {
                BentoSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索音色名..."
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(candidates, key = { it.id }) { entity ->
                        val vp = entity.toProfile()
                        BentoNestedTile(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { onSelect(vp) }
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val tier = dynamicTierMap[vp.id] ?: vp.tier
                                Surface(
                                    color = tierContainerColor(tier, palette.isDark),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = tier.badge,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        color = tierTextColor(tier, palette.isDark),
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            vp.speakerName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = palette.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (entity.isMissingInMultiTts) {
                                            Text(
                                                "[未导入Multitts]",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = palette.textSecondary.copy(alpha = 0.72f),
                                                maxLines = 1
                                            )
                                        }
                                    }
                                    Text(
                                        "${vp.pool.label} · ${vp.sampleRate / 1000}k · ${vp.desc}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun RoleChapterPreviewDialog(
    preview: MainViewModel.RoleChapterPreviewState,
    isLegadoBook: Boolean,
    onRelinkBookSource: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalBentoPalette.current
    var viewTab by remember(preview.roleName, preview.chapter?.chapterTitle) { mutableIntStateOf(0) }
    val terms = remember(preview.roleName, preview.aliases) {
        (listOf(preview.roleName) + preview.aliases)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        shape = RoundedCornerShape(22.dp),
        title = {
            Column {
                Text(
                    text = preview.chapter?.chapterTitle?.ifBlank { "原文章节正文" } ?: "定位「${preview.roleName}」原文章节",
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = palette.textPrimary
                )
                Text(
                    text = "高亮角色：${preview.roleName}" + if (preview.aliases.isNotEmpty()) " (${preview.aliases.joinToString(" / ")})" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when {
                    preview.isLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = palette.accent)
                                Spacer(modifier = Modifier.height(10.dp))
                                Text("正在定位章节并读取正文...", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                            }
                        }
                    }

                    preview.errorMessage != null -> {
                        Text(
                            text = preview.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.danger
                        )
                        if (preview.isSourceUnavailable && !isLegadoBook) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Button(
                                onClick = onRelinkBookSource,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("补选原书 TXT / EPUB 文件")
                            }
                        }
                    }

                    preview.chapter != null -> {
                        BentoSegmentedBar(
                            items = listOf(0, 1),
                            selected = viewTab,
                            labelProvider = { idx -> if (idx == 0) "聚焦剧情片段" else "整章完整正文" },
                            onSelect = { viewTab = it }
                        )
                        val rawBody = if (viewTab == 0) {
                            preview.chapter.focusedWindow.ifBlank { preview.chapter.fullText }
                        } else {
                            preview.chapter.fullText
                        }
                        val highlighted = remember(rawBody, terms, palette) {
                            buildHighlightedChapterText(
                                text = rawBody,
                                terms = terms,
                                highlightBg = palette.accentSoft,
                                highlightFg = palette.accent
                            )
                        }
                        BentoNestedTile(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                            cornerRadius = 14.dp
                        ) {
                            SelectionContainer {
                                Text(
                                    text = highlighted,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 320.dp)
                                        .verticalScroll(rememberScrollState())
                                        .padding(12.dp),
                                    fontSize = 13.5.sp,
                                    lineHeight = 21.sp,
                                    color = palette.textPrimary
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = palette.accent, fontWeight = FontWeight.Bold)
            }
        }
    )
}

private fun buildHighlightedChapterText(
    text: String,
    terms: List<String>,
    highlightBg: Color,
    highlightFg: Color
) = buildAnnotatedString {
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

private fun isBatteryOptIgnoredInRoles(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestIgnoreBatteryOptInRoles(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:${context.packageName}")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching {
        context.startActivity(direct)
    }.onFailure {
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }
}
