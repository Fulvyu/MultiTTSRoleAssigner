package com.multitts.assigner.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.multitts.assigner.data.db.EngineStateEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.TierCutoffs
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.VoiceTierResolver
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.rules.AudioEffectAssetEntry
import com.multitts.assigner.proxy.rules.UserSoundEffectItem
import com.multitts.assigner.ui.components.BentoCard
import com.multitts.assigner.ui.components.BentoNestedTile
import com.multitts.assigner.ui.components.BentoSearchField
import com.multitts.assigner.ui.components.BentoSegmentedBar
import com.multitts.assigner.ui.components.BentoToggleCard
import com.multitts.assigner.ui.components.StatusTagChip
import com.multitts.assigner.ui.components.TierCutoffsEditorContent
import com.multitts.assigner.ui.theme.LocalBentoPalette
import com.multitts.assigner.ui.theme.tierContainerColor
import com.multitts.assigner.ui.theme.tierTextColor

private enum class VoiceTabFilter {
    NEW_PENDING,
    ALL,
    POOL,
    EXCLUDED
}

@Composable
fun VoicesScreen(
    voices: List<VoiceProfileEntity>,
    engines: List<EngineStateEntity>,
    onlineVoiceIds: Set<String> = emptySet(),
    excludeAllNarrators: Boolean,
    tierCutoffs: TierCutoffs,
    auditioningVoiceId: String? = null,
    proxySettings: ProxySettings = ProxySettings(),
    linkedMultiTtsDirName: String = "",
    isSyncingMultiTtsDir: Boolean = false,
    userSoundEffects: List<UserSoundEffectItem> = emptyList(),
    packAudioAssets: List<AudioEffectAssetEntry> = emptyList(),
    soundEffectsEnabled: Boolean = false,
    onToggleSoundEffectsEnabled: (Boolean) -> Unit = {},
    onImportSoundEffects: () -> Unit = {},
    onAuditionSoundEffect: (mp3FileName: String, displayName: String) -> Unit = { _, _ -> },
    onUpdateUserSoundEffect: (id: String, displayName: String, triggerKeywords: String, enabled: Boolean) -> Unit = { _, _, _, _ -> },
    onDeleteUserSoundEffect: (id: String, displayName: String) -> Unit = { _, _ -> },
    onClearImportedSoundPack: () -> Unit = {},
    onLinkMultiTtsDir: () -> Unit = {},
    onRefreshMultiTtsDir: () -> Unit = {},
    onApproveNewVoice: (voiceId: String, displayName: String) -> Unit = { _, _ -> },
    onApproveAllNewVoices: () -> Unit = {},
    onUpdateVoiceGrouping: (voiceId: String, displayName: String, pool: VoicePool, gender: Gender, isNarrator: Boolean) -> Unit = { _, _, _, _, _ -> },
    onDeleteVoice: (voiceId: String, alsoDeleteSourceFile: Boolean) -> Unit = { _, _ -> },
    onExcludeAndDeleteMultiTtsFile: (voiceId: String) -> Unit = {},
    onAuditionVoice: (VoiceProfile) -> Unit = {},
    onStopAudition: () -> Unit = {},
    onSyncForwarderVoices: () -> Unit = {},
    onSetSpecialVoice: (SpecialVoiceSlot, VoiceProfile) -> Unit = { _, _ -> },
    onUpdateTierCutoffs: (TierCutoffs) -> Unit,
    onToggleExcludeNarrators: (Boolean) -> Unit,
    onToggleEngine: (String, Boolean) -> Unit,
    onTogglePin: (String, Boolean) -> Unit,
    onToggleBlacklist: (String, Boolean) -> Unit,
    onToggleNarratorExcluded: (String, Boolean) -> Unit,
    onSavePoolOrder: (List<String>) -> Unit,
    onMoveVoiceToRank: (poolVoices: List<VoiceProfileEntity>, voiceId: String, targetRankOneBased: Int) -> Unit,
    onMoveVoiceToTier: (poolName: String, voiceId: String, targetTier: VoiceTier) -> Unit,
    onResetPoolOrder: (String) -> Unit,
    onImportVoicePack: () -> Unit,
    onDeleteCustomVoicePack: (engineCode: String, engineName: String) -> Unit
) {
    val palette = LocalBentoPalette.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    var tabFilter by remember { mutableStateOf(VoiceTabFilter.POOL) }
    var selectedPool by remember { mutableStateOf<VoicePool?>(VoicePool.YOUNG_MALE) }
    var selectedSourceScope by remember { mutableStateOf(VoiceSourceScope.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var rankDialogTarget by remember { mutableStateOf<Pair<VoiceProfileEntity, Int>?>(null) }
    var tierDialogTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var specialSlotTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var regroupDialogTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var deleteSourceDialogTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var editSoundEffectTarget by remember { mutableStateOf<UserSoundEffectItem?>(null) }
    var showCutoffsDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }

    val pendingNewCount = remember(voices) { voices.count { it.isPendingReview } }
    val excludedCount = remember(voices) { voices.count { it.isBlacklisted && !it.isPendingReview } }
    val totalSoundEffectCount = userSoundEffects.size + packAudioAssets.size

    val enabledEngineSet = remember(engines) {
        engines.filter { it.isEnabled }.map { it.engineCode }.toSet()
    }

    val dynamicTierMap = remember(voices, enabledEngineSet, excludeAllNarrators, tierCutoffs) {
        VoiceTierResolver.resolveEntityTiers(
            voices = voices.filter { !it.isPendingReview },
            enabledEngines = enabledEngineSet,
            excludeAllNarrators = excludeAllNarrators,
            cutoffs = tierCutoffs
        )
    }

    val filteredVoices = remember(voices, tabFilter, selectedPool, selectedSourceScope, onlineVoiceIds, searchQuery, enabledEngineSet, excludeAllNarrators) {
        voices.filter { v ->
            val isOnline = v.id in onlineVoiceIds
            val matchScope = when (selectedSourceScope) {
                VoiceSourceScope.ALL -> true
                VoiceSourceScope.OFFLINE_ONLY -> !isOnline
                VoiceSourceScope.ONLINE_ONLY -> isOnline
            }
            val matchTab = when (tabFilter) {
                VoiceTabFilter.NEW_PENDING -> v.isPendingReview
                VoiceTabFilter.EXCLUDED -> v.isBlacklisted && !v.isPendingReview
                VoiceTabFilter.ALL -> !v.isPendingReview && !v.isBlacklisted
                VoiceTabFilter.POOL -> !v.isPendingReview && !v.isBlacklisted &&
                    (selectedPool == null || v.pool == selectedPool!!.name)
            }
            matchScope &&
                matchTab &&
                (searchQuery.isBlank() ||
                    v.speakerName.contains(searchQuery, ignoreCase = true) ||
                    v.displayName.contains(searchQuery, ignoreCase = true) ||
                    v.desc.contains(searchQuery, ignoreCase = true) ||
                    v.id.contains(searchQuery, ignoreCase = true))
        }.sortedWith(
            if (tabFilter == VoiceTabFilter.NEW_PENDING) {
                compareByDescending<VoiceProfileEntity> { it.discoveredAtMs }.thenBy { it.id }
            } else {
                compareBy<VoiceProfileEntity> {
                    !VoiceTierResolver.isEntityEligible(it, enabledEngineSet, excludeAllNarrators)
                }.then(VoiceTierResolver.entityComparator)
            }
        )
    }

    val canReorder = tabFilter == VoiceTabFilter.POOL && selectedPool != null &&
        selectedSourceScope == VoiceSourceScope.ALL && searchQuery.isBlank()
    val hasCustomOrder = remember(filteredVoices) { filteredVoices.any { it.customOrder >= 0 } }

    val listState = rememberLazyListState()
    val localVoices = remember { mutableStateListOf<VoiceProfileEntity>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var pointerY by remember { mutableFloatStateOf(0f) }
    var grabOffsetY by remember { mutableFloatStateOf(0f) }
    var draggedItemHeight by remember { mutableFloatStateOf(0f) }
    val latestOnSavePoolOrder by rememberUpdatedState(onSavePoolOrder)

    // 仅在数据源实际更新且当前未在拖拽时同步列表，避免松手瞬间闪回旧顺序
    LaunchedEffect(filteredVoices) {
        if (draggingId == null) {
            localVoices.clear()
            localVoices.addAll(filteredVoices)
        }
    }

    fun checkAndPerformSwap() {
        val id = draggingId ?: return
        val curIdx = localVoices.indexOfFirst { it.id == id }
        if (curIdx < 0) return

        val visible = listState.layoutInfo.visibleItemsInfo
        if (visible.isEmpty()) return
        val currentInfo = visible.firstOrNull { it.key == id }
        if (currentInfo != null && currentInfo.index != curIdx) {
            // 等待上一轮换位完成重排后再判断是否继续换位，杜绝乒乓抖动
            return
        }

        val draggedTop = pointerY - grabOffsetY
        val draggedCenter = draggedTop + draggedItemHeight / 2f

        var targetIdx = curIdx
        if (currentInfo == null) {
            val midViewport = listState.layoutInfo.viewportSize.height / 2f
            targetIdx = if (pointerY < midViewport) visible.first().index else visible.last().index
        } else {
            for (item in visible) {
                val itemIdx = item.index
                if (itemIdx == curIdx) continue
                val itemCenter = item.offset + item.size / 2f
                if (itemIdx > curIdx && draggedCenter > itemCenter) {
                    if (itemIdx > targetIdx) targetIdx = itemIdx
                } else if (itemIdx < curIdx && draggedCenter < itemCenter) {
                    if (targetIdx == curIdx || itemIdx < targetIdx) targetIdx = itemIdx
                }
            }
        }

        val clamped = targetIdx.coerceIn(0, localVoices.lastIndex)
        if (clamped != curIdx) {
            val firstIdx = listState.firstVisibleItemIndex
            val firstOff = listState.firstVisibleItemScrollOffset
            val moved = localVoices.removeAt(curIdx)
            localVoices.add(clamped, moved)
            // 首可见项被移走或顶替时锁住视口滚动锚点，彻底杜绝拖第 1 名时列表狂跳
            if (curIdx == firstIdx || clamped == firstIdx) {
                listState.requestScrollToItem(firstIdx, firstOff)
            }
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    // 拖拽进入顶部/底部边缘热区时才触发平滑自动翻页
    LaunchedEffect(draggingId) {
        val activeId = draggingId ?: return@LaunchedEffect
        val edgeZonePx = with(density) { 68.dp.toPx() }
        val maxSpeedPxPerSec = with(density) { 520.dp.toPx() }
        var lastFrameNanos = 0L
        while (draggingId == activeId) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L) {
                    val dtSec = ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    val viewportH = listState.layoutInfo.viewportSize.height.toFloat()
                    if (viewportH > 1f) {
                        val effectiveEdge = minOf(edgeZonePx, viewportH * 0.22f)
                        val scrollDir = when {
                            pointerY > viewportH - effectiveEdge && listState.canScrollForward -> {
                                ((pointerY - (viewportH - effectiveEdge)) / effectiveEdge).coerceIn(0f, 1f)
                            }
                            pointerY < effectiveEdge && listState.canScrollBackward -> {
                                -((effectiveEdge - pointerY) / effectiveEdge).coerceIn(0f, 1f)
                            }
                            else -> 0f
                        }
                        if (scrollDir != 0f) {
                            val delta = scrollDir * maxSpeedPxPerSec * dtSec
                            listState.dispatchRawDelta(delta)
                            checkAndPerformSwap()
                        }
                    }
                }
                lastFrameNanos = frameNanos
            }
        }
    }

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
                text = "音色分级池 (${voices.size})",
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
                        .clickable { showCutoffsDialog = true },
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
                            Icons.Default.Settings,
                            contentDescription = "音色池设置",
                            tint = palette.accent,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "设置",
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
                        .clickable { showImportDialog = true },
                    shape = RoundedCornerShape(12.dp),
                    color = palette.accent
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            Icons.Default.FileOpen,
                            contentDescription = "导入语音包",
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "导入",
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

        // MultiTTS 目录同步链接栏（启动自动读取 + 手动刷新 + 差集识别新音色）
        BentoCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 16.dp,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.FolderOpen,
                    contentDescription = null,
                    tint = palette.accent,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (linkedMultiTtsDirName.isNotBlank()) {
                            "已链接：$linkedMultiTtsDirName"
                        } else {
                            "未链接 MultiTTS 语音目录"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (linkedMultiTtsDirName.isNotBlank()) {
                            "启动时自动同步 · 新音色自动进 NEW 栏"
                        } else {
                            "授权 MultiTTS 目录后可自动同步与删源文件"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !isSyncingMultiTtsDir) { onLinkMultiTtsDir() },
                    shape = RoundedCornerShape(10.dp),
                    color = palette.nestedTile
                ) {
                    Text(
                        text = if (linkedMultiTtsDirName.isNotBlank()) "换目录" else "链接目录",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (linkedMultiTtsDirName.isNotBlank()) {
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !isSyncingMultiTtsDir) { onRefreshMultiTtsDir() },
                        shape = RoundedCornerShape(10.dp),
                        color = palette.accentSoft
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (isSyncingMultiTtsDir) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(13.dp),
                                    strokeWidth = 2.dp,
                                    color = palette.accent
                                )
                            } else {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = "刷新目录",
                                    tint = palette.accent,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                            Text(
                                text = "刷新",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.accent,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // 引擎开关圆角胶囊条
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(engines, key = { it.engineCode }) { eng ->
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onToggleEngine(eng.engineCode, !eng.isEnabled) },
                    shape = RoundedCornerShape(14.dp),
                    color = if (eng.isEnabled) palette.accent else palette.card,
                    border = if (eng.isEnabled) null else BorderStroke(1.dp, palette.border)
                ) {
                    Text(
                        text = "${eng.engineName} (${eng.voiceCount})",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (eng.isEnabled) Color.White else palette.textSecondary
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        BentoSearchField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = "搜索音色名、描述或 code..."
        )

        Spacer(modifier = Modifier.height(8.dp))

        // 离线 / 在线 筛选胶囊
        BentoSegmentedBar(
            items = VoiceSourceScope.entries,
            selected = selectedSourceScope,
            labelProvider = { scope ->
                when (scope) {
                    VoiceSourceScope.ALL -> "全部(${voices.size})"
                    VoiceSourceScope.OFFLINE_ONLY -> "仅离线(${voices.count { it.id !in onlineVoiceIds }})"
                    VoiceSourceScope.ONLINE_ONLY -> "仅在线(${voices.count { it.id in onlineVoiceIds }})"
                }
            },
            onSelect = { selectedSourceScope = it }
        )

        Spacer(modifier = Modifier.height(8.dp))

        // NEW 待审核 / 全部 / 8 大音色池 / 已排除 胶囊切换条
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                val selected = tabFilter == VoiceTabFilter.NEW_PENDING
                val hasNew = pendingNewCount > 0
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { tabFilter = VoiceTabFilter.NEW_PENDING },
                    shape = RoundedCornerShape(14.dp),
                    color = when {
                        selected -> if (hasNew) Color(0xFFE67E22) else palette.accent
                        hasNew -> Color(0xFFE67E22).copy(alpha = 0.14f)
                        else -> palette.card
                    },
                    border = if (selected || hasNew) null else BorderStroke(1.dp, palette.border)
                ) {
                    Text(
                        text = "NEW ($pendingNewCount)",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            selected -> Color.White
                            hasNew -> Color(0xFFD35400)
                            else -> palette.textSecondary
                        }
                    )
                }
            }
            item {
                val selected = tabFilter == VoiceTabFilter.ALL
                val activeCount = remember(voices) { voices.count { !it.isPendingReview && !it.isBlacklisted } }
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            tabFilter = VoiceTabFilter.ALL
                            selectedPool = null
                        },
                    shape = RoundedCornerShape(14.dp),
                    color = if (selected) palette.accent else palette.card,
                    border = if (selected) null else BorderStroke(1.dp, palette.border)
                ) {
                    Text(
                        text = "全部 ($activeCount)",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) Color.White else palette.textSecondary
                    )
                }
            }
            items(VoicePool.entries.toTypedArray()) { pool ->
                val cnt = remember(voices, pool) {
                    voices.count { !it.isPendingReview && !it.isBlacklisted && it.pool == pool.name }
                }
                val selected = tabFilter == VoiceTabFilter.POOL && selectedPool == pool
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            tabFilter = VoiceTabFilter.POOL
                            selectedPool = pool
                        },
                    shape = RoundedCornerShape(14.dp),
                    color = if (selected) palette.accent else palette.card,
                    border = if (selected) null else BorderStroke(1.dp, palette.border)
                ) {
                    Text(
                        text = "${pool.label}($cnt)",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) Color.White else palette.textSecondary
                    )
                }
            }
            item {
                val selected = tabFilter == VoiceTabFilter.EXCLUDED
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { tabFilter = VoiceTabFilter.EXCLUDED },
                    shape = RoundedCornerShape(14.dp),
                    color = if (selected) palette.danger else palette.card,
                    border = if (selected) null else BorderStroke(1.dp, palette.border)
                ) {
                    Text(
                        text = "已排除 ($excludedCount)",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) Color.White else palette.textSecondary
                    )
                }
            }
        }

        if (tabFilter == VoiceTabFilter.NEW_PENDING) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFE67E22).copy(alpha = 0.12f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (pendingNewCount > 0) {
                            "NEW 栏音色试听确认前不参与自动配音，可留下、改分组或删除"
                        } else {
                            "暂无待审核新音色，导入新音色或刷新 MultiTTS 目录后会自动出现"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFD35400),
                        modifier = Modifier.weight(1f)
                    )
                    if (pendingNewCount > 0) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onApproveAllNewVoices() },
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFFE67E22)
                        ) {
                            Text(
                                text = "全部留下",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }
        }

        if (canReorder) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = palette.accentSoft
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "按住 = 手柄或长按卡片拖动 · 拖到顶/底翻页",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (hasCustomOrder) {
                        Text(
                            text = "恢复默认",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = palette.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { selectedPool?.let { onResetPoolOrder(it.name) } }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (voices.isEmpty()) {
            BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 20.dp) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "当前音色库为空（0 个声音）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Text(
                        text = "新版本已移除全部内置语音引擎。请点击下方导入你的 MultiTTS 离线/在线语音包（.zip / config.yaml / voice_pool.yaml），导入后即可离线与在线同池混播。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    FilledTonalButton(
                        onClick = onImportVoicePack,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入 MultiTTS 语音包 / 声音池")
                    }
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(canReorder) {
                    if (!canReorder) return@pointerInput
                    val handleWidthPx = with(density) { 52.dp.toPx() }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val hitInfo = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                            down.position.y >= item.offset && down.position.y <= item.offset + item.size
                        } ?: return@awaitEachGesture
                        val hitKey = hitInfo.key as? String ?: return@awaitEachGesture
                        val isOnHandle = down.position.x >= (size.width - handleWidthPx)

                        val startChange = if (isOnHandle) {
                            down.consume()
                            down
                        } else {
                            awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                        }

                        val activeInfo = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == hitKey }
                            ?: return@awaitEachGesture
                        val initialOrder = localVoices.map { it.id }

                        draggingId = hitKey
                        draggedItemHeight = activeInfo.size.toFloat()
                        pointerY = startChange.position.y
                        grabOffsetY = (startChange.position.y - activeInfo.offset.toFloat())
                            .coerceIn(0f, draggedItemHeight)
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)

                        try {
                            drag(startChange.id) { change ->
                                change.consume()
                                pointerY = change.position.y
                                checkAndPerformSwap()
                            }
                        } finally {
                            if (draggingId == hitKey) {
                                draggingId = null
                                val finalOrder = localVoices.map { it.id }
                                if (finalOrder != initialOrder) {
                                    latestOnSavePoolOrder(finalOrder)
                                }
                            }
                        }
                    }
                },
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            userScrollEnabled = (draggingId == null)
        ) {
            itemsIndexed(localVoices, key = { _, v -> v.id }) { idx, voice ->
                val isDragging = draggingId == voice.id
                val dragActive = draggingId != null
                val dynamicTier = dynamicTierMap[voice.id] ?: VoiceTier.D
                val isEligible = VoiceTierResolver.isEntityEligible(voice, enabledEngineSet, excludeAllNarrators)
                val specialTags = buildList {
                    if (proxySettings.narratorSpeakerId == voice.id || proxySettings.narratorSpeakerId == voice.speakerCode) add("旁白")
                    if (proxySettings.protagonistSpeakerId == voice.id || proxySettings.protagonistSpeakerId == voice.speakerCode) add("主角我")
                    if (proxySettings.systemSpeakerId == voice.id || proxySettings.systemSpeakerId == voice.speakerCode) add("系统")
                }
                VoiceRowCard(
                    modifier = Modifier.animateItem(
                        fadeInSpec = null,
                        placementSpec = if (isDragging) null else spring(
                            stiffness = Spring.StiffnessMediumLow,
                            visibilityThreshold = IntOffset.VisibilityThreshold
                        ),
                        fadeOutSpec = null
                    ),
                    rank = idx + 1,
                    voice = voice,
                    isOnlineVoice = (voice.id in onlineVoiceIds),
                    dynamicTier = dynamicTier,
                    isEligible = isEligible,
                    engineEnabled = voice.engineCode in enabledEngineSet,
                    canReorder = canReorder,
                    dragActive = dragActive,
                    isDragging = isDragging,
                    isAuditioningThis = (auditioningVoiceId == voice.id),
                    specialTags = specialTags,
                    listState = listState,
                    pointerYProvider = { pointerY },
                    grabOffsetYProvider = { grabOffsetY },
                    onClickBody = { if (draggingId == null) specialSlotTarget = voice },
                    onToggleAudition = {
                        if (draggingId == null) {
                            if (auditioningVoiceId == voice.id) onStopAudition() else onAuditionVoice(voice.toProfile())
                        }
                    },
                    onClickRank = {
                        if (canReorder && draggingId == null) rankDialogTarget = voice to (idx + 1)
                    },
                    onClickTier = {
                        if (isEligible && draggingId == null) tierDialogTarget = voice
                    },
                    onTogglePin = { if (draggingId == null) onTogglePin(voice.id, !voice.isPinned) },
                    onToggleBlacklist = { if (draggingId == null) onToggleBlacklist(voice.id, !voice.isBlacklisted) },
                    onToggleNarratorExcluded = {
                        if (draggingId == null) onToggleNarratorExcluded(voice.id, !voice.isNarratorExcluded)
                    },
                    onOpenRegroup = { if (draggingId == null) regroupDialogTarget = voice },
                    onApproveNew = { if (draggingId == null) onApproveNewVoice(voice.id, voice.displayName) },
                    onRequestDeleteSource = { if (draggingId == null) deleteSourceDialogTarget = voice }
                )
            }
        }
    }

    // 自由音效库条目编辑弹窗
    editSoundEffectTarget?.let { target ->
        EditSoundEffectDialog(
            item = target,
            onDismiss = { editSoundEffectTarget = null },
            onConfirm = { newName, newKeywords ->
                onUpdateUserSoundEffect(target.id, newName, newKeywords, target.enabled)
                editSoundEffectTarget = null
            }
        )
    }

    // 点击名次直达插队弹窗
    rankDialogTarget?.let { (targetVoice, curRank) ->
        var inputRank by remember(targetVoice.id) { mutableStateOf(curRank.toString()) }
        val maxRank = localVoices.size.coerceAtLeast(1)
        AlertDialog(
            onDismissRequest = { rankDialogTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "调整「${targetVoice.displayName}」顺序",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "当前在池内排第 #$curRank 名（共 $maxRank 个），输入目标名次后自动插队：",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    OutlinedTextField(
                        value = inputRank,
                        onValueChange = { v -> inputRank = v.filter { it.isDigit() } },
                        singleLine = true,
                        label = { Text("目标名次 (1~$maxRank)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    onMoveVoiceToRank(localVoices.toList(), targetVoice.id, 1)
                                    rankDialogTarget = null
                                },
                            shape = RoundedCornerShape(10.dp),
                            color = palette.accentSoft
                        ) {
                            Text(
                                "直接插到 #1",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                color = palette.accent,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    onMoveVoiceToRank(localVoices.toList(), targetVoice.id, maxRank)
                                    rankDialogTarget = null
                                },
                            shape = RoundedCornerShape(10.dp),
                            color = palette.nestedTile
                        ) {
                            Text(
                                "移到最后 #$maxRank",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                color = palette.textSecondary,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val targetNum = inputRank.toIntOrNull()?.coerceIn(1, maxRank) ?: curRank
                    onMoveVoiceToRank(localVoices.toList(), targetVoice.id, targetNum)
                    rankDialogTarget = null
                }) {
                    Text("确定插队", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { rankDialogTarget = null }) {
                    Text("取消")
                }
            }
        )
    }

    // 点击 S/A/B/C/D 徽章直改目标等级弹窗
    tierDialogTarget?.let { targetVoice ->
        val currentTier = dynamicTierMap[targetVoice.id] ?: VoiceTier.D
        AlertDialog(
            onDismissRequest = { tierDialogTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "设置「${targetVoice.displayName}」等级",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "选中后将自动移入对应池内梯队首位，并与分配及回收权重即时联动：",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    VoiceTier.entries.forEach { t ->
                        val isCurrent = t == currentTier
                        BentoNestedTile(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 14.dp,
                            onClick = {
                                onMoveVoiceToTier(targetVoice.pool, targetVoice.id, t)
                                tierDialogTarget = null
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    color = tierContainerColor(t, palette.isDark),
                                    shape = RoundedCornerShape(7.dp)
                                ) {
                                    Text(
                                        text = t.badge,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        color = tierTextColor(t, palette.isDark),
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "${t.badge} 级 · ${t.desc}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                    color = palette.textPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                if (isCurrent) {
                                    StatusTagChip(
                                        text = "当前",
                                        containerColor = palette.accentSoft,
                                        textColor = palette.accent
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { tierDialogTarget = null }) {
                    Text("取消")
                }
            }
        )
    }

    // 音色池统一设置弹窗（自动排除旁白专用音色 + 池内 S/A/B/C/D 等级百分比切线）
    if (showCutoffsDialog) {
        AlertDialog(
            onDismissRequest = { showCutoffsDialog = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "音色池设置",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    BentoToggleCard(
                        icon = Icons.Default.GraphicEq,
                        title = "自动排除 🎙️ 旁白专用音色",
                        subtitle = "防止小说角色与阅读器默认旁白音色撞声",
                        checked = excludeAllNarrators,
                        onCheckedChange = onToggleExcludeNarrators
                    )
                    Text(
                        text = "S/A/B/C/D 等级百分比切线",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    TierCutoffsEditorContent(
                        cutoffs = tierCutoffs,
                        onChange = onUpdateTierCutoffs,
                        onResetDefault = { onUpdateTierCutoffs(TierCutoffs()) }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showCutoffsDialog = false }) {
                    Text("完成", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // 导入语音包说明与自定义语音包管理弹窗
    if (showImportDialog) {
        val customPacks = remember(voices, engines) {
            val engineNames = engines.associate { it.engineCode to it.engineName }
            voices.filter { it.isCustomImported }
                .groupBy { it.engineCode }
                .map { (code, list) ->
                    Triple(code, engineNames[code] ?: list.firstOrNull()?.engineName ?: code, list.size)
                }
        }
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "导入与管理语音包",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = palette.statusGreenBg
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "仅提取发音人名称与 ID，绝不占用模型存储",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = palette.statusGreen
                            )
                            Text(
                                text = "选择 MultiTTS 语音包 .zip 或 config.yaml 时，只读取轻量的名录配置并直接定位压缩包目录，完全跳过几百 MB 音频模型文件，不解压、不复制大文件。",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textPrimary
                            )
                        }
                    }

                    if (customPacks.isNotEmpty()) {
                        Text(
                            text = "已导入自定义语音包",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.textSecondary
                        )
                        customPacks.forEach { (code, name, count) ->
                            BentoNestedTile(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = palette.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "已提取 $count 个发音人配置 ($code)",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.textSecondary
                                        )
                                    }
                                    IconButton(
                                        onClick = { onDeleteCustomVoicePack(code, name) },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.DeleteOutline,
                                            contentDescription = "删除已导入语音包",
                                            tint = palette.danger,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            showImportDialog = false
                            onSyncForwarderVoices()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("从 MultiTTS 转发器同步实时音色")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showImportDialog = false
                    onImportVoicePack()
                }) {
                    Text("选择 .zip / config.yaml", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) {
                    Text("关闭")
                }
            }
        )
    }

    // 快捷设为听书默认角色音色弹窗
    specialSlotTarget?.let { target ->
        val profile = target.toProfile()
        AlertDialog(
            onDismissRequest = { specialSlotTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = target.speakerName,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "将该发音人设为听书代理的特殊固定角色，或先真声试听：",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    SpecialVoiceSlot.entries.forEach { slot ->
                        BentoNestedTile(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 12.dp,
                            onClick = {
                                onSetSpecialVoice(slot, profile)
                                specialSlotTarget = null
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "设为${slot.label}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = "应用",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.accent
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedButton(
                        onClick = {
                            specialSlotTarget = null
                            regroupDialogTarget = target
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("重新分组（修改性别/年龄组）")
                    }
                    if (linkedMultiTtsDirName.isNotBlank()) {
                        OutlinedButton(
                            onClick = {
                                specialSlotTarget = null
                                deleteSourceDialogTarget = target
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = null,
                                tint = palette.danger,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("排除并删除 MultiTTS 源文件", color = palette.danger)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (auditioningVoiceId == target.id) onStopAudition() else onAuditionVoice(profile)
                }) {
                    Text(
                        if (auditioningVoiceId == target.id) "停止试听" else "真声试听",
                        color = palette.statusGreen,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { specialSlotTarget = null }) { Text("关闭") }
            }
        )
    }

    // 手动重新分组弹窗（修改 8 大音色池 / 性别 / 旁白标记，刷新目录永久保留）
    regroupDialogTarget?.let { target ->
        var chosenPool by remember(target.id) {
            mutableStateOf(runCatching { VoicePool.valueOf(target.pool) }.getOrDefault(VoicePool.YOUNG_MALE))
        }
        var isNarratorFlag by remember(target.id) { mutableStateOf(target.isNarrator) }
        AlertDialog(
            onDismissRequest = { regroupDialogTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "重新分组「${target.displayName}」",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "选择正确的人声分组（保存后刷新 MultiTTS 目录不会被覆盖；若原在 NEW 栏将自动留下）：",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    VoicePool.entries.chunked(2).forEach { rowPools ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowPools.forEach { pool ->
                                val isSel = chosenPool == pool
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { chosenPool = pool },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isSel) palette.accent else palette.nestedTile
                                ) {
                                    Text(
                                        text = pool.label,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSel) Color.White else palette.textPrimary
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { isNarratorFlag = !isNarratorFlag }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = isNarratorFlag, onCheckedChange = { isNarratorFlag = it })
                        Text(
                            text = "标记为旁白专用音色",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textPrimary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val mappedGender = when (chosenPool) {
                        VoicePool.YOUNG_FEMALE, VoicePool.MATURE_FEMALE,
                        VoicePool.ELDER_FEMALE, VoicePool.GIRL_FEMALE -> Gender.FEMALE
                        else -> Gender.MALE
                    }
                    onUpdateVoiceGrouping(target.id, target.displayName, chosenPool, mappedGender, isNarratorFlag)
                    regroupDialogTarget = null
                }) {
                    Text("保存分组", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { regroupDialogTarget = null }) { Text("取消") }
            }
        )
    }

    // 手动删除音色确认弹窗（默认仅删本软件本地记录，可选同步删除 MultiTTS 目录源文件）
    deleteSourceDialogTarget?.let { target ->
        val hasLinkedDir = linkedMultiTtsDirName.isNotBlank()
        var alsoDeleteSource by remember(target.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { deleteSourceDialogTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "删除音色「${target.displayName}」？",
                    fontWeight = FontWeight.Bold,
                    color = palette.danger
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "确认后将立即从本软件音色库移除「${target.displayName}」。若它仍在已链接的 MultiTTS 目录中，下次刷新目录会重新发现。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textPrimary
                    )
                    if (target.sourceRelativePath.isNotBlank()) {
                        Text(
                            text = "来源路径：${target.sourceRelativePath}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary
                        )
                    }
                    if (hasLinkedDir) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { alsoDeleteSource = !alsoDeleteSource }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = alsoDeleteSource,
                                onCheckedChange = { alsoDeleteSource = it }
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "同时删除 MultiTTS 目录中的源文件（不可撤销）",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (alsoDeleteSource) palette.danger else palette.textSecondary
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteVoice(target.id, alsoDeleteSource)
                    deleteSourceDialogTarget = null
                }) {
                    Text(
                        text = if (alsoDeleteSource) "删除音色及源文件" else "确认删除",
                        color = palette.danger,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteSourceDialogTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun VoiceRowCard(
    modifier: Modifier = Modifier,
    rank: Int,
    voice: VoiceProfileEntity,
    isOnlineVoice: Boolean = false,
    dynamicTier: VoiceTier,
    isEligible: Boolean,
    engineEnabled: Boolean,
    canReorder: Boolean,
    dragActive: Boolean,
    isDragging: Boolean,
    isAuditioningThis: Boolean,
    specialTags: List<String>,
    listState: LazyListState,
    pointerYProvider: () -> Float,
    grabOffsetYProvider: () -> Float,
    onClickBody: () -> Unit,
    onToggleAudition: () -> Unit,
    onClickRank: () -> Unit,
    onClickTier: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleBlacklist: () -> Unit,
    onToggleNarratorExcluded: () -> Unit,
    onOpenRegroup: () -> Unit = {},
    onApproveNew: () -> Unit = {},
    onRequestDeleteSource: () -> Unit = {}
) {
    val palette = LocalBentoPalette.current
    val tier = dynamicTier
    val pool = runCatching { VoicePool.valueOf(voice.pool) }.getOrNull()
    val dimmed = !engineEnabled || voice.isBlacklisted || voice.isNarratorExcluded
    val hasCustomRank = voice.customOrder >= 0

    Box(
        modifier = modifier
            .fillMaxWidth()
            .zIndex(if (isDragging) 10f else 0f)
            .graphicsLayer {
                if (isDragging) {
                    val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == voice.id }
                    val desiredTop = pointerYProvider() - grabOffsetYProvider()
                    translationY = if (info != null) desiredTop - info.offset.toFloat() else 0f
                    scaleX = 1.02f
                    scaleY = 1.02f
                    shadowElevation = 14.dp.toPx()
                }
            }
    ) {
        BentoCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 18.dp,
            borderColor = if (isDragging) palette.accent else null,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 左侧名次徽章（池模式下可点击直达插队）
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .let { if (canReorder) it.clickable(enabled = !dragActive, onClick = onClickRank) else it },
                    shape = RoundedCornerShape(10.dp),
                    color = when {
                        hasCustomRank -> palette.accent
                        canReorder -> palette.accentSoft
                        else -> palette.nestedTile
                    }
                ) {
                    Text(
                        text = "#$rank",
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            hasCustomRank -> Color.White
                            canReorder -> palette.accent
                            else -> palette.textSecondary
                        }
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .let { if (isEligible) it.clickable(enabled = !dragActive, onClick = onClickTier) else it },
                    color = tierContainerColor(tier, palette.isDark),
                    shape = RoundedCornerShape(7.dp)
                ) {
                    Text(
                        text = tier.badge,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        color = tierTextColor(tier, palette.isDark),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(enabled = !dragActive, onClick = onClickBody)
                ) {
                    Text(
                        text = voice.speakerName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (dimmed) palette.textSecondary else palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val tags = buildList {
                        if (voice.isPendingReview) add("NEW")
                        if (voice.isUserRegrouped) add("已改分组")
                        if (isOnlineVoice) add("在线")
                        addAll(specialTags)
                        pool?.let { if (!canReorder) add(it.label) }
                        add("${voice.sampleRate / 1000}k")
                        if (voice.desc.isNotBlank()) add(voice.desc)
                        if (voice.isNarratorExcluded) add("旁白排除")
                        if (voice.isBlacklisted) add("已排除")
                    }.joinToString(" · ")
                    Text(
                        text = tags,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (voice.isPendingReview) Color(0xFFD35400)
                        else if (specialTags.isNotEmpty()) palette.accent
                        else palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(onClick = onToggleAudition, modifier = Modifier.size(30.dp)) {
                    Icon(
                        imageVector = if (isAuditioningThis) Icons.Default.Stop else Icons.Default.VolumeUp,
                        contentDescription = if (isAuditioningThis) "停止试听" else "真声试听",
                        modifier = Modifier.size(17.dp),
                        tint = if (isAuditioningThis) palette.danger else palette.accent
                    )
                }
                if (voice.isPendingReview) {
                    IconButton(onClick = onApproveNew, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "留下",
                            modifier = Modifier.size(18.dp),
                            tint = palette.statusGreen
                        )
                    }
                    IconButton(onClick = onOpenRegroup, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.SwapHoriz,
                            contentDescription = "重新分组",
                            modifier = Modifier.size(17.dp),
                            tint = palette.accent
                        )
                    }
                    IconButton(onClick = onToggleBlacklist, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.Block,
                            contentDescription = "排除",
                            modifier = Modifier.size(17.dp),
                            tint = palette.danger
                        )
                    }
                    IconButton(onClick = onRequestDeleteSource, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "删MultiTTS源文件",
                            modifier = Modifier.size(17.dp),
                            tint = palette.danger
                        )
                    }
                } else {
                    IconButton(onClick = onOpenRegroup, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.SwapHoriz,
                            contentDescription = "重新分组",
                            modifier = Modifier.size(17.dp),
                            tint = if (voice.isUserRegrouped) palette.accent
                            else palette.textSecondary.copy(alpha = 0.55f)
                        )
                    }
                    IconButton(onClick = onTogglePin, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.PushPin,
                            contentDescription = "置顶优先",
                            modifier = Modifier.size(17.dp),
                            tint = if (voice.isPinned) palette.accent
                            else palette.textSecondary.copy(alpha = 0.45f)
                        )
                    }
                    IconButton(onClick = onToggleNarratorExcluded, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.RecordVoiceOver,
                            contentDescription = "标为旁白排除",
                            modifier = Modifier.size(17.dp),
                            tint = if (voice.isNarratorExcluded) palette.statusGreen
                            else palette.textSecondary.copy(alpha = 0.45f)
                        )
                    }
                    IconButton(onClick = onToggleBlacklist, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.Block,
                            contentDescription = "排除",
                            modifier = Modifier.size(17.dp),
                            tint = if (voice.isBlacklisted) palette.danger
                            else palette.textSecondary.copy(alpha = 0.45f)
                        )
                    }
                    IconButton(onClick = onRequestDeleteSource, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "删除音色",
                            modifier = Modifier.size(17.dp),
                            tint = palette.danger.copy(alpha = 0.78f)
                        )
                    }
                }

                if (canReorder) {
                    Box(
                        modifier = Modifier.size(width = 30.dp, height = 38.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.DragHandle,
                            contentDescription = "按住拖拽排序",
                            tint = if (isDragging) palette.accent else palette.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SoundEffectsLibrarySection(
    userSoundEffects: List<UserSoundEffectItem>,
    packAudioAssets: List<AudioEffectAssetEntry>,
    searchQuery: String,
    soundEffectsEnabled: Boolean,
    auditioningVoiceId: String?,
    onToggleSoundEffectsEnabled: (Boolean) -> Unit,
    onImportSoundEffects: () -> Unit,
    onAuditionSoundEffect: (mp3FileName: String, displayName: String) -> Unit,
    onStopAudition: () -> Unit,
    onEditUserSoundEffect: (UserSoundEffectItem) -> Unit,
    onToggleUserSoundEffect: (UserSoundEffectItem) -> Unit,
    onDeleteUserSoundEffect: (id: String, displayName: String) -> Unit,
    onClearImportedSoundPack: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val filteredUser = remember(userSoundEffects, searchQuery) {
        if (searchQuery.isBlank()) userSoundEffects
        else userSoundEffects.filter {
            it.displayName.contains(searchQuery, ignoreCase = true) ||
                it.triggerKeywords.contains(searchQuery, ignoreCase = true)
        }
    }
    val filteredPack = remember(packAudioAssets, searchQuery) {
        if (searchQuery.isBlank()) packAudioAssets
        else packAudioAssets.filter {
            it.displayName.contains(searchQuery, ignoreCase = true) ||
                it.mp3FileName.contains(searchQuery, ignoreCase = true)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "本地音效库",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        Text(
                            text = if (soundEffectsEnabled) "已开启：听书时自动触发下方启用的音效" else "已关闭：音效可由 MultiTTS 自行处理或保持关闭",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary
                        )
                    }
                    Switch(
                        checked = soundEffectsEnabled,
                        onCheckedChange = onToggleSoundEffectsEnabled
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = onImportSoundEffects,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入音效 / 触发规则", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (packAudioAssets.isNotEmpty()) {
                        OutlinedButton(
                            onClick = onClearImportedSoundPack,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("清空音效包", color = palette.danger, maxLines = 1)
                        }
                    }
                }
            }
        }

        if (filteredUser.isEmpty() && filteredPack.isEmpty()) {
            item {
                BentoCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (searchQuery.isBlank()) "音效库暂无条目" else "未搜索到匹配音效",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        Text(
                            text = "支持直接多选导入任意 .mp3 / .wav / .ogg 音频作为独立音效并自定义触发关键词，也可直接导入 MultiTTS 的 Audios 音效包 .zip / 规则 .yaml。",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary
                        )
                    }
                }
            }
        }

        items(filteredUser, key = { "u_${it.id}" }) { item ->
            val isPlaying = auditioningVoiceId == "sfx:${item.fileName}"
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = palette.card,
                border = BorderStroke(1.dp, palette.border)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(
                        onClick = {
                            if (isPlaying) onStopAudition()
                            else onAuditionSoundEffect(item.fileName, item.displayName)
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.VolumeUp,
                            contentDescription = "试听音效",
                            tint = if (isPlaying) palette.danger else palette.statusGreen
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onEditUserSoundEffect(item) }
                    ) {
                        Text(
                            text = item.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (item.triggerKeywords.isNotBlank()) "触发词：${item.triggerKeywords}" else "点击设置触发关键词",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = { onEditUserSoundEffect(item) },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "编辑触发词",
                            tint = palette.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Checkbox(
                        checked = item.enabled,
                        onCheckedChange = { onToggleUserSoundEffect(item) }
                    )
                    IconButton(
                        onClick = { onDeleteUserSoundEffect(item.id, item.displayName) },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "删除音效",
                            tint = palette.danger,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        if (filteredPack.isNotEmpty()) {
            item {
                Text(
                    text = "已导入音效包素材（共 ${filteredPack.size} 个）",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(top = 4.dp, start = 4.dp)
                )
            }
            items(filteredPack, key = { "p_${it.speakerId}_${it.mp3FileName}" }) { asset ->
                val isPlaying = auditioningVoiceId == "sfx:${asset.mp3FileName}"
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = palette.card,
                    border = BorderStroke(1.dp, palette.border)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(
                            onClick = {
                                if (isPlaying) onStopAudition()
                                else onAuditionSoundEffect(asset.mp3FileName, asset.displayName)
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.VolumeUp,
                                contentDescription = "试听音效",
                                tint = if (isPlaying) palette.danger else palette.accent
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = asset.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = asset.mp3FileName,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun EditSoundEffectDialog(
    item: UserSoundEffectItem,
    onDismiss: () -> Unit,
    onConfirm: (displayName: String, triggerKeywords: String) -> Unit
) {
    var name by remember(item) { mutableStateOf(item.displayName) }
    var keywords by remember(item) { mutableStateOf(item.triggerKeywords) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑音效配置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("音效名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = keywords,
                    onValueChange = { keywords = it },
                    label = { Text("触发关键词（用 | 或逗号分隔）") },
                    placeholder = { Text("例如：关门|摔门|砰的一声") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            FilledTonalButton(onClick = { onConfirm(name, keywords) }) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
