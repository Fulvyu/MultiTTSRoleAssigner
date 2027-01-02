package com.multitts.assigner.proxy.compat

import com.multitts.assigner.data.model.AgeGroup as AssignerAgeGroup
import com.multitts.assigner.data.model.VoiceProfile
import kotlinx.serialization.Serializable

typealias Gender = com.multitts.assigner.data.model.Gender
typealias VoicePool = com.multitts.assigner.data.model.VoicePool
typealias VoiceTier = com.multitts.assigner.data.model.VoiceTier
typealias VoiceCatalogFile = com.multitts.assigner.data.model.VoiceCatalogFile

/**
 * 智能代理内部年龄段画像枚举（兼容 SmartProxy 规则与基准测试），
 * 通过扩展函数与配角书库 Room 持久化的 AssignerAgeGroup 双向无损映射。
 */
@Serializable
enum class AgeGroup {
    CHILD, YOUTH, MIDDLE, OLD, UNKNOWN;

    fun toAssignerAgeGroup(): AssignerAgeGroup = when (this) {
        CHILD -> AssignerAgeGroup.CHILD
        MIDDLE -> AssignerAgeGroup.MATURE
        OLD -> AssignerAgeGroup.ELDER
        YOUTH, UNKNOWN -> AssignerAgeGroup.YOUNG
    }
}

fun AssignerAgeGroup.toProxyAgeGroup(): AgeGroup = when (this) {
    AssignerAgeGroup.CHILD -> AgeGroup.CHILD
    AssignerAgeGroup.MATURE -> AgeGroup.MIDDLE
    AssignerAgeGroup.ELDER -> AgeGroup.OLD
    AssignerAgeGroup.YOUNG -> AgeGroup.YOUTH
}

/** 发音人配置（兼容内置 voice_catalog.json 与原版 MultiTTS 语音包 config.yaml） */
@Serializable
data class VoiceSpeaker(
    val id: String,
    val engineCode: String = "custom",
    val engineName: String = "默认引擎",
    val speakerCode: String = "",
    val displayName: String = "",
    val speakerName: String = "",
    val desc: String = "",
    val sampleRate: Int = 24000,
    val gender: Gender = Gender.MALE,
    val pool: VoicePool = VoicePool.YOUNG_MALE,
    val isNarrator: Boolean = false,
    val isDuplicateLowQuality: Boolean = false,
    val tier: VoiceTier = VoiceTier.B,
    val naturalnessScore: Double = 75.0,
    val isCustomImported: Boolean = false,
    val isOnline: Boolean = false,
    val engineParam: String = "",
    val speed: Float = 1.0f,
    val pitch: Float = 1.0f,
    val volume: Float = 1.0f,
    val customName: String = ""
) {
    /** 提取原版 MultiTTS 常用转发标识或 speakerCode */
    fun effectiveVoiceKey(): String = speakerCode.ifBlank { id }

    fun toVoiceProfile(): VoiceProfile = VoiceProfile(
        id = id,
        engineCode = engineCode,
        engineName = engineName,
        speakerCode = speakerCode.ifBlank { id },
        displayName = displayName.ifBlank { speakerName.ifBlank { id } },
        speakerName = speakerName.ifBlank { displayName.ifBlank { id } },
        desc = desc,
        sampleRate = sampleRate,
        gender = gender,
        pool = pool,
        isNarrator = isNarrator,
        isDuplicateLowQuality = isDuplicateLowQuality,
        tier = tier,
        naturalnessScore = naturalnessScore,
        isCustomImported = isCustomImported,
        isOnline = isOnline,
        engineParam = engineParam,
        speed = speed,
        pitch = pitch,
        volume = volume,
        customName = customName
    )
}

fun VoiceProfile.toVoiceSpeaker(): VoiceSpeaker = VoiceSpeaker(
    id = id,
    engineCode = engineCode,
    engineName = engineName,
    speakerCode = speakerCode,
    displayName = displayName,
    speakerName = speakerName,
    desc = desc,
    sampleRate = sampleRate,
    gender = gender,
    pool = pool,
    isNarrator = isNarrator,
    isDuplicateLowQuality = isDuplicateLowQuality,
    tier = tier,
    naturalnessScore = naturalnessScore,
    isCustomImported = isCustomImported,
    isOnline = isOnline,
    engineParam = engineParam,
    speed = speed,
    pitch = pitch,
    volume = volume,
    customName = customName
)

