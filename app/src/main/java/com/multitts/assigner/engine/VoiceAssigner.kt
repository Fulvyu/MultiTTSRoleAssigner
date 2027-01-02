package com.multitts.assigner.engine

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.AssignOptions
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RankedVoice
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoicePreference
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier

/**
 * 音色分池顺延分配引擎：
 *   1. 过滤禁用引擎、拉黑音色与旁白排除音色，计算含置顶/用户微调后的有效拟人度分数。
 *   2. 严格保留已手动锁定（或增量更新保留）角色的既有音色占用。
 *   3. 按选定口径（发言次数/总次数）降序排列，高权重前 N 名主角独占 S/A 级最优音色，禁止龙套复用。
 *   4. 同年龄池耗尽时向同性别邻近池借调未占用音色；同性别全部耗尽后仅在非独占音色间按最少复用次数轮询。
 */
object VoiceAssigner {

    private val borrowOrderByPool: Map<VoicePool, List<VoicePool>> = mapOf(
        VoicePool.YOUNG_MALE to listOf(VoicePool.YOUNG_MALE, VoicePool.MATURE_MALE, VoicePool.BOY_MALE, VoicePool.ELDER_MALE),
        VoicePool.MATURE_MALE to listOf(VoicePool.MATURE_MALE, VoicePool.YOUNG_MALE, VoicePool.ELDER_MALE, VoicePool.BOY_MALE),
        VoicePool.ELDER_MALE to listOf(VoicePool.ELDER_MALE, VoicePool.MATURE_MALE, VoicePool.YOUNG_MALE, VoicePool.BOY_MALE),
        VoicePool.BOY_MALE to listOf(VoicePool.BOY_MALE, VoicePool.YOUNG_MALE, VoicePool.MATURE_MALE, VoicePool.ELDER_MALE),
        VoicePool.YOUNG_FEMALE to listOf(VoicePool.YOUNG_FEMALE, VoicePool.GIRL_FEMALE, VoicePool.MATURE_FEMALE, VoicePool.ELDER_FEMALE),
        VoicePool.MATURE_FEMALE to listOf(VoicePool.MATURE_FEMALE, VoicePool.YOUNG_FEMALE, VoicePool.ELDER_FEMALE, VoicePool.GIRL_FEMALE),
        VoicePool.ELDER_FEMALE to listOf(VoicePool.ELDER_FEMALE, VoicePool.MATURE_FEMALE, VoicePool.YOUNG_FEMALE, VoicePool.GIRL_FEMALE),
        VoicePool.GIRL_FEMALE to listOf(VoicePool.GIRL_FEMALE, VoicePool.YOUNG_FEMALE, VoicePool.MATURE_FEMALE, VoicePool.ELDER_FEMALE)
    )

    private val unknownGenderFallbackPools = listOf(
        VoicePool.YOUNG_MALE,
        VoicePool.YOUNG_FEMALE,
        VoicePool.MATURE_MALE,
        VoicePool.MATURE_FEMALE,
        VoicePool.BOY_MALE,
        VoicePool.GIRL_FEMALE,
        VoicePool.ELDER_MALE,
        VoicePool.ELDER_FEMALE
    )

    data class AssignmentResult(
        val roles: List<RoleItem>,
        val heroExclusiveVoiceIds: Set<String>,
        val assignedCount: Int,
        val reusedCount: Int
    )

    data class SingleRoleReassignResult(
        val role: RoleItem,
        val assignedVoice: VoiceProfile?,
        val changed: Boolean
    )

    private val voicePriorityComparator = compareBy<RankedVoice> { it.profile.tier.ordinal }
        .thenByDescending { it.pref.isPinned }
        .thenByDescending { it.effectiveScore }
        .thenBy { it.profile.id }

