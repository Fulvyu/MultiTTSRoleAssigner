package com.multitts.assigner.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoiceDisplayOptions
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.VoiceTierResolver
import com.multitts.assigner.ui.theme.LocalBentoPalette
import com.multitts.assigner.ui.theme.tierContainerColor
import com.multitts.assigner.ui.theme.tierTextColor
import kotlin.math.abs

/**
 * 统一选音色弹窗的纯逻辑过滤与 S/A/B/C/D 等级排序工具（便于单元测试复用）。
 */
object VoicePickerHelper {

    /**
     * 过滤掉已拉黑、已禁用、已关闭引擎、NEW 待审核与未导入 MultiTTS 的不可用音色。
     * @param enabledEngines 为 null 时跳过引擎表过滤；非 null 时仅保留已启用引擎。
     */
    fun filterEligible(
        voices: List<VoiceProfileEntity>,
        enabledEngines: Set<String>? = null
    ): List<VoiceProfileEntity> {
        return voices.filter { v ->
            !v.isBlacklisted &&
                v.isEnabled &&
                !v.isPendingReview &&
                !v.isMissingInMultiTts &&
                (enabledEngines == null || v.engineCode in enabledEngines)
        }
    }

    fun matchesQuery(
        v: VoiceProfileEntity,
        query: String,
        displayOptions: VoiceDisplayOptions = VoiceDisplayOptions()
    ): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        val parsedPool = runCatching { VoicePool.valueOf(v.pool) }.getOrNull()
        val defaultPoolLabel = parsedPool?.label.orEmpty()
        val customPoolLabel = parsedPool?.let { displayOptions.labelFor(it) }.orEmpty()
        return v.customName.contains(q, ignoreCase = true) ||
            VoiceProfile.formatDisplayTitle(v.displayName, v.speakerCode, v.customName, displayOptions.showDecorativeSymbols)
                .contains(q, ignoreCase = true) ||
            VoiceProfile.cleanShortName(v.displayName, v.speakerCode).contains(q, ignoreCase = true) ||
            v.speakerName.contains(q, ignoreCase = true) ||
            v.displayName.contains(q, ignoreCase = true) ||
            v.desc.contains(q, ignoreCase = true) ||
            v.engineName.contains(q, ignoreCase = true) ||
            v.speakerCode.contains(q, ignoreCase = true) ||
            v.id.contains(q, ignoreCase = true) ||
            defaultPoolLabel.contains(q, ignoreCase = true) ||
            customPoolLabel.contains(q, ignoreCase = true)
    }

    /**
     * 严格按 S → A → B → C → D 排序；同等级内依次按「匹配池优先 → 同性别优先 → 置顶优先 → 展示短名 → id」排列。
     */
    fun comparator(
        preferredPool: VoicePool?,
        preferredGender: Gender?
    ): Comparator<VoiceProfileEntity> =
        compareBy<VoiceProfileEntity> { VoiceTierResolver.resolveEntityTier(it).ordinal }
            .thenBy { if (preferredPool != null && it.pool == preferredPool.name) 0 else 1 }
            .thenBy {
                if (preferredGender != null && preferredGender != Gender.UNKNOWN && it.gender == preferredGender.name) 0 else 1
            }
            .thenByDescending { it.isPinned }
            .thenBy {
                VoiceProfile.formatDisplayTitle(it.displayName, it.speakerCode, it.customName, showSymbols = false)
            }
            .thenBy { it.id }

    /**
     * 按过滤规则、关键词、音色池与梯队筛选，并按 S/A/B/C/D 严格排序（不截断条数）。
     */
    fun filterAndSort(
        voices: List<VoiceProfileEntity>,
        enabledEngines: Set<String>? = null,
        query: String = "",
        selectedPool: VoicePool? = null,
        selectedTier: VoiceTier? = null,
        preferredPool: VoicePool? = null,
        preferredGender: Gender? = null,
        displayOptions: VoiceDisplayOptions = VoiceDisplayOptions()
    ): List<VoiceProfileEntity> {
        return filterEligible(voices, enabledEngines)
            .filter { v ->
                matchesQuery(v, query, displayOptions) &&
                    (selectedPool == null || v.pool == selectedPool.name) &&
                    (selectedTier == null || VoiceTierResolver.resolveEntityTier(v) == selectedTier)
            }
            .sortedWith(comparator(preferredPool, preferredGender))
    }
}

