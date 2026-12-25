package com.multitts.assigner.proxy.rules

import com.multitts.assigner.proxy.compat.SegmentType
import kotlinx.serialization.Serializable

/** MultiTTS 替换规则条目（兼容 replaces.yaml） */
@Serializable
data class ReplaceRuleItem(
    val name: String = "",
    val group: String = "默认分组",
    val regex: Boolean = false,
    val source: String = "",
    val target: String = "",
    val activate: Boolean = true
)

/** MultiTTS 音效角色条目（兼容 Audios配套角色 roles.yaml） */
@Serializable
data class SoundEffectRoleItem(
    val name: String = "",
    val group: String = "🎶Audios音效角色",
    val regex: String = "",
    val speakerId: String = "",
    val speakerName: String = "",
    val mode: Int = 0,
    val activate: Boolean = true
)

/** Audios 音效引擎内的单个音频素材描述（兼容 config.yaml） */
@Serializable
data class AudioEffectAssetEntry(
    val speakerId: String,
    val code: String,
    val displayName: String,
    val mp3FileName: String,
    val sampleRate: Int = 48000
)

/** 用户自定义断句/读音纠偏规则 */
@Serializable
data class CustomReadingRule(
    val id: String,
    val name: String,
    val source: String,
    val target: String,
    val isRegex: Boolean = false,
    val enabled: Boolean = true
)

/** 朗读修正与多音词规则来源分类 */
enum class ReadingRuleBucket(val label: String) {
    DATETIME("日期/金额"),
    POLYPHONE("多音词"),
    CUSTOM("自定义")
}

/** 统一可查看/编辑的朗读规则细则条目 */
@Serializable
data class EditableReadingRule(
    val id: String,
    val bucket: ReadingRuleBucket,
    val indexInBucket: Int,
    val name: String,
    val group: String,
    val source: String,
    val target: String,
    val isRegex: Boolean,
    val activate: Boolean
)

/** 统一可查看/编辑的音效触发规则细则条目 */
@Serializable
data class EditableSoundTriggerRule(
    val id: String,
    val index: Int,
    val name: String,
    val group: String,
    val source: String,
    val target: String,
    val isRegex: Boolean,
    val activate: Boolean
)

/** 自由音效库条目（用户直接导入的单个音频文件，无需固定文件坑位） */
@Serializable
data class UserSoundEffectItem(
    val id: String,
    val displayName: String,
    val fileName: String,
    val triggerKeywords: String = "",
    val enabled: Boolean = true,
    val addedAtMs: Long = 0L
)

/** 可导入/热更新的 5 类配置包类型 */
enum class ImportedPackKind(val label: String) {
    AUDIOS_ENGINE("Audios 音效引擎音频包"),
    AUDIOS_ROLES("Audios 配套角色表"),
    AUDIOS_REPLACES("Audios 配套替换规则"),
    READING_DATETIME("时间/日期/金额朗读规则"),
    READING_POLYPHONE("多音词替换规则")
}

/** 单次配置包导入结果 */
data class ImportPackResult(
    val kind: ImportedPackKind,
    val itemCount: Int,
    val message: String
)

/** 解析后的音效触发目标 */
data class ResolvedSoundEffect(
    val cue: String,
    val speakerId: String,
    val displayName: String,
    val mp3FileName: String,
    val sampleRate: Int = 48000
)

/** 规则命中追踪记录（用于“单句实时预演诊断”） */
data class RuleHitTrace(
    val stage: String,
    val ruleName: String,
    val beforeSnippet: String,
    val afterSnippet: String
)

/** 单句流水线预演诊断结果 */
data class TextPipelinePreview(
    val rawText: String,
    val cleanedText: String,
    val afterSoundReplaces: String,
    val extractedEffects: List<ResolvedSoundEffect>,
    val readingSegments: List<Pair<SegmentType, String>>,
    val traces: List<RuleHitTrace>,
    val elapsedMs: Long,
    val markupAnnotatedText: String = "",
    val longSentenceSubChunks: List<Pair<String, Boolean>> = emptyList()
)

/** 当前 5 套内置/导入配置包的加载与拦截统计（供 UI 展示） */
data class SoundAndRuleStats(
    val initialized: Boolean = false,
    val audioAssetsCount: Int = 0,
    val enginePackSource: String = "未导入",
    val soundRolesCount: Int = 0,
    val soundRolesSource: String = "未导入",
    val soundReplaceActiveCount: Int = 0,
    val soundReplacesSource: String = "未导入",
    val datetimeActiveCount: Int = 0,
    val datetimeSource: String = "未导入",
    val polyphoneSafeCount: Int = 0,
    val polyphoneBlockedSpaceCount: Int = 0,
    val polyphonePinyinCount: Int = 0,
    val polyphoneSource: String = "未导入"
)
