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
}
