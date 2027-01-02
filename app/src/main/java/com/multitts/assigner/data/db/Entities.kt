package com.multitts.assigner.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoicePreference
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val dbJson = Json { ignoreUnknownKeys = true }

@Entity(tableName = "books")
data class BookProjectEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val fileName: String,
    val format: String,
    val totalChars: Long,
    val sortMetric: String = SortMetric.DIALOGUE_COUNT.name,
    val minSpeakThreshold: Int = 2,
    val exclusiveHeroCount: Int = 15,
    val includeGenericRoles: Boolean = true,
    val roleCount: Int = 0,
    val assignedCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val legadoBookUrl: String = "",
    val legadoLastChapterIndex: Int = -1,
    val legadoScannedChapters: Int = 0,
    val sourceUri: String = "",
    val author: String = "",
    val totalChapters: Int = 0,
    val scannedChapters: Int = 0,
    val coverUrl: String = "",
    val localCoverPath: String = ""
) {
    /** 获取有效的已扫描章数（兼容旧版 Legado 记录） */
    fun effectiveScannedChapters(): Int {
        return when {
            scannedChapters > 0 -> scannedChapters
            legadoScannedChapters > 0 -> legadoScannedChapters
            legadoLastChapterIndex >= 0 -> legadoLastChapterIndex + 1
            else -> 0
        }
    }
}

@Entity(
    tableName = "roles",
    foreignKeys = [
        ForeignKey(
            entity = BookProjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("bookId")]
)
data class CharacterRoleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val name: String,
    val aliasesJson: String = "[]",
    val dialogueCount: Int = 0,
    val totalCount: Int = 0,
    val sampleContextsJson: String = "[]",
    val gender: String = Gender.UNKNOWN.name,
    val ageGroup: String = AgeGroup.YOUNG.name,
    val speakerId: String? = null,
    val speakerName: String? = null,
    val isLocked: Boolean = false,
    val isHidden: Boolean = false,
    val isDynamic: Boolean = false,
    val firstPos: Long = -1L,
    val lastPos: Long = -1L
) {
    fun toDomain(): RoleItem = RoleItem(
        id = id,
        bookId = bookId,
        name = name,
        aliases = runCatching { dbJson.decodeFromString<List<String>>(aliasesJson) }.getOrDefault(emptyList()),
        dialogueCount = dialogueCount,
        totalCount = totalCount,
        gender = runCatching { Gender.valueOf(gender) }.getOrDefault(Gender.UNKNOWN),
        ageGroup = runCatching { AgeGroup.valueOf(ageGroup) }.getOrDefault(AgeGroup.YOUNG),
        sampleContexts = runCatching { dbJson.decodeFromString<List<String>>(sampleContextsJson) }.getOrDefault(emptyList()),
        speakerId = speakerId,
        speakerName = speakerName,
        isLocked = isLocked,
        isHidden = isHidden,
        isDynamic = isDynamic,
        firstPos = firstPos,
        lastPos = lastPos
    )

    companion object {
        fun fromDomain(bookId: Long, role: RoleItem): CharacterRoleEntity = CharacterRoleEntity(
            id = if (role.id > 0 && role.bookId == bookId) role.id else 0,
            bookId = bookId,
            name = role.name,
            aliasesJson = dbJson.encodeToString(role.aliases),
            dialogueCount = role.dialogueCount,
            totalCount = role.totalCount,
            sampleContextsJson = dbJson.encodeToString(role.sampleContexts),
            gender = role.gender.name,
            ageGroup = role.ageGroup.name,
            speakerId = role.speakerId,
            speakerName = role.speakerName,
            isLocked = role.isLocked,
            isHidden = role.isHidden,
            isDynamic = role.isDynamic,
            firstPos = role.firstPos,
            lastPos = role.lastPos
        )
    }
}

