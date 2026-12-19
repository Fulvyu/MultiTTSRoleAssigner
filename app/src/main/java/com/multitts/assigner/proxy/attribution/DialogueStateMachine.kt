package com.multitts.assigner.proxy.attribution

import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.InferenceTier
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.compat.UtteranceSegment
import com.multitts.assigner.engine.FastChineseNer
import com.multitts.assigner.engine.NerEntity
import com.multitts.assigner.engine.NerModelData
import java.util.concurrent.ConcurrentHashMap

/**
 * 6 级中文小说对话场景状态机（0 延迟核心大脑）：
 *   L1 显式提示词（兼容分号道；/冒号/后置动词，并剔除“看着/对/向 + 宾语”抢麦）；
 *   L2 纯动作/神态/心理主语继承（支持段内前置动作冒号、段内后置自身动作、跨段上一段纯动作继承，隔离听者反应词）；
 *   L3 听话人反排除（“老张，你先走！” 排除被呼唤者）；
 *   L4 性别约束代词共指消解（他/她/对方/我，与宾语剔除联动）；
 *   L5 书信/自述独白锁 & 长陈述连续分自然段 vs 双人 Ping-Pong 轮换 + Lookahead 双向校验；
 *   L6 置信度门控（标记低置信度或多人歧义句供增强档端侧小 LLM 裁决）。
 */
