package com.multitts.assigner.engine

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender

data class InferredProfile(
    val gender: Gender,
    val ageGroup: AgeGroup,
    val confidence: Double
)

/**
 * 角色性别与年龄段综合推断引擎：
 *   1. 名称自身称谓后缀特征（叔/爷/奶/姨等，最强信号）
 *   2. 叙述部上下文代词统计（他 vs 她）
 *   3. 上下文外貌与年龄线索词（胡须/白发/裙摆/少女等）
 *   4. 融合用户提供的《名称正则.txt》剥离姓氏后的“名部分”位置梯度特征打分
 */
class ProfileInferer(private val model: NerModelData) {

    private val orderedTitles: List<String> = model.titles.keys.sortedByDescending { it.length }
    private val compoundSet: Set<String> = model.compoundSurnames.toHashSet()
    private val singleSurnameSet: Set<Char> = model.commonSurnames.keys
        .filter { it.length == 1 }
        .map { it[0] }
        .toHashSet()

    private val maleRegexWeights: Map<Char, Double> = buildGradientMap(
        primary = model.maleRegexChars,
        fallback = model.maleNameChars
    )
    private val femaleRegexWeights: Map<Char, Double> = buildGradientMap(
        primary = model.femaleRegexChars,
        fallback = model.femaleNameChars
    )

    private fun buildGradientMap(primary: List<String>, fallback: List<String>): Map<Char, Double> {
        val map = HashMap<Char, Double>(600)
        if (primary.isNotEmpty()) {
            val total = primary.size.coerceAtLeast(1)
            primary.forEachIndexed { idx, s ->
                val ch = s.firstOrNull() ?: return@forEachIndexed
                // 越靠前特征越强：3.2 分线性渐变降至 0.8 分
                val w = 3.2 - (idx.toDouble() / total) * 2.4
                map.putIfAbsent(ch, w)
            }
        }
        fallback.forEach { s ->
            val ch = s.firstOrNull() ?: return@forEach
            map.putIfAbsent(ch, 1.3)
        }
        return map
    }

    /**
     * 剥离单姓/复姓，提取名字的“名部分”（避免如“杨雪”受姓氏“杨”的男字表干扰）。
     */
    internal fun extractGivenName(name: String): String {
        if (name.length <= 1) return name
        if (name.length >= 3 && name.substring(0, 2) in compoundSet) {
            return name.substring(2)
        }
        if (name[0] in singleSurnameSet) {
            return name.substring(1)
        }
        // 非典型姓氏的 3 字以上名，优先看后 2 字；2 字名看末字
        return if (name.length >= 3) name.takeLast(2) else name.takeLast(1)
    }

