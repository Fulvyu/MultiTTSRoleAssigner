package com.multitts.assigner.engine

/**
 * 全局角色名清理与吞字纠错器（v3.0 无字表限制版）：
 *   1. 彻底取消对固定手写吞字小词表的依赖，依托全书主名频次压倒比及“同二字名多分支吞字”指纹，
 *      自动静默合并任意 `ABX -> AB`（如 `杨间正`/`杨间扫`/`杨间压` 合并回 `杨间`），并保护亲属/社会称谓。
 *   2. 清理极低频碎片子串。
 */
object GlobalNameCleaner {

    data class CleanableStats(
        val name: String,
        var dialogueCount: Int,
        var totalCount: Int,
        val contexts: MutableList<String>,
        var firstPos: Long = -1L,
        var lastPos: Long = -1L,
        val aliases: MutableSet<String> = linkedSetOf()
    ) {
        fun recordPos(pos: Long) {
            if (pos < 0L) return
            if (firstPos < 0L || pos < firstPos) firstPos = pos
            if (lastPos < 0L || pos > lastPos) lastPos = pos
        }
    }

    private val protectedSuffixChars = setOf(
        '爸', '妈', '爹', '娘', '父', '母', '叔', '伯', '姨', '婶', '姑', '舅',
        '哥', '姐', '兄', '弟', '妹', '爷', '奶', '婆', '姥', '公', '老',
        '总', '董', '工', '师', '长', '员', '官', '生', '君', '王', '帝', '后', '妃',
        '神', '鬼', '魔', '妖', '仙', '佛', '僧'
    )

    /** 高频说话动词尾字（如「杨间道」「王小明说」），绝不应作为 3~4 字人名尾字保留 */
    val strongSpeechVerbSuffixChars = setOf(
        '道', '说', '问', '喊', '叫', '笑', '叹', '答', '喝', '吼', '骂', '喃', '哼', '嗤'
    )

    /** 易被小模型/BERT 吞入人名尾部的动作/神态/副词字，用于触发端侧小模型二次复核 */
    private val suspiciousTrailingChars = strongSpeechVerbSuffixChars + setOf(
        '冷', '轻', '沉', '淡', '微', '怒', '惊', '急', '忙', '看', '望', '盯', '转',
        '走', '站', '坐', '起', '点', '摇', '皱', '眯', '抬', '伸', '挥', '握', '拉',
        '推', '拍', '摸', '拿', '放', '听', '想', '觉', '知', '见', '闻', '又', '再',
        '忽', '竟', '却', '才', '正', '已', '便', '就', '也', '都', '还', '只', '刚', '猛'
    )

    private val speechFollowLeadChars = setOf('：', ':', '，', ',', '“', '"', '「', '『', '、')

    /**
     * 单次提取即时剥离说话动词吞字（如「杨间道：」->「杨间」）。
     */
    fun stripTrailingSpeechVerb(
        rawName: String,
        contextAfter: String = "",
        compoundSurnames: Set<String> = emptySet()
    ): String {
        var cur = rawName.trim()
        while (cur.length in 3..4 && cur.last() in strongSpeechVerbSuffixChars) {
            val prefix = cur.dropLast(1)
            if (prefix.length < 2 || prefix in compoundSurnames) break
            val nextLead = contextAfter.trimStart().firstOrNull()
            val followedBySpeechPunct = nextLead != null && nextLead in speechFollowLeadChars
            val isHardSpeechVerb = cur.last() in setOf('道', '说', '问', '喊', '笑', '叹', '答', '喝', '吼', '骂')
            if (followedBySpeechPunct || isHardSpeechVerb) {
                cur = prefix
            } else {
                break
            }
        }
        return cur
    }

    /** 判断候选角色名是否疑似吞字或低频噪声，值得送入端侧小模型二次复核 */
    fun isSuspiciousNameForSmallModel(name: String, dialogueCount: Int): Boolean {
        val trimmed = name.trim()
        if (trimmed.length < 2) return true
        if (trimmed.length in 3..4 && trimmed.last() in suspiciousTrailingChars && trimmed.last() !in protectedSuffixChars) {
            return true
        }
        return dialogueCount <= 2 && trimmed.length >= 3
    }