/** MultiTTS 角色条目（兼容原版 roles.yaml 与智能状态机扩展属性） */
@Serializable
data class RoleEntry(
    val name: String,
    val group: String = "默认小说",
    val aliases: List<String> = emptyList(),
    val rawRegex: String = "",
    val speakerId: String = "",
    val speakerName: String = "",
    val gender: Gender = Gender.UNKNOWN,
    val ageGroup: AgeGroup = AgeGroup.YOUTH,
    val activate: Boolean = true,
    val isAbstract: Boolean = false,
    val matchBefore: Boolean = true,
    val matchAfter: Boolean = true,
    val mode: Int = 2,
    val isLocked: Boolean = false,
    val isDynamic: Boolean = false,
    val dialogueCount: Int = 0,
    val mentionCount: Int = 0
) {
    /** 返回按长度降序排列的全部名称与别名 */
    fun allSortedNames(): List<String> {
        return (listOf(name) + aliases)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
    }

    /** 生成原版 MultiTTS 兼容正则 */
    fun buildCompatibleRegex(): String {
        if (rawRegex.isNotBlank() && !isDynamic && aliases.isEmpty()) {
            return rawRegex
        }
        return allSortedNames().joinToString("|") { RolesZipCodec.escapeRegexLiteral(it) }
    }
}

/** 文本片段类型 */
@Serializable
enum class SegmentType {
    /** 旁白 */
    NARRATION,
    /** 双引号对白 */
    DIALOGUE,
    /** 系统/公告/面板提示 */
    SYSTEM,
    /** 心理独白（单引号/括号） */
    THOUGHT,
    /** Audios 音效片段（本地直解 MP3 或调用 MultiTTS Audios 音色，绝不直接念出括号咒语） */
    SOUND_EFFECT
}

/** 切分后的单条朗读片段 */
data class UtteranceSegment(
    val indexInParagraph: Int,
    val type: SegmentType,
    val text: String,
    val rawText: String,
    val startOffset: Int,
    val endOffset: Int,
    val adjacentGroupId: Int = -1
)

/** 归属判定使用的推理层级 */
@Serializable
enum class InferenceTier {
    NARRATION_DEFAULT,
    SYSTEM_RULE,
    STATE_MACHINE,
    ONNX_BERT,
    LOCAL_LLM,
    FALLBACK
}

/** 推理模式档位 */
@Serializable
enum class InferenceMode {
    /** 轻量档：状态机 + 网文专精 ONNX NER + 轻量双向 ONNX 对白归属 */
    LIGHT_ONNX,
    /** 智能切换（推荐）：正常音效与有归属对话走轻量模式，无归属对白/心理独白/疑似路人自动切增强精准模式 */
    SMART_HYBRID,
    /** 增强档：门控状态机 + 端侧小 LLM (GGUF) + 自动滑动章节预读 */
    ENHANCED_LOCAL_LLM
}

/** 下游 MultiTTS 发声控制模式 */
@Serializable
enum class DownstreamMode {
    /** MultiTTS 原生 <<角色名>> 标注整段直通（推荐：触发原版多角色切音并保留原版音效） */
    MULTITTS_MARKUP_PASSTHROUGH,
    /** 直控原版 MultiTTS 系统引擎：逐句通过 TextToSpeech.setVoice 切音 */
    DIRECT_ANDROID_TTS,
    /** 兼容旧版 / 第三方 HTTP 转发服务 (/forward?voice=...) */
    HTTP_FORWARDER,
    /** 无 setVoice 支持老版 MultiTTS 隐形锚点兼容模式 */
    ANCHOR_COMPAT
}

/** 音效触发位置 */
@Serializable
enum class SoundEffectPosition {
    /** 句首触发（Audios 裁判调度方案一，默认） */
    SENTENCE_START,
    /** 句末触发（Audios 裁判调度方案二） */
    SENTENCE_END
}

/** 切音命中状态 */
@Serializable
enum class VoiceSwitchStatus {
    NARRATOR_DEFAULT,
    MARKUP_PASSTHROUGH,
    ONLINE_EDGE_TTS,
    ONLINE_HTTP_TTS,
    CATALOG_MATCH,
    SYNTHETIC_VOICE_OK,
    VOICE_REJECTED_FALLBACK,
    FORWARDER_HTTP,
    ANCHOR_INJECTED,
    LOCAL_SOUND_EFFECT,
    MULTITTS_SOUND_EFFECT,
    SOUND_EFFECT_SKIPPED,
    SILENT_FALLBACK
}

