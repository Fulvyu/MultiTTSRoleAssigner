package com.multitts.assigner.proxy.attribution

import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.AttributionLogItem
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.InferenceTier
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.UtteranceSegment
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.proxy.rules.SoundAndRuleEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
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
    private val soundAndRuleEngine: SoundAndRuleEngine? = null
) {
    private val logIdGen = AtomicLong(1L)
    private val logDeque = ArrayDeque<AttributionLogItem>(52)
    private val _liveLogs = MutableStateFlow<List<AttributionLogItem>>(emptyList())
    val liveLogs: StateFlow<List<AttributionLogItem>> = _liveLogs.asStateFlow()

    /**
     * 对单段文本执行完整切分 + 归属推理 + 音色分配。
     * @param recordToLiveLog 试测台试跑可传 false，避免污染真实听书实时日志
     */
    suspend fun attributeParagraph(
        bookName: String,
        paragraph: String,
        settings: ProxySettings,
        lookaheadParagraph: String? = null,
        recordToLiveLog: Boolean = true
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

        // 互斥加载管理：在轻量档按需获取 OnnxBertNer，在增强档主动释放 ONNX 为本地 LLM 让出内存
        val activeBert = if (settings.inferenceMode == InferenceMode.LIGHT_ONNX && speechSegments.isNotEmpty()) {
            modelLifecycleManager.acquireOnnxNerOrNull()
        } else {
            modelLifecycleManager.touchActivity()
            null
        }

        stateMachine.customNerExtractor = if (activeBert != null) {
            { clause -> activeBert.extractBatch(listOf(clause), batchSize = 1, maxSeqLen = 128).firstOrNull().orEmpty() }
        } else {
            null
        }

        val t0 = System.currentTimeMillis()
        val cleanSpeechParagraph = workingParagraph.replace(Regex("""\([^()\r\n]{1,22}(?:音效|单元)\)"""), "")
        val smResults = if (speechSegments.isNotEmpty()) {
            stateMachine.processParagraph(
                bookKey = safeBook,
                paragraph = cleanSpeechParagraph,
                segments = speechSegments,
                lookaheadParagraph = lookaheadParagraph,
                enableFirstPersonProtagonist = settings.enableFirstPersonProtagonist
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

            // 门控分级调度：仅在增强档且状态机标为低置信/多人歧义时才唤醒端侧小 LLM
            if (settings.inferenceMode == InferenceMode.ENHANCED_LOCAL_LLM &&
                smRes.isAmbiguous &&
                (smRes.segment.type == SegmentType.DIALOGUE || smRes.segment.type == SegmentType.THOUGHT)
            ) {
                val llmPick = invokeGatedLocalLlm(safeBook, smRes, settings)
                if (llmPick != null) {
                    finalSpeakerKey = llmPick.first
                    finalConfidence = maxOf(finalConfidence, 0.87)
                    finalTier = InferenceTier.LOCAL_LLM
                    finalReason = "增强档门控小LLM裁决(${llmPick.second})"
                    isAmbiguous = false
                    stateMachine.overrideLastSpeaker(safeBook, finalSpeakerKey)
                } else {
                    finalReason = "${smRes.reason} [增强档超时/未就绪, 已安全降级]"
                }
            }

            val resolvedVoice = roleRegistry.resolveOrAssignVoice(
                bookGroup = safeBook,
                speakerKey = finalSpeakerKey,
                settings = settings,
                hintContext = cleanSpeechParagraph,
                genderHint = smRes.gender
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
                        isDifficultCase = isDifficult
                    )
                )
            }
        }
        return decisions
    }

    private suspend fun invokeGatedLocalLlm(
        bookKey: String,
        smRes: DialogueStateMachine.StateAttributionResult,
        settings: ProxySettings
    ): Pair<String, String>? {
        val backend = modelLifecycleManager.acquireLocalLlmOrNull(settings) ?: return null
        val candidates = buildCandidatePool(bookKey, smRes)
        if (candidates.size < 2) return null

        val history = stateMachine.getRecentHistory(bookKey)
            .takeLast(8)
            .map { rec ->
                val tag = rec.speakerName ?: "旁白"
                "[$tag] ${rec.utteranceText}"
            }

        val timeoutMs = settings.localLlmTimeoutMs.coerceIn(300L, 4000L)
        return withTimeoutOrNull(timeoutMs) {
            backend.chooseSpeaker(
                recentAnnotatedLines = history,
                targetUtterance = smRes.segment.text,
                candidates = candidates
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
                    confidence = 1.0
                )
                val list = logDeque.toMutableList()
                list[idx] = updated
                logDeque.clear()
                logDeque.addAll(list)
                _liveLogs.value = logDeque.reversed()
            }
        }
    }

    private fun appendLiveLog(item: AttributionLogItem) {
        synchronized(logDeque) {
            if (logDeque.size >= 50) logDeque.removeFirst()
            logDeque.addLast(item)
            _liveLogs.value = logDeque.reversed()
        }
    }
}
