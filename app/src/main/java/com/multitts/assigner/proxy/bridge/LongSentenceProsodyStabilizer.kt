package com.multitts.assigner.proxy.bridge

import com.multitts.assigner.proxy.compat.ProxySettings
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 离线神经 TTS 长句防变调（韵律稳定）拆片器（纯 Kotlin 无 Android 依赖）：
 *   1. 针对 BDeTTS / 字节 / VITS 等离线神经语音模型在超长连串逗号句（>45 字无句号）中段逗号前出现
 *      尾音陡升、拉长变形、破音的问题，在送入下游 MultiTTS 前做最少次数的均衡切分；
 *   2. 短句（<= 阈值）绝不触碰，保持原句连贯；
 *   3. 优先在天然句界（。！？；）切分；对单句超长连串逗号句采用“均衡中点切分”，并将非末片切分处的
 *      逗号/顿号/冒号改为句号「。」送入引擎平稳收尾，标记 convertedFromComma=true 以便拼接时裁剪
 *      多余尾部静音、保留约 120~140ms 的自然逗号停顿感。
 */
object LongSentenceProsodyStabilizer {

    const val DEFAULT_THRESHOLD_CHARS = 45
    const val MIN_THRESHOLD_CHARS = 20
    const val MAX_THRESHOLD_CHARS = 120
    private const val MIN_CHUNK_CONTENT_CHARS = 6
    const val COMMA_SPLIT_GAP_MS = 75
    const val SENTENCE_SPLIT_GAP_MS = 40

    private val SENTENCE_END_CHARS = setOf('。', '！', '？', '!', '?', '；', ';')
    private val CLOSING_WRAP_CHARS = setOf('”', '’', '」', '』', '）', ')', '】', ']', '"', '\'')
    private val PRIMARY_CLAUSE_BREAK_CHARS = setOf('，', ',', '：', ':')
    private val SECONDARY_CLAUSE_BREAK_CHARS = setOf('、')
    private val ROLE_MARKUP_REGEX = Regex("""<<[^<>\r\n]{1,32}>>""")

    data class SpeechSubChunk(
        val text: String,
        /** 是否由逗号/冒号/顿号切分并将片尾改成了句号「。」 */
        val convertedFromComma: Boolean = false,
        /** 与下一片衔接的推荐静音停顿（末片恒为 0） */
        val pauseAfterMs: Int = 0
    )

    fun needsSplit(text: String, settings: ProxySettings): Boolean {
        if (!settings.enableLongSentenceProsodyProtection || settings.longSentenceSplitThreshold <= 0) {
            return false
        }
        return splitForOfflineTts(
            text = text,
            enabled = true,
            thresholdChars = settings.longSentenceSplitThreshold
        ).size > 1
    }

    /**
     * 将单段人声文本按韵律保护阈值拆分为一个或多个安全子片。
     */
    fun splitForOfflineTts(
        text: String,
        enabled: Boolean,
        thresholdChars: Int = DEFAULT_THRESHOLD_CHARS
    ): List<SpeechSubChunk> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (!enabled || thresholdChars <= 0) {
            return listOf(SpeechSubChunk(text = trimmed))
        }
        // 包含原生 <<角色名>> 多角色整段标注时不硬拆，避免破坏标签结构
        if (ROLE_MARKUP_REGEX.containsMatchIn(trimmed)) {
            return listOf(SpeechSubChunk(text = trimmed))
        }

        val safeThreshold = thresholdChars.coerceIn(MIN_THRESHOLD_CHARS, MAX_THRESHOLD_CHARS)
        if (trimmed.length <= safeThreshold) {
            return listOf(SpeechSubChunk(text = trimmed))
        }

        // 第一步：按天然句末标点（。！？；以及省略号 ……）拆为天然整句，再尽量将短整句合并在阈值内
        val naturalSentences = splitByNaturalSentenceEnds(trimmed)
        val mergedNatural = mergeShortNaturalSentences(naturalSentences, safeThreshold)

