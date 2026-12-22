package com.multitts.assigner.proxy.attribution

import android.content.Context
import android.net.Uri
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.engine.BookChapterLocator
import com.multitts.assigner.engine.LegadoClient
import com.multitts.assigner.engine.LegadoConfig
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.TextExtractor
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * C 路线：自动滑动窗口章节预读引擎（ChapterDialoguePreloader）。
 *
 * 工作原理：
 * 1. 实时听书播放到第 N 章某段时，先在 0ms 内查本地滑动缓存；命中则零延迟直接返回专项小模型裁决结果；
 * 2. 后台低占用协程自动定位当前章节 N，静默预解析第 N 章剩余段落 + 第 N+1 ~ N+2 章的所有疑难对白与心理描写；
 * 3. 使用独立隔离的 DialogueStateMachine 实例，绝不污染实时听书状态机；
 * 4. 实时播放绝不阻塞等待后台推理，未命中缓存时秒走规则兜底，彻底消灭卡音与超时卡死。
 */
class ChapterDialoguePreloader(
    private val context: Context,
    private val db: AppDatabase,
    private val nerModelData: NerModelData,
    private val roleRegistry: RoleRegistry,
    private val modelLifecycleManager: ModelLifecycleManager,
    private val windowAheadChapters: Int = 2,
    private val legadoConfigProvider: () -> LegadoConfig = { LegadoConfig() }
) {
    data class PreloadedVerdict(
        val speakerKey: String,
        val reason: String,
        val cachedAtMs: Long = System.currentTimeMillis()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = ConcurrentHashMap<String, PreloadedVerdict>()
    private val maxCacheEntries = 4000

    /** 已完成预解析的 (bookKey -> Set<chapterIndex>)，避免同一章反复重算 */
    private val preloadedChapters = ConcurrentHashMap<String, MutableSet<Int>>()
    /** 本地书段落缓存文件 (bookId -> File) */
    private val extractedBookFiles = ConcurrentHashMap<Long, File>()

    @Volatile
    private var activeJob: Job? = null
    @Volatile
    private var lastTriggerAtMs: Long = 0L
    @Volatile
    private var lastLivePlayedAtMs: Long = 0L
    @Volatile
    private var lastLocatedBook: String = ""
    @Volatile
    private var lastLocatedChapterIdx: Int = -1
    @Volatile
    private var cachedBookshelfAtMs: Long = 0L
    @Volatile
    private var cachedBookshelfBooks: List<com.multitts.assigner.data.model.LegadoBookInfo> = emptyList()

    /** 0ms 零延迟查表：返回已预解析的说话人裁决 */
    fun lookupCachedSpeaker(bookKey: String, utteranceText: String): PreloadedVerdict? {
        val fp = buildCacheKey(bookKey, utteranceText)
        if (fp.isEmpty()) return null
        return cache[fp]
    }

    /** 实时听书每播放一段时调用，节流触发后台滑动预读（增强精准与智能切换模式均生效） */
    fun onParagraphPlayed(bookKey: String, paragraph: String, settings: ProxySettings) {
        lastLivePlayedAtMs = System.currentTimeMillis()
        if (modelLifecycleManager.isModelPaused() || settings.preloadChapterCount <= 0) {
            activeJob?.cancel()
            return
        }
        if (settings.inferenceMode != InferenceMode.ENHANCED_LOCAL_LLM &&
            settings.inferenceMode != InferenceMode.SMART_HYBRID
        ) return
        if (paragraph.length < 6) return
        val now = System.currentTimeMillis()
        // 同本书 6 秒内不重复触发定位扫描，避免高并发 IO
        if (bookKey == lastLocatedBook && now - lastTriggerAtMs < 6_000L && activeJob?.isActive == true) {
            return
        }
        lastTriggerAtMs = now

        val sampleSnippet = normalizeText(paragraph).take(24)
        if (sampleSnippet.length < 6) return

        // 若已有后台任务在跑且正处理同一本书，让它跑完当前窗口
        if (activeJob?.isActive == true && bookKey == lastLocatedBook) return

        activeJob = scope.launch {
            runCatching {
                preloadWindowForSnippet(bookKey, sampleSnippet, settings)
            }
        }
    }

    fun pauseForIdle() {
        activeJob?.cancel()
        activeJob = null
    }

    fun clearCache() {
        cache.clear()
        preloadedChapters.clear()
        lastLocatedChapterIdx = -1
    }

    private suspend fun preloadWindowForSnippet(
        bookKey: String,
        snippet: String,
        settings: ProxySettings
    ) {
        val backend = modelLifecycleManager.acquireLocalLlmOrNull(
            settings = settings,
            allowCoResideWithOnnx = (settings.inferenceMode == InferenceMode.SMART_HYBRID)
        ) ?: return
        if (!backend.probeReady()) return

        val book = findBookByTitle(bookKey) ?: return
        lastLocatedBook = bookKey

        // 1. 优先尝试从本地持久化 SAF URI 定位章节并预读 N..N+2 章
        if (!book.sourceUri.isNullOrBlank()) {
            preloadFromLocalBook(book, bookKey, snippet, settings)
            return
        }

        // 2. 其次尝试从 Legado 阅读书架拉取当前章及后续 2 章
        if (!book.legadoBookUrl.isNullOrBlank()) {
            preloadFromLegadoBook(book, bookKey, snippet, settings)
        }
    }

    private suspend fun findBookByTitle(bookKey: String): BookProjectEntity? {
        val all = runCatching { db.bookDao().getAll() }.getOrDefault(emptyList())
        return all.firstOrNull { it.title == bookKey }
            ?: all.firstOrNull { it.title.contains(bookKey) || bookKey.contains(it.title) }
    }

    private suspend fun preloadFromLocalBook(
        book: BookProjectEntity,
        bookKey: String,
        snippet: String,
        settings: ProxySettings
    ) {
        val paraFile = ensureLocalParagraphFile(book) ?: return
        val index = BookChapterLocator.indexParagraphFile(paraFile)
        if (index.chapters.isEmpty()) return

        val matchedChapterIdx = locateChapterIndexInFile(paraFile, index, snippet, lastLocatedChapterIdx)
        if (matchedChapterIdx < 0) return
        lastLocatedChapterIdx = matchedChapterIdx

        val doneSet = preloadedChapters.getOrPut(bookKey) { ConcurrentHashMap.newKeySet() }
        val aheadChapters = (settings.preloadChapterCount.coerceIn(1, 5) - 1)
        val targetEnd = minOf(index.chapters.lastIndex, matchedChapterIdx + aheadChapters)
        for (chIdx in matchedChapterIdx..targetEnd) {
            if (chIdx in doneSet) continue
            val span = index.chapters[chIdx]
            val paragraphs = readChapterParagraphs(paraFile, span.startLine, span.endLineExclusive)
            if (paragraphs.isNotEmpty()) {
                preloadChapterParagraphs(bookKey, paragraphs, settings)
                doneSet.add(chIdx)
            }
        }
    }

    private suspend fun preloadFromLegadoBook(
        book: BookProjectEntity,
        bookKey: String,
        snippet: String,
        settings: ProxySettings
    ) {
        val bookUrl = book.legadoBookUrl.takeIf { it.isNotBlank() } ?: return
        val legadoCfg = legadoConfigProvider()
        val chapters = runCatching {
            LegadoClient.fetchChapterList(context, legadoCfg, bookUrl, null).getOrNull()
        }.getOrNull().orEmpty().filter { !it.isVolume }
        if (chapters.isEmpty()) return

        // 优先查询阅读实时 durChapterIndex（15 秒缓存），彻底解决跨越 4 章后无法定位的问题
        val liveDurChapter = resolveLiveLegadoDurChapter(book, legadoCfg)
        val anchor = when {
            liveDurChapter != null && liveDurChapter in chapters.indices -> liveDurChapter
            lastLocatedChapterIdx in chapters.indices -> lastLocatedChapterIdx
            else -> book.legadoLastChapterIndex.coerceIn(0, chapters.lastIndex)
        }
        val probeOrder = buildList {
            add(anchor)
            if (lastLocatedChapterIdx in chapters.indices && lastLocatedChapterIdx != anchor) {
                add(lastLocatedChapterIdx)
            }
            for (d in 1..6) {
                if (anchor + d in chapters.indices) add(anchor + d)
                if (anchor - d in chapters.indices) add(anchor - d)
            }
        }.distinct()

        var matchedIdx = anchor
        val fetchedMap = HashMap<Int, List<String>>()
        for (idx in probeOrder) {
            val content = runCatching {
                LegadoClient.fetchChapterContent(context, legadoCfg, bookUrl, chapters[idx].index, null).getOrNull()
            }.getOrNull().orEmpty()
            if (content.isBlank()) continue
            val paras = LegadoClient.splitContentToParagraphs(content)
            fetchedMap[idx] = paras
            if (paras.any { normalizeText(it).contains(snippet) }) {
                matchedIdx = idx
                break
            }
        }

        lastLocatedChapterIdx = matchedIdx
        val doneSet = preloadedChapters.getOrPut(bookKey) { ConcurrentHashMap.newKeySet() }
        val aheadChapters = (settings.preloadChapterCount.coerceIn(1, 5) - 1)
        val targetEnd = minOf(chapters.lastIndex, matchedIdx + aheadChapters)
        for (chIdx in matchedIdx..targetEnd) {
            if (chIdx in doneSet) continue
            val paras = fetchedMap[chIdx] ?: runCatching {
                val raw = LegadoClient.fetchChapterContent(context, legadoCfg, bookUrl, chapters[chIdx].index, null).getOrNull().orEmpty()
                LegadoClient.splitContentToParagraphs(raw)
            }.getOrNull().orEmpty()
            if (paras.isNotEmpty()) {
                preloadChapterParagraphs(bookKey, paras, settings)
                doneSet.add(chIdx)
            }
        }
    }

    private fun resolveLiveLegadoDurChapter(book: BookProjectEntity, cfg: LegadoConfig): Int? {
        val now = System.currentTimeMillis()
        val list = if (now - cachedBookshelfAtMs < 15_000L && cachedBookshelfBooks.isNotEmpty()) {
            cachedBookshelfBooks
        } else {
            val fetched = runCatching {
                LegadoClient.fetchBookshelf(context, cfg).getOrNull()?.books.orEmpty()
            }.getOrDefault(emptyList())
            if (fetched.isNotEmpty()) {
                cachedBookshelfBooks = fetched
                cachedBookshelfAtMs = now
            }
            fetched
        }
        val normTitle = com.multitts.assigner.proxy.ProxyBridgeSync.normalizeBookTitle(book.title)
        val hit = list.firstOrNull { book.legadoBookUrl.isNotBlank() && it.bookUrl == book.legadoBookUrl }
            ?: list.firstOrNull {
                val n = com.multitts.assigner.proxy.ProxyBridgeSync.normalizeBookTitle(it.name)
                normTitle.isNotEmpty() && n == normTitle
            }
        return hit?.durChapterIndex
    }

    /**
     * 对单章段落执行后台低占用预解析：
     * 仅对状态机判为歧义的对白/心理句调用专项 0.5B 模型，并将结果写入零延迟缓存。
     */
    private suspend fun preloadChapterParagraphs(
        bookKey: String,
        paragraphs: List<String>,
        settings: ProxySettings
    ) {
        val backend = modelLifecycleManager.acquireLocalLlmOrNull(
            settings = settings,
            allowCoResideWithOnnx = (settings.inferenceMode == InferenceMode.SMART_HYBRID)
        ) ?: return
        val isolatedSm = DialogueStateMachine(nerModelData, roleRegistry)
        val rawHistory = ArrayDeque<String>(6)

        for (i in paragraphs.indices) {
            yield()
            if (modelLifecycleManager.isModelPaused()) return
            if (lastLivePlayedAtMs > 0L && (System.currentTimeMillis() - lastLivePlayedAtMs) >= IDLE_PRELOAD_STOP_MS) {
                return
            }
            val para = paragraphs[i]
            val lookahead = paragraphs.getOrNull(i + 1)
            val segments = TextSegmenter.segmentParagraph(
                paragraph = para,
                enableSystemVoice = settings.enableSystemVoice,
                enableThoughtAttribution = settings.enableThoughtAttribution,
                enableNestedQuoteIsolation = settings.enableNestedQuoteIsolation,
                enableProsodyProtection = settings.enableProsodyProtection
            ).filter { it.type != SegmentType.SOUND_EFFECT }

            if (segments.isNotEmpty()) {
                val smResults = isolatedSm.processParagraph(
                    bookKey = bookKey,
                    paragraph = para,
                    segments = segments,
                    lookaheadParagraph = lookahead,
                    enableFirstPersonProtagonist = settings.enableFirstPersonProtagonist
                )

                for (smRes in smResults) {
                    val isSpeechOrThought = smRes.segment.type == SegmentType.DIALOGUE ||
                        smRes.segment.type == SegmentType.THOUGHT
                    if (!isSpeechOrThought) continue
                    // 已明确前置/后置说话人的句段无需消耗模型算力
                    if (!smRes.isAmbiguous) continue

                    val cacheKey = buildCacheKey(bookKey, smRes.segment.text)
                    if (cacheKey.isEmpty() || cache.containsKey(cacheKey)) continue

                    val candidates = buildCandidatesForPreload(bookKey, isolatedSm, smRes)
                    val pick = backend.chooseSpeaker(
                        recentAnnotatedLines = rawHistory.toList(),
                        targetUtterance = smRes.segment.text,
                        candidates = candidates,
                        currentParagraph = para,
                        allowBlockForLock = true
                    )
                    if (pick != null) {
                        putCache(cacheKey, PreloadedVerdict(pick.first, "滑动预读缓存(${pick.second})"))
                        isolatedSm.overrideLastSpeaker(bookKey, pick.first)
                    }
                    // 低功耗温和让步，避免手机持续满载发烫
                    delay(15L)
                }
            }

            if (rawHistory.size >= 4) rawHistory.removeFirst()
            rawHistory.addLast(para.take(130))
        }
    }

    private fun buildCandidatesForPreload(
        bookKey: String,
        sm: DialogueStateMachine,
        smRes: DialogueStateMachine.StateAttributionResult
    ): List<Pair<String, String>> {
        val map = LinkedHashMap<String, String>()
        for (c in sm.getActiveCastSnapshot(bookKey).take(6)) {
            val gLabel = when (roleRegistry.inferGenderForName(bookKey, c.name)) {
                Gender.FEMALE -> "女"
                Gender.MALE -> "男"
                else -> "未知"
            }
            map[c.name] = gLabel
        }
        for (k in smRes.candidateScores.keys) {
            if (!k.startsWith("__") && !map.containsKey(k) && map.size < 8) {
                val g = roleRegistry.inferGenderForName(bookKey, k)
                map[k] = if (g == Gender.FEMALE) "女" else "男"
            }
        }
        return map.entries.map { it.key to it.value }
    }

    private fun ensureLocalParagraphFile(book: BookProjectEntity): File? {
        extractedBookFiles[book.id]?.takeIf { it.exists() && it.length() > 0 }?.let { return it }
        val uriStr = book.sourceUri.takeIf { it.isNotBlank() } ?: return null
        val outFile = File(context.cacheDir, "preload_book_${book.id}.txt")
        if (outFile.exists() && outFile.length() > 0L) {
            extractedBookFiles[book.id] = outFile
            return outFile
        }
        return runCatching {
            val uri = Uri.parse(uriStr)
            if (!uri.scheme.equals("content", ignoreCase = true)) return null
            val ok = context.contentResolver.openInputStream(uri)?.use { stream ->
                outFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    TextExtractor.extract(book.fileName, stream) { para ->
                        writer.write(para)
                        writer.newLine()
                    }
                }
                true
            } ?: false
            if (ok && outFile.exists() && outFile.length() > 0L) {
                extractedBookFiles[book.id] = outFile
                outFile
            } else {
                outFile.delete()
                null
            }
        }.getOrNull()
    }

    private fun locateChapterIndexInFile(
        paraFile: File,
        index: com.multitts.assigner.engine.ParagraphFileChapterIndex,
        snippet: String,
        hintChapterIdx: Int
    ): Int {
        // 先在 hintChapterIdx 附近局部查找（O(1) 秒定位）
        if (hintChapterIdx in index.chapters.indices) {
            for (chIdx in hintChapterIdx..minOf(index.chapters.lastIndex, hintChapterIdx + 3)) {
                val span = index.chapters[chIdx]
                val paras = readChapterParagraphs(paraFile, span.startLine, span.endLineExclusive)
                if (paras.any { normalizeText(it).contains(snippet) }) return chIdx
            }
        }
        // 全文件流式顺序查找命中行号
        var matchedLine = -1
        var lineIdx = 0
        paraFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (normalizeText(line).contains(snippet)) {
                    matchedLine = lineIdx
                    break
                }
                lineIdx++
            }
        }
        if (matchedLine < 0) return -1
        return index.chapters.indexOfFirst { matchedLine in it.startLine until it.endLineExclusive }
    }

    private fun readChapterParagraphs(paraFile: File, startLine: Int, endLineExclusive: Int): List<String> {
        val result = ArrayList<String>((endLineExclusive - startLine).coerceIn(16, 400))
        var idx = 0
        paraFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (idx < endLineExclusive) {
                val line = reader.readLine() ?: break
                if (idx >= startLine) {
                    val t = line.trim()
                    if (t.length >= 2) result.add(t)
                }
                idx++
            }
        }
        return result
    }

    private fun putCache(key: String, verdict: PreloadedVerdict) {
        if (cache.size >= maxCacheEntries) {
            // 清理最老的约 20% 缓存条目
            val oldest = cache.entries.sortedBy { it.value.cachedAtMs }.take(maxCacheEntries / 5)
            oldest.forEach { cache.remove(it.key) }
        }
        cache[key] = verdict
    }

    companion object {
        private const val IDLE_PRELOAD_STOP_MS = 5 * 60_000L

        internal fun normalizeText(text: String): String {
            return text.replace(Regex("""[\s“”「」『』"'.,，。！？!?：:；;—\-…]"""), "")
        }

        internal fun buildCacheKey(bookKey: String, utteranceText: String): String {
            val norm = normalizeText(utteranceText)
            if (norm.length < 3) return ""
            return "${bookKey.trim()}|${norm.take(64)}"
        }
    }
}
