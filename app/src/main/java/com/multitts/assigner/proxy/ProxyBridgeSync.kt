package com.multitts.assigner.proxy

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.db.BlacklistWordEntity
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.CharacterRoleEntity
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.repo.AppRepository
import com.multitts.assigner.engine.VoiceAssigner
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.RolesZipCodec
import com.multitts.assigner.proxy.compat.toProxyAgeGroup
import com.multitts.assigner.proxy.compat.toVoiceSpeaker
import com.multitts.assigner.proxy.data.ProxySettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * 书库配角工程 ↔ 智能听书代理 双向同步协调器：
 *   1. 书名智能匹配 + 当前听书手动兜底；
 *   2. 统一音色库、黑名单与全书角色表实时推送给 RoleRegistry；
 *   3. 听书期间动态发现的新角色、人工纠偏与黑名单实时写回 Room 书库。
 */
class ProxyBridgeSync(
    private val context: Context,
    private val db: AppDatabase,
    private val repository: AppRepository,
    private val proxySettingsStore: ProxySettingsStore,
    private val roleRegistry: RoleRegistry,
    private val appScope: CoroutineScope
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val writeMutex = Mutex()
    private val initiallySyncedBookIds = ConcurrentHashMap.newKeySet<Long>()

    @Volatile
    private var booksSnapshot: List<BookProjectEntity> = emptyList()

    /**
     * 根据阅读传入的书名解析实际命中的书库工程名称；
     * 未匹配或系统 TTS（无书名）时自动回退到用户「设为当前听书」的书籍。
     */
    fun resolveBookGroup(requestedBookName: String?): String {
        return resolveBookGroupFromSnapshot(
            requestedBookName = requestedBookName,
            books = booksSnapshot,
            activeBookId = proxySettingsStore.currentSettings().activeBookId
        )
    }

    /**
     * 获取当前「设为当前听书」的书籍对象；若未显式设置，则返回最近更新的一本书（可为 null）。
     */
    fun getActiveBookSnapshot(): BookProjectEntity? {
        val books = booksSnapshot
        if (books.isEmpty()) return null
        val activeId = proxySettingsStore.currentSettings().activeBookId
        return books.firstOrNull { it.id == activeId } ?: books.firstOrNull()
    }

    /**
     * 设为当前听书，并确保该书角色表立刻处于 RoleRegistry 最新状态。
     */
    suspend fun setActiveListeningBook(bookId: Long): BookProjectEntity? = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: return@withContext null
        proxySettingsStore.update {
            it.copy(
                activeBookId = book.id,
                activeBookTitle = book.title
            )
        }
        syncBookToRegistry(book.id)
        book
    }

    /**
     * 启动时全量同步一次，并建立 Room Flow 与双向回调监听。
     */
    fun initialSyncAndObserve() {
        repository.onBookRolesChanged = { bookId ->
            appScope.launch(Dispatchers.IO) {
                syncBookToRegistry(bookId)
            }
        }
        repository.onBookDeleted = { deletedTitle ->
            roleRegistry.removeBookGroup(deletedTitle)
        }

        roleRegistry.onRolePersisted = { entry ->
            appScope.launch(Dispatchers.IO) {
                persistProxyRoleBackToDb(entry)
            }
        }
        roleRegistry.onBlacklistAdded = { word ->
            appScope.launch(Dispatchers.IO) {
                val clean = word.trim()
                if (clean.isNotEmpty()) {
                    db.blacklistDao().insert(BlacklistWordEntity(clean))
                }
            }
        }

        // 1. 监听统一音色库、引擎开关、在线元信息与全局设置，实时更新 RoleRegistry 音色池
        appScope.launch(Dispatchers.IO) {
            combine(
                db.voiceDao().observeAll(),
                db.voiceDao().observeEngines(),
                repository.settingsStore.settings,
                repository.onlineEngineConfigStore.state
            ) { voices, engines, appSettings, onlineSnap ->
                Triple(voices, engines, Pair(appSettings, onlineSnap))
            }.collect { (voiceEntities, engineEntities, pair) ->
                val (appSettings, _) = pair
                val enabledEngineCodes = engineEntities
                    .filter { it.isEnabled }
                    .map { it.engineCode }
                    .toHashSet()
                val rawSpeakers = voiceEntities.map { it.toProfile() }
                val flaggedProfiles = repository.onlineEngineConfigStore.applyOnlineFlags(rawSpeakers)
                val allSpeakers = flaggedProfiles.map { it.toVoiceSpeaker() }
                val profileById = flaggedProfiles.associateBy { it.id }
                val excludedPoolNames = appSettings.voiceDisplayOptions.excludedAutoAssignPools
                    .mapTo(HashSet()) { it.name }
                val selectableIds = voiceEntities.filter { v ->
                    val isOnline = profileById[v.id]?.isOnline == true
                    val scopeAllowed = when (appSettings.defaultVoiceSourceScope) {
                        VoiceSourceScope.ALL -> true
                        VoiceSourceScope.OFFLINE_ONLY -> !isOnline
                        VoiceSourceScope.ONLINE_ONLY -> isOnline
                    }
                    scopeAllowed &&
                        !v.isMissingInMultiTts &&
                        v.engineCode in enabledEngineCodes &&
                        v.pool !in excludedPoolNames &&
                        v.isEnabled &&
                        !v.isBlacklisted &&
                        !v.isPendingReview &&
                        !v.isNarratorExcluded &&
                        !(appSettings.excludeAllNarrators && v.isNarrator)
                }.map { it.id }.toHashSet()
                roleRegistry.defaultVoiceSourceScope = appSettings.defaultVoiceSourceScope
                roleRegistry.setVoices(allSpeakers, selectableIds)
            }
        }

        // 2. 监听全局非人名黑名单
        appScope.launch(Dispatchers.IO) {
            db.blacklistDao().observeAll().collect { words ->
                roleRegistry.setBlacklist(words)
            }
        }

        // 3. 监听书籍列表变化：更新快照、维护当前听书 ID 合法性、并确保每本书角色已加载入代理
        appScope.launch(Dispatchers.IO) {
            db.bookDao().observeAll().collect { books ->
                booksSnapshot = books
                val curActiveId = proxySettingsStore.currentSettings().activeBookId
                if (books.isNotEmpty() && (curActiveId == null || books.none { it.id == curActiveId })) {
                    val first = books.first()
                    proxySettingsStore.update {
                        it.copy(activeBookId = first.id, activeBookTitle = first.title)
                    }
                } else if (curActiveId != null) {
                    val matched = books.firstOrNull { it.id == curActiveId }
                    if (matched != null && matched.title != proxySettingsStore.currentSettings().activeBookTitle) {
                        proxySettingsStore.update { it.copy(activeBookTitle = matched.title) }
                    }
                }
                for (book in books) {
                    if (initiallySyncedBookIds.add(book.id)) {
                        syncBookToRegistry(book.id)
                    }
                }
            }
        }
    }

    /**
     * 将单本 Room 书籍的角色表（含通用路人桶）原子同步到 RoleRegistry（不触发回写）。
     */
    suspend fun syncBookToRegistry(bookId: Long) = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: return@withContext
        val roleEntities = db.roleDao().getByBook(bookId)
        val visibleRoles = roleEntities.filter { !it.isHidden }.map { it.toDomain() }

        val appSettings = repository.settingsStore.settings.value
        val genericEntries = if (book.includeGenericRoles) {
            val allVoices = db.voiceDao().getAll()
            val profiles = repository.onlineEngineConfigStore.applyOnlineFlags(allVoices.map { it.toProfile() })
            val prefs = allVoices.associate { it.id to it.toPreference() }
            val enabledEngines = db.voiceDao().getEngines()
                .filter { it.isEnabled }
                .map { it.engineCode }
                .toSet()
            val sortMetric = runCatching { SortMetric.valueOf(book.sortMetric) }
                .getOrDefault(appSettings.defaultSortMetric)
            val options = com.multitts.assigner.data.model.AssignOptions(
                sortMetric = sortMetric,
                minSpeakThreshold = book.minSpeakThreshold,
                exclusiveHeroCount = book.exclusiveHeroCount,
                includeGenericRoles = book.includeGenericRoles,
                excludeAllNarrators = appSettings.excludeAllNarrators,
                enabledEngines = enabledEngines,
                enableIntervalRecycle = appSettings.enableIntervalRecycle,
                recycleSafeGapChars = appSettings.recycleSafeGapChars,
                bookTotalChars = book.totalChars,
                tierCutoffs = appSettings.tierCutoffs,
                voiceSourceScope = appSettings.defaultVoiceSourceScope,
                excludedAutoAssignPools = appSettings.voiceDisplayOptions.excludedAutoAssignPools
            )
            val assignedSorted = visibleRoles
                .filter { !it.speakerId.isNullOrBlank() }
                .sortedByDescending {
                    if (options.sortMetric == SortMetric.DIALOGUE_COUNT) it.dialogueCount else it.totalCount
                }
            val heroIds = assignedSorted.take(options.exclusiveHeroCount).mapNotNull { it.speakerId }.toSet()
            VoiceAssigner.buildGenericRoles(book.title, profiles, prefs, options, heroIds).map { g ->
                RoleEntry(
                    name = g.name,
                    group = book.title,
                    aliases = g.aliases,
                    speakerId = g.speakerId.orEmpty(),
                    speakerName = g.speakerName.orEmpty(),
                    gender = g.gender,
                    ageGroup = g.ageGroup.toProxyAgeGroup(),
                    activate = true,
                    isLocked = true,
                    isDynamic = false,
                    dialogueCount = 0
                )
            }
        } else {
            emptyList()
        }

        val roleNames = visibleRoles.map { it.name }.toSet()
        val entries = ArrayList<RoleEntry>(genericEntries.size + visibleRoles.size)
        genericEntries.filterTo(entries) { it.name !in roleNames }

        for (r in visibleRoles) {
            entries.add(
                RoleEntry(
                    name = r.name,
                    group = book.title,
                    aliases = r.aliases,
                    speakerId = r.speakerId.orEmpty(),
                    speakerName = r.speakerName.orEmpty(),
                    gender = r.gender,
                    ageGroup = r.ageGroup.toProxyAgeGroup(),
                    activate = true,
                    isLocked = r.isLocked,
                    isDynamic = r.isDynamic,
                    dialogueCount = r.dialogueCount,
                    mentionCount = r.totalCount
                )
            )
        }
        roleRegistry.replaceBookRoles(book.title, entries)
    }

    /** 全量刷新所有书库工程至 RoleRegistry（用于备份恢复后的即时生效）。 */
    suspend fun syncAllBooksToRegistry() = withContext(Dispatchers.IO) {
        val books = db.bookDao().getAll()
        booksSnapshot = books
        for (book in books) {
            initiallySyncedBookIds.add(book.id)
            syncBookToRegistry(book.id)
        }
    }

    /**
     * 代理动态发现新角色或人工纠错后，双向写回 Room 书库并刷新计数。
     */
    internal suspend fun persistProxyRoleBackToDb(entry: RoleEntry) = writeMutex.withLock {
        val cleanName = entry.name.trim()
        if (cleanName.isEmpty() || cleanName.startsWith("__") || cleanName in GENERIC_BUCKET_NAMES) {
            return@withLock
        }

        val books = db.bookDao().getAll()
        if (books.isEmpty()) return@withLock

        val targetBook = findMatchingBook(entry.group, books)
            ?: proxySettingsStore.currentSettings().activeBookId?.let { id -> books.firstOrNull { it.id == id } }
            ?: return@withLock

        val matchedVoice = entry.speakerId.takeIf { it.isNotBlank() }?.let { roleRegistry.findVoice(it) }
        val normalizedSpeakerId = matchedVoice?.id ?: entry.speakerId.takeIf { it.isNotBlank() }
        val normalizedSpeakerName = entry.speakerName.ifBlank { matchedVoice?.speakerName ?: normalizedSpeakerId.orEmpty() }

        val existingList = db.roleDao().getByBook(targetBook.id)
        val existingEntity = existingList.firstOrNull { it.name == cleanName }
            ?: existingList.firstOrNull { entity ->
                cleanName in entity.toDomain().aliases
            }

        if (existingEntity != null) {
            val domain = existingEntity.toDomain()
            val mergedAliases = (domain.aliases + entry.aliases)
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != existingEntity.name }
                .distinct()
            val nextGender = if (entry.gender != Gender.UNKNOWN) entry.gender else domain.gender
            val nextAge = if (entry.ageGroup != com.multitts.assigner.proxy.compat.AgeGroup.UNKNOWN) {
                entry.ageGroup.toAssignerAgeGroup()
            } else {
                domain.ageGroup
            }
            val needsUpdate = existingEntity.speakerId != normalizedSpeakerId ||
                existingEntity.isLocked != entry.isLocked ||
                existingEntity.isHidden ||
                mergedAliases != domain.aliases ||
                existingEntity.gender != nextGender.name ||
                existingEntity.dialogueCount < entry.dialogueCount

            if (needsUpdate) {
                db.roleDao().update(
                    existingEntity.copy(
                        aliasesJson = json.encodeToString(mergedAliases),
                        speakerId = normalizedSpeakerId ?: existingEntity.speakerId,
                        speakerName = normalizedSpeakerName.ifBlank { existingEntity.speakerName.orEmpty() },
                        gender = nextGender.name,
                        ageGroup = nextAge.name,
                        isLocked = entry.isLocked || existingEntity.isLocked,
                        isHidden = false,
                        dialogueCount = maxOf(existingEntity.dialogueCount, entry.dialogueCount),
                        totalCount = maxOf(existingEntity.totalCount, entry.dialogueCount)
                    )
                )
                repository.refreshBookCounters(targetBook.id)
            }
        } else {
            val inserted = CharacterRoleEntity(
                bookId = targetBook.id,
                name = cleanName,
                aliasesJson = json.encodeToString(entry.aliases.distinct().filter { it != cleanName }),
                dialogueCount = maxOf(1, entry.dialogueCount),
                totalCount = maxOf(1, entry.dialogueCount),
                sampleContextsJson = "[]",
                gender = entry.gender.name,
                ageGroup = entry.ageGroup.toAssignerAgeGroup().name,
                speakerId = normalizedSpeakerId,
                speakerName = normalizedSpeakerName.ifBlank { null },
                isLocked = entry.isLocked,
                isHidden = false,
                isDynamic = entry.isDynamic,
                firstPos = -1L,
                lastPos = -1L
            )
            db.roleDao().insertSingle(inserted)
            repository.refreshBookCounters(targetBook.id)
        }
    }

    /**
     * 导入外部或分享过来的 `roles.zip` / `roles.yaml`：自动落库为书籍工程并设为当前听书。
     */
    suspend fun importRolesZipToLibrary(uri: Uri): Result<Pair<BookProjectEntity, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            repository.ensureSeeded()
            val fileName = resolveDisplayName(uri)
            val knownVoices = roleRegistry.getAllVoices()
            val imported = context.contentResolver.openInputStream(uri)?.use { stream ->
                RolesZipCodec.importFromStream(fileName, stream, knownVoices)
            } ?: throw IllegalStateException("无法读取所选角色包")

            if (imported.isEmpty()) {
                throw IllegalStateException("角色配置中未发现有效角色")
            }

            val rawGroup = imported
                .firstOrNull { it.group.isNotBlank() && it.group != "默认小说" }
                ?.group
                ?: fileName
                    .removeSuffix(".zip")
                    .removeSuffix(".yaml")
                    .removeSuffix("_MultiTTS")
                    .trim()
                    .ifEmpty { "导入配置小说" }

            // 过滤通用路人桶与普通角色
            val regularRoles = imported.filter { it.name !in GENERIC_BUCKET_NAMES }
            val hasGeneric = imported.any { it.name in GENERIC_BUCKET_NAMES }
            val existingBooks = db.bookDao().getAll()
            val existing = findMatchingBook(rawGroup, existingBooks)
            val now = System.currentTimeMillis()
            val settings = repository.settingsStore.settings.value

            val roleEntitiesToSave = regularRoles.map { entry ->
                val v = entry.speakerId.takeIf { it.isNotBlank() }?.let { roleRegistry.findVoice(it) }
                val sid = v?.id ?: entry.speakerId.takeIf { it.isNotBlank() }
                val sname = entry.speakerName.ifBlank { v?.speakerName ?: sid.orEmpty() }
                CharacterRoleEntity(
                    bookId = existing?.id ?: 0L,
                    name = entry.name,
                    aliasesJson = json.encodeToString(entry.aliases),
                    dialogueCount = maxOf(1, entry.dialogueCount),
                    totalCount = maxOf(1, entry.mentionCount.coerceAtLeast(entry.dialogueCount)),
                    sampleContextsJson = "[]",
                    gender = entry.gender.name,
                    ageGroup = entry.ageGroup.toAssignerAgeGroup().name,
                    speakerId = sid,
                    speakerName = sname.ifBlank { null },
                    isLocked = entry.isLocked,
                    isHidden = !entry.activate,
                    isDynamic = false
                )
            }

            val bookId = if (existing != null) {
                db.bookDao().update(
                    existing.copy(
                        fileName = fileName,
                        includeGenericRoles = hasGeneric || existing.includeGenericRoles,
                        roleCount = roleEntitiesToSave.count { !it.isHidden },
                        assignedCount = roleEntitiesToSave.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                        updatedAt = now
                    )
                )
                existing.id
            } else {
                db.bookDao().insert(
                    BookProjectEntity(
                        title = rawGroup,
                        fileName = fileName,
                        format = "roles.zip",
                        totalChars = 0L,
                        sortMetric = settings.defaultSortMetric.name,
                        minSpeakThreshold = settings.defaultMinSpeakThreshold,
                        exclusiveHeroCount = settings.defaultExclusiveHeroCount,
                        includeGenericRoles = hasGeneric,
                        roleCount = roleEntitiesToSave.count { !it.isHidden },
                        assignedCount = roleEntitiesToSave.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }

            val finalEntities = roleEntitiesToSave.map { it.copy(bookId = bookId) }
            db.roleDao().replaceBookRoles(bookId, finalEntities)
            val savedBook = db.bookDao().getById(bookId)!!
            proxySettingsStore.update {
                it.copy(activeBookId = savedBook.id, activeBookTitle = savedBook.title)
            }
            syncBookToRegistry(savedBook.id)
            savedBook to regularRoles.size
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "roles.zip"
    }

    companion object {
        private val PLACEHOLDER_BOOK_NAMES = setOf("系统TTS默认书", "默认小说", "未知书籍")
        private val GENERIC_BUCKET_NAMES = setOf(
            "青年男", "中年男", "老年男", "男童",
            "青年女", "中年女", "老年女", "女童"
        )

        fun normalizeBookTitle(raw: String): String {
            return raw.trim()
                .removePrefix("《").removeSuffix("》")
                .removePrefix("[").removeSuffix("]")
                .replace(Regex("""\.(txt|epub|zip|yaml)$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""_MultiTTS$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+"""), "")
                .lowercase()
        }

        fun findMatchingBook(requestedBookName: String?, books: List<BookProjectEntity>): BookProjectEntity? {
            if (requestedBookName.isNullOrBlank() || books.isEmpty()) return null
            val trimmed = requestedBookName.trim()
            if (trimmed in PLACEHOLDER_BOOK_NAMES) return null

            books.firstOrNull { it.title == trimmed }?.let { return it }
            val normReq = normalizeBookTitle(trimmed)
            if (normReq.isEmpty()) return null
            books.firstOrNull { normalizeBookTitle(it.title) == normReq }?.let { return it }

            if (normReq.length >= 2) {
                val fuzzy = books.filter {
                    val normTitle = normalizeBookTitle(it.title)
                    normTitle.length >= 2 && (normTitle.contains(normReq) || normReq.contains(normTitle))
                }
                if (fuzzy.isNotEmpty()) {
                    return fuzzy.minByOrNull { kotlin.math.abs(normalizeBookTitle(it.title).length - normReq.length) }
                }
            }
            return null
        }

        fun resolveBookGroupFromSnapshot(
            requestedBookName: String?,
            books: List<BookProjectEntity>,
            activeBookId: Long?
        ): String {
            findMatchingBook(requestedBookName, books)?.let { return it.title }
            if (activeBookId != null) {
                books.firstOrNull { it.id == activeBookId }?.let { return it.title }
            }
            books.firstOrNull()?.let { return it.title }
            return requestedBookName?.takeIf { it.isNotBlank() && it !in PLACEHOLDER_BOOK_NAMES } ?: "默认小说"
        }
    }
}
