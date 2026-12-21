package com.multitts.assigner.proxy.attribution

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class BookScriptEntry(
    val chapterIndex: Int,
    val utterance: String,
    val speaker: String,
    val segmentType: String = "DIALOGUE",
    val confidence: Double = 0.9,
    val source: String = "LOCAL_LLM"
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

data class BookScriptHit(
    val speaker: String,
    val segmentType: String,
    val confidence: Double,
    val source: String,
    val chapterIndex: Int
)

/**
 * 书籍对白/独白离线预标注剧本存储：
 * - 单书独立 JSON 存于 `filesDir/book_scripts/`，采用标准 `schemaVersion = 1` 结构，支持手机本地预标注及外部 JSON 导入/导出；
 * - 实时听书查找使用按书懒加载的内存哈希桶，确保零磁盘阻塞且 O(1) 命中。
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
        val exactIndex: Map<String, List<BookScriptEntry>>,
        val fuzzyIndex: Map<String, List<BookScriptEntry>>
    )

    private val json = Json {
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
     * 实时听书快速查表：先做去引号精确匹配，未命中且长度 >= 4 时降级为去标点模糊匹配。
     */
    fun lookup(
        bookTitle: String,
        utteranceText: String,
        chapterIndexHint: Int? = null
    ): BookScriptHit? {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return null
        val bucket = getOrLoadBucket(normBook)
        if (bucket.file == null || bucket.file.entries.isEmpty()) return null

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
                        chapterIndex = picked.chapterIndex
                    )
                }
            }
        }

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
                        chapterIndex = picked.chapterIndex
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
     * 增量合并写入指定书籍的剧本条目，相同 (chapterIndex, exactUtterance) 按策略覆盖或保留。
     */
    suspend fun mergeAndSave(
        bookTitle: String,
        modelName: String,
        newEntries: List<BookScriptEntry>,
        overwriteExisting: Boolean = false
    ): Int = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return@withContext 0
        val cleanIncoming = newEntries.mapNotNull { entry ->
            val spk = entry.speaker.trim()
            val utt = normalizeExactUtterance(entry.utterance)
            if (spk.isEmpty() || utt.isEmpty()) null
            else entry.copy(utterance = utt, speaker = spk)
        }
        if (cleanIncoming.isEmpty()) return@withContext 0

        writeMutex.withLock {
            val currentFile = readFromDisk(normBook)
            val mergedMap = LinkedHashMap<String, BookScriptEntry>(
                (currentFile?.entries?.size ?: 0) + cleanIncoming.size
            )
            currentFile?.entries.orEmpty().forEach { entry ->
                val key = entryCompositeKey(entry.chapterIndex, entry.utterance)
                mergedMap[key] = entry
            }
            for (incoming in cleanIncoming) {
                val key = entryCompositeKey(incoming.chapterIndex, incoming.utterance)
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
                schemaVersion = BookScriptFile.CURRENT_SCHEMA_VERSION,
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
        segmentType: String = "DIALOGUE"
    ): Boolean = withContext(Dispatchers.IO) {
        val normBook = normalizeBookKey(bookTitle)
        val targetSpk = newSpeaker.trim()
        val exactKey = normalizeExactUtterance(utteranceText)
        if (normBook.isEmpty() || targetSpk.isEmpty() || exactKey.isEmpty()) return@withContext false

        writeMutex.withLock {
            val currentFile = readFromDisk(normBook) ?: return@withContext false
            if (currentFile.entries.isEmpty()) return@withContext false
            val fuzzyKey = normalizeFuzzyUtterance(utteranceText)
            var changed = false
            val updatedEntries = currentFile.entries.map { entry ->
                val sameExact = normalizeExactUtterance(entry.utterance) == exactKey
                val sameFuzzy = !sameExact && fuzzyKey.length >= 4 && normalizeFuzzyUtterance(entry.utterance) == fuzzyKey
                val chapterMatches = chapterIndexHint < 0 || entry.chapterIndex < 0 || kotlin.math.abs(entry.chapterIndex - chapterIndexHint) <= 1
                if ((sameExact || sameFuzzy) && chapterMatches) {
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

    fun exportJson(bookTitle: String): String? {
        val normBook = normalizeBookKey(bookTitle)
        if (normBook.isEmpty()) return null
        val file = getOrLoadBucket(normBook).file ?: return null
        if (file.entries.isEmpty()) return null
        return json.encodeToString(file)
    }

    suspend fun importJson(
        rawJson: String,
        targetBookTitleOverride: String? = null,
        overwriteExisting: Boolean = true
    ): BookScriptStats = withContext(Dispatchers.IO) {
        val trimmed = rawJson.trim().trimStart('\uFEFF')
        require(trimmed.isNotEmpty()) { "剧本 JSON 内容为空" }
        val parsed = json.decodeFromString<BookScriptFile>(trimmed)
        require(parsed.schemaVersion <= BookScriptFile.CURRENT_SCHEMA_VERSION + 1) {
            "不支持的剧本格式版本：schemaVersion=${parsed.schemaVersion}"
        }
        val targetBook = normalizeBookKey(
            targetBookTitleOverride?.takeIf { it.isNotBlank() } ?: parsed.bookTitle
        )
        require(targetBook.isNotEmpty()) { "无法识别剧本归属书名，请先进入目标书籍或补充 bookTitle 字段" }
        require(parsed.entries.isNotEmpty()) { "剧本条目为空（entries 为 0 条）" }

        mergeAndSave(
            bookTitle = targetBook,
            modelName = parsed.modelName.ifBlank { "ExternalScript" },
            newEntries = parsed.entries,
            overwriteExisting = overwriteExisting
        )
        getStats(targetBook)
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
            val raw = file.readText(Charsets.UTF_8)
            compactJson.decodeFromString<BookScriptFile>(raw)
        }.getOrNull()
    }

    private fun writeToDisk(normBook: String, scriptFile: BookScriptFile) {
        val target = scriptFileFor(normBook)
        val tmp = File(scriptsDir, "${target.name}.tmp")
        val text = json.encodeToString(scriptFile)
        tmp.writeText(text, Charsets.UTF_8)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
        cache[normBook] = buildBucket(scriptFile, target.length())
    }

    private fun buildBucket(scriptFile: BookScriptFile, fileSize: Long): ScriptBucket {
        val exactMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        val fuzzyMap = HashMap<String, MutableList<BookScriptEntry>>(scriptFile.entries.size)
        for (entry in scriptFile.entries) {
            if (entry.speaker.isBlank()) continue
            val exactKey = normalizeExactUtterance(entry.utterance)
            if (exactKey.isNotEmpty()) {
                exactMap.getOrPut(exactKey) { ArrayList(2) }.add(entry)
            }
            val fuzzyKey = normalizeFuzzyUtterance(entry.utterance)
            if (fuzzyKey.length >= 4) {
                fuzzyMap.getOrPut(fuzzyKey) { ArrayList(2) }.add(entry)
            }
        }
        return ScriptBucket(
            file = scriptFile,
            fileSizeBytes = fileSize,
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

    private fun entryCompositeKey(chapterIndex: Int, utterance: String): String {
        return "${chapterIndex}|${normalizeExactUtterance(utterance)}"
    }

    companion object {
        private val EMPTY_BUCKET = ScriptBucket(
            file = null,
            fileSizeBytes = 0L,
            exactIndex = emptyMap(),
            fuzzyIndex = emptyMap()
        )

        private val SPACE_REGEX = Regex("\\s+")
        private val QUOTE_SURROUND_REGEX = Regex("""^[“”"「」『』']+|[“”"「」『』']+$""")
        private val FUZZY_PUNCT_REGEX = Regex("""[\s\p{P}\p{S}]""")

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

        private fun sha256Prefix16(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
