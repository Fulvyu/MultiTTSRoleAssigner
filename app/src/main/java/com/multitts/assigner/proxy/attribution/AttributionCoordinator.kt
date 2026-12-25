package com.multitts.assigner.proxy.attribution

import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.AttributionLogItem
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.InferenceTier
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.compat.UtteranceSegment
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.proxy.rules.SoundAndRuleEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 归属协调核心（AttributionCoordinator）：
 *   1. 支持通过 bookGroupResolver 将阅读传入的书名智能匹配到书库书籍（未匹配或系统 TTS 自动兜底当前听书）；
 *   2. 编排 TextSegmenter -> 状态机(协同轻量 ONNX NER) -> 门控增强小 LLM (超限降级)；
 *   3. 将裁决结果通过 RoleRegistry 映射为实际可发声的 MultiTTS speakerCode；
 *   4. 实时写入最近 50 句环形日志流，供 App 查看推理依据、现场纠错或试测台双档对比。
 */
class AttributionCoordinator(
    val roleRegistry: RoleRegistry,
    val stateMachine: DialogueStateMachine,
    private val modelLifecycleManager: ModelLifecycleManager,
    var bookGroupResolver: ((String) -> String)? = null,
    private val soundAndRuleEngine: SoundAndRuleEngine? = null,
    var chapterPreloader: ChapterDialoguePreloader? = null,
    var learningEngine: CorrectionLearningEngine? = null,
    var bookScriptStore: BookScriptStore? = null,
    var onDecisionLogged: ((AttributionLogItem) -> Unit)? = null
) {
    private data class ParagraphContextRecord(
        val startOffset: Long,
        val endOffset: Long,
        val speakers: Set<String>,
        val voiceIds: Set<String>
    )

    private val logIdGen = AtomicLong(1L)
    private val logDeque = ArrayDeque<AttributionLogItem>(52)
    private val _liveLogs = MutableStateFlow<List<AttributionLogItem>>(emptyList())
    val liveLogs: StateFlow<List<AttributionLogItem>> = _liveLogs.asStateFlow()

    /** 每本书最近 ~30000 字的段落与角色出场偏移流（支撑前后 5000 字疑难纠偏候选与近场防撞音） */
    private val bookOffsets = ConcurrentHashMap<String, Long>()
    private val bookContextStream = ConcurrentHashMap<String, ArrayDeque<ParagraphContextRecord>>()
    private val recentRawParagraphs = ConcurrentHashMap<String, ArrayDeque<String>>()
    private val maxRetainedStreamChars = 30_000L

    /** 创建状态机完全隔离的预读专用协调器，共享角色库、预读与纠错记忆，绝不污染实时对话状态机。 */
    fun createIsolatedPreloadCoordinator(): AttributionCoordinator {
        val isolatedSm = DialogueStateMachine(stateMachine.modelData, roleRegistry).apply {
            commonBigrams = stateMachine.commonBigrams
            learningEngine = stateMachine.learningEngine
        }
        return AttributionCoordinator(
            roleRegistry = roleRegistry,
            stateMachine = isolatedSm,
            modelLifecycleManager = modelLifecycleManager,
            bookGroupResolver = bookGroupResolver,
            soundAndRuleEngine = soundAndRuleEngine,
            chapterPreloader = chapterPreloader,
            learningEngine = learningEngine,
            bookScriptStore = bookScriptStore,
            onDecisionLogged = null
        )
    }

    /**
     * 对单段文本执行完整切分 + 归属推理 + 音色分配。
     * @param recordToLiveLog 试测台试跑可传 false，避免污染真实听书实时日志
     * @param skipNeuralInference 音频缓存命中后仅需更新日志与上下文时传 true，跳过 ONNX/LLM
     */
    suspend fun attributeParagraph(
        bookName: String,
        paragraph: String,
        settings: ProxySettings,
        lookaheadParagraph: String? = null,
        recordToLiveLog: Boolean = true,
        skipNeuralInference: Boolean = false
    ): List<AttributionDecision> {
        val resolvedBook = bookGroupResolver?.invoke(bookName) ?: bookName
        val safeBook = resolvedBook.trim().ifEmpty { "默认小说" }

        val workingParagraph = soundAndRuleEngine?.preprocessParagraphForSoundEffects(paragraph, settings)?.text
            ?: paragraph

        val rawSegments = TextSegmenter.segmentParagraph(
            paragraph = workingParagraph,
            enableSystemVoice = settings.enableSystemVoice,
            enableThoughtAttribution = settings.enableThoughtAttribution,
            enableNestedQuoteIsolation = settings.enableNestedQuoteIsolation,
            enableProsodyProtection = settings.enableProsodyProtection
        )
        if (rawSegments.isEmpty()) return emptyList()

        // 限制单段最大音效数量（0 表示不限）并分离音效与人声片段，确保状态机绝不被音效标签干扰
        val filteredSegments = ArrayList<UtteranceSegment>(rawSegments.size)
        val speechSegments = ArrayList<UtteranceSegment>(rawSegments.size)
        var sfxKept = 0
        for (seg in rawSegments) {
            if (seg.type == SegmentType.SOUND_EFFECT) {
                if (settings.maxSoundEffectsPerParagraph <= 0 || sfxKept < settings.maxSoundEffectsPerParagraph) {
                    val resolvedSfx = soundAndRuleEngine?.resolveSoundEffect(seg.text)
                    if (resolvedSfx != null) {
                        filteredSegments.add(seg)
                        sfxKept++
                    }
                }
            } else {
                filteredSegments.add(seg)
                speechSegments.add(seg.copy(indexInParagraph = speechSegments.size))
            }
        }
        if (filteredSegments.isEmpty()) return emptyList()

        // 引擎加载管理：
        //   - LIGHT_ONNX：使用网文专精 ONNX NER + 轻量双向 ONNX 对白归属（释放 LLM）
        //   - SMART_HYBRID：允许 ONNX 与 0.5B GGUF 协同常驻（音效与有归属对话走轻量，无归属/心理/路人走精准）
        //   - ENHANCED_LOCAL_LLM：纯增强档（释放 ONNX 让出内存）
        val activeBert = if (!skipNeuralInference && (settings.inferenceMode == InferenceMode.LIGHT_ONNX ||
                settings.inferenceMode == InferenceMode.SMART_HYBRID) && speechSegments.isNotEmpty()
        ) {
            modelLifecycleManager.acquireOnnxNerOrNull(
                allowCoResideWithLlm = (settings.inferenceMode == InferenceMode.SMART_HYBRID)
            )
        } else {
            if (!skipNeuralInference) modelLifecycleManager.touchActivity()
            null
        }

        stateMachine.customNerExtractor = if (activeBert != null) {
            { clause -> activeBert.extractBatch(listOf(clause), batchSize = 1, maxSeqLen = 128).firstOrNull().orEmpty() }
        } else {
            null
        }

        val t0 = System.currentTimeMillis()
        val cleanSpeechParagraph = workingParagraph.replace(Regex("""\([^()\r\n]{1,22}(?:音效|单元)\)"""), "")
        val paraStartOffset = if (recordToLiveLog) {
            synchronized(bookContextStream) {
                val cur = bookOffsets[safeBook] ?: 0L
                val nextEnd = cur + cleanSpeechParagraph.length.coerceAtLeast(1)
                bookOffsets[safeBook] = nextEnd
                cur
            }
        } else {
            0L
        }
        val nearbyUsedVoiceIds = if (recordToLiveLog) {
            getNearbyUsedVoiceIds(safeBook, paraStartOffset, windowChars = 5000)
        } else {
            emptySet()
        }
        val smResults = if (speechSegments.isNotEmpty()) {
            stateMachine.processParagraph(
                bookKey = safeBook,
                paragraph = cleanSpeechParagraph,
                segments = speechSegments,
                lookaheadParagraph = lookaheadParagraph,
                enableFirstPersonProtagonist = settings.enableFirstPersonProtagonist,
                enableThoughtAttribution = settings.enableThoughtAttribution
            )
        } else {
            emptyList()
        }

        val decisions = ArrayList<AttributionDecision>(filteredSegments.size)
        var speechCursor = 0
        for (seg in filteredSegments) {
            if (seg.type == SegmentType.SOUND_EFFECT) {
                val resolvedSfx = soundAndRuleEngine?.resolveSoundEffect(seg.text)
                if (resolvedSfx != null) {
                    decisions.add(
                        AttributionDecision(
                            segment = seg,
                            speakerKey = "__SOUND_EFFECT__",
                            speakerDisplayName = resolvedSfx.displayName,
                            assignedVoiceId = resolvedSfx.speakerId,
                            assignedVoiceName = resolvedSfx.displayName,
                            gender = Gender.UNKNOWN,
                            confidence = 1.0,
                            tierUsed = InferenceTier.SYSTEM_RULE,
                            reason = "Audios音效(${seg.text})",
                            isAmbiguous = false,
                            latencyMs = System.currentTimeMillis() - t0,
                            assignedVoiceCode = resolvedSfx.mp3FileName
                        )
                    )
                }
                continue
            }

            val smRes = smResults.getOrNull(speechCursor++) ?: continue
            var finalSpeakerKey = smRes.speakerKey
            var finalConfidence = smRes.confidence
            var finalTier = if (activeBert != null && smRes.tierUsed == InferenceTier.STATE_MACHINE) {
                InferenceTier.ONNX_BERT
            } else {
                smRes.tierUsed
            }
            var finalReason = smRes.reason
            var isAmbiguous = smRes.isAmbiguous

            // 0. 优先检查持久化人工纠错记忆（精确句重听或预加载重算秒命中）
            val isDialogueOrThought = smRes.segment.type == SegmentType.DIALOGUE || smRes.segment.type == SegmentType.THOUGHT
            val exactLearnedSpeaker = if (isDialogueOrThought) {
                learningEngine?.lookupExactCorrection(safeBook, smRes.segment.text)
            } else null

            // 0.5 检查离线全书剧本预标注缓存（传入所在段落激活 L1 段落+台词双指纹零串角 0ms 秒命中）
            val scriptHit = if (exactLearnedSpeaker == null && isDialogueOrThought) {
                bookScriptStore?.lookup(
                    bookTitle = safeBook,
                    utteranceText = smRes.segment.text,
                    paragraphText = cleanSpeechParagraph
                )
            } else null

            // 判定是否属于需要神经语义归属的疑难句：无主语/低置信对白、心理独白、疑似路人插话
            val needsSemanticAttribution = exactLearnedSpeaker == null && scriptHit == null && isDialogueOrThought && (
                smRes.isAmbiguous ||
                smRes.segment.type == SegmentType.THOUGHT ||
                smRes.speakerKey == SpecialRoles.PASSERBY_KEY ||
                smRes.speakerKey.startsWith("__UNKNOWN")
            )

            if (exactLearnedSpeaker != null) {
                finalSpeakerKey = exactLearnedSpeaker
                finalConfidence = 1.0
                finalTier = InferenceTier.STATE_MACHINE
                finalReason = "人工纠错记忆命中($exactLearnedSpeaker)"
                isAmbiguous = false
                if (smRes.segment.type != SegmentType.THOUGHT) {
                    stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                }
            } else if (scriptHit != null) {
                finalSpeakerKey = scriptHit.speaker
                finalConfidence = maxOf(finalConfidence, scriptHit.confidence)
                finalTier = InferenceTier.STATE_MACHINE
                finalReason = "离线剧本预标注命中(${scriptHit.speaker})"
                isAmbiguous = false
                if (smRes.segment.type != SegmentType.THOUGHT) {
                    stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                }
            }

            val skipBecausePaused = modelLifecycleManager.isModelPaused()
            when (if (skipNeuralInference || skipBecausePaused) null else settings.inferenceMode) {
                InferenceMode.LIGHT_ONNX -> {
                    // 轻量离线档：疑难对白/心理独白/疑似路人 -> 本地 12 层双向 ONNX 分类器 (~40ms，无需 GGUF)
                    if (needsSemanticAttribution) {
                        val onnxPick = invokeLightOnnxAttributor(
                            bookKey = safeBook,
                            currentParagraph = cleanSpeechParagraph,
                            smRes = smRes,
                            allowCoResideWithLlm = false
                        )
                        if (onnxPick != null) {
                            finalSpeakerKey = onnxPick.speakerKey
                            finalConfidence = maxOf(finalConfidence, onnxPick.confidence)
                            finalTier = InferenceTier.ONNX_BERT
                            finalReason = onnxPick.reason
                            isAmbiguous = false
                            stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                        }
                    }
                }
                InferenceMode.SMART_HYBRID -> {
                    // 智能切换模式：
                    //   - 音效触发 & 有明确归属的对白 -> 由轻量模式（规则 + 网文专精 ONNX NER）直接秒判
                    //   - 无归属对白 / 心理独白 / 疑似路人 -> 自动切精准模式（0ms 滑动预读缓存 -> 非阻塞 0.5B GGUF -> 轻量 ONNX 分类器无缝兜底）
                    if (needsSemanticAttribution) {
                        val cached = chapterPreloader?.lookupCachedSpeaker(safeBook, smRes.segment.text)
                        if (cached != null) {
                            finalSpeakerKey = cached.speakerKey
                            finalConfidence = maxOf(finalConfidence, 0.92)
                            finalTier = InferenceTier.LOCAL_LLM
                            finalReason = "智能切换→精准预读零延迟命中(${cached.reason})"
                            isAmbiguous = false
                            stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                        } else {
                            val llmPick = invokeGatedLocalLlm(safeBook, cleanSpeechParagraph, smRes, settings)
                            if (llmPick != null) {
                                finalSpeakerKey = llmPick.first
                                finalConfidence = maxOf(finalConfidence, 0.89)
                                finalTier = InferenceTier.LOCAL_LLM
                                finalReason = "智能切换→精准小LLM裁决(${llmPick.second})"
                                isAmbiguous = false
                                stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                            } else {
                                // GGUF 未导入或正忙时，自动降级至轻量双向 ONNX 分类器 (~40ms)，绝不卡顿也不乱猜
                                val onnxFallback = invokeLightOnnxAttributor(
                                    bookKey = safeBook,
                                    currentParagraph = cleanSpeechParagraph,
                                    smRes = smRes,
                                    allowCoResideWithLlm = true
                                )
                                if (onnxFallback != null) {
                                    finalSpeakerKey = onnxFallback.speakerKey
                                    finalConfidence = maxOf(finalConfidence, onnxFallback.confidence)
                                    finalTier = InferenceTier.ONNX_BERT
                                    finalReason = "智能切换→轻量ONNX无缝兜底(${onnxFallback.reason})"
                                    isAmbiguous = false
                                    stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                                } else {
                                    finalReason = "${smRes.reason} [智能切换：精准档预读中, 已规则兜底]"
                                }
                            }
                        }
                    }
                }
                InferenceMode.ENHANCED_LOCAL_LLM -> {
                    // 纯增强档：优先 0ms 查自动滑动预读缓存；未命中才尝试非阻塞实时小 LLM（绝不阻塞卡死）
                    if (needsSemanticAttribution) {
                        val cached = chapterPreloader?.lookupCachedSpeaker(safeBook, smRes.segment.text)
                        if (cached != null) {
                            finalSpeakerKey = cached.speakerKey
                            finalConfidence = maxOf(finalConfidence, 0.92)
                            finalTier = InferenceTier.LOCAL_LLM
                            finalReason = "自动滑动预读零延迟命中(${cached.reason})"
                            isAmbiguous = false
                            stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                        } else {
                            val llmPick = invokeGatedLocalLlm(safeBook, cleanSpeechParagraph, smRes, settings)
                            if (llmPick != null) {
                                finalSpeakerKey = llmPick.first
                                finalConfidence = maxOf(finalConfidence, 0.89)
                                finalTier = InferenceTier.LOCAL_LLM
                                finalReason = "增强档专项小LLM裁决(${llmPick.second})"
                                isAmbiguous = false
                                stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                            } else {
                                finalReason = "${smRes.reason} [增强档忙/预读中, 已秒级规则兜底]"
                            }
                        }
                    }
                }
                null -> {
                    // 缓存命中快速更新路径：仅 0ms 消费已预读结果，不触发任何 ONNX/LLM 推理
                    if (needsSemanticAttribution) {
                        val cached = chapterPreloader?.lookupCachedSpeaker(safeBook, smRes.segment.text)
                        if (cached != null) {
                            finalSpeakerKey = cached.speakerKey
                            finalConfidence = maxOf(finalConfidence, 0.92)
                            finalTier = InferenceTier.LOCAL_LLM
                            finalReason = "音频预读缓存同步(${cached.reason})"
                            isAmbiguous = false
                            stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                        }
                    }
                }
            }

            val resolvedVoice = roleRegistry.resolveOrAssignVoice(
                bookGroup = safeBook,
                speakerKey = finalSpeakerKey,
                settings = settings,
                hintContext = cleanSpeechParagraph,
                genderHint = smRes.gender,
                nearbyUsedVoiceIds = nearbyUsedVoiceIds
            )

            // 第二阶段朗读修正仅作用于提取音效后的人声片段，确保多音词绝不破坏音效咒语
            val spokenText = soundAndRuleEngine?.applyReadingRulesToSpeechText(smRes.segment.text, settings)?.first
                ?: smRes.segment.text
            if (spokenText.isBlank()) continue
            val finalSegment = seg.copy(text = spokenText)

            val cost = System.currentTimeMillis() - t0
            val dec = AttributionDecision(
                segment = finalSegment,
                speakerKey = resolvedVoice.speakerKey,
                speakerDisplayName = resolvedVoice.displayName,
                assignedVoiceId = resolvedVoice.voiceId,
                assignedVoiceName = resolvedVoice.voiceDisplayName,
                gender = resolvedVoice.gender,
                confidence = finalConfidence,
                tierUsed = finalTier,
                reason = finalReason,
                isAmbiguous = isAmbiguous,
                latencyMs = cost,
                candidateScores = smRes.candidateScores,
                assignedVoiceCode = resolvedVoice.voiceCode
            )
            decisions.add(dec)

            if (recordToLiveLog && smRes.segment.type != SegmentType.NARRATION) {
                val isDifficult = !finalReason.startsWith("L1前置显式说话人") &&
                    !finalReason.startsWith("L1后置显式说话人")
                appendLiveLog(
                    AttributionLogItem(
                        id = logIdGen.getAndIncrement(),
                        timestampMs = System.currentTimeMillis(),
                        bookName = safeBook,
                        segmentType = smRes.segment.type,
                        utteranceText = spokenText,
                        contextSnippet = cleanSpeechParagraph.take(110),
                        speakerName = resolvedVoice.displayName,
                        speakerKey = resolvedVoice.speakerKey,
                        assignedVoiceId = resolvedVoice.voiceId,
                        assignedVoiceName = resolvedVoice.voiceDisplayName,
                        confidence = finalConfidence,
                        tierUsed = finalTier,
                        reason = finalReason,
                        isAmbiguous = isAmbiguous,
                        latencyMs = cost,
                        isDifficultCase = isDifficult,
                        charOffset = paraStartOffset
                    )
                )
            }
        }
        if (recordToLiveLog) {
            recordParagraphContext(
                bookKey = safeBook,
                startOffset = paraStartOffset,
                endOffset = paraStartOffset + cleanSpeechParagraph.length.coerceAtLeast(1),
                paragraphText = cleanSpeechParagraph,
                decisions = decisions
            )
            // 记录原始前文段落供专项小模型使用（不带可能出错的旧标签）
            synchronized(recentRawParagraphs) {
                val deque = recentRawParagraphs.getOrPut(safeBook) { ArrayDeque(6) }
                if (deque.size >= 5) deque.removeFirst()
                deque.addLast(cleanSpeechParagraph.take(140))
            }
            // 触发 C 路线自动滑动章节预读（缓存已命中的快速更新不必重复激发对话定位）
            if (!skipNeuralInference) {
                chapterPreloader?.onParagraphPlayed(safeBook, cleanSpeechParagraph, settings)
            }
        }
        return decisions
    }

    private fun invokeLightOnnxAttributor(
        bookKey: String,
        currentParagraph: String,
        smRes: DialogueStateMachine.StateAttributionResult,
        allowCoResideWithLlm: Boolean
    ): com.multitts.assigner.engine.OnnxDialogueAttributor.AttributionPick? {
        val attributor = modelLifecycleManager.acquireOnnxAttributorOrNull(allowCoResideWithLlm) ?: return null
        val candidates = buildCandidatePool(bookKey, smRes)
        val rawHistory = synchronized(recentRawParagraphs) {
            recentRawParagraphs[bookKey]?.toList().orEmpty()
        }
        val historyForPrompt = if (rawHistory.isNotEmpty()) {
            rawHistory.takeLast(4)
        } else {
            stateMachine.getRecentHistory(bookKey)
                .takeLast(4)
                .map { it.utteranceText }
        }
        return attributor.chooseSpeaker(
            recentRawParagraphs = historyForPrompt,
            currentParagraph = currentParagraph,
            targetUtterance = smRes.segment.text,
            candidates = candidates
        )
    }

    private suspend fun invokeGatedLocalLlm(
        bookKey: String,
        currentParagraph: String,
        smRes: DialogueStateMachine.StateAttributionResult,
        settings: ProxySettings
    ): Pair<String, String>? {
        val backend = modelLifecycleManager.acquireLocalLlmOrNull(
            settings = settings,
            allowCoResideWithOnnx = (settings.inferenceMode == InferenceMode.SMART_HYBRID)
        ) ?: return null
        val candidates = buildCandidatePool(bookKey, smRes)

        val annotatedHistory = stateMachine.getRecentHistory(bookKey)
            .takeLast(6)
            .map { rec ->
                when (rec.segmentType) {
                    SegmentType.THOUGHT -> "[${rec.speakerName ?: "心理"}·心理] ${rec.utteranceText.take(90)}"
                    SegmentType.DIALOGUE -> "[${rec.speakerName ?: "对话"}] “${rec.utteranceText.take(90)}”"
                    else -> rec.utteranceText.take(90)
                }
            }
        val rawHistory = synchronized(recentRawParagraphs) {
            recentRawParagraphs[bookKey]?.toList().orEmpty()
        }
        val historyForPrompt = if (annotatedHistory.isNotEmpty()) {
            annotatedHistory
        } else {
            rawHistory.takeLast(6)
        }
        val fewShotExamples = learningEngine?.retrieveFewShotExamples(
            bookKey = bookKey,
            currentParagraph = currentParagraph,
            targetUtterance = smRes.segment.text,
            candidates = candidates,
            maxExamples = 3
        ).orEmpty()

        val maxTimeout = if (settings.inferenceMode == InferenceMode.SMART_HYBRID) 1200L else 4000L
        val timeoutMs = settings.localLlmTimeoutMs.coerceIn(400L, maxTimeout)
        return withTimeoutOrNull(timeoutMs) {
            backend.chooseSpeaker(
                recentAnnotatedLines = historyForPrompt,
                targetUtterance = smRes.segment.text,
                candidates = candidates,
                currentParagraph = currentParagraph,
                allowBlockForLock = false,
                fewShotExamples = fewShotExamples
            )
        }
    }

    private fun buildCandidatePool(
        bookKey: String,
        smRes: DialogueStateMachine.StateAttributionResult
    ): List<Pair<String, String>> {
        val map = LinkedHashMap<String, String>()
        for (c in stateMachine.getActiveCastSnapshot(bookKey).take(5)) {
            val gLabel = when (roleRegistry.inferGenderForName(bookKey, c.name)) {
                Gender.FEMALE -> "女"
                Gender.MALE -> "男"
                else -> "未知"
            }
            map[c.name] = gLabel
        }
        for (k in smRes.candidateScores.keys) {
            if (!k.startsWith("__") && !map.containsKey(k)) {
                val g = roleRegistry.inferGenderForName(bookKey, k)
                map[k] = if (g == Gender.FEMALE) "女" else "男"
            }
        }
        return map.entries.map { it.key to it.value }
    }

    /** 手动纠错更新最近日志展示 */
    fun refreshLogEntryCorrection(logId: Long, newSpeakerName: String, newVoiceName: String, newVoiceId: String) {
        synchronized(logDeque) {
            val idx = logDeque.indexOfFirst { it.id == logId }
            if (idx >= 0) {
                val old = logDeque.elementAt(idx)
                val updated = old.copy(
                    speakerName = newSpeakerName,
                    speakerKey = newSpeakerName,
                    assignedVoiceId = newVoiceId,
                    assignedVoiceName = newVoiceName,
                    reason = "人工已纠偏",
                    isAmbiguous = false,
                    confidence = 1.0,
                    isManuallyCorrected = true
                )
                val list = logDeque.toMutableList()
                list[idx] = updated
                logDeque.clear()
                logDeque.addAll(list)
                _liveLogs.value = logDeque.reversed()
            }
        }
    }

    /**
     * 查询某条疑难判定日志前后 ±windowChars 字（默认前后 5000 字）内出现过的所有角色，
     * 按距该句的字距由近到远排序；若实时流较短则补充当前书籍已有角色。
     */
    fun getNearbySpeakersForLog(logItem: AttributionLogItem, windowChars: Int = 5000): List<String> {
        val bookKey = logItem.bookName
        val targetOffset = logItem.charOffset
        val minOffset = targetOffset - windowChars
        val maxOffset = targetOffset + windowChars

        val distBySpeaker = LinkedHashMap<String, Long>()
        synchronized(bookContextStream) {
            val deque = bookContextStream[bookKey]
            if (deque != null) {
                for (rec in deque) {
                    if (rec.endOffset < minOffset || rec.startOffset > maxOffset) continue
                    val dist = when {
                        targetOffset in rec.startOffset..rec.endOffset -> 0L
                        targetOffset < rec.startOffset -> rec.startOffset - targetOffset
                        else -> targetOffset - rec.endOffset
                    }
                    for (sp in rec.speakers) {
                        val prev = distBySpeaker[sp]
                        if (prev == null || dist < prev) {
                            distBySpeaker[sp] = dist
                        }
                    }
                }
            }
        }

        val ordered = distBySpeaker.entries
            .sortedBy { it.value }
            .map { it.key }
            .toMutableList()

        // 若实时流中角色很少，补充该书已知角色（非旁白/非路人桶）方便选择
        val existingSet = ordered.toHashSet()
        for (role in roleRegistry.getRolesForBook(bookKey)) {
            if (role.name.isNotBlank() &&
                !role.name.startsWith("__") &&
                role.name != "旁白" &&
                role.name !in existingSet &&
                ordered.size < 20
            ) {
                ordered.add(role.name)
                existingSet.add(role.name)
            }
        }
        return ordered
    }

    private fun getNearbyUsedVoiceIds(bookKey: String, currentOffset: Long, windowChars: Int): Set<String> {
        val minOffset = currentOffset - windowChars
        val result = HashSet<String>()
        synchronized(bookContextStream) {
            val deque = bookContextStream[bookKey] ?: return emptySet()
            for (rec in deque) {
                if (rec.endOffset >= minOffset) {
                    result.addAll(rec.voiceIds)
                }
            }
        }
        return result
    }

    private fun recordParagraphContext(
        bookKey: String,
        startOffset: Long,
        endOffset: Long,
        paragraphText: String,
        decisions: List<AttributionDecision>
    ) {
        val speakers = LinkedHashSet<String>()
        val voiceIds = LinkedHashSet<String>()
        for (d in decisions) {
            if (d.speakerKey != "__NARRATOR__" &&
                d.speakerKey != "__SOUND_EFFECT__" &&
                d.speakerDisplayName.isNotBlank() &&
                d.speakerDisplayName != "旁白"
            ) {
                speakers.add(d.speakerDisplayName)
                if (d.assignedVoiceId.isNotBlank()) voiceIds.add(d.assignedVoiceId)
                if (d.assignedVoiceCode.isNotBlank()) voiceIds.add(d.assignedVoiceCode)
            }
        }
        // 同时扫描本段旁白/文本中明确提及的本书角色（即使本段未发言，也属于前后 5000 字出场角色）
        for (role in roleRegistry.getRolesForBook(bookKey)) {
            if (role.name.length >= 2 && !role.name.startsWith("__") && role.name != "旁白") {
                if (paragraphText.contains(role.name) || role.aliases.any { it.length >= 2 && paragraphText.contains(it) }) {
                    speakers.add(role.name)
                    if (role.speakerId.isNotBlank()) voiceIds.add(role.speakerId)
                }
            }
        }
        synchronized(bookContextStream) {
            val deque = bookContextStream.getOrPut(bookKey) { ArrayDeque(128) }
            deque.addLast(ParagraphContextRecord(startOffset, endOffset, speakers, voiceIds))
            val cutoff = endOffset - maxRetainedStreamChars
            while (deque.size > 1 && deque.first().endOffset < cutoff) {
                deque.removeFirst()
            }
        }
    }

    private fun appendLiveLog(item: AttributionLogItem) {
        synchronized(logDeque) {
            if (logDeque.size >= 50) logDeque.removeFirst()
            logDeque.addLast(item)
            _liveLogs.value = logDeque.reversed()
        }
        onDecisionLogged?.invoke(item)
    }
}
