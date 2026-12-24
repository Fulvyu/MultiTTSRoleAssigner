package com.multitts.assigner.engine

import java.io.File
import java.nio.charset.StandardCharsets

/** 端侧小模型回读章节的粒度策略 */
enum class ChapterReadMode(val label: String, val desc: String) {
    SMART_WINDOW(
        "智能自适应窗口（推荐）",
        "先读角色核心约 1600 字剧情；若 AI 判断线索不足，自动扩大范围直至通读整章"
    ),
    FULL_CHAPTER(
        "强制整章完整通读",
        "直接将定位到的整章正文分段完整通读后再综合裁决，最稳但单角色耗时更长"
    )
}

/** 端侧小模型复核范围 */
enum class VerifyScope(val label: String, val desc: String) {
    AI_ADAPTIVE(
        "精准聚焦（推荐·快）",
        "规则全量秒查「林深道」类吞字；小模型只精读无人名/称谓角色与疑似吞字词，不浪费时间重复扫正常真名"
    ),
    SUSPICIOUS_AND_ALIASES(
        "仅称谓与疑似词",
        "仅复核「周道长/陈医师/老赵」类称谓与疑似吞字词"
    ),
    ALL_UNLOCKED(
        "全量未锁定（较慢）",
        "对本书全部未锁定角色逐一回到原章节做全面体检与性别年龄纠偏"
    )
}

/** 端侧小模型章节复核配置 */
data class SmallModelVerifyOptions(
    val readMode: ChapterReadMode = ChapterReadMode.SMART_WINDOW,
    val scope: VerifyScope = VerifyScope.AI_ADAPTIVE,
    val checkNamePurify: Boolean = true,
    val checkTitleAliasMerge: Boolean = true,
    val checkGenderAndAge: Boolean = true
)

/** 定位到的原书章节正文与核心剧情窗口 */
data class LocatedChapter(
    val chapterTitle: String,
    val fullText: String,
    val focusedWindow: String
)

/** 角色在单章的出现汇总（轻量条目，不含整章全文，供全文出场章节列表使用） */
data class RoleChapterHit(
    val chapterIndex: Int,
    val chapterNumber: Int,
    val chapterTitle: String,
    val occurrenceCount: Int,
    val previewExcerpt: String
)

/** 单章内一处命中自然段及前后上下文（点击卡片可展开前后各 2 段） */
data class ChapterOccurrenceSnippet(
    val ordinal: Int,
    val paragraphIndex: Int,
    val matchCountInParagraph: Int,
    val paragraphText: String,
    val contextBefore: List<String>,
    val contextAfter: List<String>
)

/** 单章逐处出现详情（点击章节卡片进入单章弹窗时按需加载） */
data class ChapterOccurrenceDetail(
    val chapterIndex: Int,
    val chapterNumber: Int,
    val chapterTitle: String,
    val totalOccurrences: Int,
    val snippets: List<ChapterOccurrenceSnippet>,
    val fullText: String
)

/** 持久化章节缓存中的单章内容 */
data class CachedChapterContent(
    val chapterIndex: Int,
    val title: String,
    val paragraphs: List<String>
)

/** 章节在段落文件中的起止位置索引 */
data class ChapterSpan(
    val title: String,
    val startLine: Int,
    val endLineExclusive: Int,
    val startChar: Long,
    val endCharExclusive: Long
)

/**
 * 轻量流式原文章节定位器：
 *  - 一次顺序扫描段落文件建立章节偏移索引（不把整本小说装进内存）；
 *  - 给定角色名与 firstPos/lastPos，精确定位到对应原章节并提取整章正文及角色核心剧情窗口；
 *  - 若文本无章节标题（如短篇或未分章 TXT），自动回退为定位点前后的虚拟章节窗口。
 */
object BookChapterLocator {

