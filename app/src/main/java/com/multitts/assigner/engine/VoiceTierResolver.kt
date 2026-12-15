package com.multitts.assigner.engine

import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.RankedVoice
import com.multitts.assigner.data.model.TierCutoffs
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceTier
import kotlin.math.ceil

/**
 * 动态音色等级解析器（单一真相源）：
 * 按“池内有效排名 + 用户可调百分比切线”动态计算每个音色的 S/A/B/C/D 梯队等级，
 * 并计算点击某个目标等级徽章时应插入的池内目标索引位置。
 */
object VoiceTierResolver {

    /**
     * 单个音色池内各等级的半开区间起点索引 [0, total)。
     */
    data class TierBounds(
        val sStart: Int,
        val aStart: Int,
        val bStart: Int,
        val cStart: Int,
        val dStart: Int,
        val total: Int
    )

    fun computeBounds(total: Int, cutoffs: TierCutoffs = TierCutoffs()): TierBounds {
        val n = total.coerceAtLeast(1)
        val c = cutoffs.normalized()
        val sEnd = ceil(n * c.sPercent / 100.0).toInt().coerceIn(1, n)
        val aEnd = ceil(n * c.aPercent / 100.0).toInt().coerceIn(sEnd, n)
        val bEnd = ceil(n * c.bPercent / 100.0).toInt().coerceIn(aEnd, n)
        val cEnd = ceil(n * c.cPercent / 100.0).toInt().coerceIn(bEnd, n)
        return TierBounds(
            sStart = 0,
            aStart = sEnd,
            bStart = aEnd,
            cStart = bEnd,
            dStart = cEnd,
            total = n
        )
    }

    fun resolveTierForIndex(
        indexInPool: Int,
        totalInPool: Int,
        cutoffs: TierCutoffs = TierCutoffs()
    ): VoiceTier {
        if (indexInPool < 0 || totalInPool <= 0) return VoiceTier.D
        val bounds = computeBounds(totalInPool, cutoffs)
        return when {
            indexInPool < bounds.aStart -> VoiceTier.S
            indexInPool < bounds.bStart -> VoiceTier.A
            indexInPool < bounds.cStart -> VoiceTier.B
            indexInPool < bounds.dStart -> VoiceTier.C
            else -> VoiceTier.D
        }
    }

    /**
     * 计算点击某目标等级时，应在当前池“可用有序列表”中插入的 0-based 目标索引。
     */
    fun targetInsertIndexForTier(
        targetTier: VoiceTier,
        poolSize: Int,
        cutoffs: TierCutoffs = TierCutoffs()
    ): Int {
        if (poolSize <= 1) return 0
        val bounds = computeBounds(poolSize, cutoffs)
        val raw = when (targetTier) {
            VoiceTier.S -> bounds.sStart
            VoiceTier.A -> bounds.aStart
            VoiceTier.B -> bounds.bStart
            VoiceTier.C -> bounds.cStart
            VoiceTier.D -> bounds.dStart
        }
        return raw.coerceIn(0, poolSize - 1)
    }

    /**
     * 为分配引擎计算分池内全部可用音色的动态等级映射（voiceId -> VoiceTier）。
     */
    fun resolveRankedPoolTiers(
        rankedByPool: Map<VoicePool, List<RankedVoice>>,
        cutoffs: TierCutoffs = TierCutoffs()
    ): Map<String, VoiceTier> {
        val result = HashMap<String, VoiceTier>()
        for ((_, list) in rankedByPool) {
            val total = list.size
            list.forEachIndexed { idx, rv ->
                result[rv.profile.id] = resolveTierForIndex(idx, total, cutoffs)
            }
        }
        return result
    }

    /**
     * 判断单个音色实体在当前引擎开关与旁白排除策略下是否参与自动分配与分池分级。
     */
    fun isEntityEligible(
        entity: VoiceProfileEntity,
        enabledEngines: Set<String>,
        excludeAllNarrators: Boolean
    ): Boolean {
        if (entity.engineCode !in enabledEngines) return false
        if (!entity.isEnabled || entity.isBlacklisted || entity.isNarratorExcluded) return false
        if (excludeAllNarrators && entity.isNarrator) return false
        return true
    }

    val entityComparator: Comparator<VoiceProfileEntity> = compareByDescending<VoiceProfileEntity> { it.isPinned }
        .thenBy { if (it.customOrder >= 0) 0 else 1 }
        .thenBy { if (it.customOrder >= 0) it.customOrder else Int.MAX_VALUE }
        .thenByDescending { it.naturalnessScore + (if (it.isPinned) 200.0 else 0.0) + it.customBoost }
        .thenBy { it.id }

    /**
     * 将单个池内音色拆分为（参与分配的有序列表, 未启用/拉黑/排除的有序列表），与分配引擎保持完全一致排序。
     */
    fun orderedPoolEntities(
        poolVoices: List<VoiceProfileEntity>,
        enabledEngines: Set<String>,
        excludeAllNarrators: Boolean
    ): Pair<List<VoiceProfileEntity>, List<VoiceProfileEntity>> {
        val eligible = ArrayList<VoiceProfileEntity>(poolVoices.size)
        val ineligible = ArrayList<VoiceProfileEntity>()
        for (v in poolVoices) {
            if (isEntityEligible(v, enabledEngines, excludeAllNarrators)) {
                eligible.add(v)
            } else {
                ineligible.add(v)
            }
        }
        eligible.sortWith(entityComparator)
        ineligible.sortWith(entityComparator)
        return eligible to ineligible
    }

    /**
     * 为 UI 界面（音色库、角色卡片、音色选择器）计算全库每个音色的实时动态等级。
     * 被禁用、拉黑或排除的音色不占用池内 S/A/B/C 名额，统一标为 D 级。
     */
    fun resolveEntityTiers(
        voices: List<VoiceProfileEntity>,
        enabledEngines: Set<String>,
        excludeAllNarrators: Boolean,
        cutoffs: TierCutoffs = TierCutoffs()
    ): Map<String, VoiceTier> {
        val result = HashMap<String, VoiceTier>(voices.size)
        val byPool = voices.groupBy { it.pool }
        for ((_, list) in byPool) {
            val (eligible, ineligible) = orderedPoolEntities(list, enabledEngines, excludeAllNarrators)
            val total = eligible.size
            eligible.forEachIndexed { idx, entity ->
                result[entity.id] = resolveTierForIndex(idx, total, cutoffs)
            }
            for (entity in ineligible) {
                result[entity.id] = VoiceTier.D
            }
        }
        return result
    }
}
