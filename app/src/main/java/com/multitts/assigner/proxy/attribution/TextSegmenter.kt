package com.multitts.assigner.proxy.attribution

import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.UtteranceSegment

/**
 * 网文多结构切分器：
 *   1. 栈式双引号配对，严密隔离对话内部的嵌套单引号/转述（避免被转述人抢麦）；
 *   2. 识别系统提示/属性面板框体（【...】/[...]/含系统关键词的『...』）；
 *   3. 支持可选开关的段外心理独白（‘...’/（...））切分，自动过滤注释性短括号；
 *   4. 标记同段相邻无间隔的双引号组（adjacentGroupId），便于共享同段后置说话人。
 */
object TextSegmenter {

    private val SYSTEM_KEYWORDS = listOf(
        "叮", "系统", "提示", "警告", "任务", "奖励", "面板", "属性", "技能",
        "解锁", "获得", "经验", "等级", "倒计时", "通知", "公告", "扣除", "消耗",
        "宿主", "恭喜", "失败", "成功", "称号", "积分", "进度"
    )

    private val THOUGHT_EXCLUDE_EXACT = setOf(
        "笑", "哭", "汗", "晕", "咳", "叹", "点头", "摇头", "沉默", "略", "完", "待续", "注"
    )

    private val NON_THOUGHT_BRACKET = Regex("""^[\d\s\-./~:：年月日第章回卷节集psPS]+$""")

    fun segmentParagraph(
        paragraph: String,
        enableSystemVoice: Boolean = true,
        enableThoughtAttribution: Boolean = true,
        enableNestedQuoteIsolation: Boolean = true
    ): List<UtteranceSegment> {
        if (paragraph.isBlank()) return emptyList()

        val spans = ArrayList<RawSpan>()
        val n = paragraph.length
        var i = 0
        var groupCounter = 0

        while (i < n) {
            val ch = paragraph[i]

            // 1. 优先识别双引号对白（“...” / 「...」 / "..."）
            if (isDialogueOpenQuote(ch, paragraph, i)) {
                val closeChar = matchingDialogueClose(ch)
                val endIdx = findMatchingDialogueClose(paragraph, i + 1, ch, closeChar, enableNestedQuoteIsolation)
                if (endIdx > i) {
                    val inner = paragraph.substring(i + 1, endIdx)
                    if (inner.isNotBlank()) {
                        spans.add(RawSpan(SegmentType.DIALOGUE, inner, paragraph.substring(i, endIdx + 1), i, endIdx + 1))
                    }
                    i = endIdx + 1
                    continue
                } else {
                    // 兼容网文段首单边开引号（整段为延续台词）
                    val inner = paragraph.substring(i + 1)
                    if (inner.isNotBlank() && i <= 4) {
                        spans.add(RawSpan(SegmentType.DIALOGUE, inner, paragraph.substring(i), i, n))
                        i = n
                        continue
                    }
                }
            }

            // 2. 识别系统提示/面板框体（【...】 / [...] / 『...』）
            if (enableSystemVoice && (ch == '【' || ch == '[' || ch == '［' || ch == '『')) {
                val closeChar = when (ch) {
                    '【' -> '】'
                    '[' -> ']'
                    '［' -> '］'
                    else -> '』'
                }
                val endIdx = paragraph.indexOf(closeChar, i + 1)
                if (endIdx > i + 1) {
                    val inner = paragraph.substring(i + 1, endIdx)
                    val isStandalone = paragraph.substring(0, i).isBlank() && paragraph.substring(endIdx + 1).isBlank()
                    val hasSysCue = SYSTEM_KEYWORDS.any { inner.contains(it) }
                    if (ch == '『') {
                        // 『』在部分排版中可能既作引号又作系统框：含系统关键词视为 SYSTEM，否则视为 DIALOGUE
                        val type = if (hasSysCue) SegmentType.SYSTEM else SegmentType.DIALOGUE
                        spans.add(RawSpan(type, inner, paragraph.substring(i, endIdx + 1), i, endIdx + 1))
                        i = endIdx + 1
                        continue
                    } else if (hasSysCue || (isStandalone && inner.trim().length >= 3)) {
                        spans.add(RawSpan(SegmentType.SYSTEM, inner, paragraph.substring(i, endIdx + 1), i, endIdx + 1))
                        i = endIdx + 1
                        continue
                    }
                }
            }

            // 3. 识别段外心理独白（‘...’ 或 （...）/ (...)）
            if (enableThoughtAttribution && (ch == '‘' || ch == '（' || ch == '(')) {
                val closeChar = when (ch) {
                    '‘' -> '’'
                    '（' -> '）'
                    else -> ')'
                }
                val endIdx = paragraph.indexOf(closeChar, i + 1)
                if (endIdx > i + 1) {
                    val inner = paragraph.substring(i + 1, endIdx).trim()
                    if (isLikelyThought(ch, inner, paragraph, i, endIdx)) {
                        spans.add(RawSpan(SegmentType.THOUGHT, inner, paragraph.substring(i, endIdx + 1), i, endIdx + 1))
                        i = endIdx + 1
                        continue
                    }
                }
            }

            i++
        }

        // 将中间的旁白切片补全为有序列表，并标注同段相邻对白组 ID
        val result = ArrayList<UtteranceSegment>(spans.size * 2 + 1)
        var cursor = 0
        var lastDialogueSegIndex = -1
        var currentAdjacentGroup = -1

        for (sp in spans) {
            if (sp.start > cursor) {
                val nar = paragraph.substring(cursor, sp.start)
                if (nar.isNotBlank()) {
                    result.add(
                        UtteranceSegment(
                            indexInParagraph = result.size,
                            type = SegmentType.NARRATION,
                            text = nar.trim(),
                            rawText = nar,
                            startOffset = cursor,
                            endOffset = sp.start
                        )
                    )
                    lastDialogueSegIndex = -1
                }
            }

            var adjGroup = -1
            if (sp.type == SegmentType.DIALOGUE) {
                if (lastDialogueSegIndex >= 0) {
                    val prev = result[lastDialogueSegIndex]
                    if (paragraph.substring(prev.endOffset, sp.start).isBlank()) {
                        if (prev.adjacentGroupId >= 0) {
                            adjGroup = prev.adjacentGroupId
                        } else {
                            groupCounter++
                            adjGroup = groupCounter
                            result[lastDialogueSegIndex] = prev.copy(adjacentGroupId = adjGroup)
                        }
                    }
                }
            } else {
                lastDialogueSegIndex = -1
            }

            result.add(
                UtteranceSegment(
                    indexInParagraph = result.size,
                    type = sp.type,
                    text = sp.text.trim(),
                    rawText = sp.rawText,
                    startOffset = sp.start,
                    endOffset = sp.end,
                    adjacentGroupId = adjGroup
                )
            )
            if (sp.type == SegmentType.DIALOGUE) {
                lastDialogueSegIndex = result.lastIndex
            }
            cursor = sp.end
        }

        if (cursor < n) {
            val tail = paragraph.substring(cursor)
            if (tail.isNotBlank()) {
                result.add(
                    UtteranceSegment(
                        indexInParagraph = result.size,
                        type = SegmentType.NARRATION,
                        text = tail.trim(),
                        rawText = tail,
                        startOffset = cursor,
                        endOffset = n
                    )
                )
            }
        }
        return result
    }