    private val CHAPTER_HEADING_REGEX = Regex(
        """^\s*(?:第[0-9一二三四五六七八九十百千万零〇两]+[章节回卷集幕部](?:[\s：:·、—\-].*)?|Chapter\s+\d+.*|(?:序章|楔子|引子|前言|尾声|终章|番外)(?:[\s：:·].*)?|[0-9]{1,4}[、.．]\s*[\u4E00-\u9FFF]{1,18})$""",
        RegexOption.IGNORE_CASE
    )

    private val QUOTE_CHARS = setOf('“', '”', '「', '」', '『', '』', '"')

    /**
     * 规范化角色主名与别名检索词列表（去重、按长度降序，确保最长优先匹配与高亮计数一致）。
     */
    fun normalizeSearchTerms(roleName: String, aliases: List<String> = emptyList()): List<String> {
        return (listOf(roleName) + aliases)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
    }

    /**
     * 在一段文本中按“最左最长不重叠”规则精确统计角色名与别名的出现次数（与 UI 高亮逻辑完全一致）。
     */
    fun countNonOverlappingOccurrences(text: String, sortedTerms: List<String>): Int {
        if (text.isEmpty() || sortedTerms.isEmpty()) return 0
        var count = 0
        var pos = 0
        while (pos < text.length) {
            var bestIdx = -1
            var bestLen = 0
            for (term in sortedTerms) {
                val found = text.indexOf(term, startIndex = pos)
                if (found >= 0 && (bestIdx < 0 || found < bestIdx || (found == bestIdx && term.length > bestLen))) {
                    bestIdx = found
                    bestLen = term.length
                }
            }
            if (bestIdx < 0 || bestLen <= 0) break
            count++
            pos = bestIdx + bestLen
        }
        return count
    }

    /**
     * 格式化章节展示标题：若原标题为空则回退为「第N章」。
     */
    fun cleanChapterTitle(rawTitle: String, chapterNumber: Int): String {
        val t = rawTitle.trim()
        return t.ifBlank { "第${chapterNumber}章" }
    }

    /**
     * 从单章段落列表构建轻量 RoleChapterHit（若本章未出现该角色或别名，返回 null）。
     */
    fun buildChapterHitFromParagraphs(
        chapterIndex: Int,
        chapterNumber: Int,
        chapterTitle: String,
        paragraphs: List<String>,
        sortedTerms: List<String>,
        maxExcerptChars: Int = 220
    ): RoleChapterHit? {
        if (sortedTerms.isEmpty() || paragraphs.isEmpty()) return null
        val normalizedTitle = cleanChapterTitle(chapterTitle, chapterNumber)
        var total = 0
        var firstHitPara: String? = null
        var firstDialogueHitPara: String? = null

        for (raw in paragraphs) {
            val p = raw.trim()
            if (p.isEmpty()) continue
            val cnt = countNonOverlappingOccurrences(p, sortedTerms)
            if (cnt > 0) {
                total += cnt
                if (firstHitPara == null) {
                    firstHitPara = p
                }
                if (firstDialogueHitPara == null && p.any { it in QUOTE_CHARS }) {
                    firstDialogueHitPara = p
                }
            }
        }
        if (total <= 0) return null
        val chosen = (firstDialogueHitPara ?: firstHitPara).orEmpty()
        val excerpt = if (chosen.length > maxExcerptChars) {
            chosen.take(maxExcerptChars).trimEnd() + "…"
        } else {
            chosen
        }
        return RoleChapterHit(
            chapterIndex = chapterIndex,
            chapterNumber = chapterNumber,
            chapterTitle = normalizedTitle,
            occurrenceCount = total,
            previewExcerpt = excerpt
        )
    }