class DialogueStateMachine(
    private val modelData: NerModelData,
    private val roleRegistry: RoleRegistry
) {
    private val fastNer = FastChineseNer(modelData)
    private val bookScenes = ConcurrentHashMap<String, BookSceneState>()

    /** 可选外部注入 BERT NER，未注入时自动使用内置 FastChineseNer */
    var customNerExtractor: ((String) -> List<NerEntity>)? = null

    /** 可选常见双字词防火墙（如 assets/ner/common_bigrams.txt），用于拦截 房间大/成之后 等伪人名 */
    var commonBigrams: Set<String> = emptySet()

    data class CastMember(
        val name: String,
        var gender: Gender = Gender.UNKNOWN,
        var recencyScore: Double = 1.0,
        var lastSpokeTurn: Int = -100,
        var lastMentionedTurn: Int = -100
    )

    data class DialoguePairState(
        val speakerA: String,
        val speakerB: String,
        var turns: Int = 1,
        var lastTurn: Int = 0
    ) {
        fun other(speaker: String): String? = when (speaker) {
            speakerA -> speakerB
            speakerB -> speakerA
            else -> null
        }

        fun contains(speaker: String): Boolean = speaker == speakerA || speaker == speakerB
    }

    enum class MonologueKind { LETTER_TEXT, LONG_SPEECH }

    data class MonologueLock(
        val speaker: String,
        val kind: MonologueKind,
        var remainingStrength: Int = 16
    )

    data class HistoryRecord(
        val turn: Int,
        val rawParagraph: String,
        val speakerKey: String?,
        val speakerName: String?,
        val segmentType: SegmentType,
        val utteranceText: String
    )

    class BookSceneState {
        val activeCast = LinkedHashMap<String, CastMember>()
        var dialoguePair: DialoguePairState? = null
        var monologueLock: MonologueLock? = null
        var pendingDocumentContext: Boolean = false
        var lastSpeaker: String? = null
        var lastUtteranceText: String = ""
        var lastNarrationActor: String? = null
        var lastNarrationIsListenerReaction: Boolean = false
        var lastNarrationTurn: Int = -100
        var lastParagraphWasPureNarration: Boolean = false
        var lastParagraphWasShortComment: Boolean = false
        var lastNarrationWasMultiActor: Boolean = false
        var firstPersonDetected: Boolean = false
        var turnIndex: Int = 0
        val recentHistory = ArrayDeque<HistoryRecord>(16)

        fun pushHistory(record: HistoryRecord) {
            if (recentHistory.size >= 14) recentHistory.removeFirst()
            recentHistory.addLast(record)
        }
    }

    /** 清空单本书的场景记忆（切书或重新开始评测时调用） */
    fun resetBook(bookKey: String) {
        bookScenes.remove(bookKey)
    }

    fun resetAll() {
        bookScenes.clear()
    }

    /** 获取当前最近上下文历史供增强档小 LLM 提示词组装 */
    fun getRecentHistory(bookKey: String): List<HistoryRecord> {
        return bookScenes[bookKey]?.recentHistory?.toList().orEmpty()
    }

    /** 获取当前在场角色候选池（供增强档封闭单选） */
    fun getActiveCastSnapshot(bookKey: String): List<CastMember> {
        return bookScenes[bookKey]?.activeCast?.values
            ?.sortedByDescending { it.recencyScore }
            .orEmpty()
    }

    /** 人工纠错或外部 LLM 裁决后同步回写状态机内部记忆 */
    fun overrideLastSpeaker(bookKey: String, correctedSpeaker: String) {
        val scene = bookScenes[bookKey] ?: return
        val prevLast = scene.lastSpeaker
        val canonical = roleRegistry.canonicalizeName(bookKey, correctedSpeaker)
        touchCast(bookKey, scene, canonical, spokeNow = true, hintContext = "")
        if (prevLast != null && prevLast != canonical &&
            prevLast != SpecialRoles.NARRATOR_KEY && prevLast != SpecialRoles.SYSTEM_KEY
        ) {
            scene.dialoguePair = DialoguePairState(prevLast, canonical, turns = 2, lastTurn = scene.turnIndex)
        }
        scene.lastSpeaker = canonical
    }

    /**
     * 处理单个自然段，返回该段内每个片段（旁白 / 对话 / 系统 / 心理独白）的状态机归属结果。
     * @param lookaheadParagraph 预读队列中紧邻的下一自然段（可选，0 延迟提升续说/换人判断准度）
     */
    fun processParagraph(
        bookKey: String,
        paragraph: String,
        segments: List<UtteranceSegment>,
        lookaheadParagraph: String? = null,
        enableFirstPersonProtagonist: Boolean = true
    ): List<StateAttributionResult> {
        val scene = bookScenes.getOrPut(bookKey) { BookSceneState() }
        scene.turnIndex++

        if (segments.isEmpty()) return emptyList()

        // 在场角色近因衰减
        val iter = scene.activeCast.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            e.value.recencyScore *= 0.90
            if (scene.turnIndex - e.value.lastMentionedTurn > 28 &&
                scene.turnIndex - e.value.lastSpokeTurn > 28 &&
                scene.activeCast.size > 8
            ) {
                iter.remove()
            }
        }

        // 检查第一人称特征
        if (enableFirstPersonProtagonist) {
            detectFirstPersonNarration(scene, segments)
        }

        // 纯旁白段处理：提取场景事件、切镜、书信引导与纯动作施事主语
        val hasDialogueOrThought = segments.any { it.type == SegmentType.DIALOGUE || it.type == SegmentType.THOUGHT }
        if (!hasDialogueOrThought) {
            processPureNarrationParagraph(bookKey, scene, paragraph, segments)
            return segments.map { seg ->
                if (seg.type == SegmentType.SYSTEM) {
                    StateAttributionResult(
                        segment = seg,
                        speakerKey = SpecialRoles.SYSTEM_KEY,
                        speakerName = SpecialRoles.SYSTEM_NAME,
                        gender = Gender.FEMALE,
                        confidence = 0.98,
                        tierUsed = InferenceTier.SYSTEM_RULE,
                        reason = "系统提示/面板框体"
                    )
                } else {
                    StateAttributionResult(
                        segment = seg,
                        speakerKey = SpecialRoles.NARRATOR_KEY,
                        speakerName = SpecialRoles.NARRATOR_NAME,
                        gender = Gender.MALE,
                        confidence = 1.0,
                        tierUsed = InferenceTier.NARRATION_DEFAULT,
                        reason = "旁白段落"
                    )
                }
            }
        }

        // 含对话/独白的段落：解析旁白引语中的人物（不读取引号内部人名入 activeCast！）
        val results = arrayOfNulls<StateAttributionResult>(segments.size)
        val lookaheadExplicitSpeaker = parseLookaheadExplicitSpeaker(bookKey, scene, lookaheadParagraph)

        // 先处理同段“显式归属 / 动作归属 / 夹心 / 相邻连写组”
        val adjacentExplicitSpeaker = HashMap<Int, Pair<String, String>>() // adjacentGroupId -> (speaker, reason)
        val adjacentConfidence = HashMap<Int, Double>()

        for (i in segments.indices) {
            val seg = segments[i]
            if (seg.type == SegmentType.NARRATION) {
                results[i] = StateAttributionResult(
                    segment = seg,
                    speakerKey = SpecialRoles.NARRATOR_KEY,
                    speakerName = SpecialRoles.NARRATOR_NAME,
                    gender = Gender.MALE,
                    confidence = 1.0,
                    tierUsed = InferenceTier.NARRATION_DEFAULT,
                    reason = "旁白"
                )
                continue
            }
            if (seg.type == SegmentType.SYSTEM) {
                results[i] = StateAttributionResult(
                    segment = seg,
                    speakerKey = SpecialRoles.SYSTEM_KEY,
                    speakerName = SpecialRoles.SYSTEM_NAME,
                    gender = Gender.FEMALE,
                    confidence = 0.98,
                    tierUsed = InferenceTier.SYSTEM_RULE,
                    reason = "系统提示/面板框体"
                )
                continue
            }

            val beforeNar = if (i > 0 && segments[i - 1].type == SegmentType.NARRATION) segments[i - 1].text else ""
            val afterNar = if (i + 1 < segments.size && segments[i + 1].type == SegmentType.NARRATION) segments[i + 1].text else ""

            val res = attributeSingleUtterance(
                bookKey = bookKey,
                scene = scene,
                paragraph = paragraph,
                seg = seg,
                beforeNar = beforeNar,
                afterNar = afterNar,
                lookaheadExplicitSpeaker = if (i == segments.lastIndex || (i == segments.lastIndex - 1 && segments.last().type == SegmentType.NARRATION)) {
                    lookaheadExplicitSpeaker
                } else null,
                enableFirstPersonProtagonist = enableFirstPersonProtagonist
            )
            results[i] = res

            if (seg.adjacentGroupId >= 0 && res.confidence >= 0.90) {
                adjacentExplicitSpeaker[seg.adjacentGroupId] = res.speakerKey to res.reason
                adjacentConfidence[seg.adjacentGroupId] = res.confidence
            }
        }

        // 回传同段相邻连写双引号组的尾部显式归属（解决 “...”“...”刘小雨道。）
        for (i in segments.indices) {
            val seg = segments[i]
            val current = results[i] ?: continue
            if (seg.adjacentGroupId >= 0 && current.confidence < 0.90) {
                val groupWinner = adjacentExplicitSpeaker[seg.adjacentGroupId]
                if (groupWinner != null) {
                    val g = roleRegistry.inferGenderForName(bookKey, groupWinner.first, paragraph)
                    results[i] = current.copy(
                        speakerKey = groupWinner.first,
                        speakerName = displayNameFor(groupWinner.first),
                        gender = g,
                        confidence = (adjacentConfidence[seg.adjacentGroupId] ?: 0.94) - 0.01,
                        tierUsed = InferenceTier.STATE_MACHINE,
                        reason = "相邻双引号同组继承(${groupWinner.second})",
                        isAmbiguous = false
                    )
                }
            }
        }

        // 依据最终结果更新状态机记忆
        for (res in results) {
            val r = res ?: continue
            if (r.segment.type == SegmentType.DIALOGUE || r.segment.type == SegmentType.THOUGHT) {
                val sp = r.speakerKey
                if (sp != SpecialRoles.NARRATOR_KEY && sp != SpecialRoles.SYSTEM_KEY) {
                    val prev = scene.lastSpeaker
                    touchCast(bookKey, scene, sp, spokeNow = true, hintContext = paragraph)
                    if (prev != null && prev != sp &&
                        prev != SpecialRoles.NARRATOR_KEY && prev != SpecialRoles.SYSTEM_KEY
                    ) {
                        val existingPair = scene.dialoguePair
                        if (existingPair != null && existingPair.contains(prev) && existingPair.contains(sp)) {
                            existingPair.turns++
                            existingPair.lastTurn = scene.turnIndex
                        } else {
                            scene.dialoguePair = DialoguePairState(prev, sp, turns = 2, lastTurn = scene.turnIndex)
                        }
                    }
                    scene.lastSpeaker = sp
                    scene.lastUtteranceText = r.segment.text
                }
                scene.pushHistory(
                    HistoryRecord(
                        turn = scene.turnIndex,
                        rawParagraph = paragraph,
                        speakerKey = r.speakerKey,
                        speakerName = r.speakerName,
                        segmentType = r.segment.type,
                        utteranceText = r.segment.text
                    )
                )
            }
        }

        // 检查段尾是否出现通话挂断等退场事件
        if (CALL_END_REGEX.containsMatchIn(paragraph)) {
            scene.dialoguePair = null
            scene.monologueLock = null
        }

        scene.lastParagraphWasPureNarration = false
        scene.lastParagraphWasShortComment = false
        scene.pendingDocumentContext = false

        return results.filterNotNull()
    }

    private fun processPureNarrationParagraph(
        bookKey: String,
        scene: BookSceneState,
        paragraph: String,
        segments: List<UtteranceSegment>
    ) {
        val clean = paragraph.trim()

        // 1. 强转场重置检测
        if (SCENE_BREAK_REGEX.containsMatchIn(clean)) {
            scene.dialoguePair = null
            scene.monologueLock = null
            scene.lastNarrationActor = null
        }

        // 2. 文档/书信/纸条引出检测（如 羊皮纸上写着一行字。）
        if (DOCUMENT_CUE_REGEX.containsMatchIn(clean)) {
            scene.pendingDocumentContext = true
            scene.dialoguePair = null
            scene.monologueLock = null
        }

        // 3. 通话/会面引出检测（如 刘小雨接到了杨间的电话）
        val callMatch = CALL_INTRO_REGEX.find(clean)
        if (callMatch != null) {
            val leftPart = callMatch.groupValues[1]
            val rightPart = callMatch.groupValues[2]
            val pA = extractPersonsFromClause(bookKey, leftPart, hasSpeechVerbEnd = false).firstOrNull()?.name
            val pB = extractPersonsFromClause(bookKey, rightPart, hasSpeechVerbEnd = false).firstOrNull()?.name
            if (pA != null && pB != null && pA != pB) {
                touchCast(bookKey, scene, pA, spokeNow = false, hintContext = clean)
                touchCast(bookKey, scene, pB, spokeNow = false, hintContext = clean)
                scene.dialoguePair = DialoguePairState(pA, pB, turns = 1, lastTurn = scene.turnIndex)
                scene.monologueLock = null
                scene.lastNarrationActor = pA
                scene.lastNarrationIsListenerReaction = false
                scene.lastNarrationTurn = scene.turnIndex
                scene.lastParagraphWasPureNarration = true
                scene.lastParagraphWasShortComment = false
                scene.pushHistory(HistoryRecord(scene.turnIndex, clean, SpecialRoles.NARRATOR_KEY, SpecialRoles.NARRATOR_NAME, SegmentType.NARRATION, clean))
                return
            }
        }

        // 4. 抽取旁白人物并区分施事主语 vs 听者反应/宾语/多人并列主语
        val isListenerReact = LISTENER_REACTION_REGEX.containsMatchIn(clean)
        val firstClause = clean.split('，', ',', '。', '！', '？', '；').firstOrNull()?.trim().orEmpty()
        val firstClauseCleaned = stripListenerObjectClause(bookKey, scene, firstClause)
        val firstClauseSubjects = extractPersonsFromClause(bookKey, firstClauseCleaned, hasSpeechVerbEnd = false)
            .filter { !isIgnoredNonRoleWord(it.name) }
        val isMultiActorSubject = firstClauseSubjects.count { ent ->
            val suf = firstClauseCleaned.substring(ent.end)
            val pre = firstClauseCleaned.substring(0, ent.start)
            !OBJECT_PREFIX_REGEX.containsMatchIn(pre) && !(suf.startsWith("的") && suf.length >= 2)
        } >= 2

        val subjectActor = findPrimarySubjectEntity(firstClauseCleaned, firstClauseSubjects)?.name

        // 记录所有合法出现在旁白中的实体性别（但注意“被监听的对象”不篡改主语动作人）
        val allEntities = extractPersonsFromClause(bookKey, clean, hasSpeechVerbEnd = false)
        for (ent in allEntities) {
            if (!isIgnoredNonRoleWord(ent.name)) {
                touchCast(bookKey, scene, ent.name, spokeNow = false, hintContext = clean)
            }
        }

        scene.lastNarrationWasMultiActor = isMultiActorSubject
        if (subjectActor != null && !isListenerReact) {
            scene.lastNarrationActor = subjectActor
            scene.lastNarrationIsListenerReaction = false
            scene.lastNarrationTurn = scene.turnIndex
            scene.lastParagraphWasShortComment = false
            // 新角色在旁白执行独立物理动作时，解除书信独白锁
            if (scene.monologueLock != null && scene.monologueLock!!.speaker != subjectActor) {
                scene.monologueLock = null
            }
        } else if (isListenerReact) {
            scene.lastNarrationIsListenerReaction = true
            scene.lastParagraphWasShortComment = false
            // 如果当前是听着X的描述（例如“听着杨间的描述。”），不覆盖 lastNarrationActor，维持刚才真正的主角/监听者
        } else if (clean.length <= 16 && !clean.contains('，')) {
            // 极短心理感想句（如“鬼奴印？”、“A级。”、“还不是一样要死。”）维持上一动作状态不被稀释
            scene.lastParagraphWasShortComment = true
        }

        // 更新女性/男性旁白代词性别线索（如 “她当即很重视起来。”）
        if (clean.startsWith("她") && scene.lastNarrationActor != null) {
            scene.activeCast[scene.lastNarrationActor]?.gender = Gender.FEMALE
        } else if (clean.startsWith("他") && scene.lastNarrationActor != null) {
            scene.activeCast[scene.lastNarrationActor]?.gender = Gender.MALE
        }

        scene.lastParagraphWasPureNarration = true
        scene.pushHistory(HistoryRecord(scene.turnIndex, clean, SpecialRoles.NARRATOR_KEY, SpecialRoles.NARRATOR_NAME, SegmentType.NARRATION, clean))
    }

    private fun attributeSingleUtterance(
        bookKey: String,
        scene: BookSceneState,
        paragraph: String,
        seg: UtteranceSegment,
        beforeNar: String,
        afterNar: String,
        lookaheadExplicitSpeaker: String?,
        enableFirstPersonProtagonist: Boolean
    ): StateAttributionResult {
        val scores = LinkedHashMap<String, Double>()
        val reasons = LinkedHashMap<String, String>()

        fun addScore(speaker: String, delta: Double, reason: String) {
            val canonical = if (speaker.startsWith("__")) speaker else roleRegistry.canonicalizeName(bookKey, speaker)
            scores[canonical] = (scores[canonical] ?: 0.0) + delta
            if (!reasons.containsKey(canonical)) {
                reasons[canonical] = reason
            }
        }

        // ===================== L1 显式前后置提示词 =====================
        // 1a. 前置显式提示（如 杨间道；/ 然后他看着车内的王彬和王海燕道：/ 刘小雨愣了一下道；）
        if (beforeNar.isNotBlank()) {
            val l1Before = matchExplicitSpeakerBefore(bookKey, scene, beforeNar, enableFirstPersonProtagonist)
            if (l1Before != null) {
                return buildResult(
                    bookKey, scene, seg, l1Before.first,
                    confidence = l1Before.second,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = l1Before.third,
                    paragraph = paragraph
                )
            }
        }
        // 1b. 后置显式提示（如 杨间道。/ 刘小雨又忽的问道。）
        if (afterNar.isNotBlank()) {
            val l1After = matchExplicitSpeakerAfter(bookKey, scene, afterNar, enableFirstPersonProtagonist)
            if (l1After != null) {
                return buildResult(
                    bookKey, scene, seg, l1After.first,
                    confidence = l1After.second,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = l1After.third,
                    paragraph = paragraph
                )
            }
        }

        // ===================== L2 纯动作/神态/心理无“说/道”主语继承 =====================
        // L2a. 同段前置纯动作 + 冒号/分号（如 电话那头杨间听到这些话，心一沉：“……”）
        if (beforeNar.isNotBlank() && COLON_OR_SEMI_END.containsMatchIn(beforeNar)) {
            val preActor = extractSpeakerFromActionBeforeColon(bookKey, scene, beforeNar, enableFirstPersonProtagonist)
            if (preActor != null) {
                return buildResult(
                    bookKey, scene, seg, preActor,
                    confidence = 0.89,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = "L2a段内前置动作+冒号归属($preActor)",
                    paragraph = paragraph
                )
            }
        }

        // L2b. 同段后置自身动作/神态（如 “......”杨间脸一黑。 / “等，等等。”刘小雨...急忙制止了他。 / “还好。”杨间挂掉了电话。）
        if (afterNar.isNotBlank()) {
            val postActor = extractSpeakerFromPostAction(bookKey, scene, afterNar, enableFirstPersonProtagonist)
            if (postActor != null) {
                return buildResult(
                    bookKey, scene, seg, postActor,
                    confidence = 0.88,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = "L2b段内后置动作/神态归属($postActor)",
                    paragraph = paragraph
                )
            }
        }

        //提前检测对话内呼唤的听话人（Vocative），防止被 L2c 跨段猜测直接判给被叫的人（如 “老张，你先走！”）
        val vocativeTarget = extractVocativeTarget(bookKey, scene, seg.text)

        // L2c. 跨段上一段纯动作/神态主语继承（仅限单人主语动作段；多人并列对视/站立绝不独断继承，留给L3或L6门控）
        if (beforeNar.isBlank() && afterNar.isBlank() &&
            scene.lastParagraphWasPureNarration &&
            !scene.lastParagraphWasShortComment &&
            !scene.lastNarrationIsListenerReaction &&
            !scene.lastNarrationWasMultiActor &&
            scene.lastNarrationActor != null &&
            (scene.turnIndex - scene.lastNarrationTurn) <= 2 &&
            scene.monologueLock == null
        ) {
            val actor = scene.lastNarrationActor!!
            if ((vocativeTarget == null || vocativeTarget != actor) &&
                (scene.lastSpeaker != actor || scene.lastSpeaker == null)
            ) {
                return buildResult(
                    bookKey, scene, seg, actor,
                    confidence = 0.86,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = "L2c跨段动作/神态主语继承($actor)",
                    paragraph = paragraph
                )
            }
        }

        // ===================== L5-A 书信/自报家门独白锁（优先于一般轮换） =====================
        val selfIntroName = extractSelfIntroName(bookKey, seg.text)
        if (selfIntroName != null && (scene.pendingDocumentContext || scene.lastSpeaker == null)) {
            scene.monologueLock = MonologueLock(selfIntroName, MonologueKind.LETTER_TEXT, remainingStrength = 20)
            touchCast(bookKey, scene, selfIntroName, spokeNow = true, hintContext = paragraph)
            return buildResult(
                bookKey, scene, seg, selfIntroName,
                confidence = 0.91,
                tier = InferenceTier.STATE_MACHINE,
                reason = "L5书信/自述主语锁定($selfIntroName)",
                paragraph = paragraph
            )
        }
        val activeLock = scene.monologueLock
        if (activeLock != null && activeLock.remainingStrength > 0 && beforeNar.isBlank() && afterNar.isBlank()) {
            activeLock.remainingStrength--
            return buildResult(
                bookKey, scene, seg, activeLock.speaker,
                confidence = 0.88,
                tier = InferenceTier.STATE_MACHINE,
                reason = "L5连续独白/信件继承(${activeLock.speaker})",
                paragraph = paragraph
            )
        }

        // ===================== L3 听话人反排除（Vocative Exclusion） =====================
        if (vocativeTarget != null) {
            addScore(vocativeTarget, -0.85, "L3对话内被呼唤为听话人(排除)")
            val pair = scene.dialoguePair
            if (pair != null && pair.contains(vocativeTarget)) {
                val speaker = pair.other(vocativeTarget)
                if (speaker != null) {
                    addScore(speaker, 0.88, "L3听话人反排除($vocativeTarget→$speaker)")
                }
            } else {
                // 在当前活跃人物中给非被称呼方加分
                val otherCandidates = scene.activeCast.values
                    .filter { it.name != vocativeTarget && (scene.turnIndex - it.lastMentionedTurn <= 12 || scene.turnIndex - it.lastSpokeTurn <= 12) }
                    .sortedByDescending { it.recencyScore }
                if (otherCandidates.size == 1) {
                    addScore(otherCandidates[0].name, 0.86, "L3双人反排除(${vocativeTarget})")
                }
            }
        }

        // ===================== L4 代词/称谓线索（若前后旁白含代词） =====================
        val sideContext = "$beforeNar $afterNar".trim()
        if (sideContext.isNotBlank()) {
            val pronounResolved = resolveGenderedPronoun(bookKey, scene, sideContext, enableFirstPersonProtagonist)
            if (pronounResolved != null) {
                addScore(pronounResolved, 0.84, "L4性别约束代词共指($pronounResolved)")
            }
        }

        // 特殊：如果是心理独白 segment，优先取同段紧邻前置动作主语，其次取当前焦点人物
        if (seg.type == SegmentType.THOUGHT) {
            val preThinker = if (beforeNar.isNotBlank()) {
                val preEnts = extractPersonsFromClause(bookKey, beforeNar, hasSpeechVerbEnd = false)
                    .filter { !isIgnoredNonRoleWord(it.name) }
                findPrimarySubjectEntity(beforeNar, preEnts)?.name ?: preEnts.lastOrNull()?.name
            } else null
            val thinker = preThinker ?: scene.lastNarrationActor ?: scene.lastSpeaker ?: pickTopActiveCast(scene)
            if (thinker != null) {
                return buildResult(
                    bookKey, scene, seg, thinker,
                    confidence = 0.85,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = "心理独白归属焦点角色($thinker)",
                    paragraph = paragraph
                )
            }
        }

        // ===================== L5-B 连续长陈述续说 vs 双人 Ping-Pong 轮换 =====================
        val prevSpeaker = scene.lastSpeaker
        val pair = scene.dialoguePair
        if (prevSpeaker != null && pair != null && pair.contains(prevSpeaker)) {
            val otherSpeaker = pair.other(prevSpeaker)!!
            val recentActiveCount = scene.activeCast.values.count {
                scene.turnIndex - maxOf(it.lastSpokeTurn, it.lastMentionedTurn) <= 6
            }

            // 检测多人混杂场景：若近期 3+ 个不属同一对话对的角色交替登场且无任何明确线索，降低置信度交由 L6 门控
            val prevText = scene.lastUtteranceText.trim()
            val currText = seg.text.trim()

            val prevEndedWithQuestion = prevText.endsWith("？") || prevText.endsWith("?") ||
                QUESTION_TAIL_REGEX.containsMatchIn(prevText)
            val currStartsWithResponse = RESPONSE_PREFIX_REGEX.containsMatchIn(currText)
            val prevIsShort = prevText.length <= 24
            val currIsShort = currText.length <= 22
            val prevIsLongMonologue = prevText.length >= 42 && !prevEndedWithQuestion
            val currIsLongElaboration = currText.length >= 36 && !currStartsWithResponse

            var switchScore = 0.22
            var continueScore = 0.0

            if (prevEndedWithQuestion) switchScore += 0.45
            if (currStartsWithResponse) switchScore += 0.35
            if (prevIsShort || currIsShort) switchScore += 0.25

            if (prevIsLongMonologue && currIsLongElaboration) {
                continueScore += 0.56
            }
            if (CONTINUATION_PREFIX_REGEX.containsMatchIn(currText)) {
                continueScore += 0.22
            }

            // Lookahead 双向一致性校验
            if (lookaheadExplicitSpeaker != null) {
                if (lookaheadExplicitSpeaker == otherSpeaker && !prevEndedWithQuestion && !currStartsWithResponse) {
                    continueScore += 0.35
                } else if (lookaheadExplicitSpeaker == prevSpeaker && (currIsShort || prevIsShort || currStartsWithResponse)) {
                    switchScore += 0.35
                }
            }

            // 如果之前发生过明显的 L3 反排除，合并进总分
            val existingPrevScore = scores[prevSpeaker] ?: 0.0
            val existingOtherScore = scores[otherSpeaker] ?: 0.0

            val finalSwitch = existingOtherScore + switchScore
            val finalContinue = existingPrevScore + continueScore

            if (finalContinue > finalSwitch) {
                addScore(prevSpeaker, 0.80, "L5长陈述同人续说(续=${"%.2f".format(finalContinue)}>换=${"%.2f".format(finalSwitch)})")
            } else {
                addScore(otherSpeaker, 0.80, "L5双人Ping-Pong轮换(换=${"%.2f".format(finalSwitch)}>=续=${"%.2f".format(finalContinue)})")
            }

            // 如果处于 3 人以上真实活跃混战且双方分差很小，强制标记歧义让增强档小 LLM 介入
            if (recentActiveCount >= 3 && kotlin.math.abs(finalSwitch - finalContinue) < 0.25 && vocativeTarget == null) {
                val winner = if (finalContinue > finalSwitch) prevSpeaker else otherSpeaker
                val conf = 0.62
                return buildResult(
                    bookKey, scene, seg, winner,
                    confidence = conf,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = "L6多人场景低置信度歧义(${recentActiveCount}人在场)",
                    paragraph = paragraph,
                    forceAmbiguous = true,
                    candidateScores = buildGroupCandidates(scene, scores)
                )
            }
        }

        // 若以上均未充分决出，从 activeCast 最近高分候选者做 L6 评估
        if (scores.isEmpty()) {
            val ranked = scene.activeCast.values
                .sortedByDescending { it.recencyScore }
                .take(4)
            if (ranked.isNotEmpty()) {
                val top = ranked[0]
                val margin = if (ranked.size > 1) top.recencyScore - ranked[1].recencyScore else top.recencyScore
                val conf = if (ranked.size == 1) 0.78 else (0.58 + (margin * 0.25).coerceAtMost(0.22))
                val cands = ranked.associate { it.name to it.recencyScore }
                return buildResult(
                    bookKey, scene, seg, top.name,
                    confidence = conf,
                    tier = InferenceTier.STATE_MACHINE,
                    reason = if (ranked.size >= 3) "L6多候选近因兜底(待增强裁决)" else "L5活跃角色近因兜底",
                    paragraph = paragraph,
                    forceAmbiguous = conf < 0.72 || (ranked.size >= 3 && margin < 0.2),
                    candidateScores = cands
                )
            }

            val fallbackKey = if (enableFirstPersonProtagonist && scene.firstPersonDetected) {
                SpecialRoles.PROTAGONIST_KEY
            } else {
                SpecialRoles.UNKNOWN_MALE_KEY
            }
            return buildResult(
                bookKey, scene, seg, fallbackKey,
                confidence = 0.40,
                tier = InferenceTier.FALLBACK,
                reason = "冷启动无在场人物兜底",
                paragraph = paragraph,
                forceAmbiguous = true
            )
        }

        val sorted = scores.entries.filter { it.value >= 0.0 }.sortedByDescending { it.value }
        if (sorted.isEmpty()) {
            val fallback = scene.activeCast.values
                .firstOrNull { it.name != vocativeTarget }?.name
                ?: SpecialRoles.UNKNOWN_MALE_KEY
            return buildResult(
                bookKey, scene, seg, fallback,
                confidence = 0.45,
                tier = InferenceTier.FALLBACK,
                reason = "排除被呼唤听话人后兜底",
                paragraph = paragraph,
                forceAmbiguous = true,
                candidateScores = scores.toMap()
            )
        }
        val top1 = sorted[0]
        val top2Val = sorted.getOrNull(1)?.value ?: 0.0
        val margin = top1.value - top2Val
        val conf = top1.value.coerceIn(0.45, 0.94)
        val isAmb = conf < 0.72 || (sorted.size >= 2 && margin < 0.15)
        return buildResult(
            bookKey, scene, seg, top1.key,
            confidence = conf,
            tier = InferenceTier.STATE_MACHINE,
            reason = reasons[top1.key] ?: "状态机综合评分",
            paragraph = paragraph,
            forceAmbiguous = isAmb,
            candidateScores = scores.toMap()
        )
    }

    // =========================================================================
    // 核心语法与实体解析子方法
    // =========================================================================

    private fun matchExplicitSpeakerBefore(
        bookKey: String,
        scene: BookSceneState,
        beforeNar: String,
        enableFirstPerson: Boolean
    ): Triple<String, Double, String>? {
        val clause = trimToLastSentence(beforeNar)
        val verbMatch = SPEECH_VERB_TAIL_REGEX.find(clause) ?: return null
        val preVerbPart = clause.substring(0, verbMatch.range.first).trim()

        // 剔除听话人引导词右侧宾语（如 然后他看着车内的王彬和王海燕道： -> 仅保留左部 然后他）
        val leftSubjectPart = stripListenerObjectClause(bookKey, scene, preVerbPart)

        // 先在左部找显式人名（优先取真正主语位置或已出场角色，避免末尾状语噪声抢麦）
        val persons = extractPersonsFromClause(bookKey, leftSubjectPart, hasSpeechVerbEnd = true)
            .filter { !isIgnoredNonRoleWord(it.name) }
        if (persons.isNotEmpty()) {
            val primary = findPrimarySubjectEntity(leftSubjectPart, persons)
            val activeKnown = bookScenes[bookKey]?.activeCast?.keys.orEmpty()
            val chosen = persons.lastOrNull { it.name in activeKnown && it == primary }?.name
                ?: primary?.name
                ?: persons.last().name
            return Triple(chosen, 0.96, "L1前置显式说话人($chosen)")
        }

        // 若左部无显式人名（如 "然后他..."），检查主语代词共指（L1+L4）
        if (enableFirstPerson && FIRST_PERSON_SUBJECT_REGEX.containsMatchIn(leftSubjectPart)) {
            return Triple(SpecialRoles.PROTAGONIST_KEY, 0.93, "L1+L4第一人称主语(我)")
        }
        val pronounSpeaker = resolveGenderedPronoun(bookKey, scene, leftSubjectPart, enableFirstPerson)
        if (pronounSpeaker != null) {
            return Triple(pronounSpeaker, 0.91, "L1+L4排除宾语后代词共指($pronounSpeaker)")
        }

        // 若本句仅有说话动词（如 “接着道：”），继承上一段施事主语或刚发言人
        val inherited = scene.lastNarrationActor ?: scene.lastSpeaker
        if (inherited != null && inherited != SpecialRoles.NARRATOR_KEY) {
            return Triple(inherited, 0.87, "L1零主语说话动词延续($inherited)")
        }
        return null
    }

    private fun matchExplicitSpeakerAfter(
        bookKey: String,
        scene: BookSceneState,
        afterNar: String,
        enableFirstPerson: Boolean
    ): Triple<String, Double, String>? {
        val sentence = trimToFirstSentence(afterNar)
        val verbMatch = SPEECH_VERB_TAIL_REGEX.find(sentence) ?: return null
        val preVerbPart = sentence.substring(0, verbMatch.range.first).trim()
        val leftSubjectPart = stripListenerObjectClause(bookKey, scene, preVerbPart)

        val persons = extractPersonsFromClause(bookKey, leftSubjectPart, hasSpeechVerbEnd = true)
            .filter { !isIgnoredNonRoleWord(it.name) }
        if (persons.isNotEmpty()) {
            val chosen = persons.last().name
            return Triple(chosen, 0.96, "L1后置显式说话人($chosen)")
        }

        if (enableFirstPerson && FIRST_PERSON_SUBJECT_REGEX.containsMatchIn(leftSubjectPart)) {
            return Triple(SpecialRoles.PROTAGONIST_KEY, 0.92, "L1后置第一人称(我)")
        }
        val pronounSpeaker = resolveGenderedPronoun(bookKey, scene, leftSubjectPart, enableFirstPerson)
        if (pronounSpeaker != null) {
            return Triple(pronounSpeaker, 0.89, "L1+L4后置代词共指($pronounSpeaker)")
        }
        return null
    }

    /** L2a: 前置纯动作+冒号/分号（无显式说话动词，如 电话那头杨间听到这些话，心一沉：“……”） */
    private fun extractSpeakerFromActionBeforeColon(
        bookKey: String,
        scene: BookSceneState,
        beforeNar: String,
        enableFirstPerson: Boolean
    ): String? {
        val clause = trimToLastSentence(beforeNar)
            .replace(COLON_OR_SEMI_END, "")
            .trim()
        if (clause.length < 2) return null

        // 若句内含逗号（如 "电话那头杨间听到这些话，心一沉"），从全句找施事主语（优先第一分句主语，因后半句常为省略主语的神态）
        val cleanedLeft = stripListenerObjectClause(bookKey, scene, clause)
        val persons = extractPersonsFromClause(bookKey, cleanedLeft, hasSpeechVerbEnd = false)
            .filter { !isIgnoredNonRoleWord(it.name) }
        if (persons.isNotEmpty()) {
            // 若有多小句，优先取作为动作发出者的前部主语；若在 "XX对着YY" 后已剥离 YY，这里取第一个施事主语
            return findPrimarySubjectEntity(cleanedLeft, persons)?.name ?: persons.first().name
        }
        if (enableFirstPerson && FIRST_PERSON_SUBJECT_REGEX.containsMatchIn(cleanedLeft)) {
            return SpecialRoles.PROTAGONIST_KEY
        }
        return resolveGenderedPronoun(bookKey, scene, cleanedLeft, enableFirstPerson)
    }

    /** L2b: 后置纯动作/神态（如 “......”杨间脸一黑。 / “等，等等。”刘小雨...制止了他。） */
    private fun extractSpeakerFromPostAction(
        bookKey: String,
        scene: BookSceneState,
        afterNar: String,
        enableFirstPerson: Boolean
    ): String? {
        val sentence = trimToFirstSentence(afterNar).trim()
        if (sentence.length < 2) return null
        // 严格过滤明确的听者反应句，避免听话人抢麦（如 “杨间听到这里嘴角一抽”）
        if (LISTENER_REACTION_REGEX.containsMatchIn(sentence)) return null

        val firstClause = sentence.split('，', ',', '。', '！', '？', '；').firstOrNull()?.trim().orEmpty()
        val persons = extractPersonsFromClause(bookKey, firstClause, hasSpeechVerbEnd = false)
            .filter { !isIgnoredNonRoleWord(it.name) }
        if (persons.isNotEmpty()) {
            // 必须是第一小句的主语位置（人物在动词之前、不在“看着XX”或“的XX”之后）
            val sub = findPrimarySubjectEntity(firstClause, persons)
            if (sub != null) return sub.name
        }
        if (enableFirstPerson && (firstClause.startsWith("我") || firstClause.startsWith("咱"))) {
            return SpecialRoles.PROTAGONIST_KEY
        }
        if (firstClause.startsWith("他") || firstClause.startsWith("她")) {
            return resolveGenderedPronoun(bookKey, scene, firstClause.take(2), enableFirstPerson)
        }
        return null
    }

    /**
     * 从旁白子句左侧剥离“听话人引导介词/视觉动词”右侧的宾语实体，同时将其注册到在场名单，
     * 防止如 `然后他看着车内的王彬和王海燕道` 误把王彬/王海燕当成说话人。
     */
    private fun stripListenerObjectClause(bookKey: String, scene: BookSceneState, clause: String): String {
        val m = LISTENER_PREP_SPLIT_REGEX.find(clause) ?: return clause
        val rightPart = clause.substring(m.range.first)
        // 右侧出现的人物仅登记在场（作潜在听话人），不参加本句说话人竞选
        val objPersons = extractPersonsFromClause(bookKey, rightPart, hasSpeechVerbEnd = false)
            .filter { !isIgnoredNonRoleWord(it.name) }
        for (op in objPersons) {
            touchCast(bookKey, scene, op.name, spokeNow = false, hintContext = rightPart)
        }
        return clause.substring(0, m.range.first).trim()
    }

    /** 找出一个子句中处于主语位置的人物实体（过滤掉 “的+名词” 修饰语或及物动词后的宾语） */
    private fun findPrimarySubjectEntity(clause: String, entities: List<NerEntity>): NerEntity? {
        for (ent in entities) {
            val prefix = clause.substring(0, ent.start)
            val suffix = clause.substring(ent.end)
            // 若实体前有明显听着/调来/看着/把/被/对等及物引导词，则它是宾语而非主语
            if (OBJECT_PREFIX_REGEX.containsMatchIn(prefix)) continue
            // 若实体紧跟 "的+名词"（如 "周正的档案"、"杨间的描述"），它是定语而非本句施事主语
            if (suffix.startsWith("的") && suffix.length >= 2) continue
            return ent
        }
        return null
    }

    private fun extractSubjectActor(bookKey: String, scene: BookSceneState, paragraph: String): String? {
        val firstClause = paragraph.split('，', ',', '。', '！', '？', '；').firstOrNull()?.trim().orEmpty()
        if (firstClause.isEmpty()) return null
        val cleaned = stripListenerObjectClause(bookKey, scene, firstClause)
        val entities = extractPersonsFromClause(bookKey, cleaned, hasSpeechVerbEnd = false)
            .filter { !isIgnoredNonRoleWord(it.name) }
        return findPrimarySubjectEntity(cleaned, entities)?.name
    }

    /** 预读偷看下一段显式说话人（仅用于协助区分“连续独白续说”与“轮换”） */
    private fun parseLookaheadExplicitSpeaker(
        bookKey: String,
        scene: BookSceneState,
        lookaheadParagraph: String?
    ): String? {
        if (lookaheadParagraph.isNullOrBlank()) return null
        val segs = TextSegmenter.segmentParagraph(lookaheadParagraph)
        for (i in segs.indices) {
            if (segs[i].type == SegmentType.DIALOGUE) {
                val bNar = if (i > 0 && segs[i - 1].type == SegmentType.NARRATION) segs[i - 1].text else ""
                val aNar = if (i + 1 < segs.size && segs[i + 1].type == SegmentType.NARRATION) segs[i + 1].text else ""
                val bHit = if (bNar.isNotBlank()) matchExplicitSpeakerBefore(bookKey, scene, bNar, true) else null
                if (bHit != null) return bHit.first
                val aHit = if (aNar.isNotBlank()) matchExplicitSpeakerAfter(bookKey, scene, aNar, true) else null
                if (aHit != null) return aHit.first
            }
        }
        return null
    }

    /** L3: 提取对话首尾称呼语（如 “老张，你先走！” 中的 老张） */
    private fun extractVocativeTarget(bookKey: String, scene: BookSceneState, dialogueText: String): String? {
        val text = dialogueText.trim()
        val headMatch = VOCATIVE_HEAD_REGEX.find(text)
        if (headMatch != null) {
            val cand = headMatch.groupValues[1].trim()
            val matched = matchActiveOrKnownName(bookKey, scene, cand)
            if (matched != null) return matched
        }
        val tailMatch = VOCATIVE_TAIL_REGEX.find(text)
        if (tailMatch != null) {
            val cand = tailMatch.groupValues[1].trim()
            val matched = matchActiveOrKnownName(bookKey, scene, cand)
            if (matched != null) return matched
        }
        return null
    }

    private fun matchActiveOrKnownName(bookKey: String, scene: BookSceneState, token: String): String? {
        if (token.length < 2) return null
        val canonical = roleRegistry.canonicalizeName(bookKey, token)
        if (scene.activeCast.containsKey(canonical)) return canonical
        if (roleRegistry.getKnownNamesForBook(bookKey).contains(canonical)) return canonical
        return null
    }

    /** L4: 结合角色性别标签消解代词（他/她/对方/老头/少女/我） */
    private fun resolveGenderedPronoun(
        bookKey: String,
        scene: BookSceneState,
        context: String,
        enableFirstPerson: Boolean
    ): String? {
        if (enableFirstPerson && FIRST_PERSON_SUBJECT_REGEX.containsMatchIn(context)) {
            return SpecialRoles.PROTAGONIST_KEY
        }
        if (context.contains("对方")) {
            val last = scene.lastSpeaker
            val pair = scene.dialoguePair
            if (last != null && pair != null && pair.contains(last)) {
                return pair.other(last)
            }
        }
        val targetGender = when {
            context.contains("她") || context.contains("少女") || context.contains("女子") ||
                context.contains("姑娘") || context.contains("老太") -> Gender.FEMALE
            context.contains("他") || context.contains("男子") || context.contains("少年") ||
                context.contains("青年") || context.contains("老头") -> Gender.MALE
            else -> null
        } ?: return null

        return scene.activeCast.values
            .filter {
                val g = if (it.gender != Gender.UNKNOWN) it.gender else roleRegistry.inferGenderForName(bookKey, it.name)
                g == targetGender
            }
            .maxByOrNull { it.recencyScore + (if (it.lastSpokeTurn >= scene.turnIndex - 3) 0.4 else 0.0) }
            ?.name
    }

    private fun extractSelfIntroName(bookKey: String, dialogueText: String): String? {
        val m = SELF_INTRO_REGEX.find(dialogueText.trim()) ?: return null
        val raw = m.groupValues[1].trim()
        if (raw.length !in 2..4 || isIgnoredNonRoleWord(raw)) return null
        // 核验首字为常见姓氏或能通过 NER 识别，避免 “我是十年后的你” 等误判
        val fullTest = "${raw}说道"
        val ents = extractPersonsFromClause(bookKey, fullTest, hasSpeechVerbEnd = true)
        if (ents.any { it.name == raw }) return raw
        if (raw.length in 2..3 && raw[0].toString() in modelData.commonSurnames) return raw
        return null
    }

    private fun detectFirstPersonNarration(scene: BookSceneState, segments: List<UtteranceSegment>) {
        for (seg in segments) {
            if (seg.type == SegmentType.NARRATION) {
                if (seg.text.contains("我看着") || seg.text.contains("我心中") ||
                    seg.text.startsWith("我") && seg.text.length >= 8
                ) {
                    scene.firstPersonDetected = true
                }
            }
        }
    }

    /** 多通道抽取：已知角色词典 + 句首姓氏动作主语召回 + NER，并过常用双字词源头防火墙 */
    private fun extractPersonsFromClause(
        bookKey: String,
        clause: String,
        hasSpeechVerbEnd: Boolean
    ): List<NerEntity> {
        if (clause.length < 2) return emptyList()
        val combined = ArrayList<NerEntity>()
        val occupied = BooleanArray(clause.length)

        // 1. 已知角色表与在场人物词典优先正向匹配（防罕见名字漏抓或吞字）
        val known = LinkedHashSet<String>()
        bookScenes[bookKey]?.activeCast?.keys?.let { known.addAll(it) }
        known.addAll(roleRegistry.getKnownNamesForBook(bookKey))
        val sortedKnown = known.filter { it.length >= 2 }.sortedByDescending { it.length }

        for (name in sortedKnown) {
            var pos = clause.indexOf(name)
            while (pos >= 0) {
                val end = pos + name.length
                val overlap = (pos until end).any { occupied[it] }
                if (!overlap && !roleRegistry.isBlacklisted(name)) {
                    for (k in pos until end) occupied[k] = true
                    combined.add(NerEntity(name = name, start = pos, end = end, score = 12.0))
                }
                pos = clause.indexOf(name, pos + 1)
            }
        }

        // 2. 注入深度学习 BERT NER 或轻量统计 NER 补全未知新角色（过常见词防火墙与说话动词吞字剥离）
        val nerRes = customNerExtractor?.invoke(clause)
            ?: fastNer.extractEntities(clause, hasSpeechVerbAfterClause = hasSpeechVerbEnd)
        val compoundSet = modelData.compoundSurnames.toSet()
        for (rawEnt in nerRes) {
            val afterEnt = if (rawEnt.end in 0..clause.length) clause.substring(rawEnt.end) else ""
            val strippedName = com.multitts.assigner.engine.GlobalNameCleaner.stripTrailingSpeechVerb(
                rawName = rawEnt.name,
                contextAfter = afterEnt,
                compoundSurnames = compoundSet
            )
            val ent = if (strippedName != rawEnt.name) {
                rawEnt.copy(name = strippedName, end = rawEnt.start + strippedName.length)
            } else {
                rawEnt
            }
            if (roleRegistry.isBlacklisted(ent.name) || isIgnoredNonRoleWord(ent.name)) continue
            if (isCommonWordCollision(clause, ent)) continue
            val overlap = (ent.start until minOf(ent.end, occupied.size)).any { occupied[it] }
            if (!overlap) {
                for (k in ent.start until minOf(ent.end, occupied.size)) occupied[k] = true
                combined.add(ent)
            }
        }

        // 3. 句首高可信姓氏+动作边界主语补全 & 并列人名联动（解决 A和B、刘小雨、张三、苏清浅 等首次出场）
        val leadingMatch = LEADING_SURNAME_ACTION_REGEX.find(clause)
        if (leadingMatch != null) {
            val cand = leadingMatch.groupValues[1]
            val start = leadingMatch.groups[1]?.range?.first ?: -1
            val end = (leadingMatch.groups[1]?.range?.last ?: -1) + 1
            if (start >= 0 && end <= clause.length && cand.length in 2..3 &&
                cand[0].toString() in modelData.commonSurnames &&
                !(start until end).any { occupied[it] } &&
                !roleRegistry.isBlacklisted(cand) &&
                !isIgnoredNonRoleWord(cand) &&
                !isCommonWordCollision(clause, NerEntity(cand, start, end, 9.0))
            ) {
                for (k in start until end) occupied[k] = true
                combined.add(NerEntity(name = cand, start = start, end = end, score = 9.5))
            }
        }

        // 4. 并列连词人名联动：如 "赵明、陈默和周林" 或 "老张和王涛同时停下"，支持连续顿号/和串联补全
        var searchIdx = 0
        while (searchIdx < clause.length) {
            val cm = COORD_NAME_REGEX.find(clause, searchIdx) ?: break
            val conjStart = cm.range.first
            val hasLeftPerson = combined.any { it.end == conjStart }
            if (hasLeftPerson) {
                val cand = cm.groupValues[1]
                val s = cm.groups[1]?.range?.first ?: -1
                val e = (cm.groups[1]?.range?.last ?: -1) + 1
                if (s >= 0 && e <= clause.length && cand.length in 2..3 &&
                    cand[0].toString() in modelData.commonSurnames &&
                    !(s until e).any { occupied[it] } &&
                    !roleRegistry.isBlacklisted(cand) &&
                    !isIgnoredNonRoleWord(cand) &&
                    !isCommonWordCollision(clause, NerEntity(cand, s, e, 9.0))
                ) {
                    for (k in s until e) occupied[k] = true
                    combined.add(NerEntity(name = cand, start = s, end = e, score = 9.2))
                }
            }
            searchIdx = cm.range.first + 1
        }
        return combined.sortedBy { it.start }
    }

    private fun isCommonWordCollision(clause: String, ent: NerEntity): Boolean {
        val name = ent.name
        if (ent.isTitleBased) return false
        if (commonBigrams.isEmpty()) return false
        if (name.length == 2) {
            val isKinPrefix = (name[0] in charArrayOf('老', '小', '大', '阿')) && (name[1].toString() in modelData.commonSurnames)
            if (!isKinPrefix && name in commonBigrams) return true
            // 跨界断词检查（如 “同时停下” 误切成 “时停”，而左侧 “同时” 属于常用词）
            if (!isKinPrefix && ent.start > 0) {
                val leftCross = clause.substring(ent.start - 1, ent.start + 1)
                val rightCross = if (ent.end < clause.length) clause.substring(ent.end - 1, ent.end + 1) else ""
                if (leftCross in commonBigrams && (rightCross.isEmpty() || rightCross in commonBigrams)) {
                    return true
                }
            }
        } else if (name.length == 3) {
            val firstTwo = name.substring(0, 2)
            val lastTwo = name.substring(1, 3)
            val isCompound = firstTwo in modelData.compoundSurnames
            if (!isCompound && firstTwo in commonBigrams) return true
            if (lastTwo in commonBigrams && (lastTwo in TIME_LOC_BIGRAMS || (ent.start > 0 && clause.substring(ent.start - 1, ent.start + 1) in commonBigrams))) {
                return true
            }
        }
        return false
    }

    private fun touchCast(
        bookKey: String,
        scene: BookSceneState,
        rawName: String,
        spokeNow: Boolean,
        hintContext: String
    ) {
        if (rawName.startsWith("__") || isIgnoredNonRoleWord(rawName) || roleRegistry.isBlacklisted(rawName)) return
        val canonical = roleRegistry.canonicalizeName(bookKey, rawName)
        val existing = scene.activeCast[canonical]
        val inferredGender = roleRegistry.inferGenderForName(bookKey, canonical, hintContext)
        if (existing != null) {
            existing.recencyScore = minOf(3.0, existing.recencyScore + if (spokeNow) 1.2 else 0.7)
            existing.lastMentionedTurn = scene.turnIndex
            if (spokeNow) existing.lastSpokeTurn = scene.turnIndex
            if (existing.gender == Gender.UNKNOWN && inferredGender != Gender.UNKNOWN) {
                existing.gender = inferredGender
            }
        } else {
            scene.activeCast[canonical] = CastMember(
                name = canonical,
                gender = inferredGender,
                recencyScore = if (spokeNow) 1.8 else 1.2,
                lastSpokeTurn = if (spokeNow) scene.turnIndex else -100,
                lastMentionedTurn = scene.turnIndex
            )
        }
    }

    private fun buildResult(
        bookKey: String,
        scene: BookSceneState,
        seg: UtteranceSegment,
        speakerKey: String,
        confidence: Double,
        tier: InferenceTier,
        reason: String,
        paragraph: String,
        forceAmbiguous: Boolean = false,
        candidateScores: Map<String, Double> = emptyMap()
    ): StateAttributionResult {
        val display = displayNameFor(speakerKey)
        val gender = when (speakerKey) {
            SpecialRoles.PROTAGONIST_KEY, SpecialRoles.UNKNOWN_MALE_KEY -> Gender.MALE
            SpecialRoles.SYSTEM_KEY, SpecialRoles.UNKNOWN_FEMALE_KEY -> Gender.FEMALE
            else -> scene.activeCast[speakerKey]?.gender?.takeIf { it != Gender.UNKNOWN }
                ?: roleRegistry.inferGenderForName(bookKey, speakerKey, paragraph)
        }
        return StateAttributionResult(
            segment = seg,
            speakerKey = speakerKey,
            speakerName = display,
            gender = gender,
            confidence = confidence,
            tierUsed = tier,
            reason = reason,
            isAmbiguous = forceAmbiguous || confidence < 0.72,
            candidateScores = candidateScores
        )
    }

    private fun displayNameFor(key: String): String = when (key) {
        SpecialRoles.NARRATOR_KEY -> SpecialRoles.NARRATOR_NAME
        SpecialRoles.PROTAGONIST_KEY -> SpecialRoles.PROTAGONIST_NAME
        SpecialRoles.SYSTEM_KEY -> SpecialRoles.SYSTEM_NAME
        SpecialRoles.UNKNOWN_MALE_KEY -> "未知男性"
        SpecialRoles.UNKNOWN_FEMALE_KEY -> "未知女性"
        else -> key
    }

    private fun pickTopActiveCast(scene: BookSceneState): String? {
        return scene.activeCast.values.maxByOrNull { it.recencyScore }?.name
    }

    private fun buildGroupCandidates(
        scene: BookSceneState,
        baseScores: Map<String, Double>
    ): Map<String, Double> {
        val merged = LinkedHashMap<String, Double>(baseScores)
        scene.activeCast.values
            .filter { scene.turnIndex - maxOf(it.lastSpokeTurn, it.lastMentionedTurn) <= 8 }
            .sortedByDescending { it.recencyScore }
            .take(5)
            .forEach { member ->
                if (!merged.containsKey(member.name)) {
                    merged[member.name] = member.recencyScore * 0.5
                }
            }
        return merged
    }

    private fun trimToLastSentence(text: String): String {
        val lastBreak = text.lastIndexOfAny(charArrayOf('。', '！', '？', '!', '?', '\n'))
        return if (lastBreak >= 0 && lastBreak + 1 < text.length) {
            text.substring(lastBreak + 1).trim()
        } else {
            text.trim()
        }
    }

    private fun trimToFirstSentence(text: String): String {
        val firstBreak = text.indexOfAny(charArrayOf('。', '！', '？', '!', '?', '\n'))
        return if (firstBreak >= 0) text.substring(0, firstBreak + 1).trim() else text.trim()
    }

    private fun isIgnoredNonRoleWord(word: String): Boolean {
        if (word.length < 2) return true
        if (word in NON_ROLE_BLACKLIST) return true
        if (word.startsWith("鬼") || word.endsWith("市") || word.endsWith("省") || word.endsWith("区")) return true
        if (word.endsWith("之后") || word.endsWith("之前") || word.endsWith("之中") || word.endsWith("之间") || word.endsWith("时候")) return true
        return false
    }

    data class StateAttributionResult(
        val segment: UtteranceSegment,
        val speakerKey: String,
        val speakerName: String,
        val gender: Gender,
        val confidence: Double,
        val tierUsed: InferenceTier,
        val reason: String,
        val isAmbiguous: Boolean = false,
        val candidateScores: Map<String, Double> = emptyMap()
    )

    companion object {
        private val COLON_OR_SEMI_END = Regex("""[:：;；]\s*$""")

        private val SPEECH_VERB_TAIL_REGEX = Regex(
            """(?:[，,]\s*)?(?:淡淡|冷冷|轻声|低声|沉声|大声|怒|笑|苦笑|冷笑|狐疑|疑问|疑惑|反问|追问|接着|随后|然后|随即|连忙|急忙|干脆|不禁|忍不住|顺便|突然|忽然|又忽的|愣了一下|想了想|叹了口气|摇了摇头|点了点头)?(?:地|着)?(?:说道|问道|答道|笑道|喊道|叫道|吼道|喝道|哼道|叹道|骂道|念道|嘀咕道|补充道|解释道|反问道|追问道|感叹道|疑问道|喃喃道|自语道|开口道|插嘴道|接话道|传音道|回复道|说|道|问|答|喊|叫|吼|叹|哼|笑|喃喃|嘀咕|解释|补充|反问|追问|疑问)\s*[:：;；,，。！!？?\s]*$"""
        )

        private val LEADING_SURNAME_ACTION_REGEX = Regex(
            """^(?:电话那头|此时|这时|突然|忽然|随后|于是|然后|紧接着|另一边)?([\u4e00-\u9fa5]{2,3})(?=(?:才刚|刚刚|调来|冷笑|冷哼|皱眉|皱起|脸一|心一|记录|挂掉|挂断|推开|站起|站在|停下|坐下|对视|望向|看向|抬头|低头|转身|深吸|看着|望着|盯着|拿出|打开|听到|闻言|说道|问道|笑道|低声|沉声|轻声|同时|、|和|与|道|说|问))"""
        )

        private val COORD_NAME_REGEX = Regex(
            """(?:、|和|与|及|跟)([\u4e00-\u9fa5]{2,3})(?=(?:、|和|与|同时|一起|一齐|各自|纷纷|站在|停下|对视|等人|道|说))"""
        )

        private val TIME_LOC_BIGRAMS = setOf("之后", "之前", "之中", "之间", "以内", "以外", "下来", "起来", "完成", "时间", "地方")

        private val LISTENER_PREP_SPLIT_REGEX = Regex(
            """(?:看着|望着|盯着|瞅着|看向|转向|对着|对|朝|朝着|向|冲|冲着|跟|同|给|拉着|拍着|听着|问)"""
        )

        private val OBJECT_PREFIX_REGEX = Regex(
            """(?:看着|望着|盯着|听着|调来了|拿出了|打开了|找到了|对|对着|向|朝|给|把|被|跟|让|由|和|与)[^，。]*$"""
        )

        private val LISTENER_REACTION_REGEX = Regex(
            """(?:听到这里|听到这些|听到这话|闻言|听完|听罢|听得|听着.{0,8}的描述|心中一凛|心头一震|暗自吃惊)"""
        )

        private val FIRST_PERSON_SUBJECT_REGEX = Regex("""(?:^|[，,、\s然后于是接着便并])(?:我|咱|本人)(?:们)?(?:也|又|便|就|才|却|还)?$""")

        private val DOCUMENT_CUE_REGEX = Regex(
            """(?:纸|羊皮纸|信|信纸|纸条|日记|笔记|账本|书页|石碑|碑|墙|屏幕上?|手机上?)(?:上|中|里|背面)?\s*(?:还)?(?:写着|写道|写有|刻着|印着|留着|记着|画着|显示着)"""
        )

        private val CALL_INTRO_REGEX = Regex(
            """(.+?)(?:接到了|接起|拨通了|打通了|打给|回复了)(.+?)(?:的电话|的视频|的语音|电话)"""
        )

        private val CALL_END_REGEX = Regex("""(?:挂掉了电话|挂断了电话|挂了电话|挂断电话|结束了通话)""")

        private val SCENE_BREAK_REGEX = Regex("""^(?:次日|第二天|几天后|与此同时|另一边|镜头一转|回到|一夜无话|片刻后|半小时后|数小时后)""")

        private val SELF_INTRO_REGEX = Regex("""^(?:我叫|我是|在下|本人叫?)([\u4e00-\u9fa5]{2,4})(?:[，,。！!]|\s|$)""")

        private val VOCATIVE_HEAD_REGEX = Regex("""^([\u4e00-\u9fa5]{2,5})[，,：:！!]\s*(?:你|您|快|别|先|请|走|怎么|这|那|帮)""")
        private val VOCATIVE_TAIL_REGEX = Regex("""[，,]\s*([\u4e00-\u9fa5]{2,5})[？?！!。]*$""")

        private val QUESTION_TAIL_REGEX = Regex("""(?:吗|么|呢|没|没有|好不好|行不行|是不是|对不对)[？?。!！]*$""")

        private val RESPONSE_PREFIX_REGEX = Regex(
            """^(?:是的|没错|对|不对|不是|不一样|没有|没|没办法|好吧|行吧|行了|算了|还好|嗯|啊|哦|为什么|什么|怎么|难道|你这|你|哪)"""
        )

        private val CONTINUATION_PREFIX_REGEX = Regex("""^(?:之前的|我根据|另外|而且|除此之外|不仅如此|至于|不过这)""")

        private val NON_ROLE_BLACKLIST = setOf(
            "鬼婴", "鬼奴", "鬼域", "厉鬼", "鬼奴印", "敲门鬼", "羊皮纸", "接线员",
            "驭鬼者", "总部的", "打电话", "卫星电话", "灵异事件", "档案", "大昌市",
            "公司", "企业", "情况", "方法", "要求", "问题", "区别", "事情", "工作",
            "寝室", "眼睛", "父亲", "母亲", "同学", "女生", "美女", "活人", "死人",
            "电话那头", "这个时候", "之前", "以前", "目前", "现在", "刚才", "一般", "然后"
        )
    }
}