    fun infer(name: String, contexts: List<String>): InferredProfile {
        var maleScore = 0.0
        var femaleScore = 0.0
        val ageScores = mutableMapOf(
            AgeGroup.YOUNG to 0.5,
            AgeGroup.MATURE to 0.0,
            AgeGroup.ELDER to 0.0,
            AgeGroup.CHILD to 0.0
        )

        // 1. 名称自身称谓后缀特征（最强信号）
        var matchedTitleSuffix = false
        for (title in orderedTitles) {
            if (name.endsWith(title) && name.length > title.length) {
                val meta = model.titles[title] ?: continue
                val effectiveWeight = if (title.length == 1 && name.length >= 3) meta.weight * 0.45 else meta.weight
                when (meta.gender) {
                    "MALE" -> maleScore += effectiveWeight
                    "FEMALE" -> femaleScore += effectiveWeight
                }
                val age = runCatching { AgeGroup.valueOf(meta.ageGroup) }.getOrNull()
                if (age != null) {
                    ageScores[age] = (ageScores[age] ?: 0.0) + effectiveWeight
                }
                matchedTitleSuffix = true
                break
            }
        }

        if (name.startsWith("老") && (name.endsWith("头") || name.endsWith("汉") || name.endsWith("伯"))) {
            maleScore += 8.0
            ageScores[AgeGroup.ELDER] = (ageScores[AgeGroup.ELDER] ?: 0.0) + 9.0
            matchedTitleSuffix = true
        } else if (name.startsWith("老") && (name.endsWith("太") || name.endsWith("奶") || name.endsWith("婆"))) {
            femaleScore += 8.0
            ageScores[AgeGroup.ELDER] = (ageScores[AgeGroup.ELDER] ?: 0.0) + 9.0
            matchedTitleSuffix = true
        }

        // 2. 叙述部上下文代词统计（"他" vs "她"）
        for (ctx in contexts) {
            val nameIdx = ctx.indexOf(name)
            for (i in ctx.indices) {
                val ch = ctx[i]
                if (ch == '他') {
                    val nearAfter = nameIdx in 0 until i && (i - nameIdx) <= name.length + 12
                    maleScore += if (nearAfter) 3.8 else 2.2
                } else if (ch == '她') {
                    val nearAfter = nameIdx in 0 until i && (i - nameIdx) <= name.length + 12
                    femaleScore += if (nearAfter) 3.8 else 2.2
                }
            }

            // 3. 上下文外貌/年龄线索词
            for (cue in model.contextCues.male) {
                if (ctx.contains(cue)) maleScore += 2.4
            }
            for (cue in model.contextCues.female) {
                if (ctx.contains(cue)) femaleScore += 2.4
            }
            for (cue in model.contextCues.elder) {
                if (ctx.contains(cue)) ageScores[AgeGroup.ELDER] = (ageScores[AgeGroup.ELDER] ?: 0.0) + 3.0
            }
            for (cue in model.contextCues.mature) {
                if (ctx.contains(cue)) ageScores[AgeGroup.MATURE] = (ageScores[AgeGroup.MATURE] ?: 0.0) + 2.8
            }
            for (cue in model.contextCues.young) {
                if (ctx.contains(cue)) ageScores[AgeGroup.YOUNG] = (ageScores[AgeGroup.YOUNG] ?: 0.0) + 2.2
            }
            for (cue in model.contextCues.child) {
                if (ctx.contains(cue)) ageScores[AgeGroup.CHILD] = (ageScores[AgeGroup.CHILD] ?: 0.0) + 3.2
            }
        }

        // 4. 《名称正则.txt》剥离姓氏后“名部分”梯度打分（非称谓名时直接参与综合投票）
        if (!matchedTitleSuffix) {
            val givenName = extractGivenName(name)
            var regexMale = 0.0
            var regexFemale = 0.0
            for (ch in givenName) {
                val mw = maleRegexWeights[ch] ?: 0.0
                val fw = femaleRegexWeights[ch] ?: 0.0
                // 若同时存在于两张字表，只采纳领先显著的一方或取差值
                if (mw > fw) {
                    regexMale += (mw - fw * 0.5).coerceAtLeast(0.0)
                } else if (fw > mw) {
                    regexFemale += (fw - mw * 0.5).coerceAtLeast(0.0)
                }
            }
            // 上限保护，避免覆盖多个明确的人称代词上下文
            maleScore += regexMale.coerceAtMost(5.0)
            femaleScore += regexFemale.coerceAtMost(5.0)
        }

        val diff = kotlin.math.abs(maleScore - femaleScore)
        val gender = when {
            maleScore > femaleScore && diff >= 0.75 -> Gender.MALE
            femaleScore > maleScore && diff >= 0.75 -> Gender.FEMALE
            else -> Gender.UNKNOWN
        }

        val bestAge = ageScores.maxByOrNull { it.value }?.key ?: AgeGroup.YOUNG
        val confidence = ((diff + (ageScores[bestAge] ?: 0.0)) / 12.0).coerceIn(0.0, 1.0)
        return InferredProfile(gender = gender, ageGroup = bestAge, confidence = confidence)
    }
}
