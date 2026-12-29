package com.multitts.assigner.proxy.attribution

import android.content.Context
import com.multitts.assigner.proxy.rules.NoiseAction
import com.multitts.assigner.proxy.rules.ScriptCleanDirective
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

@Serializable
data class BookScriptEntry(
    val chapterIndex: Int,
    val utterance: String = "",
    val speaker: String,
    val segmentType: String = "DIALOGUE",
    val confidence: Double = 0.9,
    val source: String = "LOCAL_LLM",
    val paragraphHash: String = "",
    val utteranceHash: String = "",
    val prevParagraphHash: String = ""
)

@Serializable
data class BookScriptFile(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val bookTitle: String = "",
    val updatedAtEpochMs: Long = System.currentTimeMillis(),
    val modelName: String = "",
    val entries: List<BookScriptEntry> = emptyList(),
    val cleanDirectives: Map<String, ScriptCleanDirective> = emptyMap()
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val V2_SCHEMA_VERSION = 2
    }
}

data class BookScriptStats(
    val bookTitle: String,
    val entryCount: Int,
    val chapterCount: Int,
    val modelName: String = "",
    val updatedAtEpochMs: Long = 0L,
    val fileSizeBytes: Long = 0L,
    val cleanDirectiveCount: Int = 0
)

data class BookScriptImportResult(
    val stats: BookScriptStats,
    val importedEntryCount: Int,
    val speakerCounts: Map<String, Int>,
    val detectedSchemaVersion: Int,
    val importedCleanCount: Int = 0
)

data class BookScriptHit(
    val speaker: String,
    val segmentType: String,
    val confidence: Double,
    val source: String,
    val chapterIndex: Int,
    val matchLevel: String = "EXACT",
    val isReliableChapterAnchor: Boolean = false,
    val collisionKey: String = ""
)

/**
 * 书籍对白/独白离线预标注剧本存储（v8.0.4 升级 v2 紧凑规范，v8.0.9 升级前文指纹与章节自锚定防撞，100% 向下兼容 v1/v2）：
 * - 单书独立存于 `filesDir/book_scripts/`，本地落盘采用 v2 说话人字典紧凑格式，大幅缩小体积与解析开销；
 * - 导入原生支持：v2 紧凑 JSON（三指纹/双指纹/原文/混合模式）、v1 标准 JSON、TSV，以及 GZIP 压缩包（`.json.gz` / `.mscript.gz`）；
 * - 实时听书四级精准查表（内存哈希桶 O(1) 命中）：
 *   L0: 前一段指纹 + 段落指纹 + 台词指纹三锚定（彻底解决同章多“嗯/啊”撞车）；
 *   L1: 段落指纹 + 台词指纹双匹配（对多说话人碰撞或独立短句启用严格同章锚定守卫，绝不跨章错吸）；
 *   L2: 台词精确文本 / 单台词指纹匹配（不越权覆盖显式说话人，不跨段误伤短句）；
 *   L3: 去标点长度 >= 4 模糊匹配兜底。
 */
