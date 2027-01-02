package com.multitts.assigner.data.backup

import android.content.Context
import androidx.room.withTransaction
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.db.BlacklistWordEntity
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.CharacterRoleEntity
import com.multitts.assigner.data.db.CorrectionSampleEntity
import com.multitts.assigner.data.db.EngineStateEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoicePoolCustomConfig
import com.multitts.assigner.data.repo.AppRepository
import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.data.repo.OnlineEngineRegistrySnapshot
import com.multitts.assigner.data.repo.SettingsStore
import com.multitts.assigner.proxy.ProxyBridgeSync
import com.multitts.assigner.proxy.data.ProxySettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
data class BackupVoiceEntry(
    val id: String,
    val engineCode: String,
    val engineName: String,
    val speakerCode: String,
    val displayName: String,
    val speakerName: String,
    val desc: String = "",
    val sampleRate: Int = 24000,
    val gender: String = "MALE",
    val pool: String = "YOUNG_MALE",
    val isNarrator: Boolean = false,
    val isDuplicateLowQuality: Boolean = false,
    val tier: String = "B",
    val naturalnessScore: Double = 70.0,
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
    val customName: String = ""
) {
    fun toEntity(isMissingInMultiTts: Boolean = false): VoiceProfileEntity = VoiceProfileEntity(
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
        isEnabled = isEnabled,
        isPinned = isPinned,
        isBlacklisted = isBlacklisted,
        isNarratorExcluded = isNarratorExcluded,
        customBoost = customBoost,
        customOrder = customOrder,
        isPendingReview = isPendingReview,
        isUserRegrouped = isUserRegrouped,
        sourceRelativePath = sourceRelativePath,
        discoveredAtMs = discoveredAtMs,
        speed = speed,
        pitch = pitch,
        volume = volume,
        isMissingInMultiTts = isMissingInMultiTts,
        customName = customName
    )

    companion object {
        fun fromEntity(e: VoiceProfileEntity): BackupVoiceEntry = BackupVoiceEntry(
            id = e.id,
            engineCode = e.engineCode,
            engineName = e.engineName,
            speakerCode = e.speakerCode,
            displayName = e.displayName,
            speakerName = e.speakerName,
            desc = e.desc,
            sampleRate = e.sampleRate,
            gender = e.gender,
            pool = e.pool,
            isNarrator = e.isNarrator,
            isDuplicateLowQuality = e.isDuplicateLowQuality,
            tier = e.tier,
            naturalnessScore = e.naturalnessScore,
            isCustomImported = e.isCustomImported,
            isEnabled = e.isEnabled,
            isPinned = e.isPinned,
            isBlacklisted = e.isBlacklisted,
            isNarratorExcluded = e.isNarratorExcluded,
            customBoost = e.customBoost,
            customOrder = e.customOrder,
            isPendingReview = e.isPendingReview,
            isUserRegrouped = e.isUserRegrouped,
            sourceRelativePath = e.sourceRelativePath,
            discoveredAtMs = e.discoveredAtMs,
            speed = e.speed,
            pitch = e.pitch,
            volume = e.volume,
            customName = e.customName
        )
    }
}

@Serializable
data class BackupEngineEntry(
    val engineCode: String,
    val engineName: String,
    val isEnabled: Boolean = true,
    val voiceCount: Int = 0
)

