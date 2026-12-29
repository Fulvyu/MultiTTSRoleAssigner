package com.multitts.assigner.engine

import android.content.Context
import android.net.Uri
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoChapterInfo
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.proxy.attribution.BookScriptStore
import com.multitts.assigner.proxy.attribution.CorrectionLearningEngine
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.attribution.TextSegmenter
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.rules.AdAndNoiseFilterEngine
import com.multitts.assigner.proxy.rules.AdWhitelistEntry
import com.multitts.assigner.proxy.rules.CustomAdFilterRule
import com.multitts.assigner.proxy.rules.NoiseAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

enum class BookExportFormat(val label: String, val desc: String) {
    PREANNOTATE_BUNDLE("预标注素材包 (.zip)", "打包净化正文 + 双模式疑难定位文件 + 角色表 + AI 规范提示词"),
    TXT_ONLY("纯净 TXT (.txt)", "与阅读听书 100% 同源的 UTF-8 净化正文"),
    EPUB_ONLY("标准 EPUB (.epub)", "带完整章节目录与标准 XHTML 排版的电子书")
}

enum class HardDialogueFilterMode(val label: String, val desc: String) {
    STRICT_SAFE("严格稳妥（推荐）", "跳过 L1 显式「某某道/说」，其余轮换/动作继承/强歧义/心理独白/路人全部标出"),
    HARD_ONLY("极速强疑难", "仅标强歧义(<0.72)、心理独白与路人/未知，最省 Token"),
    ALL_DIALOGUES("全量对话", "标出全部切分出的对白与心理独白")
}

enum class HardDialogueLayoutMode(val label: String, val desc: String) {
    BOTH("精简上下文 + 全文标记", "同时生成两份定位文件，方便实测对比大模型效果与速度"),
    COMPACT_CONTEXT("仅精简上下文块", "只摘出含疑难句的剧情块 + 前后文与原文坐标，最省 Token"),
    FULLTEXT_MARKED("仅全文原位标记", "保留完整章节正文，在疑难句原位插入标记并附文首索引")
}

data class BookExportOptions(
    val format: BookExportFormat = BookExportFormat.PREANNOTATE_BUNDLE,
    val rangeMode: LegadoRangeMode = LegadoRangeMode.FULL_BOOK,
    val customStartOneBased: Int = 1,
    val customEndOneBased: Int = 999999,
    val bundleIncludeTxt: Boolean = true,
    val bundleIncludeEpub: Boolean = false,
    val bundleIncludeRoles: Boolean = true,
    val filterMode: HardDialogueFilterMode = HardDialogueFilterMode.STRICT_SAFE,
    val layoutMode: HardDialogueLayoutMode = HardDialogueLayoutMode.BOTH,
    val contextBeforeParagraphs: Int = 4,
    val contextAfterParagraphs: Int = 2,
    /** 定位文件按章分片大小：0 表示不分片；>0（如 50 / 100）时在 parts/ 下按分片生成独立小文件 */
    val chunkSizeChapters: Int = 0,
    /** 导出 TXT / EPUB 时同步清洗高置信广告、标题感谢后缀与已导入的预标注删减指令 */
    val cleanAdAndTitleNoise: Boolean = true,
    /** 预标注素材包中自动筛出灰色难分清广告/作者话术，以 [#N章.序|p...] 交由大模型三态裁决 */
    val includeNoiseSuspectsForPreannotate: Boolean = true
)

data class ExportedChapter(
    val chapterIndexOneBased: Int,
    val title: String,
    val paragraphs: List<String>
)

data class HardDialogueItem(
    val id: String,
    val chapterIndexOneBased: Int,
    val chapterTitle: String,
    val paragraphIndexOneBased: Int,
    val seqInChapter: Int,
    val segmentIndexInParagraph: Int,
    val utterance: String,
    val segmentType: String,
    val paragraphHash: String,
    val utteranceHash: String,
    val smSpeaker: String,
    val smConfidence: Double,
    val smReason: String,
    val activeCandidates: List<String>,
    val prevParagraphHash: String = ""
)

/** 灰色难分清疑似广告/作者感言条目（仅交由大模型判断 KEEP / SKIP / DEL） */
data class SuspectNoiseItem(
    val id: String,
    val chapterIndexOneBased: Int,
    val chapterTitle: String,
    val paragraphIndexOneBased: Int,
    val paragraphHash: String,
    val rawText: String,
    val suspectReason: String
)

data class ChapterHardDialogueAnalysis(
    val chapter: ExportedChapter,
    val totalDialogues: Int,
    val hardItems: List<HardDialogueItem>,
    /** 每一段（0-based）原位插入 `[#id:D|p...|u...]` / `[#Nid|p...]` 后的展示文本 */
    val markedParagraphs: List<String>,
    /** 每一段（0-based）命中的疑难条目列表 */
    val itemsByParagraphZeroBased: Map<Int, List<HardDialogueItem>>,
    /** 本章筛出的灰色难分清广告/非正文片段 */
    val noiseSuspects: List<SuspectNoiseItem> = emptyList(),
    /** 每一段（0-based）命中的灰色可疑条目 */
    val noiseSuspectsByParagraphZeroBased: Map<Int, SuspectNoiseItem> = emptyMap()
)

data class HardDialogueAnalysisSummary(
    val bookTitle: String,
    val filterMode: HardDialogueFilterMode,
    val chapters: List<ChapterHardDialogueAnalysis>,
    val totalDialogues: Int,
    val totalHardDialogues: Int,
    val totalNoiseSuspects: Int = 0
)

data class BookExportResult(
    val outputFile: File,
    val suggestedFileName: String,
    val mimeType: String,
    val bookTitle: String,
    val exportedChapters: Int,
    val failedChapters: Int,
    val totalDialogues: Int = 0,
    val hardDialogues: Int = 0,
    val suspectNoiseCount: Int = 0,
    val stoppedEarly: Boolean = false
)

/**
 * 书籍资源与疑难对话定位导出引擎（v8.0.4）：
 * - 直接通过 LegadoClient（ReaderProvider / HTTP WebService）抓取阅读净化正文，或流式读取本地 TXT/EPUB；
 * - 支持单独导出 UTF-8 纯净 TXT、零外部依赖标准 EPUB，以及一键打包「预标注素材包 (.zip)」；
 * - 内置与实时听书 100% 一致的 `TextSegmenter` + 隔离 `DialogueStateMachine` 初筛，生成：
 *   1) `hard_dialogues_compact.txt`（精简上下文块 + 精确章段坐标 + 预计算 p/u 指纹 + 状态机候选提示）
 *   2) `hard_dialogues_fulltext.txt`（全文原位标记 + 文首分章索引表）
 *   3) `hard_index.json`（机器校验与批量打包辅助索引）
 *   4) `PROMPT_AND_SPEC.md`（v2 紧凑规范 + 可直接发给大模型的提示词模板）
 */
object BookResourceExporter {

    private val compactJson = Json { encodeDefaults = false }
    private val INVALID_XML_CHARS = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")

    /**
     * 从阅读 App 直接抓取章节并导出 TXT / EPUB / 预标注素材包。
     */
    suspend fun exportFromLegado(
        context: Context,
        legadoBook: LegadoBookInfo,
        legadoConfig: LegadoConfig,
        resolvedAuthority: String?,
        options: BookExportOptions,
        stateMachineModelData: NerModelData,
        roleRegistry: RoleRegistry,
        rolesForYaml: List<RoleItem>,
        genericRolesForYaml: List<RoleItem>,
        proxySettings: ProxySettings,
        commonBigrams: Set<String> = emptySet(),
        learningEngine: CorrectionLearningEngine? = null,
        bookScriptStore: BookScriptStore? = null,
        customAdRules: List<CustomAdFilterRule> = emptyList(),
        adWhitelist: List<AdWhitelistEntry> = emptyList(),
        lastScannedIndex: Int = -1,
        isCancelled: () -> Boolean = { false },
        onProgress: (ScanProgress) -> Unit = {}
    ): Result<BookExportResult> = withContext(Dispatchers.IO) {
        runCatching {
            onProgress(
                ScanProgress(
                    stage = "读取阅读目录",
                    progress = 0.03f,
                    detail = "正在获取《${legadoBook.name}》目录...",
                    canStopEarly = true
                )
            )
            val allChapters = LegadoClient.fetchChapterList(context, legadoConfig, legadoBook.bookUrl, resolvedAuthority)
                .getOrElse {
                    val count = legadoBook.totalChapterNum.coerceAtLeast(1)
                    (0 until count).map { idx -> LegadoChapterInfo(idx, "第${idx + 1}章") }
                }
            val effectiveTotal = maxOf(allChapters.size, legadoBook.totalChapterNum).coerceAtLeast(1)
            val range = LegadoClient.resolveChapterRange(
                mode = options.rangeMode,
                totalChapters = effectiveTotal,
                durChapterIndex = legadoBook.durChapterIndex,
                lastScannedIndex = lastScannedIndex,
                customStartOneBased = options.customStartOneBased,
                customEndOneBased = options.customEndOneBased
            )
            if (range.isEmpty()) {
                throw IllegalStateException("所选章节范围为空，请调整导出范围后重试")
            }

            val chapterByIdx = allChapters.associateBy { it.index }
            val targets = range.mapNotNull { idx ->
                val ch = chapterByIdx[idx] ?: LegadoChapterInfo(idx, "第${idx + 1}章")
                if (ch.isVolume) null else ch
            }.ifEmpty {
                range.map { idx -> LegadoChapterInfo(idx, "第${idx + 1}章") }
            }

            val exportedChapters = ArrayList<ExportedChapter>(targets.size)
            var failedChapters = 0
            var stoppedEarly = false

            val fetchWeight = if (options.format == BookExportFormat.PREANNOTATE_BUNDLE) 0.72f else 0.85f
            for (i in targets.indices) {
                coroutineContext.ensureActive()
                if (isCancelled()) {
                    stoppedEarly = true
                    break
                }
                val ch = targets[i]
                onProgress(
                    ScanProgress(
                        stage = "抓取阅读净化正文 (${i + 1}/${targets.size})",
                        progress = 0.04f + fetchWeight * ((i + 1).toFloat() / targets.size.coerceAtLeast(1)),
                        detail = "${ch.title} · 已抓取 ${exportedChapters.size} 章" +
                            if (failedChapters > 0) " · 失败 $failedChapters" else "",
                        canStopEarly = exportedChapters.isNotEmpty()
                    )
                )

                val paras = fetchLegadoChapterWithRetry(
                    context = context,
                    config = legadoConfig,
                    bookUrl = legadoBook.bookUrl,
                    chapterIndex = ch.index,
                    resolvedAuthority = resolvedAuthority,
                    isCancelled = isCancelled
                )
                if (paras.isNotEmpty()) {
                    exportedChapters.add(
                        ExportedChapter(
                            chapterIndexOneBased = ch.index + 1,
                            title = ch.title.ifBlank { "第${ch.index + 1}章" },
                            paragraphs = paras
                        )
                    )
                } else {
                    failedChapters++
                }
                if (!legadoBook.isLocal && i + 1 < targets.size && !isCancelled()) {
                    delay(35)
                }
            }

            if (exportedChapters.isEmpty()) {
                throw IllegalStateException(
                    if (stoppedEarly) "已取消导出，尚未抓取到章节正文"
                    else "未能从阅读获取到正文，请确认书源可用或先在阅读中缓存章节"
                )
            }

            finalizeExportArtifact(
                context = context,
                bookTitle = legadoBook.name,
                author = legadoBook.author,
                chapters = exportedChapters,
                failedChapters = failedChapters,
                stoppedEarly = stoppedEarly,
                options = options,
                stateMachineModelData = stateMachineModelData,
                roleRegistry = roleRegistry,
                rolesForYaml = rolesForYaml,
                genericRolesForYaml = genericRolesForYaml,
                proxySettings = proxySettings,
                commonBigrams = commonBigrams,
                learningEngine = learningEngine,
                bookScriptStore = bookScriptStore,
                customAdRules = customAdRules,
                adWhitelist = adWhitelist,
                baseProgress = 0.04f + fetchWeight,
                onProgress = onProgress
            )
        }
    }

