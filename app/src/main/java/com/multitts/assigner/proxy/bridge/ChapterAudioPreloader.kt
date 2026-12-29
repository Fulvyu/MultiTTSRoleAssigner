package com.multitts.assigner.proxy.bridge

import android.content.Context
import android.net.Uri
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.engine.BookChapterLocator
import com.multitts.assigner.engine.LegadoClient
import com.multitts.assigner.engine.LegadoConfig
import com.multitts.assigner.engine.ParagraphFileChapterIndex
import com.multitts.assigner.engine.TextExtractor
import com.multitts.assigner.proxy.ProxyBridgeSync
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.ChapterDialoguePreloader
import com.multitts.assigner.proxy.compat.ProxySettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class AudioPreloadStats(
    val cachedCount: Int = 0,
    val cachedMb: Float = 0f,
    val targetChapters: Int = 2,
    val hitCount: Long = 0L,
    val missCount: Long = 0L,
    val activeChapterTitle: String = "",
    val isPrebuilding: Boolean = false,
    val statusText: String = "预读待命"
) {
    val hitRatePercent: Int
        get() {
            val total = hitCount + missCount
            return if (total <= 0L) 0 else ((hitCount * 100L) / total).toInt().coerceIn(0, 100)
        }
}

/**
 * 二级 WAV 音频缓存（L1 热内存 + L2 磁盘）：
 *   - L1：有界 LRU 内存缓存（默认最多 24 段 / 20MB），O(1) 极速命中并严格控制 RAM 占用（为 2B/4B 大模型留出充裕内存）；
 *   - L2：私有磁盘目录 `cacheDir/audio_preload/`（最高 250MB / 1200 段），真正存下完整 5 章高采样率 WAV，超限自动 LRU 淘汰；
 *   - 模糊匹配：在精确 Key 未命中时，自动按标准化文本 ≥85% 重合包含匹配阅读 MD3 切分/净化导致的细微差异。
 */
