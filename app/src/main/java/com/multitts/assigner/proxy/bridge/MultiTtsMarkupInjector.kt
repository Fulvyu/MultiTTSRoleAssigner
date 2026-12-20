package com.multitts.assigner.proxy.bridge

import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.compat.AgeGroup
import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SpecialRoles

/**
 * MultiTTS 原生角色标注注入器（纯 Kotlin 无 Android 依赖）：
 *   1. 将智能识别的说话人按原始字符偏移原地注入为原版 MultiTTS 官方格式 `“<<角色名>>台词”`；
 *   2. 严格保留原文引号与上下文停顿不拆碎段落，避免旁白掉声或破坏原版 MultiTTS 自带规则；
 *   3. 书库已登记角色直接注真名，临时未登记龙套按设置映射至 8 个通用路人桶（青年男/女等）以命中导出的 `roles.zip`；
 *   4. 当 `“<<` 前紧邻普通汉字而非标点/空白时自动补 `：`，对齐原版 MultiTTS 官方纠正规范。
 */
object MultiTtsMarkupInjector {

    data class MarkupInjectionResult(
        val annotatedText: String,
        val injectedCount: Int,
        val injectedTags: List<String>
    )

    private val EXISTING_MARKUP_REGEX = Regex("""<<[^<>\r\n]{1,32}>>""")
    private val OPEN_QUOTES = setOf('“', '「', '『', '‘', '"')
    private val CLOSE_QUOTES = setOf('”', '」', '』', '’', '"')

    private data class SpanReplacement(
        val start: Int,
        val end: Int,
        val roleTag: String,
        val alreadyQuoted: Boolean
    )

    /**
     * 对整段原始小说文本原地注入 `<<角色名>>` 原生标注。
     */
    fun injectRoleMarkup(
        originalParagraph: String,
        decisions: List<AttributionDecision>,
        roleRegistry: RoleRegistry?,
        bookGroup: String,
        settings: ProxySettings
    ): MarkupInjectionResult {
        if (originalParagraph.isEmpty() || decisions.isEmpty()) {
            return MarkupInjectionResult(originalParagraph, 0, emptyList())
        }

        val replacements = ArrayList<SpanReplacement>()
        var searchCursor = 0

        for (dec in decisions) {
            val seg = dec.segment
            val shouldInject = when (seg.type) {
                SegmentType.DIALOGUE, SegmentType.THOUGHT -> true
                SegmentType.SYSTEM -> settings.injectSystemMarkup
                SegmentType.NARRATION, SegmentType.SOUND_EFFECT -> false
            }
            if (!shouldInject) continue

            val span = locateSpanInOriginal(originalParagraph, seg.startOffset, seg.endOffset, seg.rawText, seg.text, searchCursor)
                ?: continue
            val (spanStart, spanEnd) = span
            searchCursor = maxOf(searchCursor, spanEnd)

            val slice = originalParagraph.substring(spanStart, spanEnd)
            if (EXISTING_MARKUP_REGEX.containsMatchIn(slice)) continue

            val roleTag = resolveRoleTag(
                dec = dec,
                roleRegistry = roleRegistry,
                bookGroup = bookGroup,
                settings = settings,
                context = originalParagraph
            )
            if (roleTag.isBlank()) continue

            val startsWithOpenQuote = slice.isNotEmpty() && slice.first() in OPEN_QUOTES
            val prevIsOpenQuote = spanStart > 0 && originalParagraph[spanStart - 1] in OPEN_QUOTES
            val (adjStart, adjEnd, quoted) = when {
                startsWithOpenQuote -> Triple(spanStart, spanEnd, true)
                prevIsOpenQuote -> {
                    val closePos = if (spanEnd < originalParagraph.length && originalParagraph[spanEnd] in CLOSE_QUOTES) {
                        spanEnd + 1
                    } else {
                        spanEnd
                    }
                    Triple(spanStart - 1, closePos, true)
                }
                else -> Triple(spanStart, spanEnd, false)
            }

            if (replacements.any { overlaps(it.start, it.end, adjStart, adjEnd) }) continue
            replacements.add(SpanReplacement(adjStart, adjEnd, roleTag, quoted))
        }

        if (replacements.isEmpty()) {
            return MarkupInjectionResult(originalParagraph, 0, emptyList())
        }

        replacements.sortBy { it.start }
        val sb = StringBuilder(originalParagraph.length + replacements.size * 12)
        val tags = ArrayList<String>(replacements.size)
        var cursor = 0

        for (rep in replacements) {
            if (rep.start < cursor) continue
            sb.append(originalParagraph, cursor, rep.start)

            // 兼容原版 MultiTTS `Mul标注朗读纠正`：当开引号紧跟在普通汉字/数字后时补一个冒号
            if (rep.start > 0 && sb.isNotEmpty()) {
                val prevChar = sb[sb.length - 1]
                if (isWordCharNeedingColon(prevChar)) {
                    sb.append('：')
                }
            }

            if (rep.alreadyQuoted) {
                val slice = originalParagraph.substring(rep.start, rep.end)
                sb.append(slice[0])
                sb.append("<<").append(rep.roleTag).append(">>")
                sb.append(slice, 1, slice.length)
            } else {
                val inner = originalParagraph.substring(rep.start, rep.end)
                sb.append('“').append("<<").append(rep.roleTag).append(">>").append(inner).append('”')
            }
            tags.add(rep.roleTag)
            cursor = rep.end
        }
        if (cursor < originalParagraph.length) {
            sb.append(originalParagraph, cursor, originalParagraph.length)
        }

        return MarkupInjectionResult(
            annotatedText = sb.toString(),
            injectedCount = tags.size,
            injectedTags = tags
        )
    }