@Serializable
data class BackupRoleEntry(
    val name: String,
    val aliasesJson: String = "[]",
    val dialogueCount: Int = 0,
    val totalCount: Int = 0,
    val sampleContextsJson: String = "[]",
    val gender: String = "UNKNOWN",
    val ageGroup: String = "YOUNG",
    val speakerId: String? = null,
    val speakerName: String? = null,
    val isLocked: Boolean = false,
    val isHidden: Boolean = false,
    val isDynamic: Boolean = false,
    val firstPos: Long = -1L,
    val lastPos: Long = -1L
) {
    fun toEntity(bookId: Long): CharacterRoleEntity = CharacterRoleEntity(
        id = 0L,
        bookId = bookId,
        name = name,
        aliasesJson = aliasesJson,
        dialogueCount = dialogueCount,
        totalCount = totalCount,
        sampleContextsJson = sampleContextsJson,
        gender = gender,
        ageGroup = ageGroup,
        speakerId = speakerId,
        speakerName = speakerName,
        isLocked = isLocked,
        isHidden = isHidden,
        isDynamic = isDynamic,
        firstPos = firstPos,
        lastPos = lastPos
    )

    companion object {
        fun fromEntity(e: CharacterRoleEntity): BackupRoleEntry = BackupRoleEntry(
            name = e.name,
            aliasesJson = e.aliasesJson,
            dialogueCount = e.dialogueCount,
            totalCount = e.totalCount,
            sampleContextsJson = e.sampleContextsJson,
            gender = e.gender,
            ageGroup = e.ageGroup,
            speakerId = e.speakerId,
            speakerName = e.speakerName,
            isLocked = e.isLocked,
            isHidden = e.isHidden,
            isDynamic = e.isDynamic,
            firstPos = e.firstPos,
            lastPos = e.lastPos
        )
    }
}

@Serializable
data class BackupBookEntry(
    val title: String,
    val fileName: String,
    val format: String,
    val totalChars: Long,
    val sortMetric: String = "DIALOGUE_COUNT",
    val minSpeakThreshold: Int = 2,
    val exclusiveHeroCount: Int = 15,
    val includeGenericRoles: Boolean = true,
    val roleCount: Int = 0,
    val assignedCount: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val legadoBookUrl: String = "",
    val legadoLastChapterIndex: Int = -1,
    val legadoScannedChapters: Int = 0,
    val sourceUri: String = "",
    val author: String = "",
    val totalChapters: Int = 0,
    val scannedChapters: Int = 0,
    val coverUrl: String = "",
    val roles: List<BackupRoleEntry> = emptyList()
)

@Serializable
data class BackupCorrectionEntry(
    val bookKey: String,
    val utteranceText: String,
    val contextSnippet: String = "",
    val segmentType: String = "DIALOGUE",
    val predictedSpeaker: String = "",
    val correctedSpeaker: String,
    val prevSpeaker: String = "",
    val keywordsCsv: String = "",
    val createdAtMs: Long = 0L
)

@Serializable
data class BackupProxyVoicePrefs(
    val narratorSpeakerId: String = "microsoft_zh-CN-YunxiNeural",
    val protagonistSpeakerId: String = "bytedance_BV123_24k",
    val systemSpeakerId: String = "microsoft_zh-CN-XiaochenNeural",
    val defaultMaleSpeakerId: String = "bytedance_BV119_24k",
    val defaultFemaleSpeakerId: String = "microsoft_zh-CN-XiaoxiaoNeural",
    val globalVoiceSpeed: Float = 1.0f,
    val globalVoicePitch: Float = 1.0f,
    val globalVoiceVolume: Float = 1.0f,
    val narratorFollowsMultiTtsDefault: Boolean = true,
    val activeBookTitle: String = "",
    val localLlmTimeoutMs: Long? = null,
    val localLlmOfflineTimeoutMs: Long? = null
)

@Serializable
data class BackupVoiceDisplayPrefs(
    val showVoiceDecorativeSymbols: Boolean = false,
    val showVoiceSource: Boolean = false,
    val voicePoolConfigs: Map<String, VoicePoolCustomConfig> = emptyMap()
)

@Serializable
data class AppBackupPayload(
    val schemaVersion: Int = 1,
    val exportedAtMs: Long = System.currentTimeMillis(),
    val appVersion: String = "8.10.2",
    val voices: List<BackupVoiceEntry> = emptyList(),
    val engines: List<BackupEngineEntry> = emptyList(),
    val onlineEngines: OnlineEngineRegistrySnapshot = OnlineEngineRegistrySnapshot(),
    val books: List<BackupBookEntry> = emptyList(),
    val blacklistWords: List<String> = emptyList(),
    val correctionSamples: List<BackupCorrectionEntry> = emptyList(),
    val proxyVoicePrefs: BackupProxyVoicePrefs = BackupProxyVoicePrefs(),
    val adCustomRules: List<com.multitts.assigner.proxy.rules.CustomAdFilterRule> = emptyList(),
    val adWhitelist: List<com.multitts.assigner.proxy.rules.AdWhitelistEntry> = emptyList(),
    val voiceDisplayPrefs: BackupVoiceDisplayPrefs? = null,
    val customReadingRules: List<com.multitts.assigner.proxy.rules.CustomReadingRule> = emptyList()
)