class BookScriptStore private constructor(
    private val scriptsDirProvider: () -> File
) {

    constructor(context: Context) : this({
        File(context.filesDir, "book_scripts").apply { mkdirs() }
    })

    internal constructor(testScriptsDir: File) : this({
        testScriptsDir.apply { mkdirs() }
    })

    private class ScriptBucket(
        val file: BookScriptFile?,
        val fileSizeBytes: Long,
        val prevPairHashIndex: Map<String, List<BookScriptEntry>>,
        val pairHashIndex: Map<String, List<BookScriptEntry>>,
        val utteranceHashIndex: Map<String, List<BookScriptEntry>>,
        val exactIndex: Map<String, List<BookScriptEntry>>,
        val fuzzyIndex: Map<String, List<BookScriptEntry>>,
        val cleanDirectiveIndex: Map<String, ScriptCleanDirective> = emptyMap()
    )

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val compactJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val scriptsDir: File by lazy {
        scriptsDirProvider()
    }

    private val writeMutex = Mutex()
    private val cache = ConcurrentHashMap<String, ScriptBucket>()

    /**
     * 0ms 按原始段落指纹查询预标注剧本中的广告/非正文清洗指令（Schema v2 字段 `c`）。
     */
    fun lookupCleanDirective(
        bookTitle: String,
        rawParagraph: String
    ): ScriptCleanDirective? {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty() || rawParagraph.isBlank()) return null
        val bucket = getOrLoadBucket(normBook)
        if (bucket.cleanDirectiveIndex.isEmpty()) return null
        val pHash = paragraphFingerprint(rawParagraph)
        if (pHash.isEmpty()) return null
        return bucket.cleanDirectiveIndex[pHash]
    }

    /**
     * 实时听书四级精准查表（含多说话人冲突守卫与章节自锚定支持）：
     * - L0: 若提供 `prevParagraphText` 且剧本含前文指纹 `q...`，优先按 `(prevPHash, pHash, uHash)` 三指纹精确锁定；
     * - L1: 按 `(paragraphHash, utteranceHash)` 双指纹匹配；遇到多说话人碰撞或独立短句（`p == u` 且规范字数 `< 4`）时，
     *   仅当存在有效 `chapterIndexHint`、精确同章命中、同章说话人唯一且未被同章消费耗尽时才命中，否则直接回退实时引擎；
     * - L2: 去引号精确文本匹配或单台词指纹匹配（当 `allowWeakUtteranceFallback == false` 时跳过，避免覆盖 L1 显式说话人）；
     * - L3: 去标点长度 >= 4 模糊匹配。
     */
    fun lookup(
        bookTitle: String,
        utteranceText: String,
        chapterIndexHint: Int? = null,
        paragraphText: String? = null,
        fallbackParagraphText: String? = null,
        prevParagraphText: String? = null,
        allowWeakUtteranceFallback: Boolean = true,
        consumedCollisionCounts: Map<String, Int> = emptyMap()
    ): BookScriptHit? {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return null
        val bucket = getOrLoadBucket(normBook)
        if (bucket.file == null || bucket.file.entries.isEmpty()) return null

        val uHash = utteranceFingerprint(utteranceText)
        val canonicalLen = canonicalForFingerprint(utteranceText).length
        val pHash = paragraphText?.takeIf { it.isNotBlank() }?.let { paragraphFingerprint(it) }.orEmpty()
        val fallbackPHash = fallbackParagraphText
            ?.takeIf { it.isNotBlank() && it != paragraphText }
            ?.let { paragraphFingerprint(it) }
            .orEmpty()
        val candidatePHashes = listOf(pHash, fallbackPHash).filter { it.isNotEmpty() }.distinct()
        val qHash = prevParagraphText?.takeIf { it.isNotBlank() }?.let { prevParagraphFingerprint(it) }.orEmpty()

        // L0: 前一段指纹 + 本段指纹 + 台词指纹三锚定（根治同章多个独立“嗯/啊”冲突）
        if (uHash.isNotEmpty() && qHash.isNotEmpty() && candidatePHashes.isNotEmpty()) {
            for (ph in candidatePHashes) {
                val tripleKey = "$qHash|$ph|$uHash"
                val tripleList = bucket.prevPairHashIndex[tripleKey] ?: continue
                val distinctSpeakers = countDistinctSpeakersUpTo2(tripleList)
                val distinctChapters = countDistinctChaptersUpTo2(tripleList)
                if (distinctSpeakers <= 1) {
                    val picked = if (chapterIndexHint != null && chapterIndexHint >= 0 && distinctChapters > 1) {
                        tripleList.firstOrNull { it.chapterIndex == chapterIndexHint }
                            ?: pickBestEntry(tripleList, chapterIndexHint)
                    } else {
                        pickBestEntry(tripleList, chapterIndexHint)
                    }
                    if (picked != null) {
                        val reliableAnchor = distinctChapters == 1 && picked.chapterIndex >= 0
                        return BookScriptHit(
                            speaker = picked.speaker,
                            segmentType = picked.segmentType,
                            confidence = picked.confidence,
                            source = picked.source,
                            chapterIndex = picked.chapterIndex,
                            matchLevel = "PREV_PARAGRAPH_PAIR_HASH",
                            isReliableChapterAnchor = reliableAnchor
                        )
                    }
                } else if (chapterIndexHint != null && chapterIndexHint >= 0) {
                    val sameChap = tripleList.filter { it.chapterIndex == chapterIndexHint }
                    if (sameChap.isNotEmpty() && countDistinctSpeakersUpTo2(sameChap) <= 1) {
                        val picked = sameChap.firstOrNull { it.source == "HUMAN_CORRECTED" } ?: sameChap.first()
                        return BookScriptHit(
                            speaker = picked.speaker,
                            segmentType = picked.segmentType,
                            confidence = picked.confidence,
                            source = picked.source,
                            chapterIndex = picked.chapterIndex,
                            matchLevel = "PREV_PARAGRAPH_PAIR_HASH",
                            isReliableChapterAnchor = false
                        )
                    }
                }
            }
        }

        // L1: 段落指纹 + 台词指纹双命中
        var blockedByPairConflict = false
        var isAnyStandaloneShortQuery = false
        if (uHash.isNotEmpty() && candidatePHashes.isNotEmpty()) {
            for (ph in candidatePHashes) {
                val isStandalonePara = isSameCanonicalFingerprint(ph, uHash)
                val isShortStandalone = isStandalonePara && canonicalLen < 4
                if (isShortStandalone) isAnyStandaloneShortQuery = true

                val pairKey = "$ph|$uHash"
                val list = bucket.pairHashIndex[pairKey] ?: continue
                val distinctSpeakers = countDistinctSpeakersUpTo2(list)
                val distinctChapters = countDistinctChaptersUpTo2(list)
                val isAmbiguousPair = distinctSpeakers > 1 || isShortStandalone

                if (!isAmbiguousPair) {
                    val picked = pickBestEntry(list, chapterIndexHint)
                    if (picked != null) {
                        val reliableAnchor = distinctChapters == 1 &&
                            picked.chapterIndex >= 0 &&
                            (!isStandalonePara || canonicalLen >= 6)
                        return BookScriptHit(
                            speaker = picked.speaker,
                            segmentType = picked.segmentType,
                            confidence = picked.confidence,
                            source = picked.source,
                            chapterIndex = picked.chapterIndex,
                            matchLevel = "PARAGRAPH_PAIR_HASH",
                            isReliableChapterAnchor = reliableAnchor
                        )
                    }
                } else {
                    // 多说话人碰撞或独立短句（如全段仅“嗯。”“啊？”）：严格要求精确同章锚定 + 同章唯一说话人 + 未被重复消费
                    blockedByPairConflict = true
                    if (chapterIndexHint != null && chapterIndexHint >= 0) {
                        val sameChap = list.filter { it.chapterIndex == chapterIndexHint }
                        if (sameChap.isNotEmpty() && countDistinctSpeakersUpTo2(sameChap) <= 1) {
                            val colKey = "$chapterIndexHint|$ph|$uHash"
                            val alreadyConsumed = consumedCollisionCounts[colKey] ?: 0
                            if (alreadyConsumed < sameChap.size) {
                                val picked = sameChap.firstOrNull { it.source == "HUMAN_CORRECTED" } ?: sameChap.first()
                                return BookScriptHit(
                                    speaker = picked.speaker,
                                    segmentType = picked.segmentType,
                                    confidence = picked.confidence,
                                    source = picked.source,
                                    chapterIndex = picked.chapterIndex,
                                    matchLevel = "PARAGRAPH_PAIR_HASH_CHAPTER_ANCHORED",
                                    isReliableChapterAnchor = false,
                                    collisionKey = colKey
                                )
                            }
                        }
                    }
                }
            }
        }

        // 若双指纹已触发冲突守卫或本身是无旁白短句，绝不允许降级到弱匹配重新误吸跨章角色
        if (blockedByPairConflict || isAnyStandaloneShortQuery || !allowWeakUtteranceFallback) {
            return null
        }

        val primaryPHash = candidatePHashes.firstOrNull().orEmpty()

        // L2a: 去引号精确文本匹配（主要适配无段落指纹的 v1 / 原文模式剧本）
        val exactKey = normalizeExactUtterance(utteranceText)
        if (exactKey.isNotEmpty()) {
            bucket.exactIndex[exactKey]?.let { rawList ->
                val list = filterByParagraphCompatibility(rawList, candidatePHashes, canonicalLen)
                if (list.isNotEmpty()) {
                    val distinctSpeakers = countDistinctSpeakersUpTo2(list)
                    val distinctChapters = countDistinctChaptersUpTo2(list)
                    val picked = pickEntryWithConflictGuard(
                        candidates = list,
                        distinctSpeakers = distinctSpeakers,
                        canonicalLen = canonicalLen,
                        chapterIndexHint = chapterIndexHint,
                        requireMinLenWhenNoParagraphMatch = primaryPHash.isNotEmpty()
                    )
                    if (picked != null) {
                        val reliableAnchor = distinctChapters == 1 && picked.chapterIndex >= 0 && canonicalLen >= 6
                        return BookScriptHit(
                            speaker = picked.speaker,
                            segmentType = picked.segmentType,
                            confidence = picked.confidence,
                            source = picked.source,
                            chapterIndex = picked.chapterIndex,
                            matchLevel = "EXACT_TEXT",
                            isReliableChapterAnchor = reliableAnchor
                        )
                    }
                }
            }
        }

        // L2b: 单台词指纹匹配（仅对规范长度 >= 4 的中长句兜底，彻底防止短句跨段/跨章误伤）
        if (uHash.isNotEmpty() && canonicalLen >= 4) {
            bucket.utteranceHashIndex[uHash]?.let { rawList ->
                val list = filterByParagraphCompatibility(rawList, candidatePHashes, canonicalLen)
                if (list.isNotEmpty()) {
                    val distinctSpeakers = countDistinctSpeakersUpTo2(list)
                    val distinctChapters = countDistinctChaptersUpTo2(list)
                    val picked = pickEntryWithConflictGuard(
                        candidates = list,
                        distinctSpeakers = distinctSpeakers,
                        canonicalLen = canonicalLen,
                        chapterIndexHint = chapterIndexHint,
                        requireMinLenWhenNoParagraphMatch = true
                    )
                    if (picked != null) {
                        val adjConf = if (primaryPHash.isNotEmpty() && picked.paragraphHash.isNotEmpty()) {
                            (picked.confidence * 0.96).coerceAtLeast(0.78)
                        } else {
                            picked.confidence
                        }
                        val reliableAnchor = distinctChapters == 1 && picked.chapterIndex >= 0 && canonicalLen >= 6
                        return BookScriptHit(
                            speaker = picked.speaker,
                            segmentType = picked.segmentType,
                            confidence = adjConf,
                            source = picked.source,
                            chapterIndex = picked.chapterIndex,
                            matchLevel = "UTTERANCE_HASH",
                            isReliableChapterAnchor = reliableAnchor
                        )
                    }
                }
            }
        }

        // L3: 去标点长度 >= 4 模糊匹配兜底
        val fuzzyKey = normalizeFuzzyUtterance(utteranceText)
        if (fuzzyKey.length >= 4) {
            bucket.fuzzyIndex[fuzzyKey]?.let { rawList ->
                val list = filterByParagraphCompatibility(rawList, candidatePHashes, fuzzyKey.length)
                if (list.isNotEmpty()) {
                    val distinctSpeakers = countDistinctSpeakersUpTo2(list)
                    val distinctChapters = countDistinctChaptersUpTo2(list)
                    val picked = pickEntryWithConflictGuard(
                        candidates = list,
                        distinctSpeakers = distinctSpeakers,
                        canonicalLen = fuzzyKey.length,
                        chapterIndexHint = chapterIndexHint,
                        requireMinLenWhenNoParagraphMatch = true
                    )
                    if (picked != null) {
                        val reliableAnchor = distinctChapters == 1 && picked.chapterIndex >= 0 && fuzzyKey.length >= 6
                        return BookScriptHit(
                            speaker = picked.speaker,
                            segmentType = picked.segmentType,
                            confidence = (picked.confidence * 0.96).coerceAtLeast(0.75),
                            source = picked.source,
                            chapterIndex = picked.chapterIndex,
                            matchLevel = "FUZZY_TEXT",
                            isReliableChapterAnchor = reliableAnchor
                        )
                    }
                }
            }
        }
        return null
    }

    fun getAnnotatedChapters(bookTitle: String): Set<Int> {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return emptySet()
        val entries = getOrLoadBucket(normBook).file?.entries.orEmpty()
        if (entries.isEmpty()) return emptySet()
        return entries.asSequence()
            .filter { it.chapterIndex >= 0 && it.source != "SM_FALLBACK" }
            .map { it.chapterIndex }
            .toSet()
    }

    fun getStats(bookTitle: String): BookScriptStats {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) {
            return BookScriptStats(bookTitle = bookTitle, entryCount = 0, chapterCount = 0)
        }
        val bucket = getOrLoadBucket(normBook)
        val file = bucket.file ?: return BookScriptStats(bookTitle = normBook, entryCount = 0, chapterCount = 0)
        val chapterCount = file.entries.asSequence().filter { it.chapterIndex >= 0 }.map { it.chapterIndex }.distinct().count()
        return BookScriptStats(
            bookTitle = file.bookTitle.ifBlank { normBook },
            entryCount = file.entries.size,
            chapterCount = chapterCount,
            modelName = file.modelName,
            updatedAtEpochMs = file.updatedAtEpochMs,
            fileSizeBytes = bucket.fileSizeBytes,
            cleanDirectiveCount = file.cleanDirectives.size
        )
    }

    /**
     * 增量合并写入指定书籍的剧本条目及清洗指令，相同主键按策略覆盖或保留。
     */
    suspend fun mergeAndSave(
        bookTitle: String,
        modelName: String,
        newEntries: List<BookScriptEntry>,
        overwriteExisting: Boolean = false,
        newCleanDirectives: Map<String, ScriptCleanDirective> = emptyMap()
    ): Int = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return@withContext 0
        val cleanIncoming = newEntries.mapNotNull { normalizeEntryForStorage(it) }
        val normalizedCleanMap = LinkedHashMap<String, ScriptCleanDirective>(newCleanDirectives.size)
        for ((k, v) in newCleanDirectives) {
            val normK = k.trim().lowercase()
            if (isParagraphFingerprint(normK)) {
                normalizedCleanMap[normK] = v
            }
        }
        if (cleanIncoming.isEmpty() && normalizedCleanMap.isEmpty()) return@withContext 0

        writeMutex.withLock {
            val currentFile = readFromDisk(normBook)
            val mergedMap = LinkedHashMap<String, BookScriptEntry>(
                (currentFile?.entries?.size ?: 0) + cleanIncoming.size
            )
            // 同章内允许存在多条相同 (qHash, pHash, uHash)（如旧格式剧本中同章两人各说一句独立“嗯。”），
            // 通过批内出现序号 #occ 既保证重复导入幂等，又保留同章异人冲突以便查表时安全回退。
            val existingOccCounts = HashMap<String, Int>()
            currentFile?.entries.orEmpty().forEach { entry ->
                val normalized = normalizeEntryForStorage(entry) ?: return@forEach
                val baseKey = entryCompositeKey(normalized)
                val occ = existingOccCounts[baseKey] ?: 0
                existingOccCounts[baseKey] = occ + 1
                mergedMap["$baseKey#$occ"] = normalized
            }
            val incomingOccCounts = HashMap<String, Int>()
            for (incoming in cleanIncoming) {
                val baseKey = entryCompositeKey(incoming)
                val occ = incomingOccCounts[baseKey] ?: 0
                incomingOccCounts[baseKey] = occ + 1
                val key = "$baseKey#$occ"
                val existing = mergedMap[key]
                val shouldReplace = when {
                    existing == null -> true
                    overwriteExisting -> true
                    existing.source == "SM_FALLBACK" && incoming.source != "SM_FALLBACK" -> true
                    else -> false
                }
                if (shouldReplace) {
                    mergedMap[key] = incoming
                }
            }
            val mergedClean = LinkedHashMap<String, ScriptCleanDirective>(
                (currentFile?.cleanDirectives?.size ?: 0) + normalizedCleanMap.size
            )
            currentFile?.cleanDirectives.orEmpty().forEach { (k, v) ->
                val normK = k.trim().lowercase()
                if (isParagraphFingerprint(normK)) mergedClean[normK] = v
            }
            for ((k, v) in normalizedCleanMap) {
                if (overwriteExisting || !mergedClean.containsKey(k)) {
                    mergedClean[k] = v
                }
            }
            val sorted = mergedMap.values.sortedWith(compareBy<BookScriptEntry> { it.chapterIndex })
            val nextFile = BookScriptFile(
                schemaVersion = BookScriptFile.V2_SCHEMA_VERSION,
                bookTitle = currentFile?.bookTitle?.takeIf { it.isNotBlank() } ?: normBook,
                updatedAtEpochMs = System.currentTimeMillis(),
                modelName = modelName.ifBlank { currentFile?.modelName.orEmpty() },
                entries = sorted,
                cleanDirectives = mergedClean
            )
            writeToDisk(normBook, nextFile)
            sorted.size
        }
    }

    /**
     * 人工实时听书纠偏时同步更新该书已缓存剧本中的对应句，防止重播或下一轮再次回落到旧剧本。
     * 严格按“三指纹 > 双指纹 > 同章长句”分层匹配，严禁在无章号/无段落锚定时把“嗯/啊/好”全书批量覆写为同一角色。
     */
    suspend fun updateSingleEntry(
        bookTitle: String,
        utteranceText: String,
        newSpeaker: String,
        chapterIndexHint: Int = -1,
        segmentType: String = "DIALOGUE",
        paragraphText: String? = null,
        prevParagraphText: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        val targetSpk = newSpeaker.trim()
        val exactKey = normalizeExactUtterance(utteranceText)
        val targetUHash = utteranceFingerprint(utteranceText)
        val canonicalLen = canonicalForFingerprint(utteranceText).length
        val targetPHash = paragraphText?.takeIf { it.isNotBlank() }?.let { paragraphFingerprint(it) }.orEmpty()
        val targetQHash = prevParagraphText?.takeIf { it.isNotBlank() }?.let { prevParagraphFingerprint(it) }.orEmpty()
        if (normBook.isEmpty() || targetSpk.isEmpty() || (exactKey.isEmpty() && targetUHash.isEmpty())) {
            return@withContext false
        }

        writeMutex.withLock {
            val currentFile = readFromDisk(normBook) ?: return@withContext false
            if (currentFile.entries.isEmpty()) return@withContext false
            val fuzzyKey = normalizeFuzzyUtterance(utteranceText)
            val isShortStandalone = targetPHash.isNotEmpty() && targetUHash.isNotEmpty() &&
                isSameCanonicalFingerprint(targetPHash, targetUHash) && canonicalLen < 4

            val targetIndices = LinkedHashSet<Int>()

            // 1. 最高精度：三指纹 (qHash, pHash, uHash) 匹配
            if (targetQHash.isNotEmpty() && targetPHash.isNotEmpty() && targetUHash.isNotEmpty()) {
                val tripleHits = currentFile.entries.indices.filter { idx ->
                    val e = currentFile.entries[idx]
                    e.prevParagraphHash == targetQHash &&
                        e.paragraphHash == targetPHash &&
                        e.utteranceHash == targetUHash &&
                        (chapterIndexHint < 0 || e.chapterIndex < 0 || e.chapterIndex == chapterIndexHint)
                }
                if (tripleHits.isNotEmpty()) {
                    targetIndices.addAll(tripleHits)
                }
            }

            // 2. 次高精度：双指纹 (pHash, uHash) 匹配（多章/独立短句必须同章精确锁定，防止误改全书）
            if (targetIndices.isEmpty() && targetPHash.isNotEmpty() && targetUHash.isNotEmpty()) {
                val allPairHits = currentFile.entries.indices.filter { idx ->
                    val e = currentFile.entries[idx]
                    e.paragraphHash == targetPHash && e.utteranceHash == targetUHash
                }
                if (allPairHits.isNotEmpty()) {
                    val distinctChapters = allPairHits.asSequence()
                        .map { currentFile.entries[it].chapterIndex }
                        .distinct()
                        .take(2)
                        .count()
                    if (chapterIndexHint >= 0) {
                        val sameChapHits = allPairHits.filter { currentFile.entries[it].chapterIndex == chapterIndexHint }
                        if (sameChapHits.size == 1 || (sameChapHits.isNotEmpty() && !isShortStandalone)) {
                            targetIndices.addAll(sameChapHits)
                        }
                    } else if (!isShortStandalone && distinctChapters <= 1 && allPairHits.size == 1) {
                        targetIndices.addAll(allPairHits)
                    }
                }
            }

            // 3. 文本 / 单台词指纹兜底：严格要求规范长度 >= 4，避免“嗯/啊/好”在无段落锚定时覆盖全书
            if (targetIndices.isEmpty() && canonicalLen >= 4) {
                val weakHits = currentFile.entries.indices.filter { idx ->
                    val entry = currentFile.entries[idx]
                    val sameExact = exactKey.isNotEmpty() && entry.utterance.isNotEmpty() &&
                        normalizeExactUtterance(entry.utterance) == exactKey
                    val sameUHash = targetUHash.isNotEmpty() && entry.utteranceHash == targetUHash
                    val sameFuzzy = !sameExact && fuzzyKey.length >= 4 && entry.utterance.isNotEmpty() &&
                        normalizeFuzzyUtterance(entry.utterance) == fuzzyKey
                    val chapterMatches = chapterIndexHint < 0 || entry.chapterIndex < 0 ||
                        kotlin.math.abs(entry.chapterIndex - chapterIndexHint) <= 1
                    val paraCompatible = targetPHash.isEmpty() || entry.paragraphHash.isEmpty() ||
                        entry.paragraphHash == targetPHash || canonicalLen >= 6
                    (sameExact || sameUHash || sameFuzzy) && chapterMatches && paraCompatible
                }
                if (chapterIndexHint >= 0) {
                    val exactChapHits = weakHits.filter { currentFile.entries[it].chapterIndex == chapterIndexHint }
                    targetIndices.addAll(if (exactChapHits.isNotEmpty()) exactChapHits else weakHits)
                } else if (weakHits.size == 1) {
                    targetIndices.addAll(weakHits)
                }
            }

            if (targetIndices.isEmpty()) return@withContext false

            val updatedEntries = currentFile.entries.mapIndexed { idx, entry ->
                if (idx in targetIndices) {
                    entry.copy(
                        speaker = targetSpk,
                        segmentType = segmentType,
                        confidence = 1.0,
                        source = "HUMAN_CORRECTED"
                    )
                } else {
                    entry
                }
            }
            writeToDisk(
                normBook = normBook,
                scriptFile = currentFile.copy(
                    updatedAtEpochMs = System.currentTimeMillis(),
                    entries = updatedEntries
                )
            )
            true
        }
    }

    /**
     * 导出兼容 v1 标准 JSON（供旧工具或需要完整显式字段场景使用）。
     */
    fun exportJson(bookTitle: String): String? {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return null
        val file = getOrLoadBucket(normBook).file ?: return null
        if (file.entries.isEmpty()) return null
        val v1Compat = file.copy(schemaVersion = BookScriptFile.CURRENT_SCHEMA_VERSION)
        return prettyJson.encodeToString(v1Compat)
    }

    /**
     * 导出 v2 超紧凑 JSON（说话人字典 + 按章分组 + 省略默认值，优先使用指纹元组最小化体积）。
     */
    fun exportV2Json(bookTitle: String, preferFingerprintOnly: Boolean = true): String? {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return null
        val file = getOrLoadBucket(normBook).file ?: return null
        if (file.entries.isEmpty() && file.cleanDirectives.isEmpty()) return null
        return encodeV2CompactJson(file, preferFingerprintOnly = preferFingerprintOnly)
    }

    /**
     * 导出 v2 超紧凑 GZIP 压缩字节流（`.json.gz`，体积比 v1 缩小 10~30 倍）。
     */
    fun exportV2GzipBytes(bookTitle: String, preferFingerprintOnly: Boolean = true): ByteArray? {
        val v2Text = exportV2Json(bookTitle, preferFingerprintOnly = preferFingerprintOnly) ?: return null
        return gzipCompress(v2Text.toByteArray(Charsets.UTF_8))
    }

    suspend fun importJson(
        rawJson: String,
        targetBookTitleOverride: String? = null,
        overwriteExisting: Boolean = true
    ): BookScriptStats {
        return importJsonDetailed(
            rawJson = rawJson,
            targetBookTitleOverride = targetBookTitleOverride,
            overwriteExisting = overwriteExisting
        ).stats
    }

    /**
     * 支持自动识别 GZIP 压缩流或 UTF-8 明文 JSON（同时兼容 v1 与 v2），并返回含表外角色统计的详细导入报告。
     */
    suspend fun importBytesDetailed(
        rawBytes: ByteArray,
        targetBookTitleOverride: String? = null,
        overwriteExisting: Boolean = true
    ): BookScriptImportResult = withContext(Dispatchers.IO) {
        require(rawBytes.isNotEmpty()) { "剧本文件内容为空" }
        val text = if (isGzipBytes(rawBytes)) {
            gzipDecompress(rawBytes).toString(Charsets.UTF_8)
        } else {
            rawBytes.toString(Charsets.UTF_8)
        }
        importJsonDetailed(
            rawJson = text,
            targetBookTitleOverride = targetBookTitleOverride,
            overwriteExisting = overwriteExisting
        )
    }

    suspend fun importJsonDetailed(
        rawJson: String,
        targetBookTitleOverride: String? = null,
        overwriteExisting: Boolean = true
    ): BookScriptImportResult = withContext(Dispatchers.IO) {
        val parsed = parseScriptJson(rawJson)
        val targetBook = normalizeBookKey(
            targetBookTitleOverride?.takeIf { it.isNotBlank() } ?: parsed.bookTitle
        )
        require(targetBook.isNotEmpty()) { "无法识别剧本归属书名，请先进入目标书籍或补充 bookTitle / b 字段" }
        require(parsed.entries.isNotEmpty() || parsed.cleanDirectives.isNotEmpty()) {
            "剧本条目与清洗指令均为空（entries / e / c 为 0 条）"
        }

        val speakerCounts = LinkedHashMap<String, Int>()
        for (entry in parsed.entries) {
            val spk = entry.speaker.trim()
            if (spk.isNotEmpty()) {
                speakerCounts[spk] = (speakerCounts[spk] ?: 0) + 1
            }
        }

        mergeAndSave(
            bookTitle = targetBook,
            modelName = parsed.modelName.ifBlank { "ExternalScript" },
            newEntries = parsed.entries,
            overwriteExisting = overwriteExisting,
            newCleanDirectives = parsed.cleanDirectives
        )
        val stats = getStats(targetBook)
        BookScriptImportResult(
            stats = stats,
            importedEntryCount = parsed.entries.size,
            speakerCounts = speakerCounts,
            detectedSchemaVersion = parsed.schemaVersion,
            importedCleanCount = parsed.cleanDirectives.size
        )
    }

    suspend fun deleteScript(bookTitle: String): Boolean = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return@withContext false
        writeMutex.withLock {
            val file = scriptFileFor(normBook)
            val deleted = if (file.exists()) file.delete() else false
            cache[normBook] = EMPTY_BUCKET
            deleted
        }
    }

    /**
     * 当用户在角色表修改角色标准名时，同步更新该书已缓存剧本中的对应说话人名称。
     */
    suspend fun renameSpeaker(
        bookTitle: String,
        oldSpeakerName: String,
        newSpeakerName: String
    ): Int = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        val oldName = oldSpeakerName.trim()
        val newName = newSpeakerName.trim()
        if (normBook.isEmpty() || oldName.isEmpty() || newName.isEmpty() || oldName == newName) {
            return@withContext 0
        }
        writeMutex.withLock {
            val currentFile = readFromDisk(normBook) ?: return@withContext 0
            var changed = 0
            val updated = currentFile.entries.map { entry ->
                if (entry.speaker == oldName) {
                    changed++
                    entry.copy(speaker = newName)
                } else {
                    entry
                }
            }
            if (changed == 0) return@withContext 0
            writeToDisk(
                normBook = normBook,
                scriptFile = currentFile.copy(
                    updatedAtEpochMs = System.currentTimeMillis(),
                    entries = updated
                )
            )
            changed
        }
    }

    private fun getOrLoadBucket(normBook: String): ScriptBucket {
        cache[normBook]?.let { return it }
        val loaded = readFromDisk(normBook)
        val bucket = if (loaded == null) {
            EMPTY_BUCKET
        } else {
            val fileSize = runCatching { scriptFileFor(normBook).length() }.getOrDefault(0L)
            buildBucket(loaded, fileSize)
        }
        cache[normBook] = bucket
        return bucket
    }

    private fun readFromDisk(normBook: String): BookScriptFile? {
        val file = scriptFileFor(normBook)
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            val bytes = file.readBytes()
            val raw = if (isGzipBytes(bytes)) {
                gzipDecompress(bytes).toString(Charsets.UTF_8)
            } else {
                bytes.toString(Charsets.UTF_8)
            }
            parseScriptJson(raw)
        }.getOrNull()
    }

    private fun writeToDisk(normBook: String, scriptFile: BookScriptFile) {
        val target = scriptFileFor(normBook)
        val tmp = File(scriptsDir, "${target.name}.tmp")
        // 本地落盘采用 v2 紧凑格式（若条目带原文则保留原文以便导出 v1 兼容；纯指纹条目只存指纹）
        val text = encodeV2CompactJson(scriptFile, preferFingerprintOnly = false)
        tmp.writeText(text, Charsets.UTF_8)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
        cache[normBook] = buildBucket(scriptFile, target.length())
    }

    private fun buildBucket(scriptFile: BookScriptFile, fileSize: Long): ScriptBucket {
        val prevPairMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size / 2 + 16)
        val pairMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        val uHashMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        val exactMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        val fuzzyMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)

        for (rawEntry in scriptFile.entries) {
            val entry = normalizeEntryForStorage(rawEntry) ?: continue
            if (entry.prevParagraphHash.isNotEmpty() &&
                entry.paragraphHash.isNotEmpty() &&
                entry.utteranceHash.isNotEmpty()
            ) {
                val tk = "${entry.prevParagraphHash}|${entry.paragraphHash}|${entry.utteranceHash}"
                prevPairMap.getOrPut(tk) { ArrayList(2) }.add(entry)
            }
            if (entry.paragraphHash.isNotEmpty() && entry.utteranceHash.isNotEmpty()) {
                val pk = "${entry.paragraphHash}|${entry.utteranceHash}"
                pairMap.getOrPut(pk) { ArrayList(2) }.add(entry)
            }
            if (entry.utteranceHash.isNotEmpty()) {
                uHashMap.getOrPut(entry.utteranceHash) { ArrayList(2) }.add(entry)
            }
            if (entry.utterance.isNotEmpty()) {
                val exactKey = normalizeExactUtterance(entry.utterance)
                if (exactKey.isNotEmpty()) {
                    exactMap.getOrPut(exactKey) { ArrayList(2) }.add(entry)
                }
                val fuzzyKey = normalizeFuzzyUtterance(entry.utterance)
                if (fuzzyKey.length >= 4) {
                    fuzzyMap.getOrPut(fuzzyKey) { ArrayList(2) }.add(entry)
                }
            }
        }
        val cleanMap = HashMap<String, ScriptCleanDirective>(scriptFile.cleanDirectives.size)
        for ((k, v) in scriptFile.cleanDirectives) {
            val nk = k.trim().lowercase()
            if (isParagraphFingerprint(nk)) cleanMap[nk] = v
        }
        return ScriptBucket(
            file = scriptFile,
            fileSizeBytes = fileSize,
            prevPairHashIndex = prevPairMap,
            pairHashIndex = pairMap,
            utteranceHashIndex = uHashMap,
            exactIndex = exactMap,
            fuzzyIndex = fuzzyMap,
            cleanDirectiveIndex = cleanMap
        )
    }

    private fun countDistinctSpeakersUpTo2(entries: List<BookScriptEntry>): Int {
        var first: String? = null
        for (e in entries) {
            if (first == null) {
                first = e.speaker
            } else if (e.speaker != first) {
                return 2
            }
        }
        return if (first == null) 0 else 1
    }

    private fun countDistinctChaptersUpTo2(entries: List<BookScriptEntry>): Int {
        var first = Int.MIN_VALUE
        for (e in entries) {
            if (first == Int.MIN_VALUE) {
                first = e.chapterIndex
            } else if (e.chapterIndex != first) {
                return 2
            }
        }
        return if (first == Int.MIN_VALUE) 0 else 1
    }

    private fun filterByParagraphCompatibility(
        rawList: List<BookScriptEntry>,
        candidatePHashes: List<String>,
        canonicalLen: Int
    ): List<BookScriptEntry> {
        if (candidatePHashes.isEmpty()) return rawList
        return rawList.filter { entry ->
            entry.paragraphHash.isEmpty() ||
                entry.paragraphHash in candidatePHashes ||
                canonicalLen >= 6
        }
    }

    private fun pickEntryWithConflictGuard(
        candidates: List<BookScriptEntry>,
        distinctSpeakers: Int,
        canonicalLen: Int,
        chapterIndexHint: Int?,
        requireMinLenWhenNoParagraphMatch: Boolean
    ): BookScriptEntry? {
        if (candidates.isEmpty()) return null
        if (requireMinLenWhenNoParagraphMatch && canonicalLen < 4) return null
        if (distinctSpeakers <= 1) {
            if (canonicalLen < 4 && chapterIndexHint != null && chapterIndexHint >= 0) {
                val sameChap = candidates.filter { it.chapterIndex == chapterIndexHint }
                return if (sameChap.isNotEmpty()) pickBestEntry(sameChap, chapterIndexHint) else null
            }
            if (canonicalLen < 4) return null
            return pickBestEntry(candidates, chapterIndexHint)
        }
        // 多说话人冲突：必须具备有效章号且精确同章唯一说话人，绝不跨章吸取
        if (chapterIndexHint == null || chapterIndexHint < 0) return null
        val sameChap = candidates.filter { it.chapterIndex == chapterIndexHint }
        if (sameChap.isEmpty() || countDistinctSpeakersUpTo2(sameChap) > 1) return null
        return sameChap.firstOrNull { it.source == "HUMAN_CORRECTED" } ?: sameChap.first()
    }

    private fun pickBestEntry(
        candidates: List<BookScriptEntry>,
        chapterIndexHint: Int?
    ): BookScriptEntry? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        if (chapterIndexHint != null && chapterIndexHint >= 0) {
            return candidates.minByOrNull { entry ->
                val dist = if (entry.chapterIndex >= 0) kotlin.math.abs(entry.chapterIndex - chapterIndexHint) else Int.MAX_VALUE / 2
                dist * 10 - (if (entry.source == "HUMAN_CORRECTED") 5 else 0)
            }
        }
        return candidates.firstOrNull { it.source == "HUMAN_CORRECTED" } ?: candidates.first()
    }

    private fun scriptFileFor(normBook: String): File {
        return File(scriptsDir, "${sha256Prefix16(normBook)}.json")
    }

    private fun normalizeEntryForStorage(entry: BookScriptEntry): BookScriptEntry? {
        val spk = entry.speaker.trim()
        if (spk.isEmpty()) return null
        val cleanUtt = normalizeExactUtterance(entry.utterance)
        val cleanPHash = entry.paragraphHash.trim().lowercase().takeIf { isParagraphFingerprint(it) }.orEmpty()
        val cleanUHash = entry.utteranceHash.trim().lowercase().takeIf { isUtteranceFingerprint(it) }.orEmpty().ifEmpty {
            if (cleanUtt.isNotEmpty()) utteranceFingerprint(cleanUtt) else ""
        }
        val cleanQHash = entry.prevParagraphHash.trim().lowercase().takeIf { isPrevParagraphFingerprint(it) }.orEmpty()
        if (cleanUtt.isEmpty() && cleanUHash.isEmpty()) return null
        val normType = when (entry.segmentType.trim().uppercase()) {
            "THOUGHT", "T", "1" -> "THOUGHT"
            else -> "DIALOGUE"
        }
        return entry.copy(
            utterance = cleanUtt,
            speaker = spk,
            segmentType = normType,
            confidence = entry.confidence.coerceIn(0.0, 1.0),
            source = entry.source.trim().ifEmpty { "EXTERNAL_SCRIPT" },
            paragraphHash = cleanPHash,
            utteranceHash = cleanUHash,
            prevParagraphHash = cleanQHash
        )
    }

    private fun entryCompositeKey(entry: BookScriptEntry): String {
        val qPart = entry.prevParagraphHash.ifEmpty { "-" }
        val pPart = entry.paragraphHash.ifEmpty { "-" }
        val uPart = entry.utteranceHash.ifEmpty { normalizeExactUtterance(entry.utterance) }
        return "${entry.chapterIndex}|$qPart|$pPart|$uPart"
    }

    /**
     * 统一解析 v1 JSON、v2 紧凑 JSON 以及网页 AI 直出的极简行式文本（TSV）：
     * - v2 支持说话人字典 `s` + 按章分组 `e`，每条兼容：
     *   1) 指纹元组：`["p<11hex>", "u<11hex>", speakerIdxOrName, optionalType(0/1|"D"/"T"), optionalConf, optionalSource]`
     *   2) 单指纹元组：`["u<11hex>", speakerIdxOrName, optionalType, optionalConf, optionalSource]`
     *   3) 原文元组：`["台词原文", speakerIdxOrName, optionalType, optionalPHash, optionalConf, optionalSource]`
     * - 极简行式文本（TSV，供网页聊天框直出）：
     *   支持可选头 `# book: 书名` / `# model: 模型名`，正文每行支持：
     *   - `章号<TAB>p指纹<TAB>u指纹<TAB>说话人[<TAB>T/D]`
     *   - `p指纹<TAB>u指纹<TAB>说话人[<TAB>T/D]`
     *   - `章号<TAB>台词原文<TAB>说话人[<TAB>T/D]`
     * - v1 兼容标准 `BookScriptFile`。
     */
    internal fun parseScriptJson(rawJson: String): BookScriptFile {
        val trimmed = rawJson.trim().trimStart('\uFEFF')
        require(trimmed.isNotEmpty()) { "剧本文件内容为空" }
        if (!trimmed.startsWith("{")) {
            return parseLineTsvScript(trimmed)
        }
        val rootEl = compactJson.parseToJsonElement(trimmed)
        val rootObj = rootEl as? JsonObject
            ?: throw IllegalArgumentException("剧本 JSON 顶层必须是对象")

        val v2Version = (rootObj["v"] as? JsonPrimitive)?.intOrNull
        val v1Version = (rootObj["schemaVersion"] as? JsonPrimitive)?.intOrNull
        val detectedVersion = v2Version ?: v1Version ?: if (rootObj.containsKey("e") || rootObj.containsKey("c")) 2 else 1
        require(detectedVersion <= BookScriptFile.V2_SCHEMA_VERSION) {
            "不支持的剧本格式版本：version=$detectedVersion（当前最高支持 v${BookScriptFile.V2_SCHEMA_VERSION}）"
        }

        if (detectedVersion >= 2 || ((rootObj.containsKey("e") || rootObj.containsKey("c")) && !rootObj.containsKey("entries"))) {
            return parseV2Object(rootObj)
        }

        val v1 = compactJson.decodeFromString<BookScriptFile>(trimmed)
        val normalized = v1.entries.mapNotNull { normalizeEntryForStorage(it) }
        return v1.copy(
            schemaVersion = BookScriptFile.CURRENT_SCHEMA_VERSION,
            entries = normalized
        )
    }

    private fun parseLineTsvScript(rawText: String): BookScriptFile {
        var bookTitle = ""
        var modelName = "AI_TSV"
        val entries = ArrayList<BookScriptEntry>(128)
        val cleanDirectives = LinkedHashMap<String, ScriptCleanDirective>()

        for (rawLine in rawText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                val body = line.removePrefix("#").trim()
                val colon = body.indexOfAny(charArrayOf(':', '：'))
                if (colon > 0) {
                    val key = body.substring(0, colon).trim().lowercase()
                    val value = body.substring(colon + 1).trim()
                    when (key) {
                        "book", "b", "booktitle", "书名" -> if (value.isNotEmpty()) bookTitle = value
                        "model", "m", "modelname", "模型" -> if (value.isNotEmpty()) modelName = value
                    }
                }
                continue
            }

            val cols = if (line.contains('\t')) {
                line.split('\t').map { it.trim() }
            } else {
                line.split(Regex("\\s+")).map { it.trim() }
            }.filter { it.isNotEmpty() }
            if (cols.size < 2) continue

            val c0 = cols[0]
            val c1 = cols[1]

            // 清洗指令行：
            //   - pHash<TAB>KEEP|SKIP|DEL:...|SET:...
            //   - chapOrNId<TAB>pHash<TAB>KEEP|SKIP|DEL:...|SET:...
            if (isParagraphFingerprint(c0) && !isUtteranceFingerprint(c1)) {
                val cmdText = cols.drop(1).joinToString(" ")
                val dir = parseCleanDirectiveToken(cmdText, "EXTERNAL_TSV")
                if (dir != null) {
                    cleanDirectives[c0.lowercase()] = dir
                    continue
                }
            }
            if (cols.size >= 3 && isParagraphFingerprint(c1) && !isUtteranceFingerprint(cols[2])) {
                val cmdText = cols.drop(2).joinToString(" ")
                val dir = parseCleanDirectiveToken(cmdText, "EXTERNAL_TSV")
                if (dir != null) {
                    cleanDirectives[c1.lowercase()] = dir
                    continue
                }
            }
            if (cols.size < 3) continue
            val trailingQHash = cols.drop(2).firstOrNull { isPrevParagraphFingerprint(it) }?.lowercase().orEmpty()
            val cleanCols = if (trailingQHash.isNotEmpty()) {
                cols.filterNot { isPrevParagraphFingerprint(it) }
            } else {
                cols
            }
            if (cleanCols.size < 3) continue
            val k0 = cleanCols[0]
            val k1 = cleanCols[1]

            val entry = when {
                // 形态1: pHash uHash speaker [T/D] [qHash]
                isParagraphFingerprint(k0) && isUtteranceFingerprint(k1) -> {
                    val spk = cleanCols[2]
                    val segType = parseSegmentTypeToken(cleanCols.getOrNull(3))
                    BookScriptEntry(
                        chapterIndex = 0,
                        utterance = "",
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        paragraphHash = k0.lowercase(),
                        utteranceHash = k1.lowercase(),
                        prevParagraphHash = trailingQHash
                    )
                }
                // 形态2: chapOrId pHash uHash speaker [T/D] [qHash]
                cleanCols.size >= 4 && isParagraphFingerprint(k1) && isUtteranceFingerprint(cleanCols[2]) -> {
                    val chapIdx = parseChapterToken(k0)
                    val spk = cleanCols[3]
                    val segType = parseSegmentTypeToken(cleanCols.getOrNull(4))
                    BookScriptEntry(
                        chapterIndex = chapIdx,
                        utterance = "",
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        paragraphHash = k1.lowercase(),
                        utteranceHash = cleanCols[2].lowercase(),
                        prevParagraphHash = trailingQHash
                    )
                }
                // 形态3: chapOrId uHash speaker [T/D] [qHash]
                isUtteranceFingerprint(k1) -> {
                    val chapIdx = parseChapterToken(k0)
                    val spk = cleanCols[2]
                    val segType = parseSegmentTypeToken(cleanCols.getOrNull(3))
                    BookScriptEntry(
                        chapterIndex = chapIdx,
                        utterance = "",
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        utteranceHash = k1.lowercase(),
                        prevParagraphHash = trailingQHash
                    )
                }
                // 形态4: chapIdx utterance speaker [T/D] [qHash]
                else -> {
                    val chapIdx = parseChapterToken(k0)
                    val utt = normalizeExactUtterance(k1)
                    val spk = cleanCols[2]
                    val segType = parseSegmentTypeToken(cleanCols.getOrNull(3))
                    if (utt.isEmpty()) null else BookScriptEntry(
                        chapterIndex = chapIdx,
                        utterance = utt,
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        utteranceHash = utteranceFingerprint(utt),
                        prevParagraphHash = trailingQHash
                    )
                }
            }
            if (entry != null) {
                normalizeEntryForStorage(entry)?.let { entries.add(it) }
            }
        }

        require(entries.isNotEmpty() || cleanDirectives.isNotEmpty()) {
            "未能解析出有效剧本条目或清洗指令（支持 v2 JSON、v1 JSON、.json.gz 及行式 TSV）"
        }
        return BookScriptFile(
            schemaVersion = BookScriptFile.V2_SCHEMA_VERSION,
            bookTitle = bookTitle,
            updatedAtEpochMs = System.currentTimeMillis(),
            modelName = modelName,
            entries = entries,
            cleanDirectives = cleanDirectives
        )
    }

    private fun parseChapterToken(token: String): Int {
        val clean = token.trim().removePrefix("#")
        val head = clean.substringBefore('.').substringBefore('#')
        return head.toIntOrNull()?.coerceAtLeast(0) ?: 0
    }

    private fun parseSegmentTypeToken(token: String?): String {
        return when (token?.trim()?.uppercase()) {
            "1", "T", "THOUGHT" -> "THOUGHT"
            else -> "DIALOGUE"
        }
    }

    private fun parseV2Object(root: JsonObject): BookScriptFile {
        val bookTitle = root.str("b").ifBlank { root.str("bookTitle") }
        val modelName = root.str("m").ifBlank { root.str("modelName") }
        val updatedAt = root.longVal("t", root.longVal("updatedAtEpochMs", System.currentTimeMillis()))
        val defaultSource = root.str("d").ifBlank { root.str("defaultSource").ifBlank { "EXTERNAL_V2" } }
        val defaultConfidence = root.doubleVal("cf", 0.95).coerceIn(0.0, 1.0)

        val speakers = (root["s"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonPrimitive)?.contentOrNull?.trim()
        }.orEmpty()

        val entriesMapObj = root["e"] as? JsonObject
        val cleanMapObj = root["c"] as? JsonObject
        if (entriesMapObj == null && cleanMapObj == null) {
            throw IllegalArgumentException("v2 剧本缺少条目映射字段 `e` 或清洗指令字段 `c`")
        }

        val parsedEntries = ArrayList<BookScriptEntry>(256)
        if (entriesMapObj != null) {
            for ((chapKey, chapVal) in entriesMapObj) {
                val chapterIdx = chapKey.trim().toIntOrNull() ?: 0
                val rows = chapVal as? JsonArray ?: continue
                for (rowEl in rows) {
                    val arr = rowEl as? JsonArray ?: continue
                    if (arr.size < 2) continue
                    val firstStr = (arr[0] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (firstStr.isEmpty()) continue

                    val secondEl = arr[1]
                    val secondStr = (secondEl as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val isPairFingerprintTuple = arr.size >= 3 &&
                        isParagraphFingerprint(firstStr) &&
                        isUtteranceFingerprint(secondStr)

                    val entry = if (isPairFingerprintTuple) {
                        val speaker = resolveSpeakerRef(arr[2], speakers)
                        if (speaker.isEmpty()) continue
                        val (tail, prevPHash) = extractOptionalPrevHash(arr, fromIndex = 3)
                        val segType = parseSegmentTypeEl(tail.getOrNull(0))
                        val conf = (tail.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: defaultConfidence
                        val src = (tail.getOrNull(2) as? JsonPrimitive)?.contentOrNull?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: defaultSource
                        BookScriptEntry(
                            chapterIndex = chapterIdx,
                            utterance = "",
                            speaker = speaker,
                            segmentType = segType,
                            confidence = conf,
                            source = src,
                            paragraphHash = firstStr.lowercase(),
                            utteranceHash = secondStr.lowercase(),
                            prevParagraphHash = prevPHash
                        )
                    } else if (isUtteranceFingerprint(firstStr)) {
                        val speaker = resolveSpeakerRef(secondEl, speakers)
                        if (speaker.isEmpty()) continue
                        val (tail, prevPHash) = extractOptionalPrevHash(arr, fromIndex = 2)
                        val segType = parseSegmentTypeEl(tail.getOrNull(0))
                        val conf = (tail.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: defaultConfidence
                        val src = (tail.getOrNull(2) as? JsonPrimitive)?.contentOrNull?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: defaultSource
                        BookScriptEntry(
                            chapterIndex = chapterIdx,
                            utterance = "",
                            speaker = speaker,
                            segmentType = segType,
                            confidence = conf,
                            source = src,
                            paragraphHash = "",
                            utteranceHash = firstStr.lowercase(),
                            prevParagraphHash = prevPHash
                        )
                    } else {
                        // 原文元组：["台词原文", speakerIdxOrName, optionalType, optionalPHash, optionalConf, optionalSource, optionalQHash]
                        val speaker = resolveSpeakerRef(secondEl, speakers)
                        if (speaker.isEmpty()) continue
                        val (tail, prevPHash) = extractOptionalPrevHash(arr, fromIndex = 2)
                        val segType = parseSegmentTypeEl(tail.getOrNull(0))
                        val pHashCandidate = (tail.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        val pHash = if (isParagraphFingerprint(pHashCandidate)) pHashCandidate.lowercase() else ""
                        val conf = (tail.getOrNull(2) as? JsonPrimitive)?.doubleOrNull ?: defaultConfidence
                        val src = (tail.getOrNull(3) as? JsonPrimitive)?.contentOrNull?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: defaultSource
                        val cleanUtt = normalizeExactUtterance(firstStr)
                        if (cleanUtt.isEmpty()) continue
                        BookScriptEntry(
                            chapterIndex = chapterIdx,
                            utterance = cleanUtt,
                            speaker = speaker,
                            segmentType = segType,
                            confidence = conf,
                            source = src,
                            paragraphHash = pHash,
                            utteranceHash = utteranceFingerprint(cleanUtt),
                            prevParagraphHash = prevPHash
                        )
                    }
                    normalizeEntryForStorage(entry)?.let { parsedEntries.add(it) }
                }
            }
        }

        val parsedClean = LinkedHashMap<String, ScriptCleanDirective>()
        if (cleanMapObj != null) {
            for ((rawKey, el) in cleanMapObj) {
                val pHash = rawKey.trim().lowercase()
                if (!isParagraphFingerprint(pHash)) continue
                parseCleanDirectiveElement(el, defaultSource)?.let { parsedClean[pHash] = it }
            }
        }

        return BookScriptFile(
            schemaVersion = BookScriptFile.V2_SCHEMA_VERSION,
            bookTitle = bookTitle,
            updatedAtEpochMs = updatedAt,
            modelName = modelName,
            entries = parsedEntries,
            cleanDirectives = parsedClean
        )
    }

    private fun parseCleanDirectiveElement(el: JsonElement, defaultSource: String): ScriptCleanDirective? {
        if (el is JsonPrimitive) {
            return parseCleanDirectiveToken(el.contentOrNull.orEmpty(), defaultSource)
        }
        if (el is JsonArray && el.isNotEmpty()) {
            val tag = (el[0] as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase().orEmpty()
            return when (tag) {
                "K", "KEEP" -> ScriptCleanDirective(action = NoiseAction.KEEP, source = defaultSource)
                "S", "SKIP" -> ScriptCleanDirective(action = NoiseAction.SKIP, source = defaultSource)
                "D", "DEL", "DELETE", "TRIM" -> {
                    val subs = el.drop(1).mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                        .filter { it.isNotEmpty() }
                    if (subs.isEmpty()) null else ScriptCleanDirective(
                        action = NoiseAction.TRIM,
                        deleteSubstrings = subs,
                        source = defaultSource
                    )
                }
                "R", "SET", "REPLACE" -> {
                    val rep = (el.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (rep.isEmpty()) {
                        ScriptCleanDirective(action = NoiseAction.SKIP, source = defaultSource)
                    } else {
                        ScriptCleanDirective(
                            action = NoiseAction.TRIM,
                            replacementText = rep,
                            source = defaultSource
                        )
                    }
                }
                else -> null
            }
        }
        return null
    }

    private fun parseCleanDirectiveToken(raw: String, source: String): ScriptCleanDirective? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val up = t.uppercase()
        return when {
            up == "K" || up == "KEEP" -> ScriptCleanDirective(action = NoiseAction.KEEP, source = source)
            up == "S" || up == "SKIP" -> ScriptCleanDirective(action = NoiseAction.SKIP, source = source)
            up.startsWith("DEL:") || up.startsWith("TRIM:") -> {
                val payload = t.substringAfter(':').trim()
                val subs = payload.split("||").map { it.trim() }.filter { it.isNotEmpty() }
                if (subs.isEmpty()) null else ScriptCleanDirective(
                    action = NoiseAction.TRIM,
                    deleteSubstrings = subs,
                    source = source
                )
            }
            up.startsWith("SET:") || up.startsWith("REPLACE:") -> {
                val payload = t.substringAfter(':').trim()
                if (payload.isEmpty()) {
                    ScriptCleanDirective(action = NoiseAction.SKIP, source = source)
                } else {
                    ScriptCleanDirective(action = NoiseAction.TRIM, replacementText = payload, source = source)
                }
            }
            else -> null
        }
    }

    internal fun encodeV2CompactJson(
        scriptFile: BookScriptFile,
        preferFingerprintOnly: Boolean = true
    ): String {
        val speakerIndexMap = LinkedHashMap<String, Int>()
        val speakerList = ArrayList<String>()
        val defaultSource = scriptFile.entries
            .groupingBy { it.source.ifBlank { "EXTERNAL_V2" } }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key ?: "EXTERNAL_V2"

        fun indexOfSpeaker(name: String): Int {
            return speakerIndexMap.getOrPut(name) {
                val idx = speakerList.size
                speakerList.add(name)
                idx
            }
        }

        val grouped = scriptFile.entries
            .mapNotNull { normalizeEntryForStorage(it) }
            .groupBy { it.chapterIndex }
            .toSortedMap()

        val root = buildJsonObject {
            put("v", BookScriptFile.V2_SCHEMA_VERSION)
            put("b", scriptFile.bookTitle)
            if (scriptFile.modelName.isNotBlank()) put("m", scriptFile.modelName)
            put("t", scriptFile.updatedAtEpochMs)
            if (defaultSource != "EXTERNAL_V2") put("d", defaultSource)

            val chapterObj = buildJsonObject {
                for ((chapIdx, list) in grouped) {
                    put(chapIdx.toString(), buildJsonArray {
                        for (entry in list) {
                            val spkIdx = indexOfSpeaker(entry.speaker)
                            val isThought = entry.segmentType == "THOUGHT"
                            val customConf = kotlin.math.abs(entry.confidence - 0.95) > 0.04
                            val customSrc = entry.source != defaultSource
                            val useFingerprintTuple = (preferFingerprintOnly || entry.utterance.isEmpty()) &&
                                entry.utteranceHash.isNotEmpty()

                            add(buildJsonArray {
                                if (useFingerprintTuple && entry.paragraphHash.isNotEmpty()) {
                                    add(JsonPrimitive(entry.paragraphHash))
                                    add(JsonPrimitive(entry.utteranceHash))
                                    add(JsonPrimitive(spkIdx))
                                    if (isThought || customConf || customSrc) {
                                        add(JsonPrimitive(if (isThought) 1 else 0))
                                    }
                                    if (customConf || customSrc) {
                                        add(JsonPrimitive(round2(entry.confidence)))
                                    }
                                    if (customSrc) {
                                        add(JsonPrimitive(entry.source))
                                    }
                                    if (entry.prevParagraphHash.isNotEmpty()) {
                                        add(JsonPrimitive(entry.prevParagraphHash))
                                    }
                                } else if (useFingerprintTuple) {
                                    add(JsonPrimitive(entry.utteranceHash))
                                    add(JsonPrimitive(spkIdx))
                                    if (isThought || customConf || customSrc) {
                                        add(JsonPrimitive(if (isThought) 1 else 0))
                                    }
                                    if (customConf || customSrc) {
                                        add(JsonPrimitive(round2(entry.confidence)))
                                    }
                                    if (customSrc) {
                                        add(JsonPrimitive(entry.source))
                                    }
                                    if (entry.prevParagraphHash.isNotEmpty()) {
                                        add(JsonPrimitive(entry.prevParagraphHash))
                                    }
                                } else {
                                    add(JsonPrimitive(entry.utterance))
                                    add(JsonPrimitive(spkIdx))
                                    if (isThought || entry.paragraphHash.isNotEmpty() || customConf || customSrc) {
                                        add(JsonPrimitive(if (isThought) 1 else 0))
                                    }
                                    if (entry.paragraphHash.isNotEmpty() || customConf || customSrc) {
                                        add(JsonPrimitive(entry.paragraphHash))
                                    }
                                    if (customConf || customSrc) {
                                        add(JsonPrimitive(round2(entry.confidence)))
                                    }
                                    if (customSrc) {
                                        add(JsonPrimitive(entry.source))
                                    }
                                    if (entry.prevParagraphHash.isNotEmpty()) {
                                        add(JsonPrimitive(entry.prevParagraphHash))
                                    }
                                }
                            })
                        }
                    })
                }
            }

            put("s", buildJsonArray {
                speakerList.forEach { add(JsonPrimitive(it)) }
            })
            put("e", chapterObj)
            if (scriptFile.cleanDirectives.isNotEmpty()) {
                put("c", buildJsonObject {
                    for ((pHash, dir) in scriptFile.cleanDirectives.toSortedMap()) {
                        val normKey = pHash.trim().lowercase()
                        if (!isParagraphFingerprint(normKey)) continue
                        when (dir.action) {
                            NoiseAction.KEEP -> put(normKey, "K")
                            NoiseAction.SKIP -> put(normKey, "S")
                            NoiseAction.TRIM -> {
                                val rep = dir.replacementText?.trim()
                                if (!rep.isNullOrEmpty()) {
                                    put(normKey, buildJsonArray {
                                        add(JsonPrimitive("R"))
                                        add(JsonPrimitive(rep))
                                    })
                                } else if (dir.deleteSubstrings.isNotEmpty()) {
                                    put(normKey, buildJsonArray {
                                        add(JsonPrimitive("D"))
                                        dir.deleteSubstrings.filter { it.isNotBlank() }.forEach { add(JsonPrimitive(it)) }
                                    })
                                }
                            }
                        }
                    }
                })
            }
        }
        return compactJson.encodeToString(JsonObject.serializer(), root)
    }

    /** 从元组尾随可选字段中无损剥离 `q<11hex>` 前一段指纹，其余元素保持原顺序以 100% 兼容旧版解析。 */
    private fun extractOptionalPrevHash(arr: JsonArray, fromIndex: Int): Pair<List<JsonElement>, String> {
        if (fromIndex >= arr.size) return emptyList<JsonElement>() to ""
        var prevHash = ""
        val remaining = ArrayList<JsonElement>(arr.size - fromIndex)
        for (i in fromIndex until arr.size) {
            val el = arr[i]
            val prim = el as? JsonPrimitive
            val token = if (prim != null && prim.isString) prim.contentOrNull?.trim().orEmpty() else ""
            if (prevHash.isEmpty() && isPrevParagraphFingerprint(token)) {
                prevHash = token.lowercase()
            } else {
                remaining.add(el)
            }
        }
        return remaining to prevHash
    }

    private fun resolveSpeakerRef(el: JsonElement, speakers: List<String>): String {
        val prim = el as? JsonPrimitive ?: return ""
        if (!prim.isString) {
            val idx = prim.intOrNull
            if (idx != null && idx in speakers.indices) return speakers[idx]
        }
        val str = prim.contentOrNull?.trim().orEmpty()
        val idxFromStr = str.toIntOrNull()
        if (idxFromStr != null && idxFromStr in speakers.indices && speakers.isNotEmpty() && !prim.isString) {
            return speakers[idxFromStr]
        }
        return str
    }

    private fun parseSegmentTypeEl(el: JsonElement?): String {
        val prim = el as? JsonPrimitive ?: return "DIALOGUE"
        val asInt = prim.intOrNull
        if (asInt != null) return if (asInt == 1) "THOUGHT" else "DIALOGUE"
        return when (prim.contentOrNull?.trim()?.uppercase()) {
            "1", "T", "THOUGHT" -> "THOUGHT"
            else -> "DIALOGUE"
        }
    }

    private fun round2(v: Double): Double = kotlin.math.round(v * 100.0) / 100.0

    private fun JsonObject.str(key: String): String {
        val el = this[key] as? JsonPrimitive ?: return ""
        return if (el is JsonNull) "" else el.contentOrNull?.trim().orEmpty()
    }

    private fun JsonObject.longVal(key: String, default: Long): Long {
        val el = this[key] as? JsonPrimitive ?: return default
        return el.longOrNull ?: default
    }

    private fun JsonObject.doubleVal(key: String, default: Double): Double {
        val el = this[key] as? JsonPrimitive ?: return default
        return el.doubleOrNull ?: default
    }

    companion object {
        private val EMPTY_BUCKET = ScriptBucket(
            file = null,
            fileSizeBytes = 0L,
            prevPairHashIndex = emptyMap(),
            pairHashIndex = emptyMap(),
            utteranceHashIndex = emptyMap(),
            exactIndex = emptyMap(),
            fuzzyIndex = emptyMap()
        )

        private val SPACE_REGEX = Regex("\\s+")
        private val QUOTE_SURROUND_REGEX = Regex("""^[“”"「」『』']+|[“”"「」『』']+$""")
        private val FUZZY_PUNCT_REGEX = Regex("""[\s\p{P}\p{S}]""")
        private val PARAGRAPH_FP_REGEX = Regex("""^[pP][0-9a-fA-F]{11}$""")
        private val PREV_PARAGRAPH_FP_REGEX = Regex("""^[qQ][0-9a-fA-F]{11}$""")
        private val UTTERANCE_FP_REGEX = Regex("""^[uU][0-9a-fA-F]{11}$""")

        /**
         * 与 Python / JS 完全跨语言一致的稳定指纹规范化：
         * 仅保留 ASCII 字母数字（转小写）及常用汉字（U+4E00..U+9FFF），彻底屏蔽所有标点、空格、引号与全半角差异。
         */
        fun canonicalForFingerprint(text: String): String {
            if (text.isEmpty()) return ""
            val sb = StringBuilder(text.length)
            for (ch in text) {
                when {
                    ch in 'a'..'z' || ch in '0'..'9' -> sb.append(ch)
                    ch in 'A'..'Z' -> sb.append((ch.code + 32).toChar())
                    ch in '\u4E00'..'\u9FFF' -> sb.append(ch)
                    ch in '\uFF10'..'\uFF19' -> sb.append(('0'.code + (ch.code - 0xFF10)).toChar())
                    ch in '\uFF21'..'\uFF3A' -> sb.append(('a'.code + (ch.code - 0xFF21)).toChar())
                    ch in '\uFF41'..'\uFF5A' -> sb.append(('a'.code + (ch.code - 0xFF41)).toChar())
                }
            }
            return sb.toString()
        }

        /** 12 字符段落指纹 `p` + SHA-256 前 11 位小写十六进制 */
        fun paragraphFingerprint(paragraphText: String): String {
            val base = canonicalForFingerprint(paragraphText).ifEmpty { normalizeExactUtterance(paragraphText) }
            if (base.isEmpty()) return ""
            return "p" + sha256Hex(base).substring(0, 11)
        }

        /** 12 字符前一段指纹 `q` + SHA-256 前 11 位小写十六进制（与 `p` 同算法，用于独立短句上下文消歧） */
        fun prevParagraphFingerprint(prevParagraphText: String): String {
            val base = canonicalForFingerprint(prevParagraphText).ifEmpty { normalizeExactUtterance(prevParagraphText) }
            if (base.isEmpty()) return ""
            return "q" + sha256Hex(base).substring(0, 11)
        }

        /** 12 字符台词指纹 `u` + SHA-256 前 11 位小写十六进制 */
        fun utteranceFingerprint(utteranceText: String): String {
            val base = canonicalForFingerprint(utteranceText).ifEmpty { normalizeExactUtterance(utteranceText) }
            if (base.isEmpty()) return ""
            return "u" + sha256Hex(base).substring(0, 11)
        }

        fun isParagraphFingerprint(token: String): Boolean = PARAGRAPH_FP_REGEX.matches(token)

        fun isPrevParagraphFingerprint(token: String): Boolean = PREV_PARAGRAPH_FP_REGEX.matches(token)

        fun isUtteranceFingerprint(token: String): Boolean = UTTERANCE_FP_REGEX.matches(token)

        internal fun isSameCanonicalFingerprint(fpA: String, fpB: String): Boolean =
            fpA.length == 12 && fpB.length == 12 && fpA.substring(1).equals(fpB.substring(1), ignoreCase = true)

        fun isGzipBytes(bytes: ByteArray): Boolean =
            bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

        fun gzipCompress(raw: ByteArray): ByteArray {
            val bos = ByteArrayOutputStream(raw.size / 3 + 64)
            GZIPOutputStream(bos).use { it.write(raw) }
            return bos.toByteArray()
        }

        fun gzipDecompress(gz: ByteArray, maxBytes: Int = 64 * 1024 * 1024): ByteArray {
            val bos = ByteArrayOutputStream(gz.size * 3)
            GZIPInputStream(ByteArrayInputStream(gz)).use { gis ->
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = gis.read(buf)
                    if (n <= 0) break
                    total += n
                    require(total <= maxBytes) { "压缩剧本解压后超过安全体积上限（${maxBytes / (1024 * 1024)} MB）" }
                    bos.write(buf, 0, n)
                }
            }
            return bos.toByteArray()
        }

        internal fun normalizeBookKey(rawTitle: String): String {
            var s = rawTitle.trim()
            if (s.startsWith("《") && s.endsWith("》") && s.length > 2) {
                s = s.substring(1, s.length - 1).trim()
            }
            return SPACE_REGEX.replace(s, " ")
        }

        internal fun normalizeExactUtterance(text: String): String {
            val trimmed = QUOTE_SURROUND_REGEX.replace(text.trim(), "").trim()
            return SPACE_REGEX.replace(trimmed, " ")
        }

        internal fun normalizeFuzzyUtterance(text: String): String {
            return FUZZY_PUNCT_REGEX.replace(text, "").lowercase()
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun sha256Prefix16(input: String): String = sha256Hex(input).substring(0, 16)
    }
}