    /** 为混合路由模式下单条需要交由原版 MultiTTS 发声的角色对白包裹原生 `“<<角色名>>台词”` */
    fun wrapSingleUtterance(roleTag: String, utterance: String): String {
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return trimmed
        if (EXISTING_MARKUP_REGEX.containsMatchIn(trimmed)) return trimmed
        val safeTag = sanitizeTag(roleTag)
        if (safeTag.isEmpty()) return trimmed
        return if (trimmed.first() in OPEN_QUOTES && trimmed.length >= 2) {
            "${trimmed[0]}<<$safeTag>>${trimmed.substring(1)}"
        } else {
            "“<<$safeTag>>$trimmed”"
        }
    }

    fun resolveRoleTag(
        dec: AttributionDecision,
        roleRegistry: RoleRegistry?,
        bookGroup: String,
        settings: ProxySettings,
        context: String = ""
    ): String {
        if (dec.segment.type == SegmentType.SYSTEM || dec.speakerKey == SpecialRoles.SYSTEM_KEY) {
            return SpecialRoles.SYSTEM_NAME
        }
        if (dec.segment.type == SegmentType.NARRATION || dec.speakerKey == SpecialRoles.NARRATOR_KEY) {
            return ""
        }
        if (dec.speakerKey == SpecialRoles.PROTAGONIST_KEY) {
            val explicitHero = roleRegistry?.findExplicitBookRole(bookGroup, SpecialRoles.PROTAGONIST_NAME)
                ?: roleRegistry?.findExplicitBookRole(bookGroup, "主角")
            if (explicitHero != null) return sanitizeTag(explicitHero.name)
            return if (settings.fallbackDynamicRoleToGenericBucket) {
                mapGenderAgeToGenericBucket(Gender.MALE, AgeGroup.YOUTH)
            } else {
                SpecialRoles.PROTAGONIST_NAME
            }
        }
        if (dec.speakerKey == SpecialRoles.PASSERBY_KEY ||
            dec.speakerKey == SpecialRoles.UNKNOWN_MALE_KEY ||
            dec.speakerKey == SpecialRoles.UNKNOWN_FEMALE_KEY
        ) {
            val g = if (dec.speakerKey == SpecialRoles.UNKNOWN_FEMALE_KEY || dec.gender == Gender.FEMALE) {
                Gender.FEMALE
            } else {
                Gender.MALE
            }
            val age = roleRegistry?.inferAgeGroupForName(bookGroup, dec.speakerDisplayName, context) ?: AgeGroup.YOUTH
            return mapGenderAgeToGenericBucket(g, age)
        }

        val explicitRole = roleRegistry?.findExplicitBookRole(bookGroup, dec.speakerKey)
            ?: roleRegistry?.findExplicitBookRole(bookGroup, dec.speakerDisplayName)
        if (explicitRole != null) {
            return sanitizeTag(explicitRole.name)
        }

        // 书库未显式收录的临时动态龙套
        if (settings.fallbackDynamicRoleToGenericBucket) {
            val age = roleRegistry?.inferAgeGroupForName(bookGroup, dec.speakerDisplayName, context) ?: AgeGroup.YOUTH
            return mapGenderAgeToGenericBucket(dec.gender, age)
        }
        return sanitizeTag(dec.speakerDisplayName)
    }

