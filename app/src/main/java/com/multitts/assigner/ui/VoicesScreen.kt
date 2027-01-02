package com.multitts.assigner.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Label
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import com.multitts.assigner.data.model.VoiceDisplayOptions
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.ShizukuMultiTtsBridge
import com.multitts.assigner.engine.VoiceTierResolver
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.VoiceSyncMode
import kotlin.math.abs
import kotlin.math.roundToInt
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VoicesScreen(
    voices: List<VoiceProfileEntity>,
    engines: List<EngineStateEntity>,
    onlineVoiceIds: Set<String> = emptySet(),
    excludeAllNarrators: Boolean,
    tierCutoffs: TierCutoffs,
    voiceDisplayOptions: VoiceDisplayOptions = VoiceDisplayOptions(),
    onToggleShowVoiceSymbols: (Boolean) -> Unit = {},
    onToggleShowVoiceSource: (Boolean) -> Unit = {},
    onUpdatePoolConfig: (VoicePool, customLabel: String, autoAssignEnabled: Boolean) -> Unit = { _, _, _ -> },
    onResetAllPoolConfigs: () -> Unit = {},
    onUpdateVoiceCustomName: (voiceId: String, customName: String) -> Unit = { _, _ -> },
    auditioningVoiceId: String? = null,
    failedAuditionPrompt: FailedAuditionPrompt? = null,
    onDismissFailedAuditionPrompt: () -> Unit = {},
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
    onDeleteCustomVoicePack: (engineCode: String, engineName: String) -> Unit,
    shizukuStatus: ShizukuMultiTtsBridge.ShizukuStatus? = null,
    onChangeVoiceSyncMode: (VoiceSyncMode) -> Unit = {},
    onRequestShizukuPermission: () -> Unit = {},
    onSyncVoicesFromShizuku: () -> Unit = {},
    onUpdateVoiceAudioParams: (voiceId: String, speed: Float, pitch: Float, volume: Float) -> Unit = { _, _, _, _ -> },
    onUpdateGlobalAudioParams: (speed: Float, pitch: Float, volume: Float) -> Unit = { _, _, _ -> },
    onResetAllVoiceAudioParams: () -> Unit = {},
    onSyncAudioParamsToMultiTts: () -> Unit = {},
    onReconcileMultiTtsVoices: () -> Unit = {},
    onDeleteMissingVoices: () -> Unit = {}
) {
    val palette = LocalBentoPalette.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    LaunchedEffect(Unit) {
        onReconcileMultiTtsVoices()
    }

    var tabFilter by remember { mutableStateOf(VoiceTabFilter.POOL) }
    var selectedPool by remember { mutableStateOf<VoicePool?>(VoicePool.YOUNG_MALE) }
    var selectedSourceScope by remember { mutableStateOf(VoiceSourceScope.ALL) }
    var selectedTierFilter by remember { mutableStateOf<VoiceTier?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var tierDialogTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var specialSlotTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var regroupDialogTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var deleteSourceDialogTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var editSoundEffectTarget by remember { mutableStateOf<UserSoundEffectItem?>(null) }
    var editingPoolTarget by remember { mutableStateOf<VoicePool?>(null) }
    var renameVoiceTarget by remember { mutableStateOf<VoiceProfileEntity?>(null) }
    var showCutoffsDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }

    val enabledEngineSet = remember(engines) {
        engines.filter { it.isEnabled }.map { it.engineCode }.toSet()
    }

    // 取消勾选的引擎直接从列表隐藏，不再变灰排在底部
    val engineVisibleVoices = remember(voices, engines, enabledEngineSet) {
        if (engines.isEmpty()) voices else voices.filter { it.engineCode in enabledEngineSet }
    }

    val pendingNewCount = remember(engineVisibleVoices) { engineVisibleVoices.count { it.isPendingReview } }
    val excludedCount = remember(engineVisibleVoices) { engineVisibleVoices.count { it.isBlacklisted && !it.isPendingReview } }
    val missingInMultiTtsCount = remember(voices) { voices.count { it.isMissingInMultiTts } }
    var showDeleteMissingConfirm by remember { mutableStateOf(false) }
    val totalSoundEffectCount = userSoundEffects.size + packAudioAssets.size

    val dynamicTierMap = remember(voices, enabledEngineSet, excludeAllNarrators, tierCutoffs) {
        VoiceTierResolver.resolveEntityTiers(
            voices = voices.filter { !it.isPendingReview },
            enabledEngines = enabledEngineSet,
            excludeAllNarrators = excludeAllNarrators,
            cutoffs = tierCutoffs
        )
    }

    val baseFilteredVoices = remember(engineVisibleVoices, tabFilter, selectedPool, selectedSourceScope, onlineVoiceIds, searchQuery, voiceDisplayOptions) {
        engineVisibleVoices.filter { v ->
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
            val parsedPool = runCatching { VoicePool.valueOf(v.pool) }.getOrNull()
            matchScope &&
                matchTab &&
                (searchQuery.isBlank() ||
                    v.customName.contains(searchQuery, ignoreCase = true) ||
                    VoiceProfile.formatDisplayTitle(v.displayName, v.speakerCode, v.customName, voiceDisplayOptions.showDecorativeSymbols)
                        .contains(searchQuery, ignoreCase = true) ||
                    VoiceProfile.cleanShortName(v.displayName, v.speakerCode).contains(searchQuery, ignoreCase = true) ||
                    v.speakerName.contains(searchQuery, ignoreCase = true) ||
                    v.displayName.contains(searchQuery, ignoreCase = true) ||
                    v.engineName.contains(searchQuery, ignoreCase = true) ||
                    v.desc.contains(searchQuery, ignoreCase = true) ||
                    v.id.contains(searchQuery, ignoreCase = true) ||
                    (parsedPool != null && voiceDisplayOptions.labelFor(parsedPool).contains(searchQuery, ignoreCase = true)))
        }
    }

    val tierCounts = remember(baseFilteredVoices, dynamicTierMap) {
        VoiceTier.entries.associateWith { tier ->
            baseFilteredVoices.count { v -> (dynamicTierMap[v.id] ?: VoiceTier.C) == tier }
        }
    }

    val filteredVoices = remember(baseFilteredVoices, selectedTierFilter, dynamicTierMap, tabFilter) {
        baseFilteredVoices.filter { v ->
            selectedTierFilter == null || (dynamicTierMap[v.id] ?: VoiceTier.C) == selectedTierFilter
        }.sortedWith(
            if (tabFilter == VoiceTabFilter.NEW_PENDING) {
                compareByDescending<VoiceProfileEntity> { it.discoveredAtMs }.thenBy { it.id }
            } else {
                VoiceTierResolver.entityComparator
            }
        )
    }

    val listState = rememberLazyListState()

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

        // MultiTTS 音色同步链接栏（支持免 Root 目录同步 & Shizuku 权限直连双模式）
        BentoCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 16.dp,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "MultiTTS 同步方式",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textSecondary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            VoiceSyncMode.DIRECTORY_SAF to "目录同步",
                            VoiceSyncMode.SHIZUKU_DIRECT to "Shizuku直连"
                        ).forEach { (mode, label) ->
                            val selected = proxySettings.voiceSyncMode == mode
                            Surface(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onChangeVoiceSyncMode(mode) },
                                shape = RoundedCornerShape(8.dp),
                                color = if (selected) palette.accent else palette.nestedTile
                            ) {
                                Text(
                                    text = label,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (selected) Color.White else palette.textSecondary
                                )
                            }
                        }
                    }
                }

                if (proxySettings.voiceSyncMode == VoiceSyncMode.SHIZUKU_DIRECT) {
                    val ready = shizukuStatus?.canDirectRead == true
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = null,
                            tint = if (ready) palette.statusGreen else palette.accent,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    shizukuStatus == null -> "Shizuku 直连模式"
                                    shizukuStatus.shizukuAuthorized -> "Shizuku 已授权"
                                    shizukuStatus.rootAvailable -> "Root 权限就绪"
                                    shizukuStatus.shizukuRunning -> "Shizuku 运行中（待授权）"
                                    shizukuStatus.shizukuInstalled -> "Shizuku 服务未启动"
                                    else -> "未检测到 Shizuku"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = shizukuStatus?.summary ?: "免 Root 直读 MultiTTS 私有目录音色列表",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!ready) {
                            Surface(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onRequestShizukuPermission() },
                                shape = RoundedCornerShape(10.dp),
                                color = palette.nestedTile
                            ) {
                                Text(
                                    text = "授权",
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.textPrimary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onSyncVoicesFromShizuku() },
                            shape = RoundedCornerShape(10.dp),
                            color = palette.accentSoft
                        ) {
                            Text(
                                text = "直读音色",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.accent,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                } else {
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
                                    "手动刷新同步 · 新音色自动进 NEW 栏"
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

        // 离线 / 在线 筛选胶囊（仅统计当前已勾选引擎）
        BentoSegmentedBar(
            items = VoiceSourceScope.entries,
            selected = selectedSourceScope,
            labelProvider = { scope ->
                when (scope) {
                    VoiceSourceScope.ALL -> "全部(${engineVisibleVoices.size})"
                    VoiceSourceScope.OFFLINE_ONLY -> "仅离线(${engineVisibleVoices.count { it.id !in onlineVoiceIds }})"
                    VoiceSourceScope.ONLINE_ONLY -> "仅在线(${engineVisibleVoices.count { it.id in onlineVoiceIds }})"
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
                val activeCount = remember(engineVisibleVoices) {
                    engineVisibleVoices.count { !it.isPendingReview && !it.isBlacklisted }
                }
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
                val cnt = remember(engineVisibleVoices, pool) {
                    engineVisibleVoices.count { !it.isPendingReview && !it.isBlacklisted && it.pool == pool.name }
                }
                val selected = tabFilter == VoiceTabFilter.POOL && selectedPool == pool
                val poolLabel = voiceDisplayOptions.labelFor(pool)
                val manualOnly = !voiceDisplayOptions.isAutoAssignEnabled(pool)
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .combinedClickable(
                            onClick = {
                                tabFilter = VoiceTabFilter.POOL
                                selectedPool = pool
                            },
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                editingPoolTarget = pool
                            }
                        ),
                    shape = RoundedCornerShape(14.dp),
                    color = if (selected) palette.accent else palette.card,
                    border = if (selected) null else BorderStroke(
                        1.dp,
                        if (manualOnly) palette.amber.copy(alpha = 0.6f) else palette.border
                    )
                ) {
                    Text(
                        text = if (manualOnly) "$poolLabel($cnt)·手" else "$poolLabel($cnt)",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) Color.White else if (manualOnly) palette.amber else palette.textSecondary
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

        // S / A / B / C / D 分组筛选条（点左侧徽章或卡片可直接归入对应分组，分配时按 S→A→B→C→D 优先随机抽取）
        if (tabFilter != VoiceTabFilter.NEW_PENDING) {
            Spacer(modifier = Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    val selected = selectedTierFilter == null
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { selectedTierFilter = null },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) palette.accentSoft else palette.card,
                        border = if (selected) BorderStroke(1.dp, palette.accent) else BorderStroke(1.dp, palette.border)
                    ) {
                        Text(
                            text = "全部梯队(${baseFilteredVoices.size})",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = if (selected) palette.accent else palette.textSecondary
                        )
                    }
                }
                items(VoiceTier.entries.toTypedArray()) { tier ->
                    val selected = selectedTierFilter == tier
                    val cnt = tierCounts[tier] ?: 0
                    val badgeBg = tierContainerColor(tier, palette.isDark)
                    val badgeFg = tierTextColor(tier, palette.isDark)
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { selectedTierFilter = if (selected) null else tier },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) badgeBg else palette.card,
                        border = if (selected) BorderStroke(1.5.dp, badgeFg) else BorderStroke(1.dp, palette.border)
                    ) {
                        Text(
                            text = "${tier.badge} ($cnt)",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) badgeFg else palette.textSecondary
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
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(filteredVoices, key = { it.id }) { voice ->
                val dynamicTier = dynamicTierMap[voice.id] ?: VoiceTier.C
                val isEligible = VoiceTierResolver.isEntityEligible(voice, enabledEngineSet, excludeAllNarrators)
                val specialTags = buildList {
                    if (proxySettings.narratorSpeakerId == voice.id || proxySettings.narratorSpeakerId == voice.speakerCode) add("旁白")
                    if (proxySettings.protagonistSpeakerId == voice.id || proxySettings.protagonistSpeakerId == voice.speakerCode) add("主角我")
                    if (proxySettings.systemSpeakerId == voice.id || proxySettings.systemSpeakerId == voice.speakerCode) add("系统")
                }
                VoiceRowCard(
                    modifier = Modifier.animateItem(
                        fadeInSpec = null,
                        placementSpec = spring(
                            stiffness = Spring.StiffnessMediumLow,
                            visibilityThreshold = IntOffset.VisibilityThreshold
                        ),
                        fadeOutSpec = null
                    ),
                    voice = voice,
                    isOnlineVoice = (voice.id in onlineVoiceIds),
                    dynamicTier = dynamicTier,
                    isEligible = isEligible,
                    showPoolInSubtitle = (tabFilter != VoiceTabFilter.POOL),
                    voiceDisplayOptions = voiceDisplayOptions,
                    isAuditioningThis = (auditioningVoiceId == voice.id),
                    specialTags = specialTags,
                    onClickBody = { specialSlotTarget = voice },
                    onToggleAudition = {
                        if (auditioningVoiceId == voice.id) onStopAudition() else onAuditionVoice(voice.toProfile())
                    },
                    onClickTier = { tierDialogTarget = voice }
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

    // 点击 S/A/B/C/D 徽章直接归入对应分组弹窗
    tierDialogTarget?.let { targetVoice ->
        val currentTier = dynamicTierMap[targetVoice.id] ?: VoiceTier.C
        val shortTitle = VoiceProfile.formatDisplayTitle(
            rawDisplayName = targetVoice.displayName,
            speakerCode = targetVoice.speakerCode,
            customName = targetVoice.customName,
            showSymbols = voiceDisplayOptions.showDecorativeSymbols
        )
        AlertDialog(
            onDismissRequest = { tierDialogTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "设置「$shortTitle」分组",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "直接归入 S/A/B/C/D 分组（无固定排名；自动配音将优先从高级分组中随机抽取）：",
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

    // 音色池统一设置弹窗（全局语速/音调/音量整体调节 + 自动排除旁白 + S/A/B/C/D 等级百分比切线）
    if (showCutoffsDialog) {
        var gSpeed by remember(proxySettings.globalVoiceSpeed) { mutableFloatStateOf(proxySettings.globalVoiceSpeed) }
        var gPitch by remember(proxySettings.globalVoicePitch) { mutableFloatStateOf(proxySettings.globalVoicePitch) }
        var gVolume by remember(proxySettings.globalVoiceVolume) { mutableFloatStateOf(proxySettings.globalVoiceVolume) }
        AlertDialog(
            onDismissRequest = {
                onUpdateGlobalAudioParams(gSpeed, gPitch, gVolume)
                showCutoffsDialog = false
            },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "音色池设置与整体调音",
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
                    Text(
                        text = "全局整体调音（与各音色独立参数相乘，听书与试听即时生效）",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            AudioTuningSliderRow(
                                label = "全局语速",
                                value = gSpeed,
                                valueRange = 0.50f..2.00f,
                                onValueChange = { gSpeed = it },
                                onValueChangeFinished = { onUpdateGlobalAudioParams(gSpeed, gPitch, gVolume) }
                            )
                            AudioTuningSliderRow(
                                label = "全局音色(音调)",
                                value = gPitch,
                                valueRange = 0.50f..2.00f,
                                onValueChange = { gPitch = it },
                                onValueChangeFinished = { onUpdateGlobalAudioParams(gSpeed, gPitch, gVolume) }
                            )
                            AudioTuningSliderRow(
                                label = "全局音量",
                                value = gVolume,
                                valueRange = 0.20f..2.00f,
                                onValueChange = { gVolume = it },
                                onValueChangeFinished = { onUpdateGlobalAudioParams(gSpeed, gPitch, gVolume) }
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        gSpeed = 1.0f
                                        gPitch = 1.0f
                                        gVolume = 1.0f
                                        onUpdateGlobalAudioParams(1.0f, 1.0f, 1.0f)
                                        onResetAllVoiceAudioParams()
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text("重置全部调音", fontSize = 12.sp, maxLines = 1)
                                }
                                FilledTonalButton(
                                    onClick = {
                                        onUpdateGlobalAudioParams(gSpeed, gPitch, gVolume)
                                        onSyncAudioParamsToMultiTts()
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text("同步MultiTTS", fontSize = 12.sp, maxLines = 1)
                                }
                            }
                        }
                    }

                    BentoToggleCard(
                        icon = Icons.Default.GraphicEq,
                        title = "自动排除 🎙️ 旁白专用音色",
                        subtitle = "防止小说角色与阅读器默认旁白音色撞声",
                        checked = excludeAllNarrators,
                        onCheckedChange = onToggleExcludeNarrators
                    )

                    Text(
                        text = "音色名称与来源显示",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    BentoToggleCard(
                        icon = Icons.Default.Label,
                        title = "显示装饰符号与表情",
                        subtitle = "开启保留原名自带的 💕 ◉ ⦿ ★ 👸 等符号，关闭统一隐藏",
                        checked = voiceDisplayOptions.showDecorativeSymbols,
                        onCheckedChange = onToggleShowVoiceSymbols
                    )
                    BentoToggleCard(
                        icon = Icons.Default.Tune,
                        title = "显示语音来源（如 BDeTTS）",
                        subtitle = "在音色库、选音弹窗、角色列表与听书中心稳定显示引擎来源",
                        checked = voiceDisplayOptions.showVoiceSource,
                        onCheckedChange = onToggleShowVoiceSource
                    )

                    val hasCustomPoolConfig = voiceDisplayOptions.poolConfigs.isNotEmpty()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "音色分类管理（8 大分类）",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        if (hasCustomPoolConfig) {
                            Text(
                                text = "恢复全部默认",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.accent,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { onResetAllPoolConfigs() }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = "点击可修改分类名与自动配音开关（长按音色库顶部分类胶囊也可快捷编辑）；关闭自动配音后仍可在选音色弹窗中手动指定。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            VoicePool.entries.forEach { pool ->
                                val customLabel = voiceDisplayOptions.labelFor(pool)
                                val isRenamed = customLabel != pool.label
                                val autoEnabled = voiceDisplayOptions.isAutoAssignEnabled(pool)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { editingPoolTarget = pool }
                                        .padding(horizontal = 6.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = customLabel,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = palette.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (!autoEnabled) {
                                                StatusTagChip(
                                                    text = "仅手动",
                                                    containerColor = palette.amber.copy(alpha = 0.16f),
                                                    textColor = palette.amber
                                                )
                                            }
                                        }
                                        if (isRenamed) {
                                            Text(
                                                text = "默认：${pool.label}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = palette.textSecondary
                                            )
                                        }
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = "编辑分类",
                                            tint = palette.accent,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Switch(
                                            checked = autoEnabled,
                                            onCheckedChange = { enabled ->
                                                onUpdatePoolConfig(
                                                    pool,
                                                    voiceDisplayOptions.poolConfigs[pool]?.customLabel.orEmpty(),
                                                    enabled
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "未导入 MultiTTS 声音管理（当前 $missingInMultiTtsCount 个）",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.textPrimary
                            )
                            Text(
                                text = "恢复备份后暂未装入 MultiTTS 的音色会保留评级与调音参数并标注 [未导入Multitts]；补装声音后同步即可自动恢复可用，也可在此一键清理。",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary
                            )
                            OutlinedButton(
                                onClick = { showDeleteMissingConfirm = true },
                                enabled = missingInMultiTtsCount > 0,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = null,
                                    tint = if (missingInMultiTtsCount > 0) palette.danger else palette.textMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (missingInMultiTtsCount > 0) {
                                        "一键删除未导入声音 ($missingInMultiTtsCount)"
                                    } else {
                                        "一键删除未导入声音（暂无）"
                                    },
                                    color = if (missingInMultiTtsCount > 0) palette.danger else palette.textMuted,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdateGlobalAudioParams(gSpeed, gPitch, gVolume)
                    showCutoffsDialog = false
                }) {
                    Text("完成", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    if (showDeleteMissingConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteMissingConfirm = false },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = { Text("确认删除未导入声音？", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = "将永久移除音色库中带 [未导入Multitts] 标记的 $missingInMultiTtsCount 个声音配置（含对应评级与语速/音调/音量设置）。已在 MultiTTS 中导入的声音不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteMissingConfirm = false
                    onDeleteMissingVoices()
                }) {
                    Text("确认删除", color = palette.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteMissingConfirm = false }) {
                    Text("取消")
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

    // 整合管理与调音面板（点击音色卡片主体弹出：独立语速/音调/音量调节 + 置顶/旁白排除/拉黑/重新分组 + 固定听书角色 + 删除）
    specialSlotTarget?.let { target ->
        val liveTarget = remember(voices, target.id) {
            voices.firstOrNull { it.id == target.id } ?: target
        }
        var speedState by remember(liveTarget.id) { mutableFloatStateOf(liveTarget.speed) }
        var pitchState by remember(liveTarget.id) { mutableFloatStateOf(liveTarget.pitch) }
        var volumeState by remember(liveTarget.id) { mutableFloatStateOf(liveTarget.volume) }
        val tunedProfile = liveTarget.toProfile().copy(
            speed = speedState,
            pitch = pitchState,
            volume = volumeState
        )
        val hasCustomAudio = abs(speedState - 1.0f) > 0.01f ||
            abs(pitchState - 1.0f) > 0.01f ||
            abs(volumeState - 1.0f) > 0.01f

        AlertDialog(
            onDismissRequest = {
                onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                specialSlotTarget = null
            },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                val shownTitle = VoiceProfile.formatDisplayTitle(
                    rawDisplayName = liveTarget.displayName,
                    speakerCode = liveTarget.speakerCode,
                    customName = liveTarget.customName,
                    showSymbols = voiceDisplayOptions.showDecorativeSymbols
                )
                val defaultPreview = VoiceProfile.formatDisplayTitle(
                    rawDisplayName = liveTarget.displayName,
                    speakerCode = liveTarget.speakerCode,
                    customName = "",
                    showSymbols = voiceDisplayOptions.showDecorativeSymbols
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = shownTitle,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = buildList {
                                if (liveTarget.customName.isNotBlank()) add("原名：$defaultPreview")
                                if (liveTarget.engineName.isNotBlank()) add(liveTarget.engineName)
                            }.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = { renameVoiceTarget = liveTarget },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "修改音色名称",
                            tint = palette.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            },
            text = {
                val liveTier = dynamicTierMap[liveTarget.id] ?: VoiceTier.C
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // 0. 直接归入 S / A / B / C / D 分组
                    Text(
                        text = "所属分组（优先从高级分组随机抽取）",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        VoiceTier.entries.forEach { t ->
                            val selected = t == liveTier
                            val bg = tierContainerColor(t, palette.isDark)
                            val fg = tierTextColor(t, palette.isDark)
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                                        onMoveVoiceToTier(liveTarget.pool, liveTarget.id, t)
                                        if (liveTarget.isPendingReview) {
                                            specialSlotTarget = null
                                        }
                                    },
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) bg else palette.nestedTile,
                                border = if (selected) BorderStroke(1.5.dp, fg) else null
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = t.badge,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = if (selected) fg else palette.textSecondary
                                    )
                                }
                            }
                        }
                    }

                    // 1. 独立调音（语速 / 音色(音调) / 音量）
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "独立音频调节",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = palette.textPrimary
                        )
                        if (hasCustomAudio) {
                            Text(
                                text = "恢复默认",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.accent,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        speedState = 1.0f
                                        pitchState = 1.0f
                                        volumeState = 1.0f
                                        onUpdateVoiceAudioParams(liveTarget.id, 1.0f, 1.0f, 1.0f)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            AudioTuningSliderRow(
                                label = "语速",
                                value = speedState,
                                valueRange = 0.50f..2.00f,
                                onValueChange = { speedState = it },
                                onValueChangeFinished = {
                                    onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                                }
                            )
                            AudioTuningSliderRow(
                                label = "音色(音调)",
                                value = pitchState,
                                valueRange = 0.50f..2.00f,
                                onValueChange = { pitchState = it },
                                onValueChangeFinished = {
                                    onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                                }
                            )
                            AudioTuningSliderRow(
                                label = "音量",
                                value = volumeState,
                                valueRange = 0.20f..2.00f,
                                onValueChange = { volumeState = it },
                                onValueChangeFinished = {
                                    onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                                }
                            )
                        }
                    }

                    // 2. 音色快捷管理（收纳原卡片行内 5 个高频按钮，彻底释放音色名称空间）
                    Text(
                        text = "音色管理",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    if (liveTarget.isPendingReview) {
                        FilledTonalButton(
                            onClick = {
                                onApproveNewVoice(liveTarget.id, liveTarget.displayName)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("留下该新音色（移出 NEW 栏）", fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onTogglePin(liveTarget.id, !liveTarget.isPinned) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (liveTarget.isPinned) palette.accent else palette.nestedTile
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.PushPin,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = if (liveTarget.isPinned) Color.White else palette.textPrimary
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (liveTarget.isPinned) "已置顶" else "置顶优先",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (liveTarget.isPinned) Color.White else palette.textPrimary
                                )
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onToggleNarratorExcluded(liveTarget.id, !liveTarget.isNarratorExcluded)
                                },
                            shape = RoundedCornerShape(12.dp),
                            color = if (liveTarget.isNarratorExcluded) palette.statusGreen else palette.nestedTile
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.RecordVoiceOver,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = if (liveTarget.isNarratorExcluded) Color.White else palette.textPrimary
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (liveTarget.isNarratorExcluded) "已旁白排除" else "旁白排除",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (liveTarget.isNarratorExcluded) Color.White else palette.textPrimary
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                                    val nextBlacklisted = !liveTarget.isBlacklisted
                                    onToggleBlacklist(liveTarget.id, nextBlacklisted)
                                    if (nextBlacklisted && liveTarget.isPendingReview) {
                                        onApproveNewVoice(
                                            liveTarget.id,
                                            VoiceProfile.formatDisplayTitle(
                                                rawDisplayName = liveTarget.displayName,
                                                speakerCode = liveTarget.speakerCode,
                                                customName = liveTarget.customName,
                                                showSymbols = voiceDisplayOptions.showDecorativeSymbols
                                            )
                                        )
                                    }
                                    specialSlotTarget = null
                                },
                            shape = RoundedCornerShape(12.dp),
                            color = if (liveTarget.isBlacklisted) palette.danger else palette.nestedTile
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Block,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = if (liveTarget.isBlacklisted) Color.White else palette.danger
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (liveTarget.isBlacklisted) "已拉黑" else "拉黑排除",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (liveTarget.isBlacklisted) Color.White else palette.textPrimary
                                )
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                                    regroupDialogTarget = liveTarget
                                },
                            shape = RoundedCornerShape(12.dp),
                            color = palette.nestedTile
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.SwapHoriz,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = palette.accent
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = "重新分组",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                            }
                        }
                    }

                    // 3. 设为听书代理固定角色
                    Text(
                        text = "设为听书固定角色",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    SpecialVoiceSlot.entries.forEach { slot ->
                        BentoNestedTile(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 12.dp,
                            onClick = {
                                onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                                onSetSpecialVoice(slot, tunedProfile)
                                specialSlotTarget = null
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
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

                    // 4. 删除音色
                    OutlinedButton(
                        onClick = {
                            onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                            specialSlotTarget = null
                            deleteSourceDialogTarget = liveTarget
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
                        Text(
                            text = if (shizukuStatus?.canDirectRead == true || linkedMultiTtsDirName.isNotBlank()) {
                                "删除音色（同步删除 MultiTTS）"
                            } else {
                                "删除音色"
                            },
                            color = palette.danger
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                    if (auditioningVoiceId == liveTarget.id) onStopAudition() else onAuditionVoice(tunedProfile)
                }) {
                    Text(
                        if (auditioningVoiceId == liveTarget.id) "停止试听" else "真声试听",
                        color = palette.statusGreen,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    onUpdateVoiceAudioParams(liveTarget.id, speedState, pitchState, volumeState)
                    specialSlotTarget = null
                }) { Text("关闭") }
            }
        )
    }

    // 手动重新分组弹窗（修改 8 大音色池 / 性别 / 旁白标记，刷新目录永久保留）
    regroupDialogTarget?.let { target ->
        var chosenPool by remember(target.id) {
            mutableStateOf(runCatching { VoicePool.valueOf(target.pool) }.getOrDefault(VoicePool.YOUNG_MALE))
        }
        var isNarratorFlag by remember(target.id) { mutableStateOf(target.isNarrator) }
        val shownTitle = VoiceProfile.formatDisplayTitle(
            rawDisplayName = target.displayName,
            speakerCode = target.speakerCode,
            customName = target.customName,
            showSymbols = voiceDisplayOptions.showDecorativeSymbols
        )
        AlertDialog(
            onDismissRequest = { regroupDialogTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "重新分组「$shownTitle」",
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
                                val poolTitle = voiceDisplayOptions.labelFor(pool)
                                val manualOnly = !voiceDisplayOptions.isAutoAssignEnabled(pool)
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { chosenPool = pool },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isSel) palette.accent else palette.nestedTile
                                ) {
                                    Text(
                                        text = if (manualOnly) "$poolTitle·手" else poolTitle,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSel) Color.White else palette.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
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
                    onUpdateVoiceGrouping(target.id, shownTitle, chosenPool, mappedGender, isNarratorFlag)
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

    // 单个音色主动改名弹窗（仅本应用内生效，支持一键恢复原名）
    renameVoiceTarget?.let { target ->
        val defaultTitle = VoiceProfile.formatDisplayTitle(
            rawDisplayName = target.displayName,
            speakerCode = target.speakerCode,
            customName = "",
            showSymbols = voiceDisplayOptions.showDecorativeSymbols
        )
        var draftName by remember(target.id, target.customName) {
            mutableStateOf(target.customName.ifBlank { defaultTitle })
        }
        AlertDialog(
            onDismissRequest = { renameVoiceTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "修改音色名称",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = draftName,
                        onValueChange = { if (it.length <= 40) draftName = it },
                        label = { Text("自定义显示名称") },
                        placeholder = { Text(defaultTitle) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "原始名称：${VoiceProfile.stripEnginePrefix(target.displayName, target.speakerCode)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                    Text(
                        text = "仅在本应用内生效并随 JSON 备份保存，刷新/同步 MultiTTS 不会覆盖，不影响原版 MultiTTS 发声。手动输入的名称将原样显示。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = draftName.trim()
                    val finalCustom = if (trimmed.isEmpty() || trimmed == defaultTitle) "" else trimmed
                    onUpdateVoiceCustomName(target.id, finalCustom)
                    renameVoiceTarget = null
                }) {
                    Text("保存", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (target.customName.isNotBlank()) {
                        TextButton(onClick = {
                            onUpdateVoiceCustomName(target.id, "")
                            renameVoiceTarget = null
                        }) {
                            Text("恢复原名", color = palette.danger)
                        }
                    }
                    TextButton(onClick = { renameVoiceTarget = null }) {
                        Text("取消")
                    }
                }
            }
        )
    }

    // 单个音色分类编辑弹窗（修改分类名称 + 开关自动配音 + 恢复默认）
    editingPoolTarget?.let { pool ->
        val existingCfg = voiceDisplayOptions.poolConfigs[pool]
        var draftLabel by remember(pool, existingCfg) {
            mutableStateOf(existingCfg?.customLabel?.ifBlank { pool.label } ?: pool.label)
        }
        var autoAssignEnabled by remember(pool, existingCfg) {
            mutableStateOf(existingCfg?.autoAssignEnabled ?: true)
        }
        val isModified = existingCfg != null
        AlertDialog(
            onDismissRequest = { editingPoolTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "编辑分类「${pool.label}」",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = draftLabel,
                        onValueChange = { if (it.length <= 24) draftLabel = it },
                        label = { Text("分类显示名称") },
                        placeholder = { Text(pool.label) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    BentoNestedTile(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 14.dp,
                        onClick = { autoAssignEnabled = !autoAssignEnabled }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "参与自动配音",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = if (autoAssignEnabled) {
                                        "开启：批量配音与实时听书可自动抽取本分类音色"
                                    } else {
                                        "关闭：自动配音将跳过本分类（适合改为方言/特色池），仅支持手动指定"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = autoAssignEnabled,
                                onCheckedChange = { autoAssignEnabled = it }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdatePoolConfig(pool, draftLabel.trim(), autoAssignEnabled)
                    editingPoolTarget = null
                }) {
                    Text("保存", color = palette.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (isModified) {
                        TextButton(onClick = {
                            onUpdatePoolConfig(pool, "", true)
                            editingPoolTarget = null
                        }) {
                            Text("恢复默认", color = palette.danger)
                        }
                    }
                    TextButton(onClick = { editingPoolTarget = null }) {
                        Text("取消")
                    }
                }
            }
        )
    }

    // 手动删除音色确认弹窗（Shizuku 已授权时默认勾选同步删除 MultiTTS 对应声音）
    deleteSourceDialogTarget?.let { target ->
        val isShizukuReady = shizukuStatus?.canDirectRead == true
        val canDeleteMultiTts = isShizukuReady || linkedMultiTtsDirName.isNotBlank()
        val shortTitle = VoiceProfile.formatDisplayTitle(
            rawDisplayName = target.displayName,
            speakerCode = target.speakerCode,
            customName = target.customName,
            showSymbols = voiceDisplayOptions.showDecorativeSymbols
        )
        var alsoDeleteSource by remember(target.id, isShizukuReady) { mutableStateOf(isShizukuReady) }
        AlertDialog(
            onDismissRequest = { deleteSourceDialogTarget = null },
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "删除音色「$shortTitle」？",
                    fontWeight = FontWeight.Bold,
                    color = palette.danger
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isShizukuReady) {
                            "确认后将从本软件移除「$shortTitle」。勾选下方选项将通过 Shizuku 同步删除 MultiTTS 中的该声音配置，保持两边音色库完全一致。"
                        } else {
                            "确认后将立即从本软件音色库移除「$shortTitle」。若它仍在已链接的 MultiTTS 目录中，下次刷新目录会重新发现。"
                        },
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
                    if (canDeleteMultiTts) {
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
                                text = if (isShizukuReady) {
                                    "同时删除 MultiTTS 中的该声音（Shizuku 双向同步）"
                                } else {
                                    "同时删除 MultiTTS 目录中的源文件（不可撤销）"
                                },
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
                        text = if (alsoDeleteSource) "双向同步删除" else "仅从本软件删除",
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

    // 故障/致崩音色试听失败快捷处理弹窗（防听书时再次撞坑）
    failedAuditionPrompt?.let { prompt ->
        val matchedEntity = remember(voices, prompt.voiceId) {
            voices.firstOrNull { it.id == prompt.voiceId }
        }
        val isShizukuReady = shizukuStatus?.canDirectRead == true
        val canDeleteMultiTts = isShizukuReady || linkedMultiTtsDirName.isNotBlank()
        var alsoDeleteSource by remember(prompt.voiceId, isShizukuReady) { mutableStateOf(isShizukuReady) }
        AlertDialog(
            onDismissRequest = onDismissFailedAuditionPrompt,
            containerColor = palette.card,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "音色「${prompt.displayName}」无法发声",
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = prompt.reason,
                        fontSize = 13.sp,
                        color = palette.danger,
                        lineHeight = 19.sp
                    )
                    Text(
                        text = "已自动重置 MultiTTS 连接，不会影响其他正常音色。建议立即移除或屏蔽该故障音色，避免听书配音时再撞坑。",
                        fontSize = 12.5.sp,
                        color = palette.textSecondary,
                        lineHeight = 18.sp
                    )
                    if (canDeleteMultiTts && matchedEntity != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.accentSoft)
                                .clickable { alsoDeleteSource = !alsoDeleteSource }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = alsoDeleteSource,
                                onCheckedChange = { alsoDeleteSource = it }
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "同时从 MultiTTS 彻底删除该音色",
                                fontSize = 12.5.sp,
                                color = palette.textPrimary
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (matchedEntity != null) {
                        TextButton(onClick = {
                            onToggleBlacklist(prompt.voiceId, true)
                            if (matchedEntity.isPendingReview) {
                                onApproveNewVoice(prompt.voiceId, prompt.displayName)
                            }
                            onDismissFailedAuditionPrompt()
                        }) {
                            Text(
                                text = "拉黑屏蔽",
                                color = Color(0xFFD97706),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        TextButton(onClick = {
                            onDeleteVoice(prompt.voiceId, canDeleteMultiTts && alsoDeleteSource)
                            onDismissFailedAuditionPrompt()
                        }) {
                            Text(
                                text = if (canDeleteMultiTts && alsoDeleteSource) "双向删除" else "删除音色",
                                color = palette.danger,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissFailedAuditionPrompt) {
                    Text("暂不处理")
                }
            }
        )
    }
}

@Composable
private fun VoiceRowCard(
    modifier: Modifier = Modifier,
    voice: VoiceProfileEntity,
    isOnlineVoice: Boolean = false,
    dynamicTier: VoiceTier,
    isEligible: Boolean,
    showPoolInSubtitle: Boolean,
    voiceDisplayOptions: VoiceDisplayOptions = VoiceDisplayOptions(),
    isAuditioningThis: Boolean,
    specialTags: List<String>,
    onClickBody: () -> Unit,
    onToggleAudition: () -> Unit,
    onClickTier: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val tier = dynamicTier
    val pool = runCatching { VoicePool.valueOf(voice.pool) }.getOrNull()
    val dimmed = voice.isBlacklisted || voice.isNarratorExcluded
    val shownTitle = remember(voice.displayName, voice.speakerCode, voice.customName, voiceDisplayOptions.showDecorativeSymbols) {
        VoiceProfile.formatDisplayTitle(
            rawDisplayName = voice.displayName,
            speakerCode = voice.speakerCode,
            customName = voice.customName,
            showSymbols = voiceDisplayOptions.showDecorativeSymbols
        )
    }
    val showSourceBadge = voiceDisplayOptions.showVoiceSource && voice.engineName.isNotBlank()

    Box(modifier = modifier.fillMaxWidth()) {
        BentoCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = 18.dp,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 左侧 S/A/B/C/D 分组徽章（点击直接切换所属分组）
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onClickTier),
                    color = tierContainerColor(tier, palette.isDark),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = tier.badge,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = tierTextColor(tier, palette.isDark),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelLarge
                    )
                }

                Spacer(modifier = Modifier.width(10.dp))

                // 中间音色名 + 来源标签与精简副标题（点击打开整合管理与调音面板）
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(onClick = onClickBody)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = shownTitle,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = if (dimmed) palette.textSecondary else palette.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (voice.isMissingInMultiTts) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "[未导入Multitts]",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textMuted,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    val subtitle = buildList {
                        if (voice.isPendingReview) add("NEW")
                        if (voice.isPinned) add("置顶")
                        if (isOnlineVoice) add("在线")
                        addAll(specialTags)
                        if (showPoolInSubtitle) pool?.let { add(voiceDisplayOptions.labelFor(it)) }
                        if (abs(voice.speed - 1.0f) > 0.01f) add("速${String.format("%.2f", voice.speed)}x")
                        if (abs(voice.pitch - 1.0f) > 0.01f) add("调${String.format("%.2f", voice.pitch)}x")
                        if (abs(voice.volume - 1.0f) > 0.01f) add("量${String.format("%.2f", voice.volume)}x")
                        if (voice.isNarratorExcluded) add("旁白排除")
                        if (voice.isBlacklisted) add("已排除")
                    }.joinToString(" · ")
                    if (showSourceBadge || subtitle.isNotBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            if (showSourceBadge) {
                                StatusTagChip(
                                    text = voice.engineName,
                                    containerColor = palette.accentSoft,
                                    textColor = palette.accent
                                )
                            }
                            if (subtitle.isNotBlank()) {
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (voice.isPendingReview) Color(0xFFD35400)
                                    else if (specialTags.isNotEmpty() || voice.isPinned) palette.accent
                                    else palette.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(4.dp))

                // 右侧仅保留试听按钮，最大限度释放名称空间
                IconButton(onClick = onToggleAudition, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = if (isAuditioningThis) Icons.Default.Stop else Icons.Default.VolumeUp,
                        contentDescription = if (isAuditioningThis) "停止试听" else "真声试听",
                        modifier = Modifier.size(20.dp),
                        tint = if (isAuditioningThis) palette.danger else palette.accent
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioTuningSliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit
) {
    val palette = LocalBentoPalette.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = palette.textPrimary,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "${String.format("%.2f", value)}x",
                style = MaterialTheme.typography.labelMedium,
                color = if (abs(value - 1.0f) > 0.01f) palette.accent else palette.textSecondary,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = { raw ->
                val snapped = (raw * 20f).roundToInt() / 20f
                onValueChange(snapped.coerceIn(valueRange.start, valueRange.endInclusive))
            },
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = palette.accent,
                activeTrackColor = palette.accent,
                inactiveTrackColor = palette.border
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(30.dp)
        )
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