/**
 * 全应用统一的音色改变弹窗（复刻音色库设计）：
 *   - 搜索框 +「全部 + 8 大音色池（含性别与年龄段）」横向胶囊 +「全部梯队 + S/A/B/C/D」彩色胶囊；
 *   - 已知性别与年龄段的角色默认定位并选中对应音色池，未知性别默认选中「全部」；
 *   - 列表严格按 S→A→B→C→D 排序（解除 80 条上限），每行左侧等级徽章、中间短名/当前/已用人数/元信息、右侧真声试听按钮；
 *   - 标题栏可选提供「随机重分」按钮，关闭或选中时自动停止试听。
 */
@Composable
fun UnifiedVoicePickerDialog(
    title: String,
    voices: List<VoiceProfileEntity>,
    enabledEngines: Set<String>? = null,
    onlineVoiceIds: Set<String> = emptySet(),
    preferredGender: Gender = Gender.UNKNOWN,
    preferredAgeGroup: AgeGroup = AgeGroup.YOUNG,
    selectedVoiceId: String? = null,
    speakerUsageCounts: Map<String, Int> = emptyMap(),
    auditioningVoiceId: String? = null,
    displayOptions: VoiceDisplayOptions = VoiceDisplayOptions(),
    onAuditionVoice: (VoiceProfile) -> Unit,
    onStopAudition: () -> Unit,
    onReassignRole: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onSelect: (VoiceProfile) -> Unit
) {
    val palette = LocalBentoPalette.current
    val initialPool = remember(preferredGender, preferredAgeGroup) {
        VoicePool.from(preferredGender, preferredAgeGroup)
    }

    var query by remember { mutableStateOf("") }
    var selectedPool by remember(initialPool) { mutableStateOf(initialPool) }
    var selectedTier by remember { mutableStateOf<VoiceTier?>(null) }
    val poolRowState = rememberLazyListState()

    val latestAuditioningId by rememberUpdatedState(auditioningVoiceId)
    val latestOnStopAudition by rememberUpdatedState(onStopAudition)

    DisposableEffect(Unit) {
        onDispose {
            if (latestAuditioningId != null) {
                latestOnStopAudition()
            }
        }
    }

    LaunchedEffect(initialPool) {
        if (initialPool != null) {
            val targetIdx = VoicePool.entries.indexOf(initialPool) + 1
            if (targetIdx > 0) {
                poolRowState.scrollToItem((targetIdx - 1).coerceAtLeast(0))
            }
        }
    }

    val eligibleVoices = remember(voices, enabledEngines) {
        VoicePickerHelper.filterEligible(voices, enabledEngines)
    }

    val queryMatchedVoices = remember(eligibleVoices, query, displayOptions) {
        eligibleVoices.filter { VoicePickerHelper.matchesQuery(it, query, displayOptions) }
    }

    val poolCounts = remember(queryMatchedVoices) {
        VoicePool.entries.associateWith { pool ->
            queryMatchedVoices.count { it.pool == pool.name }
        }
    }

    val poolFilteredVoices = remember(queryMatchedVoices, selectedPool) {
        if (selectedPool == null) queryMatchedVoices
        else queryMatchedVoices.filter { it.pool == selectedPool!!.name }
    }

    val tierCounts = remember(poolFilteredVoices) {
        VoiceTier.entries.associateWith { tier ->
            poolFilteredVoices.count { VoiceTierResolver.resolveEntityTier(it) == tier }
        }
    }

    val displayedVoices = remember(poolFilteredVoices, selectedTier, initialPool, preferredGender) {
        poolFilteredVoices
            .filter { selectedTier == null || VoiceTierResolver.resolveEntityTier(it) == selectedTier }
            .sortedWith(VoicePickerHelper.comparator(initialPool, preferredGender))
    }

    fun stopIfPlaying() {
        if (auditioningVoiceId != null) {
            onStopAudition()
        }
    }

    AlertDialog(
        onDismissRequest = {
            stopIfPlaying()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .fillMaxWidth(0.94f)
            .widthIn(max = 520.dp),
        containerColor = palette.card,
        shape = RoundedCornerShape(22.dp),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (onReassignRole != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                stopIfPlaying()
                                onReassignRole()
                            },
                        shape = RoundedCornerShape(10.dp),
                        color = palette.accentSoft
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "随机重分",
                                tint = palette.accent,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "随机重分",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = palette.accent,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BentoSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索音色名、引擎、描述或 code..."
                )

                // 音色库同款：全部 + 8 大性别/年龄段音色池横向胶囊
                LazyRow(
                    state = poolRowState,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item {
                        val isSelected = selectedPool == null
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { selectedPool = null },
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) palette.accent else palette.nestedTile,
                            border = if (isSelected) null else BorderStroke(1.dp, palette.border)
                        ) {
                            Text(
                                text = "全部 (${queryMatchedVoices.size})",
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isSelected) Color.White else palette.textSecondary
                            )
                        }
                    }
                    items(VoicePool.entries.toTypedArray()) { pool ->
                        val cnt = poolCounts[pool] ?: 0
                        val isSelected = selectedPool == pool
                        val poolTitle = displayOptions.labelFor(pool)
                        val manualOnly = !displayOptions.isAutoAssignEnabled(pool)
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { selectedPool = pool },
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) palette.accent else palette.nestedTile,
                            border = if (isSelected) null else BorderStroke(1.dp, palette.border)
                        ) {
                            Text(
                                text = if (manualOnly) "$poolTitle($cnt)·手" else "$poolTitle($cnt)",
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isSelected) Color.White else palette.textSecondary
                            )
                        }
                    }
                }

                // 音色库同款：S / A / B / C / D 梯队彩色筛选条
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        val isSelected = selectedTier == null
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { selectedTier = null },
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) palette.accentSoft else palette.nestedTile,
                            border = if (isSelected) BorderStroke(1.dp, palette.accent) else BorderStroke(1.dp, palette.border)
                        ) {
                            Text(
                                text = "全部梯队(${poolFilteredVoices.size})",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) palette.accent else palette.textSecondary
                            )
                        }
                    }
                    items(VoiceTier.entries.toTypedArray()) { tier ->
                        val isSelected = selectedTier == tier
                        val cnt = tierCounts[tier] ?: 0
                        val badgeBg = tierContainerColor(tier, palette.isDark)
                        val badgeFg = tierTextColor(tier, palette.isDark)
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { selectedTier = if (isSelected) null else tier },
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) badgeBg else palette.nestedTile,
                            border = if (isSelected) BorderStroke(1.5.dp, badgeFg) else BorderStroke(1.dp, palette.border)
                        ) {
                            Text(
                                text = "${tier.badge} ($cnt)",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) badgeFg else palette.textSecondary
                            )
                        }
                    }
                }

                if (displayedVoices.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "当前筛选条件下暂无可用音色",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.textPrimary
                            )
                            Text(
                                text = "可切换「全部」池、「全部梯队」或清空搜索词查看其他可用音色",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(340.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(displayedVoices, key = { it.id }) { entity ->
                            val isOnline = entity.id in onlineVoiceIds
                            val vp = entity.toProfile().copy(isOnline = isOnline)
                            val tier = VoiceTierResolver.resolveEntityTier(entity)
                            val isCurrent = !selectedVoiceId.isNullOrBlank() &&
                                (entity.id == selectedVoiceId ||
                                    (entity.speakerCode.isNotBlank() && entity.speakerCode == selectedVoiceId))
                            val rawUsage = (speakerUsageCounts[entity.id] ?: 0) +
                                if (entity.speakerCode.isNotBlank() && entity.speakerCode != entity.id) {
                                    speakerUsageCounts[entity.speakerCode] ?: 0
                                } else 0
                            val otherUsageCount = (if (isCurrent) rawUsage - 1 else rawUsage).coerceAtLeast(0)
                            val isAuditioningThis = auditioningVoiceId == entity.id

                            VoicePickerRow(
                                voice = entity,
                                profile = vp,
                                tier = tier,
                                isOnline = isOnline,
                                showPoolInSubtitle = (selectedPool == null),
                                isCurrent = isCurrent,
                                otherUsageCount = otherUsageCount,
                                isAuditioningThis = isAuditioningThis,
                                displayOptions = displayOptions,
                                onSelect = {
                                    stopIfPlaying()
                                    onSelect(vp)
                                },
                                onToggleAudition = {
                                    if (isAuditioningThis) onStopAudition() else onAuditionVoice(vp)
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (auditioningVoiceId != null) {
                    TextButton(onClick = onStopAudition) {
                        Text("停止试听", color = palette.danger, fontWeight = FontWeight.SemiBold)
                    }
                }
                TextButton(onClick = {
                    stopIfPlaying()
                    onDismiss()
                }) {
                    Text("关闭", color = palette.textPrimary)
                }
            }
        }
    )
}

@Composable
private fun VoicePickerRow(
    voice: VoiceProfileEntity,
    profile: VoiceProfile,
    tier: VoiceTier,
    isOnline: Boolean,
    showPoolInSubtitle: Boolean,
    isCurrent: Boolean,
    otherUsageCount: Int,
    isAuditioningThis: Boolean,
    displayOptions: VoiceDisplayOptions,
    onSelect: () -> Unit,
    onToggleAudition: () -> Unit
) {
    val palette = LocalBentoPalette.current
    val shape = RoundedCornerShape(14.dp)
    val shownTitle = VoiceProfile.formatDisplayTitle(
        rawDisplayName = voice.displayName,
        speakerCode = voice.speakerCode,
        customName = voice.customName,
        showSymbols = displayOptions.showDecorativeSymbols
    )
    val showSourceBadge = displayOptions.showVoiceSource && voice.engineName.isNotBlank()
    val subtitle = buildList {
        if (voice.isPinned) add("置顶")
        if (isOnline) add("在线")
        if (showPoolInSubtitle) add(displayOptions.labelFor(profile.pool))
        if (abs(voice.speed - 1.0f) > 0.01f) add("速${String.format("%.2f", voice.speed)}x")
        if (voice.desc.isNotBlank()) add(voice.desc)
    }.joinToString(" · ")

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onSelect),
        shape = shape,
        color = if (isCurrent) palette.accentSoft else palette.nestedTile,
        border = if (isCurrent) BorderStroke(1.2.dp, palette.accent) else null
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 左侧 S/A/B/C/D 彩色等级徽章
            Surface(
                color = tierContainerColor(tier, palette.isDark),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    text = tier.badge,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    color = tierTextColor(tier, palette.isDark),
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelMedium
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            // 中间音色名 + 当前/已用人数标签 + 来源标签与单行副标题
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = shownTitle,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isCurrent) palette.accent else palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isCurrent) {
                        StatusTagChip(
                            text = "当前",
                            containerColor = palette.accent,
                            textColor = Color.White
                        )
                    }
                    if (otherUsageCount > 0) {
                        StatusTagChip(
                            text = "已用${otherUsageCount}人",
                            containerColor = palette.amber.copy(alpha = 0.16f),
                            textColor = palette.amber
                        )
                    }
                }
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
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            // 右侧真声试听 / 停止按钮（精准紧凑尺寸，不撑大行高）
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .let {
                        if (isAuditioningThis) it.background(palette.danger.copy(alpha = 0.14f)) else it
                    }
                    .clickable(onClick = onToggleAudition),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isAuditioningThis) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = if (isAuditioningThis) "停止试听" else "真声试听",
                    modifier = Modifier.size(19.dp),
                    tint = if (isAuditioningThis) palette.danger else palette.accent
                )
            }
        }
    }
}
