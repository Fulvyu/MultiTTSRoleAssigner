package com.multitts.assigner.proxy.rules

import com.multitts.assigner.proxy.attribution.TextSegmenter
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SoundEffectPosition
import java.util.BitSet
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * 音效与朗读规则高性能引擎（纯 Kotlin 无 Android 依赖）：
 *   1. 支持 MultiTTS `Audios配套替换` + `Audios配套角色` + `Audios引擎音效` 三件套；
 *   2. 对 1,100+ 长正则规则构建安全的确定性触发词倒排预筛索引（任何不确定规则走必跑保底集，保证 100% 召回不漏触发）；
 *   3. 严格执行两阶段隔离：先做清洗 + 音效植入 + 裁判调度 + 系统/标题桥接，提取完音效片段后再对人声正文跑时间日期金额与多音词，绝不篡改 `(xxx音效)` 咒语；
 *   4. 内置高危拆词拼音拦截与断句保护，根治「头/tóu 」导致「摄像头」被念成「摄像  头」的异常断句。
 */
class SoundAndRuleEngine(
    initialAudiosReplaces: List<ReplaceRuleItem> = emptyList(),
    initialSoundRoles: List<SoundEffectRoleItem> = emptyList(),
    initialAudioAssets: List<AudioEffectAssetEntry> = emptyList(),
    initialDatetimeRules: List<ReplaceRuleItem> = emptyList(),
    initialPolyphoneRules: List<ReplaceRuleItem> = emptyList(),
    initialCustomRules: List<CustomReadingRule> = emptyList()
) {

    data class PreprocessedParagraph(
        val text: String,
        val traces: List<RuleHitTrace> = emptyList()
    )

    internal enum class AudiosRuleCategory {
        NORMAL,
        DISPATCHER_START,
        DISPATCHER_END,
        CHAPTER_TRANSITION,
        SYSTEM_PROMPT
    }

    internal class CompiledReplaceRule(
        val index: Int,
        val name: String,
        val group: String,
        val isRegex: Boolean,
        val source: String,
        val pattern: Pattern?,
        val target: String,
        val category: AudiosRuleCategory = AudiosRuleCategory.NORMAL,
        val isTrailingSpaceDangerous: Boolean = false,
        val isLatinPinyinOutput: Boolean = false,
        val isSingleCharTargetSpace: Boolean = false
    )

    internal data class AutoNameFallbackEntry(
        val keyword: String,
        val cue: String,
        val displayName: String
    )

    private class EngineSnapshot(
        val compiledAudiosReplaces: List<CompiledReplaceRule>,
        val alwaysRunAudiosIndices: IntArray,
        val char1Buckets: Map<Char, IntArray>,
        val bigram2Buckets: Map<String, IntArray>,
        val cueToRole: Map<String, SoundEffectRoleItem>,
        val speakerIdToAsset: Map<String, AudioEffectAssetEntry>,
        val extraTextRoles: List<Pair<Pattern, SoundEffectRoleItem>>,
        val fallbackNameEntries: List<AutoNameFallbackEntry>,
        val fallbackBigram2Buckets: Map<String, IntArray>,
        val fallbackCueToRole: Map<String, SoundEffectRoleItem>,
        val compiledDatetimeRules: List<CompiledReplaceRule>,
        val compiledPolyphoneRules: List<CompiledReplaceRule>,
        val compiledCustomRules: List<CompiledReplaceRule>,
        val polyphoneSafeCount: Int,
        val polyphoneBlockedSpaceCount: Int,
        val polyphonePinyinCount: Int
    )

    @Volatile
    private var snapshot: EngineSnapshot = buildSnapshot(
        audiosReplaces = initialAudiosReplaces,
        soundRoles = initialSoundRoles,
        audioAssets = initialAudioAssets,
        datetimeRules = initialDatetimeRules,
        polyphoneRules = initialPolyphoneRules,
        customRules = initialCustomRules
    )

    @Synchronized
    fun updateAll(
        audiosReplaces: List<ReplaceRuleItem>,
        soundRoles: List<SoundEffectRoleItem>,
        audioAssets: List<AudioEffectAssetEntry>,
        datetimeRules: List<ReplaceRuleItem>,
        polyphoneRules: List<ReplaceRuleItem>,
        customRules: List<CustomReadingRule>
    ) {
        snapshot = buildSnapshot(
            audiosReplaces = audiosReplaces,
            soundRoles = soundRoles,
            audioAssets = audioAssets,
            datetimeRules = datetimeRules,
            polyphoneRules = polyphoneRules,
            customRules = customRules
        )
    }

    @Synchronized
    fun updateCustomRules(customRules: List<CustomReadingRule>, currentSourceLists: RuleSourceBundle) {
        snapshot = buildSnapshot(
            audiosReplaces = currentSourceLists.audiosReplaces,
            soundRoles = currentSourceLists.soundRoles,
            audioAssets = currentSourceLists.audioAssets,
            datetimeRules = currentSourceLists.datetimeRules,
            polyphoneRules = currentSourceLists.polyphoneRules,
            customRules = customRules
        )
    }

    fun getCurrentRuleCounts(): RuleCounts {
        val snap = snapshot
        return RuleCounts(
            audioAssetsCount = snap.speakerIdToAsset.size,
            soundRolesCount = snap.cueToRole.size,
            soundReplaceActiveCount = snap.compiledAudiosReplaces.size,
            datetimeActiveCount = snap.compiledDatetimeRules.size,
            polyphoneSafeCount = snap.polyphoneSafeCount,
            polyphoneBlockedSpaceCount = snap.polyphoneBlockedSpaceCount,
            polyphonePinyinCount = snap.polyphonePinyinCount
        )
    }

    data class RuleCounts(
        val audioAssetsCount: Int,
        val soundRolesCount: Int,
        val soundReplaceActiveCount: Int,
        val datetimeActiveCount: Int,
        val polyphoneSafeCount: Int,
        val polyphoneBlockedSpaceCount: Int,
        val polyphonePinyinCount: Int
    )

    data class RuleSourceBundle(
        val audiosReplaces: List<ReplaceRuleItem> = emptyList(),
        val soundRoles: List<SoundEffectRoleItem> = emptyList(),
        val audioAssets: List<AudioEffectAssetEntry> = emptyList(),
        val datetimeRules: List<ReplaceRuleItem> = emptyList(),
        val polyphoneRules: List<ReplaceRuleItem> = emptyList(),
        val customRules: List<CustomReadingRule> = emptyList()
    )

    /**
     * 第一阶段预处理：清洗隐形控制字符 + 执行 Audios 音效植入与调度 + 桥接 `<<系统>>` / `<<标题>>` 标记。
     * 注意：此阶段不运行多音词与时间金额替换，确保 `(xxx音效)` 咒语不被任何多音词破坏。
     */
    fun preprocessParagraphForSoundEffects(
        paragraph: String,
        settings: ProxySettings,
        collectTraces: Boolean = false
    ): PreprocessedParagraph {
        if (paragraph.isBlank()) return PreprocessedParagraph(paragraph)

        val traces = if (collectTraces) ArrayList<RuleHitTrace>() else null
        var cur = if (settings.enableProsodyProtection) {
            cleanInvisibleAndControlChars(paragraph, traces)
        } else {
            paragraph
        }

        val snap = snapshot
        if (settings.enableSoundEffects && snap.compiledAudiosReplaces.isNotEmpty()) {
            val selectedIndices = BitSet(snap.compiledAudiosReplaces.size)
            for (idx in snap.alwaysRunAudiosIndices) {
                selectedIndices.set(idx)
            }
            for (i in cur.indices) {
                val c = cur[i]
                snap.char1Buckets[c]?.let { arr ->
                    for (idx in arr) selectedIndices.set(idx)
                }
                if (i + 1 < cur.length) {
                    val bg = cur.substring(i, i + 2)
                    snap.bigram2Buckets[bg]?.let { arr ->
                        for (idx in arr) selectedIndices.set(idx)
                    }
                }
            }

            var ruleIdx = selectedIndices.nextSetBit(0)
            while (ruleIdx >= 0) {
                val rule = snap.compiledAudiosReplaces[ruleIdx]
                if (shouldRunAudiosRule(rule, settings)) {
                    val next = applyCompiledRule(cur, rule)
                    if (next != cur) {
                        traces?.add(
                            RuleHitTrace(
                                stage = "音效植入/调度",
                                ruleName = rule.name.ifBlank { rule.target.take(24) },
                                beforeSnippet = cur.take(120),
                                afterSnippet = next.take(120)
                            )
                        )
                        cur = next
                    }
                }
                ruleIdx = selectedIndices.nextSetBit(ruleIdx + 1)
            }

            // 支持非标准括号咒语的正文音效角色（如 机甲跑）
            for ((rx, role) in snap.extraTextRoles) {
                val cue = buildSyntheticCue(role.name)
                val m = rx.matcher(cur)
                if (m.find()) {
                    val before = cur
                    val tpl = if (settings.soundEffectPosition == SoundEffectPosition.SENTENCE_END) {
                        "\$0$cue"
                    } else {
                        "$cue\$0"
                    }
                    cur = safeReplaceAll(m, tpl)
                    if (cur != before) {
                        traces?.add(RuleHitTrace("扩展音效角色", role.name, before.take(120), cur.take(120)))
                    }
                }
            }
        }

        // 兜底：若已开启“按音效名称自动匹配”且本段未命中任何显式音效规则，则按音频素材名称关键词自动触发
        if (settings.enableSoundEffects &&
            settings.enableAutoSoundNameMatch &&
            snap.fallbackNameEntries.isNotEmpty() &&
            !cur.contains("音效)")
        ) {
            val candidateSet = BitSet(snap.fallbackNameEntries.size)
            for (i in 0 until cur.length - 1) {
                val bg = cur.substring(i, i + 2)
                snap.fallbackBigram2Buckets[bg]?.let { arr ->
                    for (idx in arr) candidateSet.set(idx)
                }
            }
            var bestEntry: AutoNameFallbackEntry? = null
            var candIdx = candidateSet.nextSetBit(0)
            while (candIdx >= 0) {
                val entry = snap.fallbackNameEntries[candIdx]
                if (cur.contains(entry.keyword)) {
                    if (bestEntry == null || entry.keyword.length > bestEntry.keyword.length) {
                        bestEntry = entry
                    }
                }
                candIdx = candidateSet.nextSetBit(candIdx + 1)
            }
            if (bestEntry != null) {
                val before = cur
                cur = if (settings.soundEffectPosition == SoundEffectPosition.SENTENCE_END) {
                    "$cur${bestEntry.cue}"
                } else {
                    "${bestEntry.cue}$cur"
                }
                traces?.add(
                    RuleHitTrace(
                        stage = "音效名称兜底",
                        ruleName = "自动匹配:${bestEntry.displayName}",
                        beforeSnippet = before.take(120),
                        afterSnippet = cur.take(120)
                    )
                )
            }
        }

        val bridged = bridgeSpecialMarkup(cur, traces)
        return PreprocessedParagraph(bridged, traces ?: emptyList())
    }

    /** 对照测试用：不经倒排预筛，严格全量顺序执行 Audios 替换规则 */
    internal fun preprocessSequentialWithoutIndexForTest(
        paragraph: String,
        settings: ProxySettings
    ): String {
        var cur = if (settings.enableProsodyProtection) {
            cleanInvisibleAndControlChars(paragraph, null)
        } else {
            paragraph
        }
        val snap = snapshot
        if (settings.enableSoundEffects) {
            for (rule in snap.compiledAudiosReplaces) {
                if (shouldRunAudiosRule(rule, settings)) {
                    cur = applyCompiledRule(cur, rule)
                }
            }
        }
        return bridgeSpecialMarkup(cur, null)
    }

    /** 通过咒语（如 `(古门开音效)`）精确解析音效角色与对应的本地 MP3 文件信息 */
    fun resolveSoundEffect(cue: String): ResolvedSoundEffect? {
        val snap = snapshot
        val normalized = cue.trim()
        val role = snap.cueToRole[normalized] ?: snap.fallbackCueToRole[normalized] ?: return null
        val asset = snap.speakerIdToAsset[role.speakerId]
        val display = role.name.ifBlank { asset?.displayName ?: normalized }
        return ResolvedSoundEffect(
            cue = normalized,
            speakerId = role.speakerId,
            displayName = display,
            mp3FileName = asset?.mp3FileName.orEmpty(),
            sampleRate = asset?.sampleRate ?: 48000
        )
    }

    /**
     * 第二阶段人声朗读修正：仅在分离完 `(xxx音效)` 之后对最终送去 TTS 的文本执行！
     * 按序执行：兜底剥除残余标签 → 时间/日期/金额 → 安全多音词 → 用户自定义纠偏 → 断句符号收尾。
     */
    fun applyReadingRulesToSpeechText(
        text: String,
        settings: ProxySettings,
        collectTraces: Boolean = false,
        preserveRoleMarkup: Boolean = false
    ): Pair<String, List<RuleHitTrace>> {
        if (text.isBlank()) return "" to emptyList()
        val traces = if (collectTraces) ArrayList<RuleHitTrace>() else null

        var cur = text
        if (settings.enableProsodyProtection) {
            cur = cleanInvisibleAndControlChars(cur, traces)
        }

        // 若处于 <<角色名>> 标注直通模式，先用私有区占位符锁死尖括号角色标签，防止被标签清理及多音词规则误改
        val preservedTags = ArrayList<String>()
        if (preserveRoleMarkup && cur.contains("<<")) {
            val tagMatcher = ROLE_MARKUP_PLACEHOLDER_TARGET.matcher(cur)
            val sb = StringBuffer()
            while (tagMatcher.find()) {
                val idx = preservedTags.size
                preservedTags.add(tagMatcher.group())
                tagMatcher.appendReplacement(sb, "\uE001$idx\uE002")
            }
            tagMatcher.appendTail(sb)
            cur = sb.toString()
        }

        // 兜底清除任何未能识别或嵌套残余的音效咒语与特殊标注，严防 TTS 念出括号文字
        val stripped = RESIDUAL_TAG_CLEANUP.matcher(cur).replaceAll("")
        if (stripped != cur) {
            traces?.add(RuleHitTrace("标签兜底清理", "残留音效/系统标签清理", cur.take(80), stripped.take(80)))
            cur = stripped
        }

        val snap = snapshot
        if (settings.enableReadingRules) {
            if (settings.enableDatetimeRules) {
                for (rule in snap.compiledDatetimeRules) {
                    val next = applyCompiledRule(cur, rule)
                    if (next != cur) {
                        traces?.add(RuleHitTrace("时间日期金额", rule.name, cur.take(100), next.take(100)))
                        cur = next
                    }
                }
            }

            if (settings.enablePolyphoneRules) {
                for (rule in snap.compiledPolyphoneRules) {
                    if (settings.enableProsodyProtection && rule.isTrailingSpaceDangerous) continue
                    if (!settings.allowLatinPinyinRules && rule.isLatinPinyinOutput) continue
                    var next = applyCompiledRule(cur, rule)
                    if (settings.enableProsodyProtection && rule.isLatinPinyinOutput && next != cur) {
                        // 即使开启了拼音模式，也防止单字拼音后面带入多余空格把汉字拆断
                        next = TRAILING_PINYIN_SPACE.matcher(next).replaceAll("\$1")
                    }
                    if (next != cur) {
                        traces?.add(RuleHitTrace("多音词修正", rule.name, cur.take(100), next.take(100)))
                        cur = next
                    }
                }
            }

            for (rule in snap.compiledCustomRules) {
                val next = applyCompiledRule(cur, rule)
                if (next != cur) {
                    traces?.add(RuleHitTrace("自定义纠偏", rule.name, cur.take(100), next.take(100)))
                    cur = next
                }
            }
        }

        // 清理拟声词替换后可能残余的孤立空引号壳（如 ‘、’ 或 “”）
        cur = EMPTY_QUOTE_SHELL.matcher(cur).replaceAll("")
        cur = cur.replace(Regex("""[ \t]{2,}"""), " ").trim()

        if (preservedTags.isNotEmpty()) {
            for (i in preservedTags.indices) {
                cur = cur.replace("\uE001$i\uE002", preservedTags[i])
            }
        }
        return cur to (traces ?: emptyList())
    }

    /** UI “单句实时预演诊断”专用入口 */
    fun previewParagraph(paragraph: String, settings: ProxySettings): TextPipelinePreview {
        val t0 = System.currentTimeMillis()
        val traces = ArrayList<RuleHitTrace>()
        val cleaned = cleanInvisibleAndControlChars(paragraph, traces)
        val pre = preprocessParagraphForSoundEffects(paragraph, settings, collectTraces = true)
        traces.addAll(pre.traces)

        val segs = TextSegmenter.segmentParagraph(
            paragraph = pre.text,
            enableSystemVoice = settings.enableSystemVoice,
            enableThoughtAttribution = settings.enableThoughtAttribution,
            enableNestedQuoteIsolation = settings.enableNestedQuoteIsolation
        )

        val effects = ArrayList<ResolvedSoundEffect>()
        val finalSegs = ArrayList<Pair<SegmentType, String>>()
        var sfxCount = 0
        for (seg in segs) {
            if (seg.type == SegmentType.SOUND_EFFECT) {
                if (settings.maxSoundEffectsPerParagraph <= 0 || sfxCount < settings.maxSoundEffectsPerParagraph) {
                    val resolved = resolveSoundEffect(seg.text)
                    if (resolved != null) {
                        effects.add(resolved)
                        finalSegs.add(SegmentType.SOUND_EFFECT to "${resolved.displayName} ${seg.text}")
                        sfxCount++
                    }
                }
            } else {
                val (spoken, speechTraces) = applyReadingRulesToSpeechText(seg.text, settings, collectTraces = true)
                traces.addAll(speechTraces)
                if (spoken.isNotBlank()) {
                    finalSegs.add(seg.type to spoken)
                }
            }
        }

        val cost = System.currentTimeMillis() - t0
        return TextPipelinePreview(
            rawText = paragraph,
            cleanedText = cleaned,
            afterSoundReplaces = pre.text,
            extractedEffects = effects,
            readingSegments = finalSegs,
            traces = traces,
            elapsedMs = cost
        )
    }

    private fun buildSyntheticCue(roleName: String): String {
        val clean = roleName.replace(Regex("""[^\u4E00-\u9FFFa-zA-Z0-9]"""), "").ifEmpty { "扩展" }
        return "(${clean}音效)"
    }

    private fun shouldRunAudiosRule(rule: CompiledReplaceRule, settings: ProxySettings): Boolean {
        return when (rule.category) {
            AudiosRuleCategory.NORMAL -> true
            AudiosRuleCategory.DISPATCHER_START -> settings.soundEffectPosition == SoundEffectPosition.SENTENCE_START
            AudiosRuleCategory.DISPATCHER_END -> settings.soundEffectPosition == SoundEffectPosition.SENTENCE_END
            AudiosRuleCategory.CHAPTER_TRANSITION -> settings.enableChapterTransitionEffects
            AudiosRuleCategory.SYSTEM_PROMPT -> settings.enableSystemPromptEffects
        }
    }

    private fun cleanInvisibleAndControlChars(input: String, traces: MutableList<RuleHitTrace>?): String {
        val cleaned = INVISIBLE_CHARS.matcher(input).replaceAll("")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        if (cleaned != input) {
            traces?.add(RuleHitTrace("文本清洗", "清理零宽与不可见字符", input.take(80), cleaned.take(80)))
        }
        return cleaned
    }

    private fun bridgeSpecialMarkup(input: String, traces: MutableList<RuleHitTrace>?): String {
        var cur = input
        // 1. 系统文桥接：把 “<<系统>>[e6]任务内容” 转成【任务内容】，直接命中 SYSTEM 音色而不念尖括号
        val sysBridge = SYSTEM_MARKUP_BRIDGE.matcher(cur)
        if (sysBridge.find()) {
            val before = cur
            cur = safeReplaceAll(sysBridge, "【\$2】")
            traces?.add(RuleHitTrace("特殊标记桥接", "系统面板音色衔接", before.take(100), cur.take(100)))
        }
        // 2. 章节标题桥接：把 “<<标题>>第1章 标题” 转成第1章 标题，保留前后的 (衔接标题音效)/(衔接正文音效)
        val titleBridge = TITLE_MARKUP_BRIDGE.matcher(cur)
        if (titleBridge.find()) {
            val before = cur
            cur = safeReplaceAll(titleBridge, "\$2\$4")
            traces?.add(RuleHitTrace("特殊标记桥接", "章节标题音色衔接", before.take(100), cur.take(100)))
        }
        // 3. 剥除任何剩余 <<...>> 或 [e6]/[e9]
        cur = LEFTOVER_EMOTION_MARKUP.matcher(cur).replaceAll("")
        return cur
    }

    private fun buildSnapshot(
        audiosReplaces: List<ReplaceRuleItem>,
        soundRoles: List<SoundEffectRoleItem>,
        audioAssets: List<AudioEffectAssetEntry>,
        datetimeRules: List<ReplaceRuleItem>,
        polyphoneRules: List<ReplaceRuleItem>,
        customRules: List<CustomReadingRule>
    ): EngineSnapshot {
        // 1. 编译 Audios 替换规则 + 自动对齐句首/句末调度开关
        val compiledAudios = ArrayList<CompiledReplaceRule>(audiosReplaces.size)
        for (item in audiosReplaces) {
            if (isCommentOrHeaderRule(item.source, item.target)) continue
            val category = classifyAudiosCategory(item)
            val effectiveActivate = when (category) {
                AudiosRuleCategory.DISPATCHER_START,
                AudiosRuleCategory.DISPATCHER_END -> true // 按运行时 settings.soundEffectPosition 控制
                else -> item.activate
            }
            if (!effectiveActivate) continue
            compileReplaceRule(compiledAudios.size, item, category)?.let { compiledAudios.add(it) }
        }

        // 2. 对 Audios 规则构建确定性倒排索引
        val alwaysRun = ArrayList<Int>()
        val c1Map = HashMap<Char, MutableList<Int>>()
        val b2Map = HashMap<String, MutableList<Int>>()
        for (rule in compiledAudios) {
            val keys = if (rule.isRegex && rule.category == AudiosRuleCategory.NORMAL) {
                extractDeterministicKeywords(rule.source)
            } else {
                null
            }
            if (keys.isNullOrEmpty()) {
                alwaysRun.add(rule.index)
            } else {
                for (k in keys) {
                    if (k.length == 1) {
                        c1Map.getOrPut(k[0]) { ArrayList() }.add(rule.index)
                    } else {
                        val prefix2 = k.substring(0, 2)
                        b2Map.getOrPut(prefix2) { ArrayList() }.add(rule.index)
                    }
                }
            }
        }

        // 3. 音效角色与音频素材索引
        val cueToRole = HashMap<String, SoundEffectRoleItem>(soundRoles.size * 2)
        val extraRoles = ArrayList<Pair<Pattern, SoundEffectRoleItem>>()
        for (r in soundRoles) {
            if (!r.activate) continue
            if (r.regex.contains("₱₱₱₱₱")) continue
            val rxTrim = r.regex.trim()
            if (SIMPLE_CUE_REGEX.matches(rxTrim)) {
                cueToRole[rxTrim] = r
            } else if (r.mode == 0 && r.speakerId.startsWith("audio_") && rxTrim.length > 2) {
                runCatching {
                    val p = Pattern.compile(MultiTtsRuleCodec.normalizeRegexForJvmAndAndroid(rxTrim))
                    extraRoles.add(p to r)
                    cueToRole[buildSyntheticCue(r.name)] = r
                }
            }
        }
        val assetMap = HashMap<String, AudioEffectAssetEntry>(audioAssets.size * 2)
        val fallbackList = ArrayList<AutoNameFallbackEntry>()
        val fallbackCueToRole = HashMap<String, SoundEffectRoleItem>()
        val seenFallbackKeywords = HashSet<String>()
        for (a in audioAssets) {
            assetMap[a.speakerId] = a
            val kw = extractAutoMatchKeyword(a.displayName)
            if (kw != null && seenFallbackKeywords.add(kw)) {
                val cue = "(${kw}音效)"
                if (!cueToRole.containsKey(cue)) {
                    fallbackCueToRole[cue] = SoundEffectRoleItem(
                        name = a.displayName,
                        group = "音效名称自动匹配",
                        regex = cue,
                        speakerId = a.speakerId,
                        speakerName = a.displayName,
                        mode = 0,
                        activate = true
                    )
                }
                fallbackList.add(AutoNameFallbackEntry(keyword = kw, cue = cue, displayName = a.displayName))
            }
        }
        fallbackList.sortByDescending { it.keyword.length }
        val fallbackB2Map = HashMap<String, MutableList<Int>>()
        fallbackList.forEachIndexed { idx, entry ->
            val prefix2 = entry.keyword.substring(0, 2)
            fallbackB2Map.getOrPut(prefix2) { ArrayList() }.add(idx)
        }

        // 4. 时间/日期/金额规则（默认启用“主规则-推荐启用”与“忽略不可见字符”）
        val compiledDt = ArrayList<CompiledReplaceRule>()
        for (item in datetimeRules) {
            if (isCommentOrHeaderRule(item.source, item.target)) continue
            val defaultActive = item.activate ||
                item.group.contains("主规则") ||
                item.name.contains("忽略不可见字符")
            if (!defaultActive) continue
            compileReplaceRule(compiledDt.size, item)?.let { compiledDt.add(it) }
        }

        // 5. 多音词规则分类（安全同音字 vs 带空格高危规则 vs 带调拉丁拼音）
        val compiledPp = ArrayList<CompiledReplaceRule>()
        var safeCnt = 0
        var spaceCnt = 0
        var pinyinCnt = 0
        for (item in polyphoneRules) {
            if (!item.activate || isCommentOrHeaderRule(item.source, item.target)) continue
            val spaceRisk = isTrailingOrBreakSpaceRule(item)
            val pinyinRisk = isChineseToPinyinRule(item)
            if (spaceRisk) spaceCnt++ else if (pinyinRisk) pinyinCnt++ else safeCnt++
            compileReplaceRule(
                index = compiledPp.size,
                item = item,
                isTrailingSpaceDangerous = spaceRisk,
                isLatinPinyinOutput = pinyinRisk
            )?.let { compiledPp.add(it) }
        }

        // 6. 用户自定义规则
        val compiledCustom = ArrayList<CompiledReplaceRule>()
        for (c in customRules) {
            if (!c.enabled || c.source.isEmpty()) continue
            compileReplaceRule(
                index = compiledCustom.size,
                item = ReplaceRuleItem(
                    name = c.name.ifBlank { c.source },
                    group = "自定义",
                    regex = c.isRegex,
                    source = c.source,
                    target = c.target,
                    activate = true
                )
            )?.let { compiledCustom.add(it) }
        }

        return EngineSnapshot(
            compiledAudiosReplaces = compiledAudios,
            alwaysRunAudiosIndices = alwaysRun.toIntArray(),
            char1Buckets = c1Map.mapValues { it.value.distinct().toIntArray() },
            bigram2Buckets = b2Map.mapValues { it.value.distinct().toIntArray() },
            cueToRole = cueToRole,
            speakerIdToAsset = assetMap,
            extraTextRoles = extraRoles,
            fallbackNameEntries = fallbackList,
            fallbackBigram2Buckets = fallbackB2Map.mapValues { it.value.distinct().toIntArray() },
            fallbackCueToRole = fallbackCueToRole,
            compiledDatetimeRules = compiledDt,
            compiledPolyphoneRules = compiledPp,
            compiledCustomRules = compiledCustom,
            polyphoneSafeCount = safeCnt,
            polyphoneBlockedSpaceCount = spaceCnt,
            polyphonePinyinCount = pinyinCnt
        )
    }

    private fun extractAutoMatchKeyword(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        // 过滤分组标题/装饰性占位项（如 ⬇️天气环境⬇️、===说明===）
        if (trimmed.contains('⬇') || trimmed.contains('↓') || trimmed.contains('⬆') || trimmed.contains('↑') ||
            trimmed.contains("==") || trimmed.contains("--") ||
            trimmed.contains("说明") || trimmed.contains("注意") || trimmed.contains("目录") ||
            trimmed.contains("分组") || trimmed.contains("前言") || trimmed.contains("更新")
        ) {
            return null
        }
        // 去掉末尾序号与“音效”字样，提取有效中文/字母词干
        val noSuffix = trimmed
            .replace(Regex("""[（(].*?[)）]"""), "")
            .replace(Regex("""音效\d*$"""), "")
            .replace(Regex("""\d+$"""), "")
            .replace(Regex("""[^\u4E00-\u9FFFa-zA-Z]"""), "")
            .trim()
        if (noSuffix.length < 2 || noSuffix.length > 10) return null
        return noSuffix
    }

    private fun compileReplaceRule(
        index: Int,
        item: ReplaceRuleItem,
        category: AudiosRuleCategory = AudiosRuleCategory.NORMAL,
        isTrailingSpaceDangerous: Boolean = false,
        isLatinPinyinOutput: Boolean = false
    ): CompiledReplaceRule? {
        val pattern = if (item.regex) {
            val normalized = MultiTtsRuleCodec.normalizeRegexForJvmAndAndroid(item.source)
            runCatching { Pattern.compile(normalized) }.getOrNull() ?: return null
        } else {
            null
        }
        return CompiledReplaceRule(
            index = index,
            name = item.name,
            group = item.group,
            isRegex = item.regex,
            source = item.source,
            pattern = pattern,
            target = item.target,
            category = category,
            isTrailingSpaceDangerous = isTrailingSpaceDangerous,
            isLatinPinyinOutput = isLatinPinyinOutput
        )
    }

    private fun applyCompiledRule(text: String, rule: CompiledReplaceRule): String {
        if (!rule.isRegex) {
            return if (text.contains(rule.source)) text.replace(rule.source, rule.target) else text
        }
        val pat = rule.pattern ?: return text
        val matcher = pat.matcher(text)
        if (!matcher.find()) return text
        return safeReplaceAll(matcher, rule.target)
    }

    /**
     * 安全替换所有正则匹配项：遇到未匹配的捕获组（null）或不存在组号一律替换为空串 ""，
     * 绝不像 String.replaceAll 那样产生 "null" 或抛出 IndexOutOfBoundsException。
     */
    private fun safeReplaceAll(matcher: Matcher, replacementTemplate: String): String {
        val sb = StringBuffer()
        val groupCount = matcher.groupCount()
        do {
            val expanded = expandReplacementTemplate(matcher, replacementTemplate, groupCount)
            matcher.appendReplacement(sb, Matcher.quoteReplacement(expanded))
        } while (matcher.find())
        matcher.appendTail(sb)
        return sb.toString()
    }

    private fun expandReplacementTemplate(matcher: Matcher, template: String, groupCount: Int): String {
        if (!template.contains('$') && !template.contains('\\')) return template
        val out = StringBuilder(template.length + 16)
        var i = 0
        val n = template.length
        while (i < n) {
            val ch = template[i]
            if (ch == '\\' && i + 1 < n) {
                out.append(template[i + 1])
                i += 2
            } else if (ch == '$' && i + 1 < n && template[i + 1] in '0'..'9') {
                val g = template[i + 1] - '0'
                if (g <= groupCount) {
                    val grpVal = runCatching { matcher.group(g) }.getOrNull()
                    if (grpVal != null) out.append(grpVal)
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun classifyAudiosCategory(item: ReplaceRuleItem): AudiosRuleCategory {
        val n = item.name
        val t = item.target
        val s = item.source
        return when {
            n.contains("裁判调度方案一") || n.contains("句首触发") || t == "\$1\$3\$5\$7\$9\$2\$4\$6\$8" ->
                AudiosRuleCategory.DISPATCHER_START
            n.contains("裁判调度方案二") || n.contains("句末触发") || t == "\$2\$4\$6\$8\$1\$3\$5\$7" ->
                AudiosRuleCategory.DISPATCHER_END
            t.contains("衔接标题音效") || t.contains("衔接正文音效") ->
                AudiosRuleCategory.CHAPTER_TRANSITION
            t.contains("系统对话音效") || s.contains("<<系统") ->
                AudiosRuleCategory.SYSTEM_PROMPT
            else -> AudiosRuleCategory.NORMAL
        }
    }

    private fun isCommentOrHeaderRule(source: String, target: String): Boolean {
        val s = source.trim()
        return s.isEmpty() ||
            s == "// 注释" ||
            s.contains("₱₱₱₱₱") ||
            s.startsWith("⚠️ 写在开头") ||
            s.contains("这条正则并无任何作用") ||
            target.contains("看什么看，我只是个分类开头")
    }

    /** 判断是否属于会在字词之间硬插空格导致断句异常的规则（含 `头/tóu ` 与 `家族还是 -> 家族 还是`） */
    private fun isTrailingOrBreakSpaceRule(rule: ReplaceRuleItem): Boolean {
        if (rule.name.contains("停顿") || rule.name.contains("标点符号调整")) {
            // 对 `了难 ` 也拦截，只有纯粹标点省略号 `……/【停顿】 -> '  ——'` 允许保留
            if (!rule.source.contains("…")) return true
        }
        val t = rule.target
        if (t.isEmpty()) return false
        if (t.endsWith(' ') || t.startsWith(' ')) return true
        // 检查汉字之间插空格拆词（排除 `$1$2` 或仅标点）
        return HAN_SPACE_HAN.matcher(t).find()
    }

    /** 判断是否属于把中文词替换为带调/无调拉丁拼音（非微软离线音色易停顿/读错） */
    private fun isChineseToPinyinRule(rule: ReplaceRuleItem): Boolean {
        val t = rule.target
        if (!PINYIN_OR_LATIN.matcher(t).find()) return false
        // 如果原词本身含英文字母缩略词（如 BOSS/TA/BJ），目标是汉字转写则放行
        val s = rule.source
        if (PLAIN_ASCII_LETTERS.matcher(s).find() && !HAN_CHAR.matcher(s).find()) return false
        return HAN_CHAR.matcher(s).find()
    }

    /**
     * 安全提取标准 Audios 规则触发体 `((?![^()]*\))...)` 中的确定性必现词集合：
     *   1. 定位核心触发体区间；
     *   2. 拆出核心触发体最外层顶层 `|` 分支；
     *   3. 对每个顶层分支，跳过所有前置/中置 `(?![...])`/`(?<![...])` 与量词 `{0,20}?`、`*`、`?` 后，提取必现的字面词（如 `推开` / `木门` / `脚步`），若某分支含内部 OR 选择组则展开或判定必需词；
     *   4. **只要存在任何一个顶层分支无法安全确定必现词，立刻返回 `null` 让该规则进入 `alwaysRun` 保底执行，保证 0 漏判！**
     */
    internal fun extractDeterministicKeywords(source: String): List<String>? {
        val marker = "((?![^()]*\\))"
        val startIdx = source.indexOf(marker)
        if (startIdx < 0) return null

        val bodyStart = startIdx + marker.length
        // 找到匹配 marker 外层左括号 `(` 的对应右括号 `)`
        var depth = 1
        var inClass = false
        var i = startIdx + 1
        var bodyEnd = -1
        while (i < source.length) {
            val c = source[i]
            if (c == '\\' && i + 1 < source.length) {
                i += 2
                continue
            }
            if (!inClass) {
                if (c == '[') inClass = true
                else if (c == '(') depth++
                else if (c == ')') {
                    depth--
                    if (depth == 0) {
                        bodyEnd = i
                        break
                    }
                }
            } else if (c == ']') {
                inClass = false
            }
            i++
        }
        if (bodyEnd <= bodyStart) return null

        var body = source.substring(bodyStart, bodyEnd)
        // 如果整个 body 是 `(?:branch1|branch2|...)` 剥掉最外层非捕获组
        if (body.startsWith("(?:") && isSingleOuterGroup(body)) {
            body = body.substring(3, body.length - 1)
        }

        val branches = splitTopLevelAlternation(body)
        if (branches.isEmpty()) return null

        val result = LinkedHashSet<String>()
        for (branch in branches) {
            val kw = extractRequiredLiteralFromSequence(branch) ?: return null
            result.add(kw)
        }
        return if (result.isEmpty()) null else result.toList()
    }

    private fun extractRequiredLiteralFromSequence(seq: String): String? {
        val parts = tokenizeTopLevelPieces(seq) ?: return null
        // 在顺序拼接序列中，只要能从任何一个【非可选（无 ?/*）】原子块中稳定提取必现字面词即可！
        var best: String? = null
        for (p in parts) {
            if (p.optional) continue
            val candidate = extractGuaranteedLiteralFromAtom(p.core)
            if (candidate != null) {
                if (best == null || (candidate.length >= 2 && best.length < 2) || candidate.length > best.length) {
                    best = candidate
                    if (best.length >= 2) return best
                }
            }
        }
        return best
    }

    private fun extractGuaranteedLiteralFromAtom(atom: String): String? {
        if (atom.isEmpty()) return null
        // 跳过所有 lookahead/lookbehind/character-class/dot
        if (atom.startsWith("(?!") || atom.startsWith("(?<!") || atom.startsWith("(?=") || atom.startsWith("(?<=")) {
            return null
        }
        if (atom.startsWith("[") || atom == ".") return null
        if (atom.startsWith("(")) {
            var inner = atom
            while (inner.startsWith("(?:") && isSingleOuterGroup(inner)) {
                inner = inner.substring(3, inner.length - 1)
            }
            if (inner.startsWith("(") && isSingleOuterGroup(inner)) {
                inner = inner.substring(1, inner.length - 1)
            }
            val subBranches = splitTopLevelAlternation(inner)
            if (subBranches.size == 1) {
                return extractRequiredLiteralFromSequence(subBranches[0])
            }
            // 对于内嵌的多个字面选项 (推开|拉开|打开)：所有子分支共同的首字或要求段落至少匹配子分支关键词之一是不够建单一桶，
            // 除非这是本分支唯一的必选核心且全部子分支都能提取出一个公共覆盖词集合。
            // 若能为每个子分支都找到确定关键词，我们在此无法在单个词里返回多词，交由多关键字策略：仅返回所有分支共享的字，否则返回 null（让父分支换下一必选原子块）
            val subKws = subBranches.map { extractRequiredLiteralFromSequence(it) ?: return null }
            val commonChar = subKws.map { it.toSet() }.reduce { a, b -> a.intersect(b) }.firstOrNull { isSafeChineseOrAsciiChar(it) }
            return commonChar?.toString()
        }
        val clean = atom.replace("\\", "")
        return if (clean.isNotEmpty() && isSafeChineseOrAsciiChar(clean[0])) clean.take(4) else null
    }

    private data class SeqPiece(val core: String, val optional: Boolean)

    private fun tokenizeTopLevelPieces(seq: String): List<SeqPiece>? {
        val out = ArrayList<SeqPiece>()
        var i = 0
        val n = seq.length
        while (i < n) {
            val coreStart = i
            val c = seq[i]
            val coreEnd: Int = when {
                c == '(' -> {
                    val close = findClosingParen(seq, i)
                    if (close < 0) return null
                    close + 1
                }
                c == '[' -> {
                    val close = findClosingBracket(seq, i)
                    if (close < 0) return null
                    close + 1
                }
                c == '\\' && i + 1 < n -> i + 2
                c == '^' || c == '$' -> { i++; continue }
                else -> {
                    // 连续普通字符作为一段（但需注意紧跟量词仅作用于最后一个字符！）
                    var j = i + 1
                    while (j < n && seq[j] !in "\\([{.^$|?*+") {
                        // 如果 j+1 处是量词（? * + {），则 j 处单字符必须单独切分以便准确识别量词归属！
                        if (j + 1 < n && seq[j + 1] in "?*+{") break
                        j++
                    }
                    j
                }
            }
            val core = seq.substring(coreStart, coreEnd)
            var next = coreEnd
            var optional = false
            if (next < n) {
                when (seq[next]) {
                    '?', '*' -> {
                        optional = true
                        next++
                        if (next < n && (seq[next] == '?' || seq[next] == '+')) next++
                    }
                    '+' -> {
                        next++
                        if (next < n && (seq[next] == '?' || seq[next] == '+')) next++
                    }
                    '{' -> {
                        val braceEnd = seq.indexOf('}', next)
                        if (braceEnd > next) {
                            val inside = seq.substring(next + 1, braceEnd)
                            if (inside.startsWith("0")) optional = true
                            next = braceEnd + 1
                            if (next < n && (seq[next] == '?' || seq[next] == '+')) next++
                        }
                    }
                }
            }
            out.add(SeqPiece(core, optional))
            i = next
        }
        return out
    }

    private fun isSingleOuterGroup(s: String): Boolean {
        if (!s.startsWith("(") || !s.endsWith(")")) return false
        return findClosingParen(s, 0) == s.lastIndex
    }

    private fun findClosingParen(s: String, openIdx: Int): Int {
        var depth = 0
        var inClass = false
        var i = openIdx
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                i += 2
                continue
            }
            if (!inClass) {
                if (c == '[') inClass = true
                else if (c == '(') depth++
                else if (c == ')') {
                    depth--
                    if (depth == 0) return i
                }
            } else if (c == ']') {
                inClass = false
            }
            i++
        }
        return -1
    }

    private fun findClosingBracket(s: String, openIdx: Int): Int {
        var i = openIdx + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                i += 2
                continue
            }
            if (c == ']') return i
            i++
        }
        return -1
    }

    private fun splitTopLevelAlternation(s: String): List<String> {
        val list = ArrayList<String>()
        var depth = 0
        var inClass = false
        var start = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                i += 2
                continue
            }
            if (!inClass) {
                if (c == '[') inClass = true
                else if (c == '(') depth++
                else if (c == ')') depth--
                else if (c == '|' && depth == 0) {
                    list.add(s.substring(start, i))
                    start = i + 1
                }
            } else if (c == ']') {
                inClass = false
            }
            i++
        }
        list.add(s.substring(start))
        return list
    }

    private fun isSafeChineseOrAsciiChar(c: Char): Boolean {
        return c in '\u4E00'..'\u9FFF' || c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
    }

    companion object {
        private val SIMPLE_CUE_REGEX = Regex("""^\([^()]{1,28}\)$""")
        private val ROLE_MARKUP_PLACEHOLDER_TARGET = Pattern.compile("""<<[^<>\r\n]{1,32}>>""")
        private val INVISIBLE_CHARS = Pattern.compile(
            """[\x00-\x08\x0B\x0C\x0E-\x1F\x7F\u200B\u200C\u200D\u200E\u200F\uFEFF\u2060-\u2064\u00A0\u1680\u2000-\u200A\u202F\u205F]"""
        )
        private val RESIDUAL_TAG_CLEANUP = Pattern.compile(
            """\([^()\n]{1,22}(?:音效|单元)\)|<<[^>\n]{1,12}>>|\[e\d+\]"""
        )
        private val SYSTEM_MARKUP_BRIDGE = Pattern.compile(
            """([，,]?)“<<系统(?:（系统）)?>>(?:\[e\d+\])?([^”\r\n]*)”"""
        )
        private val TITLE_MARKUP_BRIDGE = Pattern.compile(
            """([，,]?)[“”’]<<标题>>([^”’\r\n]*)["”’]|([，,]?)<<标题>>([^”’\r\n]{1,80})"""
        )
        private val LEFTOVER_EMOTION_MARKUP = Pattern.compile(
            """<<(?:系统|标题|机械[^>\n]{0,12})>>(?:\[e\d+\])?|\[e\d+\]"""
        )
        private val TRAILING_PINYIN_SPACE = Pattern.compile("""([āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ][a-z]*) +(?=[\u4E00-\u9FFF])""")
        private val EMPTY_QUOTE_SHELL = Pattern.compile("""[‘'][、，,。！？!?\s]*[’']|[“"][、，,。\s]*[”"]""")
        private val HAN_SPACE_HAN = Pattern.compile("""[\u4E00-\u9FFF] +[\u4E00-\u9FFF]""")
        private val PINYIN_OR_LATIN = Pattern.compile("""[a-zA-Zāáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ]""")
        private val PLAIN_ASCII_LETTERS = Pattern.compile("""[a-zA-Z]""")
        private val HAN_CHAR = Pattern.compile("""[\u4E00-\u9FFF]""")
    }
}