/** 代理实时链路诊断快照（供首页与高级设置排查请求是否到达与切音是否命中） */
@Serializable
data class ProxyDiagnosticsSnapshot(
    val totalRequests: Long = 0L,
    val lastChannel: String = "尚未收到阅读请求",
    val lastBookName: String = "",
    val lastTextPreview: String = "",
    val lastRequestAtMs: Long = 0L,
    val lastVoiceAction: String = "尚未触发发声",
    val voiceSwitchHits: Long = 0L,
    val voiceSwitchFallbacks: Long = 0L,
    val lastSoundEffects: String = "",
    val soundEffectHits: Long = 0L,
    val serverError: String? = null,
    val lastError: String? = null
)

/** 对话归属判定结果 */
data class AttributionDecision(
    val segment: UtteranceSegment,
    val speakerKey: String,
    val speakerDisplayName: String,
    val assignedVoiceId: String,
    val assignedVoiceName: String,
    val gender: Gender,
    val confidence: Double,
    val tierUsed: InferenceTier,
    val reason: String,
    val isAmbiguous: Boolean = false,
    val latencyMs: Long = 0L,
    val candidateScores: Map<String, Double> = emptyMap(),
    val assignedVoiceCode: String = ""
)

/** 实时/持久化对话判定日志条（支持归属一级听书记录及人工修正状态追踪） */
@Serializable
data class AttributionLogItem(
    val id: Long,
    val timestampMs: Long,
    val bookName: String,
    val segmentType: SegmentType,
    val utteranceText: String,
    val contextSnippet: String,
    val speakerName: String,
    val speakerKey: String,
    val assignedVoiceId: String,
    val assignedVoiceName: String,
    val confidence: Double,
    val tierUsed: InferenceTier,
    val reason: String,
    val isAmbiguous: Boolean,
    val latencyMs: Long,
    val isDifficultCase: Boolean = false,
    val charOffset: Long = 0L,
    val sessionId: Long = 0L,
    val isManuallyCorrected: Boolean = false
)