    fun clean(
        statsMap: MutableMap<String, CleanableStats>,
        auxModel: NerModelData
    ) {
        val swallowedSet = auxModel.swallowedTrailingChars.mapNotNull { it.firstOrNull() }.toHashSet()
        val compoundSet = auxModel.compoundSurnames.toHashSet()
        val protectedSet = HashSet<Char>(protectedSuffixChars).apply {
            auxModel.titles.keys.filter { it.length == 1 && it[0] != '道' }.forEach { add(it[0]) }
        }

        // Pass 0：强制剥离「杨间道 / 王小明说 / 张伟问」等说话动词尾字吞字
        val pass0Names = statsMap.keys.sortedByDescending { it.length }
        for (wName in pass0Names) {
            if (wName.length !in 3..4) continue
            val wStats = statsMap[wName] ?: continue
            val lastChar = wName.last()
            if (lastChar !in strongSpeechVerbSuffixChars) continue
            val prefix = wName.dropLast(1)
            if (prefix.length < 2 || prefix in compoundSet) continue

            val existingPrefix = statsMap[prefix]
            val hasSpeechPunctContext = wStats.contexts.any { ctx ->
                ctx.contains("${wName}：") || ctx.contains("${wName}:") ||
                    ctx.contains("${wName}，“") || ctx.contains("${wName}“") ||
                    ctx.contains("${wName}，「") || ctx.contains("${wName}「") ||
                    ctx.contains("${wName},\"") || ctx.contains("${wName}\"")
            }
            val hardVerb = lastChar in setOf('道', '说', '问', '喊', '笑', '叹', '答', '喝', '吼', '骂')

            if (existingPrefix != null) {
                existingPrefix.dialogueCount += wStats.dialogueCount
                existingPrefix.totalCount += wStats.totalCount
                existingPrefix.recordPos(wStats.firstPos)
                existingPrefix.recordPos(wStats.lastPos)
                for (ctx in wStats.contexts) {
                    if (existingPrefix.contexts.size < 6 && ctx !in existingPrefix.contexts) {
                        existingPrefix.contexts.add(ctx)
                    }
                }
                statsMap.remove(wName)
            } else if (hasSpeechPunctContext || (hardVerb && wName.length == 3)) {
                statsMap.remove(wName)
                statsMap[prefix] = CleanableStats(
                    name = prefix,
                    dialogueCount = wStats.dialogueCount,
                    totalCount = wStats.totalCount,
                    contexts = wStats.contexts.toMutableList(),
                    firstPos = wStats.firstPos,
                    lastPos = wStats.lastPos
                )
            }
        }

        // 统计每个 2 字前缀 P 衍生出的非称谓 3 字变体个数，捕获如“杨间正 / 杨间扫 / 杨间压”的多分支吞字模式
        val branchCount = HashMap<String, Int>()
        for (name in statsMap.keys) {
            if (name.length == 3) {
                val p = name.substring(0, 2)
                if (p !in compoundSet && p in statsMap && name.last() !in protectedSet) {
                    branchCount[p] = (branchCount[p] ?: 0) + 1
                }
            }
        }

        val namesByLenDesc = statsMap.keys.sortedByDescending { it.length }
        for (wName in namesByLenDesc) {
            if (wName.length !in 3..4) continue
            val wStats = statsMap[wName] ?: continue
            val lastChar = wName.last()
            if (lastChar in protectedSet) continue

            val prefix = wName.dropLast(1)
            if (prefix.length < 2 || prefix in compoundSet) continue
            val pStats = statsMap[prefix] ?: continue

            val dominantByTotal = pStats.totalCount >= maxOf(6, wStats.totalCount * 4)
            val dominantByDialogue = pStats.dialogueCount >= maxOf(5, wStats.dialogueCount * 4)
            val multiBranchTwoChar = prefix.length == 2 &&
                (branchCount[prefix] ?: 0) >= 2 &&
                pStats.totalCount >= maxOf(4, wStats.totalCount * 2)
            val swallowedHintMatch = (lastChar in swallowedSet) &&
                (pStats.totalCount >= wStats.totalCount * 3 || pStats.dialogueCount >= maxOf(3, wStats.dialogueCount * 2))

            if (dominantByTotal || dominantByDialogue || multiBranchTwoChar || swallowedHintMatch) {
                pStats.dialogueCount += wStats.dialogueCount
                pStats.totalCount += wStats.totalCount
                pStats.recordPos(wStats.firstPos)
                pStats.recordPos(wStats.lastPos)
                for (ctx in wStats.contexts) {
                    if (pStats.contexts.size < 6 && ctx !in pStats.contexts) {
                        pStats.contexts.add(ctx)
                    }
                }
                statsMap.remove(wName)
            }
        }

        // 清理极低频碎片：若短名 S 发言 <= 1 且全书 <= 2，同时存在包含 S 的高频主名 L (发言 >= 5)，剔除碎片 S
        val highFreqNames = statsMap.values.filter { it.dialogueCount >= 5 }.map { it.name }
        val toRemove = ArrayList<String>()
        for (st in statsMap.values) {
            val isFragment = st.dialogueCount <= 1 &&
                st.totalCount <= 2 &&
                highFreqNames.any { big -> big.length > st.name.length && big.contains(st.name) }
            if (isFragment) {
                toRemove.add(st.name)
            }
        }
        toRemove.forEach { statsMap.remove(it) }

        // Pass 3：称谓别名自动归并至真实人名（如「张道长」->「张道流」、「王道士」->「王也」、「老王」->「王小明」）
        if (statsMap.size >= 2) {
            val inferer = ProfileInferer(auxModel)
            val snapshots = statsMap.values.map { st ->
                val prof = inferer.infer(st.name, st.contexts)
                TitleAliasResolver.RoleSnapshot(
                    name = st.name,
                    gender = prof.gender,
                    ageGroup = prof.ageGroup,
                    dialogueCount = st.dialogueCount,
                    totalCount = st.totalCount,
                    contexts = st.contexts
                )
            }
            val resolution = TitleAliasResolver.resolveAliases(snapshots, auxModel)
            for ((aliasName, targetName) in resolution.autoMerges) {
                val aliasStats = statsMap[aliasName] ?: continue
                val targetStats = statsMap[targetName] ?: continue
                targetStats.dialogueCount += aliasStats.dialogueCount
                targetStats.totalCount += aliasStats.totalCount
                targetStats.recordPos(aliasStats.firstPos)
                targetStats.recordPos(aliasStats.lastPos)
                targetStats.aliases.add(aliasName)
                aliasStats.aliases.forEach { a ->
                    if (a.isNotBlank() && a != targetName) targetStats.aliases.add(a)
                }
                for (ctx in aliasStats.contexts) {
                    if (targetStats.contexts.size < 6 && ctx !in targetStats.contexts) {
                        targetStats.contexts.add(ctx)
                    }
                }
                statsMap.remove(aliasName)
            }
        }
    }
}