    /**
     * 对音色列表按启用状态、拉黑、旁白排除、池内自定义排名与置顶进行筛选与排序。
     */
    fun filterAndRankVoices(
        voices: List<VoiceProfile>,
        preferences: Map<String, VoicePreference>,
        options: AssignOptions
    ): List<RankedVoice> {
        return voices.mapNotNull { v ->
            val pref = preferences[v.id] ?: VoicePreference(v.id)
            if (v.engineCode !in options.enabledEngines) return@mapNotNull null
            when (options.voiceSourceScope) {
                VoiceSourceScope.ALL -> Unit
                VoiceSourceScope.OFFLINE_ONLY -> if (v.isOnline) return@mapNotNull null
                VoiceSourceScope.ONLINE_ONLY -> if (!v.isOnline) return@mapNotNull null
            }
            if (!pref.isEnabled || pref.isBlacklisted || pref.isNarratorExcluded || pref.isPendingReview || pref.isMissingInMultiTts) return@mapNotNull null
            if (v.pool in options.excludedAutoAssignPools) return@mapNotNull null
            if (options.excludeAllNarrators && v.isNarrator) return@mapNotNull null

            val score = v.naturalnessScore + (if (pref.isPinned) 200.0 else 0.0) + pref.customBoost
            RankedVoice(profile = v, pref = pref, effectiveScore = score)
        }.sortedWith(voicePriorityComparator)
    }

