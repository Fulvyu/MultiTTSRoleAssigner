package com.multitts.assigner.proxy.attribution

import com.multitts.assigner.data.db.CorrectionDao
import com.multitts.assigner.data.db.CorrectionSampleEntity
import com.multitts.assigner.proxy.compat.SegmentType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.min

/**
 * 手机端即时在线学习引擎（CorrectionLearningEngine）：
 *
 * 将用户的每一次手动纠错持久化到 Room 数据库，并在毫秒级内反哺双引擎：
 * 1. 对端侧 GGUF 小模型：实时检索最相似的 1~3 条历史人工纠错样本，以 Few-Shot 示范案例注入 Prompt（In-Context Learning）；
 * 2. 对轻量离线状态机 / ONNX：在线更新单书角色口癖/特征词权重、称谓映射以及该书作者的「连续说话 vs 换人」「连续心理」风格偏置；
 * 3. 对重听与预加载重算：同书同句精确记忆，纠错后立刻生效，永不遗忘。
 */
class CorrectionLearningEngine(
    private val correctionDao: CorrectionDao? = null
) {
    data class BookStyleBias(
        val continueVsSwitchBias: Double = 0.0,
        val thoughtContinuationBias: Double = 0.0
    )

    data class FewShotCorrectionExample(
        val contextSnippet: String,
        val utteranceText: String,
        val correctedSpeaker: String,
        val segmentTypeLabel: String
    )

    private val samples = CopyOnWriteArrayList<CorrectionSampleEntity>()
    private val exactMemory = ConcurrentHashMap<String, String>() // "book|normUtterance" -> correctedSpeaker
    // bookKey -> (phrase -> (speaker -> weight))
    private val phraseWeights = ConcurrentHashMap<String, ConcurrentHashMap<String, ConcurrentHashMap<String, Double>>>()
    // bookKey -> style bias
    private val bookStyleBiases = ConcurrentHashMap<String, BookStyleBias>()

    @Volatile
    private var loadedFromDb = false

    suspend fun loadFromDbIfNeeded() {
        if (loadedFromDb) return
        val dao = correctionDao ?: run {
            loadedFromDb = true
            return
        }
        val persisted = runCatching { dao.getRecent(500) }.getOrDefault(emptyList())
        samples.clear()
        exactMemory.clear()
        phraseWeights.clear()
        bookStyleBiases.clear()
        // 按时间正序重放，确保较新纠错权重更高
        for (entity in persisted.reversed()) {
            applySampleToMemory(entity)
        }
        loadedFromDb = true
    }

    /** 强制从数据库重新加载纠错样本到内存（用于全量备份恢复）。 */
    suspend fun reloadFromDb() {
        loadedFromDb = false
        loadFromDbIfNeeded()
    }

    /**
     * 记录一条人工纠错：持久化入库 + 立即更新在线特征权重、作者风格偏置与 Few-Shot 索引。
     * @param prevSpeakerBeforeThis 上一句的说话人（用于自动判断本次纠错是“误判换人”还是“误判续说”）
     */
    suspend fun recordCorrection(
        bookKey: String,
        utteranceText: String,
        contextSnippet: String,
        segmentType: SegmentType,
        predictedSpeaker: String,
        correctedSpeaker: String,
        prevSpeakerBeforeThis: String? = null
    ): Int {
        val cleanBook = bookKey.trim().ifEmpty { "默认小说" }
        val cleanUtterance = utteranceText.trim()
        val cleanCorrected = correctedSpeaker.trim()
        if (cleanUtterance.isEmpty() || cleanCorrected.isEmpty()) return samples.size

        val phrases = extractDistinctivePhrases(cleanUtterance)
        val entity = CorrectionSampleEntity(
            bookKey = cleanBook,
            utteranceText = cleanUtterance.take(180),
            contextSnippet = contextSnippet.trim().take(200),
            segmentType = segmentType.name,
            predictedSpeaker = predictedSpeaker.trim(),
            correctedSpeaker = cleanCorrected,
            prevSpeaker = prevSpeakerBeforeThis?.trim().orEmpty(),
            keywordsCsv = phrases.joinToString(","),
            createdAtMs = System.currentTimeMillis()
        )
        runCatching { correctionDao?.insert(entity) }
        applySampleToMemory(entity)
        return samples.size
    }

    fun totalLearnedCount(): Int = samples.size

    fun bookLearnedCount(bookKey: String): Int =
        samples.count { it.bookKey == bookKey.trim() }

    /** 精确/近邻句记忆查表（重听或预加载重算时直接生效） */
    fun lookupExactCorrection(bookKey: String, utteranceText: String): String? {
        val key = buildExactKey(bookKey, utteranceText)
        if (key.isEmpty()) return null
        return exactMemory[key]
    }

    /**
     * 轻量状态机在线特征打分偏置：
     * 根据历史人工纠错学到的角色口癖/称呼特征词，给候选角色返回有界偏置 [-0.35, +0.48]。
     */
    fun scoreCandidatesForUtterance(
        bookKey: String,
        utteranceText: String,
        candidates: Collection<String>
    ): Map<String, Double> {
        if (candidates.isEmpty()) return emptyMap()
        val bookMap = phraseWeights[bookKey.trim()] ?: return emptyMap()
        val phrases = extractDistinctivePhrases(utteranceText)
        if (phrases.isEmpty()) return emptyMap()

        val scores = LinkedHashMap<String, Double>()
        for (p in phrases) {
            val spWeights = bookMap[p] ?: continue
            for (cand in candidates) {
                val w = spWeights[cand] ?: continue
                scores[cand] = ((scores[cand] ?: 0.0) + w).coerceIn(-0.35, 0.48)
            }
        }
        return scores
    }

    /** 获取单书学习到的作者对话/心理风格偏置 */
    fun getBookStyleBias(bookKey: String): BookStyleBias {
        return bookStyleBiases[bookKey.trim()] ?: BookStyleBias()
    }

    /**
     * 为端侧 GGUF 小模型检索最相关的 1~3 条历史人工纠错样本（Few-Shot In-Context Learning）。
     */
    fun retrieveFewShotExamples(
        bookKey: String,
        currentParagraph: String,
        targetUtterance: String,
        candidates: List<Pair<String, String>>,
        maxExamples: Int = 3
    ): List<FewShotCorrectionExample> {
        if (samples.isEmpty() || maxExamples <= 0) return emptyList()
        val cleanBook = bookKey.trim()
        val candNames = candidates.map { it.first }.toSet()
        val queryBigrams = charBigrams(normalizeForMatch("$currentParagraph $targetUtterance"))

        data class Scored(val sample: CorrectionSampleEntity, val score: Double)
        val ranked = ArrayList<Scored>(min(samples.size, 64))

        for (s in samples) {
            var score = 0.0
            if (s.bookKey == cleanBook) score += 2.0
            if (s.correctedSpeaker in candNames) score += 1.6
            if (s.predictedSpeaker in candNames) score += 0.5

            val sBigrams = charBigrams(normalizeForMatch("${s.contextSnippet} ${s.utteranceText}"))
            if (queryBigrams.isNotEmpty() && sBigrams.isNotEmpty()) {
                var inter = 0
                for (bg in queryBigrams) {
                    if (bg in sBigrams) inter++
                }
                val union = queryBigrams.size + sBigrams.size - inter
                val jaccard = if (union > 0) inter.toDouble() / union else 0.0
                score += jaccard * 4.5
            }
            // 同书最近纠错加微弱近因分，确保最新习惯优先
            if (score >= 2.0) {
                ranked.add(Scored(s, score))
            }
        }

        if (ranked.isEmpty()) return emptyList()
        return ranked
            .sortedWith(compareByDescending<Scored> { it.score }.thenByDescending { it.sample.createdAtMs })
            .distinctBy { "${it.sample.utteranceText}|${it.sample.correctedSpeaker}" }
            .take(maxExamples)
            .map { (s, _) ->
                FewShotCorrectionExample(
                    contextSnippet = s.contextSnippet.take(70),
                    utteranceText = s.utteranceText.take(60),
                    correctedSpeaker = s.correctedSpeaker,
                    segmentTypeLabel = if (s.segmentType == SegmentType.THOUGHT.name) "心理" else "对话"
                )
            }
    }

    private fun applySampleToMemory(entity: CorrectionSampleEntity) {
        samples.add(entity)
        while (samples.size > 500) {
            samples.removeAt(0)
        }
        val exactKey = buildExactKey(entity.bookKey, entity.utteranceText)
        if (exactKey.isNotEmpty()) {
            exactMemory[exactKey] = entity.correctedSpeaker
        }

        // 1. 更新在线特征短语权重（口癖 / 称呼 / 高频词）
        val phrases = if (entity.keywordsCsv.isNotBlank()) {
            entity.keywordsCsv.split(',').filter { it.length >= 2 }
        } else {
            extractDistinctivePhrases(entity.utteranceText)
        }
        if (phrases.isNotEmpty()) {
            val bookMap = phraseWeights.getOrPut(entity.bookKey) { ConcurrentHashMap() }
            for (p in phrases) {
                val spMap = bookMap.getOrPut(p) { ConcurrentHashMap() }
                val oldPos = spMap[entity.correctedSpeaker] ?: 0.0
                spMap[entity.correctedSpeaker] = (oldPos + 0.24).coerceAtMost(0.48)
                if (entity.predictedSpeaker.isNotBlank() && entity.predictedSpeaker != entity.correctedSpeaker) {
                    val oldNeg = spMap[entity.predictedSpeaker] ?: 0.0
                    spMap[entity.predictedSpeaker] = (oldNeg - 0.16).coerceAtLeast(-0.35)
                }
            }
        }

        // 2. 更新单书作者风格偏置（连续说话 vs 换人、连续心理）
        val curBias = bookStyleBiases[entity.bookKey] ?: BookStyleBias()
        var nextContinueBias = curBias.continueVsSwitchBias
        var nextThoughtBias = curBias.thoughtContinuationBias

        if (entity.prevSpeaker.isNotBlank() && entity.predictedSpeaker != entity.correctedSpeaker) {
            if (entity.correctedSpeaker == entity.prevSpeaker && entity.predictedSpeaker != entity.prevSpeaker) {
                // 原本判成了换人，用户纠偏为“还是上一个人继续说” -> 调高续说偏置
                nextContinueBias = (nextContinueBias + 0.08).coerceIn(-0.35, 0.45)
            } else if (entity.predictedSpeaker == entity.prevSpeaker && entity.correctedSpeaker != entity.prevSpeaker) {
                // 原本判成了同人续说，用户纠偏为“实际换人了” -> 调低续说偏置（偏向换人）
                nextContinueBias = (nextContinueBias - 0.08).coerceIn(-0.35, 0.45)
            }
        }
        if (entity.segmentType == SegmentType.THOUGHT.name && entity.predictedSpeaker != entity.correctedSpeaker) {
            nextThoughtBias = (nextThoughtBias + 0.08).coerceIn(-0.25, 0.45)
        }
        bookStyleBiases[entity.bookKey] = BookStyleBias(
            continueVsSwitchBias = nextContinueBias,
            thoughtContinuationBias = nextThoughtBias
        )
    }

    companion object {
        private val STOP_PHRASES = setOf(
            "什么", "怎么", "不是", "没有", "就是", "这个", "那个", "现在", "已经", "如果",
            "但是", "因为", "所以", "还是", "觉得", "知道", "可以", "一下", "一点", "这样",
            "那样", "这么", "那么", "我们", "你们", "他们", "自己", "东西", "地方", "时候"
        )

        private fun normalizeForMatch(text: String): String {
            return text.replace(Regex("""[\s“”"‘’'「」『』（）()【】\[\]，。！？、；：,.!?;:~—…\-]"""), "")
        }

        private fun buildExactKey(bookKey: String, utteranceText: String): String {
            val norm = normalizeForMatch(utteranceText)
            if (norm.length < 4) return ""
            return "${bookKey.trim()}|${norm.take(64)}"
        }

        /** 提取句首称呼/口癖及 2~3 字特征短语，供轻量引擎毫秒级在线学习 */
        internal fun extractDistinctivePhrases(utteranceText: String): List<String> {
            val clean = utteranceText.trim()
            if (clean.length < 2) return emptyList()
            val out = LinkedHashSet<String>()
            // 1. 句首短语（往往包含称呼或口癖，如“师兄，”“老哥，”“哼，”“啧，”“喂，”）
            val headClause = clean.split('，', ',', '。', '！', '？', '!', '?', '…').firstOrNull()?.trim().orEmpty()
            val headZh = headClause.replace(Regex("""[^\u4E00-\u9FFF]"""), "")
            if (headZh.length in 2..4 && headZh !in STOP_PHRASES) {
                out.add(headZh)
            }
            // 2. 句内 2~3 字显著中文切片（限制最多 8 个避免噪声）
            val pureZh = clean.replace(Regex("""[^\u4E00-\u9FFF]"""), "")
            if (pureZh.length >= 4) {
                val head3 = pureZh.take(3)
                if (head3 !in STOP_PHRASES) out.add(head3)
                val tail3 = pureZh.takeLast(3)
                if (tail3 !in STOP_PHRASES) out.add(tail3)
            }
            var i = 0
            while (i + 2 <= pureZh.length && out.size < 8) {
                val bg = pureZh.substring(i, i + 2)
                if (bg !in STOP_PHRASES) out.add(bg)
                i += 2
            }
            return out.toList()
        }

        private fun charBigrams(norm: String): Set<String> {
            if (norm.length < 2) return emptySet()
            val set = HashSet<String>(min(norm.length, 64))
            val capped = norm.take(120)
            for (i in 0 until capped.length - 1) {
                set.add(capped.substring(i, i + 2))
            }
            return set
        }
    }
}