/** 代理全局设置 */
@Serializable
data class ProxySettings(
    val inferenceMode: InferenceMode = InferenceMode.SMART_HYBRID,
    val enableFirstPersonProtagonist: Boolean = true,
    val enableSystemVoice: Boolean = true,
    val enableThoughtAttribution: Boolean = true,
    val enableNestedQuoteIsolation: Boolean = true,
    val narratorSpeakerId: String = "microsoft_zh-CN-YunxiNeural",
    val protagonistSpeakerId: String = "bytedance_BV123_24k",
    val systemSpeakerId: String = "microsoft_zh-CN-XiaochenNeural",
    val defaultMaleSpeakerId: String = "bytedance_BV119_24k",
    val defaultFemaleSpeakerId: String = "microsoft_zh-CN-XiaoxiaoNeural",
    val httpServerPort: Int = 18775,
    val downstreamMode: DownstreamMode = DownstreamMode.DIRECT_ANDROID_TTS,
    val fallbackDynamicRoleToGenericBucket: Boolean = true,
    val injectSystemMarkup: Boolean = false,
    val markupModeMigratedV62: Boolean = true,
    val directModeMigratedV72: Boolean = false,
    val narratorFollowsMultiTtsDefault: Boolean = true,
    val useDownstreamForwarder: Boolean = true,
    val downstreamHost: String = "127.0.0.1",
    val downstreamPort: Int = 8774,
    val downstreamPathTemplate: String = "/forward?text={{text}}&speed={{speed}}&voice={{voice}}",
    val localLlmEndpoint: String = "http://127.0.0.1:8080",
    /** 实时听书端侧大模型推理超时（毫秒，0.3s ~ 120s，默认 1000ms） */
    val localLlmTimeoutMs: Long = 1000L,
    /** 离线与后台任务端侧大模型单次推理超时（毫秒，5s ~ 600s，默认 30000ms，覆盖预读/预标注/人物复核/实测） */
    val localLlmOfflineTimeoutMs: Long = 30_000L,
    val ggufModelPath: String = "",
    val ggufModelName: String = "",
    val ggufModelSizeMb: Long = 0L,
    val pauseBetweenRolesMs: Int = 90,
    val idleUnloadMinutes: Int = 3,
    val onboardingDismissed: Boolean = false,
    val legadoImportedOnce: Boolean = false,
    val auditionVerifiedOnce: Boolean = false,
    val activeBookId: Long? = null,
    val activeBookTitle: String = "",
    val enableSoundEffects: Boolean = false,
    val enableAutoSoundNameMatch: Boolean = true,
    val soundEffectVolume: Float = 0.85f,
    val soundEffectPosition: SoundEffectPosition = SoundEffectPosition.SENTENCE_START,
    val maxSoundEffectsPerParagraph: Int = 0,
    val enableChapterTransitionEffects: Boolean = true,
    val enableSystemPromptEffects: Boolean = true,
    val enableReadingRules: Boolean = false,
    val enableDatetimeRules: Boolean = true,
    val enablePolyphoneRules: Boolean = true,
    val allowLatinPinyinRules: Boolean = false,
    val enableProsodyProtection: Boolean = true,
    /** 长句防变调保护：将超长连续逗号句按阈值均衡拆片并以句号收尾+静音裁剪无缝拼接，根治离线神经TTS尾音翘调 */
    val enableLongSentenceProsodyProtection: Boolean = true,
    /** 长句防变调单句触发字数阈值（0 表示关闭，推荐 45 字，可选 35 / 45 / 60） */
    val longSentenceSplitThreshold: Int = 45,
    val soundEffectGapMs: Int = 25,
    val notificationKeepAlive: Boolean = false,
    val preventCpuSleep: Boolean = false,
    /** 是否手动暂停所有端侧模型（锁定禁止后台/听书自动重载） */
    val modelsPaused: Boolean = false,
    /** 全局基准语速倍率 (0.5x ~ 2.0x)，与单音色语速相乘生效 */
    val globalVoiceSpeed: Float = 1.0f,
    /** 全局基准音调/音色倍率 (0.5x ~ 2.0x)，与单音色音调相乘生效 */
    val globalVoicePitch: Float = 1.0f,
    /** 全局基准音量增益 (0.3x ~ 1.5x)，与单音色音量相乘生效 */
    val globalVoiceVolume: Float = 1.0f,
    /** MultiTTS 音色库连接模式：DIRECTORY_SAF（免 Root 目录同步）或 SHIZUKU_DIRECT（Shizuku 权限直读直写） */
    val voiceSyncMode: VoiceSyncMode = VoiceSyncMode.DIRECTORY_SAF,
    /** 听书音频预加载章节数：0=关闭，1=仅当前章，2=当前章+下1章，最高 5 章（默认 2 章） */
    val preloadChapterCount: Int = 2,
    /** 广告与非正文过滤总开关（默认开启，自动跳过/剥离盗版网址、作者求票与标题感谢后缀） */
    val enableAdAndNoiseFilter: Boolean = true,
    /** 过滤盗版站域名、网址链接、混淆域名与推广引流句 */
    val enableAdUrlFilter: Boolean = true,
    /** 过滤作者感言、求月票/推荐/订阅/打赏、PS 与本章完等非剧情话术 */
    val enableAuthorNoteFilter: Boolean = true,
    /** 剥离章节标题中附加的「感谢盟主/礼物/打赏/加更/求票/二合一」后缀，保留干净章名 */
    val enableChapterTitleSuffixFilter: Boolean = true,
    /** 启用端侧 GGUF 本地大模型时，对灰色难分清的可疑句顺带调用本地模型复核（未启模型则保守放行） */
    val enableLocalLlmNoiseReview: Boolean = true
)

/** MultiTTS 音色库同步连接模式 */
@Serializable
enum class VoiceSyncMode(val label: String) {
    DIRECTORY_SAF("目录链接同步（免 Root）"),
    SHIZUKU_DIRECT("Shizuku 权限直连")
}

/** 双档对比沙盒测试结果行 */
data class SandboxComparisonRow(
    val text: String,
    val segmentTypeLabel: String,
    val lightResult: AttributionDecision,
    val enhancedResult: AttributionDecision?
)

/** 内存监控快照 */
data class MemoryStats(
    val totalMb: Int = 0,
    val appJvmMb: Int = 0,
    val nativeModelMb: Int = 0,
    val budgetMb: Int = 512,
    val engineSummary: String = "按需待命 (0MB 模型驻留)"
)

object SpecialRoles {
    const val NARRATOR_KEY = "__NARRATOR__"
    const val NARRATOR_NAME = "旁白"
    const val PASSERBY_KEY = "__PASSERBY__"
    const val PASSERBY_NAME = "路人"
    const val PROTAGONIST_KEY = "__PROTAGONIST_I__"
    const val PROTAGONIST_NAME = "我(主角)"
    const val SYSTEM_KEY = "__SYSTEM__"
    const val SYSTEM_NAME = "系统提示"
    const val UNKNOWN_MALE_KEY = "__GENERIC_MALE__"
    const val UNKNOWN_FEMALE_KEY = "__GENERIC_FEMALE__"
}