data class BackupImportSummary(
    val restoredVoicesCount: Int,
    val missingInMultiTtsCount: Int,
    val restoredBooksCount: Int,
    val restoredRolesCount: Int,
    val reboundLegadoBooksCount: Int,
    val localBooksNeedingRelink: List<String>,
    val mergedBlacklistCount: Int,
    val mergedCorrectionsCount: Int
)

/**
 * 全量轻量 JSON 备份与智能合并导入管理器（不含小说正文，毫秒级导出与恢复）：
 *   1. 导出全部音色评级（S/A/B/C/D）、分组、置顶/拉黑/排除、独立语速/音色/音量调音及引擎状态；
 *   2. 导出全部书籍元数据（含阅读 URL / 章节进度 / 本地 sourceUri）与全部角色分配信息；
 *   3. 导出全局变量（旁白/主角/系统特殊音色与全局调音）、黑名单及人工纠错学习记录；
 *   4. 导入时采用智能合并（同名书与同 ID 音色以备份覆盖，保留本地其他新书/新音色），
 *      自动与 MultiTTS 核验并标出 `[未导入Multitts]`，并尝试按书名重绑 Legado 阅读书架。
 */
object AppBackupManager {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private const val MAX_BACKUP_JSON_CHARS = 20_000_000
    private val SENSITIVE_HEADER_KEYWORDS = listOf(
        "authorization", "api-key", "apikey", "x-api", "token", "secret", "cookie", "password", "credential"
    )

    internal fun isAllowedContentUriString(uriStr: String): Boolean {
        return uriStr.trim().lowercase().startsWith("content://")
    }

    private fun isSensitiveHeaderKey(key: String): Boolean {
        val lower = key.trim().lowercase()
        return SENSITIVE_HEADER_KEYWORDS.any { lower.contains(it) }
    }

    /** 导出备份时脱敏在线 TTS 引擎中的鉴权请求头，避免分享配置意外泄露密钥。 */
    internal fun sanitizeOnlineEnginesForBackup(snap: OnlineEngineRegistrySnapshot): OnlineEngineRegistrySnapshot {
        if (snap.engines.isEmpty()) return snap
        val sanitizedEngines = snap.engines.mapValues { (_, meta) ->
            if (meta.headers.isEmpty()) {
                meta
            } else {
                val safeHeaders = meta.headers.mapValues { (hk, hv) ->
                    if (hv.isNotBlank() && isSensitiveHeaderKey(hk)) "" else hv
                }
                meta.copy(headers = safeHeaders)
            }
        }
        return snap.copy(engines = sanitizedEngines)
    }

    /** 导入备份合并在线引擎配置时，若备份里敏感头被置空且本地已有非空密钥，保留本地既有密钥。 */
    internal fun mergeBackupOnlineEnginesWithLocalSecrets(
        backupSnap: OnlineEngineRegistrySnapshot,
        localSnap: OnlineEngineRegistrySnapshot
    ): OnlineEngineRegistrySnapshot {
        if (backupSnap.engines.isEmpty()) return backupSnap
        val mergedEngines = backupSnap.engines.mapValues { (code, meta) ->
            val localHeaders = localSnap.engines[code]?.headers.orEmpty()
            if (localHeaders.isEmpty() && meta.headers.isEmpty()) {
                meta
            } else {
                val restoredHeaders = LinkedHashMap<String, String>(meta.headers.size + localHeaders.size)
                for ((hk, hv) in meta.headers) {
                    val preserved = if (hv.isBlank() && isSensitiveHeaderKey(hk)) {
                        localHeaders[hk].orEmpty()
                    } else {
                        hv
                    }
                    restoredHeaders[hk] = preserved
                }
                for ((lk, lv) in localHeaders) {
                    if (!restoredHeaders.containsKey(lk) && lv.isNotBlank() && isSensitiveHeaderKey(lk)) {
                        restoredHeaders[lk] = lv
                    }
                }
                meta.copy(headers = restoredHeaders)
            }
        }
        return backupSnap.copy(engines = mergedEngines)
    }