    /**
     * 将单章正文按命中自然段逐条拆分，并附带前后各 contextRadius 段上下文，供单章出现弹窗独立展示。
     */
    fun extractChapterOccurrences(
        chapterIndex: Int,
        chapterNumber: Int,
        chapterTitle: String,
        paragraphs: List<String>,
        roleName: String,
        aliases: List<String> = emptyList(),
        contextRadius: Int = 2,
        maxFullChars: Int = 60_000
    ): ChapterOccurrenceDetail {
        val sortedTerms = normalizeSearchTerms(roleName, aliases)
        val cleanTitle = cleanChapterTitle(chapterTitle, chapterNumber)
        val cleanedParagraphs = paragraphs.map { it.trim() }.filter { it.isNotEmpty() }

        val snippets = ArrayList<ChapterOccurrenceSnippet>()
        var totalOccurrences = 0
        val fullBuilder = StringBuilder()

        cleanedParagraphs.forEachIndexed { idx, para ->
            if (fullBuilder.length + para.length + 1 <= maxFullChars || fullBuilder.isEmpty()) {
                if (fullBuilder.isNotEmpty()) fullBuilder.append('\n')
                fullBuilder.append(para)
            }
            val cnt = countNonOverlappingOccurrences(para, sortedTerms)
            if (cnt > 0) {
                totalOccurrences += cnt
                val beforeStart = (idx - contextRadius).coerceAtLeast(0)
                val afterEnd = (idx + 1 + contextRadius).coerceAtMost(cleanedParagraphs.size)
                val before = if (beforeStart < idx) {
                    cleanedParagraphs.subList(beforeStart, idx).toList()
                } else {
                    emptyList()
                }
                val after = if (idx + 1 < afterEnd) {
                    cleanedParagraphs.subList(idx + 1, afterEnd).toList()
                } else {
                    emptyList()
                }
                snippets.add(
                    ChapterOccurrenceSnippet(
                        ordinal = snippets.size + 1,
                        paragraphIndex = idx,
                        matchCountInParagraph = cnt,
                        paragraphText = para,
                        contextBefore = before,
                        contextAfter = after
                    )
                )
            }
        }

        return ChapterOccurrenceDetail(
            chapterIndex = chapterIndex,
            chapterNumber = chapterNumber,
            chapterTitle = cleanTitle,
            totalOccurrences = totalOccurrences,
            snippets = snippets,
            fullText = fullBuilder.toString()
        )
    }