internal class TwoTierWavCache(
    private val diskDir: File,
    private val l1MaxEntries: Int = 24,
    private val l1MaxBytes: Long = 20L * 1024L * 1024L
) {
    private data class L1Entry(
        val wavBytes: ByteArray,
        val normText: String,
        val bookKey: String,
        val voiceSig: String
    )

    private data class L2Entry(
        val key: String,
        val bookKey: String,
        val normText: String,
        val voiceSig: String,
        val file: File,
        val sizeBytes: Long
    )

    private val lock = Any()
    private val l1Cache = LinkedHashMap<String, L1Entry>(32, 0.75f, true)
    private var l1TotalBytes: Long = 0L

    private val l2Cache = LinkedHashMap<String, L2Entry>(256, 0.75f, true)
    private var l2TotalBytes: Long = 0L

    init {
        // 启动时清理历史遗留的临时缓存文件，避免跨版本/重启堆积磁盘垃圾
        runCatching {
            if (diskDir.exists()) {
                diskDir.listFiles()?.forEach { it.delete() }
            } else {
                diskDir.mkdirs()
            }
        }
    }

    fun containsKey(key: String): Boolean {
        synchronized(lock) {
            if (l1Cache.containsKey(key)) return true
            val l2 = l2Cache[key] ?: return false
            return l2.file.exists() && l2.file.length() > 44L
        }
    }

    fun put(
        key: String,
        bookKey: String,
        normText: String,
        voiceSig: String,
        wavBytes: ByteArray,
        preloadChapters: Int
    ) {
        if (wavBytes.size <= 44) return
        val chapters = preloadChapters.coerceIn(1, 5)
        val l2MaxBytes = (chapters * 50L).coerceIn(50L, 250L) * 1024L * 1024L
        val l2MaxEntries = (chapters * 240).coerceIn(120, 1200)

        // 1. 原子落盘至 L2
        diskDir.mkdirs()
        val fileName = "${sha256Hex(key)}.wav"
        val targetFile = File(diskDir, fileName)
        val tmpFile = File(diskDir, "$fileName.tmp")
        val written = runCatching {
            tmpFile.writeBytes(wavBytes)
            if (targetFile.exists()) targetFile.delete()
            tmpFile.renameTo(targetFile) || run {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
                true
            }
        }.getOrDefault(false)

        synchronized(lock) {
            // 更新 L1 热内存
            l1Cache.remove(key)?.let { l1TotalBytes -= it.wavBytes.size }
            l1Cache[key] = L1Entry(wavBytes, normText, bookKey, voiceSig)
            l1TotalBytes += wavBytes.size
            val l1Iter = l1Cache.entries.iterator()
            while ((l1TotalBytes > l1MaxBytes || l1Cache.size > l1MaxEntries) && l1Iter.hasNext()) {
                val oldest = l1Iter.next()
                if (oldest.key == key) break
                l1TotalBytes -= oldest.value.wavBytes.size
                l1Iter.remove()
            }

            // 更新 L2 磁盘索引
            if (written && targetFile.exists()) {
                val actualLen = targetFile.length()
                l2Cache.remove(key)?.let { l2TotalBytes -= it.sizeBytes }
                l2Cache[key] = L2Entry(key, bookKey, normText, voiceSig, targetFile, actualLen)
                l2TotalBytes += actualLen
                val l2Iter = l2Cache.entries.iterator()
                while ((l2TotalBytes > l2MaxBytes || l2Cache.size > l2MaxEntries) && l2Iter.hasNext()) {
                    val oldest = l2Iter.next()
                    if (oldest.key == key) break
                    l2TotalBytes -= oldest.value.sizeBytes
                    runCatching { oldest.value.file.delete() }
                    l2Iter.remove()
                }
            } else {
                runCatching { tmpFile.delete() }
            }
        }
    }

    fun lookup(exactKey: String, bookKey: String, normText: String, voiceSig: String): ByteArray? {
        val candidateEntry: Pair<String, L2Entry>?
        synchronized(lock) {
            l1Cache[exactKey]?.let { return it.wavBytes }
            val exactL2 = l2Cache[exactKey]
            if (exactL2 != null) {
                candidateEntry = exactKey to exactL2
            } else if (normText.length >= 6) {
                // 模糊兜底：匹配同书同调音签名下，因阅读切句或轻度净化差异（≥85% 重合）导致的未命中
                val normBook = bookKey.trim()
                val l1Fuzzy = l1Cache.entries.lastOrNull { (_, e) ->
                    e.bookKey == normBook && e.voiceSig == voiceSig && isNearSameText(e.normText, normText)
                }
                if (l1Fuzzy != null) return l1Fuzzy.value.wavBytes

                val l2Fuzzy = l2Cache.entries.lastOrNull { (_, e) ->
                    e.bookKey == normBook && e.voiceSig == voiceSig && isNearSameText(e.normText, normText)
                }
                candidateEntry = l2Fuzzy?.let { it.key to it.value }
            } else {
                candidateEntry = null
            }
        }

        val (resolvedKey, l2) = candidateEntry ?: return null
        val bytes = runCatching {
            if (l2.file.exists() && l2.file.length() > 44L) l2.file.readBytes() else null
        }.getOrNull()

        if (bytes == null || bytes.size <= 44) {
            synchronized(lock) {
                l2Cache.remove(resolvedKey)?.let { l2TotalBytes -= it.sizeBytes }
            }
            return null
        }

        // L2 命中后回填到 L1 热内存，避免复听抖动
        synchronized(lock) {
            l1Cache.remove(resolvedKey)?.let { l1TotalBytes -= it.wavBytes.size }
            l1Cache[resolvedKey] = L1Entry(bytes, l2.normText, l2.bookKey, l2.voiceSig)
            l1TotalBytes += bytes.size
            val l1Iter = l1Cache.entries.iterator()
            while ((l1TotalBytes > l1MaxBytes || l1Cache.size > l1MaxEntries) && l1Iter.hasNext()) {
                val oldest = l1Iter.next()
                if (oldest.key == resolvedKey) break
                l1TotalBytes -= oldest.value.wavBytes.size
                l1Iter.remove()
            }
        }
        return bytes
    }

    fun invalidate() {
        val filesToDelete: List<File>
        synchronized(lock) {
            l1Cache.clear()
            l1TotalBytes = 0L
            filesToDelete = l2Cache.values.map { it.file }
            l2Cache.clear()
            l2TotalBytes = 0L
        }
        filesToDelete.forEach { f -> runCatching { f.delete() } }
        runCatching {
            diskDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun snapshot(): Pair<Int, Float> {
        synchronized(lock) {
            val count = l2Cache.size.coerceAtLeast(l1Cache.size)
            val bytes = l2TotalBytes.coerceAtLeast(l1TotalBytes)
            return count to (bytes / (1024f * 1024f))
        }
    }

    companion object {
        internal fun isNearSameText(a: String, b: String): Boolean {
            if (a == b) return true
            val minLen = minOf(a.length, b.length)
            val maxLen = maxOf(a.length, b.length)
            if (minLen < 6 || maxLen <= 0) return false
            if (minLen * 100 < maxLen * 85) return false
            return a.contains(b) || b.contains(a)
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (byte in digest) {
                val hex = (byte.toInt() and 0xFF).toString(16)
                if (hex.length == 1) sb.append('0')
                sb.append(hex)
            }
            return sb.toString()
        }
    }
}

/**
 * 整章音频提前预读与零卡顿二级缓存引擎（ChapterAudioPreloader）：
 *   1. L1 热内存（24 段 ~20MB）+ L2 磁盘私有缓存（最高 250MB / 1200 段），真正存下完整 5 章高采样率 WAV；
 *   2. 实时听书请求到来立即抢占并中断后台正在合成的切片，且实时结束后退让 220ms 再续跑，绝不抢锁卡音；
 *   3. 定位 Legado 章节时先查实时 `durChapterIndex`（15s 缓存）与真实 `LegadoConfig`，探测 ±6 章；
 *   4. 使用状态机完全隔离的 `preloadCoordinator`，绝不污染实时听书主状态机上下文；
 *   5. 绝不因单次 MISS 就自杀重启后台预读，连续 3 次窗口外未命中才平滑重定位。
 */
class ChapterAudioPreloader(
    private val context: Context,
    private val db: AppDatabase,
    private val coordinator: AttributionCoordinator,
    private val downstream: MultiTtsDownstreamClient,
    private val settingsProvider: () -> ProxySettings,
    private val legadoConfigProvider: () -> LegadoConfig = { LegadoConfig() },
    private val rulesVersionProvider: () -> Long = { 0L },
    private val adFilterVersionProvider: () -> Long = { 0L }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val liveRequestsInFlight = AtomicInteger(0)
    private val cacheEpoch = AtomicLong(1L)

    private val wavCache = TwoTierWavCache(
        diskDir = File(context.cacheDir, "audio_preload")
    )

    private val preloadCoordinator: AttributionCoordinator by lazy {
        coordinator.createIsolatedPreloadCoordinator()
    }

    // 统计与实时状态
    private val _stats = MutableStateFlow(AudioPreloadStats())
    val stats: StateFlow<AudioPreloadStats> = _stats.asStateFlow()
    private val hitCounter = AtomicLong(0L)
    private val missCounter = AtomicLong(0L)

    // 本地已抽取段落文件与章节索引缓存
    private val extractedBookFiles = ConcurrentHashMap<Long, File>()
    private val chapterIndexCache = ConcurrentHashMap<Long, ParagraphFileChapterIndex>()

    // 15 秒 Legado 书架缓存（实时读取 durChapterIndex）
    @Volatile
    private var cachedBookshelfAtMs: Long = 0L
    @Volatile
    private var cachedBookshelfBooks: List<LegadoBookInfo> = emptyList()

    // 当前活跃章节及后续预读章节内存镜像
    @Volatile
    private var activeBookKey: String = ""
    @Volatile
    private var activeChapterIdx: Int = -1
    @Volatile
    private var activeChapterTitle: String = ""
    @Volatile
    private var activeChapterParagraphs: List<String> = emptyList()
    @Volatile
    private var upcomingChapters: List<Pair<String, List<String>>> = emptyList()
    @Volatile
    private var loadedUpcomingTargetCount: Int = 0
    @Volatile
    private var playbackCursor: Int = -1
    @Volatile
    private var consecutiveWindowMisses: Int = 0

    @Volatile
    private var prebuildJob: Job? = null
    @Volatile
    private var lastLocateFailAtMs: Long = 0L
    @Volatile
    private var lastLiveServedAtMs: Long = 0L

    /** 空闲或停止代理时中止后台预合成（保留已落盘音频缓存），杜绝停播后整夜后台合成发热 */
    fun pausePrebuildingForIdle() {
        prebuildJob?.cancel()
        prebuildJob = null
        emitStats(isPrebuilding = false, statusText = "空闲待机（已暂停预读）")
    }

    /** 通知有实时 TTS 请求进入：立即抢占并中断正在跑的后台预读切片释放 synthMutex */
    fun onLiveRequestStart() {
        liveRequestsInFlight.incrementAndGet()
        downstream.notifyLiveRequestStart()
    }

    /** 实时 TTS 请求结束：记录时间戳让后台先避让 220ms */
    fun onLiveRequestEnd() {
        val next = liveRequestsInFlight.decrementAndGet()
        if (next < 0) liveRequestsInFlight.set(0)
        downstream.notifyLiveRequestEnd()
    }

    /** 任何调音/音色/角色/预加载章数/换书变更后立即失效旧 WAV 缓存并清理磁盘 */
    fun invalidateCache() {
        cacheEpoch.incrementAndGet()
        prebuildJob?.cancel()
        prebuildJob = null
        consecutiveWindowMisses = 0
        playbackCursor = -1
        wavCache.invalidate()
        emitStats(isPrebuilding = false, statusText = "缓存已清理")
    }

    /** 0ms 查询已提前合成好的整段 WAV 音频（L1 热内存 -> L2 磁盘 + 模糊匹配；短对白自动绑定前文防跨角串音） */
    fun lookupCachedWav(bookKey: String, paragraph: String, settings: ProxySettings): ByteArray? {
        val targetChapters = settings.preloadChapterCount.coerceIn(0, 5)
        if (targetChapters <= 0) return null
        val norm = normalizeForAudioKey(paragraph)
        if (norm.length < 2) return null
        val sig = buildTuningSignature(settings)
        val exactKey = if (isContextSensitiveShortParagraph(paragraph, norm)) {
            val prevPara = coordinator.getLastFullSpeechParagraph(bookKey)
            val prevNorm = prevPara?.let { normalizeForAudioKey(it) }.orEmpty()
            if (prevNorm.length < 4) {
                return null
            }
            buildContextAudioKey(bookKey, norm, sig, prevPara!!)
        } else {
            buildAudioKey(bookKey, norm, sig)
        }
        val wav = wavCache.lookup(exactKey, bookKey.trim(), norm, sig)
        if (wav != null) {
            hitCounter.incrementAndGet()
            emitStats()
        } else {
            missCounter.incrementAndGet()
            emitStats()
        }
        return wav
    }

    /**
     * 实时 TTS 返回后异步调用：推进游标并确保按用户设置的预加载章节数（0~5 章）在后台持续预合成。
     */
    fun onParagraphServed(bookKey: String, paragraph: String, settings: ProxySettings) {
        lastLiveServedAtMs = System.currentTimeMillis()
        val preloadCount = settings.preloadChapterCount.coerceIn(0, 5)
        if (preloadCount <= 0) {
            prebuildJob?.cancel()
            emitStats(isPrebuilding = false, statusText = "预读已关闭")
            return
        }
        val norm = normalizeForAudioKey(paragraph)
        if (norm.length < 4) return

        // 若已切换书籍，清理旧书的磁盘/内存缓存，防止磁盘膨胀
        if (activeBookKey.isNotBlank() && bookKey != activeBookKey) {
            wavCache.invalidate()
            hitCounter.set(0L)
            missCounter.set(0L)
            activeChapterIdx = -1
            activeChapterTitle = ""
            activeChapterParagraphs = emptyList()
            upcomingChapters = emptyList()
            loadedUpcomingTargetCount = 0
            playbackCursor = -1
            consecutiveWindowMisses = 0
        }

        val neededUpcoming = (preloadCount - 1).coerceAtLeast(0)

        // 1. 快路径：命中当前已加载的章节段落，直接推进游标
        if (bookKey == activeBookKey && activeChapterParagraphs.isNotEmpty()) {
            val hitIdx = findParagraphIndexInList(activeChapterParagraphs, norm, playbackCursor)
            if (hitIdx >= 0) {
                playbackCursor = hitIdx
                consecutiveWindowMisses = 0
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
                    val (uTitle, uParas) = upcomingSnap[uIdx]
                    val nextHit = findParagraphIndexInList(uParas, norm, 0)
                    if (nextHit >= 0) {
                        activeChapterIdx = if (activeChapterIdx >= 0) activeChapterIdx + uIdx + 1 else -1
                        activeChapterTitle = uTitle
                        activeChapterParagraphs = uParas
                        upcomingChapters = upcomingSnap.drop(uIdx + 1)
                        loadedUpcomingTargetCount = upcomingChapters.size
                        playbackCursor = nextHit
                        consecutiveWindowMisses = 0
                        launchChapterLocateAndPrebuild(bookKey, norm, settings, preloadNextOnly = true)
                        return
                    }
                }
            }

            // 关键抗抖动：窗口内单次/两次切句或净化差异未命中绝不杀掉后台预读！
            val missCount = ++consecutiveWindowMisses
            if (missCount < 3) {
                ensurePrebuildRunning(bookKey, settings)
                return
            }
        }

        // 2. 慢路径：首次播放 / 换书 / 真正跳章（连续 3 次窗口外未命中），节流 4 秒避免无源书反复查库
        val now = System.currentTimeMillis()
        if (bookKey == activeBookKey && activeChapterParagraphs.isEmpty() && now - lastLocateFailAtMs < 4_000L) {
            return
        }
        consecutiveWindowMisses = 0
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
            emitStats(isPrebuilding = false, statusText = "预读已关闭")
            return
        }
        val oldJob = prebuildJob
        prebuildJob = scope.launch {
            oldJob?.cancel()
            runCatching {
                emitStats(isPrebuilding = true, statusText = "正在定位阅读章节...")
                val book = findBookByTitle(bookKey)
                if (book == null) {
                    lastLocateFailAtMs = System.currentTimeMillis()
                    emitStats(isPrebuilding = false, statusText = "未在书库匹配到《$bookKey》")
                    return@launch
                }
                val loaded = loadChaptersWindow(book, normParagraph, preloadNextOnly, targetChapters)
                if (!loaded) {
                    lastLocateFailAtMs = System.currentTimeMillis()
                    emitStats(isPrebuilding = false, statusText = "暂未定位到当前章节（请在阅读中打开/关联原文）")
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
            emitStats(isPrebuilding = false, statusText = "预读已关闭")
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
     * 从 playbackCursor + 1 起，按用户设置的预加载章数（1~5 章）持续预合成后续段落到二级缓存。
     */
    private suspend fun runPrebuildLoop(bookKey: String, initialSettings: ProxySettings) {
        val startEpoch = cacheEpoch.get()
        var currentCursor = playbackCursor.coerceAtLeast(-1)
        var synthIdx = currentCursor + 1
        emitStats(isPrebuilding = true, statusText = "正在预读后续章节音频...")

        while (scope.isActive && activeBookKey == bookKey && cacheEpoch.get() == startEpoch) {
            if (lastLiveServedAtMs > 0L && (System.currentTimeMillis() - lastLiveServedAtMs) >= IDLE_PRELOAD_STOP_MS) {
                emitStats(isPrebuilding = false, statusText = "听书已空闲，自动暂停预读")
                break
            }
            val curSettings = settingsProvider()
            val preloadCount = curSettings.preloadChapterCount.coerceIn(0, 5)
            if (preloadCount <= 0) break

            val latestCursor = playbackCursor
            if (latestCursor > currentCursor) {
                currentCursor = latestCursor
                if (synthIdx <= latestCursor) {
                    synthIdx = latestCursor + 1
                }
            }

            val curList = activeChapterParagraphs
            val extraCount = (preloadCount - 1).coerceAtLeast(0)
            val activeUpcoming = if (extraCount > 0) upcomingChapters.take(extraCount) else emptyList()
            val upcomingFlat = if (activeUpcoming.isNotEmpty()) {
                activeUpcoming.flatMap { it.second }
            } else {
                emptyList()
            }
            val totalAvailable = curList.size + upcomingFlat.size
            val maxAhead = maxAheadParagraphsFor(preloadCount)
            val maxAheadIdx = minOf(totalAvailable - 1, currentCursor + maxAhead)
            if (synthIdx > maxAheadIdx || synthIdx < 0) {
                emitStats(isPrebuilding = false, statusText = "${preloadCount}章预读就绪")
                break
            }

            val currentParaIdx = synthIdx
            val para = if (currentParaIdx < curList.size) curList[currentParaIdx] else upcomingFlat[currentParaIdx - curList.size]
            val lookahead = when {
                currentParaIdx + 1 < curList.size -> curList[currentParaIdx + 1]
                currentParaIdx + 1 < totalAvailable -> upcomingFlat[currentParaIdx + 1 - curList.size]
                else -> null
            }
            // 计算同章前一段（用于短对白 WAV 缓存上下文隔离），跨越章节边界时同步重置预读协调器的剧本章节锚点
            var prevParaInSameChapter: String? = null
            var crossedIntoNewChapter = false
            if (currentParaIdx < curList.size) {
                if (currentParaIdx > 0) prevParaInSameChapter = curList[currentParaIdx - 1]
            } else {
                var offset = currentParaIdx - curList.size
                for ((_, chParas) in activeUpcoming) {
                    if (offset < chParas.size) {
                        if (offset == 0) {
                            crossedIntoNewChapter = true
                        } else {
                            prevParaInSameChapter = chParas[offset - 1]
                        }
                        break
                    }
                    offset -= chParas.size
                }
            }
            if (crossedIntoNewChapter) {
                preloadCoordinator.resetScriptChapterAnchor(bookKey)
            }
            synthIdx++

            val norm = normalizeForAudioKey(para)
            val sig = buildTuningSignature(curSettings)
            val isShortSensitive = isContextSensitiveShortParagraph(para, norm)
            val prevNorm = prevParaInSameChapter?.let { normalizeForAudioKey(it) }.orEmpty()
            val cacheKey: String? = when {
                norm.length < 2 -> null
                isShortSensitive && prevNorm.length >= 4 -> buildContextAudioKey(bookKey, norm, sig, prevParaInSameChapter!!)
                isShortSensitive -> null
                else -> buildAudioKey(bookKey, norm, sig)
            }
            if (cacheKey != null && wavCache.containsKey(cacheKey)) continue

            // 严格让步：实时请求正在飞、或刚结束不足 220ms，主动让路防止与下一句撞车
            while (liveRequestsInFlight.get() > 0 ||
                (System.currentTimeMillis() - downstream.lastLiveRequestEndedAtMs) < LIVE_GRACE_DELAY_MS
            ) {
                delay(60L)
                yield()
                if (cacheEpoch.get() != startEpoch || activeBookKey != bookKey) return
            }

            // 在隔离的状态机协调器上运行广告过滤与归属判定（0ms 消费剧本表 / 滑动预读缓存；短句也推进状态机保持上下文连贯）
            val detailed = runCatching {
                preloadCoordinator.attributeParagraphDetailed(
                    bookName = bookKey,
                    paragraph = para,
                    settings = curSettings,
                    lookaheadParagraph = lookahead,
                    recordToLiveLog = false,
                    isBackgroundPreload = true
                )
            }.getOrNull() ?: continue

            if (cacheKey == null) continue

            if (detailed.skippedByFilter) {
                val silentSkipWav = WavAudioUtils.buildSilentWav(24000, 30)
                if (liveRequestsInFlight.get() == 0 && cacheEpoch.get() == startEpoch) {
                    wavCache.put(cacheKey, bookKey.trim(), norm, sig, silentSkipWav, preloadCount)
                }
                continue
            }
            if (detailed.decisions.isEmpty()) continue

            while (liveRequestsInFlight.get() > 0 ||
                (System.currentTimeMillis() - downstream.lastLiveRequestEndedAtMs) < LIVE_GRACE_DELAY_MS
            ) {
                delay(60L)
                yield()
                if (cacheEpoch.get() != startEpoch || activeBookKey != bookKey) return
            }

            val synthResult = runCatching {
                downstream.synthesizeDecisionsWav(
                    decisions = detailed.decisions,
                    bookKey = bookKey,
                    speed = 50,
                    settings = curSettings,
                    roleRegistry = preloadCoordinator.roleRegistry,
                    diagnostics = null,
                    originalParagraph = detailed.filteredParagraph,
                    isBackgroundPreload = true
                )
            }.getOrNull()

            val wav = synthResult?.wavBytes
            if (wav != null && wav.size > 44 && liveRequestsInFlight.get() == 0 && cacheEpoch.get() == startEpoch) {
                wavCache.put(cacheKey, bookKey.trim(), norm, sig, wav, preloadCount)
                emitStats(isPrebuilding = true, statusText = "后台预读中 ($activeChapterTitle)")
            } else if (liveRequestsInFlight.get() > 0) {
                // 被实时请求抢占打断的段落，回退索引待空闲后再补算
                synthIdx = (synthIdx - 1).coerceAtLeast(currentCursor + 1)
            }

            delay(20L)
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
        if (book.sourceUri.isNotBlank()) {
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
                                    val paras = readChapterParagraphs(paraFile, span.startLine, span.endLineExclusive)
                                    if (paras.isNotEmpty()) add(span.title to paras)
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
                                    val paras = readChapterParagraphs(paraFile, nextSpan.startLine, nextSpan.endLineExclusive)
                                    if (paras.isNotEmpty()) add(nextSpan.title to paras)
                                }
                            }
                        }
                        activeChapterIdx = matchedCh
                        activeChapterTitle = span.title
                        activeChapterParagraphs = curParas
                        upcomingChapters = loadedUpcoming
                        loadedUpcomingTargetCount = neededUpcoming
                        playbackCursor = findParagraphIndexInList(curParas, normParagraph, 0).coerceAtLeast(0)
                        return curParas.isNotEmpty()
                    }
                }
            }
        }

        // 2. 从 Legado 阅读接口拉取：先读实时 durChapterIndex，再探测当前章及后续 (targetChapterCount - 1) 章
        val bookUrl = book.legadoBookUrl.takeIf { it.isNotBlank() } ?: return false
        val legadoCfg = legadoConfigProvider()
        val chapters = runCatching {
            LegadoClient.fetchChapterList(context, legadoCfg, bookUrl, null).getOrNull()
        }.getOrNull().orEmpty().filter { !it.isVolume }
        if (chapters.isEmpty()) return false

        if (preloadNextOnly && activeChapterIdx in chapters.indices) {
            val existing = upcomingChapters.take(neededUpcoming)
            val loadedUpcoming = ArrayList<Pair<String, List<String>>>(neededUpcoming)
            loadedUpcoming.addAll(existing)
            for (offset in (existing.size + 1)..neededUpcoming) {
                val nextIdx = activeChapterIdx + offset
                if (nextIdx in chapters.indices) {
                    val raw = runCatching {
                        LegadoClient.fetchChapterContent(context, legadoCfg, bookUrl, chapters[nextIdx].index, null).getOrNull()
                    }.getOrNull().orEmpty()
                    val paras = LegadoClient.splitContentToParagraphs(raw)
                    if (paras.isNotEmpty()) loadedUpcoming.add(chapters[nextIdx].title to paras)
                }
            }
            upcomingChapters = loadedUpcoming
            loadedUpcomingTargetCount = neededUpcoming
            return true
        }

        val liveDurChapter = resolveLiveLegadoDurChapter(book, legadoCfg)
        val anchor = when {
            liveDurChapter != null && liveDurChapter in chapters.indices -> liveDurChapter
            activeChapterIdx in chapters.indices -> activeChapterIdx
            else -> book.legadoLastChapterIndex.coerceIn(0, chapters.lastIndex)
        }
        val probeOrder = buildList {
            add(anchor)
            if (activeChapterIdx in chapters.indices && activeChapterIdx != anchor) {
                add(activeChapterIdx)
            }
            for (d in 1..6) {
                if (anchor + d in chapters.indices) add(anchor + d)
                if (anchor - d in chapters.indices) add(anchor - d)
            }
        }.distinct()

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
                    if (paras.isNotEmpty()) add(chapters[nextIdx].title to paras)
                }
            }
        }

        activeChapterIdx = matchedIdx
        activeChapterTitle = chapters[matchedIdx].title
        activeChapterParagraphs = curParas
        upcomingChapters = loadedUpcoming
        loadedUpcomingTargetCount = neededUpcoming
        playbackCursor = findParagraphIndexInList(curParas, normParagraph, 0).coerceAtLeast(0)
        return curParas.isNotEmpty()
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
        val normTitle = ProxyBridgeSync.normalizeBookTitle(book.title)
        val hit = list.firstOrNull { book.legadoBookUrl.isNotBlank() && it.bookUrl == book.legadoBookUrl }
            ?: list.firstOrNull {
                val n = ProxyBridgeSync.normalizeBookTitle(it.name)
                normTitle.isNotEmpty() && n == normTitle
            }
        return hit?.durChapterIndex
    }

    private suspend fun findBookByTitle(bookKey: String): BookProjectEntity? {
        val all = runCatching { db.bookDao().getAll() }.getOrDefault(emptyList())
        return ProxyBridgeSync.findMatchingBook(bookKey, all)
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
        index: ParagraphFileChapterIndex,
        normParagraph: String,
        hintChapterIdx: Int
    ): Int {
        val anchor = normParagraph.take(20)
        if (anchor.length < 4) return -1
        if (hintChapterIdx in index.chapters.indices) {
            for (chIdx in hintChapterIdx..minOf(index.chapters.lastIndex, hintChapterIdx + 4)) {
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

    private fun emitStats(
        isPrebuilding: Boolean = prebuildJob?.isActive == true,
        statusText: String = _stats.value.statusText
    ) {
        val (count, mb) = wavCache.snapshot()
        val curSettings = runCatching { settingsProvider() }.getOrNull()
        val targetChapters = curSettings?.preloadChapterCount?.coerceIn(0, 5) ?: _stats.value.targetChapters
        _stats.value = AudioPreloadStats(
            cachedCount = count,
            cachedMb = mb,
            targetChapters = targetChapters,
            hitCount = hitCounter.get(),
            missCount = missCounter.get(),
            activeChapterTitle = activeChapterTitle,
            isPrebuilding = isPrebuilding,
            statusText = statusText
        )
    }

    private fun maxAheadParagraphsFor(preloadCount: Int): Int =
        (120 * preloadCount).coerceIn(100, 600)

    internal fun buildTuningSignature(settings: ProxySettings): String {
        val gSpd = (settings.globalVoiceSpeed * 100).toInt()
        val gPit = (settings.globalVoicePitch * 100).toInt()
        val gVol = (settings.globalVoiceVolume * 100).toInt()
        val ruleVer = rulesVersionProvider()
        val adVer = adFilterVersionProvider()
        val splitTh = if (settings.enableLongSentenceProsodyProtection) settings.longSentenceSplitThreshold else 0
        val adSig = "${settings.enableAdAndNoiseFilter}_${settings.enableAdUrlFilter}_${settings.enableAuthorNoteFilter}_" +
            "${settings.enableChapterTitleSuffixFilter}_${settings.enableLocalLlmNoiseReview}_$adVer"
        return "${cacheEpoch.get()}_${gSpd}_${gPit}_${gVol}_${settings.inferenceMode.ordinal}_${settings.downstreamMode.ordinal}_" +
            "${settings.enableSoundEffects}_${settings.pauseBetweenRolesMs}_" +
            "${settings.enableReadingRules}_${settings.enableDatetimeRules}_${settings.enablePolyphoneRules}_${settings.allowLatinPinyinRules}_" +
            "${settings.enableProsodyProtection}_${splitTh}_${ruleVer}_$adSig"
    }

    companion object {
        private const val LIVE_GRACE_DELAY_MS = 220L
        private const val IDLE_PRELOAD_STOP_MS = 5 * 60_000L

        internal fun normalizeForAudioKey(text: String): String {
            return ChapterDialoguePreloader.normalizeText(
                text.replace(Regex("""<<[^<>\r\n]{1,24}>>"""), "")
            )
        }

        internal fun buildAudioKey(bookKey: String, normalizedText: String, tuningSig: String): String {
            return "${bookKey.trim()}|$tuningSig|${normalizedText.take(80)}"
        }

        /** 判断是否为缺乏旁白锚点的短句（如“嗯。”“好吧。”“走吧。”“什么？”），防止跨角色复用缓存音色 */
        internal fun isContextSensitiveShortParagraph(rawParagraph: String, normalizedText: String): Boolean {
            if (normalizedText.length < 2) return true
            if (normalizedText.length <= 3) return true
            if (normalizedText.length <= 5) {
                val trimmed = rawParagraph.trim()
                if (trimmed.startsWith("“") || trimmed.startsWith("\"") ||
                    trimmed.startsWith("「") || trimmed.startsWith("『") || trimmed.startsWith("‘")
                ) {
                    return true
                }
            }
            return false
        }

        /** 短句 WAV 缓存键拼接前一段上下文指纹，兼顾 0ms 预读命中与跨角色零串音 */
        internal fun buildContextAudioKey(
            bookKey: String,
            normalizedText: String,
            tuningSig: String,
            prevParagraph: String
        ): String {
            val prevFp = com.multitts.assigner.proxy.attribution.BookScriptStore.prevParagraphFingerprint(prevParagraph)
            return "${bookKey.trim()}|$tuningSig|ctx:$prevFp|${normalizedText.take(80)}"
        }
    }
}