@Entity(tableName = "voices")
data class VoiceProfileEntity(
    @PrimaryKey val id: String,
    val engineCode: String,
    val engineName: String,
    val speakerCode: String,
    val displayName: String,
    val speakerName: String,
    val desc: String,
    val sampleRate: Int,
    val gender: String,
    val pool: String,
    val isNarrator: Boolean,
    val isDuplicateLowQuality: Boolean,
    val tier: String,
    val naturalnessScore: Double,
    val isCustomImported: Boolean = false,
    val isEnabled: Boolean = true,
    val isPinned: Boolean = false,
    val isBlacklisted: Boolean = false,
    val isNarratorExcluded: Boolean = false,
    val customBoost: Double = 0.0,
    val customOrder: Int = -1,
    val isPendingReview: Boolean = false,
    val isUserRegrouped: Boolean = false,
    val sourceRelativePath: String = "",
    val discoveredAtMs: Long = 0L,
    val speed: Float = 1.0f,
    val pitch: Float = 1.0f,
    val volume: Float = 1.0f,
    val isMissingInMultiTts: Boolean = false,
    val customName: String = ""
) {
    fun toProfile(): VoiceProfile = VoiceProfile(
        id = id,
        engineCode = engineCode,
        engineName = engineName,
        speakerCode = speakerCode,
        displayName = displayName,
        speakerName = speakerName,
        desc = desc,
        sampleRate = sampleRate,
        gender = runCatching { Gender.valueOf(gender) }.getOrDefault(Gender.MALE),
        pool = runCatching { VoicePool.valueOf(pool) }.getOrDefault(VoicePool.YOUNG_MALE),
        isNarrator = isNarrator,
        isDuplicateLowQuality = isDuplicateLowQuality,
        tier = runCatching { VoiceTier.valueOf(tier) }.getOrDefault(VoiceTier.B),
        naturalnessScore = naturalnessScore,
        isCustomImported = isCustomImported,
        speed = speed,
        pitch = pitch,
        volume = volume,
        customName = customName
    )

    fun toPreference(): VoicePreference = VoicePreference(
        voiceId = id,
        isEnabled = isEnabled,
        isPinned = isPinned,
        isBlacklisted = isBlacklisted,
        isNarratorExcluded = isNarratorExcluded,
        customBoost = customBoost,
        customOrder = customOrder,
        isPendingReview = isPendingReview,
        isMissingInMultiTts = isMissingInMultiTts
    )

    companion object {
        fun fromProfile(
            profile: VoiceProfile,
            pref: VoicePreference? = null,
            existing: VoiceProfileEntity? = null,
            isPendingReviewOverride: Boolean? = null,
            sourceRelativePathOverride: String? = null,
            discoveredAtMsOverride: Long? = null,
            tierOverride: String? = null,
            isMissingInMultiTtsOverride: Boolean? = null
        ): VoiceProfileEntity {
            val keepGrouping = existing?.isUserRegrouped == true
            val resolvedTier = tierOverride
                ?: existing?.tier?.takeIf { it.isNotBlank() }
                ?: profile.tier.name
            return VoiceProfileEntity(
                id = profile.id,
                engineCode = profile.engineCode,
                engineName = profile.engineName,
                speakerCode = profile.speakerCode,
                displayName = profile.displayName,
                speakerName = profile.speakerName,
                desc = profile.desc,
                sampleRate = profile.sampleRate,
                gender = if (keepGrouping) existing!!.gender else profile.gender.name,
                pool = if (keepGrouping) existing!!.pool else profile.pool.name,
                isNarrator = if (keepGrouping) existing!!.isNarrator else profile.isNarrator,
                isDuplicateLowQuality = profile.isDuplicateLowQuality,
                tier = resolvedTier,
                naturalnessScore = profile.naturalnessScore,
                isCustomImported = profile.isCustomImported,
                isEnabled = pref?.isEnabled ?: existing?.isEnabled ?: true,
                isPinned = pref?.isPinned ?: existing?.isPinned ?: false,
                isBlacklisted = pref?.isBlacklisted ?: existing?.isBlacklisted ?: false,
                isNarratorExcluded = pref?.isNarratorExcluded ?: existing?.isNarratorExcluded ?: false,
                customBoost = pref?.customBoost ?: existing?.customBoost ?: 0.0,
                customOrder = pref?.customOrder ?: existing?.customOrder ?: -1,
                isPendingReview = isPendingReviewOverride ?: pref?.isPendingReview ?: existing?.isPendingReview ?: false,
                isUserRegrouped = keepGrouping,
                sourceRelativePath = sourceRelativePathOverride?.ifBlank { existing?.sourceRelativePath.orEmpty() }
                    ?: existing?.sourceRelativePath.orEmpty(),
                discoveredAtMs = discoveredAtMsOverride ?: existing?.discoveredAtMs ?: 0L,
                speed = existing?.speed ?: profile.speed,
                pitch = existing?.pitch ?: profile.pitch,
                volume = existing?.volume ?: profile.volume,
                isMissingInMultiTts = isMissingInMultiTtsOverride ?: pref?.isMissingInMultiTts ?: existing?.isMissingInMultiTts ?: false,
                customName = existing?.customName?.trim()?.takeIf { it.isNotEmpty() } ?: profile.customName.trim()
            )
        }
    }
}