    fun isChapterHeading(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.length !in 2..48) return false
        return CHAPTER_HEADING_REGEX.matches(trimmed)
    }

    /**
     * 对 UTF-8 段落文件（每行一段）建立轻量章节索引。
     */
    fun indexParagraphFile(paragraphFile: File): ParagraphFileChapterIndex {
        val chapters = mutableListOf<ChapterSpan>()
        var currentTitle = "第1段（开篇）"
        var currentStartLine = 0
        var currentStartChar = 0L
        var lineIdx = 0
        var charOffset = 0L

        paragraphFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                val trimmed = line.trim()
                if (isChapterHeading(trimmed)) {
                    if (lineIdx > currentStartLine) {
                        chapters.add(
                            ChapterSpan(
                                title = currentTitle,
                                startLine = currentStartLine,
                                endLineExclusive = lineIdx,
                                startChar = currentStartChar,
                                endCharExclusive = charOffset
                            )
                        )
                    }
                    currentTitle = trimmed.take(40)
                    currentStartLine = lineIdx
                    currentStartChar = charOffset
                }
                charOffset += line.length + 1L
                lineIdx++
            }
        }
        if (lineIdx > currentStartLine) {
            chapters.add(
                ChapterSpan(
                    title = currentTitle,
                    startLine = currentStartLine,
                    endLineExclusive = lineIdx,
                    startChar = currentStartChar,
                    endCharExclusive = charOffset
                )
            )
        }
        return ParagraphFileChapterIndex(
            paragraphFile = paragraphFile,
            chapters = chapters,
            totalLines = lineIdx,
            totalChars = charOffset
        )
    }

    /**
     * 从一段章节段落列表中，围绕 roleName 提取完整段落边界的核心剧情窗口（默认约 1800 字）。
     */
    fun extractFocusedWindow(
        paragraphs: List<String>,
        roleName: String,
        maxChars: Int = 1800
    ): String {
        if (paragraphs.isEmpty()) return ""
        val cleanName = roleName.trim()
        val matchIndices = mutableListOf<Int>()
        if (cleanName.isNotEmpty()) {
            paragraphs.forEachIndexed { idx, p ->
                if (p.contains(cleanName)) matchIndices.add(idx)
            }
        }

        // 优先锚定包含角色名且带引号对白的首段；否则锚定角色首次出现段；否则取开头
        val anchorIdx = matchIndices.firstOrNull { idx ->
            paragraphs[idx].any { it in QUOTE_CHARS }
        } ?: matchIndices.firstOrNull() ?: 0

        var left = anchorIdx
        var right = anchorIdx
        var usedChars = paragraphs[anchorIdx].length

        // 向前后交替按整段扩张，优先略微多看前文（人物出场与铺垫）与后文（对白与回应）
        while (usedChars < maxChars) {
            val canLeft = left > 0
            val canRight = right + 1 < paragraphs.size
            if (!canLeft && !canRight) break

            var expanded = false
            if (canLeft) {
                val len = paragraphs[left - 1].length + 1
                if (usedChars + len <= maxChars || left == anchorIdx) {
                    left--
                    usedChars += len
                    expanded = true
                }
            }
            if (canRight && usedChars < maxChars) {
                val len = paragraphs[right + 1].length + 1
                if (usedChars + len <= maxChars || right == anchorIdx) {
                    right++
                    usedChars += len
                    expanded = true
                }
            }
            if (!expanded) break
        }

        return paragraphs.subList(left, right + 1).joinToString("\n").take(maxChars + 200)
    }

    /**
     * 将长章节按段落边界拆分为带少量重叠的阅读块，供“整章完整通读”模式分段喂给端侧小模型。
     */
    fun chunkFullChapter(
        fullText: String,
        chunkSize: Int = 1500,
        overlap: Int = 160,
        maxChunks: Int = 4
    ): List<String> {
        val trimmed = fullText.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.length <= chunkSize + 200) return listOf(trimmed)

        val paragraphs = trimmed.lines().filter { it.isNotBlank() }
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (p in paragraphs) {
            if (current.length + p.length + 1 > chunkSize && current.isNotEmpty()) {
                chunks.add(current.toString().trim())
                if (chunks.size >= maxChunks) return chunks
                val tail = current.takeLast(overlap).toString()
                current.clear()
                if (tail.isNotBlank()) {
                    current.append(tail).append('\n')
                }
            }
            current.append(p).append('\n')
        }
        if (current.isNotBlank() && chunks.size < maxChunks) {
            chunks.add(current.toString().trim())
        }
        return chunks
    }

    /**
     * 直接由章节标题与段落列表构造 LocatedChapter（供 Legado 在线拉取章节复用）。
     */
    fun buildLocatedChapter(
        chapterTitle: String,
        paragraphs: List<String>,
        roleName: String,
        windowChars: Int = 1800,
        maxFullChars: Int = 10_000
    ): LocatedChapter {
        val fullBuilder = StringBuilder()
        for (p in paragraphs) {
            if (fullBuilder.length + p.length + 1 > maxFullChars && fullBuilder.isNotEmpty()) break
            if (fullBuilder.isNotEmpty()) fullBuilder.append('\n')
            fullBuilder.append(p)
        }
        val window = extractFocusedWindow(paragraphs, roleName, windowChars)
        return LocatedChapter(
            chapterTitle = chapterTitle.ifBlank { "定位章节" },
            fullText = fullBuilder.toString(),
            focusedWindow = window.ifBlank { fullBuilder.toString().take(windowChars) }
        )
    }
}