    fun suggestedFileName(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault())
        return "MultiTTS听书助手备份_${fmt.format(Date(nowMs))}.json"
    }

    suspend fun exportBackupJson(
        db: AppDatabase,
        onlineStore: OnlineEngineConfigStore,
        proxySettingsStore: ProxySettingsStore,
        adFilterRepository: com.multitts.assigner.proxy.rules.AdFilterRepository? = null,
        settingsStore: SettingsStore? = null,
        soundAndRuleRepository: com.multitts.assigner.proxy.rules.SoundAndRuleRepository? = null
    ): String = withContext(Dispatchers.IO) {
        val voices = db.voiceDao().getAll().map { BackupVoiceEntry.fromEntity(it) }
        val engines = db.voiceDao().getEngines().map {
            BackupEngineEntry(
                engineCode = it.engineCode,
                engineName = it.engineName,
                isEnabled = it.isEnabled,
                voiceCount = it.voiceCount
            )
        }
        val bookEntities = db.bookDao().getAll()
        val books = bookEntities.map { b ->
            val roles = db.roleDao().getByBook(b.id).map { BackupRoleEntry.fromEntity(it) }
            BackupBookEntry(
                title = b.title,
                fileName = b.fileName,
                format = b.format,
                totalChars = b.totalChars,
                sortMetric = b.sortMetric,
                minSpeakThreshold = b.minSpeakThreshold,
                exclusiveHeroCount = b.exclusiveHeroCount,
                includeGenericRoles = b.includeGenericRoles,
                roleCount = b.roleCount,
                assignedCount = b.assignedCount,
                createdAt = b.createdAt,
                updatedAt = b.updatedAt,
                legadoBookUrl = b.legadoBookUrl,
                legadoLastChapterIndex = b.legadoLastChapterIndex,
                legadoScannedChapters = b.legadoScannedChapters,
                sourceUri = b.sourceUri,
                author = b.author,
                totalChapters = b.totalChapters,
                scannedChapters = b.scannedChapters,
                coverUrl = b.coverUrl,
                roles = roles
            )
        }
        val blacklist = db.blacklistDao().getAll()
        val corrections = db.correctionDao().getRecent(2000).map { c ->
            BackupCorrectionEntry(
                bookKey = c.bookKey,
                utteranceText = c.utteranceText,
                contextSnippet = c.contextSnippet,
                segmentType = c.segmentType,
                predictedSpeaker = c.predictedSpeaker,
                correctedSpeaker = c.correctedSpeaker,
                prevSpeaker = c.prevSpeaker,
                keywordsCsv = c.keywordsCsv,
                createdAtMs = c.createdAtMs
            )
        }
        val ps = proxySettingsStore.currentSettings()
        val voicePrefs = BackupProxyVoicePrefs(
            narratorSpeakerId = ps.narratorSpeakerId,
            protagonistSpeakerId = ps.protagonistSpeakerId,
            systemSpeakerId = ps.systemSpeakerId,
            defaultMaleSpeakerId = ps.defaultMaleSpeakerId,
            defaultFemaleSpeakerId = ps.defaultFemaleSpeakerId,
            globalVoiceSpeed = ps.globalVoiceSpeed,
            globalVoicePitch = ps.globalVoicePitch,
            globalVoiceVolume = ps.globalVoiceVolume,
            narratorFollowsMultiTtsDefault = ps.narratorFollowsMultiTtsDefault,
            activeBookTitle = ps.activeBookTitle,
            localLlmTimeoutMs = ps.localLlmTimeoutMs,
            localLlmOfflineTimeoutMs = ps.localLlmOfflineTimeoutMs
        )
        val appSt = settingsStore?.settings?.value
        val displayPrefs = appSt?.let { s ->
            BackupVoiceDisplayPrefs(
                showVoiceDecorativeSymbols = s.showVoiceDecorativeSymbols,
                showVoiceSource = s.showVoiceSource,
                voicePoolConfigs = s.voicePoolConfigs.mapKeys { it.key.name }
            )
        }
        val payload = AppBackupPayload(
            schemaVersion = 1,
            exportedAtMs = System.currentTimeMillis(),
            voices = voices,
            engines = engines,
            onlineEngines = sanitizeOnlineEnginesForBackup(onlineStore.current()),
            books = books,
            blacklistWords = blacklist,
            correctionSamples = corrections,
            proxyVoicePrefs = voicePrefs,
            adCustomRules = adFilterRepository?.currentCustomRules().orEmpty(),
            adWhitelist = adFilterRepository?.currentWhitelist().orEmpty(),
            voiceDisplayPrefs = displayPrefs,
            customReadingRules = soundAndRuleRepository?.currentCustomRules().orEmpty()
        )
        prettyJson.encodeToString(payload)
    }

    suspend fun importBackupJson(
        db: AppDatabase,
        repository: AppRepository,
        onlineStore: OnlineEngineConfigStore,
        proxySettingsStore: ProxySettingsStore,
        rawJson: String,
        installedVoiceIdsOverride: Set<String>? = null,
        legadoBookshelfFetcher: (suspend () -> List<com.multitts.assigner.data.model.LegadoBookInfo>)? = null,
        adFilterRepository: com.multitts.assigner.proxy.rules.AdFilterRepository? = null,
        settingsStore: SettingsStore? = null,
        soundAndRuleRepository: com.multitts.assigner.proxy.rules.SoundAndRuleRepository? = null
    ): BackupImportSummary = withContext(Dispatchers.IO) {
        if (rawJson.length > MAX_BACKUP_JSON_CHARS) {
            throw IllegalArgumentException("备份文件体积过大，拒绝导入")
        }
        val payload = prettyJson.decodeFromString<AppBackupPayload>(rawJson)
        if (payload.schemaVersion <= 0) {
            throw IllegalArgumentException("备份文件格式无效")
        }

        // 所有外部 I/O 与探测（在线引擎处理、MultiTTS 音色探测、Legado 书架查询、URI 可读性探测）放在数据库事务外执行
        val mergedOnlineSnap = mergeBackupOnlineEnginesWithLocalSecrets(
            backupSnap = payload.onlineEngines,
            localSnap = onlineStore.current()
        )
        if (mergedOnlineSnap.engines.isNotEmpty() || mergedOnlineSnap.onlineVoiceIds.isNotEmpty() || mergedOnlineSnap.voiceParams.isNotEmpty()) {
            onlineStore.mergeImported(
                engines = mergedOnlineSnap.engines.values.toList(),
                onlineIds = mergedOnlineSnap.onlineVoiceIds,
                offlineIds = emptySet(),
                voiceParams = mergedOnlineSnap.voiceParams
            )
        }

        val resolvedInstalledIds = installedVoiceIdsOverride ?: repository.probeInstalledMultiTtsVoiceIds()

        val hasLegadoBooks = payload.books.any { it.legadoBookUrl.isNotBlank() || it.format.startsWith("阅读") }
        val bookshelf = if (hasLegadoBooks) {
            runCatching {
                legadoBookshelfFetcher?.invoke()
                    ?: repository.fetchLegadoBookshelf().getOrNull()?.books.orEmpty()
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val bookshelfByUrl = bookshelf.associateBy { it.bookUrl }
        val bookshelfByNormName = bookshelf.associateBy { ProxyBridgeSync.normalizeBookTitle(it.name) }

        val existingBooksSnapshot = db.bookDao().getAll()
        val preResolvedBooks = payload.books.map { backupBook ->
            val normTitle = ProxyBridgeSync.normalizeBookTitle(backupBook.title)
            val matchedExisting = (if (backupBook.legadoBookUrl.isNotBlank()) {
                existingBooksSnapshot.firstOrNull { it.legadoBookUrl == backupBook.legadoBookUrl }
            } else {
                null
            }) ?: existingBooksSnapshot.firstOrNull {
                it.title == backupBook.title ||
                    (normTitle.isNotEmpty() && ProxyBridgeSync.normalizeBookTitle(it.title) == normTitle)
            }

            var resolvedLegadoUrl = backupBook.legadoBookUrl
            var isRebound = false
            if ((backupBook.legadoBookUrl.isNotBlank() || backupBook.format.startsWith("阅读")) && bookshelf.isNotEmpty()) {
                val exactUrlMatch = resolvedLegadoUrl.isNotBlank() && bookshelfByUrl.containsKey(resolvedLegadoUrl)
                if (!exactUrlMatch) {
                    val matchedByTitle = bookshelfByNormName[normTitle]
                        ?: bookshelf.firstOrNull { it.name == backupBook.title }
                    if (matchedByTitle != null && matchedByTitle.bookUrl.isNotBlank()) {
                        resolvedLegadoUrl = matchedByTitle.bookUrl
                        isRebound = true
                    }
                }
            }

            var resolvedSourceUri = if (isAllowedContentUriString(backupBook.sourceUri)) backupBook.sourceUri.trim() else ""
            var needsRelink = false
            if (resolvedLegadoUrl.isBlank() && !backupBook.format.startsWith("阅读")) {
                val backupProbe = BookProjectEntity(
                    title = backupBook.title,
                    fileName = backupBook.fileName,
                    format = backupBook.format,
                    totalChars = backupBook.totalChars,
                    sourceUri = resolvedSourceUri
                )
                val backupUriReadable = resolvedSourceUri.isNotBlank() && repository.isLocalBookSourceReadable(backupProbe)
                if (!backupUriReadable) {
                    if (matchedExisting != null &&
                        isAllowedContentUriString(matchedExisting.sourceUri) &&
                        repository.isLocalBookSourceReadable(matchedExisting)
                    ) {
                        resolvedSourceUri = matchedExisting.sourceUri
                    } else {
                        resolvedSourceUri = ""
                        needsRelink = true
                    }
                }
            }
            Triple(backupBook, Triple(resolvedLegadoUrl, isRebound, resolvedSourceUri), needsRelink)
        }

        // 将多表写入全部包裹在单个 Room 事务中，保证导入原子性
        var missingCount = 0
        var restoredBooksCount = 0
        var restoredRolesCount = 0
        var reboundLegadoBooksCount = 0
        val localBooksNeedingRelink = ArrayList<String>()
        var mergedBlacklistCount = 0
        var mergedCorrectionsCount = 0
        val bookIdsToInvalidateCache = ArrayList<Long>()

        db.withTransaction {
            if (payload.voices.isNotEmpty()) {
                val restoredVoices = payload.voices.map { it.toEntity(isMissingInMultiTts = false) }
                restoredVoices.chunked(200).forEach { chunk ->
                    db.voiceDao().insertAll(chunk)
                }
            }
            if (payload.engines.isNotEmpty()) {
                val restoredEngines = payload.engines.map { e ->
                    EngineStateEntity(
                        engineCode = e.engineCode,
                        engineName = e.engineName,
                        isEnabled = e.isEnabled,
                        voiceCount = e.voiceCount
                    )
                }
                db.voiceDao().insertEngines(restoredEngines)
            }
            repository.refreshEngineCounters()

            if (resolvedInstalledIds != null) {
                missingCount = repository.reconcileVoicesWithMultiTts(resolvedInstalledIds).second
            }

            val existingBooks = db.bookDao().getAll().toMutableList()
            val now = System.currentTimeMillis()
            for ((backupBook, resolvedTuple, needsRelink) in preResolvedBooks) {
                val (resolvedLegadoUrl, isRebound, resolvedSourceUri) = resolvedTuple
                if (isRebound) reboundLegadoBooksCount++
                if (needsRelink) localBooksNeedingRelink.add(backupBook.title)

                val normTitle = ProxyBridgeSync.normalizeBookTitle(backupBook.title)
                val matchedExisting = (if (backupBook.legadoBookUrl.isNotBlank()) {
                    existingBooks.firstOrNull { it.legadoBookUrl == backupBook.legadoBookUrl }
                } else {
                    null
                }) ?: existingBooks.firstOrNull {
                    it.title == backupBook.title ||
                        (normTitle.isNotEmpty() && ProxyBridgeSync.normalizeBookTitle(it.title) == normTitle)
                }

                val bookId = if (matchedExisting != null) {
                    val updated = matchedExisting.copy(
                        title = backupBook.title,
                        fileName = backupBook.fileName,
                        format = backupBook.format,
                        totalChars = backupBook.totalChars,
                        sortMetric = backupBook.sortMetric,
                        minSpeakThreshold = backupBook.minSpeakThreshold,
                        exclusiveHeroCount = backupBook.exclusiveHeroCount,
                        includeGenericRoles = backupBook.includeGenericRoles,
                        roleCount = backupBook.roles.count { !it.isHidden },
                        assignedCount = backupBook.roles.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                        updatedAt = now,
                        legadoBookUrl = resolvedLegadoUrl,
                        legadoLastChapterIndex = backupBook.legadoLastChapterIndex,
                        legadoScannedChapters = backupBook.legadoScannedChapters,
                        sourceUri = resolvedSourceUri,
                        author = backupBook.author.ifBlank { matchedExisting.author },
                        totalChapters = maxOf(backupBook.totalChapters, matchedExisting.totalChapters),
                        scannedChapters = maxOf(backupBook.scannedChapters, matchedExisting.scannedChapters),
                        coverUrl = backupBook.coverUrl.ifBlank { matchedExisting.coverUrl }
                    )
                    db.bookDao().update(updated)
                    existingBooks.removeAll { it.id == matchedExisting.id }
                    existingBooks.add(updated)
                    if (matchedExisting.sourceUri != resolvedSourceUri) {
                        bookIdsToInvalidateCache.add(matchedExisting.id)
                    }
                    matchedExisting.id
                } else {
                    val insertedEntity = BookProjectEntity(
                        title = backupBook.title,
                        fileName = backupBook.fileName,
                        format = backupBook.format,
                        totalChars = backupBook.totalChars,
                        sortMetric = backupBook.sortMetric,
                        minSpeakThreshold = backupBook.minSpeakThreshold,
                        exclusiveHeroCount = backupBook.exclusiveHeroCount,
                        includeGenericRoles = backupBook.includeGenericRoles,
                        roleCount = backupBook.roles.count { !it.isHidden },
                        assignedCount = backupBook.roles.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                        createdAt = if (backupBook.createdAt > 0L) backupBook.createdAt else now,
                        updatedAt = now,
                        legadoBookUrl = resolvedLegadoUrl,
                        legadoLastChapterIndex = backupBook.legadoLastChapterIndex,
                        legadoScannedChapters = backupBook.legadoScannedChapters,
                        sourceUri = resolvedSourceUri,
                        author = backupBook.author,
                        totalChapters = backupBook.totalChapters,
                        scannedChapters = backupBook.scannedChapters,
                        coverUrl = backupBook.coverUrl
                    )
                    val newId = db.bookDao().insert(insertedEntity)
                    existingBooks.add(insertedEntity.copy(id = newId))
                    newId
                }

                val roleEntities = backupBook.roles.map { it.toEntity(bookId) }
                db.roleDao().replaceBookRoles(bookId, roleEntities)
                restoredBooksCount++
                restoredRolesCount += roleEntities.size
            }

            for (word in payload.blacklistWords) {
                val clean = word.trim()
                if (clean.isNotEmpty()) {
                    db.blacklistDao().insert(BlacklistWordEntity(clean))
                    mergedBlacklistCount++
                }
            }

            if (payload.correctionSamples.isNotEmpty()) {
                val existingCorrectionKeys = db.correctionDao().getRecent(2000)
                    .mapTo(HashSet()) { "${it.bookKey}::${it.utteranceText}::${it.correctedSpeaker}" }
                for (c in payload.correctionSamples) {
                    val k = "${c.bookKey}::${c.utteranceText}::${c.correctedSpeaker}"
                    if (k !in existingCorrectionKeys) {
                        db.correctionDao().insert(
                            CorrectionSampleEntity(
                                bookKey = c.bookKey,
                                utteranceText = c.utteranceText,
                                contextSnippet = c.contextSnippet,
                                segmentType = c.segmentType,
                                predictedSpeaker = c.predictedSpeaker,
                                correctedSpeaker = c.correctedSpeaker,
                                prevSpeaker = c.prevSpeaker,
                                keywordsCsv = c.keywordsCsv,
                                createdAtMs = c.createdAtMs
                            )
                        )
                        existingCorrectionKeys.add(k)
                        mergedCorrectionsCount++
                    }
                }
            }
        }

        // 事务成功后再清理更新过 sourceUri 的旧书段落缓存，并更新阅读/代理偏好
        for (bid in bookIdsToInvalidateCache) {
            repository.clearBookParagraphCache(bid)
        }

        // 5. 恢复全局特殊音色（旁白/主角/系统）与全局调音设置
        val prefs = payload.proxyVoicePrefs
        val allBooksAfter = db.bookDao().getAll()
        val restoredActiveBook = ProxyBridgeSync.findMatchingBook(prefs.activeBookTitle, allBooksAfter)
        proxySettingsStore.update { cur ->
            cur.copy(
                narratorSpeakerId = prefs.narratorSpeakerId,
                protagonistSpeakerId = prefs.protagonistSpeakerId,
                systemSpeakerId = prefs.systemSpeakerId,
                defaultMaleSpeakerId = prefs.defaultMaleSpeakerId,
                defaultFemaleSpeakerId = prefs.defaultFemaleSpeakerId,
                globalVoiceSpeed = prefs.globalVoiceSpeed.coerceIn(0.5f, 2.0f),
                globalVoicePitch = prefs.globalVoicePitch.coerceIn(0.5f, 2.0f),
                globalVoiceVolume = prefs.globalVoiceVolume.coerceIn(0.3f, 1.5f),
                narratorFollowsMultiTtsDefault = prefs.narratorFollowsMultiTtsDefault,
                activeBookId = restoredActiveBook?.id ?: cur.activeBookId,
                activeBookTitle = restoredActiveBook?.title ?: prefs.activeBookTitle.ifBlank { cur.activeBookTitle },
                localLlmTimeoutMs = prefs.localLlmTimeoutMs?.coerceIn(300L, 120_000L) ?: cur.localLlmTimeoutMs,
                localLlmOfflineTimeoutMs = prefs.localLlmOfflineTimeoutMs?.coerceIn(5_000L, 600_000L) ?: cur.localLlmOfflineTimeoutMs
            )
        }

        if (adFilterRepository != null && (payload.adCustomRules.isNotEmpty() || payload.adWhitelist.isNotEmpty())) {
            adFilterRepository.replaceAllFromBackup(
                rules = payload.adCustomRules,
                whitelistEntries = payload.adWhitelist
            )
        }

        if (soundAndRuleRepository != null && payload.customReadingRules.isNotEmpty()) {
            soundAndRuleRepository.mergeCustomRulesFromBackup(payload.customReadingRules)
        }

        val restoredDisplayPrefs = payload.voiceDisplayPrefs
        val targetSettingsStore = settingsStore ?: repository.settingsStore
        if (restoredDisplayPrefs != null) {
            val restoredPoolConfigs = LinkedHashMap<VoicePool, VoicePoolCustomConfig>()
            for ((k, cfg) in restoredDisplayPrefs.voicePoolConfigs) {
                val pool = runCatching { VoicePool.valueOf(k) }.getOrNull() ?: continue
                restoredPoolConfigs[pool] = cfg
            }
            targetSettingsStore.update { cur ->
                cur.copy(
                    showVoiceDecorativeSymbols = restoredDisplayPrefs.showVoiceDecorativeSymbols,
                    showVoiceSource = restoredDisplayPrefs.showVoiceSource,
                    voicePoolConfigs = restoredPoolConfigs
                )
            }
        }

        BackupImportSummary(
            restoredVoicesCount = payload.voices.size,
            missingInMultiTtsCount = missingCount,
            restoredBooksCount = restoredBooksCount,
            restoredRolesCount = restoredRolesCount,
            reboundLegadoBooksCount = reboundLegadoBooksCount,
            localBooksNeedingRelink = localBooksNeedingRelink.distinct(),
            mergedBlacklistCount = mergedBlacklistCount,
            mergedCorrectionsCount = mergedCorrectionsCount
        )
    }
}
