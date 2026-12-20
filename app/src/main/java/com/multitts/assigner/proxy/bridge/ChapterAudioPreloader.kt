package com.multitts.assigner.proxy.bridge

import android.content.Context
import android.net.Uri
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.engine.BookChapterLocator
import com.multitts.assigner.engine.LegadoClient
import com.multitts.assigner.engine.LegadoConfig
import com.multitts.assigner.engine.ParagraphFileChapterIndex
import com.multitts.assigner.engine.TextExtractor
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.ChapterDialoguePreloader
import com.multitts.assigner.proxy.compat.ProxySettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 整章音频提前预读与零卡顿缓存引擎（ChapterAudioPreloader）：
 *
 * 解决听书卡顿与“提前预读一整章”未落地的核心瓶颈：
 * 1. 所有推理模式（轻量离线 / 智能切换 / 增强精准）均生效，不再依赖 GGUF 模型；
 * 2. 实时听书每播放一段后，后台自动定位当前章节 N 及段落游标 i，静默提前归属并合成
 *    当前章剩余全部段落（及下一章 N+1 开头 12 段）的完整 WAV 音频（含 Sonic 调音与音效）；
 * 3. 阅读 App 请求下一段 /tts 时优先命中 WAV 内存缓存，< 2ms 直接返回，彻底消灭句间停顿与卡顿；
 * 4. 严格实时优先抢占：只要有实时 /tts 请求进入，后台预合成立即让步暂停，绝不抢占 MultiTTS 锁；
 * 5. 任何语速/音调/音量、音色或角色改动自动递增 epoch 失效旧缓存，保证新调音秒生效。
 */