@Entity(tableName = "engines")
data class EngineStateEntity(
    @PrimaryKey val engineCode: String,
    val engineName: String,
    val isEnabled: Boolean = true,
    val voiceCount: Int = 0
)

@Entity(tableName = "blacklist_words")
data class BlacklistWordEntity(
    @PrimaryKey val word: String
)

/** 人工纠错在线学习样本表（持久化给端侧 GGUF Few-Shot 推理与轻量状态机权重自校准） */
@Entity(
    tableName = "correction_samples",
    indices = [Index("bookKey"), Index("createdAtMs")]
)
data class CorrectionSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val bookKey: String,
    val utteranceText: String,
    val contextSnippet: String = "",
    val segmentType: String = "DIALOGUE",
    val predictedSpeaker: String = "",
    val correctedSpeaker: String,
    val prevSpeaker: String = "",
    val keywordsCsv: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

/** 一级听书记录表（按「日期 yyyy-MM-dd + 书名」唯一聚合，持久化判定对话与人工修正统计） */
@Entity(
    tableName = "listening_sessions",
    indices = [
        Index(value = ["sessionDate", "bookName"], unique = true),
        Index(value = ["lastUpdatedAtMs"])
    ]
)
data class ListeningSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionDate: String,
    val bookName: String,
    val dialogueCount: Int = 0,
    val manualCorrectionCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastUpdatedAtMs: Long = System.currentTimeMillis()
)

/** 二级对话判定记录表（收录该次听书的全部非旁白对话，含带 xxx道/xxx说 的显式记录） */
@Entity(
    tableName = "dialogue_decision_logs",
    foreignKeys = [
        ForeignKey(
            entity = ListeningSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("sessionId"),
        Index("timestampMs")
    ]
)
data class DialogueDecisionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: Long,
    val timestampMs: Long,
    val bookName: String,
    val segmentType: String = "DIALOGUE",
    val utteranceText: String,
    val contextSnippet: String = "",
    val speakerName: String,
    val speakerKey: String,
    val assignedVoiceId: String = "",
    val assignedVoiceName: String = "",
    val confidence: Double = 1.0,
    val tierUsed: String = "STATE_MACHINE",
    val reason: String = "",
    val isAmbiguous: Boolean = false,
    val latencyMs: Long = 0L,
    val isDifficultCase: Boolean = false,
    val charOffset: Long = 0L,
    val isManuallyCorrected: Boolean = false
) {
    fun toLogItem(): com.multitts.assigner.proxy.compat.AttributionLogItem =
        com.multitts.assigner.proxy.compat.AttributionLogItem(
            id = id,
            timestampMs = timestampMs,
            bookName = bookName,
            segmentType = runCatching {
                com.multitts.assigner.proxy.compat.SegmentType.valueOf(segmentType)
            }.getOrDefault(com.multitts.assigner.proxy.compat.SegmentType.DIALOGUE),
            utteranceText = utteranceText,
            contextSnippet = contextSnippet,
            speakerName = speakerName,
            speakerKey = speakerKey,
            assignedVoiceId = assignedVoiceId,
            assignedVoiceName = assignedVoiceName,
            confidence = confidence,
            tierUsed = runCatching {
                com.multitts.assigner.proxy.compat.InferenceTier.valueOf(tierUsed)
            }.getOrDefault(com.multitts.assigner.proxy.compat.InferenceTier.STATE_MACHINE),
            reason = reason,
            isAmbiguous = isAmbiguous,
            latencyMs = latencyMs,
            isDifficultCase = isDifficultCase,
            charOffset = charOffset,
            sessionId = sessionId,
            isManuallyCorrected = isManuallyCorrected
        )
}