    /**
     * 执行全量或增量分配（已锁定角色保持原音色不重分，其余角色按频次顺延分配）。
     */
    fun assign(
        roles: List<RoleItem>,
        voices: List<VoiceProfile>,
        preferences: Map<String, VoicePreference>,
        options: AssignOptions
    ): AssignmentResult {
        val availableVoices = filterAndRankVoices(voices, preferences, options)
        if (availableVoices.isEmpty()) {
            return AssignmentResult(roles, emptySet(), 0, 0)
        }

        // 按 S/A/B/C/D 梯队优先顺序分组，同梯队内随机打乱抽取（置顶音色仍优先于同梯队非置顶音色）
        val voiceByPool: Map<VoicePool, List<RankedVoice>> = availableVoices
            .groupBy { it.profile.pool }
            .mapValues { (_, poolList) ->
                VoiceTier.entries.flatMap { tier ->
                    val tierVoices = poolList.filter { it.profile.tier == tier }
                    val pinned = tierVoices.filter { it.pref.isPinned }.shuffled()
                    val normal = tierVoices.filterNot { it.pref.isPinned }.shuffled()
                    pinned + normal
                }
            }
        val dynamicTiers: Map<String, VoiceTier> =
            VoiceTierResolver.resolveRankedPoolTiers(voiceByPool, options.tierCutoffs)
        val poolRankInfo = HashMap<String, Pair<Int, Int>>(availableVoices.size)
        for ((_, list) in voiceByPool) {
            val size = list.size
            list.forEachIndexed { idx, rv ->
                poolRankInfo[rv.profile.id] = idx to size
            }
        }

        val usedVoiceIds = HashSet<String>()
        val reuseCounts = HashMap<String, Int>()
        val heroExclusiveIds = HashSet<String>()
        val occupiedIntervals = HashMap<String, MutableList<LongRange>>()
        val fullBookSentinel = 0L..(Long.MAX_VALUE / 4L)

        val rawGap = options.recycleSafeGapChars.toLong().coerceAtLeast(1_000L)
        val effectiveSafeGap: Long = if (options.bookTotalChars in 1L until (rawGap * 2L)) {
            minOf(rawGap, (options.bookTotalChars * 0.35).toLong().coerceAtLeast(10_000L))
        } else {
            rawGap
        }

        fun metricValue(r: RoleItem): Int = when (options.sortMetric) {
            SortMetric.DIALOGUE_COUNT -> r.dialogueCount
            SortMetric.TOTAL_COUNT -> r.totalCount
        }

        // 先按主口径排序全部未隐藏角色，方便准确界定前 N 名主角
        val activeRolesSorted = roles
            .filter { !it.isHidden && metricValue(it) >= options.minSpeakThreshold }
            .sortedWith(
                compareByDescending<RoleItem> { metricValue(it) }
                    .thenByDescending { it.totalCount }
                    .thenBy { it.name }
            )

        // 先统计已锁定角色占用的音色、出场区间与主角独占配额
        activeRolesSorted.forEachIndexed { rankIdx, role ->
            if (role.isLocked && !role.speakerId.isNullOrBlank()) {
                val sid = role.speakerId
                usedVoiceIds.add(sid)
                reuseCounts[sid] = (reuseCounts[sid] ?: 0) + 1
                val interval = if (role.firstPos >= 0L && role.lastPos >= role.firstPos) {
                    role.firstPos..role.lastPos
                } else {
                    fullBookSentinel
                }
                occupiedIntervals.getOrPut(sid) { ArrayList(4) }.add(interval)
                if (rankIdx < options.exclusiveHeroCount) {
                    heroExclusiveIds.add(sid)
                }
            }
        }

        var assignedCount = 0
        var reusedCount = 0
        val updatedByKey = HashMap<String, RoleItem>()

        activeRolesSorted.forEachIndexed { rankIdx, role ->
            if (role.isLocked && !role.speakerId.isNullOrBlank()) {
                updatedByKey[roleKey(role)] = role
                assignedCount++
                return@forEachIndexed
            }

            val isHero = rankIdx < options.exclusiveHeroCount
            val poolOrder = resolvePoolOrder(role, rankIdx)
            val hasValidSpan = role.firstPos >= 0L && role.lastPos >= role.firstPos

            var picked: RankedVoice? = null
            if (!isHero && options.enableIntervalRecycle && hasValidSpan) {
                // 区间安全回收模式：优先跨篇幅复用高梯队优质音色，避免过早降级到低质音色
                picked = pickWithIntervalRecycle(
                    roleStart = role.firstPos,
                    roleEnd = role.lastPos,
                    safeGap = effectiveSafeGap,
                    poolOrder = poolOrder,
                    voiceByPool = voiceByPool,
                    heroExclusiveIds = heroExclusiveIds,
                    reuseCounts = reuseCounts,
                    occupiedIntervals = occupiedIntervals,
                    dynamicTiers = dynamicTiers,
                    poolRankInfo = poolRankInfo
                )
            }

            if (picked == null) {
                // 阶段 1：尝试同性别借调顺延找一个从未被占用的最佳音色
                for (pool in poolOrder) {
                    val list = voiceByPool[pool].orEmpty()
                    picked = list.firstOrNull { it.profile.id !in usedVoiceIds }
                    if (picked != null) break
                }
            }

            // 阶段 2：同性别独立音色全部耗尽（或全部同区间冲突），在非独占音色间按最少复用次数轮询
            if (picked == null) {
                picked = pickLeastReusedVoice(
                    poolOrder = poolOrder,
                    voiceByPool = voiceByPool,
                    allVoices = availableVoices,
                    heroExclusiveIds = heroExclusiveIds,
                    reuseCounts = reuseCounts
                )
            }

            if (picked != null) {
                val vid = picked.profile.id
                val wasAlreadyUsed = (reuseCounts[vid] ?: 0) > 0
                usedVoiceIds.add(vid)
                reuseCounts[vid] = (reuseCounts[vid] ?: 0) + 1
                val interval = if (hasValidSpan) role.firstPos..role.lastPos else fullBookSentinel
                occupiedIntervals.getOrPut(vid) { ArrayList(4) }.add(interval)
                if (isHero) {
                    heroExclusiveIds.add(vid)
                }
                if (wasAlreadyUsed) reusedCount++
                assignedCount++
                updatedByKey[roleKey(role)] = role.copy(
                    speakerId = vid,
                    speakerName = picked.profile.speakerName
                )
            } else {
                updatedByKey[roleKey(role)] = role
            }
        }

        // 重组列表，未达阈值或已隐藏且未锁定的角色保留原样（或清除未锁定分配）
        val finalRoles = roles.map { orig ->
            val updated = updatedByKey[roleKey(orig)]
            when {
                updated != null -> updated
                orig.isHidden || (!orig.isLocked && metricValue(orig) < options.minSpeakThreshold) ->
                    if (orig.isLocked) orig else orig.copy(speakerId = null, speakerName = null)
                else -> orig
            }
        }.sortedWith(
            compareBy<RoleItem> { it.isHidden }
                .thenByDescending { metricValue(it) }
                .thenByDescending { it.totalCount }
                .thenBy { it.name }
        )

        return AssignmentResult(
            roles = finalRoles,
            heroExclusiveVoiceIds = heroExclusiveIds,
            assignedCount = assignedCount,
            reusedCount = reusedCount
        )
    }