    /**
     * 从书库中已有书籍（支持本地 TXT/EPUB 或已关联阅读的书）导出资源与预标注素材包。
     */
    suspend fun exportFromLocalBook(
        context: Context,
        book: BookProjectEntity,
        legadoConfig: LegadoConfig,
        options: BookExportOptions,
        stateMachineModelData: NerModelData,
        roleRegistry: RoleRegistry,
        rolesForYaml: List<RoleItem>,
        genericRolesForYaml: List<RoleItem>,
        proxySettings: ProxySettings,
        commonBigrams: Set<String> = emptySet(),
        learningEngine: CorrectionLearningEngine? = null,
        bookScriptStore: BookScriptStore? = null,
        customAdRules: List<CustomAdFilterRule> = emptyList(),
        adWhitelist: List<AdWhitelistEntry> = emptyList(),
        isCancelled: () -> Boolean = { false },
        onProgress: (ScanProgress) -> Unit = {}
    ): Result<BookExportResult> = withContext(Dispatchers.IO) {
        // 若该书绑定了阅读书源，优先直接从阅读拉取净化正文，确保 100% 同源
        if (book.legadoBookUrl.isNotBlank()) {
            val shelfBooks = runCatching {
                LegadoClient.fetchBookshelf(context, legadoConfig).getOrNull()?.books.orEmpty()
            }.getOrDefault(emptyList())
            val liveInfo = shelfBooks.firstOrNull { it.bookUrl == book.legadoBookUrl }
                ?: shelfBooks.firstOrNull { it.name.trim() == book.title.trim() }
                ?: LegadoBookInfo(
                    bookUrl = book.legadoBookUrl,
                    name = book.title,
                    totalChapterNum = maxOf(book.legadoScannedChapters, book.legadoLastChapterIndex + 1, 1),
                    durChapterIndex = book.legadoLastChapterIndex.coerceAtLeast(0)
                )
            return@withContext exportFromLegado(
                context = context,
                legadoBook = liveInfo,
                legadoConfig = legadoConfig,
                resolvedAuthority = null,
                options = options,
                stateMachineModelData = stateMachineModelData,
                roleRegistry = roleRegistry,
                rolesForYaml = rolesForYaml,
                genericRolesForYaml = genericRolesForYaml,
                proxySettings = proxySettings,
                commonBigrams = commonBigrams,
                learningEngine = learningEngine,
                bookScriptStore = bookScriptStore,
                customAdRules = customAdRules,
                adWhitelist = adWhitelist,
                lastScannedIndex = book.legadoLastChapterIndex,
                isCancelled = isCancelled,
                onProgress = onProgress
            )
        }

        runCatching {
            onProgress(
                ScanProgress(
                    stage = "读取本地原书",
                    progress = 0.06f,
                    detail = "正在按章节解析《${book.title}》...",
                    canStopEarly = true
                )
            )
            val tmpFile = File.createTempFile("export_src_${book.id}_", ".txt", context.cacheDir)
            try {
                val cachedParaFile = File(context.cacheDir, "preload_book_${book.id}.txt")
                val sourceParaFile = if (cachedParaFile.exists() && cachedParaFile.length() > 0L) {
                    cachedParaFile
                } else {
                    val uriStr = book.sourceUri.trim()
                    val uri = runCatching { Uri.parse(uriStr) }.getOrNull()
                        ?.takeIf { it.scheme.equals("content", ignoreCase = true) }
                        ?: throw IllegalStateException("该本地书籍尚未关联有效原书文件，请先点击「重新关联原文」")
                    val extracted = context.contentResolver.openInputStream(uri)?.use { stream ->
                        tmpFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                            TextExtractor.extract(book.fileName, stream) { para ->
                                writer.write(para)
                                writer.newLine()
                            }
                        }
                        true
                    } ?: false
                    if (!extracted || tmpFile.length() == 0L) {
                        throw IllegalStateException("原书文件读取失败或内容为空，请重新关联原书")
                    }
                    tmpFile
                }

                val index = BookChapterLocator.indexParagraphFile(sourceParaFile)
                if (index.chapters.isEmpty()) {
                    throw IllegalStateException("未在原书中解析到有效章节内容")
                }

                val selectedSpans = when (options.rangeMode) {
                    LegadoRangeMode.CUSTOM -> {
                        val s = (options.customStartOneBased - 1).coerceIn(0, index.chapters.lastIndex)
                        val e = (options.customEndOneBased - 1).coerceIn(0, index.chapters.lastIndex)
                        val lo = minOf(s, e)
                        val hi = maxOf(s, e)
                        index.chapters.subList(lo, hi + 1).mapIndexed { offset, span -> (lo + offset + 1) to span }
                    }
                    else -> index.chapters.mapIndexed { idx, span -> (idx + 1) to span }
                }

                val chapters = ArrayList<ExportedChapter>(selectedSpans.size)
                var stoppedEarly = false
                for ((i, pair) in selectedSpans.withIndex()) {
                    coroutineContext.ensureActive()
                    if (isCancelled()) {
                        stoppedEarly = true
                        break
                    }
                    val (chapNo, span) = pair
                    val paras = readLinesRange(sourceParaFile, span.startLine, span.endLineExclusive)
                    // 若首行正是章节标题，从正文段落列表中剥离避免重复
                    val bodyParas = if (paras.isNotEmpty() && paras.first().trim() == span.title.trim()) {
                        paras.drop(1)
                    } else {
                        paras
                    }
                    if (bodyParas.isNotEmpty()) {
                        chapters.add(
                            ExportedChapter(
                                chapterIndexOneBased = chapNo,
                                title = span.title.ifBlank { "第${chapNo}章" },
                                paragraphs = bodyParas
                            )
                        )
                    }
                    if (i % 40 == 0) {
                        onProgress(
                            ScanProgress(
                                stage = "解析章节正文 (${i + 1}/${selectedSpans.size})",
                                progress = 0.08f + 0.30f * ((i + 1).toFloat() / selectedSpans.size.coerceAtLeast(1)),
                                detail = span.title,
                                canStopEarly = true
                            )
                        )
                    }
                }
                if (chapters.isEmpty()) {
                    throw IllegalStateException("所选范围内没有可导出的正文段落")
                }

                finalizeExportArtifact(
                    context = context,
                    bookTitle = book.title,
                    author = "",
                    chapters = chapters,
                    failedChapters = 0,
                    stoppedEarly = stoppedEarly,
                    options = options,
                    stateMachineModelData = stateMachineModelData,
                    roleRegistry = roleRegistry,
                    rolesForYaml = rolesForYaml,
                    genericRolesForYaml = genericRolesForYaml,
                    proxySettings = proxySettings,
                    commonBigrams = commonBigrams,
                    learningEngine = learningEngine,
                    bookScriptStore = bookScriptStore,
                    customAdRules = customAdRules,
                    adWhitelist = adWhitelist,
                    baseProgress = 0.40f,
                    onProgress = onProgress
                )
            } finally {
                runCatching { tmpFile.delete() }
            }
        }
    }

    private suspend fun finalizeExportArtifact(
        context: Context,
        bookTitle: String,
        author: String,
        chapters: List<ExportedChapter>,
        failedChapters: Int,
        stoppedEarly: Boolean,
        options: BookExportOptions,
        stateMachineModelData: NerModelData,
        roleRegistry: RoleRegistry,
        rolesForYaml: List<RoleItem>,
        genericRolesForYaml: List<RoleItem>,
        proxySettings: ProxySettings,
        commonBigrams: Set<String>,
        learningEngine: CorrectionLearningEngine?,
        bookScriptStore: BookScriptStore?,
        customAdRules: List<CustomAdFilterRule>,
        adWhitelist: List<AdWhitelistEntry>,
        baseProgress: Float,
        onProgress: (ScanProgress) -> Unit
    ): BookExportResult {
        val safeTitle = sanitizeFileName(bookTitle).ifBlank { "未命名小说" }
        // 输出到 filesDir/exports/ 以严格匹配 res/xml/file_paths.xml 的 FileProvider 路径配置
        val exportDir = File(context.filesDir, "exports").apply { mkdirs() }
        val stamp = SimpleDateFormat("MMdd_HHmm", Locale.getDefault()).format(Date())
        val chaptersForTextExport = if (options.cleanAdAndTitleNoise) {
            cleanChaptersForExport(
                bookTitle = bookTitle,
                chapters = chapters,
                proxySettings = proxySettings,
                bookScriptStore = bookScriptStore,
                customAdRules = customAdRules,
                adWhitelist = adWhitelist
            )
        } else {
            chapters
        }

        return when (options.format) {
            BookExportFormat.TXT_ONLY -> {
                onProgress(ScanProgress("生成纯净 TXT", 0.92f, "正在写出 ${chaptersForTextExport.size} 章 UTF-8 正文..."))
                val fileName = "${safeTitle}.txt"
                val outFile = File(exportDir, "${safeTitle}_${stamp}.txt")
                outFile.writeText(buildPlainTxt(bookTitle, author, chaptersForTextExport), StandardCharsets.UTF_8)
                onProgress(ScanProgress("导出完成", 1f, "已生成 $fileName（${chaptersForTextExport.size} 章）"))
                BookExportResult(
                    outputFile = outFile,
                    suggestedFileName = fileName,
                    mimeType = "text/plain",
                    bookTitle = bookTitle,
                    exportedChapters = chaptersForTextExport.size,
                    failedChapters = failedChapters,
                    stoppedEarly = stoppedEarly
                )
            }

            BookExportFormat.EPUB_ONLY -> {
                onProgress(ScanProgress("构建标准 EPUB", 0.92f, "正在打包 ${chaptersForTextExport.size} 章目录与 XHTML..."))
                val fileName = "${safeTitle}.epub"
                val outFile = File(exportDir, "${safeTitle}_${stamp}.epub")
                outFile.writeBytes(buildEpubBytes(bookTitle, author, chaptersForTextExport))
                onProgress(ScanProgress("导出完成", 1f, "已生成 $fileName（${chaptersForTextExport.size} 章）"))
                BookExportResult(
                    outputFile = outFile,
                    suggestedFileName = fileName,
                    mimeType = "application/epub+zip",
                    bookTitle = bookTitle,
                    exportedChapters = chaptersForTextExport.size,
                    failedChapters = failedChapters,
                    stoppedEarly = stoppedEarly
                )
            }

            BookExportFormat.PREANNOTATE_BUNDLE -> {
                onProgress(
                    ScanProgress(
                        stage = "筛查疑难对话与可疑广告",
                        progress = baseProgress,
                        detail = "正在使用 App 真实切句器与广告过滤器高速定位疑难句..."
                    )
                )
                val analysis = analyzeHardDialogues(
                    bookTitle = bookTitle,
                    chapters = chapters,
                    stateMachineModelData = stateMachineModelData,
                    roleRegistry = roleRegistry,
                    proxySettings = proxySettings,
                    commonBigrams = commonBigrams,
                    learningEngine = learningEngine,
                    filterMode = options.filterMode,
                    includeNoiseSuspects = options.includeNoiseSuspectsForPreannotate,
                    bookScriptStore = bookScriptStore,
                    customAdRules = customAdRules,
                    adWhitelist = adWhitelist
                ) { done, total ->
                    if (done % 25 == 0 || done == total) {
                        val ratio = done.toFloat() / total.coerceAtLeast(1)
                        onProgress(
                            ScanProgress(
                                stage = "筛查疑难对话 ($done/$total 章)",
                                progress = (baseProgress + (0.92f - baseProgress) * ratio).coerceAtMost(0.92f),
                                detail = "正在计算段落/台词双指纹、候选角色与灰色可疑片段..."
                            )
                        )
                    }
                }

                onProgress(
                    ScanProgress(
                        stage = "打包预标注素材包",
                        progress = 0.94f,
                        detail = "疑难句 ${analysis.totalHardDialogues} 条 · 可疑广告 ${analysis.totalNoiseSuspects} 条，正在写入 ZIP..."
                    )
                )

                val fileName = "${safeTitle}_预标注素材包.zip"
                val outFile = File(exportDir, "${safeTitle}_preannotate_${stamp}.zip")
                val rolesYaml = if (options.bundleIncludeRoles && (rolesForYaml.isNotEmpty() || genericRolesForYaml.isNotEmpty())) {
                    MultiTtsExporter.buildRolesYaml(bookTitle, rolesForYaml, genericRolesForYaml)
                } else null

                writePreannotateBundleZip(
                    outputFile = outFile,
                    bookTitle = bookTitle,
                    author = author,
                    chapters = chaptersForTextExport,
                    analysis = analysis,
                    options = options,
                    rolesYaml = rolesYaml
                )

                onProgress(
                    ScanProgress(
                        stage = "导出完成",
                        progress = 1f,
                        detail = "已打包 ${chapters.size} 章 · 疑难句 ${analysis.totalHardDialogues}/${analysis.totalDialogues} · 可疑广告 ${analysis.totalNoiseSuspects}"
                    )
                )
                BookExportResult(
                    outputFile = outFile,
                    suggestedFileName = fileName,
                    mimeType = "application/zip",
                    bookTitle = bookTitle,
                    exportedChapters = chapters.size,
                    failedChapters = failedChapters,
                    totalDialogues = analysis.totalDialogues,
                    hardDialogues = analysis.totalHardDialogues,
                    suspectNoiseCount = analysis.totalNoiseSuspects,
                    stoppedEarly = stoppedEarly
                )
            }
        }
    }

    /** 导出 TXT / EPUB 前按高置信规则 + 已导入预标注指令同步净化章节标题与正文段落 */
    internal fun cleanChaptersForExport(
        bookTitle: String,
        chapters: List<ExportedChapter>,
        proxySettings: ProxySettings,
        bookScriptStore: BookScriptStore? = null,
        customAdRules: List<CustomAdFilterRule> = emptyList(),
        adWhitelist: List<AdWhitelistEntry> = emptyList()
    ): List<ExportedChapter> {
        val safeBook = BookScriptStore.normalizeBookKey(bookTitle).ifBlank { bookTitle }
        return chapters.map { ch ->
            val cleanedTitle = AdAndNoiseFilterEngine.cleanChapterTitle(ch.title, proxySettings)
            val cleanedParas = ArrayList<String>(ch.paragraphs.size)
            for (rawPara in ch.paragraphs) {
                val trimmed = rawPara.trim()
                if (trimmed.isEmpty()) continue
                val scriptDir = bookScriptStore?.lookupCleanDirective(safeBook, trimmed)
                val res = AdAndNoiseFilterEngine.evaluateParagraph(
                    rawParagraph = trimmed,
                    settings = proxySettings,
                    customRules = customAdRules,
                    whitelist = adWhitelist,
                    scriptDirective = scriptDir
                )
                if (res.action == NoiseAction.SKIP || res.cleanedText.isBlank()) continue
                cleanedParas.add(res.cleanedText)
            }
            ch.copy(title = cleanedTitle, paragraphs = cleanedParas)
        }
    }

    /**
     * 使用 App 真实 `TextSegmenter` + 隔离 `DialogueStateMachine` 对全部章节做高速纯规则初筛，
     * 精确定位疑难对话/心理独白、预计算 `p`/`u` 指纹并构造原位标记段落。
     */
    fun analyzeHardDialogues(
        bookTitle: String,
        chapters: List<ExportedChapter>,
        stateMachineModelData: NerModelData,
        roleRegistry: RoleRegistry,
        proxySettings: ProxySettings = ProxySettings(),
        commonBigrams: Set<String> = emptySet(),
        learningEngine: CorrectionLearningEngine? = null,
        filterMode: HardDialogueFilterMode = HardDialogueFilterMode.STRICT_SAFE,
        includeNoiseSuspects: Boolean = true,
        bookScriptStore: BookScriptStore? = null,
        customAdRules: List<CustomAdFilterRule> = emptyList(),
        adWhitelist: List<AdWhitelistEntry> = emptyList(),
        onChapterProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): HardDialogueAnalysisSummary {
        val safeBook = BookScriptStore.normalizeBookKey(bookTitle).ifBlank { bookTitle.ifBlank { "默认小说" } }
        val isolatedSm = DialogueStateMachine(stateMachineModelData, roleRegistry).apply {
            this.commonBigrams = commonBigrams
            this.learningEngine = learningEngine
        }

        val chapterAnalyses = ArrayList<ChapterHardDialogueAnalysis>(chapters.size)
        var grandTotalDialogues = 0
        var grandTotalHard = 0
        var grandTotalNoiseSuspects = 0

        for ((chIdx, chapter) in chapters.withIndex()) {
            val paras = chapter.paragraphs
            val markedParagraphs = ArrayList<String>(paras.size)
            val hardItems = ArrayList<HardDialogueItem>()
            val itemsByPara = LinkedHashMap<Int, MutableList<HardDialogueItem>>()
            val noiseSuspects = ArrayList<SuspectNoiseItem>()
            val noiseByPara = LinkedHashMap<Int, SuspectNoiseItem>()
            var chapTotalDialogues = 0
            var hardSeq = 0
            var noiseSeq = 0
            var lastCleanParagraph = ""

            for (pIdx in paras.indices) {
                val rawPara = paras[pIdx].trim()
                if (rawPara.isEmpty()) {
                    markedParagraphs.add("")
                    continue
                }

                val rawPHash = BookScriptStore.paragraphFingerprint(rawPara)
                val isBoundary = pIdx <= 1 || pIdx >= paras.lastIndex - 2
                val existingClean = bookScriptStore?.lookupCleanDirective(safeBook, rawPara)
                val noiseRes = AdAndNoiseFilterEngine.evaluateParagraph(
                    rawParagraph = rawPara,
                    settings = proxySettings,
                    customRules = customAdRules,
                    whitelist = adWhitelist,
                    scriptDirective = existingClean,
                    isChapterBoundary = isBoundary
                )

                // 高置信整段广告/作者话术直接本地过滤，不占大模型 Token 也不污染对话状态机
                if (noiseRes.action == NoiseAction.SKIP || noiseRes.cleanedText.isBlank()) {
                    markedParagraphs.add("")
                    continue
                }

                // 灰色难分清片段：记录独立标记 [#N章.序|p...]，由大模型做三态裁决（KEEP / SKIP / DEL）
                var noisePrefix = ""
                if (includeNoiseSuspects && existingClean == null && noiseRes.isSuspectForReview && rawPHash.isNotEmpty()) {
                    noiseSeq++
                    val nId = "N${chapter.chapterIndexOneBased}.$noiseSeq"
                    val nItem = SuspectNoiseItem(
                        id = nId,
                        chapterIndexOneBased = chapter.chapterIndexOneBased,
                        chapterTitle = chapter.title,
                        paragraphIndexOneBased = pIdx + 1,
                        paragraphHash = rawPHash,
                        rawText = rawPara,
                        suspectReason = noiseRes.suspectReason.ifBlank { "疑似非正文" }
                    )
                    noiseSuspects.add(nItem)
                    noiseByPara[pIdx] = nItem
                    noisePrefix = "[#$nId|$rawPHash]"
                }

                val para = noiseRes.cleanedText
                val prevPHash = if (lastCleanParagraph.isNotEmpty()) {
                    BookScriptStore.prevParagraphFingerprint(lastCleanParagraph)
                } else {
                    ""
                }
                val lookahead = paras.getOrNull(pIdx + 1)
                val rawSegs = TextSegmenter.segmentParagraph(
                    paragraph = para,
                    enableSystemVoice = proxySettings.enableSystemVoice,
                    enableThoughtAttribution = proxySettings.enableThoughtAttribution,
                    enableNestedQuoteIsolation = proxySettings.enableNestedQuoteIsolation,
                    enableProsodyProtection = proxySettings.enableProsodyProtection
                ).filter { it.type != SegmentType.SOUND_EFFECT }
                    .mapIndexed { i, seg -> seg.copy(indexInParagraph = i) }

                if (rawSegs.isEmpty()) {
                    markedParagraphs.add(if (noisePrefix.isNotEmpty()) "$noisePrefix$rawPara" else para)
                    if (para.isNotBlank() && !com.multitts.assigner.proxy.attribution.AttributionCoordinator.isLikelyChapterHeading(para)) {
                        lastCleanParagraph = para
                    }
                    continue
                }

                val smResults = isolatedSm.processParagraph(
                    bookKey = safeBook,
                    paragraph = para,
                    segments = rawSegs,
                    lookaheadParagraph = lookahead,
                    enableFirstPersonProtagonist = proxySettings.enableFirstPersonProtagonist,
                    enableThoughtAttribution = proxySettings.enableThoughtAttribution
                )

                val pHash = BookScriptStore.paragraphFingerprint(para)
                val paraHardItems = ArrayList<HardDialogueItem>()
                val markerBySegmentIndex = HashMap<Int, String>()

                for (smRes in smResults) {
                    val seg = smRes.segment
                    if (seg.type != SegmentType.DIALOGUE && seg.type != SegmentType.THOUGHT) continue
                    chapTotalDialogues++

                    val isHard = shouldIncludeAsHard(smRes, filterMode)
                    if (!isHard) continue

                    hardSeq++
                    val id = "${chapter.chapterIndexOneBased}.$hardSeq"
                    val typeTag = if (seg.type == SegmentType.THOUGHT) "T" else "D"
                    val uHash = BookScriptStore.utteranceFingerprint(seg.text)
                    val castSnap = isolatedSm.getActiveCastSnapshot(safeBook)
                        .take(6)
                        .map { it.name }
                    val extraCands = smRes.candidateScores.keys.filter { !it.startsWith("__") }
                    val mergedCands = (castSnap + extraCands).distinct().take(8)

                    val item = HardDialogueItem(
                        id = id,
                        chapterIndexOneBased = chapter.chapterIndexOneBased,
                        chapterTitle = chapter.title,
                        paragraphIndexOneBased = pIdx + 1,
                        seqInChapter = hardSeq,
                        segmentIndexInParagraph = seg.indexInParagraph,
                        utterance = seg.text,
                        segmentType = if (seg.type == SegmentType.THOUGHT) "THOUGHT" else "DIALOGUE",
                        paragraphHash = pHash,
                        utteranceHash = uHash,
                        smSpeaker = smRes.speakerKey,
                        smConfidence = smRes.confidence,
                        smReason = smRes.reason,
                        activeCandidates = mergedCands,
                        prevParagraphHash = prevPHash
                    )
                    hardItems.add(item)
                    paraHardItems.add(item)
                    markerBySegmentIndex[seg.indexInParagraph] = "[#$id:$typeTag|$pHash|$uHash]"
                }

                val baseMarked = if (paraHardItems.isEmpty()) {
                    if (noisePrefix.isNotEmpty()) rawPara else para
                } else {
                    itemsByPara[pIdx] = paraHardItems
                    injectMarkersIntoParagraph(para, rawSegs, markerBySegmentIndex)
                }
                markedParagraphs.add(if (noisePrefix.isNotEmpty()) "$noisePrefix$baseMarked" else baseMarked)
                if (para.isNotBlank() && !com.multitts.assigner.proxy.attribution.AttributionCoordinator.isLikelyChapterHeading(para)) {
                    lastCleanParagraph = para
                }
            }

            grandTotalDialogues += chapTotalDialogues
            grandTotalHard += hardItems.size
            grandTotalNoiseSuspects += noiseSuspects.size
            chapterAnalyses.add(
                ChapterHardDialogueAnalysis(
                    chapter = chapter,
                    totalDialogues = chapTotalDialogues,
                    hardItems = hardItems,
                    markedParagraphs = markedParagraphs,
                    itemsByParagraphZeroBased = itemsByPara,
                    noiseSuspects = noiseSuspects,
                    noiseSuspectsByParagraphZeroBased = noiseByPara
                )
            )
            onChapterProgress(chIdx + 1, chapters.size)
        }

        return HardDialogueAnalysisSummary(
            bookTitle = bookTitle,
            filterMode = filterMode,
            chapters = chapterAnalyses,
            totalDialogues = grandTotalDialogues,
            totalHardDialogues = grandTotalHard,
            totalNoiseSuspects = grandTotalNoiseSuspects
        )
    }

    internal fun shouldIncludeAsHard(
        smRes: DialogueStateMachine.StateAttributionResult,
        mode: HardDialogueFilterMode
    ): Boolean {
        val segType = smRes.segment.type
        if (segType != SegmentType.DIALOGUE && segType != SegmentType.THOUGHT) return false
        return when (mode) {
            HardDialogueFilterMode.ALL_DIALOGUES -> true
            HardDialogueFilterMode.HARD_ONLY -> {
                smRes.isAmbiguous ||
                    segType == SegmentType.THOUGHT ||
                    smRes.speakerKey == SpecialRoles.PASSERBY_KEY ||
                    smRes.speakerKey.startsWith("__UNKNOWN")
            }
            HardDialogueFilterMode.STRICT_SAFE -> {
                val isExplicitHighConf = segType == SegmentType.DIALOGUE &&
                    !smRes.isAmbiguous &&
                    smRes.confidence >= 0.90 &&
                    smRes.speakerKey != SpecialRoles.PASSERBY_KEY &&
                    !smRes.speakerKey.startsWith("__UNKNOWN") &&
                    (
                        smRes.reason.startsWith("L1前置显式说话人") ||
                            smRes.reason.startsWith("L1后置显式说话人") ||
                            smRes.reason.startsWith("相邻双引号同组继承")
                        )
                !isExplicitHighConf
            }
        }
    }

    /**
     * 在原段落中把 `[#id:D|p...|u...]` 精准插入到对应切句文本紧前方，完整保留原文所有标点与引号。
     */
    internal fun injectMarkersIntoParagraph(
        paragraph: String,
        segments: List<com.multitts.assigner.proxy.compat.UtteranceSegment>,
        markerBySegmentIndex: Map<Int, String>
    ): String {
        if (markerBySegmentIndex.isEmpty()) return paragraph
        val sb = StringBuilder(paragraph.length + markerBySegmentIndex.size * 36)
        var cursor = 0
        for (seg in segments) {
            val marker = markerBySegmentIndex[seg.indexInParagraph]
            val probe = seg.text.trim()
            if (probe.isEmpty()) continue
            val hitPos = paragraph.indexOf(probe, startIndex = cursor)
            if (hitPos >= 0) {
                if (marker != null) {
                    // 若前面紧贴开引号，把标记放到开引号前更直观
                    val insertPos = if (hitPos > cursor && paragraph[hitPos - 1] in charArrayOf('“', '"', '「', '『', '‘', '\'')) {
                        hitPos - 1
                    } else {
                        hitPos
                    }
                    sb.append(paragraph, cursor, insertPos)
                    sb.append(marker)
                    sb.append(paragraph, insertPos, hitPos + probe.length)
                } else {
                    sb.append(paragraph, cursor, hitPos + probe.length)
                }
                cursor = hitPos + probe.length
            } else if (marker != null) {
                sb.append(marker)
            }
        }
        if (cursor < paragraph.length) {
            sb.append(paragraph, cursor, paragraph.length)
        }
        return sb.toString()
    }

    /**
     * 内嵌于每份定位文件开头的开箱即用 AI 提示词与 Schema v2 输出规范，
     * 方便用户将单个定位文件直接拖给大模型即可开标，无需额外复制提示词。
     */
    private fun buildEmbeddedPromptHeader(
        bookTitle: String,
        layoutLabel: String,
        filterLabel: String,
        totalChapters: Int,
        totalDialogues: Int,
        totalHardDialogues: Int,
        totalNoiseSuspects: Int,
        savedPct: Int?
    ): String {
        val skipNote = if (savedPct != null) "（已跳过 $savedPct% 明确显式句）" else ""
        val noiseNote = if (totalNoiseSuspects > 0) " | 灰色可疑广告/非正文待审 $totalNoiseSuspects 条" else ""
        return """================================================================================
【给 AI 的直接任务指令（请先通读再开始标注）】
你正在为听书 App（MultiTTS 听书助手 v8.0.4+）执行小说《$bookTitle》的对白/心理独白归属与可疑广告甄别预标注。
- 定位文件版本：$layoutLabel | 筛选档位：$filterLabel
- 统计范围：共 $totalChapters 章 | 总对白/独白 $totalDialogues 条 | 本文件待标 $totalHardDialogues 条$skipNote$noiseNote

【核心标注规则（强约束）】
1. 严禁调用任何外部 CLI 或本地小模型（如 Ollama / 本地 GGUF）代判说话人；必须由当前对话中的你亲自通读完整上下文直接裁决。Python 仅用于确定性任务（按章切批、零漏标校验、单章断点与原子合并打包）。
2. 对白/独白标记：仅需为带 `[#章.序:D|p...|u...]`（对白）或 `[#章.序:T|p...|u...]`（心理独白）的句子判定说话人；未带标记的段落直接忽略，不要重新切句、不要改动或省略任何一条标记。
3. 具名角色优先：若有配套 `roles.yaml`，说话人必须严格使用其 `name` 标准原名，把别名/绰号/职务归并回标准原名，并保持跨章身份一致。
4. 未具名龙套：按年龄性别映射至通用池（青年男 / 中年男 / 老年男 / 男童 / 青年女 / 中年女 / 老年女 / 女童），禁止自造普通路人姓名。
5. 论坛/评论/群聊匿名多路发言：按 `网友1`、`网友2`、`网友3`…独立编号，同一发言人保持编号一致。
6. 纯拟声词/音效/无语义碎片（如“砰”“哐当”“……”）归 `__NARRATOR__`；信件/日记/公告/短信等书面非人声文本使用简洁自定义名（如 `公告`、`短信`），勿用 `__SYSTEM__`。
7. 心理独白（`:T`）归思考者本人；状态机初猜仅供参考，请结合完整上下文独立裁决。
8. 灰色可疑广告/非正文标记 `[#N章.序|p...]`（高置信广告已由本地规则自动跳过，这里仅列出难分清是否属原文的灰色片段）：请结合剧情给出三态裁决之一：
   - `KEEP`：属正常小说剧情/台词/描写（如剧情内角色提到某网站），保留朗读；
   - `SKIP`：整段均为广告链接、作者感言、求票或感谢打赏，整段跳过；
   - `DEL:待删原文子串`（多处用 `||` 分隔，必须精确照抄原文连续子串）：仅删去段内夹杂的局部广告/尾巴，保留同段正文。

【两种直接可导入 App 的输出方式（二选一）】
方式 A · 本地 Agent 推荐（配合素材包内 `pack_v2_script.py`，体积最小、零漏标）：
  在同一个 `answers.tsv` 中输出极简清单：
  - 对白行：`章.序<TAB>说话人`（如 `1.3\t杨间`）
  - 可疑噪声行：`N章.序<TAB>KEEP` 或 `N章.序<TAB>SKIP` 或 `N章.序<TAB>DEL:要删的广告子串`
  再运行：`python pack_v2_script.py --index hard_index.json --answers answers.tsv --model AI_MODEL --out ${sanitizeFileName(bookTitle)}_script.json.gz`
  或直接输出 Schema v2 无缩进 JSON / `.json.gz`（含可选顶层清洗表 `c`）：
  {"v":2,"b":"$bookTitle","m":"AI_MODEL","d":"AI_DIRECT","s":["主角名","青年男"],"e":{"1":[["p8f3a1c20b4e","u7d219e4a10f",0]]},"c":{"p1a2b3c4d5e6":"S","p2b3c4d5e6f7":["D","请记住本书首发域名：www.xxx.cc。"]}}
方式 B · 网页聊天框零脚本直导（复制保存为 `.txt` 即可直接导入 App）：
  首行写 `# book: $bookTitle`，随后每行输出 `章号<TAB>p指纹<TAB>u指纹<TAB>说话人`（心理独白行尾追加 `<TAB>T`），可疑噪声行写 `p指纹<TAB>KEEP|SKIP|DEL:待删子串`。
- 禁止出现 `"SM_FALLBACK"`；原样复用标记中的 `p...` 和 `u...` 指纹，绝不改动。
================================================================================

"""
    }

    /**
     * 模式 1：生成「精简上下文块」疑难对话定位文件（`hard_dialogues_compact.txt`）。
     * 自动合并相邻疑难段为连续剧情块，文首自带 AI 提示词与 v2 规范，附带前 N 段 / 后 M 段原文、精确原文坐标与候选角色提示。
     */
    fun renderCompactContextReport(
        summary: HardDialogueAnalysisSummary,
        contextBefore: Int = 4,
        contextAfter: Int = 2
    ): String {
        val sb = StringBuilder(summary.totalHardDialogues * 180 + 4096)
        val savedPct = if (summary.totalDialogues > 0) {
            ((summary.totalDialogues - summary.totalHardDialogues) * 100 / summary.totalDialogues).coerceIn(0, 100)
        } else 0
        sb.append(
            buildEmbeddedPromptHeader(
                bookTitle = summary.bookTitle,
                layoutLabel = "精简上下文块版",
                filterLabel = summary.filterMode.label,
                totalChapters = summary.chapters.size,
                totalDialogues = summary.totalDialogues,
                totalHardDialogues = summary.totalHardDialogues,
                totalNoiseSuspects = summary.totalNoiseSuspects,
                savedPct = savedPct
            )
        )

        for (chAna in summary.chapters) {
            if (chAna.hardItems.isEmpty() && chAna.noiseSuspects.isEmpty()) continue
            val ch = chAna.chapter
            sb.append("========== 第").append(ch.chapterIndexOneBased).append("章 ")
                .append(ch.title).append(" （待标 ").append(chAna.hardItems.size)
                .append(" / 共 ").append(chAna.totalDialogues).append(" 句")
            if (chAna.noiseSuspects.isNotEmpty()) {
                sb.append(" | 可疑广告 ").append(chAna.noiseSuspects.size).append(" 条")
            }
            sb.append("） ==========\n")

            val targetParaIndices = (chAna.itemsByParagraphZeroBased.keys + chAna.noiseSuspectsByParagraphZeroBased.keys)
                .distinct()
                .sorted()
            val mergedWindows = ArrayList<IntRange>()
            for (pIdx in targetParaIndices) {
                val start = (pIdx - contextBefore).coerceAtLeast(0)
                val end = (pIdx + contextAfter).coerceAtMost(ch.paragraphs.lastIndex)
                if (mergedWindows.isNotEmpty() && start <= mergedWindows.last().last + 1) {
                    val prev = mergedWindows.removeAt(mergedWindows.lastIndex)
                    mergedWindows.add(prev.first..maxOf(prev.last, end))
                } else {
                    mergedWindows.add(start..end)
                }
            }

            mergedWindows.forEachIndexed { wIdx, win ->
                val itemsInWin = ArrayList<HardDialogueItem>()
                val noiseInWin = ArrayList<SuspectNoiseItem>()
                val candsInWin = LinkedHashSet<String>()
                for (p in win) {
                    chAna.itemsByParagraphZeroBased[p]?.forEach { item ->
                        itemsInWin.add(item)
                        candsInWin.addAll(item.activeCandidates)
                    }
                    chAna.noiseSuspectsByParagraphZeroBased[p]?.let { noiseInWin.add(it) }
                }
                sb.append("--- [块 ").append(wIdx + 1)
                    .append(" | 坐标: 第").append(ch.chapterIndexOneBased).append("章 P")
                    .append(win.first + 1).append("~P").append(win.last + 1)
                if (candsInWin.isNotEmpty()) {
                    sb.append(" | 在场候选: ").append(candsInWin.take(8).joinToString("、"))
                }
                sb.append("] ---\n")

                for (p in win) {
                    val line = chAna.markedParagraphs.getOrNull(p).orEmpty()
                    if (line.isNotBlank()) {
                        sb.append("[P").append(p + 1).append("] ").append(line).append('\n')
                    }
                }
                if (itemsInWin.isNotEmpty()) {
                    sb.append("> 状态机初猜: ")
                    sb.append(
                        itemsInWin.joinToString(" ; ") { item ->
                            val t = if (item.segmentType == "THOUGHT") "T" else "D"
                            val pct = (item.smConfidence * 100).toInt()
                            "#${item.id}($t)=${item.smSpeaker}(${pct}%·${item.smReason.take(18)})"
                        }
                    )
                    sb.append('\n')
                }
                if (noiseInWin.isNotEmpty()) {
                    sb.append("> 可疑非正文待审(KEEP/SKIP/DEL): ")
                    sb.append(
                        noiseInWin.joinToString(" ; ") { n ->
                            "#${n.id}(P${n.paragraphIndexOneBased}·${n.suspectReason})"
                        }
                    )
                    sb.append('\n')
                }
                sb.append('\n')
            }
        }
        return sb.toString()
    }

    /**
     * 模式 2：生成「全文原位标记」疑难对话定位文件（`hard_dialogues_fulltext.txt`）。
     * 文首自带 AI 提示词与按章疑难 ID 快速索引表，正文完整保留每章段落并在疑难句原位插入标记。
     */
    fun renderFulltextMarkedReport(summary: HardDialogueAnalysisSummary): String {
        val sb = StringBuilder(summary.chapters.sumOf { it.chapter.paragraphs.sumOf { p -> p.length + 12 } } + 6144)
        val savedPct = if (summary.totalDialogues > 0) {
            ((summary.totalDialogues - summary.totalHardDialogues) * 100 / summary.totalDialogues).coerceIn(0, 100)
        } else 0
        sb.append(
            buildEmbeddedPromptHeader(
                bookTitle = summary.bookTitle,
                layoutLabel = "全文原位标记版",
                filterLabel = summary.filterMode.label,
                totalChapters = summary.chapters.size,
                totalDialogues = summary.totalDialogues,
                totalHardDialogues = summary.totalHardDialogues,
                totalNoiseSuspects = summary.totalNoiseSuspects,
                savedPct = savedPct
            )
        )

        sb.append("## 快速定位索引（按章列出全部待标疑难句与灰色可疑片段）\n")
        for (chAna in summary.chapters) {
            if (chAna.hardItems.isEmpty() && chAna.noiseSuspects.isEmpty()) continue
            sb.append("- 第").append(chAna.chapter.chapterIndexOneBased).append("章 ")
                .append(chAna.chapter.title).append(" (对白").append(chAna.hardItems.size).append("条")
            if (chAna.noiseSuspects.isNotEmpty()) {
                sb.append("/可疑").append(chAna.noiseSuspects.size).append("条")
            }
            sb.append("): ")
            val allTags = chAna.hardItems.map { "#${it.id}(P${it.paragraphIndexOneBased})" } +
                chAna.noiseSuspects.map { "#${it.id}(P${it.paragraphIndexOneBased})" }
            sb.append(allTags.joinToString(", ")).append('\n')
        }
        sb.append("\n## 全文正文（原位标记）\n\n")

        for (chAna in summary.chapters) {
            val ch = chAna.chapter
            sb.append("########## 第").append(ch.chapterIndexOneBased).append("章 ")
                .append(ch.title).append(" （待标 ").append(chAna.hardItems.size)
                .append(" / 共 ").append(chAna.totalDialogues).append(" 句")
            if (chAna.noiseSuspects.isNotEmpty()) {
                sb.append(" | 可疑 ").append(chAna.noiseSuspects.size).append(" 条")
            }
            sb.append("） ##########\n")
            for (pIdx in chAna.markedParagraphs.indices) {
                val line = chAna.markedParagraphs[pIdx]
                if (line.isBlank()) continue
                sb.append("[P").append(pIdx + 1).append("] ").append(line).append('\n')
                val items = chAna.itemsByParagraphZeroBased[pIdx]
                if (!items.isNullOrEmpty()) {
                    val cands = items.flatMap { it.activeCandidates }.distinct().take(6)
                    sb.append("  > 提示: ")
                    sb.append(
                        items.joinToString(" ; ") { it ->
                            "#${it.id}=${it.smSpeaker}(${(it.smConfidence * 100).toInt()}%)"
                        }
                    )
                    if (cands.isNotEmpty()) {
                        sb.append(" | 候选: ").append(cands.joinToString("、"))
                    }
                    sb.append('\n')
                }
                val noise = chAna.noiseSuspectsByParagraphZeroBased[pIdx]
                if (noise != null) {
                    sb.append("  > 可疑待审: #").append(noise.id).append(" (").append(noise.suspectReason)
                        .append(") -> 输出 KEEP / SKIP / DEL:待删子串\n")
                }
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /**
     * 生成轻量机器索引 `hard_index.json`，便于外部 Python 工具零误差校验漏标与直接组装 v2 剧本。
     */
    fun buildHardIndexJson(summary: HardDialogueAnalysisSummary): String {
        val root = buildJsonObject {
            put("v", 2)
            put("bookTitle", summary.bookTitle)
            put("filterMode", summary.filterMode.name)
            put("totalChapters", summary.chapters.size)
            put("totalDialogues", summary.totalDialogues)
            put("totalHardDialogues", summary.totalHardDialogues)
            put("totalNoiseSuspects", summary.totalNoiseSuspects)
            put("chapters", buildJsonArray {
                for (chAna in summary.chapters) {
                    if (chAna.hardItems.isEmpty() && chAna.noiseSuspects.isEmpty()) continue
                    add(buildJsonObject {
                        put("chapterIndex", chAna.chapter.chapterIndexOneBased)
                        put("title", chAna.chapter.title)
                        put("items", buildJsonArray {
                            for (item in chAna.hardItems) {
                                add(buildJsonArray {
                                    add(JsonPrimitive(item.id))
                                    add(JsonPrimitive(item.paragraphHash))
                                    add(JsonPrimitive(item.utteranceHash))
                                    add(JsonPrimitive(if (item.segmentType == "THOUGHT") 1 else 0))
                                    add(JsonPrimitive(item.paragraphIndexOneBased))
                                    add(JsonPrimitive(item.smSpeaker))
                                    if (item.prevParagraphHash.isNotEmpty()) {
                                        add(JsonPrimitive(item.prevParagraphHash))
                                    }
                                })
                            }
                        })
                        if (chAna.noiseSuspects.isNotEmpty()) {
                            put("noiseSuspects", buildJsonArray {
                                for (n in chAna.noiseSuspects) {
                                    add(buildJsonArray {
                                        add(JsonPrimitive(n.id))
                                        add(JsonPrimitive(n.paragraphHash))
                                        add(JsonPrimitive(n.paragraphIndexOneBased))
                                        add(JsonPrimitive(n.suspectReason))
                                    })
                                }
                            })
                        }
                    })
                }
            })
        }
        return compactJson.encodeToString(JsonObject.serializer(), root)
    }

    /**
     * 生成纯 UTF-8 正文 TXT（与阅读朗读正文 100% 同源）。
     */
    fun buildPlainTxt(
        bookTitle: String,
        author: String,
        chapters: List<ExportedChapter>
    ): String {
        val sb = StringBuilder(chapters.sumOf { ch -> ch.title.length + ch.paragraphs.sumOf { it.length + 2 } + 8 })
        if (bookTitle.isNotBlank()) {
            sb.append("《").append(bookTitle).append("》")
            if (author.isNotBlank()) sb.append(" 作者：").append(author)
            sb.append("\n\n")
        }
        for (ch in chapters) {
            sb.append(ch.title.ifBlank { "第${ch.chapterIndexOneBased}章" }).append("\n\n")
            for (p in ch.paragraphs) {
                val trimmed = p.trim()
                if (trimmed.isNotEmpty()) {
                    sb.append(trimmed).append('\n')
                }
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /**
     * 零外部依赖构建合法标准 EPUB 3/2 兼容电子书字节流：
     * - 首个 Entry 为未压缩（STORED）`mimetype`；
     * - 包含 `META-INF/container.xml`、`OEBPS/content.opf`、`OEBPS/toc.ncx`、`OEBPS/nav.xhtml` 与逐章 XHTML。
     */
    fun buildEpubBytes(
        bookTitle: String,
        author: String,
        chapters: List<ExportedChapter>
    ): ByteArray {
        val bookUid = "urn:uuid:${UUID.randomUUID()}"
        val safeTitle = escapeXml(bookTitle.ifBlank { "未命名小说" })
        val safeAuthor = escapeXml(author.ifBlank { "未知作者" })
        val modifiedIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date())

        val bos = ByteArrayOutputStream(chapters.size * 4096 + 8192)
        ZipOutputStream(BufferedOutputStream(bos)).use { zos ->
            // 1. mimetype 必须是第一个条目且使用 STORED 无压缩
            val mimeBytes = "application/epub+zip".toByteArray(StandardCharsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()

            // 2. META-INF/container.xml
            val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
""".trimIndent()
            writeZipTextEntry(zos, "META-INF/container.xml", containerXml)

            // 3. 逐章 XHTML
            val manifestItems = StringBuilder()
            val spineItems = StringBuilder()
            val ncxPoints = StringBuilder()
            val navLis = StringBuilder()

            chapters.forEachIndexed { idx, ch ->
                val num = idx + 1
                val fileName = "ch_%04d.xhtml".format(Locale.US, num)
                val itemId = "ch_$num"
                val chTitleEsc = escapeXml(ch.title.ifBlank { "第${ch.chapterIndexOneBased}章" })

                val xhtml = buildString(ch.paragraphs.sumOf { it.length + 12 } + 512) {
                    append("""<?xml version="1.0" encoding="UTF-8"?>""")
                    append('\n')
                    append("""<!DOCTYPE html>""")
                    append('\n')
                    append("""<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN" lang="zh-CN">""")
                    append('\n')
                    append("<head><meta charset=\"UTF-8\"/><title>").append(chTitleEsc).append("</title></head>\n")
                    append("<body>\n<h2>").append(chTitleEsc).append("</h2>\n")
                    for (p in ch.paragraphs) {
                        val t = p.trim()
                        if (t.isNotEmpty()) {
                            append("<p>").append(escapeXml(t)).append("</p>\n")
                        }
                    }
                    append("</body>\n</html>\n")
                }
                writeZipTextEntry(zos, "OEBPS/$fileName", xhtml)

                manifestItems.append("""    <item id="$itemId" href="$fileName" media-type="application/xhtml+xml"/>""").append('\n')
                spineItems.append("""    <itemref idref="$itemId"/>""").append('\n')
                ncxPoints.append(
                    """    <navPoint id="nav_$num" playOrder="$num"><navLabel><text>$chTitleEsc</text></navLabel><content src="$fileName"/></navPoint>"""
                ).append('\n')
                navLis.append("""      <li><a href="$fileName">$chTitleEsc</a></li>""").append('\n')
            }

            // 4. OEBPS/nav.xhtml
            val navXhtml = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="zh-CN">
<head><meta charset="UTF-8"/><title>目录 - $safeTitle</title></head>
<body>
  <nav epub:type="toc" id="toc">
    <h1>目录</h1>
    <ol>
$navLis    </ol>
  </nav>
</body>
</html>
"""
            writeZipTextEntry(zos, "OEBPS/nav.xhtml", navXhtml)

            // 5. OEBPS/toc.ncx
            val tocNcx = """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <head>
    <meta name="dtb:uid" content="$bookUid"/>
    <meta name="dtb:depth" content="1"/>
  </head>
  <docTitle><text>$safeTitle</text></docTitle>
  <navMap>
$ncxPoints  </navMap>
</ncx>
"""
            writeZipTextEntry(zos, "OEBPS/toc.ncx", tocNcx)

            // 6. OEBPS/content.opf
            val contentOpf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="BookId" xml:lang="zh-CN">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="BookId">$bookUid</dc:identifier>
    <dc:title>$safeTitle</dc:title>
    <dc:creator>$safeAuthor</dc:creator>
    <dc:language>zh-CN</dc:language>
    <meta property="dcterms:modified">$modifiedIso</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
$manifestItems  </manifest>
  <spine toc="ncx">
$spineItems  </spine>
</package>
"""
            writeZipTextEntry(zos, "OEBPS/content.opf", contentOpf)
        }
        return bos.toByteArray()
    }

    /**
     * 写出完整「预标注素材包 (.zip)」，支持按章分片并内置零依赖 Python 校验打包脚本 `pack_v2_script.py`。
     */
    fun writePreannotateBundleZip(
        outputFile: File,
        bookTitle: String,
        author: String,
        chapters: List<ExportedChapter>,
        analysis: HardDialogueAnalysisSummary,
        options: BookExportOptions,
        rolesYaml: String?
    ) {
        val safeTitle = sanitizeFileName(bookTitle).ifBlank { "book" }
        val includeCompact = options.layoutMode == HardDialogueLayoutMode.COMPACT_CONTEXT ||
            options.layoutMode == HardDialogueLayoutMode.BOTH
        val includeFulltext = options.layoutMode == HardDialogueLayoutMode.FULLTEXT_MARKED ||
            options.layoutMode == HardDialogueLayoutMode.BOTH

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
            if (options.bundleIncludeTxt) {
                writeZipTextEntry(zos, "${safeTitle}.txt", buildPlainTxt(bookTitle, author, chapters))
            }
            if (options.bundleIncludeEpub) {
                writeZipBytesEntry(zos, "${safeTitle}.epub", buildEpubBytes(bookTitle, author, chapters))
            }

            if (options.chunkSizeChapters > 0 && analysis.chapters.size > options.chunkSizeChapters) {
                val slices = analysis.chapters.chunked(options.chunkSizeChapters)
                for (slice in slices) {
                    val startCh = slice.first().chapter.chapterIndexOneBased
                    val endCh = slice.last().chapter.chapterIndexOneBased
                    val rangeTag = "ch%04d-%04d".format(Locale.US, startCh, endCh)
                    val subSummary = HardDialogueAnalysisSummary(
                        bookTitle = analysis.bookTitle,
                        filterMode = analysis.filterMode,
                        chapters = slice,
                        totalDialogues = slice.sumOf { it.totalDialogues },
                        totalHardDialogues = slice.sumOf { it.hardItems.size },
                        totalNoiseSuspects = slice.sumOf { it.noiseSuspects.size }
                    )
                    if (includeCompact) {
                        writeZipTextEntry(
                            zos,
                            "parts/hard_compact_${rangeTag}.txt",
                            renderCompactContextReport(
                                summary = subSummary,
                                contextBefore = options.contextBeforeParagraphs,
                                contextAfter = options.contextAfterParagraphs
                            )
                        )
                    }
                    if (includeFulltext) {
                        writeZipTextEntry(
                            zos,
                            "parts/hard_fulltext_${rangeTag}.txt",
                            renderFulltextMarkedReport(subSummary)
                        )
                    }
                }
            } else {
                if (includeCompact) {
                    writeZipTextEntry(
                        zos,
                        "hard_dialogues_compact.txt",
                        renderCompactContextReport(
                            summary = analysis,
                            contextBefore = options.contextBeforeParagraphs,
                            contextAfter = options.contextAfterParagraphs
                        )
                    )
                }
                if (includeFulltext) {
                    writeZipTextEntry(
                        zos,
                        "hard_dialogues_fulltext.txt",
                        renderFulltextMarkedReport(analysis)
                    )
                }
            }

            writeZipTextEntry(zos, "hard_index.json", buildHardIndexJson(analysis))
            writeZipTextEntry(zos, "pack_v2_script.py", buildPackV2PythonScript())
            if (!rolesYaml.isNullOrBlank()) {
                writeZipTextEntry(zos, "roles.yaml", rolesYaml)
            }
            writeZipTextEntry(zos, "PROMPT_AND_SPEC.md", buildBundlePromptAndSpec(bookTitle, analysis, options))
        }
    }

    /**
     * 内置于素材包的零依赖 Python 3 校验与 v2 打包脚本：
     * 读取 `hard_index.json` 与 AI 输出的一个或多个极简答案文件（每行 `章.序\t说话人` 或 `pHash\tuHash\t说话人`），
     * 执行零漏标/零重复/非法值校验，原子输出极简 Schema v2 `.json.gz` 或 `.json`。
     */
    fun buildPackV2PythonScript(): String = """#!/usr/bin/env python3
# -*- coding: utf-8 -*-
'''MultiTTS 听书助手 Schema v2 零漏标校验与压缩打包脚本（零第三方依赖）。

用法示例：
  python pack_v2_script.py --index hard_index.json --answers part1.tsv part2.tsv --model GEMINI --out book_script.json.gz
  python pack_v2_script.py --index hard_index.json --answers answers_dir/ --allow-partial --out partial_script.json.gz

答案文件每行支持以下任意格式（自动跳过空行与 # 注释行）：
  1) 极简对白 ID 映射：1.3<TAB>杨间        （也兼容 1#3<TAB>杨间 或 1.3<TAB>杨间<TAB>T）
  2) 对白双指纹直写：  p8f3a1c20b4e<TAB>u7d219e4a10f<TAB>杨间[<TAB>T]
  3) 可疑广告清洗 ID： N1.1<TAB>KEEP | SKIP | DEL:待删子串1||待删子串2 | SET:保留正文
  4) 可疑广告指纹直写：p8f3a1c20b4e<TAB>KEEP | SKIP | DEL:待删子串 | SET:保留正文
'''
import argparse, glob, gzip, json, os, sys, time

def collect_files(inputs):
    out = []
    for p in inputs:
        if os.path.isdir(p):
            for root, _, files in os.walk(p):
                for fn in sorted(files):
                    if fn.lower().endswith((".tsv", ".txt")):
                        out.append(os.path.join(root, fn))
        else:
            matched = sorted(glob.glob(p))
            out.extend(matched if matched else [p])
    return out

def parse_clean_cmd(cmd_str):
    t = cmd_str.strip()
    if not t:
        return None
    up = t.upper()
    if up in ("K", "KEEP"):
        return "K"
    if up in ("S", "SKIP"):
        return "S"
    if up.startswith("DEL:") or up.startswith("TRIM:"):
        payload = t.split(":", 1)[1].strip()
        subs = [s.strip() for s in payload.split("||") if s.strip()]
        return ["D"] + subs if subs else None
    if up.startswith("SET:") or up.startswith("REPLACE:"):
        payload = t.split(":", 1)[1].strip()
        return ["R", payload] if payload else "S"
    return None

def main():
    ap = argparse.ArgumentParser(description="校验并打包 MultiTTS Schema v2 预标注剧本（含可疑广告清洗表 c）")
    ap.add_argument("--index", default="hard_index.json", help="素材包内的 hard_index.json 路径")
    ap.add_argument("--answers", nargs="+", required=True, help="AI 产出的标注文件或目录（支持多个）")
    ap.add_argument("--model", default="EXTERNAL_AI", help="标注模型标识")
    ap.add_argument("--out", required=True, help="输出路径（.json.gz 自动 GZIP 压缩，.json 输出紧凑明文）")
    ap.add_argument("--allow-partial", action="store_true", help="允许仅打包已完成章节而不报全书漏标错误")
    args = ap.parse_args()

    with open(args.index, "r", encoding="utf-8") as f:
        idx_doc = json.load(f)

    book_title = idx_doc.get("bookTitle", "").strip()
    by_id = {}
    by_pair = {}
    noise_by_id = {}
    noise_by_phash = {}
    for ch in idx_doc.get("chapters", []):
        ci = int(ch["chapterIndex"])
        for row in ch.get("items", []):
            item_id, p_hash, u_hash, seg_type = str(row[0]), str(row[1]).lower(), str(row[2]).lower(), int(row[3])
            q_hash = str(row[6]).lower() if len(row) >= 7 and isinstance(row[6], str) and len(row[6]) == 12 and row[6].lower().startswith("q") else ""
            meta = (ci, item_id, p_hash, u_hash, seg_type, q_hash)
            by_id[item_id] = meta
            by_id[item_id.replace(".", "#")] = meta
            by_pair[(p_hash, u_hash)] = meta
        for nrow in ch.get("noiseSuspects", []):
            n_id, np_hash = str(nrow[0]), str(nrow[1]).lower()
            noise_by_id[n_id] = (n_id, np_hash)
            noise_by_id[n_id.upper()] = (n_id, np_hash)
            noise_by_phash[np_hash] = (n_id, np_hash)

    resolved = {}
    resolved_clean = {}
    resolved_noise_ids = set()
    duplicates = []
    unknown_keys = []
    files = collect_files(args.answers)
    if not files:
        sys.exit("错误：未找到任何答案文件")

    for fp in files:
        with open(fp, "r", encoding="utf-8-sig") as f:
            for lineno, raw in enumerate(f, start=1):
                line = raw.strip()
                if not line or line.startswith("#"):
                    continue
                if "\t" in line:
                    cols = [c.strip() for c in line.split("\t") if c.strip()]
                else:
                    cols = [c.strip() for c in line.split(None, 2) if c.strip()]
                if len(cols) < 2:
                    continue

                k0 = cols[0].lstrip("#")
                # 1. 可疑广告/非正文清洗裁决（按 N章.序 或 pHash）
                if k0.upper() in noise_by_id:
                    n_id, np_hash = noise_by_id[k0.upper()]
                    cmd_val = parse_clean_cmd(" ".join(cols[1:]))
                    if cmd_val is None:
                        sys.exit(f"错误：{fp}:{lineno} 无效清洗指令 `{cols[1:]}`（须为 KEEP / SKIP / DEL:子串 / SET:正文）")
                    resolved_clean[np_hash] = cmd_val
                    resolved_noise_ids.add(n_id)
                    continue
                if len(k0) == 12 and k0.lower().startswith("p") and not (len(cols[1]) == 12 and cols[1].lower().startswith("u")):
                    cmd_val = parse_clean_cmd(" ".join(cols[1:]))
                    if cmd_val is not None:
                        np_hash = k0.lower()
                        resolved_clean[np_hash] = cmd_val
                        if np_hash in noise_by_phash:
                            resolved_noise_ids.add(noise_by_phash[np_hash][0])
                        continue

                meta = None
                speaker = ""
                type_override = None
                if len(cols) >= 3 and len(cols[0]) == 12 and cols[0].lower().startswith("p") and len(cols[1]) == 12 and cols[1].lower().startswith("u"):
                    meta = by_pair.get((cols[0].lower(), cols[1].lower()))
                    speaker = cols[2]
                    if len(cols) >= 4:
                        type_override = 1 if cols[3].upper() in ("1", "T", "THOUGHT") else 0
                else:
                    meta = by_id.get(k0)
                    speaker = cols[1]
                    if len(cols) >= 3:
                        type_override = 1 if cols[2].upper() in ("1", "T", "THOUGHT") else 0
                if meta is None:
                    unknown_keys.append(f"{os.path.basename(fp)}:{lineno} -> {cols[0]}")
                    continue
                if not speaker or speaker == "SM_FALLBACK":
                    sys.exit(f"错误：{fp}:{lineno} 非法说话人 `{speaker}`")
                ci, item_id, p_hash, u_hash, seg_type, q_hash = meta
                final_type = seg_type if type_override is None else type_override
                if item_id in resolved:
                    duplicates.append(item_id)
                resolved[item_id] = (ci, p_hash, u_hash, speaker, final_type, q_hash)

    if unknown_keys:
        print(f"警告：存在 {len(unknown_keys)} 条清单外键（前 5 条）：{unknown_keys[:5]}", file=sys.stderr)
    if duplicates:
        print(f"警告：存在 {len(duplicates)} 条重复标注（已采用后者覆盖，前 5 条）：{duplicates[:5]}", file=sys.stderr)

    all_canonical_ids = {str(row[0]) for ch in idx_doc.get("chapters", []) for row in ch.get("items", [])}
    missing = sorted(all_canonical_ids - set(resolved.keys()))
    all_noise_ids = {str(nrow[0]) for ch in idx_doc.get("chapters", []) for nrow in ch.get("noiseSuspects", [])}
    missing_noise = sorted(all_noise_ids - resolved_noise_ids)
    if (missing or missing_noise) and not args.allow_partial:
        sys.exit(f"校验失败：漏标对白 {len(missing)} 条（{missing[:6]}）、漏标可疑广告 {len(missing_noise)} 条（{missing_noise[:6]}）。如需部分打包请加 --allow-partial")

    pair_counts = {}
    for _, p_hash, u_hash, _, _, _ in resolved.values():
        pair_counts[(p_hash, u_hash)] = pair_counts.get((p_hash, u_hash), 0) + 1

    speakers = []
    spk_to_idx = {}
    by_chap = {}
    for item_id in sorted(resolved.keys(), key=lambda x: tuple(int(p) for p in x.split(".") if p.isdigit())):
        ci, p_hash, u_hash, speaker, seg_type, q_hash = resolved[item_id]
        if speaker not in spk_to_idx:
            spk_to_idx[speaker] = len(speakers)
            speakers.append(speaker)
        s_idx = spk_to_idx[speaker]
        row = [p_hash, u_hash, s_idx, 1] if seg_type == 1 else [p_hash, u_hash, s_idx]
        is_standalone = len(p_hash) == 12 and len(u_hash) == 12 and p_hash[1:] == u_hash[1:]
        if q_hash and (is_standalone or pair_counts.get((p_hash, u_hash), 0) > 1):
            row.append(q_hash)
        by_chap.setdefault(str(ci), []).append(row)

    out_doc = {
        "v": 2,
        "b": book_title,
        "m": args.model,
        "t": int(time.time() * 1000),
        "d": "AI_DIRECT",
        "s": speakers,
        "e": by_chap,
    }
    if resolved_clean:
        out_doc["c"] = resolved_clean
    payload = json.dumps(out_doc, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    tmp_path = args.out + ".tmp"
    if args.out.lower().endswith(".gz"):
        with gzip.open(tmp_path, "wb", compresslevel=9) as gz:
            gz.write(payload)
    else:
        with open(tmp_path, "wb") as f:
            f.write(payload)
    os.replace(tmp_path, args.out)
    size_kb = os.path.getsize(args.out) / 1024.0
    print(f"打包完成：{args.out} ({size_kb:.1f} KB) | 章节 {len(by_chap)} | 对白 {len(resolved)} | 清洗 {len(resolved_clean)} | 角色 {len(speakers)}")

if __name__ == "__main__":
    main()
"""

    fun buildBundlePromptAndSpec(
        bookTitle: String,
        analysis: HardDialogueAnalysisSummary,
        options: BookExportOptions
    ): String {
        val layoutHint = when (options.layoutMode) {
            HardDialogueLayoutMode.BOTH -> "`hard_dialogues_compact.txt`（精简上下文块，最省 Token）与 `hard_dialogues_fulltext.txt`（全文原位标记，上下文最全）"
            HardDialogueLayoutMode.COMPACT_CONTEXT -> "`hard_dialogues_compact.txt`（精简上下文块，含原文章/段坐标）"
            HardDialogueLayoutMode.FULLTEXT_MARKED -> "`hard_dialogues_fulltext.txt`（全文原位标记 + 文首索引）"
        }
        return """# 《$bookTitle》AI 预标注素材包说明与 Schema v2 规范

## 本包内文件说明
- 净化正文：与「阅读」实际听书 100% 同源的章节正文（TXT/EPUB）。
- 疑难对话定位文件：$layoutHint。
  - 筛选档位：${analysis.filterMode.label}（共 ${analysis.chapters.size} 章，总对白/独白 ${analysis.totalDialogues} 条，待标疑难 **${analysis.totalHardDialogues}** 条，灰色可疑广告/非正文 **${analysis.totalNoiseSuspects}** 条）。
  - 对白标记格式为 `[#章.序:D|p...|u...]`（对白）或 `[#章.序:T|p...|u...]`（心理独白）；灰色可疑广告/作者感言标记为 `[#N章.序|p...]`。
- `hard_index.json`：全部待标对白与可疑广告的轻量机器索引，便于 Python 校验零漏标与一键打包。
- `roles.yaml`（若已导出）：本书当前角色标准名与别名对照表。

---

## 输出格式规范（MultiTTS 听书助手 Schema v2，体积缩小 10~30 倍）

可直接保存为无缩进 `.json` 或 GZIP 压缩的 `.json.gz`，导入 App 时自动识别并支持表外新角色一键补录：

```json
{
  "v": 2,
  "b": "$bookTitle",
  "m": "AI_MODEL_NAME",
  "d": "AI_DIRECT",
  "s": ["主角标准名", "配角标准名", "青年男", "__NARRATOR__"],
  "e": {
    "1": [
      ["p8f3a1c20b4e", "u7d219e4a10f", 0],
      ["p3c11a8b90de", "u4b02f11a9e3", 1, 1]
    ]
  },
  "c": {
    "p1a2b3c4d5e6": "S",
    "p2b3c4d5e6f7": "K",
    "p3c4d5e6f7a8": ["D", "请记住本书首发域名：www.rulianshi.cc。"]
  }
}
```

字段说明：
- `v`: 固定 `2`；`b`: 书名；`m`: 模型名；`d`: 默认来源标签（禁止填 `"SM_FALLBACK"`）。
- `s`: 说话人标准名去重字典；条目中用 0-based 整数下标引用（大幅减体积）。
- `e`: 按章号分组的二维数组，每条直接复用定位文件中的指纹：`[pHash, uHash, speakerIdx]`（对白省略第 4 位；心理独白第 4 位填 `1`）。
- `c`（可选）：按原始段落指纹 `pHash` 索引的灰色可疑广告/非正文三态清洗表：
  - `"K"`：确认属于正文（白名单保护，不被误删）；
  - `"S"`：整段跳过不朗读；
  - `["D", "待删子串1", ...]`：仅剥离段内夹杂的局部广告/尾巴；
  - `["R", "删减后完整正文"]`：直接替换为删减后的干净正文。
  - 推荐最后用 `gzip.open("书名_script.json.gz", "wt", encoding="utf-8")` + `separators=(',', ':')` 写出。

---

## 直接发给大模型的提示词模板

```text
请根据素材包中的疑难对话定位文件与 roles.yaml，为全部带 `[#章.序:D|p...|u...]` / `[#章.序:T|p...|u...]` 的句子判定说话人，并为带 `[#N章.序|p...]` 的灰色可疑广告/作者话术给出三态裁决，最后输出符合 MultiTTS Schema v2 规范的紧凑预标注脚本（建议 .json.gz）。

判定准则：
1. 具名角色严格使用 roles.yaml 中的标准原名（name），把别名/称呼/职务归并到标准原名。
2. 未具名龙套按年龄性别归入通用池（青年男/中年男/老年男/男童/青年女/中年女/老年女/女童），不自造路人名。
3. 论坛/群聊匿名多路发言按 网友1、网友2... 编号并保持同人一致。
4. 纯拟声词/无语义声音（砰、哐当、……）归 __NARRATOR__；信件/公告/短信等非人声书面内容用简洁自定义名而非 __SYSTEM__。
5. 标记为 :T 的心理独白归思考者本人，在 v2 条目第 4 位填 1；普通对白 :D 省略第 4 位。
6. 标记为 `[#N章.序|p...]` 的灰色可疑片段：正常剧情输出 `KEEP`（对应 `c` 中 `"K"`），整段广告/感言输出 `SKIP`（`"S"`），正文中夹杂局部广告输出 `DEL:待删连续子串`（`["D", "..."]`）。
7. 严格核对 hard_index.json 做到零漏标、零重复，且原样复用 p... 与 u... 指纹，绝不改动。
```
"""
    }

    private suspend fun fetchLegadoChapterWithRetry(
        context: Context,
        config: LegadoConfig,
        bookUrl: String,
        chapterIndex: Int,
        resolvedAuthority: String?,
        isCancelled: () -> Boolean
    ): List<String> {
        val retryDelays = longArrayOf(500L, 1200L)
        for (attempt in 0..retryDelays.size) {
            if (isCancelled()) return emptyList()
            val res = LegadoClient.fetchChapterContent(
                context = context,
                config = config,
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                resolvedAuthority = resolvedAuthority
            )
            if (res.isSuccess) {
                val paras = LegadoClient.splitContentToParagraphs(res.getOrThrow())
                if (paras.isNotEmpty()) return paras
            }
            if (attempt < retryDelays.size) {
                delay(retryDelays[attempt])
            }
        }
        return emptyList()
    }

    private fun readLinesRange(file: File, startLine: Int, endLineExclusive: Int): List<String> {
        val out = ArrayList<String>((endLineExclusive - startLine).coerceAtLeast(16))
        var idx = 0
        file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (idx >= endLineExclusive) break
                if (idx >= startLine) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) out.add(trimmed)
                }
                idx++
            }
        }
        return out
    }

    private fun writeZipTextEntry(zos: ZipOutputStream, name: String, content: String) {
        writeZipBytesEntry(zos, name, content.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeZipBytesEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(bytes)
        zos.closeEntry()
    }

    internal fun escapeXml(raw: String): String {
        val cleaned = INVALID_XML_CHARS.replace(raw, "")
        val sb = StringBuilder(cleaned.length + 16)
        for (ch in cleaned) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    internal fun sanitizeFileName(raw: String): String {
        return raw.trim().replace(Regex("""[\\/:*?"<>|\r\n]"""), "_").take(50)
    }
}