class ParagraphFileChapterIndex(
    private val paragraphFile: File,
    val chapters: List<ChapterSpan>,
    val totalLines: Int,
    val totalChars: Long
) {
    /**
     * 根据角色名与字符偏移 (firstPos/lastPos) 定位原书章节并读取正文。
     */
    fun locateChapterForRole(
        roleName: String,
        firstPos: Long,
        lastPos: Long = -1L,
        windowChars: Int = 1800,
        maxFullChars: Int = 10_000
    ): LocatedChapter? {
        if (!paragraphFile.exists() || chapters.isEmpty()) return null
        val cleanName = roleName.trim()

        // 1. 优先用 firstPos 命中对应章节
        val candidateSpanIdx = if (firstPos >= 0L) {
            findChapterIndexByCharPos(firstPos)
        } else if (lastPos >= 0L) {
            findChapterIndexByCharPos(lastPos)
        } else {
            -1
        }

        if (candidateSpanIdx in chapters.indices) {
            val span = chapters[candidateSpanIdx]
            val paras = readParagraphRange(span.startLine, span.endLineExclusive, maxFullChars)
            if (cleanName.isEmpty() || paras.any { it.contains(cleanName) }) {
                return BookChapterLocator.buildLocatedChapter(
                    chapterTitle = span.title,
                    paragraphs = paras,
                    roleName = cleanName,
                    windowChars = windowChars,
                    maxFullChars = maxFullChars
                )
            }
            // 若偏移略有偏差，探测前后相邻 2 章
            for (delta in listOf(-1, 1, -2, 2)) {
                val adj = candidateSpanIdx + delta
                if (adj in chapters.indices) {
                    val adjSpan = chapters[adj]
                    val adjParas = readParagraphRange(adjSpan.startLine, adjSpan.endLineExclusive, maxFullChars)
                    if (adjParas.any { it.contains(cleanName) }) {
                        return BookChapterLocator.buildLocatedChapter(
                            chapterTitle = adjSpan.title,
                            paragraphs = adjParas,
                            roleName = cleanName,
                            windowChars = windowChars,
                            maxFullChars = maxFullChars
                        )
                    }
                }
            }
        }

        // 2. 回退：顺序扫描找到首次包含该角色名的段落，并映射到所属章节
        if (cleanName.isNotEmpty()) {
            var hitLine = -1
            paragraphFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                var lineIdx = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.contains(cleanName)) {
                        hitLine = lineIdx
                        break
                    }
                    lineIdx++
                }
            }
            if (hitLine >= 0) {
                val span = chapters.firstOrNull { hitLine in it.startLine until it.endLineExclusive }
                if (span != null) {
                    val paras = readParagraphRange(span.startLine, span.endLineExclusive, maxFullChars)
                    return BookChapterLocator.buildLocatedChapter(
                        chapterTitle = span.title,
                        paragraphs = paras,
                        roleName = cleanName,
                        windowChars = windowChars,
                        maxFullChars = maxFullChars
                    )
                }
            }
        }

        // 3. 若命中了位置但未匹配关键词，仍返回该章节正文供参考
        if (candidateSpanIdx in chapters.indices) {
            val span = chapters[candidateSpanIdx]
            val paras = readParagraphRange(span.startLine, span.endLineExclusive, maxFullChars)
            if (paras.isNotEmpty()) {
                return BookChapterLocator.buildLocatedChapter(
                    chapterTitle = span.title,
                    paragraphs = paras,
                    roleName = cleanName,
                    windowChars = windowChars,
                    maxFullChars = maxFullChars
                )
            }
        }
        return null
    }

    private fun findChapterIndexByCharPos(pos: Long): Int {
        var lo = 0
        var hi = chapters.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = chapters[mid]
            when {
                pos < c.startChar -> hi = mid - 1
                pos >= c.endCharExclusive -> lo = mid + 1
                else -> return mid
            }
        }
        return lo.coerceIn(0, chapters.lastIndex)
    }

    private fun readParagraphRange(startLine: Int, endLineExclusive: Int, maxChars: Int): List<String> {
        val result = mutableListOf<String>()
        var total = 0
        paragraphFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            var idx = 0
            while (idx < endLineExclusive) {
                val line = reader.readLine() ?: break
                if (idx >= startLine) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        if (total + trimmed.length > maxChars && result.isNotEmpty()) {
                            break
                        }
                        result.add(trimmed)
                        total += trimmed.length + 1
                    }
                }
                idx++
            }
        }
        return result
    }

    /**
     * 单趟流式扫描整本段落文件，返回该角色（含别名）在全文出现过的所有章节摘要（不含整章正文，低内存）。
     */
    fun scanAllRoleChapterHits(
        roleName: String,
        aliases: List<String> = emptyList(),
        maxExcerptChars: Int = 220
    ): List<RoleChapterHit> {
        if (!paragraphFile.exists() || chapters.isEmpty()) return emptyList()
        val sortedTerms = BookChapterLocator.normalizeSearchTerms(roleName, aliases)
        if (sortedTerms.isEmpty()) return emptyList()

        val hits = ArrayList<RoleChapterHit>()
        var currentChapterIdx = 0
        var chapterTotal = 0
        var firstHit: String? = null
        var firstDialogueHit: String? = null

        fun flushChapter(chIdx: Int) {
            if (chapterTotal > 0 && chIdx in chapters.indices) {
                val span = chapters[chIdx]
                val chosen = (firstDialogueHit ?: firstHit).orEmpty()
                val excerpt = if (chosen.length > maxExcerptChars) {
                    chosen.take(maxExcerptChars).trimEnd() + "…"
                } else {
                    chosen
                }
                hits.add(
                    RoleChapterHit(
                        chapterIndex = chIdx,
                        chapterNumber = chIdx + 1,
                        chapterTitle = BookChapterLocator.cleanChapterTitle(span.title, chIdx + 1),
                        occurrenceCount = chapterTotal,
                        previewExcerpt = excerpt
                    )
                )
            }
            chapterTotal = 0
            firstHit = null
            firstDialogueHit = null
        }

        paragraphFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            var lineIdx = 0
            while (true) {
                val rawLine = reader.readLine() ?: break
                while (currentChapterIdx < chapters.lastIndex && lineIdx >= chapters[currentChapterIdx].endLineExclusive) {
                    flushChapter(currentChapterIdx)
                    currentChapterIdx++
                }
                val span = chapters[currentChapterIdx]
                val trimmed = rawLine.trim()
                // 跳过章节标题本身所在的首行，避免仅把标题算作正文出现（若整章仅标题出现仍跳过或正文另算）
                val isHeadingLine = (lineIdx == span.startLine && BookChapterLocator.isChapterHeading(trimmed))
                if (trimmed.isNotEmpty() && !isHeadingLine) {
                    val cnt = BookChapterLocator.countNonOverlappingOccurrences(trimmed, sortedTerms)
                    if (cnt > 0) {
                        chapterTotal += cnt
                        if (firstHit == null) firstHit = trimmed
                        if (firstDialogueHit == null && trimmed.any { it in setOf('“', '”', '「', '」', '『', '』', '"') }) {
                            firstDialogueHit = trimmed
                        }
                    }
                }
                lineIdx++
            }
        }
        flushChapter(currentChapterIdx)
        return hits
    }

    /**
     * 按章节索引读取单个章节正文，并按命中自然段拆分逐处片段及前后各 2 段上下文。
     */
    fun readChapterOccurrences(
        chapterIndex: Int,
        roleName: String,
        aliases: List<String> = emptyList(),
        contextRadius: Int = 2,
        maxFullChars: Int = 60_000
    ): ChapterOccurrenceDetail? {
        if (!paragraphFile.exists() || chapterIndex !in chapters.indices) return null
        val span = chapters[chapterIndex]
        val rawParas = readParagraphRange(span.startLine, span.endLineExclusive, maxFullChars)
        // 去掉与章节标题行重复的首行，让正文和逐处卡片更干净
        val bodyParas = if (rawParas.isNotEmpty() && BookChapterLocator.isChapterHeading(rawParas.first())) {
            rawParas.drop(1)
        } else {
            rawParas
        }
        return BookChapterLocator.extractChapterOccurrences(
            chapterIndex = chapterIndex,
            chapterNumber = chapterIndex + 1,
            chapterTitle = span.title,
            paragraphs = bodyParas,
            roleName = roleName,
            aliases = aliases,
            contextRadius = contextRadius,
            maxFullChars = maxFullChars
        )
    }
}

