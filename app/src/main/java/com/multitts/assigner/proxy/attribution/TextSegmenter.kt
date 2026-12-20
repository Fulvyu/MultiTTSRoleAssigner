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
    private val SOUND_CUE_INNER = Regex("""^[^()\r\n]{1,18}(?:音效|单元)$""")
    private val THOUGHT_CONTEXT_VERBS = listOf("想", "暗道", "心道", "心想", "暗忖", "琢磨", "默念", "心里", "心中", "脑海", "自忖")
    private val UNQUOTED_THOUGHT_INTRO_REGEX = Regex(
        """^(.{0,26}?(?:心中暗道|心中暗想|心里暗想|心里想着|心里琢磨|心中琢磨|心中一沉|心里一沉|心中一动|心想|暗想|暗道|暗忖|自忖|思忖|心道|心里嘀咕|脑海里闪过|不由得想|不由得心想)[^：:，,。]{0,6}[：:，,。])(.{4,})$"""
    )
    private val SPEECH_CUE_VERBS = listOf("：", ":", "说", "道", "问", "喊", "叫", "骂", "笑", "答", "低声", "冷笑", "开口", "轻声", "怒道", "叹", "嘀咕", "念叨")

    fun segmentParagraph(
        paragraph: String,
        enableSystemVoice: Boolean = true,
        enableThoughtAttribution: Boolean = true,
        enableNestedQuoteIsolation: Boolean = true,
        enableProsodyProtection: Boolean = true
    ): List<UtteranceSegment> {
        if (paragraph.isBlank()) return emptyList()

        val spans = ArrayList<RawSpan>()
        val n = paragraph.length
        var i = 0
        var groupCounter = 0

        while (i < n) {
            val ch = paragraph[i]

            // 0. 优先识别 Audios 音效咒语标识，例如 (古门开音效) / (咳单元)
            if (ch == '(') {
                val closeParen = paragraph.indexOf(')', i + 1)
                if (closeParen > i + 2 && closeParen - i <= 22) {
                    val innerCue = paragraph.substring(i + 1, closeParen)
                    if (SOUND_CUE_INNER.matches(innerCue)) {
                        val rawCue = paragraph.substring(i, closeParen + 1)
                        spans.add(RawSpan(SegmentType.SOUND_EFFECT, rawCue, rawCue, i, closeParen + 1))
                        i = closeParen + 1
                        continue
                    }
                }
            }

            // 1. 优先识别双引号对白（“...” / 「...」 / "..."）
            if (isDialogueOpenQuote(ch, paragraph, i)) {
                val closeChar = matchingDialogueClose(ch)
                val endIdx = findMatchingDialogueClose(paragraph, i + 1, ch, closeChar, enableNestedQuoteIsolation)
                if (endIdx > i) {
                    val inner = paragraph.substring(i + 1, endIdx)
                    if (enableProsodyProtection && isNonDialogueShortOrOnomatopoeiaQuote(inner, paragraph, i, endIdx)) {
                        // 行中短词强调（如一个“摄像头”正对着）不切分成独立对白，防止断句异常
                        i++
                        continue
                    }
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
                    if (isLikelyThought(ch, inner, paragraph, i, endIdx, enableProsodyProtection)) {
                        spans.add(RawSpan(SegmentType.THOUGHT, inner, paragraph.substring(i, endIdx + 1), i, endIdx + 1))
                        i = endIdx + 1
                        continue
                    }
                }
            }

            i++
        }

        // 若整段无引号/括号，但包含明确的“心理引导词 + 标点 + 内心想法”结构（如：杨间心中暗道，这东西绝不能碰。）
        if (enableThoughtAttribution && spans.isEmpty()) {
            val m = UNQUOTED_THOUGHT_INTRO_REGEX.find(paragraph.trim())
            if (m != null) {
                val lead = m.groupValues[1]
                val thoughtBody = m.groupValues[2].trim()
                if (thoughtBody.length >= 4 && !thoughtBody.startsWith("“") && !thoughtBody.startsWith("「")) {
                    val leadStart = paragraph.indexOf(lead).coerceAtLeast(0)
                    val bodyStart = paragraph.indexOf(thoughtBody, leadStart + lead.length)
                    if (bodyStart > leadStart) {
                        spans.add(
                            RawSpan(
                                type = SegmentType.THOUGHT,
                                text = thoughtBody,
                                rawText = paragraph.substring(bodyStart),
                                start = bodyStart,
                                end = paragraph.length
                            )
                        )
                    }
                }
            }
        }

        // 将中间的旁白切片补全为有序列表，并标注同段相邻对白组 ID
        val rawMerged = ArrayList<UtteranceSegment>(spans.size * 2 + 1)
        var cursor = 0
        var lastDialogueSegIndex = -1

        for (sp in spans) {
            if (sp.start > cursor) {
                val nar = paragraph.substring(cursor, sp.start)
                if (nar.isNotBlank()) {
                    rawMerged.add(
                        UtteranceSegment(
                            indexInParagraph = rawMerged.size,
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
                    val prev = rawMerged[lastDialogueSegIndex]
                    if (paragraph.substring(prev.endOffset, sp.start).isBlank()) {
                        if (prev.adjacentGroupId >= 0) {
                            adjGroup = prev.adjacentGroupId
                        } else {
                            groupCounter++
                            adjGroup = groupCounter
                            rawMerged[lastDialogueSegIndex] = prev.copy(adjacentGroupId = adjGroup)
                        }
                    }
                }
            } else if (sp.type != SegmentType.SOUND_EFFECT) {
                lastDialogueSegIndex = -1
            }

            rawMerged.add(
                UtteranceSegment(
                    indexInParagraph = rawMerged.size,
                    type = sp.type,
                    text = sp.text.trim(),
                    rawText = sp.rawText,
                    startOffset = sp.start,
                    endOffset = sp.end,
                    adjacentGroupId = adjGroup
                )
            )
            if (sp.type == SegmentType.DIALOGUE) {
                lastDialogueSegIndex = rawMerged.lastIndex
            }
            cursor = sp.end
        }

        if (cursor < n) {
            val tail = paragraph.substring(cursor)
            if (tail.isNotBlank()) {
                rawMerged.add(
                    UtteranceSegment(
                        indexInParagraph = rawMerged.size,
                        type = SegmentType.NARRATION,
                        text = tail.trim(),
                        rawText = tail,
                        startOffset = cursor,
                        endOffset = n
                    )
                )
            }
        }

        // 若对话/旁白/独白内部残留了音效咒语（如嵌套在对话里的拟声单元），将其二次拆出为独立 SOUND_EFFECT
        val finalOut = ArrayList<UtteranceSegment>(rawMerged.size + 2)
        for (seg in rawMerged) {
            if (seg.type == SegmentType.SOUND_EFFECT || !seg.text.contains("音效)") && !seg.text.contains("单元)")) {
                finalOut.add(seg.copy(indexInParagraph = finalOut.size))
                continue
            }
            splitEmbeddedSoundCues(seg, finalOut)
        }
        return finalOut
    }

    private fun splitEmbeddedSoundCues(seg: UtteranceSegment, out: MutableList<UtteranceSegment>) {
        val text = seg.text
        var pos = 0
        var i = 0
        while (i < text.length) {
            if (text[i] == '(') {
                val close = text.indexOf(')', i + 1)
                if (close > i + 2 && close - i <= 22) {
                    val inner = text.substring(i + 1, close)
                    if (SOUND_CUE_INNER.matches(inner)) {
                        if (i > pos) {
                            val before = text.substring(pos, i).trim()
                            if (before.isNotEmpty()) {
                                out.add(seg.copy(indexInParagraph = out.size, text = before, adjacentGroupId = seg.adjacentGroupId))
                            }
                        }
                        val cue = text.substring(i, close + 1)
                        out.add(
                            UtteranceSegment(
                                indexInParagraph = out.size,
                                type = SegmentType.SOUND_EFFECT,
                                text = cue,
                                rawText = cue,
                                startOffset = seg.startOffset + i,
                                endOffset = seg.startOffset + close + 1
                            )
                        )
                        pos = close + 1
                        i = close + 1
                        continue
                    }
                }
            }
            i++
        }
        if (pos < text.length) {
            val tail = text.substring(pos).trim()
            if (tail.isNotEmpty()) {
                out.add(seg.copy(indexInParagraph = out.size, text = tail, adjacentGroupId = seg.adjacentGroupId))
            }
        }
    }

    private fun isNonDialogueShortOrOnomatopoeiaQuote(
        inner: String,
        fullParagraph: String,
        openIdx: Int,
        closeIdx: Int
    ): Boolean {
        val trimmed = inner.trim()
        if (trimmed.isEmpty()) return true
        // 1. 位于段首（前面仅空白）永远按正常对话切分（包含 "......" 等无语沉默对白）
        if (fullParagraph.substring(0, openIdx).isBlank()) return false
        // 2. 引号内含句子/省略标点则属于正常对话或语气表现
        val hasSentencePunct = trimmed.any { it in charArrayOf('。', '！', '？', '!', '?', '…', '，', ',', '.', '；', ';') }
        if (hasSentencePunct || trimmed.length > 6) return false
        // 3. 引号前后若有说话提示词，则属于对话（例如 他说“好”）
        val beforeWindow = fullParagraph.substring(maxOf(0, openIdx - 8), openIdx)
        if (SPEECH_CUE_VERBS.any { beforeWindow.contains(it) }) return false
        val afterWindow = fullParagraph.substring(minOf(fullParagraph.length, closeIdx + 1), minOf(fullParagraph.length, closeIdx + 7))
        if (SPEECH_CUE_VERBS.any { afterWindow.contains(it) }) return false
        // 4. 引号前紧接普通叙事汉字（非标点、非空白）的纯短词属于句中强调词（例如 一个“摄像头”正对着）
        val prevCh = fullParagraph[openIdx - 1]
        return prevCh in '\u4E00'..'\u9FFF' || prevCh.isLetterOrDigit()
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
        end: Int,
        enableProsodyProtection: Boolean
    ): Boolean {
        if (inner.length < 3) return false
        if (inner in THOUGHT_EXCLUDE_EXACT) return false
        if (NON_THOUGHT_BRACKET.matches(inner)) return false
        if (openChar == '‘') {
            if (!enableProsodyProtection) return true
            // 收紧单引号心理独白识别，防止 ‘摄像头’/‘扫描仪’/‘真香’ 等强调短词被拆成心理独白
            val hasPunct = inner.any { it in charArrayOf('？', '！', '。', '…', '，', '?', '!') }
            val beforeCtx = fullParagraph.substring(maxOf(0, start - 8), start)
            val hasThoughtVerb = THOUGHT_CONTEXT_VERBS.any { beforeCtx.contains(it) }
            return hasPunct || inner.length >= 7 || hasThoughtVerb
        }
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
