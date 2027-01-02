package com.multitts.assigner.data.repo

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.db.BlacklistWordEntity
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.db.CharacterRoleEntity
import com.multitts.assigner.data.db.EngineStateEntity
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.AssignOptions
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoChapterInfo
import com.multitts.assigner.data.model.LegadoRangeMode
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.BookChapterCacheStore
import com.multitts.assigner.engine.BookChapterLocator
import com.multitts.assigner.engine.CachedChapterContent
import com.multitts.assigner.engine.ChapterOccurrenceDetail
import com.multitts.assigner.engine.DialogueScanner
import com.multitts.assigner.engine.LegadoBookshelfResponse
import com.multitts.assigner.engine.LegadoClient
import com.multitts.assigner.engine.LegadoConfig
import com.multitts.assigner.engine.LlmRefiner
import com.multitts.assigner.engine.LocatedChapter
import com.multitts.assigner.engine.MultiTtsDirectorySync
import com.multitts.assigner.engine.MultiTtsExporter
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.OnnxBertNer
import com.multitts.assigner.engine.RoleChapterHit
import com.multitts.assigner.engine.TextExtractor
import com.multitts.assigner.engine.VoiceAssigner
import com.multitts.assigner.engine.VoicePackImporter
import com.multitts.assigner.engine.VoiceTierResolver
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

class BookSourceUnavailableException(message: String) : IllegalStateException(message)

data class ManualRoleDraft(
    val name: String,
    val aliases: List<String> = emptyList(),
    val gender: Gender = Gender.UNKNOWN,
    val ageGroup: AgeGroup = AgeGroup.YOUNG,
    val dialogueCountHint: Int = 1
)

data class ScriptMissingRole(
    val name: String,
    val count: Int
)

/**
 * 应用业务仓库：协调文本扫描、音色库持久化、书籍项目管理、增量更新、AI 精修与 MultiTTS Zip 导出。
 */