    private fun isDialogueOpenQuote(ch: Char, text: String, idx: Int): Boolean {
        return when (ch) {
            '“', '「' -> true
            '"' -> {
                // 仅当后续存在匹配的闭合 '"' 且不是英文单词内部撇号时视为开引号
                val next = text.indexOf('"', idx + 1)
                next > idx + 1
            }
            else -> false
        }
    }

    private fun matchingDialogueClose(open: Char): Char = when (open) {
        '“' -> '”'
        '「' -> '」'
        else -> '"'
    }

    private fun findMatchingDialogueClose(
        text: String,
        startPos: Int,
        openChar: Char,
        closeChar: Char,
        isolateNested: Boolean
    ): Int {
        var depth = 1
        var singleDepth = 0
        var i = startPos
        while (i < text.length) {
            val c = text[i]
            if (isolateNested) {
                if (c == '‘') {
                    singleDepth++
                } else if (c == '’' && singleDepth > 0) {
                    singleDepth--
                }
            }
            if (c == openChar && openChar != '"') {
                depth++
            } else if (c == closeChar) {
                if (openChar == '"' || singleDepth == 0 || depth == 1) {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    private fun isLikelyThought(
        openChar: Char,
        inner: String,
        fullParagraph: String,
        start: Int,
        end: Int
    ): Boolean {
        if (inner.length < 3) return false
        if (inner in THOUGHT_EXCLUDE_EXACT) return false
        if (NON_THOUGHT_BRACKET.matches(inner)) return false
        if (openChar == '‘') return true
        // 括号场景过滤典型注释：如 "注：..."、"PS：..."、纯英文字母注解
        if (inner.startsWith("注") || inner.startsWith("译") || inner.startsWith("ps", ignoreCase = true)) {
            return false
        }
        if (inner.all { it in 'a'..'z' || it in 'A'..'Z' || it == ' ' }) return false
        // 避免把紧接人名后的头衔/别名注解拆成独白，如 "周正（鬼婴）"
        if (inner.length <= 4 && start > 0 && fullParagraph[start - 1] in '\u4e00'..'\u9fa5') {
            return false
        }
        return inner.length >= 4 || inner.any { it == '？' || it == '！' || it == '…' || it == '。' }
    }

    private data class RawSpan(
        val type: SegmentType,
        val text: String,
        val rawText: String,
        val start: Int,
        val end: Int
    )
}