    fun mapGenderAgeToGenericBucket(gender: Gender, ageGroup: AgeGroup): String {
        return when (gender) {
            Gender.FEMALE -> when (ageGroup) {
                AgeGroup.OLD -> "老年女"
                AgeGroup.MIDDLE -> "中年女"
                AgeGroup.CHILD -> "女童"
                AgeGroup.YOUTH, AgeGroup.UNKNOWN -> "青年女"
            }
            Gender.MALE, Gender.UNKNOWN -> when (ageGroup) {
                AgeGroup.OLD -> "老年男"
                AgeGroup.MIDDLE -> "中年男"
                AgeGroup.CHILD -> "男童"
                AgeGroup.YOUTH, AgeGroup.UNKNOWN -> "青年男"
            }
        }
    }

    private fun locateSpanInOriginal(
        original: String,
        rawStart: Int,
        rawEnd: Int,
        rawText: String,
        spokenText: String,
        minCursor: Int
    ): Pair<Int, Int>? {
        if (rawStart in minCursor..rawEnd && rawEnd <= original.length && rawEnd > rawStart) {
            val slice = original.substring(rawStart, rawEnd)
            val cleanSlice = slice.trim().trim(*OPEN_QUOTES.toCharArray()).trim(*CLOSE_QUOTES.toCharArray())
            val cleanRaw = rawText.trim().trim(*OPEN_QUOTES.toCharArray()).trim(*CLOSE_QUOTES.toCharArray())
            val cleanSpoken = spokenText.trim().trim(*OPEN_QUOTES.toCharArray()).trim(*CLOSE_QUOTES.toCharArray())
            if ((cleanRaw.isNotEmpty() && (slice.contains(cleanRaw) || cleanSlice == cleanRaw)) ||
                (cleanSpoken.isNotEmpty() && slice.contains(cleanSpoken))
            ) {
                return rawStart to rawEnd
            }
        }
        val candidates = listOf(rawText, spokenText).filter { it.isNotBlank() }
        for (c in candidates) {
            val idx = original.indexOf(c, startIndex = minCursor)
            if (idx >= 0) {
                return idx to (idx + c.length)
            }
            val stripped = c.trim(*OPEN_QUOTES.toCharArray()).trim(*CLOSE_QUOTES.toCharArray())
            if (stripped.isNotEmpty()) {
                val sIdx = original.indexOf(stripped, startIndex = minCursor)
                if (sIdx >= 0) {
                    return sIdx to (sIdx + stripped.length)
                }
            }
        }
        return if (rawStart in minCursor..rawEnd && rawEnd <= original.length && rawEnd > rawStart) {
            rawStart to rawEnd
        } else {
            null
        }
    }

    private fun sanitizeTag(raw: String): String {
        return raw.replace("<", "").replace(">", "").trim().take(28)
    }

    private fun isWordCharNeedingColon(ch: Char): Boolean {
        return ch in '\u4E00'..'\u9FFF' || ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z'
    }

    private fun overlaps(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int): Boolean {
        return aStart < bEnd && bStart < aEnd
    }
}
