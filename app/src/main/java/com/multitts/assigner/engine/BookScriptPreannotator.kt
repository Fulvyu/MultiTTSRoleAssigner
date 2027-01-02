package com.multitts.assigner.engine

import android.content.Context
import android.net.Uri
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.LegadoChapterInfo
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.proxy.attribution.BookScriptEntry
import com.multitts.assigner.proxy.attribution.BookScriptStore
import com.multitts.assigner.proxy.attribution.CorrectionLearningEngine
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.attribution.TextSegmenter
import com.multitts.assigner.proxy.compat.InferenceTier
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.inference.BatchDialogueQuery
import com.multitts.assigner.proxy.inference.LocalLlmBackend
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.proxy.rules.AdAndNoiseFilterEngine
import com.multitts.assigner.proxy.rules.AdFilterRepository
import com.multitts.assigner.proxy.rules.NoiseAction
import com.multitts.assigner.proxy.rules.ScriptCleanDirective
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.coroutines.coroutineContext

enum class ScriptPreannotateRange(val label: String) {
    REMAINING_CHAPTERS("当前章节起后续全部"),
    FIRST_N_CHAPTERS("从头指定前 N 章"),
    ALL_CHAPTERS("全书所有章节")
}

data class ScriptPreannotateOptions(
    val range: ScriptPreannotateRange = ScriptPreannotateRange.REMAINING_CHAPTERS,
    val maxChapters: Int = 50,
    val skipAlreadyAnnotated: Boolean = true,
    val overwriteExisting: Boolean = false
)

data class ScriptPreannotateSummary(
    val bookTitle: String,
    val processedChapters: Int,
    val skippedChapters: Int,
    val annotatedEntriesCount: Int,
    val stoppedEarly: Boolean,
    val backendLabel: String,
    val cleanDirectivesCount: Int = 0
)

private data class ChapterPendingSource(
    val chapterIndex: Int,
    val title: String,
    val paragraphsProvider: suspend () -> List<String>
)

private data class StagedSegment(
    val paragraphIdx: Int,
    val cleanParagraph: String,
    val prevCleanParagraph: String,
    val utterance: String,
    val isThought: Boolean,
    val smSpeakerKey: String,
    val smSpeakerName: String,
    val smConfidence: Double,
    val smTier: InferenceTier,
    val smIsAmbiguous: Boolean,
    val candidateKeys: List<String>,
    val contextLinesSnapshot: List<String>,
    val prevSpeakerHint: String?
)

/**
 * 离线全书剧本预标注引擎：
 * - 完全隔离状态机运行，绝不干扰正在进行的实时听书；
 * - 对状态机高置信显式台词直接录入，疑难对话/心理独白按连续片段打包交由本地 LLM（2B/4B Q4）低优先级批注；
 * - 按章增量落盘至 [BookScriptStore]，支持随时暂停/断点续标，且完成后听书命中零神经推理延迟。
 */