class AppRepository(
    private val context: Context,
    private val db: AppDatabase,
    val settingsStore: SettingsStore,
    private val modelLifecycleManager: ModelLifecycleManager,
    val onlineEngineConfigStore: OnlineEngineConfigStore = OnlineEngineConfigStore(context)
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var cachedNerModel: NerModelData? = null

    /** 当书库内书籍角色变更或删书时通知智能听书代理实时刷新缓存 */
    var onBookRolesChanged: ((Long) -> Unit)? = null
    var onBookDeleted: ((String) -> Unit)? = null
    /** 读取当前端侧代理配置（用于读取已部署的 GGUF / 本地 LLM 端点） */
    var proxySettingsProvider: (() -> ProxySettings)? = null

    fun observeBooks(): Flow<List<BookProjectEntity>> = db.bookDao().observeAll()

    fun observeBook(bookId: Long): Flow<BookProjectEntity?> = db.bookDao().observeById(bookId)

    fun observeRoles(bookId: Long): Flow<List<RoleItem>> =
        db.roleDao().observeByBook(bookId).map { list -> list.map { it.toDomain() } }

    fun observeVoices(): Flow<List<VoiceProfileEntity>> = db.voiceDao().observeAll()

    fun observeEngines(): Flow<List<EngineStateEntity>> = db.voiceDao().observeEngines()

    fun observeBlacklist(): Flow<List<String>> = db.blacklistDao().observeAll()

    suspend fun removeBlacklistWord(word: String) = withContext(Dispatchers.IO) {
        db.blacklistDao().delete(word.trim())
    }

    /**
     * v6.2.0 起不再自动从内置目录灌入预置音色：新安装初始为 0 个音色（全靠外部导入）；
     * 老用户覆盖安装保留现有数据库里的旧音色与书库不被破坏。
     */
    suspend fun ensureSeeded() = withContext(Dispatchers.IO) {
        // 空实现：保持调用方签名兼容而不写入任何预置音色
    }

    /** 一键清空全部已导入音色与引擎配置（保留现有书库与角色工程） */
    suspend fun clearAllVoicesAndEngines(): Int = withContext(Dispatchers.IO) {
        val deletedVoices = db.voiceDao().deleteAllVoices()
        db.voiceDao().deleteAllEngines()
        onlineEngineConfigStore.clearAll()
        deletedVoices
    }

    private fun getNerModel(): NerModelData {
        cachedNerModel?.let { return it }
        val loaded = context.assets.open("ner_model.json").use { NerModelData.load(it) }
        cachedNerModel = loaded
        return loaded
    }

    /**
     * 经由全应用统一的 ModelLifecycleManager 获取单份 12 层中文 RoBERTa-base ONNX 模型，
     * 避免扫描与听书代理各自缓存占用双倍原生内存。
     */
    private fun getOrInitOnnxNer(
        onProgress: (ScanProgress) -> Unit,
        preferredThreads: Int? = null
    ): OnnxBertNer {
        return modelLifecycleManager.acquireOnnxNerOrNull(onProgress, preferredThreads)
            ?: throw IllegalStateException("无法初始化 12 层中文 NER 模型，请确认内置 model.int8.onnx 完整")
    }

    /**
     * 导入 TXT 或 EPUB 文件：扫描人物对话与出场频次，并在本地库中保存/更新独立书籍工程与分配结果。
     * @param existingBookId 非空时表示对同一本书进行增量更新章节（保留已有角色锁定或旧配音，只给新角色分配新音色）。
     */
    suspend fun importAndAnalyzeBook(
        uri: Uri,
        existingBookId: Long? = null,
        scanMode: ScanMode = ScanMode.DIALOGUE_WINDOW,
        voiceSourceScope: VoiceSourceScope? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (ScanProgress) -> Unit
    ): Result<Long> = withContext(Dispatchers.IO) {
        modelLifecycleManager.withActiveLongTask("本地全书角色扫描") {
            runCatching {
                ensureSeeded()
            val fileName = resolveDisplayName(uri)
            val baseBookTitle = fileName
                .substringBeforeLast('.')
                .trim()
                .ifEmpty { "未命名小说" }

            val scanThreads = settingsStore.settings.value.scanThreadCount.coerceIn(1, 4)
            val bertNer = getOrInitOnnxNer(onProgress, preferredThreads = scanThreads)
            onProgress(ScanProgress("读取文本文件", 0.07f, "正在解析 $fileName"))

            val tmpFile = File.createTempFile("scan_para_", ".txt", context.cacheDir)
            try {
                var paragraphCount = 0
                var detectedChapters = 0
                var sampleChapters = 0
                var runningChars = 0L
                val extractRes = context.contentResolver.openInputStream(uri)?.use { stream ->
                    tmpFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                        TextExtractor.extractWithMetadata(fileName, stream) { para ->
                            writer.write(para)
                            writer.newLine()
                            paragraphCount++
                            if (com.multitts.assigner.engine.BookChapterLocator.isChapterHeading(para)) {
                                detectedChapters++
                                if (runningChars <= 150_000L) {
                                    sampleChapters++
                                }
                            }
                            runningChars += para.length
                        }
                    }
                } ?: throw IllegalStateException("无法打开所选文件")

                val totalChars = extractRes.totalChars
                val formatLabel = extractRes.detectedFormat
                val extractedMeta = extractRes.metadata
                val resolvedTotalChapters = if (detectedChapters > 0) detectedChapters else extractedMeta.spineChapterCount
                val resolvedScannedChapters = when {
                    scanMode == ScanMode.FAST_SAMPLE && sampleChapters > 0 -> sampleChapters
                    else -> resolvedTotalChapters
                }

                if (totalChars == 0L || paragraphCount == 0) {
                    throw IllegalStateException("文件中未提取到有效正文内容")
                }

                val scanner = DialogueScanner(getNerModel(), bertNer)
                val candidates = scanner.scanParagraphFile(
                    tempParagraphFile = tmpFile,
                    totalParagraphs = paragraphCount,
                    scanMode = scanMode,
                    threadCount = scanThreads,
                    isCancelled = isCancelled
                ) { p ->
                    modelLifecycleManager.touchActivity()
                    onProgress(
                        ScanProgress(
                            stage = p.stage,
                            progress = 0.08f + p.progress * 0.84f,
                            detail = p.detail,
                            discoveredRoles = p.discoveredRoles,
                            canStopEarly = p.canStopEarly
                        )
                    )
                }

                onProgress(ScanProgress("智能顺延分配音色", 0.94f, "正在按拟人度分池匹配音色", candidates.size))

                val blacklist = db.blacklistDao().getAll().toSet()
                val filteredCandidates = candidates.filter { it.name !in blacklist }

                val existingBook = existingBookId?.let { db.bookDao().getById(it) }
                val existingRoles = if (existingBook != null) {
                    db.roleDao().getByBook(existingBook.id).map { it.toDomain() }
                } else {
                    emptyList()
                }
                val existingByName = existingRoles.associateBy { it.name }
                val existingByAlias = HashMap<String, RoleItem>()
                existingRoles.forEach { r -> r.aliases.forEach { a -> existingByAlias[a] = r } }

                val settings = settingsStore.settings.value
                val rawRoles = filteredCandidates.map { cand ->
                    val prev = existingByName[cand.name] ?: existingByAlias[cand.name]
                    if (prev != null) {
                        val (mergedFirst, mergedLast) = mergeBounds(
                            prev.firstPos, prev.lastPos,
                            cand.firstPos, cand.lastPos
                        )
                        // 追更增量时保留老角色的性别/年龄修正、别名、隐藏状态以及已配音色并临时锁定以防撞车重配
                        prev.copy(
                            dialogueCount = maxOf(cand.dialogueCount, prev.dialogueCount),
                            totalCount = maxOf(cand.totalCount, prev.totalCount),
                            sampleContexts = if (cand.sampleContexts.isNotEmpty()) cand.sampleContexts else prev.sampleContexts,
                            isLocked = prev.isLocked || !prev.speakerId.isNullOrBlank(),
                            firstPos = mergedFirst,
                            lastPos = mergedLast
                        )
                    } else {
                        RoleItem(
                            name = cand.name,
                            aliases = cand.aliases,
                            dialogueCount = cand.dialogueCount,
                            totalCount = cand.totalCount,
                            gender = cand.gender,
                            ageGroup = cand.ageGroup,
                            sampleContexts = cand.sampleContexts,
                            firstPos = cand.firstPos,
                            lastPos = cand.lastPos
                        )
                    }
                }

                val assignResult = runAssignmentInternal(
                    roles = rawRoles,
                    options = buildOptionsForBook(
                        existingBook,
                        settings,
                        totalCharsOverride = totalChars,
                        voiceSourceScopeOverride = voiceSourceScope
                    )
                )

                // 如果刚才为了保留追更旧角色临时设为锁定，对于此前未锁定的旧角色保持原 isLocked 状态即可
                val finalRoles = assignResult.roles.map { r ->
                    val prev = existingByName[r.name] ?: existingByAlias[r.name]
                    if (prev != null) r.copy(isLocked = prev.isLocked) else r
                }

                val now = System.currentTimeMillis()
                val bookId = if (existingBook != null) {
                    db.bookDao().update(
                        existingBook.copy(
                            fileName = fileName,
                            format = formatLabel,
                            totalChars = totalChars,
                            roleCount = finalRoles.count { !it.isHidden },
                            assignedCount = finalRoles.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                            updatedAt = now,
                            sourceUri = uri.toString(),
                            author = existingBook.author.ifBlank { extractedMeta.author },
                            totalChapters = maxOf(existingBook.totalChapters, resolvedTotalChapters),
                            scannedChapters = maxOf(existingBook.scannedChapters, resolvedScannedChapters)
                        )
                    )
                    existingBook.id
                } else {
                    db.bookDao().insert(
                        BookProjectEntity(
                            title = baseBookTitle,
                            fileName = fileName,
                            format = formatLabel,
                            totalChars = totalChars,
                            sortMetric = settings.defaultSortMetric.name,
                            minSpeakThreshold = settings.defaultMinSpeakThreshold,
                            exclusiveHeroCount = settings.defaultExclusiveHeroCount,
                            includeGenericRoles = settings.defaultIncludeGenericRoles,
                            roleCount = finalRoles.count { !it.isHidden },
                            assignedCount = finalRoles.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                            createdAt = now,
                            updatedAt = now,
                            sourceUri = uri.toString(),
                            author = extractedMeta.author,
                            totalChapters = resolvedTotalChapters,
                            scannedChapters = resolvedScannedChapters
                        )
                    )
                }

                // 若从 EPUB 提取到内嵌封面且当前尚未设置本地封面，则持久化保存
                val epubCoverBytes = extractedMeta.coverBytes
                if (epubCoverBytes != null && epubCoverBytes.isNotEmpty()) {
                    val savedBook = db.bookDao().getById(bookId)
                    if (savedBook != null && savedBook.localCoverPath.isBlank()) {
                        val coverPath = com.multitts.assigner.engine.BookCoverStore.saveBookCoverBytes(
                            context, bookId, epubCoverBytes
                        )
                        if (!coverPath.isNullOrBlank()) {
                            db.bookDao().update(savedBook.copy(localCoverPath = coverPath))
                        }
                    }
                }

                val entities = finalRoles.map { CharacterRoleEntity.fromDomain(bookId, it) }
                db.roleDao().replaceBookRoles(bookId, entities)
                onBookRolesChanged?.invoke(bookId)

                onProgress(ScanProgress("完成", 1.0f, "已处理 ${db.roleDao().getByBook(bookId).count { !it.isHidden }} 个角色"))
                bookId
            } finally {
                tmpFile.delete()
                modelLifecycleManager.releaseOnnxNerNow()
            }
            }
        }
    }

    /**
     * 读取 Legado 阅读书架。
     */
    suspend fun fetchLegadoBookshelf(): Result<LegadoBookshelfResponse> = withContext(Dispatchers.IO) {
        val s = settingsStore.settings.value
        val cfg = LegadoConfig(
            mode = s.legadoMode,
            customPackage = s.legadoCustomPackage,
            httpBaseUrl = s.legadoHttpBaseUrl
        )
        LegadoClient.fetchBookshelf(context, cfg)
    }

    /**
     * 从阅读软件拉取指定书籍的章节范围，自动提取人物并按顺延/区间回收策略完成配音，写入本地独立书籍工程。
     */
    suspend fun importAndAnalyzeLegadoBook(
        legadoBook: LegadoBookInfo,
        resolvedAuthority: String?,
        rangeMode: LegadoRangeMode,
        customStartOneBased: Int,
        customEndOneBased: Int,
        scanMode: ScanMode,
        voiceSourceScope: VoiceSourceScope? = null,
        isCancelled: () -> Boolean,
        onResetCancelForAnalysis: () -> Unit,
        onProgress: (ScanProgress) -> Unit
    ): Result<Long> = withContext(Dispatchers.IO) {
        modelLifecycleManager.withActiveLongTask("阅读联动扫描") {
            runCatching {
                ensureSeeded()
            val settings = settingsStore.settings.value
            val cfg = LegadoConfig(
                mode = settings.legadoMode,
                customPackage = settings.legadoCustomPackage,
                httpBaseUrl = settings.legadoHttpBaseUrl
            )

            val scanThreads = settings.scanThreadCount.coerceIn(1, 4)
            val bertNer = getOrInitOnnxNer(onProgress, preferredThreads = scanThreads)
            onProgress(ScanProgress("读取阅读目录", 0.04f, "正在获取《${legadoBook.name}》目录..."))

            val existingBook = db.bookDao().getByLegadoUrl(legadoBook.bookUrl)
            val chapters = LegadoClient.fetchChapterList(context, cfg, legadoBook.bookUrl, resolvedAuthority)
                .getOrElse {
                    val count = legadoBook.totalChapterNum.coerceAtLeast(1)
                    (0 until count).map { idx -> LegadoChapterInfo(idx, "第${idx + 1}章") }
                }

            val effectiveTotal = maxOf(chapters.size, legadoBook.totalChapterNum).coerceAtLeast(1)
            val lastScanned = existingBook?.legadoLastChapterIndex ?: -1
            val targetRange = LegadoClient.resolveChapterRange(
                mode = rangeMode,
                totalChapters = effectiveTotal,
                durChapterIndex = legadoBook.durChapterIndex,
                lastScannedIndex = lastScanned,
                customStartOneBased = customStartOneBased,
                customEndOneBased = customEndOneBased
            )

            if (targetRange.isEmpty()) {
                throw IllegalStateException("已扫至当前最新章（共 $effectiveTotal 章），暂无新章节需要追更")
            }

            val chapterByIdx = chapters.associateBy { it.index }
            val targetChapters = targetRange.mapNotNull { idx ->
                val ch = chapterByIdx[idx] ?: LegadoChapterInfo(idx, "第${idx + 1}章")
                if (ch.isVolume) null else ch
            }.ifEmpty {
                targetRange.map { idx -> LegadoChapterInfo(idx, "第${idx + 1}章") }
            }

            val tmpFile = File.createTempFile("legado_para_", ".txt", context.cacheDir)
            val fetchedChapterCache = LinkedHashMap<Int, CachedChapterContent>()
            try {
                var totalChars = 0L
                var paragraphCount = 0
                var fetchedChapters = 0
                var skippedChapters = 0
                var maxFetchedIdx = -1

                tmpFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    val totalTarget = targetChapters.size.coerceAtLeast(1)
                    for (i in targetChapters.indices) {
                        if (isCancelled()) break
                        val ch = targetChapters[i]
                        onProgress(
                            ScanProgress(
                                stage = "正在从阅读读取正文",
                                progress = 0.05f + 0.37f * ((i + 1).toFloat() / totalTarget),
                                detail = "${ch.title} (${i + 1}/$totalTarget · 已获取 $fetchedChapters 章" +
                                    (if (skippedChapters > 0) " · 跳过 $skippedChapters" else "") + ")",
                                canStopEarly = fetchedChapters > 0
                            )
                        )
                        val contentRes = LegadoClient.fetchChapterContent(
                            context = context,
                            config = cfg,
                            bookUrl = legadoBook.bookUrl,
                            chapterIndex = ch.index,
                            resolvedAuthority = resolvedAuthority
                        )
                        if (contentRes.isSuccess) {
                            val paras = LegadoClient.splitContentToParagraphs(contentRes.getOrThrow())
                            if (paras.isNotEmpty()) {
                                fetchedChapterCache[ch.index] = CachedChapterContent(
                                    chapterIndex = ch.index,
                                    title = ch.title,
                                    paragraphs = paras
                                )
                                if (ch.title.isNotBlank()) {
                                    writer.write(ch.title)
                                    writer.newLine()
                                    totalChars += ch.title.length
                                    paragraphCount++
                                }
                                for (p in paras) {
                                    writer.write(p)
                                    writer.newLine()
                                    totalChars += p.length
                                    paragraphCount++
                                }
                                fetchedChapters++
                                maxFetchedIdx = maxOf(maxFetchedIdx, ch.index)
                            } else {
                                skippedChapters++
                            }
                        } else {
                            skippedChapters++
                        }
                        if (!legadoBook.isLocal && i + 1 < targetChapters.size && !isCancelled()) {
                            delay(40)
                        }
                    }
                }

                if (fetchedChapters == 0 || totalChars == 0L || paragraphCount == 0) {
                    val reason = if (isCancelled()) "已取消读取，尚未拉取到章节内容"
                    else "所选范围未获取到正文内容（请确认书源可用或先在阅读中缓存章节）"
                    throw IllegalStateException(reason)
                }

                // 若在拉取章节阶段点击停止且已拿到正文，重置取消标志以平滑完成这批正文的 NER 识别
                if (isCancelled()) {
                    onResetCancelForAnalysis()
                }

                val scanner = DialogueScanner(getNerModel(), bertNer)
                val candidates = scanner.scanParagraphFile(
                    tempParagraphFile = tmpFile,
                    totalParagraphs = paragraphCount,
                    scanMode = scanMode,
                    threadCount = scanThreads,
                    isCancelled = isCancelled
                ) { p ->
                    onProgress(
                        ScanProgress(
                            stage = p.stage,
                            progress = 0.42f + p.progress * 0.50f,
                            detail = p.detail,
                            discoveredRoles = p.discoveredRoles,
                            canStopEarly = p.canStopEarly
                        )
                    )
                }

                onProgress(ScanProgress("智能顺延分配音色", 0.94f, "正在按拟人度分池匹配音色", candidates.size))

                val blacklist = db.blacklistDao().getAll().toSet()
                val filteredCandidates = candidates.filter { it.name !in blacklist }

                val existingRoles = if (existingBook != null) {
                    db.roleDao().getByBook(existingBook.id).map { it.toDomain() }
                } else {
                    emptyList()
                }
                val isAppendRange = existingBook != null && (
                    rangeMode == LegadoRangeMode.INCREMENTAL ||
                        (existingBook.legadoLastChapterIndex >= 0 && targetRange.first > existingBook.legadoLastChapterIndex)
                    )
                val offsetBase = if (isAppendRange && existingBook != null) existingBook.totalChars else 0L

                val existingByName = existingRoles.associateBy { it.name }
                val existingByAlias = HashMap<String, RoleItem>()
                existingRoles.forEach { r -> r.aliases.forEach { a -> existingByAlias[a] = r } }

                val originalLockByKey = HashMap<String, Boolean>(existingRoles.size)
                existingRoles.forEach { r -> originalLockByKey[legacyRoleKey(r)] = r.isLocked }
                val matchedExistingIds = HashSet<Long>()

                val mergedFromScan = filteredCandidates.map { cand ->
                    val adjFirst = if (cand.firstPos >= 0L) cand.firstPos + offsetBase else -1L
                    val adjLast = if (cand.lastPos >= 0L) cand.lastPos + offsetBase else -1L
                    val prev = existingByName[cand.name] ?: existingByAlias[cand.name]
                    if (prev != null) {
                        matchedExistingIds.add(prev.id)
                        val (mergedFirst, mergedLast) = mergeBounds(prev.firstPos, prev.lastPos, adjFirst, adjLast)
                        val nextDialogue = if (isAppendRange) prev.dialogueCount + cand.dialogueCount
                        else maxOf(prev.dialogueCount, cand.dialogueCount)
                        val nextTotal = if (isAppendRange) prev.totalCount + cand.totalCount
                        else maxOf(prev.totalCount, cand.totalCount)
                        prev.copy(
                            dialogueCount = nextDialogue,
                            totalCount = nextTotal,
                            sampleContexts = if (cand.sampleContexts.isNotEmpty()) cand.sampleContexts else prev.sampleContexts,
                            isLocked = prev.isLocked || !prev.speakerId.isNullOrBlank(),
                            firstPos = mergedFirst,
                            lastPos = mergedLast
                        )
                    } else {
                        RoleItem(
                            name = cand.name,
                            aliases = cand.aliases,
                            dialogueCount = cand.dialogueCount,
                            totalCount = cand.totalCount,
                            gender = cand.gender,
                            ageGroup = cand.ageGroup,
                            sampleContexts = cand.sampleContexts,
                            firstPos = adjFirst,
                            lastPos = adjLast
                        )
                    }
                }

                // 保留上次已扫出但本次新增范围未出现的老角色（防追更时前期角色丢失）
                val carriedOldRoles = existingRoles
                    .filter { it.id !in matchedExistingIds }
                    .map { prev -> prev.copy(isLocked = prev.isLocked || !prev.speakerId.isNullOrBlank()) }
                val rawRoles = mergedFromScan + carriedOldRoles

                val nextBookTotalChars = if (existingBook != null) {
                    if (isAppendRange) existingBook.totalChars + totalChars
                    else maxOf(existingBook.totalChars, totalChars)
                } else {
                    totalChars
                }

                val assignResult = runAssignmentInternal(
                    roles = rawRoles,
                    options = buildOptionsForBook(
                        existingBook,
                        settings,
                        totalCharsOverride = nextBookTotalChars,
                        voiceSourceScopeOverride = voiceSourceScope
                    )
                )

                val finalRoles = assignResult.roles.map { r ->
                    val origLock = originalLockByKey[legacyRoleKey(r)]
                    if (origLock != null) r.copy(isLocked = origLock) else r
                }

                val now = System.currentTimeMillis()
                val formatLabel = if (legadoBook.isLocal) "阅读本地" else "阅读网文"
                val finalLastIdx = maxOf(existingBook?.legadoLastChapterIndex ?: -1, maxFetchedIdx)
                val finalScannedCount = if (isAppendRange && existingBook != null) {
                    existingBook.legadoScannedChapters + fetchedChapters
                } else {
                    fetchedChapters
                }

                val resolvedCover = legadoBook.resolvedCoverUrl()
                val resolvedAuthor = legadoBook.author.trim()
                val bookId = if (existingBook != null) {
                    db.bookDao().update(
                        existingBook.copy(
                            fileName = "Legado·${legadoBook.name}",
                            format = formatLabel,
                            totalChars = nextBookTotalChars,
                            roleCount = finalRoles.count { !it.isHidden },
                            assignedCount = finalRoles.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                            updatedAt = now,
                            legadoBookUrl = legadoBook.bookUrl,
                            legadoLastChapterIndex = finalLastIdx,
                            legadoScannedChapters = finalScannedCount,
                            author = resolvedAuthor.ifBlank { existingBook.author },
                            totalChapters = maxOf(effectiveTotal, existingBook.totalChapters),
                            scannedChapters = finalScannedCount,
                            coverUrl = resolvedCover.ifBlank { existingBook.coverUrl }
                        )
                    )
                    existingBook.id
                } else {
                    db.bookDao().insert(
                        BookProjectEntity(
                            title = legadoBook.name,
                            fileName = "Legado·${legadoBook.name}",
                            format = formatLabel,
                            totalChars = nextBookTotalChars,
                            sortMetric = settings.defaultSortMetric.name,
                            minSpeakThreshold = settings.defaultMinSpeakThreshold,
                            exclusiveHeroCount = settings.defaultExclusiveHeroCount,
                            includeGenericRoles = settings.defaultIncludeGenericRoles,
                            roleCount = finalRoles.count { !it.isHidden },
                            assignedCount = finalRoles.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                            createdAt = now,
                            updatedAt = now,
                            legadoBookUrl = legadoBook.bookUrl,
                            legadoLastChapterIndex = finalLastIdx,
                            legadoScannedChapters = finalScannedCount,
                            author = resolvedAuthor,
                            totalChapters = effectiveTotal,
                            scannedChapters = finalScannedCount,
                            coverUrl = resolvedCover
                        )
                    )
                }

                val entities = finalRoles.map { CharacterRoleEntity.fromDomain(bookId, it) }
                db.roleDao().replaceBookRoles(bookId, entities)
                // 持久化保存本次从阅读拉取的章节正文缓存（供「查看原文章节」秒扫全文，增量追更自动合并）
                if (fetchedChapterCache.isNotEmpty()) {
                    runCatching {
                        BookChapterCacheStore.mergeAndSaveChapters(
                            getBookChapterCacheFile(bookId),
                            fetchedChapterCache
                        )
                    }
                }
                onBookRolesChanged?.invoke(bookId)

                onProgress(ScanProgress("完成", 1.0f, "已处理 ${finalRoles.size} 个角色（读取 $fetchedChapters 章）"))
                bookId
            } finally {
                tmpFile.delete()
                modelLifecycleManager.releaseOnnxNerNow()
            }
            }
        }
    }

    data class SingleRoleReassignOutcome(
        val roleName: String,
        val voice: VoiceProfile?,
        val changed: Boolean
    )

    /**
     * 按当前最新音色排序、开关及书籍设置重新分配未锁定的角色音色。
     */
    suspend fun reassignBook(
        bookId: Long,
        voiceSourceScope: VoiceSourceScope? = null
    ) = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: return@withContext
        val roles = db.roleDao().getByBook(bookId).map { it.toDomain() }
        val settings = settingsStore.settings.value
        val result = runAssignmentInternal(
            roles,
            buildOptionsForBook(book, settings, voiceSourceScopeOverride = voiceSourceScope)
        )
        db.roleDao().replaceBookRoles(
            bookId,
            result.roles.map { CharacterRoleEntity.fromDomain(bookId, it) }
        )
        refreshBookCounters(bookId)
        onBookRolesChanged?.invoke(bookId)
    }

    /**
     * 仅对单个角色重新随机分配音色（不改动同书其他角色，保持原锁定状态不变，尽量避开当前音色）。
     */
    suspend fun reassignSingleRole(
        roleId: Long,
        voiceSourceScope: VoiceSourceScope? = null
    ): Result<SingleRoleReassignOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            val entity = db.roleDao().getById(roleId)
                ?: throw IllegalArgumentException("未找到对应角色记录")
            val book = db.bookDao().getById(entity.bookId)
                ?: throw IllegalArgumentException("未找到对应书籍工程")
            val allRoles = db.roleDao().getByBook(entity.bookId).map { it.toDomain() }
            val targetRole = entity.toDomain()
            val settings = settingsStore.settings.value
            val options = buildOptionsForBook(book, settings, voiceSourceScopeOverride = voiceSourceScope)

            val voiceEntities = db.voiceDao().getAll()
            val profiles = onlineEngineConfigStore.applyOnlineFlags(voiceEntities.map { it.toProfile() })
            val prefs = voiceEntities.associate { it.id to it.toPreference() }

            val res = VoiceAssigner.reassignSingleRole(
                targetRole = targetRole,
                allRoles = allRoles,
                voices = profiles,
                preferences = prefs,
                options = options,
                avoidCurrentVoice = true
            )
            val assigned = res.assignedVoice
                ?: throw IllegalStateException("当前筛选条件下暂无可用音色，请检查音色库与引擎开关")

            db.roleDao().update(
                entity.copy(
                    speakerId = assigned.id,
                    speakerName = assigned.speakerName
                )
            )
            refreshBookCounters(entity.bookId)
            onBookRolesChanged?.invoke(entity.bookId)
            SingleRoleReassignOutcome(
                roleName = targetRole.name,
                voice = assigned,
                changed = res.changed
            )
        }
    }

    /**
     * 按书名（组名）与角色名（或别名）查找 Room 书库中的角色 ID，供代理角色表复用单角色重分。
     */
    suspend fun findRoleIdInBookGroup(bookGroup: String, roleName: String): Long? = withContext(Dispatchers.IO) {
        val cleanName = roleName.trim()
        if (cleanName.isEmpty()) return@withContext null
        val books = db.bookDao().getAll()
        val matchedBook = books.firstOrNull { it.title == bookGroup }
            ?: books.firstOrNull { it.title.equals(bookGroup, ignoreCase = true) }
            ?: books.firstOrNull { it.title.contains(bookGroup, ignoreCase = true) || bookGroup.contains(it.title, ignoreCase = true) }
            ?: return@withContext null
        val roles = db.roleDao().getByBook(matchedBook.id)
        roles.firstOrNull { it.name == cleanName }?.id
            ?: roles.firstOrNull { cleanName in it.toDomain().aliases }?.id
    }

    suspend fun updateBookConfig(
        bookId: Long,
        title: String? = null,
        sortMetric: SortMetric? = null,
        minThreshold: Int? = null,
        exclusiveHeroes: Int? = null,
        includeGeneric: Boolean? = null,
        autoReassign: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: return@withContext
        val updated = book.copy(
            title = title?.trim()?.ifEmpty { book.title } ?: book.title,
            sortMetric = sortMetric?.name ?: book.sortMetric,
            minSpeakThreshold = minThreshold?.coerceIn(1, 50) ?: book.minSpeakThreshold,
            exclusiveHeroCount = exclusiveHeroes?.coerceIn(0, 100) ?: book.exclusiveHeroCount,
            includeGenericRoles = includeGeneric ?: book.includeGenericRoles,
            updatedAt = System.currentTimeMillis()
        )
        db.bookDao().update(updated)
        if (autoReassign) {
            reassignBook(bookId)
        } else {
            onBookRolesChanged?.invoke(bookId)
        }
    }

    suspend fun updateRoleGenderAndAge(roleId: Long, gender: Gender, ageGroup: AgeGroup) =
        withContext(Dispatchers.IO) {
            val entity = db.roleDao().getById(roleId) ?: return@withContext
            db.roleDao().update(entity.copy(gender = gender.name, ageGroup = ageGroup.name))
            if (!entity.isLocked) {
                reassignBook(entity.bookId)
            } else {
                onBookRolesChanged?.invoke(entity.bookId)
            }
        }

    suspend fun updateRoleVoice(roleId: Long, voice: VoiceProfile, lock: Boolean = true) =
        withContext(Dispatchers.IO) {
            val entity = db.roleDao().getById(roleId) ?: return@withContext
            db.roleDao().update(
                entity.copy(
                    speakerId = voice.id,
                    speakerName = voice.speakerName,
                    isLocked = lock
                )
            )
            refreshBookCounters(entity.bookId)
            onBookRolesChanged?.invoke(entity.bookId)
        }

    suspend fun toggleRoleLock(roleId: Long) = withContext(Dispatchers.IO) {
        val entity = db.roleDao().getById(roleId) ?: return@withContext
        db.roleDao().update(entity.copy(isLocked = !entity.isLocked))
        onBookRolesChanged?.invoke(entity.bookId)
    }

    suspend fun toggleRoleHidden(roleId: Long) = withContext(Dispatchers.IO) {
        val entity = db.roleDao().getById(roleId) ?: return@withContext
        val nextHidden = !entity.isHidden
        db.roleDao().update(
            entity.copy(
                isHidden = nextHidden,
                speakerId = if (nextHidden) null else entity.speakerId,
                speakerName = if (nextHidden) null else entity.speakerName
            )
        )
        refreshBookCounters(entity.bookId)
        onBookRolesChanged?.invoke(entity.bookId)
    }

    suspend fun mergeRoleInto(sourceRoleId: Long, targetRoleId: Long) = withContext(Dispatchers.IO) {
        if (sourceRoleId == targetRoleId) return@withContext
        val source = db.roleDao().getById(sourceRoleId)?.toDomain() ?: return@withContext
        val target = db.roleDao().getById(targetRoleId)?.toDomain() ?: return@withContext
        val mergedAliases = (target.aliases + source.aliases + listOf(source.name))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != target.name }
            .distinct()
        val (mergedFirst, mergedLast) = mergeBounds(
            target.firstPos, target.lastPos,
            source.firstPos, source.lastPos
        )
        val updatedTarget = target.copy(
            aliases = mergedAliases,
            dialogueCount = target.dialogueCount + source.dialogueCount,
            totalCount = target.totalCount + source.totalCount,
            sampleContexts = (target.sampleContexts + source.sampleContexts).distinct().take(6),
            firstPos = mergedFirst,
            lastPos = mergedLast
        )
        db.roleDao().update(CharacterRoleEntity.fromDomain(target.bookId, updatedTarget))
        db.roleDao().deleteById(sourceRoleId)
        refreshBookCounters(target.bookId)
        onBookRolesChanged?.invoke(target.bookId)
    }

    /**
     * 手动向已识别的书籍角色表新增一个角色：
     * - 若手选了音色，直接绑定并锁定；
     * - 若选自动配音，仅对新角色做顺延不冲突分配，绝不打乱已有角色的音色与锁定状态。
     */
    suspend fun addManualRole(
        bookId: Long,
        name: String,
        aliases: List<String> = emptyList(),
        gender: Gender = Gender.UNKNOWN,
        ageGroup: AgeGroup = AgeGroup.YOUNG,
        selectedVoice: VoiceProfile? = null,
        autoAssignVoice: Boolean = true
    ): Result<RoleItem> = withContext(Dispatchers.IO) {
        runCatching {
            val book = db.bookDao().getById(bookId)
                ?: throw IllegalArgumentException("未找到对应书籍工程")
            val cleanName = name.trim()
            require(cleanName.isNotEmpty()) { "角色名称不能为空" }
            val cleanAliases = aliases.map { it.trim() }
                .filter { it.isNotEmpty() && it != cleanName }
                .distinct()

            val existingRoles = db.roleDao().getByBook(bookId).map { it.toDomain() }
            val duplicate = existingRoles.firstOrNull { r ->
                r.name.equals(cleanName, ignoreCase = true) ||
                    r.aliases.any { it.equals(cleanName, ignoreCase = true) }
            }
            if (duplicate != null) {
                val hint = if (duplicate.isHidden) "（位于「已屏蔽」标签页，可直接恢复显示）" else ""
                throw IllegalStateException("角色「$cleanName」已存在于「${duplicate.name}」$hint")
            }

            // 用户显式手动新增该角色，若此前在全局黑名单中则自动移出
            runCatching { db.blacklistDao().delete(cleanName) }

            val baseCount = maxOf(book.minSpeakThreshold, 1)
            val newRole = RoleItem(
                bookId = bookId,
                name = cleanName,
                aliases = cleanAliases,
                dialogueCount = baseCount,
                totalCount = baseCount,
                gender = gender,
                ageGroup = ageGroup,
                speakerId = selectedVoice?.id,
                speakerName = selectedVoice?.speakerName,
                isLocked = selectedVoice != null,
                isHidden = false,
                isDynamic = false
            )

            val savedRole = if (selectedVoice != null || !autoAssignVoice) {
                val newId = db.roleDao().insertSingle(CharacterRoleEntity.fromDomain(bookId, newRole))
                newRole.copy(id = newId)
            } else {
                // 临时锁定所有已有音色的旧角色，仅为新角色顺延分配最合适的不冲突音色
                val protectedOld = existingRoles.map { old ->
                    old.copy(isLocked = old.isLocked || !old.speakerId.isNullOrBlank())
                }
                val settings = settingsStore.settings.value
                val assignRes = runAssignmentInternal(
                    roles = protectedOld + newRole,
                    options = buildOptionsForBook(book, settings)
                )
                val assignedNew = assignRes.roles.firstOrNull { it.name == cleanName } ?: newRole
                val newId = db.roleDao().insertSingle(
                    CharacterRoleEntity.fromDomain(bookId, assignedNew.copy(isLocked = false))
                )
                assignedNew.copy(id = newId, isLocked = false)
            }

            refreshBookCounters(bookId)
            onBookRolesChanged?.invoke(bookId)
            savedRole
        }
    }

    /**
     * 批量手动新增多个角色（供多行文本粘贴新增及外部预标注脚本表外角色一键补录复用）。
     * 自动去重并按池顺延分配音色，绝不改动已有角色的配音与锁定状态。
     */
    suspend fun batchAddManualRoles(
        bookId: Long,
        drafts: List<ManualRoleDraft>,
        autoAssignVoice: Boolean = true
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val book = db.bookDao().getById(bookId)
                ?: throw IllegalArgumentException("未找到对应书籍工程")
            val existingRoles = db.roleDao().getByBook(bookId).map { it.toDomain() }
            val takenNames = HashSet<String>(existingRoles.size * 2)
            existingRoles.forEach { r ->
                takenNames.add(r.name.lowercase())
                r.aliases.forEach { a -> takenNames.add(a.lowercase()) }
            }

            val baseCount = maxOf(book.minSpeakThreshold, 1)
            val toCreate = ArrayList<RoleItem>()
            for (draft in drafts) {
                val cleanName = draft.name.trim()
                if (cleanName.isEmpty() || cleanName.lowercase() in takenNames) continue
                takenNames.add(cleanName.lowercase())
                val cleanAliases = draft.aliases.map { it.trim() }
                    .filter { it.isNotEmpty() && it != cleanName && it.lowercase() !in takenNames }
                    .distinct()
                cleanAliases.forEach { takenNames.add(it.lowercase()) }
                runCatching { db.blacklistDao().delete(cleanName) }

                val inferredGender = if (draft.gender != Gender.UNKNOWN) draft.gender else inferSimpleGenderFromName(cleanName)
                val count = maxOf(baseCount, draft.dialogueCountHint)
                toCreate.add(
                    RoleItem(
                        bookId = bookId,
                        name = cleanName,
                        aliases = cleanAliases,
                        dialogueCount = count,
                        totalCount = count,
                        gender = inferredGender,
                        ageGroup = draft.ageGroup,
                        isLocked = false,
                        isHidden = false,
                        isDynamic = false
                    )
                )
            }
            if (toCreate.isEmpty()) return@runCatching 0

            val readyToInsert = if (autoAssignVoice) {
                val protectedOld = existingRoles.map { old ->
                    old.copy(isLocked = old.isLocked || !old.speakerId.isNullOrBlank())
                }
                val settings = settingsStore.settings.value
                val assignRes = runAssignmentInternal(
                    roles = protectedOld + toCreate,
                    options = buildOptionsForBook(book, settings)
                )
                val createdNames = toCreate.mapTo(HashSet()) { it.name }
                assignRes.roles.filter { it.name in createdNames }
            } else {
                toCreate
            }

            db.roleDao().insertAll(readyToInsert.map { CharacterRoleEntity.fromDomain(bookId, it) })
            refreshBookCounters(bookId)
            onBookRolesChanged?.invoke(bookId)
            readyToInsert.size
        }
    }

    /**
     * 编辑单条角色的标准名、别名列表、性别与年龄段。
     */
    suspend fun editRoleDetails(
        roleId: Long,
        newName: String,
        newAliases: List<String>,
        gender: Gender,
        ageGroup: AgeGroup
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val entity = db.roleDao().getById(roleId)
                ?: throw IllegalArgumentException("未找到该角色")
            val cleanName = newName.trim()
            require(cleanName.isNotEmpty()) { "角色标准名不能为空" }
            val cleanAliases = newAliases.map { it.trim() }
                .filter { it.isNotEmpty() && it != cleanName }
                .distinct()

            val siblings = db.roleDao().getByBook(entity.bookId).filter { it.id != roleId }
            val conflict = siblings.firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
            if (conflict != null) {
                throw IllegalStateException("已存在同名角色「${conflict.name}」，如需合并请使用合并功能")
            }

            val profileChanged = entity.gender != gender.name || entity.ageGroup != ageGroup.name
            val updated = entity.copy(
                name = cleanName,
                aliasesJson = json.encodeToString(cleanAliases),
                gender = gender.name,
                ageGroup = ageGroup.name
            )
            db.roleDao().update(updated)
            if (profileChanged && !entity.isLocked && !entity.isHidden) {
                reassignBook(entity.bookId)
            } else {
                refreshBookCounters(entity.bookId)
                onBookRolesChanged?.invoke(entity.bookId)
            }
            Unit
        }
    }

    /**
     * 物理彻底删除单个角色，可选同时将该角色名加入全局非人名黑名单防追更复出。
     */
    suspend fun deleteRole(
        roleId: Long,
        addToBlacklist: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val entity = db.roleDao().getById(roleId)
                ?: throw IllegalArgumentException("未找到该角色")
            if (addToBlacklist && entity.name.isNotBlank()) {
                db.blacklistDao().insert(BlacklistWordEntity(entity.name.trim()))
            }
            db.roleDao().deleteById(roleId)
            refreshBookCounters(entity.bookId)
            onBookRolesChanged?.invoke(entity.bookId)
            entity.name
        }
    }

    /**
     * 批量彻底删除多个角色（可选同时拉黑）。
     */
    suspend fun batchDeleteRoles(
        bookId: Long,
        roleIds: Set<Long>,
        addToBlacklist: Boolean = false
    ): Int = withContext(Dispatchers.IO) {
        if (roleIds.isEmpty()) return@withContext 0
        val all = db.roleDao().getByBook(bookId)
        val targets = all.filter { it.id in roleIds }
        if (targets.isEmpty()) return@withContext 0
        for (entity in targets) {
            if (addToBlacklist && entity.name.isNotBlank()) {
                db.blacklistDao().insert(BlacklistWordEntity(entity.name.trim()))
            }
            db.roleDao().deleteById(entity.id)
        }
        refreshBookCounters(bookId)
        onBookRolesChanged?.invoke(bookId)
        targets.size
    }

    /**
     * 批量屏蔽或恢复显示多个角色。
     */
    suspend fun batchSetRolesHidden(
        bookId: Long,
        roleIds: Set<Long>,
        hidden: Boolean
    ): Int = withContext(Dispatchers.IO) {
        if (roleIds.isEmpty()) return@withContext 0
        val all = db.roleDao().getByBook(bookId)
        val targets = all.filter { it.id in roleIds && it.isHidden != hidden }
        if (targets.isEmpty()) return@withContext 0
        for (entity in targets) {
            db.roleDao().update(
                entity.copy(
                    isHidden = hidden,
                    speakerId = if (hidden) null else entity.speakerId,
                    speakerName = if (hidden) null else entity.speakerName
                )
            )
        }
        refreshBookCounters(bookId)
        onBookRolesChanged?.invoke(bookId)
        targets.size
    }

    /**
     * 确保阅读书源在本地书库存在对应书籍工程：
     * 当用户直接从阅读书架导出资源而尚未扫描角色时，静默建立关联档案，方便后续外部 AI 标完脚本一键导回并补录角色。
     */
    suspend fun ensureLegadoBookProject(
        legadoBook: LegadoBookInfo,
        exportedChaptersCount: Int = 0
    ): BookProjectEntity = withContext(Dispatchers.IO) {
        val existing = db.bookDao().getByLegadoUrl(legadoBook.bookUrl)
            ?: com.multitts.assigner.proxy.ProxyBridgeSync.findMatchingBook(legadoBook.name, db.bookDao().getAll())
        val resolvedCover = legadoBook.resolvedCoverUrl()
        val resolvedAuthor = legadoBook.author.trim()
        if (existing != null) {
            val needMetaUpdate = existing.legadoBookUrl.isBlank() ||
                (existing.author.isBlank() && resolvedAuthor.isNotBlank()) ||
                (existing.coverUrl.isBlank() && resolvedCover.isNotBlank()) ||
                (legadoBook.totalChapterNum > existing.totalChapters)
            if (needMetaUpdate) {
                val linked = existing.copy(
                    legadoBookUrl = existing.legadoBookUrl.ifBlank { legadoBook.bookUrl },
                    author = existing.author.ifBlank { resolvedAuthor },
                    coverUrl = existing.coverUrl.ifBlank { resolvedCover },
                    totalChapters = maxOf(existing.totalChapters, legadoBook.totalChapterNum),
                    updatedAt = System.currentTimeMillis()
                )
                db.bookDao().update(linked)
                return@withContext linked
            }
            return@withContext existing
        }
        val settings = settingsStore.settings.value
        val now = System.currentTimeMillis()
        val formatLabel = if (legadoBook.isLocal) "阅读本地" else "阅读网文"
        val created = BookProjectEntity(
            title = legadoBook.name.trim().ifEmpty { "未命名小说" },
            fileName = "Legado·${legadoBook.name}",
            format = formatLabel,
            totalChars = 0L,
            sortMetric = settings.defaultSortMetric.name,
            minSpeakThreshold = settings.defaultMinSpeakThreshold,
            exclusiveHeroCount = settings.defaultExclusiveHeroCount,
            includeGenericRoles = settings.defaultIncludeGenericRoles,
            roleCount = 0,
            assignedCount = 0,
            createdAt = now,
            updatedAt = now,
            legadoBookUrl = legadoBook.bookUrl,
            legadoLastChapterIndex = legadoBook.durChapterIndex.coerceAtLeast(-1),
            legadoScannedChapters = exportedChaptersCount,
            author = resolvedAuthor,
            totalChapters = legadoBook.totalChapterNum.coerceAtLeast(0),
            scannedChapters = exportedChaptersCount,
            coverUrl = resolvedCover
        )
        val id = db.bookDao().insert(created)
        val saved = created.copy(id = id)
        onBookRolesChanged?.invoke(id)
        saved
    }

    /**
     * 根据书名匹配已有书库工程，若不存在则自动新建一个工程（供书库页直接导入外部预标注剧本使用）。
     */
    suspend fun ensureBookProjectByTitle(
        rawTitle: String,
        sourceFormat: String = "外部剧本"
    ): BookProjectEntity = withContext(Dispatchers.IO) {
        val cleanTitle = com.multitts.assigner.proxy.attribution.BookScriptStore.normalizeBookKey(rawTitle)
            .ifBlank { "未命名小说" }
        val existing = com.multitts.assigner.proxy.ProxyBridgeSync.findMatchingBook(cleanTitle, db.bookDao().getAll())
        if (existing != null) return@withContext existing
        val settings = settingsStore.settings.value
        val now = System.currentTimeMillis()
        val created = BookProjectEntity(
            title = cleanTitle,
            fileName = "${cleanTitle}-script",
            format = sourceFormat,
            totalChars = 0L,
            sortMetric = settings.defaultSortMetric.name,
            minSpeakThreshold = settings.defaultMinSpeakThreshold,
            exclusiveHeroCount = settings.defaultExclusiveHeroCount,
            includeGenericRoles = settings.defaultIncludeGenericRoles,
            roleCount = 0,
            assignedCount = 0,
            createdAt = now,
            updatedAt = now
        )
        val id = db.bookDao().insert(created)
        val saved = created.copy(id = id)
        onBookRolesChanged?.invoke(id)
        saved
    }

    /**
     * 对比外部导入预标注剧本中的说话人列表，找出当前书籍角色表中尚未收录的表外角色。
     */
    suspend fun findMissingRolesFromScript(
        bookId: Long,
        speakerCounts: Map<String, Int>
    ): List<ScriptMissingRole> = withContext(Dispatchers.IO) {
        if (speakerCounts.isEmpty()) return@withContext emptyList()
        val existing = db.roleDao().getByBook(bookId).map { it.toDomain() }
        val knownNames = HashSet<String>(existing.size * 2)
        existing.forEach { r ->
            knownNames.add(r.name.trim().lowercase())
            r.aliases.forEach { a -> knownNames.add(a.trim().lowercase()) }
        }
        speakerCounts.entries
            .mapNotNull { (rawName, cnt) ->
                val clean = rawName.trim()
                if (clean.isEmpty() || clean.startsWith("__") || clean in GENERIC_AND_RESERVED_SPEAKERS) {
                    null
                } else if (clean.lowercase() in knownNames) {
                    null
                } else {
                    ScriptMissingRole(name = clean, count = cnt)
                }
            }
            .sortedByDescending { it.count }
    }

    /**
     * 构建当前书籍（或根据阅读书源 URL 匹配的本地书库）用于导出 roles.yaml 的角色与通用路人桶。
     */
    suspend fun buildRolesForExport(
        bookId: Long? = null,
        legadoBookUrl: String? = null,
        bookTitleHint: String? = null
    ): Pair<List<RoleItem>, List<RoleItem>> = withContext(Dispatchers.IO) {
        val book = when {
            bookId != null -> db.bookDao().getById(bookId)
            !legadoBookUrl.isNullOrBlank() -> db.bookDao().getByLegadoUrl(legadoBookUrl)
            else -> null
        } ?: bookTitleHint?.takeIf { it.isNotBlank() }?.let { hint ->
            com.multitts.assigner.proxy.ProxyBridgeSync.findMatchingBook(hint, db.bookDao().getAll())
        } ?: return@withContext (emptyList<RoleItem>() to emptyList())

        val roles = db.roleDao().getByBook(book.id).map { it.toDomain() }
        val genericRoles = if (book.includeGenericRoles) {
            val settings = settingsStore.settings.value
            val voiceEntities = db.voiceDao().getAll()
            val profiles = onlineEngineConfigStore.applyOnlineFlags(voiceEntities.map { it.toProfile() })
            val prefs = voiceEntities.associate { it.id to it.toPreference() }
            val options = buildOptionsForBook(book, settings)
            val assignedSorted = roles
                .filter { !it.isHidden && !it.speakerId.isNullOrBlank() }
                .sortedByDescending {
                    if (options.sortMetric == SortMetric.DIALOGUE_COUNT) it.dialogueCount else it.totalCount
                }
            val heroIds = assignedSorted.take(options.exclusiveHeroCount).mapNotNull { it.speakerId }.toSet()
            VoiceAssigner.buildGenericRoles(book.title, profiles, prefs, options, heroIds)
        } else {
            emptyList()
        }
        roles to genericRoles
    }

    private fun inferSimpleGenderFromName(name: String): Gender {
        val femaleHints = listOf("姐", "妹", "姨", "娘", "婆", "奶", "姑", "嫂", "女", "姬", "妃", "后", "妈", "母")
        val maleHints = listOf("哥", "弟", "叔", "伯", "爷", "爹", "父", "男", "公", "兄", "老总", "大叔")
        return when {
            femaleHints.any { name.endsWith(it) } -> Gender.FEMALE
            maleHints.any { name.endsWith(it) } -> Gender.MALE
            else -> Gender.UNKNOWN
        }
    }

    companion object {
        private val GENERIC_AND_RESERVED_SPEAKERS = setOf(
            "旁白", "系统", "主角", "路人",
            "青年男", "中年男", "老年男", "老爷爷", "少年", "男童",
            "青年女", "中年女", "老年女", "老奶奶", "老太太", "女童"
        )
    }

    /**
     * 检测本机是否已真实安装端侧小模型（GGUF 文件有效存在）。
     */
    fun hasInstalledLocalSmallModel(): Boolean {
        val proxySettings = proxySettingsProvider?.invoke() ?: ProxySettings()
        return modelLifecycleManager.hasInstalledLocalLlm(proxySettings)
    }

    /**
     * 刷新阅读书架后，静默为本地书库中已关联的书籍补全作者、总章数与封面地址。
     */
    suspend fun syncLegadoMetadataForLinkedBooks(legadoBooks: List<LegadoBookInfo>) = withContext(Dispatchers.IO) {
        if (legadoBooks.isEmpty()) return@withContext
        val localBooks = db.bookDao().getAll()
        if (localBooks.isEmpty()) return@withContext
        val byUrl = legadoBooks.associateBy { it.bookUrl }
        val byNormTitle = legadoBooks.associateBy {
            com.multitts.assigner.proxy.ProxyBridgeSync.normalizeBookTitle(it.name)
        }
        for (local in localBooks) {
            val matched = local.legadoBookUrl.takeIf { it.isNotBlank() }?.let { byUrl[it] }
                ?: byNormTitle[com.multitts.assigner.proxy.ProxyBridgeSync.normalizeBookTitle(local.title)]
                ?: continue
            val newAuthor = local.author.ifBlank { matched.author.trim() }
            val newCover = matched.resolvedCoverUrl().ifBlank { local.coverUrl }
            val newTotalChapters = maxOf(local.totalChapters, matched.totalChapterNum)
            if (newAuthor != local.author ||
                newCover != local.coverUrl ||
                newTotalChapters != local.totalChapters
            ) {
                db.bookDao().update(
                    local.copy(
                        author = newAuthor,
                        coverUrl = newCover,
                        totalChapters = newTotalChapters
                    )
                )
            }
        }
    }

    /**
     * 更新书籍基本信息（书名与作者）。
     */
    suspend fun updateBookMetadata(
        bookId: Long,
        title: String?,
        author: String?
    ) = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: return@withContext
        val updated = book.copy(
            title = title?.trim()?.ifEmpty { book.title } ?: book.title,
            author = author?.trim() ?: book.author,
            updatedAt = System.currentTimeMillis()
        )
        db.bookDao().update(updated)
        onBookRolesChanged?.invoke(bookId)
    }

    /**
     * 从相册/文件选择器导入并保存自定义书籍封面。
     */
    suspend fun updateBookCustomCover(bookId: Long, imageUri: Uri): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val book = db.bookDao().getById(bookId)
                ?: throw IllegalArgumentException("未找到对应书籍")
            val savedPath = com.multitts.assigner.engine.BookCoverStore.importBookCoverFromUri(
                context = context,
                bookId = bookId,
                uri = imageUri
            ) ?: throw IllegalStateException("无法读取所选图片，请更换常见 JPG/PNG/WEBP 图片")
            if (book.localCoverPath.isNotBlank() && book.localCoverPath != savedPath) {
                com.multitts.assigner.engine.BookCoverStore.deleteLocalCover(book.localCoverPath)
            }
            db.bookDao().update(
                book.copy(
                    localCoverPath = savedPath,
                    updatedAt = System.currentTimeMillis()
                )
            )
            savedPath
        }
    }

    /**
     * 清除本地自定义封面，恢复使用书源封面或默认文字封面。
     */
    suspend fun clearBookCustomCover(bookId: Long) = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: return@withContext
        if (book.localCoverPath.isNotBlank()) {
            com.multitts.assigner.engine.BookCoverStore.deleteLocalCover(book.localCoverPath)
            db.bookDao().update(
                book.copy(
                    localCoverPath = "",
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun deleteBook(bookId: Long) = withContext(Dispatchers.IO) {
        val existing = db.bookDao().getById(bookId)
        val oldTitle = existing?.title
        if (existing != null && existing.localCoverPath.isNotBlank()) {
            com.multitts.assigner.engine.BookCoverStore.deleteLocalCover(existing.localCoverPath)
        }
        db.bookDao().deleteById(bookId)
        if (!oldTitle.isNullOrBlank()) {
            onBookDeleted?.invoke(oldTitle)
        }
    }

    suspend fun updateBookSourceUri(bookId: Long, sourceUri: String) = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: return@withContext
        var nextAuthor = book.author
        var nextCoverPath = book.localCoverPath
        runCatching {
            val uri = Uri.parse(sourceUri)
            val displayName = resolveDisplayName(uri).ifBlank { book.fileName }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val meta = TextExtractor.extractMetadataOnly(displayName, stream)
                if (nextAuthor.isBlank() && meta.author.isNotBlank()) {
                    nextAuthor = meta.author
                }
                if (nextCoverPath.isBlank() && meta.coverBytes != null && meta.coverBytes.isNotEmpty()) {
                    val saved = com.multitts.assigner.engine.BookCoverStore.saveBookCoverBytes(
                        context, bookId, meta.coverBytes
                    )
                    if (!saved.isNullOrBlank()) {
                        nextCoverPath = saved
                    }
                }
            }
        }
        db.bookDao().update(
            book.copy(
                sourceUri = sourceUri,
                author = nextAuthor,
                localCoverPath = nextCoverPath,
                updatedAt = System.currentTimeMillis()
            )
        )
        clearBookParagraphCache(bookId)
    }

    private val streamingChapterBuffers = ConcurrentHashMap<Long, ConcurrentHashMap<Int, CachedChapterContent>>()

    private fun getBookChapterCacheFile(bookId: Long): File =
        File(File(context.filesDir, "book_chapter_cache"), "book_${bookId}.chcache")

    internal fun clearBookParagraphCache(bookId: Long) {
        runCatching { File(context.cacheDir, "preload_book_${bookId}.txt").delete() }
        runCatching { getBookChapterCacheFile(bookId).delete() }
        streamingChapterBuffers.remove(bookId)
    }

    data class RoleChapterScanUpdate(
        val hits: List<RoleChapterHit>,
        val scannedChapters: Int,
        val totalChapters: Int,
        val isScanning: Boolean,
        val isIncompleteCache: Boolean = false,
        val statusHint: String = ""
    )

    private fun ensureLocalParagraphFile(book: BookProjectEntity): File {
        val cachedParagraphFile = File(context.cacheDir, "preload_book_${book.id}.txt")
        if (cachedParagraphFile.exists() && cachedParagraphFile.length() > 0L) {
            return cachedParagraphFile
        }
        val uriStr = book.sourceUri.trim()
        if (!uriStr.lowercase().startsWith("content://")) {
            throw BookSourceUnavailableException("该本地书籍尚未关联有效原文权限（仅支持系统文件选择器关联），请重新选择原书 TXT/EPUB")
        }
        val parsedUri = Uri.parse(uriStr)
        if (!parsedUri.scheme.equals("content", ignoreCase = true)) {
            throw BookSourceUnavailableException("不支持的原书文件协议，请通过系统文件选择器重新关联")
        }
        val tmpOut = File(context.cacheDir, "preload_book_${book.id}.tmp")
        var count = 0
        val ok = runCatching {
            context.contentResolver.openInputStream(parsedUri)?.use { stream ->
                tmpOut.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    TextExtractor.extract(book.fileName, stream) { para ->
                        writer.write(para)
                        writer.newLine()
                        count++
                    }
                }
                true
            } ?: false
        }.getOrDefault(false)
        if (!ok || count == 0 || !tmpOut.exists() || tmpOut.length() <= 0L) {
            tmpOut.delete()
            throw BookSourceUnavailableException("原书文件权限已失效或文件已被移动，请重新关联本地 TXT/EPUB")
        }
        if (cachedParagraphFile.exists()) cachedParagraphFile.delete()
        tmpOut.renameTo(cachedParagraphFile)
        return cachedParagraphFile
    }

    /**
     * 全文扫描指定角色（含别名）在所有章节的出现情况：
     *   - 本地书（或已关联本地 TXT/EPUB 原书的书）：单趟流式扫描秒出全书所有命中章节；
     *   - Legado 阅读联动书：优先秒读本地持久化章节缓存；若有未缓存章节则自动流式直连阅读补扫、
     *     实时回调命中结果并分批落盘缓存（支持随时停止与断点续传，首次全书扫完后本书所有角色秒开）。
     */
    suspend fun scanRoleAllChapterHits(
        bookId: Long,
        roleName: String,
        aliases: List<String> = emptyList(),
        fetchMissingFromLegado: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onUpdate: (RoleChapterScanUpdate) -> Unit
    ): Result<RoleChapterScanUpdate> = withContext(Dispatchers.IO) {
        runCatching {
            val book = db.bookDao().getById(bookId)
                ?: throw BookSourceUnavailableException("未找到对应书籍工程")
            val isLegadoBook = book.legadoBookUrl.isNotBlank()
            val hasLinkedLocalFile = book.sourceUri.trim().lowercase().startsWith("content://")
            val sortedTerms = BookChapterLocator.normalizeSearchTerms(roleName, aliases)

            // 1. 本地书或已显式关联本地 TXT/EPUB 原书：直接秒扫全文
            if (!isLegadoBook || hasLinkedLocalFile) {
                val paraFile = ensureLocalParagraphFile(book)
                val fileIndex = BookChapterLocator.indexParagraphFile(paraFile)
                val hits = fileIndex.scanAllRoleChapterHits(roleName, aliases)
                val finalState = RoleChapterScanUpdate(
                    hits = hits,
                    scannedChapters = fileIndex.chapters.size,
                    totalChapters = fileIndex.chapters.size,
                    isScanning = false,
                    isIncompleteCache = false,
                    statusHint = "已检索本地全文 ${fileIndex.chapters.size} 章"
                )
                onUpdate(finalState)
                return@runCatching finalState
            }

            // 2. Legado 阅读联动书：先秒读本地持久章节缓存
            val cacheFile = getBookChapterCacheFile(bookId)
            val cachedIndices = BookChapterCacheStore.readCachedIndices(cacheFile)
            val hitMap = LinkedHashMap<Int, RoleChapterHit>()
            if (cachedIndices.isNotEmpty()) {
                val cachedHits = BookChapterCacheStore.scanRoleChapterHits(cacheFile, roleName, aliases)
                cachedHits.forEach { hitMap[it.chapterIndex] = it }
            }

            val appSettings = settingsStore.settings.value
            val legadoCfg = LegadoConfig(
                mode = appSettings.legadoMode,
                customPackage = appSettings.legadoCustomPackage,
                httpBaseUrl = appSettings.legadoHttpBaseUrl
            )
            val chaptersRes = LegadoClient.fetchChapterList(context, legadoCfg, book.legadoBookUrl, null)
            val allChapters = chaptersRes.getOrElse { emptyList() }.filter { !it.isVolume }

            // 若当前无法连接阅读但已有本地缓存，直接展示本地缓存结果
            if (allChapters.isEmpty()) {
                if (cachedIndices.isNotEmpty()) {
                    val cachedState = RoleChapterScanUpdate(
                        hits = hitMap.values.sortedBy { it.chapterIndex },
                        scannedChapters = cachedIndices.size,
                        totalChapters = cachedIndices.size,
                        isScanning = false,
                        isIncompleteCache = false,
                        statusHint = "已从本地缓存检索 ${cachedIndices.size} 章（阅读暂未连接）"
                    )
                    onUpdate(cachedState)
                    return@runCatching cachedState
                }
                throw BookSourceUnavailableException("无法从阅读获取《${book.title}》目录，请确认阅读软件书架中仍有该书，或关联本地 TXT/EPUB 原书")
            }

            val missingChapters = allChapters.filter { it.index !in cachedIndices }
            val totalCount = allChapters.size
            val alreadyCachedCount = totalCount - missingChapters.size

            // 缓存已覆盖全书或无需拉取缺失章：秒开返回
            if (missingChapters.isEmpty() || !fetchMissingFromLegado) {
                val state = RoleChapterScanUpdate(
                    hits = hitMap.values.sortedBy { it.chapterIndex },
                    scannedChapters = alreadyCachedCount,
                    totalChapters = totalCount,
                    isScanning = false,
                    isIncompleteCache = missingChapters.isNotEmpty(),
                    statusHint = if (missingChapters.isEmpty()) {
                        "已从本地缓存秒速检索全书 $totalCount 章"
                    } else {
                        "已检索本地缓存 $alreadyCachedCount / $totalCount 章"
                    }
                )
                onUpdate(state)
                return@runCatching state
            }

            // 先立刻把已缓存命中的章节推给界面，再流式补扫剩余章节
            onUpdate(
                RoleChapterScanUpdate(
                    hits = hitMap.values.sortedBy { it.chapterIndex },
                    scannedChapters = alreadyCachedCount,
                    totalChapters = totalCount,
                    isScanning = true,
                    isIncompleteCache = true,
                    statusHint = "正在直连阅读补扫全文并建缓存（首次建完后全书角色均秒开）"
                )
            )

            val bookMemBuffer = streamingChapterBuffers.computeIfAbsent(bookId) { ConcurrentHashMap() }
            val pendingFlush = LinkedHashMap<Int, CachedChapterContent>(64)
            var processed = alreadyCachedCount
            var newlyFetched = 0
            var skipped = 0
            var lastEmitMs = 0L

            try {
                for (ch in missingChapters) {
                    if (isCancelled()) break
                    val startMs = System.currentTimeMillis()
                    val contentRes = LegadoClient.fetchChapterContent(
                        context = context,
                        config = legadoCfg,
                        bookUrl = book.legadoBookUrl,
                        chapterIndex = ch.index,
                        resolvedAuthority = null
                    )
                    val elapsedMs = System.currentTimeMillis() - startMs
                    var matchedNow = false
                    if (contentRes.isSuccess) {
                        val paras = LegadoClient.splitContentToParagraphs(contentRes.getOrThrow())
                        if (paras.isNotEmpty()) {
                            val cached = CachedChapterContent(ch.index, ch.title, paras)
                            bookMemBuffer[ch.index] = cached
                            pendingFlush[ch.index] = cached
                            newlyFetched++
                            val hit = BookChapterLocator.buildChapterHitFromParagraphs(
                                chapterIndex = ch.index,
                                chapterNumber = ch.index + 1,
                                chapterTitle = ch.title,
                                paragraphs = paras,
                                sortedTerms = sortedTerms
                            )
                            if (hit != null) {
                                hitMap[hit.chapterIndex] = hit
                                matchedNow = true
                            }
                        } else {
                            skipped++
                        }
                    } else {
                        skipped++
                    }
                    processed++

                    // 每累积 60 章落盘保存一次，防中途退出丢失进度且控内存
                    if (pendingFlush.size >= 60) {
                        runCatching { BookChapterCacheStore.mergeAndSaveChapters(cacheFile, pendingFlush) }
                        pendingFlush.clear()
                    }

                    val nowMs = System.currentTimeMillis()
                    if (matchedNow || processed == totalCount || nowMs - lastEmitMs >= 180L) {
                        lastEmitMs = nowMs
                        onUpdate(
                            RoleChapterScanUpdate(
                                hits = hitMap.values.sortedBy { it.chapterIndex },
                                scannedChapters = processed,
                                totalChapters = totalCount,
                                isScanning = true,
                                isIncompleteCache = processed < totalCount,
                                statusHint = "正在检索 ${ch.title}（$processed/$totalCount 章）"
                            )
                        )
                    }

                    // 仅对网络慢拉章节轻歇，阅读本地/已缓存章节全速检索
                    if (elapsedMs >= 45L && !isCancelled()) {
                        delay(15)
                    }
                }
            } finally {
                if (pendingFlush.isNotEmpty()) {
                    runCatching { BookChapterCacheStore.mergeAndSaveChapters(cacheFile, pendingFlush) }
                    pendingFlush.clear()
                }
                streamingChapterBuffers.remove(bookId)
            }

            val stoppedEarly = isCancelled() && processed < totalCount
            val finalState = RoleChapterScanUpdate(
                hits = hitMap.values.sortedBy { it.chapterIndex },
                scannedChapters = processed,
                totalChapters = totalCount,
                isScanning = false,
                isIncompleteCache = stoppedEarly,
                statusHint = when {
                    stoppedEarly -> "已暂停（已缓存 $processed / $totalCount 章，可随时继续补扫剩余章节）"
                    skipped > 0 -> "全文检索完成（$totalCount 章，跳过 $skipped 章无正文，已写入本地缓存）"
                    else -> "全文 $totalCount 章已检索并写入本地缓存，下次秒开"
                }
            )
            onUpdate(finalState)
            finalState
        }
    }

    /**
     * 按需加载单章的逐处出现片段（每处独立卡片 + 前后各 2 段上下文）与整章完整正文。
     */
    suspend fun loadRoleSingleChapterOccurrences(
        bookId: Long,
        chapterIndex: Int,
        chapterNumber: Int,
        chapterTitle: String,
        roleName: String,
        aliases: List<String> = emptyList()
    ): Result<ChapterOccurrenceDetail> = withContext(Dispatchers.IO) {
        runCatching {
            val book = db.bookDao().getById(bookId)
                ?: throw BookSourceUnavailableException("未找到对应书籍工程")
            val isLegadoBook = book.legadoBookUrl.isNotBlank()
            val hasLinkedLocalFile = book.sourceUri.trim().lowercase().startsWith("content://")

            if (!isLegadoBook || hasLinkedLocalFile) {
                val paraFile = ensureLocalParagraphFile(book)
                val fileIndex = BookChapterLocator.indexParagraphFile(paraFile)
                return@runCatching fileIndex.readChapterOccurrences(
                    chapterIndex = chapterIndex,
                    roleName = roleName,
                    aliases = aliases,
                    contextRadius = 2
                ) ?: throw BookSourceUnavailableException("未能读取第 $chapterNumber 章正文")
            }

            // Legado 书：优先读流式内存缓冲 → 本地持久缓存 → 直连阅读拉取单章兜底
            val fromMem = streamingChapterBuffers[bookId]?.get(chapterIndex)
            val cacheFile = getBookChapterCacheFile(bookId)
            val cached = fromMem ?: BookChapterCacheStore.readSingleChapter(cacheFile, chapterIndex)
            if (cached != null && cached.paragraphs.isNotEmpty()) {
                return@runCatching BookChapterLocator.extractChapterOccurrences(
                    chapterIndex = chapterIndex,
                    chapterNumber = chapterNumber,
                    chapterTitle = cached.title.ifBlank { chapterTitle },
                    paragraphs = cached.paragraphs,
                    roleName = roleName,
                    aliases = aliases,
                    contextRadius = 2
                )
            }

            val appSettings = settingsStore.settings.value
            val legadoCfg = LegadoConfig(
                mode = appSettings.legadoMode,
                customPackage = appSettings.legadoCustomPackage,
                httpBaseUrl = appSettings.legadoHttpBaseUrl
            )
            val content = LegadoClient.fetchChapterContent(
                context = context,
                config = legadoCfg,
                bookUrl = book.legadoBookUrl,
                chapterIndex = chapterIndex,
                resolvedAuthority = null
            ).getOrElse {
                throw BookSourceUnavailableException("未能从阅读拉取第 $chapterNumber 章正文：${it.message}")
            }
            val paras = LegadoClient.splitContentToParagraphs(content)
            if (paras.isEmpty()) {
                throw BookSourceUnavailableException("第 $chapterNumber 章暂无正文内容")
            }
            runCatching {
                BookChapterCacheStore.mergeAndSaveChapters(
                    cacheFile,
                    mapOf(chapterIndex to CachedChapterContent(chapterIndex, chapterTitle, paras))
                )
            }
            BookChapterLocator.extractChapterOccurrences(
                chapterIndex = chapterIndex,
                chapterNumber = chapterNumber,
                chapterTitle = chapterTitle,
                paragraphs = paras,
                roleName = roleName,
                aliases = aliases,
                contextRadius = 2
            )
        }
    }

    /** 检查本地书籍的原文件 URI 是否仍具有可读取权限（严禁读取 file:// 私有路径，阅读来源返回 true）。 */
    fun isLocalBookSourceReadable(book: BookProjectEntity): Boolean {
        if (book.legadoBookUrl.isNotBlank() || book.format.startsWith("阅读")) return true
        val uriStr = book.sourceUri.trim()
        if (!uriStr.lowercase().startsWith("content://")) return false
        return runCatching {
            val uri = Uri.parse(uriStr)
            if (!uri.scheme.equals("content", ignoreCase = true)) return false
            context.contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)
    }

    /** 加载指定角色在原书中的所在章节正文与聚焦片段，供角色卡片「查看原文章节」弹窗使用。 */
    suspend fun loadRoleChapterPreview(
        bookId: Long,
        roleName: String,
        firstPos: Long,
        lastPos: Long,
        aliases: List<String> = emptyList()
    ): Result<LocatedChapter> = withContext(Dispatchers.IO) {
        runCatching {
            val book = db.bookDao().getById(bookId)
                ?: throw BookSourceUnavailableException("未找到对应书籍工程")
            val isLegadoBook = book.legadoBookUrl.isNotBlank()

            if (!isLegadoBook) {
                val cachedParagraphFile = File(context.cacheDir, "preload_book_${book.id}.txt")
                if (!cachedParagraphFile.exists() || cachedParagraphFile.length() <= 0L) {
                    val uriStr = book.sourceUri.trim()
                    if (!uriStr.lowercase().startsWith("content://")) {
                        throw BookSourceUnavailableException("该本地书籍尚未关联有效原文权限（仅支持系统文件选择器关联），请重新选择原书 TXT/EPUB")
                    }
                    val parsedUri = Uri.parse(uriStr)
                    if (!parsedUri.scheme.equals("content", ignoreCase = true)) {
                        throw BookSourceUnavailableException("不支持的原书文件协议，请通过系统文件选择器重新关联")
                    }
                    val tmpOut = File(context.cacheDir, "preload_book_${book.id}.tmp")
                    var count = 0
                    val ok = runCatching {
                        context.contentResolver.openInputStream(parsedUri)?.use { stream ->
                            tmpOut.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                                TextExtractor.extract(book.fileName, stream) { para ->
                                    writer.write(para)
                                    writer.newLine()
                                    count++
                                }
                            }
                            true
                        } ?: false
                    }.getOrDefault(false)
                    if (!ok || count == 0 || !tmpOut.exists() || tmpOut.length() <= 0L) {
                        tmpOut.delete()
                        throw BookSourceUnavailableException("原书文件权限已失效或文件已被移动，请重新关联本地 TXT/EPUB")
                    }
                    if (cachedParagraphFile.exists()) cachedParagraphFile.delete()
                    tmpOut.renameTo(cachedParagraphFile)
                }

                val fileIndex = BookChapterLocator.indexParagraphFile(cachedParagraphFile)
                val primary = fileIndex.locateChapterForRole(
                    roleName = roleName,
                    firstPos = firstPos,
                    lastPos = lastPos,
                    windowChars = 2200,
                    maxFullChars = 24_000
                )
                if (primary != null && (primary.fullText.contains(roleName) || aliases.any { primary.fullText.contains(it) })) {
                    return@runCatching primary
                }
                for (alias in aliases) {
                    val byAlias = fileIndex.locateChapterForRole(
                        roleName = alias,
                        firstPos = firstPos,
                        lastPos = lastPos,
                        windowChars = 2200,
                        maxFullChars = 24_000
                    )
                    if (byAlias != null) return@runCatching byAlias
                }
                return@runCatching primary ?: throw BookSourceUnavailableException("未在原书中定位到该角色的对应章节")
            } else {
                val appSettings = settingsStore.settings.value
                val legadoCfg = LegadoConfig(
                    mode = appSettings.legadoMode,
                    customPackage = appSettings.legadoCustomPackage,
                    httpBaseUrl = appSettings.legadoHttpBaseUrl
                )
                val chapters = LegadoClient.fetchChapterList(context, legadoCfg, book.legadoBookUrl, null)
                    .getOrElse { emptyList() }
                    .filter { !it.isVolume }
                if (chapters.isEmpty()) {
                    throw BookSourceUnavailableException("无法从阅读获取《${book.title}》目录，请确认阅读软件书架中仍有该书")
                }
                val totalChars = book.totalChars.coerceAtLeast(1L)
                val scannedLimit = (book.legadoScannedChapters.takeIf { it > 0 } ?: chapters.size).coerceIn(1, chapters.size)
                val estIdx = if (firstPos >= 0L) {
                    ((firstPos.toDouble() / totalChars.toDouble()) * scannedLimit).toInt()
                        .coerceIn(0, chapters.lastIndex)
                } else {
                    0
                }
                val probeOrder = listOf(estIdx, estIdx - 1, estIdx + 1, estIdx - 2, estIdx + 2, estIdx - 3, estIdx + 3)
                    .filter { it in chapters.indices }
                    .distinct()
                var fallbackChapter: Pair<String, List<String>>? = null
                val terms = listOf(roleName) + aliases.filter { it.isNotBlank() }
                for (idx in probeOrder) {
                    val ch = chapters[idx]
                    val contentRes = LegadoClient.fetchChapterContent(
                        context = context,
                        config = legadoCfg,
                        bookUrl = book.legadoBookUrl,
                        chapterIndex = ch.index,
                        resolvedAuthority = null
                    )
                    if (contentRes.isSuccess) {
                        val paras = LegadoClient.splitContentToParagraphs(contentRes.getOrThrow())
                        if (paras.isNotEmpty()) {
                            if (fallbackChapter == null) fallbackChapter = ch.title to paras
                            val matchedTerm = terms.firstOrNull { term -> paras.any { it.contains(term) } }
                            if (matchedTerm != null) {
                                return@runCatching BookChapterLocator.buildLocatedChapter(
                                    chapterTitle = ch.title,
                                    paragraphs = paras,
                                    roleName = matchedTerm,
                                    windowChars = 2200,
                                    maxFullChars = 24_000
                                )
                            }
                        }
                    }
                }
                val fb = fallbackChapter
                    ?: throw BookSourceUnavailableException("未能从阅读拉取到该角色所在章节的正文内容")
                return@runCatching BookChapterLocator.buildLocatedChapter(
                    chapterTitle = fb.first,
                    paragraphs = fb.second,
                    roleName = roleName,
                    windowChars = 2200,
                    maxFullChars = 24_000
                )
            }
        }
    }

    data class SmallModelVerifyResult(
        val mergedOrFixedCount: Int,
        val droppedCount: Int,
        val profileAdjustedCount: Int = 0,
        val chaptersReadCount: Int = 0,
        val usedLocalSmallModel: Boolean,
        val remainingActiveCount: Int,
        val stoppedEarly: Boolean = false
    )

    /**
     * 规则净化 + 端侧小模型(内置 llama.cpp / 本机 llama-server)回读原文章节综合复核：
     *   1. 规则层先剥离吞字（如“杨间道”->“杨间”）并自动归并高置信度同姓称谓；
     *   2. 若端侧小模型就绪，自动回到原书文件或 Legado 对应章节读取剧情上下文（支持智能窗口 / 整章分段通读）；
     *   3. 综合完成：吞字/非人名净化、称谓-真名归并、角色性别/年龄段纠偏，并支持后台进度通知与中途停止保留结果。
     */
    suspend fun verifyBookRolesWithSmallModel(
        bookId: Long,
        options: com.multitts.assigner.engine.SmallModelVerifyOptions = com.multitts.assigner.engine.SmallModelVerifyOptions(),
        autoModeOnlyIfModelReady: Boolean = false,
        preExtractedParagraphFile: File? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: ((ScanProgress) -> Unit)? = null
    ): Result<SmallModelVerifyResult> = withContext(Dispatchers.IO) {
        modelLifecycleManager.withActiveLongTask("小模型章节复核") {
            runCatching {
                val book = db.bookDao().getById(bookId)
            val allRoles = db.roleDao().getByBook(bookId).map { it.toDomain() }
            val activeRoles = allRoles.filter { !it.isHidden }
            if (activeRoles.isEmpty()) {
                return@runCatching SmallModelVerifyResult(0, 0, 0, 0, false, 0, false)
            }

            val proxySettings = proxySettingsProvider?.invoke() ?: ProxySettings()
            val hasInstalledGguf = modelLifecycleManager.hasInstalledLocalLlm(proxySettings)
            if (autoModeOnlyIfModelReady && !hasInstalledGguf) {
                return@runCatching SmallModelVerifyResult(0, 0, 0, 0, false, activeRoles.size, false)
            }

            if (!autoModeOnlyIfModelReady) {
                onProgress?.invoke(ScanProgress("小模型章节复核", 0.03f, "正在检测并加载端侧小模型...", canStopEarly = true))
            }
            val hasSmallModelConfig = hasInstalledGguf || proxySettings.localLlmEndpoint.isNotBlank()
            val llmBackend = if (hasSmallModelConfig) {
                runCatching { modelLifecycleManager.acquireLocalLlmOrNull(proxySettings) }.getOrNull()
            } else null
            val smallModelReady = if (llmBackend != null) {
                runCatching { llmBackend.probeReady() }.getOrDefault(false)
            } else false

            if (autoModeOnlyIfModelReady && !smallModelReady) {
                return@runCatching SmallModelVerifyResult(0, 0, 0, 0, false, activeRoles.size, false)
            }
            if (autoModeOnlyIfModelReady) {
                onProgress?.invoke(ScanProgress("小模型章节复核", 0.03f, "端侧小模型就绪，开始复核...", canStopEarly = true))
            }

            val nerModel = getNerModel()
            val compoundSet = nerModel.compoundSurnames.toSet()

            // 第一步：规则层即时剥离吞字（如“杨间道” -> “杨间”）
            onProgress?.invoke(ScanProgress("小模型章节复核", 0.08f, "正在执行吞字规则深度净化...", canStopEarly = true))
            var mergedOrFixed = 0
            var dropped = 0
            var profileAdjusted = 0
            var chaptersReadCount = 0
            val byName = LinkedHashMap<String, RoleItem>()
            val hiddenRoles = allRoles.filter { it.isHidden }.toMutableList()

            fun mergeIntoMap(targetName: String, incoming: RoleItem) {
                val existing = byName[targetName]
                if (existing == null) {
                    val aliases = if (incoming.name != targetName) {
                        (incoming.aliases + incoming.name).filter { it.isNotBlank() && it != targetName }.distinct()
                    } else incoming.aliases
                    byName[targetName] = incoming.copy(name = targetName, aliases = aliases)
                } else {
                    val aliases = (existing.aliases + incoming.aliases + listOf(incoming.name))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && it != targetName }
                        .distinct()
                    val (fPos, lPos) = mergeBounds(existing.firstPos, existing.lastPos, incoming.firstPos, incoming.lastPos)
                    val locked = existing.isLocked || incoming.isLocked
                    byName[targetName] = existing.copy(
                        aliases = aliases,
                        dialogueCount = existing.dialogueCount + incoming.dialogueCount,
                        totalCount = existing.totalCount + incoming.totalCount,
                        sampleContexts = (existing.sampleContexts + incoming.sampleContexts).distinct().take(6),
                        firstPos = fPos,
                        lastPos = lPos,
                        isLocked = locked,
                        speakerId = if (existing.isLocked) existing.speakerId else existing.speakerId ?: incoming.speakerId,
                        speakerName = if (existing.isLocked) existing.speakerName else existing.speakerName ?: incoming.speakerName
                    )
                }
            }

            for (r in activeRoles) {
                val cleanedName = if (options.checkNamePurify) {
                    com.multitts.assigner.engine.GlobalNameCleaner.stripTrailingSpeechVerb(
                        rawName = r.name,
                        compoundSurnames = compoundSet
                    )
                } else {
                    r.name
                }
                if (cleanedName != r.name) {
                    mergedOrFixed++
                }
                mergeIntoMap(cleanedName, r)
            }

            // 第一步半：称谓别名自动归并（如「张道长」->「张道流」、「王道士」->「王也」、「老王」->「王小明」）
            val aliasResolution = if (options.checkTitleAliasMerge) {
                onProgress?.invoke(ScanProgress("小模型章节复核", 0.12f, "正在归并同姓称谓与真实人名...", canStopEarly = true))
                val res = com.multitts.assigner.engine.TitleAliasResolver.resolveAliases(
                    roles = byName.values.map { r ->
                        com.multitts.assigner.engine.TitleAliasResolver.RoleSnapshot(
                            name = r.name,
                            gender = r.gender,
                            ageGroup = r.ageGroup,
                            dialogueCount = r.dialogueCount,
                            totalCount = r.totalCount,
                            contexts = r.sampleContexts
                        )
                    },
                    auxModel = nerModel
                )
                for ((aliasName, targetName) in res.autoMerges) {
                    val aliasRole = byName[aliasName] ?: continue
                    if (aliasRole.isLocked) continue
                    if (byName.containsKey(targetName)) {
                        byName.remove(aliasName)
                        mergeIntoMap(targetName, aliasRole)
                        mergedOrFixed++
                    }
                }
                res
            } else {
                com.multitts.assigner.engine.TitleAliasResolver.ResolutionResult(emptyMap(), emptyMap())
            }

            // 第二步：若端侧小模型就绪，准备原文章节定位器（本地 SAF 原书 / 刚提取的临时文件 / Legado 在线拉取）
            var tempChapterFile: File? = null
            try {
                if (smallModelReady && llmBackend != null && !isCancelled()) {
                    var fileIndex: com.multitts.assigner.engine.ParagraphFileChapterIndex? = null
                    var legadoChapters: List<LegadoChapterInfo> = emptyList()
                    val appSettings = settingsStore.settings.value
                    val legadoConfig = LegadoConfig(
                        mode = appSettings.legadoMode,
                        customPackage = appSettings.legadoCustomPackage,
                        httpBaseUrl = appSettings.legadoHttpBaseUrl
                    )
                    val legadoCache = object : LinkedHashMap<Int, List<String>>(16, 0.75f, true) {
                        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<String>>?): Boolean = size > 16
                    }

                    if (preExtractedParagraphFile != null && preExtractedParagraphFile.exists()) {
                        onProgress?.invoke(ScanProgress("小模型章节复核", 0.16f, "正在建立原文章节索引...", canStopEarly = true))
                        fileIndex = runCatching {
                            com.multitts.assigner.engine.BookChapterLocator.indexParagraphFile(preExtractedParagraphFile)
                        }.getOrNull()
                    } else if (book != null && book.sourceUri.isNotBlank()) {
                        onProgress?.invoke(ScanProgress("小模型章节复核", 0.16f, "正在读取原书文件并建立章节索引...", canStopEarly = true))
                        val uri = runCatching { Uri.parse(book.sourceUri) }.getOrNull()
                        if (uri != null) {
                            val extracted = File.createTempFile("verify_chap_", ".txt", context.cacheDir)
                            val ok = runCatching {
                                context.contentResolver.openInputStream(uri)?.use { stream ->
                                    extracted.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                                        TextExtractor.extract(book.fileName, stream) { para ->
                                            writer.write(para)
                                            writer.newLine()
                                        }
                                    }
                                    true
                                } ?: false
                            }.getOrDefault(false)
                            if (ok && extracted.length() > 0L) {
                                tempChapterFile = extracted
                                fileIndex = runCatching {
                                    com.multitts.assigner.engine.BookChapterLocator.indexParagraphFile(extracted)
                                }.getOrNull()
                            } else {
                                extracted.delete()
                            }
                        }
                    } else if (book != null && book.legadoBookUrl.isNotBlank()) {
                        onProgress?.invoke(ScanProgress("小模型章节复核", 0.16f, "正在连接阅读获取章节目录...", canStopEarly = true))
                        val listRes = runCatching {
                            LegadoClient.fetchChapterList(context, legadoConfig, book.legadoBookUrl, null)
                        }.getOrNull()
                        if (listRes != null && listRes.isSuccess) {
                            legadoChapters = listRes.getOrThrow().filter { !it.isVolume }
                        }
                    }

                    fun fetchLegadoChapterParagraphs(chapterIdx: Int): List<String>? {
                        legadoCache[chapterIdx]?.let { return it }
                        if (book == null || chapterIdx !in legadoChapters.indices) return null
                        val ch = legadoChapters[chapterIdx]
                        val res = runCatching {
                            LegadoClient.fetchChapterContent(
                                context = context,
                                config = legadoConfig,
                                bookUrl = book.legadoBookUrl,
                                chapterIndex = ch.index,
                                resolvedAuthority = null
                            )
                        }.getOrNull() ?: return null
                        if (res.isFailure) return null
                        val paras = LegadoClient.splitContentToParagraphs(res.getOrThrow())
                        if (paras.isNotEmpty()) legadoCache[chapterIdx] = paras
                        return paras.takeIf { it.isNotEmpty() }
                    }

                    fun locateChapterForRole(role: RoleItem): Pair<com.multitts.assigner.engine.LocatedChapter, Boolean> {
                        // 1. 本地 TXT/EPUB 章节索引命中
                        fileIndex?.locateChapterForRole(
                            roleName = role.name,
                            firstPos = role.firstPos,
                            lastPos = role.lastPos
                        )?.let { return it to true }

                        // 2. Legado 在线拉取对应章节
                        if (book != null && legadoChapters.isNotEmpty()) {
                            val totalChars = book.totalChars.coerceAtLeast(1L)
                            val scannedCount = book.legadoScannedChapters.takeIf { it > 0 } ?: legadoChapters.size
                            val effectiveLimit = minOf(scannedCount, legadoChapters.size)
                            val estIdx = if (role.firstPos >= 0L) {
                                ((role.firstPos.toDouble() / totalChars.toDouble()) * effectiveLimit).toInt()
                                    .coerceIn(0, effectiveLimit - 1)
                            } else {
                                0
                            }
                            val probeOrder = listOf(estIdx, estIdx - 1, estIdx + 1, estIdx - 2, estIdx + 2)
                                .filter { it in 0 until effectiveLimit }
                                .distinct()
                            var fallbackParas: Pair<String, List<String>>? = null
                            for (cIdx in probeOrder) {
                                if (isCancelled()) break
                                val paras = fetchLegadoChapterParagraphs(cIdx) ?: continue
                                val title = legadoChapters[cIdx].title
                                if (fallbackParas == null) fallbackParas = title to paras
                                if (paras.any { it.contains(role.name) }) {
                                    return com.multitts.assigner.engine.BookChapterLocator.buildLocatedChapter(
                                        chapterTitle = title,
                                        paragraphs = paras,
                                        roleName = role.name
                                    ) to true
                                }
                            }
                            fallbackParas?.let { (title, paras) ->
                                return com.multitts.assigner.engine.BookChapterLocator.buildLocatedChapter(
                                    chapterTitle = title,
                                    paragraphs = paras,
                                    roleName = role.name
                                ) to true
                            }
                        }

                        // 3. 回退到已保存例句片段
                        val fallbackText = role.sampleContexts.joinToString("\n")
                        return com.multitts.assigner.engine.LocatedChapter(
                            chapterTitle = "已保存例句片段",
                            fullText = fallbackText,
                            focusedWindow = fallbackText
                        ) to false
                    }

                    val snapshot = byName.values.sortedByDescending { it.dialogueCount }
                    val topRoster = snapshot.take(25).map { it.name }
                    val unlockedSnapshot = snapshot.filter { !it.isLocked }

                    // 判定是否为「无人名/称谓/泛称角色」（如张道长、王道士、老王、黑衣人、老者、神秘女子等）
                    fun isNamelessOrTitleRole(name: String): Boolean {
                        if (aliasResolution.ambiguousCandidates.containsKey(name)) return true
                        if (com.multitts.assigner.engine.TitleAliasResolver.parseTitleAlias(name, nerModel) != null) return true
                        val genericMarkers = listOf(
                            "道长", "道士", "道人", "和尚", "大师", "法师", "老者", "老人", "老头", "老妇",
                            "男子", "女子", "少年", "少女", "青年", "中年", "大汉", "大叔", "阿姨", "老板",
                            "掌柜", "掌门", "长老", "宗主", "队长", "警官", "医生", "先生", "女士", "小姐",
                            "姑娘", "夫人", "公子", "少爷", "师傅", "师父", "师兄", "师姐", "师弟", "师妹",
                            "黑衣", "白衣", "红衣", "神秘", "陌生", "路人", "服务员", "司机", "保安", "管家"
                        )
                        return genericMarkers.any { name.endsWith(it) || name.startsWith(it) }
                    }

                    val focusedTargets = unlockedSnapshot.filter { r ->
                        isNamelessOrTitleRole(r.name) ||
                            com.multitts.assigner.engine.GlobalNameCleaner.isSuspiciousNameForSmallModel(
                                name = r.name,
                                dialogueCount = r.dialogueCount
                            )
                    }

                    val targetRoles = when (options.scope) {
                        com.multitts.assigner.engine.VerifyScope.ALL_UNLOCKED -> unlockedSnapshot
                        com.multitts.assigner.engine.VerifyScope.SUSPICIOUS_AND_ALIASES -> focusedTargets.take(40)
                        com.multitts.assigner.engine.VerifyScope.AI_ADAPTIVE -> {
                            // 规则层已对全部角色秒级扫描过「杨间道」类吞字；
                            // 端侧小模型默认只聚焦：1) 无人名/称谓角色（找真名合并） 2) 规则拿不准的疑似吞字/噪声词
                            // 若这些角色中发现大量称谓/吞字异常，AI 仅额外追加检查「性别未知」的少量角色，绝不浪费算力重扫正常真名！
                            val unknownGenderExtra = unlockedSnapshot.filter { r ->
                                r.gender == Gender.UNKNOWN && focusedTargets.none { it.name == r.name }
                            }.take(15)
                            focusedTargets + unknownGenderExtra
                        }
                    }

                    val tier1Size = if (options.scope == com.multitts.assigner.engine.VerifyScope.AI_ADAPTIVE) {
                        focusedTargets.size
                    } else {
                        targetRoles.size
                    }
                    var cleanStreakInAdaptiveTail = 0
                    var adaptiveTailExpanded = false

                    for (idx in targetRoles.indices) {
                        if (isCancelled()) break
                        modelLifecycleManager.touchActivity()
                        val roleSnapshot = targetRoles[idx]
                        // AI 精准聚焦早停：无名/称谓/疑似词查完后，仅当发现过异常且存在未知性别角色时才顺带扩查，连续 4 个无异常自动收尾
                        if (options.scope == com.multitts.assigner.engine.VerifyScope.AI_ADAPTIVE && idx >= tier1Size) {
                            val totalChangesSoFar = mergedOrFixed + dropped + profileAdjusted
                            if (totalChangesSoFar == 0) break
                            if (cleanStreakInAdaptiveTail >= 4) break
                            adaptiveTailExpanded = true
                        }
                        val currentRole = byName[roleSnapshot.name] ?: continue
                        if (currentRole.isLocked) continue

                        val progressRatio = 0.20f + 0.75f * ((idx + 1).toFloat() / targetRoles.size.coerceAtLeast(1))
                        val (locatedChapter, isRealChapter) = locateChapterForRole(currentRole)
                        if (isCancelled()) break
                        if (isRealChapter) chaptersReadCount++

                        val modeTag = when {
                            options.readMode == com.multitts.assigner.engine.ChapterReadMode.FULL_CHAPTER -> "整章"
                            adaptiveTailExpanded -> "AI扩查"
                            else -> "自适应窗口"
                        }
                        onProgress?.invoke(
                            ScanProgress(
                                stage = "小模型章节复核",
                                progress = progressRatio,
                                detail = "(${idx + 1}/${targetRoles.size}) [$modeTag] 阅读《${locatedChapter.chapterTitle}》判断「${currentRole.name}」",
                                discoveredRoles = mergedOrFixed + dropped + profileAdjusted,
                                canStopEarly = true
                            )
                        )

                        val titleCands = aliasResolution.ambiguousCandidates[currentRole.name].orEmpty()
                            .filter { byName.containsKey(it) && it != currentRole.name }

                        val verdict = runCatching {
                            llmBackend.auditRoleInChapter(
                                roleName = currentRole.name,
                                chapter = locatedChapter,
                                knownRoster = topRoster,
                                titleCandidates = titleCands,
                                options = options
                            )
                        }.getOrNull() ?: continue

                        val changesBefore = mergedOrFixed + dropped + profileAdjusted

                        // 1. 吞字/非人名净化
                        if (options.checkNamePurify && verdict.nameAction == "DROP") {
                            byName.remove(currentRole.name)
                            hiddenRoles.add(currentRole.copy(isHidden = true, speakerId = null, speakerName = null))
                            dropped++
                            cleanStreakInAdaptiveTail = 0
                            continue
                        }

                        var activeKey = currentRole.name
                        if (options.checkNamePurify && verdict.nameAction.startsWith("FIX:")) {
                            val fixed = verdict.nameAction.removePrefix("FIX:").trim()
                            if (fixed.length in 2..6 && fixed != currentRole.name) {
                                byName.remove(currentRole.name)
                                mergeIntoMap(fixed, currentRole)
                                activeKey = fixed
                                mergedOrFixed++
                            }
                        }

                        // 2. 称谓-真名归并
                        val mergeTarget = verdict.mergeTarget
                        if (options.checkTitleAliasMerge &&
                            !mergeTarget.isNullOrBlank() &&
                            mergeTarget != activeKey &&
                            byName.containsKey(mergeTarget)
                        ) {
                            val toMerge = byName.remove(activeKey)
                            if (toMerge != null) {
                                mergeIntoMap(mergeTarget, toMerge)
                                activeKey = mergeTarget
                                mergedOrFixed++
                            }
                        }

                        // 3. 性别与年龄段纠偏
                        if (options.checkGenderAndAge) {
                            val latest = byName[activeKey]
                            if (latest != null && !latest.isLocked) {
                                val nextGender = verdict.gender ?: latest.gender
                                val nextAge = verdict.ageGroup ?: latest.ageGroup
                                if (nextGender != latest.gender || nextAge != latest.ageGroup) {
                                    byName[activeKey] = latest.copy(
                                        gender = nextGender,
                                        ageGroup = nextAge,
                                        speakerId = null,
                                        speakerName = null
                                    )
                                    profileAdjusted++
                                }
                            }
                        }

                        val changesAfter = mergedOrFixed + dropped + profileAdjusted
                        if (idx >= tier1Size) {
                            if (changesAfter > changesBefore) {
                                cleanStreakInAdaptiveTail = 0
                            } else {
                                cleanStreakInAdaptiveTail++
                            }
                        }
                    }
                }
            } finally {
                tempChapterFile?.delete()
            }

            if (mergedOrFixed > 0 || dropped > 0 || profileAdjusted > 0) {
                onProgress?.invoke(ScanProgress("小模型章节复核", 0.97f, "正在保存复核结果并重配音色...", canStopEarly = false))
                val settings = settingsStore.settings.value
                val combined = byName.values.toList() + hiddenRoles
                val assignResult = runAssignmentInternal(combined, buildOptionsForBook(book, settings))
                db.roleDao().replaceBookRoles(
                    bookId,
                    assignResult.roles.map { CharacterRoleEntity.fromDomain(bookId, it) }
                )
                refreshBookCounters(bookId)
                onBookRolesChanged?.invoke(bookId)
            }

            SmallModelVerifyResult(
                mergedOrFixedCount = mergedOrFixed,
                droppedCount = dropped,
                profileAdjustedCount = profileAdjusted,
                chaptersReadCount = chaptersReadCount,
                usedLocalSmallModel = smallModelReady,
                remainingActiveCount = byName.size,
                stoppedEarly = isCancelled()
            )
            }
        }
    }

    suspend fun refineBookWithLlm(
        bookId: Long,
        onProgress: (String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        val cfg = settingsStore.currentLlmConfig()
        val roles = db.roleDao().getByBook(bookId).map { it.toDomain() }
        val refinedResult = LlmRefiner.refineRoles(cfg, roles, onProgress)
        refinedResult.map { refinedRoles ->
            val book = db.bookDao().getById(bookId)
            val settings = settingsStore.settings.value
            val assignResult = runAssignmentInternal(refinedRoles, buildOptionsForBook(book, settings))
            db.roleDao().replaceBookRoles(
                bookId,
                assignResult.roles.map { CharacterRoleEntity.fromDomain(bookId, it) }
            )
            refreshBookCounters(bookId)
            onBookRolesChanged?.invoke(bookId)
            assignResult.assignedCount
        }
    }

    /**
     * 导出独立单书 MultiTTS 配置 Zip 字节（供 SAF 写出或 FileProvider 分享）。
     */
    suspend fun buildBookZipBytes(bookId: Long): Pair<String, ByteArray> = withContext(Dispatchers.IO) {
        val book = db.bookDao().getById(bookId) ?: throw IllegalArgumentException("书籍不存在")
        val roles = db.roleDao().getByBook(bookId).map { it.toDomain() }
        val settings = settingsStore.settings.value
        val options = buildOptionsForBook(book, settings)

        val genericRoles = if (book.includeGenericRoles) {
            val voices = db.voiceDao().getAll()
            val profiles = onlineEngineConfigStore.applyOnlineFlags(voices.map { it.toProfile() })
            val prefs = voices.associate { it.id to it.toPreference() }
            val assignedSorted = roles
                .filter { !it.isHidden && !it.speakerId.isNullOrBlank() }
                .sortedByDescending {
                    if (options.sortMetric == SortMetric.DIALOGUE_COUNT) it.dialogueCount else it.totalCount
                }
            val heroIds = assignedSorted.take(options.exclusiveHeroCount).mapNotNull { it.speakerId }.toSet()
            VoiceAssigner.buildGenericRoles(book.title, profiles, prefs, options, heroIds)
        } else {
            emptyList()
        }

        val zipBytes = MultiTtsExporter.buildZipBytes(book.title, roles, genericRoles)
        val safeTitle = book.title.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "MultiTTS角色配置" }
        "${safeTitle}_MultiTTS.zip" to zipBytes
    }

    suspend fun writeBookZipToCacheForShare(bookId: Long): File = withContext(Dispatchers.IO) {
        val (fileName, bytes) = buildBookZipBytes(bookId)
        val shareDir = File(context.cacheDir, "shared").apply { mkdirs() }
        val outFile = File(shareDir, fileName)
        FileOutputStream(outFile).use { it.write(bytes) }
        outFile
    }

    suspend fun setVoicePinned(voiceId: String, pinned: Boolean) = withContext(Dispatchers.IO) {
        db.voiceDao().setPinned(voiceId, pinned)
    }

    suspend fun setVoiceBlacklisted(voiceId: String, blacklisted: Boolean) = withContext(Dispatchers.IO) {
        db.voiceDao().setBlacklisted(voiceId, blacklisted)
    }

    suspend fun approveNewVoice(voiceId: String) = withContext(Dispatchers.IO) {
        db.voiceDao().approveNewVoice(voiceId)
    }

    suspend fun approveAllNewVoices() = withContext(Dispatchers.IO) {
        db.voiceDao().approveAllNewVoices()
    }

    suspend fun updateVoiceGrouping(
        voiceId: String,
        pool: VoicePool,
        gender: Gender,
        isNarrator: Boolean
    ) = withContext(Dispatchers.IO) {
        db.voiceDao().updateVoiceGrouping(voiceId, pool.name, gender.name, isNarrator)
    }

    suspend fun updateVoiceCustomName(
        voiceId: String,
        customName: String
    ) = withContext(Dispatchers.IO) {
        db.voiceDao().updateVoiceCustomName(voiceId, customName.trim().take(40))
    }

    suspend fun updateVoiceAudioParams(
        voiceId: String,
        speed: Float,
        pitch: Float,
        volume: Float
    ) = withContext(Dispatchers.IO) {
        db.voiceDao().updateVoiceAudioParams(
            id = voiceId,
            speed = speed.coerceIn(0.5f, 2.0f),
            pitch = pitch.coerceIn(0.5f, 2.0f),
            volume = volume.coerceIn(0.2f, 2.0f)
        )
    }

    suspend fun resetAllVoiceAudioParams() = withContext(Dispatchers.IO) {
        db.voiceDao().resetAllVoiceAudioParams()
    }

    /**
     * 通过 Shizuku/Root 与原版 MultiTTS 执行严格 1:1 镜像同步：
     *   - MultiTTS 中已删除的音色会同步从本 App 数据库删除，保持两者音色库完全一致；
     *   - 仍存在的音色完整保留用户已设置的 S/A/B/C/D 分组、人声池、置顶、拉黑与调音参数；
     *   - 新增音色默认归入 C 级（待用户按需手动归入 S/A/B/C/D）；
     *   - 同步更新在线引擎元信息与 onlineVoiceIds，彻底清理空引擎/幽灵引擎。
     */
    suspend fun syncShizukuVoicesMirror(
        res: com.multitts.assigner.engine.ShizukuMultiTtsBridge.ShizukuReadResult
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val scanned = res.voices
        if (scanned.isEmpty()) return@withContext (0 to 0)

        val onlineIds = res.onlineVoiceIds + scanned.filter { it.isOnline }.map { it.id }
        val offlineIds = scanned.filterNot { it.id in onlineIds }.map { it.id }.toSet()
        onlineEngineConfigStore.mergeImported(
            engines = res.onlineEngines,
            onlineIds = onlineIds,
            offlineIds = offlineIds,
            voiceParams = res.voiceParams
        )

        val existingList = db.voiceDao().getAll()
        val existingMap = existingList.associateBy { it.id }
        val existingByLowerId = existingList.associateBy { it.id.lowercase() }
        val now = System.currentTimeMillis()
        val scannedIds = HashSet<String>(scanned.size)
        val entities = scanned.map { profile ->
            scannedIds.add(profile.id)
            val old = existingMap[profile.id] ?: existingByLowerId[profile.id.lowercase()]
            val srcPath = res.voiceSourcePaths[profile.id].orEmpty()
            VoiceProfileEntity.fromProfile(
                profile = profile.copy(isCustomImported = true),
                existing = old,
                isPendingReviewOverride = if (old == null && existingMap.isNotEmpty()) true else old?.isPendingReview,
                sourceRelativePathOverride = srcPath.ifBlank { null },
                discoveredAtMsOverride = old?.discoveredAtMs?.takeIf { it > 0L } ?: now,
                tierOverride = if (old == null) VoiceTier.C.name else null,
                isMissingInMultiTtsOverride = false
            )
        }

        // 保留在 MultiTTS 中缺失的音色（完整保留评级、分组与调音），仅标记为未导入 MultiTTS；在线音色不标未导入
        val scannedLower = scannedIds.map { it.lowercase() }.toHashSet()
        var markedMissingCount = 0
        for (old in existingList) {
            if (old.id.lowercase() !in scannedLower) {
                val isOnline = onlineEngineConfigStore.isVoiceOnline(old.id, old.engineCode, old.speakerCode)
                val shouldMissing = !isOnline
                if (old.isMissingInMultiTts != shouldMissing) {
                    db.voiceDao().setMissingInMultiTts(old.id, shouldMissing)
                }
                if (shouldMissing) markedMissingCount++
            }
        }
        db.voiceDao().insertAll(entities)

        refreshEngineCounters()
        entities.size to markedMissingCount
    }

    /**
     * 核对本地音色库与 MultiTTS 当前实际安装的音色列表：
     *   - MultiTTS 存在（或属于在线音色）：清除 `[未导入Multitts]` 标记；
     *   - MultiTTS 未安装/未导入的离线音色：保留评级与语速/音调/音量，标记 `isMissingInMultiTts = true`；
     *   - 若 MultiTTS 与目录都无法可靠读取（返回 null），不做误标。
     */
    internal suspend fun probeInstalledMultiTtsVoiceIds(): Set<String>? = withContext(Dispatchers.IO) {
        var resolvedIds = com.multitts.assigner.engine.ShizukuMultiTtsBridge.queryInstalledMultiTtsVoiceIds(context)
        if (resolvedIds == null) {
            val dirUriStr = settingsStore.settings.value.multiTtsDirUri
            if (dirUriStr.isNotBlank()) {
                val scanRes = runCatching {
                    MultiTtsDirectorySync.scanDirectory(context, Uri.parse(dirUriStr))
                }.getOrNull()
                if (scanRes != null && scanRes.scannedFileCount > 0) {
                    resolvedIds = scanRes.scannedVoices.mapTo(LinkedHashSet()) { it.profile.id }
                }
            }
        }
        resolvedIds
    }

    suspend fun reconcileVoicesWithMultiTts(
        installedVoiceIds: Set<String>? = null
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val activeIds = installedVoiceIds ?: probeInstalledMultiTtsVoiceIds() ?: return@withContext (0 to 0)
        val installedLower = activeIds.mapTo(HashSet()) { it.trim().lowercase() }
        val installedBareNames = activeIds
            .map { it.trim().lowercase() }
            .filter { !it.contains('_') }
            .toHashSet()

        val allVoices = db.voiceDao().getAll()
        var presentCount = 0
        var missingCount = 0
        for (v in allVoices) {
            val isOnline = onlineEngineConfigStore.isVoiceOnline(v.id, v.engineCode, v.speakerCode)
            val fullCodeId = if (v.engineCode.isNotBlank() && v.speakerCode.isNotBlank()) {
                "${v.engineCode}_${v.speakerCode}".lowercase()
            } else {
                ""
            }
            val existsInMultiTts = isOnline ||
                v.id.lowercase() in installedLower ||
                (fullCodeId.isNotEmpty() && fullCodeId in installedLower) ||
                (v.speakerCode.length >= 4 && v.speakerCode.lowercase() in installedBareNames)
            val shouldBeMissing = !existsInMultiTts
            if (v.isMissingInMultiTts != shouldBeMissing) {
                db.voiceDao().setMissingInMultiTts(v.id, shouldBeMissing)
            }
            if (shouldBeMissing) missingCount++ else presentCount++
        }
        presentCount to missingCount
    }

    /** 一键删除全部带 `[未导入Multitts]` 标记的音色并刷新引擎统计 */
    suspend fun deleteMissingMultiTtsVoices(): Int = withContext(Dispatchers.IO) {
        val deleted = db.voiceDao().deleteMissingVoices()
        refreshEngineCounters()
        deleted
    }

    /**
     * 手动删除单个音色（必删本地数据库条目，并在 Shizuku 已授权或已链接目录时同步删除 MultiTTS 中的声音）。
     */
    suspend fun deleteVoice(
        voiceId: String,
        alsoDeleteSourceFile: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val all = db.voiceDao().getAll()
            val target = all.firstOrNull { it.id == voiceId }
                ?: throw IllegalArgumentException("未找到该音色")
            val shortName = VoiceProfile.formatDisplayTitle(
                rawDisplayName = target.displayName,
                speakerCode = target.speakerCode,
                customName = target.customName,
                showSymbols = settingsStore.settings.value.showVoiceDecorativeSymbols
            )
            var sourceNote = ""
            if (alsoDeleteSourceFile) {
                val shizukuStatus = com.multitts.assigner.engine.ShizukuMultiTtsBridge.inspectStatus(context)
                if (shizukuStatus.canDirectRead) {
                    val (ok, msg) = com.multitts.assigner.engine.ShizukuMultiTtsBridge.deleteVoiceFromMultiTts(
                        context = context,
                        voiceId = target.id,
                        speakerCode = target.speakerCode,
                        sourceHintPath = target.sourceRelativePath
                    )
                    sourceNote = if (ok) "（$msg）" else "（MultiTTS 侧：$msg）"
                } else {
                    val dirUriStr = settingsStore.settings.value.multiTtsDirUri
                    if (dirUriStr.isNotBlank()) {
                        val delRes = MultiTtsDirectorySync.deleteVoiceFromMultiTtsDir(
                            context,
                            Uri.parse(dirUriStr),
                            target
                        )
                        sourceNote = if (delRes.success) {
                            "（已同步移除 MultiTTS 目录源文件）"
                        } else {
                            "（源文件未删除：${delRes.message}）"
                        }
                    }
                }
            }
            db.voiceDao().deleteVoiceById(voiceId)
            refreshEngineCounters()
            "已删除音色「$shortName」$sourceNote"
        }
    }

    /**
     * 排除音色，并尝试同步删除已授权 MultiTTS 目录中对应的 config.yaml 条目与独立文件。
     */
    suspend fun excludeAndDeleteVoiceFromMultiTts(voiceId: String): Result<String> =
        deleteVoice(voiceId = voiceId, alsoDeleteSourceFile = true)

    /**
     * 同步用户授权的 MultiTTS 语音目录（支持启动自动同步与手动刷新）：
     *   - 严格以文件夹当前内容为准：目录里已删除的音色（包括旧导入的无路径残留）会同步清理；
     *   - 已有音色保留用户排除/置顶/排序与手动重新分组；
     *   - 新增音色自动进入 NEW 栏（首次初始化空库时直接入库避免堆积）。
     */
    suspend fun syncMultiTtsDirectory(
        treeUri: Uri,
        dirDisplayName: String? = null
    ): Result<MultiTtsDirectorySync.MultiTtsSyncSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val resolvedName = dirDisplayName?.takeIf { it.isNotBlank() }
                ?: MultiTtsDirectorySync.resolveTreeDisplayName(context, treeUri)
            val isSameLinkedDir = settingsStore.settings.value.multiTtsDirUri == treeUri.toString()
            val scanRes = MultiTtsDirectorySync.scanDirectory(context, treeUri)
            if (scanRes.scannedVoices.isEmpty() && !isSameLinkedDir) {
                throw IllegalStateException("在「$resolvedName」中未找到有效的 config.yaml、voice_pool.yaml 或 .zip 语音包")
            }

            val existing = db.voiceDao().getAll()
            val markNewAsPending = existing.isNotEmpty()
            val nowMs = System.currentTimeMillis()
            val diff = MultiTtsDirectorySync.diffAndMergeVoices(
                scannedVoices = scanRes.scannedVoices,
                existingVoices = existing,
                markNewAsPending = markNewAsPending,
                nowMs = nowMs,
                strictSync = true
            )

            if (diff.mergedEntities.isNotEmpty()) {
                db.voiceDao().insertAll(diff.mergedEntities)
            }
            // 不再硬删 MultiTTS 目录里暂缺的音色，而是保留评级与调音并标为 [未导入Multitts]
            var newlyMarkedMissing = 0
            val existingById = existing.associateBy { it.id }
            for (missingId in diff.removedVoiceIds) {
                val old = existingById[missingId] ?: continue
                val isOnline = onlineEngineConfigStore.isVoiceOnline(old.id, old.engineCode, old.speakerCode)
                if (!isOnline) {
                    if (!old.isMissingInMultiTts) newlyMarkedMissing++
                    db.voiceDao().setMissingInMultiTts(old.id, true)
                }
            }

            val onlineIds = scanRes.scannedVoices.filter { it.profile.isOnline }.map { it.profile.id }.toSet()
            val offlineIds = scanRes.scannedVoices.filter { !it.profile.isOnline }.map { it.profile.id }.toSet()
            onlineEngineConfigStore.mergeImported(
                engines = scanRes.engines,
                onlineIds = onlineIds,
                offlineIds = offlineIds,
                voiceParams = scanRes.voiceParams
            )

            refreshEngineCounters()
            settingsStore.update {
                it.copy(
                    multiTtsDirUri = treeUri.toString(),
                    multiTtsDirName = resolvedName,
                    lastMultiTtsSyncMs = nowMs
                )
            }

            MultiTtsDirectorySync.MultiTtsSyncSummary(
                totalVoices = diff.mergedEntities.size,
                newCount = if (markNewAsPending) diff.newVoiceIds.size else 0,
                removedCount = newlyMarkedMissing,
                scannedFiles = scanRes.scannedFileCount,
                dirName = resolvedName
            )
        }
    }

    internal suspend fun refreshEngineCounters() {
        val allAfter = db.voiceDao().getAll()
        val existingEngines = db.voiceDao().getEngines().associateBy { it.engineCode }
        val activeCodes = allAfter.map { it.engineCode }.toSet()
        for (oldCode in existingEngines.keys) {
            if (oldCode !in activeCodes) {
                db.voiceDao().deleteEngine(oldCode)
            }
        }
        val refreshedEngines = allAfter.groupBy { it.engineCode }.map { (code, list) ->
            EngineStateEntity(
                engineCode = code,
                engineName = list.first().engineName,
                isEnabled = existingEngines[code]?.isEnabled ?: true,
                voiceCount = list.size
            )
        }
        db.voiceDao().insertEngines(refreshedEngines)
    }

    suspend fun setVoiceNarratorExcluded(voiceId: String, excluded: Boolean) = withContext(Dispatchers.IO) {
        db.voiceDao().setNarratorExcluded(voiceId, excluded)
    }

    suspend fun setEngineEnabled(engineCode: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        db.voiceDao().setEngineEnabled(engineCode, enabled)
    }

    suspend fun savePoolOrder(orderedVoiceIds: List<String>) = withContext(Dispatchers.IO) {
        val pinnedIds = db.voiceDao().getAll()
            .filter { it.isPinned }
            .map { it.id }
            .toHashSet()
        var seenUnpinned = false
        for (id in orderedVoiceIds) {
            val isPinned = id in pinnedIds
            if (!isPinned) {
                seenUnpinned = true
            } else if (seenUnpinned) {
                // 被用户手动拖到非置顶项之后，解除大头针防止重排弹回顶部
                db.voiceDao().setPinned(id, false)
            }
        }
        db.voiceDao().updatePoolOrders(orderedVoiceIds)
    }

    suspend fun moveVoiceToRank(
        poolVoices: List<VoiceProfileEntity>,
        voiceId: String,
        targetRankOneBased: Int
    ) = withContext(Dispatchers.IO) {
        val currentIds = poolVoices.map { it.id }.toMutableList()
        val fromIdx = currentIds.indexOf(voiceId)
        if (fromIdx < 0 || currentIds.size <= 1) return@withContext
        val clampedTarget = (targetRankOneBased - 1).coerceIn(0, currentIds.lastIndex)
        currentIds.removeAt(fromIdx)
        currentIds.add(clampedTarget, voiceId)
        db.voiceDao().updatePoolOrders(currentIds)
    }

    suspend fun resetPoolOrder(poolName: String) = withContext(Dispatchers.IO) {
        db.voiceDao().resetPoolOrder(poolName)
    }

    /**
     * 点击某音色的 S/A/B/C/D 分组徽章时，直接将该音色归入目标 S/A/B/C/D 分组（取消排名制）。
     */
    suspend fun moveVoiceToTier(
        poolName: String,
        voiceId: String,
        targetTier: VoiceTier
    ): Int = withContext(Dispatchers.IO) {
        db.voiceDao().setVoiceTier(voiceId, targetTier.name)
        targetTier.ordinal + 1
    }

    /**
     * 从用户选中的新语音包 .zip / config.yaml / voice_pool.yaml 动态导入音色与引擎元信息，保留既有置顶/拉黑态。
     */
    suspend fun importVoicePack(uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val fileName = resolveDisplayName(uri)
            val pack = context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                    runCatching { VoicePackImporter.importPackFromChannelOrNull(fileName, ch) }.getOrNull()
                }
            } ?: context.contentResolver.openInputStream(uri)?.use { stream ->
                VoicePackImporter.importPackFromStream(fileName, stream)
            } ?: throw IllegalStateException("无法读取所选语音包文件")

            val imported = pack.voices
            val existingList = db.voiceDao().getAll()
            val existingMap = existingList.associateBy { it.id }
            val markNewAsPending = existingList.isNotEmpty()
            val nowMs = System.currentTimeMillis()
            val merged = imported.map { profile ->
                val old = existingMap[profile.id]
                VoiceProfileEntity.fromProfile(
                    profile = profile,
                    pref = old?.toPreference(),
                    existing = old,
                    isPendingReviewOverride = old?.isPendingReview ?: markNewAsPending,
                    sourceRelativePathOverride = if (old?.sourceRelativePath.isNullOrBlank()) fileName else old?.sourceRelativePath,
                    discoveredAtMsOverride = old?.discoveredAtMs?.takeIf { it > 0L } ?: nowMs
                )
            }
            db.voiceDao().insertAll(merged)

            val onlineIds = imported.filter { it.isOnline }.map { it.id }.toSet()
            val offlineIds = imported.filter { !it.isOnline }.map { it.id }.toSet()
            onlineEngineConfigStore.mergeImported(
                engines = pack.engines,
                onlineIds = onlineIds,
                offlineIds = offlineIds,
                voiceParams = pack.voiceParams
            )

            // 刷新引擎统计
            val allAfter = db.voiceDao().getAll()
            val existingEngines = db.voiceDao().getEngines().associateBy { it.engineCode }
            val refreshedEngines = allAfter.groupBy { it.engineCode }.map { (code, list) ->
                EngineStateEntity(
                    engineCode = code,
                    engineName = list.first().engineName,
                    isEnabled = existingEngines[code]?.isEnabled ?: true,
                    voiceCount = list.size
                )
            }
            db.voiceDao().insertEngines(refreshedEngines)
            imported.size
        }
    }

    /**
     * 将本机 MultiTTS 转发器 `/voices` 返回的实时音色列表同步合并入统一 Room 音色库（保留既有偏好）。
     */
    suspend fun importForwarderVoices(voices: List<VoiceSpeaker>): Int = withContext(Dispatchers.IO) {
        if (voices.isEmpty()) return@withContext 0
        ensureSeeded()
        val existingMap = db.voiceDao().getAll().associateBy { it.id }
        val merged = voices.map { v ->
            val profile = v.toVoiceProfile()
            val old = existingMap[profile.id]
            VoiceProfileEntity.fromProfile(
                profile = profile,
                pref = old?.toPreference(),
                existing = old,
                isMissingInMultiTtsOverride = false
            )
        }
        db.voiceDao().insertAll(merged)

        val allAfter = db.voiceDao().getAll()
        val existingEngines = db.voiceDao().getEngines().associateBy { it.engineCode }
        val refreshedEngines = allAfter.groupBy { it.engineCode }.map { (code, list) ->
            EngineStateEntity(
                engineCode = code,
                engineName = list.first().engineName,
                isEnabled = existingEngines[code]?.isEnabled ?: true,
                voiceCount = list.size
            )
        }
        db.voiceDao().insertEngines(refreshedEngines)
        merged.size
    }

    /**
     * 删除指定引擎下用户手动导入的自定义音色配置；若该引擎下已无剩余音色则一并移除引擎条目。
     */
    suspend fun deleteCustomVoicePack(engineCode: String): Int = withContext(Dispatchers.IO) {
        val deleted = db.voiceDao().deleteCustomVoicesByEngine(engineCode)
        val allAfter = db.voiceDao().getAll()
        val remaining = allAfter.count { it.engineCode == engineCode }
        if (remaining == 0) {
            db.voiceDao().deleteEngine(engineCode)
            onlineEngineConfigStore.removeEngine(engineCode)
        } else {
            val engineName = allAfter.first { it.engineCode == engineCode }.engineName
            val wasEnabled = db.voiceDao().getEngines()
                .firstOrNull { it.engineCode == engineCode }?.isEnabled ?: true
            db.voiceDao().insertEngines(
                listOf(
                    EngineStateEntity(
                        engineCode = engineCode,
                        engineName = engineName,
                        isEnabled = wasEnabled,
                        voiceCount = remaining
                    )
                )
            )
        }
        deleted
    }

    private suspend fun runAssignmentInternal(
        roles: List<RoleItem>,
        options: AssignOptions
    ): VoiceAssigner.AssignmentResult {
        val voiceEntities = db.voiceDao().getAll()
        val profiles = onlineEngineConfigStore.applyOnlineFlags(voiceEntities.map { it.toProfile() })
        val prefs = voiceEntities.associate { it.id to it.toPreference() }
        return VoiceAssigner.assign(roles, profiles, prefs, options)
    }

    private suspend fun buildOptionsForBook(
        book: BookProjectEntity?,
        settings: AppSettings,
        totalCharsOverride: Long? = null,
        voiceSourceScopeOverride: VoiceSourceScope? = null
    ): AssignOptions {
        val enabledEngines = db.voiceDao().getEngines()
            .filter { it.isEnabled }
            .map { it.engineCode }
            .toSet()
        val sort = book?.let {
            runCatching { SortMetric.valueOf(it.sortMetric) }.getOrNull()
        } ?: settings.defaultSortMetric
        return AssignOptions(
            sortMetric = sort,
            minSpeakThreshold = book?.minSpeakThreshold ?: settings.defaultMinSpeakThreshold,
            exclusiveHeroCount = book?.exclusiveHeroCount ?: settings.defaultExclusiveHeroCount,
            includeGenericRoles = book?.includeGenericRoles ?: settings.defaultIncludeGenericRoles,
            excludeAllNarrators = settings.excludeAllNarrators,
            enabledEngines = enabledEngines,
            enableIntervalRecycle = settings.enableIntervalRecycle,
            recycleSafeGapChars = settings.recycleSafeGapChars,
            bookTotalChars = totalCharsOverride ?: book?.totalChars ?: 0L,
            tierCutoffs = settings.tierCutoffs,
            voiceSourceScope = voiceSourceScopeOverride ?: settings.defaultVoiceSourceScope,
            excludedAutoAssignPools = settings.voiceDisplayOptions.excludedAutoAssignPools
        )
    }

    private fun mergeBounds(firstA: Long, lastA: Long, firstB: Long, lastB: Long): Pair<Long, Long> {
        val f = when {
            firstA >= 0L && firstB >= 0L -> minOf(firstA, firstB)
            firstA >= 0L -> firstA
            else -> firstB
        }
        val l = maxOf(lastA, lastB)
        return f to if (f >= 0L && l < f) f else l
    }

    private fun legacyRoleKey(r: RoleItem): String = if (r.id > 0L) "id:${r.id}" else "name:${r.name}"

    internal suspend fun refreshBookCounters(bookId: Long) {
        val book = db.bookDao().getById(bookId) ?: return
        val roles = db.roleDao().getByBook(bookId)
        db.bookDao().update(
            book.copy(
                roleCount = roles.count { !it.isHidden },
                assignedCount = roles.count { !it.isHidden && !it.speakerId.isNullOrBlank() },
                updatedAt = System.currentTimeMillis()
            )
        )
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
        return uri.lastPathSegment?.substringAfterLast('/') ?: "novel.txt"
    }
}