/**
 * 持久化结构化章节缓存读写器（供 Legado 阅读联动书保存精准的 0-based chapterIndex、章节名与段落正文）：
 * 格式：每章以 `\u001ECHAPTER\t<chapterIndex>\t<title>` 标记行起始，其后每行一个正文段落。
 * 支持增量追更合并、断点续扫、单趟低内存全书检索与按章按需读取。
 */
object BookChapterCacheStore {
    private const val HEADER_PREFIX = "\u001ECHAPTER\t"

    private fun sanitizeLine(raw: String): String {
        return raw.replace('\u001E', ' ')
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
    }

    /**
     * 读取缓存中已存在的章节集合（按 chapterIndex 升序）。
     */
    fun readAllChapters(cacheFile: File): LinkedHashMap<Int, CachedChapterContent> {
        val result = LinkedHashMap<Int, CachedChapterContent>()
        if (!cacheFile.exists() || cacheFile.length() <= 0L) return result
        var curIndex = -1
        var curTitle = ""
        var curParas = ArrayList<String>()

        fun flush() {
            if (curIndex >= 0 && curParas.isNotEmpty()) {
                result[curIndex] = CachedChapterContent(curIndex, curTitle, curParas)
            }
        }

        cacheFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith(HEADER_PREFIX)) {
                    flush()
                    val payload = line.removePrefix(HEADER_PREFIX)
                    val tabPos = payload.indexOf('\t')
                    curIndex = if (tabPos >= 0) payload.substring(0, tabPos).toIntOrNull() ?: -1 else -1
                    curTitle = if (tabPos >= 0) payload.substring(tabPos + 1) else ""
                    curParas = ArrayList()
                } else if (curIndex >= 0 && line.isNotEmpty()) {
                    curParas.add(line)
                }
            }
        }
        flush()
        return result
    }

    /**
     * 仅扫描章节头行，返回已缓存的 chapterIndex 集合（极低内存开销）。
     */
    fun readCachedIndices(cacheFile: File): Set<Int> {
        if (!cacheFile.exists() || cacheFile.length() <= 0L) return emptySet()
        val set = HashSet<Int>()
        cacheFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith(HEADER_PREFIX)) {
                    val payload = line.removePrefix(HEADER_PREFIX)
                    val tabPos = payload.indexOf('\t')
                    val idx = if (tabPos >= 0) payload.substring(0, tabPos).toIntOrNull() else null
                    if (idx != null && idx >= 0) set.add(idx)
                }
            }
        }
        return set
    }

    /**
     * 合并并原子写入章节缓存（保留已有章节，新拉取章节覆盖同 chapterIndex，最终按章号升序落盘）。
     */
    fun mergeAndSaveChapters(cacheFile: File, incoming: Map<Int, CachedChapterContent>) {
        if (incoming.isEmpty()) return
        cacheFile.parentFile?.mkdirs()
        val merged = readAllChapters(cacheFile)
        for ((idx, content) in incoming) {
            if (idx >= 0 && content.paragraphs.isNotEmpty()) {
                merged[idx] = content
            }
        }
        if (merged.isEmpty()) return

        val tmpFile = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
        tmpFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
            val sortedKeys = merged.keys.sorted()
            for (idx in sortedKeys) {
                val ch = merged[idx] ?: continue
                val safeTitle = sanitizeLine(ch.title).replace('\t', ' ')
                writer.write("$HEADER_PREFIX$idx\t$safeTitle")
                writer.newLine()
                for (p in ch.paragraphs) {
                    val safePara = sanitizeLine(p)
                    if (safePara.isNotEmpty()) {
                        writer.write(safePara)
                        writer.newLine()
                    }
                }
            }
        }
        if (cacheFile.exists()) cacheFile.delete()
        if (!tmpFile.renameTo(cacheFile)) {
            tmpFile.copyTo(cacheFile, overwrite = true)
            tmpFile.delete()
        }
    }

    /**
     * 单趟流式扫描整个章节缓存文件，找出该角色（含别名）出现过的所有章节摘要（低内存）。
     */
    fun scanRoleChapterHits(
        cacheFile: File,
        roleName: String,
        aliases: List<String> = emptyList(),
        maxExcerptChars: Int = 220
    ): List<RoleChapterHit> {
        if (!cacheFile.exists() || cacheFile.length() <= 0L) return emptyList()
        val sortedTerms = BookChapterLocator.normalizeSearchTerms(roleName, aliases)
        if (sortedTerms.isEmpty()) return emptyList()

        val hits = ArrayList<RoleChapterHit>()
        var curIndex = -1
        var curTitle = ""
        var chapterTotal = 0
        var firstHit: String? = null
        var firstDialogueHit: String? = null

        fun flush() {
            if (curIndex >= 0 && chapterTotal > 0) {
                val chosen = (firstDialogueHit ?: firstHit).orEmpty()
                val excerpt = if (chosen.length > maxExcerptChars) {
                    chosen.take(maxExcerptChars).trimEnd() + "…"
                } else {
                    chosen
                }
                hits.add(
                    RoleChapterHit(
                        chapterIndex = curIndex,
                        chapterNumber = curIndex + 1,
                        chapterTitle = BookChapterLocator.cleanChapterTitle(curTitle, curIndex + 1),
                        occurrenceCount = chapterTotal,
                        previewExcerpt = excerpt
                    )
                )
            }
            chapterTotal = 0
            firstHit = null
            firstDialogueHit = null
        }

        cacheFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith(HEADER_PREFIX)) {
                    flush()
                    val payload = line.removePrefix(HEADER_PREFIX)
                    val tabPos = payload.indexOf('\t')
                    curIndex = if (tabPos >= 0) payload.substring(0, tabPos).toIntOrNull() ?: -1 else -1
                    curTitle = if (tabPos >= 0) payload.substring(tabPos + 1) else ""
                } else if (curIndex >= 0 && line.isNotEmpty()) {
                    val cnt = BookChapterLocator.countNonOverlappingOccurrences(line, sortedTerms)
                    if (cnt > 0) {
                        chapterTotal += cnt
                        if (firstHit == null) firstHit = line
                        if (firstDialogueHit == null && line.any { it in setOf('“', '”', '「', '」', '『', '』', '"') }) {
                            firstDialogueHit = line
                        }
                    }
                }
            }
        }
        flush()
        return hits
    }

    /**
     * 按 chapterIndex 读取单章正文（只把目标这一章装入内存）。
     */
    fun readSingleChapter(cacheFile: File, targetChapterIndex: Int): CachedChapterContent? {
        if (!cacheFile.exists() || cacheFile.length() <= 0L) return null
        var matched = false
        var title = ""
        val paras = ArrayList<String>()
        cacheFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith(HEADER_PREFIX)) {
                    if (matched) break
                    val payload = line.removePrefix(HEADER_PREFIX)
                    val tabPos = payload.indexOf('\t')
                    val idx = if (tabPos >= 0) payload.substring(0, tabPos).toIntOrNull() ?: -1 else -1
                    if (idx == targetChapterIndex) {
                        matched = true
                        title = if (tabPos >= 0) payload.substring(tabPos + 1) else ""
                    }
                } else if (matched && line.isNotEmpty()) {
                    paras.add(line)
                }
            }
        }
        return if (matched && paras.isNotEmpty()) {
            CachedChapterContent(targetChapterIndex, title, paras)
        } else {
            null
        }
    }
}