    /**
     * 仅对单个目标角色重新分配音色：
     *   - 严格保持同书其他角色音色与出场占用不变；
     *   - 保留目标角色原有的锁定状态（isLocked），即使发言次数低于阈值也允许手动单角色重分；
     *   - 遵循同性别/年龄池、S→A→B→C→D 梯队优先随机、主角独占与区间安全回收规则；
     *   - 当 avoidCurrentVoice=true 时尽量避开该角色当前已配音色，仅在无其他候选时回退原音色。
     */
    fun reassignSingleRole(
        targetRole: RoleItem,
        allRoles: List<RoleItem>,
        voices: List<VoiceProfile>,
        preferences: Map<String, VoicePreference>,
        options: AssignOptions,
        avoidCurrentVoice: Boolean = true
    ): SingleRoleReassignResult {
        val availableVoices = filterAndRankVoices(voices, preferences, options)
        if (availableVoices.isEmpty()) {
            return SingleRoleReassignResult(role = targetRole, assignedVoice = null, changed = false)
        }

        val voiceByPool: Map<VoicePool, List<RankedVoice>> = availableVoices
            .groupBy { it.profile.pool }
            .mapValues { (_, poolList) ->
                VoiceTier.entries.flatMap { tier ->
                    val tierVoices = poolList.filter { it.profile.tier == tier }
                    val pinned = tierVoices.filter { it.pref.isPinned }.shuffled()
                    val normal = tierVoices.filterNot { it.pref.isPinned }.shuffled()
                    pinned + normal
                }
            }
        val dynamicTiers: Map<String, VoiceTier> =
            VoiceTierResolver.resolveRankedPoolTiers(voiceByPool, options.tierCutoffs)
        val poolRankInfo = HashMap<String, Pair<Int, Int>>(availableVoices.size)
        for ((_, list) in voiceByPool) {
            val size = list.size
            list.forEachIndexed { idx, rv ->
                poolRankInfo[rv.profile.id] = idx to size
            }
        }

        fun metricValue(r: RoleItem): Int = when (options.sortMetric) {
            SortMetric.DIALOGUE_COUNT -> r.dialogueCount
            SortMetric.TOTAL_COUNT -> r.totalCount
        }

        val targetKey = roleKey(targetRole)
        val activeRolesSorted = allRoles
            .filter { !it.isHidden }
            .sortedWith(
                compareByDescending<RoleItem> { metricValue(it) }
                    .thenByDescending { it.totalCount }
                    .thenBy { it.name }
            )

        val targetRankIdx = activeRolesSorted.indexOfFirst { roleKey(it) == targetKey }
            .takeIf { it >= 0 } ?: activeRolesSorted.size
        val isHero = targetRankIdx < options.exclusiveHeroCount

        val usedVoiceIds = HashSet<String>()
        val reuseCounts = HashMap<String, Int>()
        val heroExclusiveIds = HashSet<String>()
        val occupiedIntervals = HashMap<String, MutableList<LongRange>>()
        val fullBookSentinel = 0L..(Long.MAX_VALUE / 4L)

        activeRolesSorted.forEachIndexed { rankIdx, role ->
            if (roleKey(role) == targetKey) return@forEachIndexed
            val sid = role.speakerId?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            usedVoiceIds.add(sid)
            reuseCounts[sid] = (reuseCounts[sid] ?: 0) + 1
            val interval = if (role.firstPos >= 0L && role.lastPos >= role.firstPos) {
                role.firstPos..role.lastPos
            } else {
                fullBookSentinel
            }
            occupiedIntervals.getOrPut(sid) { ArrayList(4) }.add(interval)
            if (rankIdx < options.exclusiveHeroCount) {
                heroExclusiveIds.add(sid)
            }
        }

        val rawGap = options.recycleSafeGapChars.toLong().coerceAtLeast(1_000L)
        val effectiveSafeGap: Long = if (options.bookTotalChars in 1L until (rawGap * 2L)) {
            minOf(rawGap, (options.bookTotalChars * 0.35).toLong().coerceAtLeast(10_000L))
        } else {
            rawGap
        }

        val poolOrder = resolvePoolOrder(targetRole, targetRankIdx)
        val hasValidSpan = targetRole.firstPos >= 0L && targetRole.lastPos >= targetRole.firstPos

        fun pickCandidate(excludedVoiceId: String?): RankedVoice? {
            val filteredAll = if (excludedVoiceId == null) {
                availableVoices
            } else {
                availableVoices.filter { it.profile.id != excludedVoiceId }
            }
            if (filteredAll.isEmpty()) return null
            val filteredByPool = if (excludedVoiceId == null) {
                voiceByPool
            } else {
                voiceByPool.mapValues { (_, list) -> list.filter { it.profile.id != excludedVoiceId } }
            }

            var chosen: RankedVoice? = null
            if (!isHero && options.enableIntervalRecycle && hasValidSpan) {
                chosen = pickWithIntervalRecycle(
                    roleStart = targetRole.firstPos,
                    roleEnd = targetRole.lastPos,
                    safeGap = effectiveSafeGap,
                    poolOrder = poolOrder,
                    voiceByPool = filteredByPool,
                    heroExclusiveIds = heroExclusiveIds,
                    reuseCounts = reuseCounts,
                    occupiedIntervals = occupiedIntervals,
                    dynamicTiers = dynamicTiers,
                    poolRankInfo = poolRankInfo
                )
            }
            if (chosen == null) {
                for (pool in poolOrder) {
                    val list = filteredByPool[pool].orEmpty()
                    chosen = list.firstOrNull { it.profile.id !in usedVoiceIds }
                    if (chosen != null) break
                }
            }
            if (chosen == null) {
                chosen = pickLeastReusedVoice(
                    poolOrder = poolOrder,
                    voiceByPool = filteredByPool,
                    allVoices = filteredAll,
                    heroExclusiveIds = heroExclusiveIds,
                    reuseCounts = reuseCounts
                )
            }
            return chosen
        }

        val currentSpeakerId = targetRole.speakerId?.takeIf { it.isNotBlank() }
        val picked = if (avoidCurrentVoice && currentSpeakerId != null) {
            pickCandidate(currentSpeakerId) ?: pickCandidate(null)
        } else {
            pickCandidate(null)
        }

        if (picked == null) {
            return SingleRoleReassignResult(role = targetRole, assignedVoice = null, changed = false)
        }

        val updatedRole = targetRole.copy(
            speakerId = picked.profile.id,
            speakerName = picked.profile.speakerName
        )
        return SingleRoleReassignResult(
            role = updatedRole,
            assignedVoice = picked.profile,
            changed = picked.profile.id != currentSpeakerId
        )
    }