        // 第二步：对仍然超过阈值的超长连串逗号句执行均衡中点切分
        val rawChunks = ArrayList<Pair<String, Boolean>>(mergedNatural.size + 2)
        for (sentence in mergedNatural) {
            if (sentence.length <= safeThreshold) {
                rawChunks.add(sentence to false)
            } else {
                rawChunks.addAll(splitLongClauseBalanced(sentence, safeThreshold))
            }
        }

        if (rawChunks.size <= 1) {
            return listOf(SpeechSubChunk(text = trimmed))
        }

        return rawChunks.mapIndexed { idx, (chunkText, fromComma) ->
            val isLast = idx == rawChunks.lastIndex
            SpeechSubChunk(
                text = chunkText,
                convertedFromComma = fromComma && !isLast,
                pauseAfterMs = when {
                    isLast -> 0
                    fromComma -> COMMA_SPLIT_GAP_MS
                    else -> SENTENCE_SPLIT_GAP_MS
                }
            )
        }
    }

    private fun splitByNaturalSentenceEnds(text: String): List<String> {
        val out = ArrayList<String>()
        val n = text.length
        var start = 0
        var i = 0
        while (i < n) {
            val ch = text[i]
            val isEllipsis = (ch == '…' && i + 1 < n && text[i + 1] == '…') ||
                (ch == '.' && i + 2 < n && text[i + 1] == '.' && text[i + 2] == '.')
            if (ch in SENTENCE_END_CHARS || isEllipsis) {
                var end = i + 1
                // 吞并连续同类句末标点（如 ？！、……、...）与紧随的闭合引号/括号
                while (end < n && (text[end] in SENTENCE_END_CHARS || text[end] == '…' || (isEllipsis && text[end] == '.'))) {
                    end++
                }
                while (end < n && text[end] in CLOSING_WRAP_CHARS) {
                    end++
                }
                val part = text.substring(start, end).trim()
                if (part.isNotEmpty()) out.add(part)
                start = end
                i = end
                continue
            }
            i++
        }
        if (start < n) {
            val tail = text.substring(start).trim()
            if (tail.isNotEmpty()) out.add(tail)
        }
        return if (out.isEmpty()) listOf(text) else out
    }

    private fun mergeShortNaturalSentences(sentences: List<String>, threshold: Int): List<String> {
        if (sentences.size <= 1) return sentences
        val out = ArrayList<String>(sentences.size)
        val buf = StringBuilder()
        for (s in sentences) {
            if (buf.isEmpty()) {
                buf.append(s)
            } else if (buf.length + s.length <= threshold) {
                buf.append(s)
            } else {
                out.add(buf.toString())
                buf.setLength(0)
                buf.append(s)
            }
        }
        if (buf.isNotEmpty()) {
            val tail = buf.toString()
            // 避免末片是极短 2~4 字碎尾：若并入前一片后仅轻微超出阈值（<= +8 字），优先并入
            if (out.isNotEmpty() && countContentChars(tail) < MIN_CHUNK_CONTENT_CHARS &&
                out.last().length + tail.length <= threshold + 8
            ) {
                out[out.lastIndex] = out.last() + tail
            } else {
                out.add(tail)
            }
        }
        return out
    }

    /**
     * 对单个超长连串逗号句做最少次数且最均衡的逗号切分，
     * 并在切分逗号处把片尾逗号替换为句号「。」以稳定离线神经 TTS 尾音。
     */
    private fun splitLongClauseBalanced(clause: String, threshold: Int): List<Pair<String, Boolean>> {
        val primaryBreaks = collectBreakEndIndices(clause, PRIMARY_CLAUSE_BREAK_CHARS)
        val allBreaks = if (primaryBreaks.isNotEmpty()) {
            primaryBreaks
        } else {
            collectBreakEndIndices(clause, SECONDARY_CLAUSE_BREAK_CHARS)
        }
        if (allBreaks.isEmpty()) {
            return listOf(clause to false)
        }

        val totalLen = clause.length
        val targetParts = ceil(totalLen.toDouble() / threshold.toDouble()).toInt().coerceAtLeast(2)
        val result = ArrayList<Pair<String, Boolean>>(targetParts + 1)

        var cursor = 0
        var remainingParts = targetParts
        while (cursor < totalLen) {
            val remainingLen = totalLen - cursor
            if (remainingLen <= threshold) {
                val tail = clause.substring(cursor).trim()
                if (tail.isNotEmpty()) result.add(tail to false)
                break
            }

            // 重新估算剩余文本最少需要的分片数，确保均衡
            val minNeededParts = ceil(remainingLen.toDouble() / threshold.toDouble()).toInt().coerceAtLeast(2)
            remainingParts = maxOf(remainingParts, minNeededParts)
            val idealEnd = cursor + (remainingLen.toDouble() / remainingParts.toDouble()).toInt()

            val candidates = allBreaks.filter { breakEnd ->
                breakEnd > cursor && breakEnd < totalLen &&
                    countContentChars(clause.substring(cursor, breakEnd)) >= MIN_CHUNK_CONTENT_CHARS &&
                    countContentChars(clause.substring(breakEnd)) >= MIN_CHUNK_CONTENT_CHARS
            }

            if (candidates.isEmpty()) {
                val tail = clause.substring(cursor).trim()
                if (tail.isNotEmpty()) result.add(tail to false)
                break
            }

            // 优先从满足「当前片 <= threshold」且「若只剩最后 2 片则右片也 <= threshold」的候选中选离中点最近的
            val maxAllowedEnd = cursor + threshold
            val withinThreshold = candidates.filter { it <= maxAllowedEnd }
            val bothSidesSafe = if (remainingParts == 2) {
                withinThreshold.filter { (totalLen - it) <= threshold }
            } else {
                emptyList()
            }

            val chosenPool = when {
                bothSidesSafe.isNotEmpty() -> bothSidesSafe
                withinThreshold.isNotEmpty() -> withinThreshold
                else -> candidates
            }
            val chosenEnd = chosenPool.minByOrNull { abs(it - idealEnd) } ?: break

            val rawPiece = clause.substring(cursor, chosenEnd).trim()
            val stabilized = replaceTrailingClausePunctWithPeriod(rawPiece)
            result.add(stabilized to true)

            cursor = chosenEnd
            remainingParts = (remainingParts - 1).coerceAtLeast(1)
        }

        return if (result.isEmpty()) listOf(clause to false) else result
    }

    private fun collectBreakEndIndices(text: String, breakChars: Set<Char>): List<Int> {
        val list = ArrayList<Int>()
        val n = text.length
        var i = 0
        while (i < n) {
            if (text[i] in breakChars) {
                var end = i + 1
                while (end < n && text[end] in CLOSING_WRAP_CHARS) {
                    end++
                }
                list.add(end)
                i = end
                continue
            }
            i++
        }
        return list
    }

    private fun replaceTrailingClausePunctWithPeriod(piece: String): String {
        if (piece.isEmpty()) return piece
        // 保留末尾可能紧跟的闭合引号/括号，只把紧挨其前的逗号/冒号/顿号换为句号「。」
        var idx = piece.lastIndex
        while (idx >= 0 && piece[idx] in CLOSING_WRAP_CHARS) {
            idx--
        }
        if (idx >= 0 && (piece[idx] in PRIMARY_CLAUSE_BREAK_CHARS || piece[idx] in SECONDARY_CLAUSE_BREAK_CHARS)) {
            return piece.substring(0, idx) + '。' + piece.substring(idx + 1)
        }
        return piece
    }

    private fun countContentChars(s: String): Int {
        var count = 0
        for (c in s) {
            if (c in '\u4E00'..'\u9FFF' || c.isLetterOrDigit()) count++
        }
        return count
    }
}