class BookScriptPreannotator(
    private val context: Context,
    private val db: AppDatabase,
    private val modelLifecycleManager: ModelLifecycleManager,
    private val roleRegistry: RoleRegistry,
    private val stateMachineModelData: NerModelData,
    private val bookScriptStore: BookScriptStore,
    private val commonBigrams: Set<String> = emptySet(),
    private val learningEngine: CorrectionLearningEngine? = null,
    private val adFilterRepository: AdFilterRepository? = null,
    private val bookGroupResolver: (String) -> String = { it }
) {

    suspend fun annotateBook(
        bookId: Long,
        settings: ProxySettings,
        legadoConfig: LegadoConfig,
        options: ScriptPreannotateOptions = ScriptPreannotateOptions(),
        isCancelled: () -> Boolean = { false },
        onHeartbeat: () -> Unit = {},
        onProgress: (ScanProgress) -> Unit = {}
    ): Result<ScriptPreannotateSummary> = withContext(Dispatchers.IO) {
        modelLifecycleManager.withActiveLongTask("离线剧本预标注") {
            var tempParagraphFile: File? = null
            try {
                val book = db.bookDao().getById(bookId)
                    ?: return@withActiveLongTask Result.failure(IllegalArgumentException("未找到指定书籍"))
                val safeBook = bookGroupResolver(book.title).trim().ifEmpty { book.title }

                onProgress(
                    ScanProgress(
                        stage = "准备离线剧本预标注",
                        progress = 0.02f,
                        detail = "正在校验本地推理模型...",
                        canStopEarly = true
                    )
                )

                if (modelLifecycleManager.isModelPaused()) {
                    return@withActiveLongTask Result.failure(
                        IllegalStateException("端侧模型已手动暂停，请先在首页或「更多 -> 端侧大模型」点击恢复后再试")
                    )
                }
                val backend = modelLifecycleManager.acquireLocalLlmOrNull(
                    settings = settings,
                    allowCoResideWithOnnx = false
                ) ?: return@withActiveLongTask Result.failure(
                    IllegalStateException("未配置可用本地 LLM，请先在「更多 -> 端侧大模型」导入 Qwen3.5-2B/4B .gguf")
                )
                if (!backend.probeReady()) {
                    val reason = backend.lastLoadError()?.takeIf { it.isNotBlank() }
                        ?: "请检查已导入的 .gguf 模型文件或本地 llama-server"
                    return@withActiveLongTask Result.failure(
                        IllegalStateException("本地模型未就绪：$reason")
                    )
                }
                val modelLabel = File(settings.ggufModelPath).name.ifBlank { "LocalLLM" }

                // 加载待标注章节来源（Legado 阅读书源优先，或本地 TXT/EPUB）
                val extractionResult = prepareChapterSources(book, legadoConfig, options, onProgress)
                tempParagraphFile = extractionResult.second
                val chapters = extractionResult.first
                if (chapters.isEmpty()) {
                    return@withActiveLongTask Result.failure(
                        IllegalStateException("未获取到可预标注的章节，请检查原书权限或 Legado 连接")
                    )
                }

                // 创建完全隔离的预标注状态机，保证听书进行时不窜线
                val isolatedSm = DialogueStateMachine(stateMachineModelData, roleRegistry).apply {
                    commonBigrams = this@BookScriptPreannotator.commonBigrams
                    learningEngine = this@BookScriptPreannotator.learningEngine
                }

                val alreadyAnnotated = if (options.skipAlreadyAnnotated && !options.overwriteExisting) {
                    bookScriptStore.getAnnotatedChapters(safeBook)
                } else {
                    emptySet()
                }

                var processedChapters = 0
                var skippedChapters = 0
                var totalEntriesWritten = 0
                var totalCleanWritten = 0
                var stoppedEarly = false
                var consecutiveFetchFailures = 0
                var consecutiveModelFailures = 0

                for ((idx, chapter) in chapters.withIndex()) {
                    coroutineContext.ensureActive()
                    if (isCancelled()) {
                        stoppedEarly = true
                        break
                    }
                    if (modelLifecycleManager.isModelPaused()) {
                        return@withActiveLongTask Result.failure(
                            IllegalStateException("端侧模型已暂停（已保存前 $processedChapters 章进度），恢复模型后可断点续标")
                        )
                    }
                    if (chapter.chapterIndex in alreadyAnnotated) {
                        skippedChapters++
                        continue
                    }

                    modelLifecycleManager.touchActivity()
                    onHeartbeat()

                    val chapterSpan = 0.90f / chapters.size.coerceAtLeast(1)
                    val basePct = 0.08f + chapterSpan * idx
                    onProgress(
                        ScanProgress(
                            stage = "剧本预标注 (${idx + 1}/${chapters.size})",
                            progress = basePct,
                            detail = "正在读取《${chapter.title}》 · 已入库 $totalEntriesWritten 句",
                            canStopEarly = true
                        )
                    )

                    val paragraphs = fetchParagraphsWithRetry(
                        provider = chapter.paragraphsProvider,
                        isCancelled = isCancelled,
                        onPulse = {
                            modelLifecycleManager.touchActivity()
                            onHeartbeat()
                        }
                    )
                    if (isCancelled()) {
                        stoppedEarly = true
                        break
                    }
                    if (paragraphs.isEmpty()) {
                        consecutiveFetchFailures++
                        if (consecutiveFetchFailures >= MAX_CONSECUTIVE_FETCH_FAILURES) {
                            return@withActiveLongTask Result.failure(
                                IllegalStateException(
                                    "连续 $consecutiveFetchFailures 章未能获取到正文（已保存前 $processedChapters 章进度），请检查阅读 App 连接或原书文件后继续断点续标"
                                )
                            )
                        }
                        continue
                    }
                    consecutiveFetchFailures = 0

                    val chapterOutcome = annotateSingleChapter(
                        safeBook = safeBook,
                        chapterIndex = chapter.chapterIndex,
                        paragraphs = paragraphs,
                        isolatedSm = isolatedSm,
                        backend = backend,
                        settings = settings,
                        isCancelled = isCancelled,
                        onHeartbeat = {
                            modelLifecycleManager.touchActivity()
                            onHeartbeat()
                        },
                        onBatchProgress = { batchIdx, totalBatches ->
                            val innerRatio = if (totalBatches > 0) batchIdx.toFloat() / totalBatches.toFloat() else 0f
                            onProgress(
                                ScanProgress(
                                    stage = "剧本预标注 (${idx + 1}/${chapters.size})",
                                    progress = (basePct + chapterSpan * innerRatio).coerceAtMost(0.98f),
                                    detail = "正在标注《${chapter.title}》 · 批次 ${batchIdx + 1}/$totalBatches · 已入库 $totalEntriesWritten 句",
                                    canStopEarly = true
                                )
                            )
                        }
                    )

                    if (chapterOutcome.modelInterruptedReason != null) {
                        consecutiveModelFailures++
                        if (consecutiveModelFailures >= MAX_CONSECUTIVE_MODEL_FAILURES) {
                            return@withActiveLongTask Result.failure(
                                IllegalStateException(
                                    "端侧模型推理中断（已保存前 $processedChapters 章进度）：${chapterOutcome.modelInterruptedReason}"
                                )
                            )
                        }
                    } else {
                        consecutiveModelFailures = 0
                    }

                    // 若本章中途被用户取消且只标了一半，避免写入未完成的半成品章节覆盖断点判定
                    if (isCancelled()) {
                        stoppedEarly = true
                        break
                    }

                    if (chapterOutcome.entries.isNotEmpty() || chapterOutcome.cleanDirectives.isNotEmpty()) {
                        bookScriptStore.mergeAndSave(
                            bookTitle = safeBook,
                            modelName = modelLabel,
                            newEntries = chapterOutcome.entries,
                            overwriteExisting = options.overwriteExisting,
                            newCleanDirectives = chapterOutcome.cleanDirectives
                        )
                        totalEntriesWritten += chapterOutcome.entries.size
                        totalCleanWritten += chapterOutcome.cleanDirectives.size
                    }
                    processedChapters++
                }

                onProgress(
                    ScanProgress(
                        stage = if (stoppedEarly) "已停止并保存已完成章节" else "全书剧本预标注完成",
                        progress = 1f,
                        detail = "处理 $processedChapters 章，跳过 $skippedChapters 章，新增/更新 $totalEntriesWritten 条台词归属" +
                            if (totalCleanWritten > 0) "、$totalCleanWritten 条可疑广告清洗" else "",
                        canStopEarly = false
                    )
                )

                Result.success(
                    ScriptPreannotateSummary(
                        bookTitle = safeBook,
                        processedChapters = processedChapters,
                        skippedChapters = skippedChapters,
                        annotatedEntriesCount = totalEntriesWritten,
                        stoppedEarly = stoppedEarly,
                        backendLabel = modelLabel,
                        cleanDirectivesCount = totalCleanWritten
                    )
                )
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                runCatching { tempParagraphFile?.delete() }
            }
        }
    }

    private data class ChapterAnnotateOutcome(
        val entries: List<BookScriptEntry>,
        val cleanDirectives: Map<String, ScriptCleanDirective> = emptyMap(),
        val modelInterruptedReason: String? = null
    )

    private data class StagedSuspectNoise(
        val paragraphIdx: Int,
        val rawParagraph: String,
        val rawParagraphHash: String,
        val suspectReason: String
    )

    private data class PlannedLlmBatch(
        val batchIndices: List<Int>,
        val batchQueries: List<BatchDialogueQuery>,
        val candidatesWithGender: List<Pair<String, String>>,
        val contextLinesSnapshot: List<String>,
        val afterLines: List<String>
    )

    private suspend fun annotateSingleChapter(
        safeBook: String,
        chapterIndex: Int,
        paragraphs: List<String>,
        isolatedSm: DialogueStateMachine,
        backend: LocalLlmBackend,
        settings: ProxySettings,
        isCancelled: () -> Boolean,
        onHeartbeat: () -> Unit,
        onBatchProgress: (batchIdx: Int, totalBatches: Int) -> Unit
    ): ChapterAnnotateOutcome {
        val stagedSegments = ArrayList<StagedSegment>(paragraphs.size * 2)
        val stagedSuspects = ArrayList<StagedSuspectNoise>()
        val rollingRawContext = ArrayDeque<String>(8)
        var lastDecidedSpeaker: String? = null
        var lastCleanParagraph = ""
        val customAdRules = adFilterRepository?.currentCustomRules().orEmpty()
        val adWhitelist = adFilterRepository?.currentWhitelist().orEmpty()

        // 第 1 遍：隔离状态机初筛整章段落，同时筛选灰色可疑广告片段（高置信广告直接跳过）
        for (pIdx in paragraphs.indices) {
            if (isCancelled()) break
            val rawPara = paragraphs[pIdx].trim()
            if (rawPara.isEmpty()) continue
            val isBoundary = pIdx <= 1 || pIdx >= paragraphs.lastIndex - 2
            val existingClean = bookScriptStore.lookupCleanDirective(safeBook, rawPara)
            val noiseRes = AdAndNoiseFilterEngine.evaluateParagraph(
                rawParagraph = rawPara,
                settings = settings,
                customRules = customAdRules,
                whitelist = adWhitelist,
                scriptDirective = existingClean,
                isChapterBoundary = isBoundary
            )
            if (noiseRes.action == NoiseAction.SKIP || noiseRes.cleanedText.isBlank()) {
                continue
            }
            if (existingClean == null &&
                noiseRes.isSuspectForReview &&
                settings.enableAdAndNoiseFilter &&
                settings.enableLocalLlmNoiseReview
            ) {
                val rawPHash = BookScriptStore.paragraphFingerprint(rawPara)
                if (rawPHash.isNotEmpty()) {
                    stagedSuspects.add(
                        StagedSuspectNoise(
                            paragraphIdx = pIdx,
                            rawParagraph = rawPara,
                            rawParagraphHash = rawPHash,
                            suspectReason = noiseRes.suspectReason
                        )
                    )
                }
            }
            val para = noiseRes.cleanedText
            val prevCleanPara = lastCleanParagraph
            val lookahead = paragraphs.getOrNull(pIdx + 1)

            val rawSegs = TextSegmenter.segmentParagraph(
                paragraph = para,
                enableSystemVoice = settings.enableSystemVoice,
                enableThoughtAttribution = settings.enableThoughtAttribution,
                enableNestedQuoteIsolation = settings.enableNestedQuoteIsolation,
                enableProsodyProtection = settings.enableProsodyProtection
            ).filter { it.type != SegmentType.SOUND_EFFECT }
                .mapIndexed { i, seg -> seg.copy(indexInParagraph = i) }
            if (rawSegs.isEmpty()) {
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
                enableFirstPersonProtagonist = settings.enableFirstPersonProtagonist,
                enableThoughtAttribution = settings.enableThoughtAttribution
            )

            for (smRes in smResults) {
                val seg = smRes.segment
                if (seg.type != SegmentType.DIALOGUE && seg.type != SegmentType.THOUGHT) {
                    continue
                }
                val exactMem = learningEngine?.lookupExactCorrection(safeBook, seg.text)
                val needsLlm = exactMem == null && (
                    smRes.isAmbiguous ||
                        seg.type == SegmentType.THOUGHT ||
                        smRes.speakerKey == SpecialRoles.PASSERBY_KEY ||
                        smRes.speakerKey.startsWith("__UNKNOWN")
                    )
                val resolvedKey = exactMem ?: smRes.speakerKey
                val resolvedName = exactMem ?: smRes.speakerName
                if (exactMem != null && seg.type != SegmentType.THOUGHT) {
                    isolatedSm.overrideLastSpeaker(safeBook, exactMem)
                }

                val castSnap = isolatedSm.getActiveCastSnapshot(safeBook).take(6).map { it.name }
                val candKeys = (castSnap + smRes.candidateScores.keys.filter { !it.startsWith("__") }).distinct()

                stagedSegments.add(
                    StagedSegment(
                        paragraphIdx = pIdx,
                        cleanParagraph = para,
                        prevCleanParagraph = prevCleanPara,
                        utterance = seg.text,
                        isThought = (seg.type == SegmentType.THOUGHT),
                        smSpeakerKey = resolvedKey,
                        smSpeakerName = resolvedName,
                        smConfidence = if (exactMem != null) 1.0 else smRes.confidence,
                        smTier = if (exactMem != null) InferenceTier.STATE_MACHINE else smRes.tierUsed,
                        smIsAmbiguous = needsLlm,
                        candidateKeys = candKeys,
                        contextLinesSnapshot = rollingRawContext.toList(),
                        prevSpeakerHint = lastDecidedSpeaker
                    )
                )
                if (!needsLlm && !resolvedKey.startsWith("__")) {
                    lastDecidedSpeaker = resolvedKey
                }
            }

            if (para.isNotBlank() && !com.multitts.assigner.proxy.attribution.AttributionCoordinator.isLikelyChapterHeading(para)) {
                lastCleanParagraph = para
            }
            if (rollingRawContext.size >= 6) rollingRawContext.removeFirst()
            rollingRawContext.addLast(para.take(130))
        }

        if (stagedSegments.isEmpty() && stagedSuspects.isEmpty()) return ChapterAnnotateOutcome(emptyList())

        // 预先规划本章全部连续疑难对话批次，便于汇报精确章内进度
        val plannedBatches = ArrayList<PlannedLlmBatch>()
        var cursor = 0
        while (cursor < stagedSegments.size) {
            val item = stagedSegments[cursor]
            if (!item.smIsAmbiguous) {
                cursor++
                continue
            }
            val batchIndices = ArrayList<Int>(6)
            val batchQueries = ArrayList<BatchDialogueQuery>(6)
            val mergedCandNames = LinkedHashSet<String>()
            val firstParaIdx = item.paragraphIdx
            var scan = cursor
            while (scan < stagedSegments.size && batchIndices.size < 6) {
                val candItem = stagedSegments[scan]
                if (candItem.paragraphIdx - firstParaIdx > 12) break
                if (candItem.smIsAmbiguous) {
                    batchIndices.add(scan)
                    batchQueries.add(
                        BatchDialogueQuery(
                            index = scan,
                            utterance = candItem.utterance,
                            isThought = candItem.isThought,
                            previousSpeakerHint = candItem.prevSpeakerHint
                        )
                    )
                    mergedCandNames.addAll(candItem.candidateKeys)
                }
                scan++
            }
            val candidatesWithGender = mergedCandNames.take(8).map { name ->
                val genderLabel = when (roleRegistry.inferGenderForName(safeBook, name)) {
                    Gender.FEMALE -> "女"
                    Gender.MALE -> "男"
                    else -> "未知"
                }
                name to genderLabel
            }
            val lastParaInWindow = stagedSegments[batchIndices.last()].paragraphIdx
            val afterLines = ((lastParaInWindow + 1)..minOf(paragraphs.lastIndex, lastParaInWindow + 2))
                .map { paragraphs[it].trim().take(100) }
                .filter { it.isNotEmpty() }

            if (candidatesWithGender.isNotEmpty() || batchQueries.isNotEmpty()) {
                plannedBatches.add(
                    PlannedLlmBatch(
                        batchIndices = batchIndices,
                        batchQueries = batchQueries,
                        candidatesWithGender = candidatesWithGender,
                        contextLinesSnapshot = item.contextLinesSnapshot,
                        afterLines = afterLines
                    )
                )
            }
            cursor = scan
        }

        // 第 2 遍：按规划批次调用本地 LLM 推理并实时刷新进度与心跳
        val resolvedOverrides = HashMap<Int, Pair<String, String>>(stagedSegments.size)
        var modelInterruptedReason: String? = null
        val totalBatches = plannedBatches.size
        for (batchIdx in plannedBatches.indices) {
            coroutineContext.ensureActive()
            if (isCancelled()) break
            if (modelLifecycleManager.isModelPaused()) {
                modelInterruptedReason = "端侧模型已手动暂停"
                break
            }
            onHeartbeat()
            onBatchProgress(batchIdx, totalBatches)

            val plan = plannedBatches[batchIdx]
            var batchResults = runCatching {
                backend.chooseSpeakersBatch(
                    items = plan.batchQueries,
                    recentAnnotatedLines = plan.contextLinesSnapshot,
                    candidates = plan.candidatesWithGender,
                    contextAfter = plan.afterLines,
                    allowBlockForLock = true,
                    lowPriority = true,
                    isCancelled = isCancelled,
                    onProgressPulse = onHeartbeat
                )
            }.getOrDefault(emptyMap())

            // 若本批全空且检测到模型意外掉线，尝试自愈重载一次并重跑本批
            if (batchResults.isEmpty() && !isCancelled() && !backend.isModelLoadedInMemory()) {
                val recovered = runCatching {
                    backend.resetLoadFailureCircuitBreaker()
                    backend.probeReady()
                }.getOrDefault(false)
                if (recovered) {
                    onHeartbeat()
                    batchResults = runCatching {
                        backend.chooseSpeakersBatch(
                            items = plan.batchQueries,
                            recentAnnotatedLines = plan.contextLinesSnapshot,
                            candidates = plan.candidatesWithGender,
                            contextAfter = plan.afterLines,
                            allowBlockForLock = true,
                            lowPriority = true,
                            isCancelled = isCancelled,
                            onProgressPulse = onHeartbeat
                        )
                    }.getOrDefault(emptyMap())
                } else {
                    modelInterruptedReason = backend.lastLoadError()?.takeIf { it.isNotBlank() }
                        ?: "本地模型已离线且自动恢复失败"
                    break
                }
            }

            batchResults.forEach { (segIdx, pair) ->
                resolvedOverrides[segIdx] = pair
                isolatedSm.overrideLastSpeaker(safeBook, pair.first)
            }
        }

        // 第 2.5 遍：对本章筛选出的灰色可疑广告/非正文片段，交由端侧本地 LLM 给出三态裁决并记录至清洗表 c
        val chapterCleanDirectives = LinkedHashMap<String, ScriptCleanDirective>()
        for (suspect in stagedSuspects) {
            coroutineContext.ensureActive()
            if (isCancelled() || modelInterruptedReason != null || modelLifecycleManager.isModelPaused()) break
            onHeartbeat()
            val ctxBefore = ((suspect.paragraphIdx - 2).coerceAtLeast(0) until suspect.paragraphIdx)
                .mapNotNull { paragraphs.getOrNull(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val ctxAfter = ((suspect.paragraphIdx + 1)..minOf(paragraphs.lastIndex, suspect.paragraphIdx + 2))
                .mapNotNull { paragraphs.getOrNull(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val verdict = runCatching {
                backend.judgeNoiseParagraph(
                    paragraph = suspect.rawParagraph,
                    suspectReason = suspect.suspectReason,
                    contextBefore = ctxBefore,
                    contextAfter = ctxAfter,
                    allowBlockForLock = true,
                    lowPriority = true,
                    timeoutMs = settings.localLlmOfflineTimeoutMs.coerceIn(5_000L, 600_000L)
                )
            }.getOrNull()
            if (verdict != null) {
                chapterCleanDirectives[suspect.rawParagraphHash] = verdict
            }
        }

        // 汇总本章输出条目（独立短句自动附带前一段指纹 q...，彻底解决同章多“嗯/啊”撞车）
        val entries = stagedSegments.mapIndexed { idx, seg ->
            val override = resolvedOverrides[idx]
            val finalSpeaker = override?.first ?: seg.smSpeakerKey
            val sourceTag = when {
                override != null -> "LOCAL_LLM"
                !seg.smIsAmbiguous -> "STATE_MACHINE"
                else -> "SM_FALLBACK"
            }
            val confidence = when {
                override != null -> 0.94
                !seg.smIsAmbiguous -> seg.smConfidence.coerceIn(0.7, 1.0)
                else -> seg.smConfidence.coerceIn(0.3, 0.75)
            }
            val pHash = BookScriptStore.paragraphFingerprint(seg.cleanParagraph)
            val uHash = BookScriptStore.utteranceFingerprint(seg.utterance)
            val attachPrevHash = seg.prevCleanParagraph.isNotEmpty() && (
                BookScriptStore.isSameCanonicalFingerprint(pHash, uHash) ||
                    BookScriptStore.canonicalForFingerprint(seg.utterance).length < 6
                )
            BookScriptEntry(
                chapterIndex = chapterIndex,
                utterance = seg.utterance,
                speaker = finalSpeaker,
                segmentType = if (seg.isThought) "THOUGHT" else "DIALOGUE",
                confidence = confidence,
                source = sourceTag,
                paragraphHash = pHash,
                utteranceHash = uHash,
                prevParagraphHash = if (attachPrevHash) BookScriptStore.prevParagraphFingerprint(seg.prevCleanParagraph) else ""
            )
        }
        return ChapterAnnotateOutcome(
            entries = entries,
            cleanDirectives = chapterCleanDirectives,
            modelInterruptedReason = modelInterruptedReason
        )
    }

    companion object {
        internal const val CHAPTER_FETCH_MAX_RETRIES = 2
        internal val CHAPTER_FETCH_RETRY_DELAYS_MS = listOf(1500L, 3000L)
        internal const val MAX_CONSECUTIVE_FETCH_FAILURES = 3
        internal const val MAX_CONSECUTIVE_MODEL_FAILURES = 2

        internal suspend fun fetchParagraphsWithRetry(
            provider: suspend () -> List<String>,
            isCancelled: () -> Boolean,
            onPulse: () -> Unit = {},
            maxRetries: Int = CHAPTER_FETCH_MAX_RETRIES,
            retryDelaysMs: List<Long> = CHAPTER_FETCH_RETRY_DELAYS_MS
        ): List<String> {
            val totalAttempts = (maxRetries + 1).coerceAtLeast(1)
            for (attempt in 0 until totalAttempts) {
                if (isCancelled()) return emptyList()
                onPulse()
                val paras = runCatching { provider() }.getOrNull().orEmpty()
                if (paras.isNotEmpty()) return paras
                if (attempt < totalAttempts - 1) {
                    val waitMs = retryDelaysMs.getOrElse(attempt) { retryDelaysMs.lastOrNull() ?: 1500L }
                    if (waitMs > 0L) delay(waitMs)
                }
            }
            return emptyList()
        }
    }

    private suspend fun prepareChapterSources(
        book: BookProjectEntity,
        legadoConfig: LegadoConfig,
        options: ScriptPreannotateOptions,
        onProgress: (ScanProgress) -> Unit
    ): Pair<List<ChapterPendingSource>, File?> {
        // 1. 阅读 App 在线联动书籍
        if (book.legadoBookUrl.isNotBlank()) {
            onProgress(
                ScanProgress(
                    stage = "读取阅读目录",
                    progress = 0.04f,
                    detail = "正在从阅读同步章节目录与当前阅读进度...",
                    canStopEarly = true
                )
            )
            val bookshelf = runCatching {
                LegadoClient.fetchBookshelf(context, legadoConfig).getOrNull()?.books.orEmpty()
            }.getOrDefault(emptyList())
            val liveDurIdx = bookshelf.firstOrNull { it.bookUrl == book.legadoBookUrl }?.durChapterIndex
                ?: bookshelf.firstOrNull { it.name.trim() == book.title.trim() }?.durChapterIndex
                ?: 0

            val chapterList = LegadoClient.fetchChapterList(
                context = context,
                config = legadoConfig,
                bookUrl = book.legadoBookUrl,
                resolvedAuthority = null
            ).getOrNull()?.filter { !it.isVolume }.orEmpty()

            if (chapterList.isNotEmpty()) {
                val filtered = sliceLegadoChapters(chapterList, liveDurIdx, options)
                val sources = filtered.map { ch ->
                    ChapterPendingSource(
                        chapterIndex = ch.index,
                        title = ch.title
                    ) {
                        val content = LegadoClient.fetchChapterContent(
                            context = context,
                            config = legadoConfig,
                            bookUrl = book.legadoBookUrl,
                            chapterIndex = ch.index,
                            resolvedAuthority = null
                        ).getOrNull().orEmpty()
                        LegadoClient.splitContentToParagraphs(content)
                    }
                }
                return sources to null
            }
        }

        // 2. 本地 TXT / EPUB 书籍
        if (book.sourceUri.isNotBlank()) {
            onProgress(
                ScanProgress(
                    stage = "解析本地原书",
                    progress = 0.05f,
                    detail = "正在抽取章节分段（低内存流式扫描）...",
                    canStopEarly = true
                )
            )
            val uri = runCatching { Uri.parse(book.sourceUri) }.getOrNull()
                ?.takeIf { it.scheme.equals("content", ignoreCase = true) }
                ?: return emptyList<ChapterPendingSource>() to null
            val tmpFile = File.createTempFile("script_pre_${book.id}_", ".txt", context.cacheDir)
            val extractedOk = runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    tmpFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                        TextExtractor.extract(book.fileName, stream) { para ->
                            writer.write(para)
                            writer.newLine()
                        }
                    }
                    true
                } ?: false
            }.getOrDefault(false)

            if (!extractedOk || tmpFile.length() == 0L) {
                tmpFile.delete()
                return emptyList<ChapterPendingSource>() to null
            }

            val index = BookChapterLocator.indexParagraphFile(tmpFile)
            val allChapters = index.chapters
            val selected = when (options.range) {
                ScriptPreannotateRange.ALL_CHAPTERS -> allChapters
                ScriptPreannotateRange.REMAINING_CHAPTERS -> allChapters
                ScriptPreannotateRange.FIRST_N_CHAPTERS -> allChapters.take(options.maxChapters.coerceAtLeast(1))
            }

            val sources = selected.mapIndexed { idx, span ->
                ChapterPendingSource(
                    chapterIndex = idx,
                    title = span.title
                ) {
                    readParagraphLinesInRange(tmpFile, span.startLine, span.endLineExclusive)
                }
            }
            return sources to tmpFile
        }

        return emptyList<ChapterPendingSource>() to null
    }

    private fun sliceLegadoChapters(
        all: List<LegadoChapterInfo>,
        liveDurIdx: Int,
        options: ScriptPreannotateOptions
    ): List<LegadoChapterInfo> {
        return when (options.range) {
            ScriptPreannotateRange.ALL_CHAPTERS -> all
            ScriptPreannotateRange.FIRST_N_CHAPTERS -> all.take(options.maxChapters.coerceAtLeast(1))
            ScriptPreannotateRange.REMAINING_CHAPTERS -> {
                val pos = all.indexOfFirst { it.index >= liveDurIdx }.let { if (it >= 0) it else 0 }
                all.subList(pos, all.size)
            }
        }
    }

    private fun readParagraphLinesInRange(
        file: File,
        startLine: Int,
        endLineExclusive: Int
    ): List<String> {
        val out = ArrayList<String>((endLineExclusive - startLine).coerceAtLeast(16))
        var lineIdx = 0
        file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (lineIdx >= endLineExclusive) break
                if (lineIdx >= startLine) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) out.add(trimmed)
                }
                lineIdx++
            }
        }
        return out
    }
}
