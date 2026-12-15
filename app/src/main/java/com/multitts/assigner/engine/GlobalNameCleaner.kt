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
        var lastPos: Long = -1L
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
        '神', '鬼', '魔', '妖', '仙', '佛', '道', '僧'
    )

    fun clean(
        statsMap: MutableMap<String, CleanableStats>,
        auxModel: NerModelData
    ) {
        val swallowedSet = auxModel.swallowedTrailingChars.mapNotNull { it.firstOrNull() }.toHashSet()
        val compoundSet = auxModel.compoundSurnames.toHashSet()
        val protectedSet = HashSet<Char>(protectedSuffixChars).apply {
            auxModel.titles.keys.filter { it.length == 1 }.forEach { add(it[0]) }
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
    }
}