    /**
     * 为导出生成经典通用路人兜底规则，避开主角独占音色。
     */
    fun buildGenericRoles(
        bookGroup: String,
        voices: List<VoiceProfile>,
        preferences: Map<String, VoicePreference>,
        options: AssignOptions,
        heroExclusiveVoiceIds: Set<String>
    ): List<RoleItem> {
        val available = filterAndRankVoices(voices, preferences, options)
        if (available.isEmpty()) return emptyList()
        val byPool = available.groupBy { it.profile.pool }

        data class GenericTemplate(
            val name: String,
            val aliases: List<String>,
            val gender: Gender,
            val age: AgeGroup,
            val targetPool: VoicePool
        )

        val templates = listOf(
            GenericTemplate("老爷爷", listOf("老爷爷", "老头"), Gender.MALE, AgeGroup.ELDER, VoicePool.ELDER_MALE),
            GenericTemplate("老年男", listOf("老年男", "老汉"), Gender.MALE, AgeGroup.ELDER, VoicePool.ELDER_MALE),
            GenericTemplate("中年男", listOf("中年男", "男老板", "大叔"), Gender.MALE, AgeGroup.MATURE, VoicePool.MATURE_MALE),
            GenericTemplate("青年男", listOf("青年男", "司机", "小混混"), Gender.MALE, AgeGroup.YOUNG, VoicePool.YOUNG_MALE),
            GenericTemplate("少年", listOf("少年"), Gender.MALE, AgeGroup.CHILD, VoicePool.BOY_MALE),
            GenericTemplate("男童", listOf("男童", "小男孩"), Gender.MALE, AgeGroup.CHILD, VoicePool.BOY_MALE),
            GenericTemplate("老奶奶", listOf("老奶奶"), Gender.FEMALE, AgeGroup.ELDER, VoicePool.ELDER_FEMALE),
            GenericTemplate("老太太", listOf("老太太", "老婆婆", "老妪"), Gender.FEMALE, AgeGroup.ELDER, VoicePool.ELDER_FEMALE),
            GenericTemplate("中年女", listOf("中年女", "大妈", "女司机"), Gender.FEMALE, AgeGroup.MATURE, VoicePool.MATURE_FEMALE),
            GenericTemplate("青年女", listOf("青年女", "年轻女子"), Gender.FEMALE, AgeGroup.YOUNG, VoicePool.YOUNG_FEMALE),
            GenericTemplate("女童", listOf("女童", "小女孩"), Gender.FEMALE, AgeGroup.CHILD, VoicePool.GIRL_FEMALE)
        )

        val localUsage = HashMap<String, Int>()
        return templates.mapNotNull { tpl ->
            val poolOrder = borrowOrderByPool[tpl.targetPool] ?: listOf(tpl.targetPool)
            val candidates = poolOrder.flatMap { byPool[it].orEmpty() }
                .ifEmpty { available }
            val nonHero = candidates.filterNot { it.profile.id in heroExclusiveVoiceIds }
            val poolToPick = nonHero.ifEmpty { candidates }
            val chosen = poolToPick.minWithOrNull(
                compareBy<RankedVoice> { localUsage[it.profile.id] ?: 0 }
                    .thenByDescending { it.effectiveScore }
            ) ?: return@mapNotNull null

            localUsage[chosen.profile.id] = (localUsage[chosen.profile.id] ?: 0) + 1
            RoleItem(
                name = tpl.name,
                aliases = tpl.aliases,
                dialogueCount = 0,
                totalCount = 0,
                gender = tpl.gender,
                ageGroup = tpl.age,
                speakerId = chosen.profile.id,
                speakerName = chosen.profile.speakerName
            )
        }
    }