class ChapterAudioPreloader(
    private val context: Context,
    private val db: AppDatabase,
    private val coordinator: AttributionCoordinator,
    private val downstream: MultiTtsDownstreamClient,
    private val settingsProvider: () -> ProxySettings,
    private val legadoConfigProvider: () -> LegadoConfig = { LegadoConfig() }
) {
    private data class CachedAudioEntry(
        val wavBytes: ByteArray,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val liveRequestsInFlight = AtomicInteger(0)
    private val cacheEpoch = AtomicLong(1L)

    // 有界 LRU WAV 内存缓存（容量随用户设置的预加载章节数 1~5 章动态伸缩，最高 96 MB / 350 段）
    private val cacheLock = Any()
    private val audioCache = LinkedHashMap<String, CachedAudioEntry>(128, 0.75f, true)
    private var totalCachedBytes: Long = 0L

    // 本地已抽取段落文件与章节索引缓存
    private val extractedBookFiles = ConcurrentHashMap<Long, File>()
    private val chapterIndexCache = ConcurrentHashMap<Long, ParagraphFileChapterIndex>()

    // 当前活跃章节及后续预读章节内存镜像（O(1) 定位当前播放段，避免反复扫盘）
    @Volatile
    private var activeBookKey: String = ""
    @Volatile
    private var activeChapterIdx: Int = -1
    @Volatile
    private var activeChapterParagraphs: List<String> = emptyList()
    @Volatile
    private var upcomingChapters: List<List<String>> = emptyList()
    @Volatile
    private var loadedUpcomingTargetCount: Int = 0
    @Volatile
    private var playbackCursor: Int = -1

    @Volatile
    private var prebuildJob: Job? = null
    @Volatile
    private var lastLocateFailAtMs: Long = 0L

    /** 通知有实时 /tts 请求正在处理，后台预合成立即让步 */
    fun onLiveRequestStart() {
        liveRequestsInFlight.incrementAndGet()
    }

    /** 实时 /tts 请求结束，恢复后台预合成 */
    fun onLiveRequestEnd() {
        val next = liveRequestsInFlight.decrementAndGet()
        if (next < 0) liveRequestsInFlight.set(0)
    }

    /** 任何调音/音色/角色/预加载章数变更后立即失效旧 WAV 缓存 */
    fun invalidateCache() {
        cacheEpoch.incrementAndGet()
        prebuildJob?.cancel()
        synchronized(cacheLock) {
            audioCache.clear()
            totalCachedBytes = 0L
        }
    }

    /** 0ms 查询已提前合成好的整段 WAV 音频 */
    fun lookupCachedWav(bookKey: String, paragraph: String, settings: ProxySettings): ByteArray? {
        if (settings.preloadChapterCount <= 0) return null
        val norm = normalizeForAudioKey(paragraph)
        if (norm.length < 2) return null
        val sig = buildTuningSignature(settings)
        val exactKey = buildAudioKey(bookKey, norm, sig)
        synchronized(cacheLock) {
            audioCache[exactKey]?.let { return it.wavBytes }
        }
        return null
    }

    /**
     * 实时 /tts 返回后异步调用：推进游标并确保按用户设置的预加载章节数（0~5 章）在后台持续预合成。
     */
    fun onParagraphServed(bookKey: String, paragraph: String, settings: ProxySettings) {
        val preloadCount = settings.preloadChapterCount.coerceIn(0, 5)
        if (preloadCount <= 0) {
            prebuildJob?.cancel()
            return
        }
        val norm = normalizeForAudioKey(paragraph)
        if (norm.length < 4) return

        val neededUpcoming = (preloadCount - 1).coerceAtLeast(0)

        // 1. 快路径：命中当前已加载的章节段落，直接推进游标
        if (bookKey == activeBookKey && activeChapterParagraphs.isNotEmpty()) {
            val hitIdx = findParagraphIndexInList(activeChapterParagraphs, norm, playbackCursor)
            if (hitIdx >= 0) {
                playbackCursor = hitIdx
                // 若用户调大了预加载章数且后续章尚未补齐，顺手拉取缺失的后续章
                if (activeChapterIdx >= 0 && loadedUpcomingTargetCount < neededUpcoming) {
                    launchChapterLocateAndPrebuild(bookKey, norm, settings, preloadNextOnly = true)
                } else {
                    ensurePrebuildRunning(bookKey, settings)
                }
                return
            }
            // 若命中了已预读的后续某章，平滑推进章节窗口并补齐尾部章节
            val upcomingSnap = upcomingChapters
            if (upcomingSnap.isNotEmpty()) {
                for (uIdx in upcomingSnap.indices) {
                    val nextHit = findParagraphIndexInList(upcomingSnap[uIdx], norm, 0)
                    if (nextHit >= 0) {
                        activeChapterIdx = if (activeChapterIdx >= 0) activeChapterIdx + uIdx + 1 else -1
                        activeChapterParagraphs = upcomingSnap[uIdx]
                        upcomingChapters = upcomingSnap.drop(uIdx + 1)
                        loadedUpcomingTargetCount = upcomingChapters.size
                        playbackCursor = nextHit
                        launchChapterLocateAndPrebuild(bookKey, norm, settings, preloadNextOnly = true)
                        return
                    }
                }
            }
        }

        // 2. 慢路径：首次播放或换章/跳章，节流 4 秒避免无源书反复查库
        val now = System.currentTimeMillis()
        if (bookKey == activeBookKey && activeChapterParagraphs.isEmpty() && now - lastLocateFailAtMs < 4_000L) {
            return
        }
        launchChapterLocateAndPrebuild(bookKey, norm, settings, preloadNextOnly = false)
    }

    private fun launchChapterLocateAndPrebuild(
        bookKey: String,
        normParagraph: String,
        settings: ProxySettings,
        preloadNextOnly: Boolean
    ) {
        val targetChapters = settings.preloadChapterCount.coerceIn(0, 5)
        if (targetChapters <= 0) {
            prebuildJob?.cancel()
            return
        }
        val oldJob = prebuildJob
        prebuildJob = scope.launch {
            oldJob?.cancel()
            runCatching {
                val book = findBookByTitle(bookKey)
                if (book == null) {
                    lastLocateFailAtMs = System.currentTimeMillis()
                    return@launch
                }
                val loaded = loadChaptersWindow(book, normParagraph, preloadNextOnly, targetChapters)
                if (!loaded) {
                    lastLocateFailAtMs = System.currentTimeMillis()
                    return@launch
                }
                activeBookKey = bookKey
                runPrebuildLoop(bookKey, settings)
            }
        }
    }

    private fun ensurePrebuildRunning(bookKey: String, settings: ProxySettings) {
        if (settings.preloadChapterCount <= 0) {
            prebuildJob?.cancel()
            return
        }
        if (prebuildJob?.isActive == true && activeBookKey == bookKey) return
        prebuildJob = scope.launch {
            runCatching {
                runPrebuildLoop(bookKey, settings)
            }
        }
    }

    /**
     * 核心后台多章预合成循环：
     * 从 playbackCursor + 1 起，按用户设置的预加载章数（1~5 章）持续预合成后续段落。
     */
    private suspend fun runPrebuildLoop(bookKey: String, initialSettings: ProxySettings) {
        val startEpoch = cacheEpoch.get()
        var currentCursor = playbackCursor.coerceAtLeast(-1)
        var synthIdx = currentCursor + 1

        while (scope.isActive && activeBookKey == bookKey && cacheEpoch.get() == startEpoch) {
            val curSettings = settingsProvider()
            val preloadCount = curSettings.preloadChapterCount.coerceIn(0, 5)
            if (preloadCount <= 0) break

            // 若用户跳到更后面，自动快进到用户当前位置之后
            val latestCursor = playbackCursor
            if (latestCursor > currentCursor) {
                currentCursor = latestCursor
                if (synthIdx <= latestCursor) {
                    synthIdx = latestCursor + 1
                }
            }

            // 构造当前章剩余 + 后续 (preloadCount - 1) 章的连续视窗
            val curList = activeChapterParagraphs
            val extraCount = (preloadCount - 1).coerceAtLeast(0)
            val upcomingFlat = if (extraCount > 0) {
                upcomingChapters.take(extraCount).flatten()
            } else {
                emptyList()
            }
            val totalAvailable = curList.size + upcomingFlat.size
            val maxAhead = maxAheadParagraphsFor(preloadCount)
            val maxAheadIdx = minOf(totalAvailable - 1, currentCursor + maxAhead)
            if (synthIdx > maxAheadIdx || synthIdx < 0) {
                // 目标预加载窗口已全部预合成完毕，安静退出
                break
            }

            val para = if (synthIdx < curList.size) curList[synthIdx] else upcomingFlat[synthIdx - curList.size]
            val lookahead = when {
                synthIdx + 1 < curList.size -> curList[synthIdx + 1]
                synthIdx + 1 < totalAvailable -> upcomingFlat[synthIdx + 1 - curList.size]
                else -> null
            }
            synthIdx++

            val norm = normalizeForAudioKey(para)
            if (norm.length < 2) continue

            val sig = buildTuningSignature(curSettings)
            val key = buildAudioKey(bookKey, norm, sig)
            val alreadyCached = synchronized(cacheLock) { audioCache.containsKey(key) }
            if (alreadyCached) continue

            // 严格让步：只要有实时 /tts 请求在飞，立即等待其完成，绝不阻塞实时听书
            while (liveRequestsInFlight.get() > 0) {
                delay(80L)
                yield()
                if (cacheEpoch.get() != startEpoch || activeBookKey != bookKey) return
            }

            // 先检查归属与音频合成（recordToLiveLog = false，不污染实时日志与状态机偏移）
            val decisions = runCatching {
                coordinator.attributeParagraph(
                    bookName = bookKey,
                    paragraph = para,
                    settings = curSettings,
                    lookaheadParagraph = lookahead,
                    recordToLiveLog = false
                )
            }.getOrNull().orEmpty()
            if (decisions.isEmpty()) continue

            // 合成前再次检查是否有实时请求插队
            while (liveRequestsInFlight.get() > 0) {
                delay(80L)
                yield()
                if (cacheEpoch.get() != startEpoch || activeBookKey != bookKey) return
            }

            val synthResult = runCatching {
                downstream.synthesizeDecisionsWav(
                    decisions = decisions,
                    bookKey = bookKey,
                    speed = 50,
                    settings = curSettings,
                    roleRegistry = coordinator.roleRegistry,
                    diagnostics = null,
                    originalParagraph = para
                )
            }.getOrNull()

            val wav = synthResult?.wavBytes
            if (wav != null && wav.size > 44 && cacheEpoch.get() == startEpoch) {
                putAudioCache(key, wav, preloadCount)
            }

            // 温和节流，保持手机不发烫且随时可被实时请求抢占
            delay(30L)
            yield()
        }
    }

    private suspend fun loadChaptersWindow(
        book: BookProjectEntity,
        normParagraph: String,
        preloadNextOnly: Boolean,
        targetChapterCount: Int
    ): Boolean {
        val neededUpcoming = (targetChapterCount - 1).coerceIn(0, 4)

        // 1. 优先从本地持久化书库文件读取（0 网络延迟、支持多章秒读）
        if (!book.sourceUri.isNullOrBlank()) {
            val paraFile = ensureLocalParagraphFile(book)
            if (paraFile != null) {
                val index = chapterIndexCache.getOrPut(book.id) {
                    BookChapterLocator.indexParagraphFile(paraFile)
                }
                if (index.chapters.isNotEmpty()) {
                    if (preloadNextOnly && activeChapterIdx in index.chapters.indices) {
                        val loadedUpcoming = buildList {
                            for (offset in 1..neededUpcoming) {
                                val nextIdx = activeChapterIdx + offset
                                if (nextIdx in index.chapters.indices) {
                                    val span = index.chapters[nextIdx]
                                    add(readChapterParagraphs(paraFile, span.startLine, span.endLineExclusive))
                                }
                            }
                        }
                        upcomingChapters = loadedUpcoming
                        loadedUpcomingTargetCount = neededUpcoming
                        return true
                    }
                    val matchedCh = locateChapterIndexInFile(paraFile, index, normParagraph, activeChapterIdx)
                    if (matchedCh in index.chapters.indices) {
                        val span = index.chapters[matchedCh]
                        val curParas = readChapterParagraphs(paraFile, span.startLine, span.endLineExclusive)
                        val loadedUpcoming = buildList {
                            for (offset in 1..neededUpcoming) {
                                val nextIdx = matchedCh + offset
                                if (nextIdx in index.chapters.indices) {
                                    val nextSpan = index.chapters[nextIdx]
                                    add(readChapterParagraphs(paraFile, nextSpan.startLine, nextSpan.endLineExclusive))
                                }
                            }
                        }
                        activeChapterIdx = matchedCh
                        activeChapterParagraphs = curParas
                        upcomingChapters = loadedUpcoming
                        loadedUpcomingTargetCount = neededUpcoming
                        playbackCursor = findParagraphIndexInList(curParas, normParagraph, 0).coerceAtLeast(0)
                        return curParas.isNotEmpty()
                    }
                }
            }
        }

        // 2. 其次从 Legado 阅读 Web 服务拉取当前章及后续 (targetChapterCount - 1) 章
        val bookUrl = book.legadoBookUrl.takeIf { it.isNotBlank() } ?: return false
        val legadoCfg = legadoConfigProvider()
        val chapters = runCatching {
            LegadoClient.fetchChapterList(context, legadoCfg, bookUrl, null).getOrNull()
        }.getOrNull().orEmpty().filter { !it.isVolume }
        if (chapters.isEmpty()) return false

        if (preloadNextOnly && activeChapterIdx in chapters.indices) {
            val existing = upcomingChapters.take(neededUpcoming)
            val loadedUpcoming = ArrayList<List<String>>(neededUpcoming)
            loadedUpcoming.addAll(existing)
            for (offset in (existing.size + 1)..neededUpcoming) {
                val nextIdx = activeChapterIdx + offset
                if (nextIdx in chapters.indices) {
                    val raw = runCatching {
                        LegadoClient.fetchChapterContent(context, legadoCfg, bookUrl, chapters[nextIdx].index, null).getOrNull()
                    }.getOrNull().orEmpty()
                    val paras = LegadoClient.splitContentToParagraphs(raw)
                    if (paras.isNotEmpty()) loadedUpcoming.add(paras)
                }
            }
            upcomingChapters = loadedUpcoming
            loadedUpcomingTargetCount = neededUpcoming
            return true
        }

        val anchor = if (activeChapterIdx in chapters.indices) {
            activeChapterIdx
        } else {
            book.legadoLastChapterIndex.coerceIn(0, chapters.lastIndex)
        }
        val probeOrder = buildList {
            add(anchor)
            for (d in 1..4) {
                if (anchor + d in chapters.indices) add(anchor + d)
                if (anchor - d in chapters.indices) add(anchor - d)
            }
        }

        var matchedIdx = -1
        val fetchedMap = HashMap<Int, List<String>>()
        for (idx in probeOrder) {
            val content = runCatching {
                LegadoClient.fetchChapterContent(context, legadoCfg, bookUrl, chapters[idx].index, null).getOrNull()
            }.getOrNull().orEmpty()
            if (content.isBlank()) continue
            val paras = LegadoClient.splitContentToParagraphs(content)
            fetchedMap[idx] = paras
            if (findParagraphIndexInList(paras, normParagraph, 0) >= 0) {
                matchedIdx = idx
                break
            }
        }
        if (matchedIdx < 0) return false

        val curParas = fetchedMap[matchedIdx].orEmpty()
        val loadedUpcoming = buildList {
            for (offset in 1..neededUpcoming) {
                val nextIdx = matchedIdx + offset
                if (nextIdx in chapters.indices) {
                    val paras = fetchedMap[nextIdx] ?: runCatching {
                        val raw = LegadoClient.fetchChapterContent(context, legadoCfg, bookUrl, chapters[nextIdx].index, null).getOrNull().orEmpty()
                        LegadoClient.splitContentToParagraphs(raw)
                    }.getOrNull().orEmpty()
                    if (paras.isNotEmpty()) add(paras)
                }
            }
        }

        activeChapterIdx = matchedIdx
        activeChapterParagraphs = curParas
        upcomingChapters = loadedUpcoming
        loadedUpcomingTargetCount = neededUpcoming
        playbackCursor = findParagraphIndexInList(curParas, normParagraph, 0).coerceAtLeast(0)
        return curParas.isNotEmpty()
    }

    private suspend fun findBookByTitle(bookKey: String): BookProjectEntity? {
        val all = runCatching { db.bookDao().getAll() }.getOrDefault(emptyList())
        return all.firstOrNull { it.title == bookKey }
            ?: all.firstOrNull { it.title.contains(bookKey) || bookKey.contains(it.title) }
            ?: all.maxByOrNull { it.id }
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
        index: ParagraphFileChapterIndex,
        normParagraph: String,
        hintChapterIdx: Int
    ): Int {
        val anchor = normParagraph.take(20)
        if (anchor.length < 4) return -1
        if (hintChapterIdx in index.chapters.indices) {
            for (chIdx in hintChapterIdx..minOf(index.chapters.lastIndex, hintChapterIdx + 3)) {
                val span = index.chapters[chIdx]
                val paras = readChapterParagraphs(paraFile, span.startLine, span.endLineExclusive)
                if (findParagraphIndexInList(paras, normParagraph, 0) >= 0) return chIdx
            }
        }
        var matchedLine = -1
        var lineIdx = 0
        paraFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                val lineNorm = normalizeForAudioKey(line)
                if (lineNorm.contains(anchor) || (lineNorm.length >= 10 && normParagraph.contains(lineNorm.take(18)))) {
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

    private fun findParagraphIndexInList(paragraphs: List<String>, normQuery: String, hintIdx: Int): Int {
        if (paragraphs.isEmpty() || normQuery.length < 4) return -1
        val anchor = normQuery.take(22)
        // 先在 hintIdx 附近局部搜索（快路径）
        val start = (hintIdx - 1).coerceAtLeast(0)
        val end = minOf(paragraphs.lastIndex, hintIdx + 12)
        for (i in start..end) {
            if (isParagraphMatch(paragraphs[i], normQuery, anchor)) return i
        }
        for (i in paragraphs.indices) {
            if (i in start..end) continue
            if (isParagraphMatch(paragraphs[i], normQuery, anchor)) return i
        }
        return -1
    }

    private fun isParagraphMatch(candidate: String, normQuery: String, anchor: String): Boolean {
        val candNorm = normalizeForAudioKey(candidate)
        if (candNorm.length < 4) return false
        if (candNorm == normQuery) return true
        if (candNorm.contains(anchor)) return true
        if (candNorm.length >= 10 && normQuery.contains(candNorm.take(20))) return true
        return false
    }

    private fun putAudioCache(key: String, wavBytes: ByteArray, preloadCount: Int) {
        val maxBytes = maxCacheBytesFor(preloadCount)
        val maxEntries = maxCacheEntriesFor(preloadCount)
        synchronized(cacheLock) {
            audioCache.remove(key)?.let { old -> totalCachedBytes -= old.wavBytes.size }
            audioCache[key] = CachedAudioEntry(wavBytes)
            totalCachedBytes += wavBytes.size
            val iter = audioCache.entries.iterator()
            while ((totalCachedBytes > maxBytes || audioCache.size > maxEntries) && iter.hasNext()) {
                val oldest = iter.next()
                if (oldest.key == key) break
                totalCachedBytes -= oldest.value.wavBytes.size
                iter.remove()
            }
        }
    }

    private fun maxCacheBytesFor(preloadCount: Int): Long =
        (20L * preloadCount).coerceIn(20L, 96L) * 1024L * 1024L

    private fun maxCacheEntriesFor(preloadCount: Int): Int =
        (70 * preloadCount).coerceIn(70, 350)

    private fun maxAheadParagraphsFor(preloadCount: Int): Int =
        (65 * preloadCount).coerceIn(65, 320)

    private fun buildTuningSignature(settings: ProxySettings): String {
        val gSpd = (settings.globalVoiceSpeed * 100).toInt()
        val gPit = (settings.globalVoicePitch * 100).toInt()
        val gVol = (settings.globalVoiceVolume * 100).toInt()
        return "${cacheEpoch.get()}_${gSpd}_${gPit}_${gVol}_${settings.inferenceMode.ordinal}_${settings.downstreamMode.ordinal}_${settings.enableSoundEffects}_${settings.pauseBetweenRolesMs}"
    }

    companion object {
        internal fun normalizeForAudioKey(text: String): String {
            return ChapterDialoguePreloader.normalizeText(text)
        }

        internal fun buildAudioKey(bookKey: String, normalizedText: String, tuningSig: String): String {
            return "${bookKey.trim()}|$tuningSig|${normalizedText.take(80)}"
        }
    }
}
