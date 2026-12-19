package com.multitts.assigner.engine

import com.multitts.assigner.data.model.RoleCandidate
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.ScanProgress
import java.io.File

/**
 * 对话与人物统计扫描器（v2.0 深度学习协同版）：
 *   1. 放宽中文小说对话前后窗口提取，不再因缺少传统“说道/问道”而漏检说话人。
 *   2. 优先调用 12 层 BERT-base ONNX 模型进行批量上下文推理（保留完整语义以杜绝“杨间冷哼→杨间冷”吞字）；未注入时回退轻量统计引擎。
 *   3. 支持三种扫描范围模式，并支持随时优雅停止、立即保留已扫出的角色与配音。
 */
class DialogueScanner(
    private val model: NerModelData,
    private val bertNer: OnnxBertNer? = null
) {

    private val fastNer = FastChineseNer(model)
    private val inferer = ProfileInferer(model)

    private val speechVerbsBefore = model.speechVerbsBefore
    private val speechVerbsAfter = model.speechVerbsAfter
    private val listenerPreps = model.listenerPrepositions

    private data class QuoteSpan(
        val openIdx: Int,
        val closeIdx: Int
    )

    private data class DialogueSlot(
        val beforeWindow: String,
        val afterWindow: String,
        val charOffset: Long
    )

    private data class NonDialogueMentionStats(
        var count: Int = 0,
        val contexts: MutableList<String> = ArrayList(3),
        var firstPos: Long = -1L,
        var lastPos: Long = -1L
    ) {
        fun recordPos(pos: Long) {
            if (pos < 0L) return
            if (firstPos < 0L || pos < firstPos) firstPos = pos
            if (lastPos < 0L || pos > lastPos) lastPos = pos
        }
    }

    private data class SpeakerAttribution(
        val name: String,
        val confidence: Double,
        val fromBefore: Boolean
    )

    fun scanParagraphs(
        paragraphs: List<String>,
        scanMode: ScanMode = ScanMode.DIALOGUE_WINDOW,
        threadCount: Int = 1,
        isCancelled: () -> Boolean = { false },
        onProgress: ((ScanProgress) -> Unit)? = null
    ): List<RoleCandidate> {
        return runPipeline(
            scanMode = scanMode,
            threadCount = threadCount,
            isCancelled = isCancelled,
            onProgress = onProgress
        ) { consumer ->
            paragraphs.forEach(consumer)
        }
    }

    fun scanParagraphFile(
        tempParagraphFile: File,
        totalParagraphs: Int,
        scanMode: ScanMode = ScanMode.DIALOGUE_WINDOW,
        threadCount: Int = 1,
        isCancelled: () -> Boolean = { false },
        onProgress: ((ScanProgress) -> Unit)? = null
    ): List<RoleCandidate> {
        return runPipeline(
            scanMode = scanMode,
            threadCount = threadCount,
            isCancelled = isCancelled,
            onProgress = onProgress
        ) { consumer ->
            tempParagraphFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach(consumer)
            }
        }
    }

    private fun runPipeline(
        scanMode: ScanMode,
        threadCount: Int,
        isCancelled: () -> Boolean,
        onProgress: ((ScanProgress) -> Unit)?,
        streamParagraphs: ((String) -> Unit) -> Unit
    ): List<RoleCandidate> {
        // 降低扫描线程优先级，避免后台全书扫描抢占前台应用 CPU 导致卡顿
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        }

        val safeThreads = threadCount.coerceIn(1, 4)
        val throttleMs = if (bertNer != null) {
            when (safeThreads) {
                1 -> 35L
                2 -> 18L
                else -> 6L
            }
        } else 0L

        onProgress?.invoke(
            ScanProgress(
                stage = "提取小说对话窗口",
                progress = 0.05f,
                detail = "正在分析段落结构...",
                discoveredRoles = 0,
                canStopEarly = false
            )
        )

        val slots = ArrayList<DialogueSlot>(1024)
        val extraFullTextParagraphs = ArrayList<Pair<String, Long>>()
        val maxExtraFullTextParagraphs = 6000
        var charBudget = 0L
        val fastSampleLimit = 150_000L

        streamParagraphs { para ->
            if (scanMode == ScanMode.FAST_SAMPLE && charBudget >= fastSampleLimit) return@streamParagraphs
            val paraStart = charBudget
            charBudget += para.length
            if (para.length < 3) return@streamParagraphs

            val quotes = findQuotesInParagraph(para)
            if (quotes.isNotEmpty()) {
                for (qIdx in quotes.indices) {
                    val q = quotes[qIdx]
                    val prevBoundary = if (qIdx > 0) quotes[qIdx - 1].closeIdx + 1 else 0
                    val nextBoundary = if (qIdx + 1 < quotes.size) quotes[qIdx + 1].openIdx else para.length

                    val rawBefore = para.substring(maxOf(prevBoundary, q.openIdx - 55), q.openIdx)
                    val rawAfter = para.substring(q.closeIdx + 1, minOf(nextBoundary, q.closeIdx + 1 + 45))

                    val beforeW = trimToLastSentence(rawBefore).trim()
                    val afterW = trimToFirstSentence(rawAfter).trim()
                    if (beforeW.length >= 2 || afterW.length >= 2) {
                        slots.add(DialogueSlot(beforeW, afterW, charOffset = paraStart + q.openIdx))
                    }
                }
            } else if (scanMode == ScanMode.FULL_TEXT && para.length >= 8 && extraFullTextParagraphs.size < maxExtraFullTextParagraphs) {
                // 限制长书非对话段缓存上限，避免百万字小说后台扫描占用过高内存
                extraFullTextParagraphs.add(para.take(260) to paraStart)
            }
        }

        // 收集去重后的待推理窗口（保持出现顺序，便于边跑边汇总、随时中断保留）
        val uniqueWindows = LinkedHashSet<String>(slots.size)
        for (slot in slots) {
            if (slot.beforeWindow.length >= 2) uniqueWindows.add(slot.beforeWindow)
            if (slot.afterWindow.length >= 2) uniqueWindows.add(slot.afterWindow)
        }
        val windowList = uniqueWindows.toList()
        val windowEntities = HashMap<String, List<NerEntity>>(windowList.size)

        // 批量推理所有对话窗口（支持协作式中断保留已算完结果，按线程档位控制批大小与让出间隔）
        val totalWin = windowList.size.coerceAtLeast(1)
        val batchSize = if (bertNer != null) {
            when (safeThreads) {
                1 -> 4
                2 -> 6
                else -> 10
            }
        } else 64
        var processedWin = 0
        val previewRoles = HashSet<String>()

        var offset = 0
        while (offset < windowList.size && !isCancelled()) {
            val end = minOf(windowList.size, offset + batchSize)
            val batch = windowList.subList(offset, end)
            val batchRes = if (bertNer != null) {
                bertNer.extractBatch(batch, batchSize = batchSize, maxSeqLen = 128)
            } else {
                batch.map { extractWithFastFallback(it) }
            }

            for (k in batch.indices) {
                val ents = batchRes[k]
                windowEntities[batch[k]] = ents
                ents.forEach { previewRoles.add(it.name) }
            }
            processedWin = end
            offset = end

            onProgress?.invoke(
                ScanProgress(
                    stage = if (bertNer != null) "12层深度学习识别人物" else "轻量引擎识别人物",
                    progress = 0.08f + 0.62f * (processedWin.toFloat() / totalWin),
                    detail = "已分析窗口 $processedWin / ${windowList.size}（候选 ${previewRoles.size}）",
                    discoveredRoles = previewRoles.size,
                    canStopEarly = true
                )
            )
            if (throttleMs > 0L && offset < windowList.size && !isCancelled()) {
                try {
                    Thread.sleep(throttleMs)
                } catch (_: InterruptedException) {
                }
            }
        }

        // 对已完成推理的对话槽位归因说话人
        val statsMap = LinkedHashMap<String, GlobalNameCleaner.CleanableStats>()
        val unresolvedSlots = ArrayList<DialogueSlot>()

        for (slot in slots) {
            val beforeEnts = windowEntities[slot.beforeWindow]
            val afterEnts = windowEntities[slot.afterWindow]
            if (beforeEnts == null && afterEnts == null) continue

            val beforeAttr = if (beforeEnts != null) {
                attributeBefore(slot.beforeWindow, beforeEnts)
            } else null
            val afterAttr = if (afterEnts != null) {
                attributeAfter(slot.afterWindow, afterEnts)
            } else null

            val chosen = when {
                beforeAttr != null && afterAttr != null -> {
                    if (beforeAttr.confidence >= afterAttr.confidence) beforeAttr else afterAttr
                }
                beforeAttr != null -> beforeAttr
                afterAttr != null -> afterAttr
                else -> null
            }

            if (chosen != null) {
                val st = statsMap.getOrPut(chosen.name) {
                    GlobalNameCleaner.CleanableStats(chosen.name, 0, 0, ArrayList(6))
                }
                st.dialogueCount += 1
                st.recordPos(slot.charOffset)
                val ctx = if (chosen.fromBefore) slot.beforeWindow else slot.afterWindow
                addContext(st.contexts, ctx)
            } else {
                unresolvedSlots.add(slot)
            }
        }

        // 阶段 2B：使用本书记名录中已确认的高置信角色，回溯补全单句动作/神态导致 BERT 漏标的对白槽位
        if (unresolvedSlots.isNotEmpty() && statsMap.isNotEmpty()) {
            val confirmedByFirstChar = HashMap<Char, MutableList<String>>()
            for (name in statsMap.keys) {
                if (name.length >= 2) {
                    confirmedByFirstChar.getOrPut(name[0]) { ArrayList() }.add(name)
                }
            }
            for (list in confirmedByFirstChar.values) {
                list.sortByDescending { it.length }
            }

            for (slot in unresolvedSlots) {
                val beforeBackfill = findConfirmedEntities(slot.beforeWindow, confirmedByFirstChar)
                val afterBackfill = findConfirmedEntities(slot.afterWindow, confirmedByFirstChar)
                val bAttr = attributeBefore(slot.beforeWindow, beforeBackfill)
                val aAttr = attributeAfter(slot.afterWindow, afterBackfill)
                val chosen = when {
                    bAttr != null && aAttr != null -> if (bAttr.confidence >= aAttr.confidence) bAttr else aAttr
                    bAttr != null -> bAttr
                    aAttr != null -> aAttr
                    else -> null
                }
                if (chosen != null) {
                    val st = statsMap[chosen.name] ?: continue
                    st.dialogueCount += 1
                    st.recordPos(slot.charOffset)
                    val ctx = if (chosen.fromBefore) slot.beforeWindow else slot.afterWindow
                    addContext(st.contexts, ctx)
                }
            }
        }

        // 若选“全书逐段深度扫描”且未中途取消，继续对无引号段落跑 BERT 提取未开口人物
        if (scanMode == ScanMode.FULL_TEXT && bertNer != null && extraFullTextParagraphs.isNotEmpty() && !isCancelled()) {
            val nonDialogueMentions = HashMap<String, NonDialogueMentionStats>()
            val totalExtra = extraFullTextParagraphs.size
            val paraBatch = when (safeThreads) {
                1 -> 3
                2 -> 5
                else -> 8
            }
            var pOff = 0
            while (pOff < totalExtra && !isCancelled()) {
                val pEnd = minOf(totalExtra, pOff + paraBatch)
                val subItems = extraFullTextParagraphs.subList(pOff, pEnd)
                val subParas = subItems.map { it.first }
                val res = bertNer.extractLongTextsBatch(subParas, batchSize = paraBatch, maxSeqLen = 128)
                for (k in res.indices) {
                    val (paraText, paraStart) = subItems[k]
                    for (ent in res[k]) {
                        val entry = nonDialogueMentions.getOrPut(ent.name) { NonDialogueMentionStats() }
                        entry.count += 1
                        entry.recordPos(paraStart + ent.start)
                        statsMap[ent.name]?.recordPos(paraStart + ent.start)
                        if (entry.contexts.size < 3) {
                            val snippetStart = maxOf(0, ent.start - 15)
                            val snippetEnd = minOf(paraText.length, ent.end + 25)
                            addContext(entry.contexts, paraText.substring(snippetStart, snippetEnd))
                        }
                    }
                }
                pOff = pEnd
                onProgress?.invoke(
                    ScanProgress(
                        stage = "全书深度扫非对话段落",
                        progress = 0.70f + 0.14f * (pOff.toFloat() / totalExtra),
                        detail = "已扫描非对话段 $pOff / $totalExtra",
                        discoveredRoles = statsMap.size,
                        canStopEarly = true
                    )
                )
                if (throttleMs > 0L && pOff < totalExtra && !isCancelled()) {
                    try {
                        Thread.sleep(throttleMs)
                    } catch (_: InterruptedException) {
                    }
                }
            }
            for ((name, mStats) in nonDialogueMentions) {
                if (mStats.count >= 2 && !statsMap.containsKey(name)) {
                    statsMap[name] = GlobalNameCleaner.CleanableStats(
                        name = name,
                        dialogueCount = 0,
                        totalCount = 0,
                        contexts = mStats.contexts,
                        firstPos = mStats.firstPos,
                        lastPos = mStats.lastPos
                    )
                }
            }
        }

        if (statsMap.isEmpty()) return emptyList()

        // 统计全书实际总出现次数（最长名字优先防重复计数）
        onProgress?.invoke(
            ScanProgress(
                stage = "统计全文出场次数",
                progress = 0.88f,
                detail = "正在核算 ${statsMap.size} 个角色的全书总出现次数",
                discoveredRoles = statsMap.size,
                canStopEarly = false
            )
        )
        countTotalOccurrences(statsMap, scanMode, fastSampleLimit, streamParagraphs)

        // 执行全局吞字纠错与碎片清理
        GlobalNameCleaner.clean(statsMap, model)

        val candidates = statsMap.values.map { st ->
            val profile = inferer.infer(st.name, st.contexts)
            RoleCandidate(
                name = st.name,
                aliases = st.aliases.toList(),
                dialogueCount = st.dialogueCount,
                totalCount = maxOf(st.totalCount, st.dialogueCount),
                gender = profile.gender,
                ageGroup = profile.ageGroup,
                confidence = profile.confidence,
                sampleContexts = st.contexts,
                firstPos = st.firstPos,
                lastPos = st.lastPos
            )
        }.sortedWith(
            compareByDescending<RoleCandidate> { it.dialogueCount }
                .thenByDescending { it.totalCount }
                .thenBy { it.name }
        )

        onProgress?.invoke(
            ScanProgress(
                stage = "角色识别完成",
                progress = 1.0f,
                detail = "共确认 ${candidates.size} 个有效角色",
                discoveredRoles = candidates.size,
                canStopEarly = false
            )
        )
        return candidates
    }

    /**
     * 当使用轻量回退（无 BERT）时，沿用按动词剥离的传统提取以防吞字。
     */
    private fun extractWithFastFallback(window: String): List<NerEntity> {
        val trimmed = window.trimEnd(' ', '\t', '：', ':', '，', ',')
        val matchedVerb = speechVerbsBefore.firstOrNull { trimmed.endsWith(it) }
        val clause = if (matchedVerb != null) {
            trimmed.substring(0, trimmed.length - matchedVerb.length)
        } else {
            trimmed
        }
        return fastNer.extractEntities(clause, hasSpeechVerbAfterClause = matchedVerb != null)
    }

    /**
     * 对引号前窗口进行放宽归因：支持标准说话动词、冒号直连、神态/动作直连（如“杨间眼神冰冷：”）。
     */
    private fun attributeBefore(window: String, entities: List<NerEntity>): SpeakerAttribution? {
        if (entities.isEmpty()) return null
        val trimmed = window.trimEnd(' ', '\t', '：', ':', '，', ',')
        val endsWithColon = window.trimEnd().let { it.endsWith('：') || it.endsWith(':') }
        val matchedVerb = speechVerbsBefore.firstOrNull { trimmed.endsWith(it) }

        var bestEnt: NerEntity? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (ent in entities) {
            if (isPrecededByListenerPrep(window, ent.start)) continue

            var score = ent.score
            // 位于句首或最后一个逗号分句的主语位置加分
            val lastComma = window.lastIndexOf('，')
            val inLastClause = lastComma < 0 || ent.start > lastComma
            if (ent.start == 0) score += 2.2
            if (inLastClause) score += 1.8

            // 紧贴冒号或紧邻说话动词前加分
            if (endsWithColon && (trimmed.length - ent.end) <= 6) {
                score += 3.0
            }
            if (matchedVerb != null) {
                val verbStart = trimmed.length - matchedVerb.length
                if (ent.end <= verbStart && (verbStart - ent.end) <= 10) {
                    score += 3.2
                } else {
                    score += 1.5
                }
            }

            if (score > bestScore) {
                bestScore = score
                bestEnt = ent
            }
        }

        val threshold = if (bertNer != null) 4.0 else if (matchedVerb != null) 3.0 else 5.0
        return if (bestEnt != null && bestScore >= threshold) {
            val afterEnt = if (bestEnt.end in 0..window.length) window.substring(bestEnt.end) else ""
            val normalizedName = GlobalNameCleaner.stripTrailingSpeechVerb(
                rawName = bestEnt.name,
                contextAfter = afterEnt,
                compoundSurnames = model.compoundSurnames.toSet()
            )
            SpeakerAttribution(normalizedName, bestScore, fromBefore = true)
        } else {
            null
        }
    }

    /**
     * 对引号后窗口进行放宽归因：支持后置动词（“……”欧阳雪惊呼道）以及闭引号紧跟人名动作（“……”杨间后退两步）。
     */
    private fun attributeAfter(window: String, entities: List<NerEntity>): SpeakerAttribution? {
        if (entities.isEmpty()) return null
        val trimmed = window.trim()

        var earliestVerbIdx = -1
        for (verb in speechVerbsAfter) {
            val idx = trimmed.indexOf(verb)
            if (idx >= 2 && (earliestVerbIdx < 0 || idx < earliestVerbIdx)) {
                earliestVerbIdx = idx
            }
        }

        var bestEnt: NerEntity? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (ent in entities) {
            if (isPrecededByListenerPrep(trimmed, ent.start)) continue

            var score = ent.score
            // 紧跟闭引号开头的实体是极高置信度的后置说话人（如 “别过来！”杨间后退两步）
            if (ent.start <= 2) {
                score += 4.2
            }
            if (earliestVerbIdx >= 2 && ent.end <= earliestVerbIdx) {
                score += 2.8
            }
            if (score > bestScore) {
                bestScore = score
                bestEnt = ent
            }
        }

        val threshold = if (bertNer != null) 5.5 else 4.5
        return if (bestEnt != null && bestScore >= threshold) {
            val afterEnt = if (bestEnt.end in 0..trimmed.length) trimmed.substring(bestEnt.end) else ""
            val normalizedName = GlobalNameCleaner.stripTrailingSpeechVerb(
                rawName = bestEnt.name,
                contextAfter = afterEnt,
                compoundSurnames = model.compoundSurnames.toSet()
            )
            SpeakerAttribution(normalizedName, bestScore, fromBefore = false)
        } else {
            null
        }
    }

    private fun isPrecededByListenerPrep(text: String, entityStart: Int): Boolean {
        if (entityStart <= 0) return false
        val prefix = text.substring(0, entityStart)
        return listenerPreps.any { prep -> prefix.endsWith(prep) }
    }

    private fun trimToLastSentence(raw: String): String {
        val lastSep = raw.lastIndexOfAny(charArrayOf('。', '！', '？', '；', '\n', '\r'))
        return if (lastSep >= 0) raw.substring(lastSep + 1) else raw
    }

    private fun trimToFirstSentence(raw: String): String {
        val firstSep = raw.indexOfAny(charArrayOf('。', '！', '？', '；', '\n', '\r'))
        return if (firstSep >= 0) raw.substring(0, firstSep + 1) else raw
    }

    private fun findQuotesInParagraph(para: String): List<QuoteSpan> {
        val pairs = listOf('“' to '”', '「' to '」', '『' to '』', '"' to '"')
        val spans = ArrayList<QuoteSpan>()
        var i = 0
        while (i < para.length) {
            val ch = para[i]
            val pair = pairs.firstOrNull { it.first == ch }
            if (pair != null) {
                val close = para.indexOf(pair.second, i + 1)
                if (close > i) {
                    spans.add(QuoteSpan(i, close))
                    i = close + 1
                    continue
                } else {
                    spans.add(QuoteSpan(i, para.length - 1))
                    break
                }
            }
            i++
        }
        return spans
    }

    private fun countTotalOccurrences(
        statsMap: Map<String, GlobalNameCleaner.CleanableStats>,
        scanMode: ScanMode,
        fastSampleLimit: Long,
        streamParagraphs: ((String) -> Unit) -> Unit
    ) {
        val byFirstChar = HashMap<Char, MutableList<GlobalNameCleaner.CleanableStats>>()
        for (st in statsMap.values) {
            val first = st.name.firstOrNull() ?: continue
            byFirstChar.getOrPut(first) { ArrayList() }.add(st)
        }
        for (list in byFirstChar.values) {
            list.sortByDescending { it.name.length }
        }

        var budget = 0L
        streamParagraphs { para ->
            if (scanMode == ScanMode.FAST_SAMPLE && budget >= fastSampleLimit) return@streamParagraphs
            val paraStart = budget
            budget += para.length
            var i = 0
            val len = para.length
            while (i < len) {
                val cands = byFirstChar[para[i]]
                var matchedLen = 0
                if (cands != null) {
                    for (cand in cands) {
                        val name = cand.name
                        if (i + name.length <= len && para.regionMatches(i, name, 0, name.length)) {
                            cand.totalCount += 1
                            cand.recordPos(paraStart + i)
                            matchedLen = name.length
                            break
                        }
                    }
                }
                i += if (matchedLen > 0) matchedLen else 1
            }
        }
    }

    private fun addContext(list: MutableList<String>, rawCtx: String) {
        val clean = rawCtx.replace('\n', ' ').trim()
        if (clean.isNotEmpty() && list.size < 6 && clean !in list) {
            list.add(clean.take(80))
        }
    }

    private fun findConfirmedEntities(
        window: String,
        confirmedByFirstChar: Map<Char, List<String>>
    ): List<NerEntity> {
        if (window.length < 2) return emptyList()
        val found = ArrayList<NerEntity>()
        var i = 0
        while (i < window.length) {
            val cands = confirmedByFirstChar[window[i]]
            var matched = 0
            if (cands != null) {
                for (name in cands) {
                    if (i + name.length <= window.length && window.regionMatches(i, name, 0, name.length)) {
                        found.add(NerEntity(name = name, start = i, end = i + name.length, score = 7.5))
                        matched = name.length
                        break
                    }
                }
            }
            i += if (matched > 0) matched else 1
        }
        return found
    }
}