    private fun resolvePoolOrder(role: RoleItem, rankIdx: Int): List<VoicePool> {
        val preferred = VoicePool.from(role.gender, role.ageGroup)
        if (preferred != null) {
            return borrowOrderByPool[preferred] ?: listOf(preferred)
        }
        // 未知性别：奇偶交错偏重男/女，兼顾全库顺延不浪费某一边音色
        return if (rankIdx % 2 == 0) {
            unknownGenderFallbackPools
        } else {
            listOf(
                VoicePool.YOUNG_FEMALE,
                VoicePool.YOUNG_MALE,
                VoicePool.MATURE_FEMALE,
                VoicePool.MATURE_MALE,
                VoicePool.GIRL_FEMALE,
                VoicePool.BOY_MALE,
                VoicePool.ELDER_FEMALE,
                VoicePool.ELDER_MALE
            )
        }
    }

    private data class RecycleCandidate(
        val voice: RankedVoice,
        val score: Double,
        val useCount: Int,
        val poolDist: Int
    )

    private fun isIntervalSafelyDisjoint(
        roleStart: Long,
        roleEnd: Long,
        occupied: List<LongRange>,
        safeGap: Long
    ): Boolean {
        for (occ in occupied) {
            val separatedAfter = (occ.last <= Long.MAX_VALUE / 2L) && (roleStart > occ.last + safeGap)
            val separatedBefore = occ.first > roleEnd + safeGap
            if (!separatedAfter && !separatedBefore) {
                return false
            }
        }
        return true
    }

