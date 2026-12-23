package com.multitts.assigner.proxy.attribution

import android.content.Context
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
    val utteranceHash: String = ""
)

@Serializable
data class BookScriptFile(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val bookTitle: String = "",
    val updatedAtEpochMs: Long = System.currentTimeMillis(),
    val modelName: String = "",
    val entries: List<BookScriptEntry> = emptyList()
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
    val fileSizeBytes: Long = 0L
)

data class BookScriptImportResult(
    val stats: BookScriptStats,
    val importedEntryCount: Int,
    val speakerCounts: Map<String, Int>,
    val detectedSchemaVersion: Int
)

data class BookScriptHit(
    val speaker: String,
    val segmentType: String,
    val confidence: Double,
    val source: String,
    val chapterIndex: Int,
    val matchLevel: String = "EXACT"
)

/**
 * 书籍对白/独白离线预标注剧本存储（v8.0.4 升级 v2 紧凑规范，100% 向下兼容 v1）：
 * - 单书独立存于 `filesDir/book_scripts/`，本地落盘采用 v2 说话人字典紧凑格式，大幅缩小体积与解析开销；
 * - 导入原生支持：v2 紧凑 JSON（指纹模式 / 原文模式 / 混合模式）、v1 标准 JSON，以及 GZIP 压缩包（`.json.gz` / `.mscript.gz`）；
 * - 实时听书三级精准查表（内存哈希桶 O(1) 命中）：
 *   L1: 段落指纹 + 台词指纹双匹配（短句“嗯/好”跨段绝不串角，且无需依赖章号严格对齐）；
 *   L2: 台词精确文本 / 单台词指纹匹配（按 chapterIndexHint 就近消歧）；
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
        val pairHashIndex: Map<String, List<BookScriptEntry>>,
        val utteranceHashIndex: Map<String, List<BookScriptEntry>>,
        val exactIndex: Map<String, List<BookScriptEntry>>,
        val fuzzyIndex: Map<String, List<BookScriptEntry>>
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
     * 实时听书三级查表：
     * - L1: 若提供 `paragraphText`，优先按 `(paragraphHash, utteranceHash)` 双指纹精确锁定；
     * - L2: 去引号精确文本匹配或单台词指纹匹配；
     * - L3: 去标点长度 >= 4 模糊匹配。
     */
    fun lookup(
        bookTitle: String,
        utteranceText: String,
        chapterIndexHint: Int? = null,
        paragraphText: String? = null
    ): BookScriptHit? {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return null
        val bucket = getOrLoadBucket(normBook)
        if (bucket.file == null || bucket.file.entries.isEmpty()) return null

        val uHash = utteranceFingerprint(utteranceText)
        val pHash = paragraphText?.takeIf { it.isNotBlank() }?.let { paragraphFingerprint(it) }.orEmpty()

        // L1: 段落指纹 + 台词指纹双命中（彻底免疫“嗯/好/走吧”跨段串角与章号偏移）
        if (pHash.isNotEmpty() && uHash.isNotEmpty()) {
            val pairKey = "$pHash|$uHash"
            bucket.pairHashIndex[pairKey]?.let { list ->
                val picked = pickBestEntry(list, chapterIndexHint)
                if (picked != null) {
                    return BookScriptHit(
                        speaker = picked.speaker,
                        segmentType = picked.segmentType,
                        confidence = picked.confidence,
                        source = picked.source,
                        chapterIndex = picked.chapterIndex,
                        matchLevel = "PARAGRAPH_PAIR_HASH"
                    )
                }
            }
        }

        // L2a: 去引号精确文本匹配
        val exactKey = normalizeExactUtterance(utteranceText)
        if (exactKey.isNotEmpty()) {
            bucket.exactIndex[exactKey]?.let { list ->
                val picked = pickBestEntry(list, chapterIndexHint)
                if (picked != null) {
                    return BookScriptHit(
                        speaker = picked.speaker,
                        segmentType = picked.segmentType,
                        confidence = picked.confidence,
                        source = picked.source,
                        chapterIndex = picked.chapterIndex,
                        matchLevel = "EXACT_TEXT"
                    )
                }
            }
        }

        // L2b: 单台词指纹匹配（适配仅存哈希且所在段落有轻微净化差异的情况）
        // 为防止“嗯”“好”这类极短多义词在无段落匹配且无章号提示时跨段误伤：
        // 若同指纹对应多个不同说话人且无法依靠章号区分、且文本规范长度 < 4，则保守跳过回退状态机。
        if (uHash.isNotEmpty()) {
            bucket.utteranceHashIndex[uHash]?.let { list ->
                val canonicalLen = canonicalForFingerprint(utteranceText).length
                val distinctSpeakers = list.asSequence().map { it.speaker }.distinct().take(2).count()
                val safeToFallback = distinctSpeakers <= 1 ||
                    (chapterIndexHint != null && chapterIndexHint >= 0) ||
                    canonicalLen >= 4
                if (safeToFallback) {
                    val picked = pickBestEntry(list, chapterIndexHint)
                    if (picked != null) {
                        val adjConf = if (pHash.isNotEmpty() && picked.paragraphHash.isNotEmpty()) {
                            (picked.confidence * 0.96).coerceAtLeast(0.78)
                        } else {
                            picked.confidence
                        }
                        return BookScriptHit(
                            speaker = picked.speaker,
                            segmentType = picked.segmentType,
                            confidence = adjConf,
                            source = picked.source,
                            chapterIndex = picked.chapterIndex,
                            matchLevel = "UTTERANCE_HASH"
                        )
                    }
                }
            }
        }

        // L3: 去标点长度 >= 4 模糊匹配兜底
        val fuzzyKey = normalizeFuzzyUtterance(utteranceText)
        if (fuzzyKey.length >= 4) {
            bucket.fuzzyIndex[fuzzyKey]?.let { list ->
                val picked = pickBestEntry(list, chapterIndexHint)
                if (picked != null) {
                    return BookScriptHit(
                        speaker = picked.speaker,
                        segmentType = picked.segmentType,
                        confidence = (picked.confidence * 0.96).coerceAtLeast(0.75),
                        source = picked.source,
                        chapterIndex = picked.chapterIndex,
                        matchLevel = "FUZZY_TEXT"
                    )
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
            fileSizeBytes = bucket.fileSizeBytes
        )
    }

    /**
     * 增量合并写入指定书籍的剧本条目，相同主键按策略覆盖或保留。
     */
    suspend fun mergeAndSave(
        bookTitle: String,
        modelName: String,
        newEntries: List<BookScriptEntry>,
        overwriteExisting: Boolean = false
    ): Int = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return@withContext 0
        val cleanIncoming = newEntries.mapNotNull { normalizeEntryForStorage(it) }
        if (cleanIncoming.isEmpty()) return@withContext 0

        writeMutex.withLock {
            val currentFile = readFromDisk(normBook)
            val mergedMap = LinkedHashMap<String, BookScriptEntry>(
                (currentFile?.entries?.size ?: 0) + cleanIncoming.size
            )
            currentFile?.entries.orEmpty().forEach { entry ->
                val normalized = normalizeEntryForStorage(entry) ?: return@forEach
                mergedMap[entryCompositeKey(normalized)] = normalized
            }
            for (incoming in cleanIncoming) {
                val key = entryCompositeKey(incoming)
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
            val sorted = mergedMap.values.sortedWith(compareBy<BookScriptEntry> { it.chapterIndex })
            val nextFile = BookScriptFile(
                schemaVersion = BookScriptFile.V2_SCHEMA_VERSION,
                bookTitle = currentFile?.bookTitle?.takeIf { it.isNotBlank() } ?: normBook,
                updatedAtEpochMs = System.currentTimeMillis(),
                modelName = modelName.ifBlank { currentFile?.modelName.orEmpty() },
                entries = sorted
            )
            writeToDisk(normBook, nextFile)
            sorted.size
        }
    }

    /**
     * 人工实时听书纠偏时同步更新该书已缓存剧本中的对应句，防止重播或下一轮再次回落到旧剧本。
     */
    suspend fun updateSingleEntry(
        bookTitle: String,
        utteranceText: String,
        newSpeaker: String,
        chapterIndexHint: Int = -1,
        segmentType: String = "DIALOGUE",
        paragraphText: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        val targetSpk = newSpeaker.trim()
        val exactKey = normalizeExactUtterance(utteranceText)
        val targetUHash = utteranceFingerprint(utteranceText)
        val targetPHash = paragraphText?.takeIf { it.isNotBlank() }?.let { paragraphFingerprint(it) }.orEmpty()
        if (normBook.isEmpty() || targetSpk.isEmpty() || (exactKey.isEmpty() && targetUHash.isEmpty())) {
            return@withContext false
        }

        writeMutex.withLock {
            val currentFile = readFromDisk(normBook) ?: return@withContext false
            if (currentFile.entries.isEmpty()) return@withContext false
            val fuzzyKey = normalizeFuzzyUtterance(utteranceText)
            var changed = false
            val updatedEntries = currentFile.entries.map { entry ->
                val samePair = targetPHash.isNotEmpty() && targetUHash.isNotEmpty() &&
                    entry.paragraphHash == targetPHash && entry.utteranceHash == targetUHash
                val sameExact = exactKey.isNotEmpty() && entry.utterance.isNotEmpty() &&
                    normalizeExactUtterance(entry.utterance) == exactKey
                val sameUHash = targetUHash.isNotEmpty() && entry.utteranceHash == targetUHash
                val sameFuzzy = !sameExact && fuzzyKey.length >= 4 && entry.utterance.isNotEmpty() &&
                    normalizeFuzzyUtterance(entry.utterance) == fuzzyKey
                val chapterMatches = chapterIndexHint < 0 || entry.chapterIndex < 0 ||
                    kotlin.math.abs(entry.chapterIndex - chapterIndexHint) <= 1
                if (samePair || ((sameExact || sameUHash || sameFuzzy) && chapterMatches)) {
                    changed = true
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
            if (!changed) return@withContext false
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
        if (file.entries.isEmpty()) return null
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
        require(parsed.entries.isNotEmpty()) { "剧本条目为空（entries / e 为 0 条）" }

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
            overwriteExisting = overwriteExisting
        )
        val stats = getStats(targetBook)
        BookScriptImportResult(
            stats = stats,
            importedEntryCount = parsed.entries.size,
            speakerCounts = speakerCounts,
            detectedSchemaVersion = parsed.schemaVersion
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
        val pairMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        val uHashMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        val exactMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        val fuzzyMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)

        for (rawEntry in scriptFile.entries) {
            val entry = normalizeEntryForStorage(rawEntry) ?: continue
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
        return ScriptBucket(
            file = scriptFile,
            fileSizeBytes = fileSize,
            pairHashIndex = pairMap,
            utteranceHashIndex = uHashMap,
            exactIndex = exactMap,
            fuzzyIndex = fuzzyMap
        )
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
        val cleanPHash = entry.paragraphHash.trim().lowercase()
        val cleanUHash = entry.utteranceHash.trim().lowercase().ifEmpty {
            if (cleanUtt.isNotEmpty()) utteranceFingerprint(cleanUtt) else ""
        }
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
            utteranceHash = cleanUHash
        )
    }

    private fun entryCompositeKey(entry: BookScriptEntry): String {
        val pPart = entry.paragraphHash.ifEmpty { "-" }
        val uPart = entry.utteranceHash.ifEmpty { normalizeExactUtterance(entry.utterance) }
        return "${entry.chapterIndex}|$pPart|$uPart"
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
        val detectedVersion = v2Version ?: v1Version ?: if (rootObj.containsKey("e")) 2 else 1
        require(detectedVersion <= BookScriptFile.V2_SCHEMA_VERSION) {
            "不支持的剧本格式版本：version=$detectedVersion（当前最高支持 v${BookScriptFile.V2_SCHEMA_VERSION}）"
        }

        if (detectedVersion >= 2 || (rootObj.containsKey("e") && !rootObj.containsKey("entries"))) {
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
            if (cols.size < 3) continue

            val c0 = cols[0]
            val c1 = cols[1]
            val entry = when {
                // 形态1: pHash uHash speaker [T/D]
                isParagraphFingerprint(c0) && isUtteranceFingerprint(c1) -> {
                    val spk = cols[2]
                    val segType = parseSegmentTypeToken(cols.getOrNull(3))
                    BookScriptEntry(
                        chapterIndex = 0,
                        utterance = "",
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        paragraphHash = c0.lowercase(),
                        utteranceHash = c1.lowercase()
                    )
                }
                // 形态2: chapOrId pHash uHash speaker [T/D]
                cols.size >= 4 && isParagraphFingerprint(c1) && isUtteranceFingerprint(cols[2]) -> {
                    val chapIdx = parseChapterToken(c0)
                    val spk = cols[3]
                    val segType = parseSegmentTypeToken(cols.getOrNull(4))
                    BookScriptEntry(
                        chapterIndex = chapIdx,
                        utterance = "",
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        paragraphHash = c1.lowercase(),
                        utteranceHash = cols[2].lowercase()
                    )
                }
                // 形态3: chapOrId uHash speaker [T/D]
                isUtteranceFingerprint(c1) -> {
                    val chapIdx = parseChapterToken(c0)
                    val spk = cols[2]
                    val segType = parseSegmentTypeToken(cols.getOrNull(3))
                    BookScriptEntry(
                        chapterIndex = chapIdx,
                        utterance = "",
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        utteranceHash = c1.lowercase()
                    )
                }
                // 形态4: chapIdx utterance speaker [T/D]
                else -> {
                    val chapIdx = parseChapterToken(c0)
                    val utt = normalizeExactUtterance(c1)
                    val spk = cols[2]
                    val segType = parseSegmentTypeToken(cols.getOrNull(3))
                    if (utt.isEmpty()) null else BookScriptEntry(
                        chapterIndex = chapIdx,
                        utterance = utt,
                        speaker = spk,
                        segmentType = segType,
                        confidence = 0.95,
                        source = "EXTERNAL_TSV",
                        utteranceHash = utteranceFingerprint(utt)
                    )
                }
            }
            if (entry != null) {
                normalizeEntryForStorage(entry)?.let { entries.add(it) }
            }
        }

        require(entries.isNotEmpty()) {
            "未能解析出有效剧本条目（支持 v2 JSON、v1 JSON、.json.gz 及行式 TSV）"
        }
        return BookScriptFile(
            schemaVersion = BookScriptFile.V2_SCHEMA_VERSION,
            bookTitle = bookTitle,
            updatedAtEpochMs = System.currentTimeMillis(),
            modelName = modelName,
            entries = entries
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
            ?: throw IllegalArgumentException("v2 剧本缺少章节条目映射字段 `e`")

        val parsedEntries = ArrayList<BookScriptEntry>(256)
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
                    val segType = parseSegmentTypeEl(arr.getOrNull(3))
                    val conf = (arr.getOrNull(4) as? JsonPrimitive)?.doubleOrNull ?: defaultConfidence
                    val src = (arr.getOrNull(5) as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: defaultSource
                    BookScriptEntry(
                        chapterIndex = chapterIdx,
                        utterance = "",
                        speaker = speaker,
                        segmentType = segType,
                        confidence = conf,
                        source = src,
                        paragraphHash = firstStr.lowercase(),
                        utteranceHash = secondStr.lowercase()
                    )
                } else if (isUtteranceFingerprint(firstStr)) {
                    val speaker = resolveSpeakerRef(secondEl, speakers)
                    if (speaker.isEmpty()) continue
                    val segType = parseSegmentTypeEl(arr.getOrNull(2))
                    val conf = (arr.getOrNull(3) as? JsonPrimitive)?.doubleOrNull ?: defaultConfidence
                    val src = (arr.getOrNull(4) as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: defaultSource
                    BookScriptEntry(
                        chapterIndex = chapterIdx,
                        utterance = "",
                        speaker = speaker,
                        segmentType = segType,
                        confidence = conf,
                        source = src,
                        paragraphHash = "",
                        utteranceHash = firstStr.lowercase()
                    )
                } else {
                    // 原文元组：["台词原文", speakerIdxOrName, optionalType, optionalPHash, optionalConf, optionalSource]
                    val speaker = resolveSpeakerRef(secondEl, speakers)
                    if (speaker.isEmpty()) continue
                    val segType = parseSegmentTypeEl(arr.getOrNull(2))
                    val pHashCandidate = (arr.getOrNull(3) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val pHash = if (isParagraphFingerprint(pHashCandidate)) pHashCandidate.lowercase() else ""
                    val conf = (arr.getOrNull(4) as? JsonPrimitive)?.doubleOrNull ?: defaultConfidence
                    val src = (arr.getOrNull(5) as? JsonPrimitive)?.contentOrNull?.trim()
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
                        utteranceHash = utteranceFingerprint(cleanUtt)
                    )
                }
                normalizeEntryForStorage(entry)?.let { parsedEntries.add(it) }
            }
        }

        return BookScriptFile(
            schemaVersion = BookScriptFile.V2_SCHEMA_VERSION,
            bookTitle = bookTitle,
            updatedAtEpochMs = updatedAt,
            modelName = modelName,
            entries = parsedEntries
        )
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
        }
        return compactJson.encodeToString(JsonObject.serializer(), root)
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
            pairHashIndex = emptyMap(),
            utteranceHashIndex = emptyMap(),
            exactIndex = emptyMap(),
            fuzzyIndex = emptyMap()
        )

        private val SPACE_REGEX = Regex("\\s+")
        private val QUOTE_SURROUND_REGEX = Regex("""^[“”"「」『』']+|[“”"「」『』']+$""")
        private val FUZZY_PUNCT_REGEX = Regex("""[\s\p{P}\p{S}]""")
        private val PARAGRAPH_FP_REGEX = Regex("""^[pP][0-9a-fA-F]{11}$""")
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

        /** 12 字符台词指纹 `u` + SHA-256 前 11 位小写十六进制 */
        fun utteranceFingerprint(utteranceText: String): String {
            val base = canonicalForFingerprint(utteranceText).ifEmpty { normalizeExactUtterance(utteranceText) }
            if (base.isEmpty()) return ""
            return "u" + sha256Hex(base).substring(0, 11)
        }

        fun isParagraphFingerprint(token: String): Boolean = PARAGRAPH_FP_REGEX.matches(token)

        fun isUtteranceFingerprint(token: String): Boolean = UTTERANCE_FP_REGEX.matches(token)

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