    /**
     * 基于角色活跃区间 + 动态 S/A/B/C/D 梯队权重进行安全回收评选：
     * 已退出超过安全间隔的高级音色，可在扣减复用衰减后继续优先胜出，不必过早降级到低质量音色。
     */
    private fun pickWithIntervalRecycle(
        roleStart: Long,
        roleEnd: Long,
        safeGap: Long,
        poolOrder: List<VoicePool>,
        voiceByPool: Map<VoicePool, List<RankedVoice>>,
        heroExclusiveIds: Set<String>,
        reuseCounts: Map<String, Int>,
        occupiedIntervals: Map<String, List<LongRange>>,
        dynamicTiers: Map<String, VoiceTier>,
        poolRankInfo: Map<String, Pair<Int, Int>>
    ): RankedVoice? {
        val candidates = ArrayList<RecycleCandidate>()
        poolOrder.forEachIndexed { poolDist, pool ->
            val poolList = voiceByPool[pool].orEmpty()
            for (rv in poolList) {
                val vid = rv.profile.id
                if (vid in heroExclusiveIds) continue
                val useCount = reuseCounts[vid] ?: 0
                val occupied = occupiedIntervals[vid]
                if (useCount > 0 && !occupied.isNullOrEmpty() &&
                    !isIntervalSafelyDisjoint(roleStart, roleEnd, occupied, safeGap)
                ) {
                    continue
                }

                val tier = dynamicTiers[vid] ?: rv.profile.tier
                val (tierBase, tierDecay) = when (tier) {
                    VoiceTier.S -> 100.0 to 6.0
                    VoiceTier.A -> 88.0 to 9.0
                    VoiceTier.B -> 70.0 to 14.0
                    VoiceTier.C -> 50.0 to 20.0
                    VoiceTier.D -> 30.0 to 25.0
                }
                val (rankInPool, poolSize) = poolRankInfo[vid] ?: (0 to 1)
                val rankBonus = if (poolSize > 1) {
                    8.0 * (1.0 - rankInPool.toDouble() / (poolSize - 1))
                } else {
                    8.0
                }
                val pinBonus = if (rv.pref.isPinned) 12.0 else 0.0
                val poolPenalty = poolDist * 14.0
                val score = tierBase - useCount * tierDecay + rankBonus + pinBonus - poolPenalty

                candidates.add(
                    RecycleCandidate(
                        voice = rv,
                        score = score,
                        useCount = useCount,
                        poolDist = poolDist
                    )
                )
            }
        }

        return candidates.minWithOrNull(
            compareByDescending<RecycleCandidate> { it.score }
                .thenBy { it.useCount }
                .thenBy { it.poolDist }
                .thenByDescending { it.voice.effectiveScore }
                .thenBy { it.voice.profile.id }
        )?.voice
    }

    private fun pickLeastReusedVoice(
        poolOrder: List<VoicePool>,
        voiceByPool: Map<VoicePool, List<RankedVoice>>,
        allVoices: List<RankedVoice>,
        heroExclusiveIds: Set<String>,
        reuseCounts: Map<String, Int>
    ): RankedVoice? {
        // 先在同性别池中按池顺序寻找非主角独占且复用次数最少的音色
        val sameGenderOrdered = poolOrder.flatMapIndexed { poolDist, pool ->
            voiceByPool[pool].orEmpty().map { poolDist to it }
        }
        val nonHeroSameGender = sameGenderOrdered.filter { (_, v) -> v.profile.id !in heroExclusiveIds }
        if (nonHeroSameGender.isNotEmpty()) {
            return nonHeroSameGender.minWithOrNull(
                compareBy<Pair<Int, RankedVoice>> { (_, v) -> reuseCounts[v.profile.id] ?: 0 }
                    .thenBy { (dist, _) -> dist }
                    .thenByDescending { (_, v) -> v.effectiveScore }
            )?.second
        }

        // 若同性别全被主角独占（比如极端情况只开了 2 个音色），在同性别全部音色轮询
        if (sameGenderOrdered.isNotEmpty()) {
            return sameGenderOrdered.minWithOrNull(
                compareBy<Pair<Int, RankedVoice>> { (_, v) -> reuseCounts[v.profile.id] ?: 0 }
                    .thenBy { (dist, _) -> dist }
                    .thenByDescending { (_, v) -> v.effectiveScore }
            )?.second
        }

        // 兜底：若当前性别甚至 0 个音色可用，从全局非独占中挑复用最少的
        val nonHeroAll = allVoices.filter { it.profile.id !in heroExclusiveIds }
            .ifEmpty { allVoices }
        return nonHeroAll.minWithOrNull(
            compareBy<RankedVoice> { reuseCounts[it.profile.id] ?: 0 }
                .thenByDescending { it.effectiveScore }
        )
    }

    private fun roleKey(r: RoleItem): String = if (r.id > 0) "id:${r.id}" else "name:${r.name}"
}
