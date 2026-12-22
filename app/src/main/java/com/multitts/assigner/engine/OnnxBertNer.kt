package com.multitts.assigner.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.nio.LongBuffer
import java.nio.charset.StandardCharsets

@Serializable
private data class BertNerConfig(
    val id2label: Map<String, String> = emptyMap()
)

/**
 * 端侧 12 层中文 RoBERTa-base CLUENER2020 (INT8 ONNX) 推理引擎：
 *   1. 支持高效动态 Padding 批量推理，严控 Native Tensor 释放。
 *   2. 精准识别 BIOES 格式人名并支持孤立 I-name 左补姓氏、称谓后缀融合。
 *   3. 接入 4 万高频现代汉语双字词库源头防火墙，防止二字人名吞入右侧动作/副词字。
 */
class OnnxBertNer(
    modelFilePath: String,
    vocabStream: InputStream,
    configStream: InputStream,
    private val auxModel: NerModelData,
    numThreads: Int = 4,
    commonBigramsStream: InputStream? = null
) : AutoCloseable {

    private val tokenizer = BertWordPieceTokenizer(vocabStream)
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    private val idToLabel: Array<String>
    private val inputNames: Set<String>
    private val helperNer = FastChineseNer(auxModel)
    private val orderedTitles = auxModel.titles.keys.sortedByDescending { it.length }
    private val stopwordSet = auxModel.stopwords.toHashSet()
    private val compoundSet = auxModel.compoundSurnames.toHashSet()
    private val singleSurnameSet = auxModel.commonSurnames.keys
        .filter { it.length == 1 }
        .map { it[0] }
        .toHashSet()
    private val singleTitleSet = auxModel.titles.keys.filter { it.length == 1 }.map { it[0] }.toHashSet()
    private val swallowedSet = auxModel.swallowedTrailingChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val positiveNameChars: Set<Char> = (
        auxModel.maleNameChars + auxModel.femaleNameChars + auxModel.neutralNameChars
    ).mapNotNull { it.firstOrNull() }.toHashSet()

    private val commonBigrams: HashSet<String> = HashSet<String>(48000).apply {
        commonBigramsStream?.bufferedReader(StandardCharsets.UTF_8)?.useLines { lines ->
            lines.forEach { line ->
                val w = line.trim()
                if (w.length == 2) add(w)
            }
        }
    }

    private val verbComplementNextChars = setOf(
        '了', '着', '过', '一', '下', '上', '出', '起', '开', '住',
        '向', '掉', '完', '来', '去', '进', '到', '在', '要'
    )

    private val nonBoundaryBlocked = (auxModel.nonNameBoundaryChars.mapNotNull { it.firstOrNull() } +
        listOf('的', '了', '着', '过', '得', '地', '吗', '呢', '吧', '啊', '呀', '哦', '我', '你', '他', '她', '它', '在', '从', '把', '被', '对', '向', '朝', '跟')).toHashSet()
    private val bNameLabelIdx: Int
    private val sNameLabelIdx: Int

    init {
        val cfgText = configStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val cfg = cfgJson.decodeFromString<BertNerConfig>(cfgText)
        val maxId = cfg.id2label.keys.mapNotNull { it.toIntOrNull() }.maxOrNull() ?: 0
        idToLabel = Array(maxId + 1) { idx -> cfg.id2label[idx.toString()] ?: "O" }
        bNameLabelIdx = idToLabel.indexOf("B-name")
        sNameLabelIdx = idToLabel.indexOf("S-name")

        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(numThreads.coerceIn(1, 8))
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            // 关闭 ONNX Runtime CPU 自旋等待，彻底消除空闲与后台期间的高功耗发烫
            runCatching { opts.addConfigEntry("session.intra_op.allow_spinning", "0") }
            runCatching { opts.addConfigEntry("session.inter_op.allow_spinning", "0") }
            session = env.createSession(modelFilePath, opts)
        }
        inputNames = session.inputNames
    }

    fun extractBatch(
        texts: List<String>,
        batchSize: Int = 8,
        maxSeqLen: Int = 128
    ): List<List<NerEntity>> {
        if (texts.isEmpty()) return emptyList()
        val allResults = ArrayList<List<NerEntity>>(texts.size)
        val encodedAll = texts.map { tokenizer.encode(it, maxSeqLen) }

        var offset = 0
        while (offset < encodedAll.size) {
            val end = minOf(encodedAll.size, offset + batchSize)
            val batchEnc = encodedAll.subList(offset, end)
            val batchTexts = texts.subList(offset, end)
            val batchEntities = runSingleBatch(batchTexts, batchEnc)
            allResults.addAll(batchEntities)
            offset = end
        }
        return allResults
    }

    fun extractLongTextsBatch(
        paragraphs: List<String>,
        batchSize: Int = 8,
        maxSeqLen: Int = 128
    ): List<List<NerEntity>> {
        if (paragraphs.isEmpty()) return emptyList()
        val flatTexts = ArrayList<String>(paragraphs.size)
        val flatEnc = ArrayList<EncodedSequence>(paragraphs.size)
        val ownerIndices = ArrayList<Int>(paragraphs.size)

        paragraphs.forEachIndexed { pIdx, para ->
            val chunks = tokenizer.encodeChunks(para, maxSeqLen = maxSeqLen, strideChars = 96)
            for (c in chunks) {
                flatTexts.add(para)
                flatEnc.add(c)
                ownerIndices.add(pIdx)
            }
        }

        val perParagraph = Array(paragraphs.size) { ArrayList<NerEntity>() }
        var offset = 0
        while (offset < flatEnc.size) {
            val end = minOf(flatEnc.size, offset + batchSize)
            val batchRes = runSingleBatch(
                texts = flatTexts.subList(offset, end),
                encodedBatch = flatEnc.subList(offset, end)
            )
            for (k in batchRes.indices) {
                val pIdx = ownerIndices[offset + k]
                perParagraph[pIdx].addAll(batchRes[k])
            }
            offset = end
        }

        return perParagraph.map { list ->
            val dedup = LinkedHashMap<String, NerEntity>()
            for (e in list) {
                val key = "${e.start}:${e.end}:${e.name}"
                val prev = dedup[key]
                if (prev == null || e.score > prev.score) {
                    dedup[key] = e
                }
            }
            dedup.values.sortedBy { it.start }
        }
    }

    private fun runSingleBatch(
        texts: List<String>,
        encodedBatch: List<EncodedSequence>
    ): List<List<NerEntity>> {
        val bSize = encodedBatch.size
        val maxLen = encodedBatch.maxOf { it.inputIds.size }.coerceAtLeast(2)

        val idsArr = LongArray(bSize * maxLen)
        val maskArr = LongArray(bSize * maxLen)
        for (b in 0 until bSize) {
            val seq = encodedBatch[b]
            val rowOff = b * maxLen
            System.arraycopy(seq.inputIds, 0, idsArr, rowOff, seq.inputIds.size)
            System.arraycopy(seq.attentionMask, 0, maskArr, rowOff, seq.attentionMask.size)
        }

        val shape = longArrayOf(bSize.toLong(), maxLen.toLong())
        var idsTensor: OnnxTensor? = null
        var maskTensor: OnnxTensor? = null
        var typeTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null

        try {
            idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(idsArr), shape)
            maskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(maskArr), shape)

            val inputs = HashMap<String, OnnxTensor>(3)
            inputs["input_ids"] = idsTensor
            inputs["attention_mask"] = maskTensor
            if ("token_type_ids" in inputNames) {
                val typeArr = LongArray(bSize * maxLen)
                typeTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(typeArr), shape)
                inputs["token_type_ids"] = typeTensor
            }

            result = session.run(inputs)
            @Suppress("UNCHECKED_CAST")
            val logits = result[0].value as Array<Array<FloatArray>>

            return List(bSize) { b ->
                decodeSequence(texts[b], encodedBatch[b], logits[b])
            }
        } finally {
            runCatching { result?.close() }
            runCatching { idsTensor?.close() }
            runCatching { maskTensor?.close() }
            runCatching { typeTensor?.close() }
        }
    }

    private data class SpanTag(
        val type: String,
        val start: Int,
        val end: Int,
        val avgProb: Double,
        val lastTokenProb: Double
    )

    private fun decodeSequence(
        text: String,
        seq: EncodedSequence,
        seqLogits: Array<FloatArray>
    ): List<NerEntity> {
        val tokenLabels = Array(seq.inputIds.size) { "O" }
        val tokenProbs = DoubleArray(seq.inputIds.size)
        val tokenBNameProbs = DoubleArray(seq.inputIds.size)

        for (t in seq.inputIds.indices) {
            if (seq.tokenStarts[t] < 0) continue
            val row = seqLogits[t]
            var bestIdx = 0
            var bestLogit = Float.NEGATIVE_INFINITY
            for (k in row.indices) {
                if (row[k] > bestLogit) {
                    bestLogit = row[k]
                    bestIdx = k
                }
            }
            var sumExp = 0.0
            for (k in row.indices) {
                sumExp += kotlin.math.exp((row[k] - bestLogit).toDouble())
            }
            tokenLabels[t] = if (bestIdx < idToLabel.size) idToLabel[bestIdx] else "O"
            tokenProbs[t] = 1.0 / sumExp
            val bExp = if (bNameLabelIdx in row.indices) kotlin.math.exp((row[bNameLabelIdx] - bestLogit).toDouble()) else 0.0
            val sExp = if (sNameLabelIdx in row.indices) kotlin.math.exp((row[sNameLabelIdx] - bestLogit).toDouble()) else 0.0
            tokenBNameProbs[t] = (bExp + sExp) / sumExp
        }

        // 孤立 I-name 左补姓氏纠偏（只向左补姓氏，绝不向右吞动词）
        for (t in 1 until seq.inputIds.size) {
            if (tokenLabels[t] == "I-name" && tokenLabels[t - 1] == "O" && seq.tokenStarts[t - 1] >= 0) {
                val ps = seq.tokenStarts[t - 1]
                val pe = seq.tokenEnds[t - 1]
                if (pe - ps == 1) {
                    val prevCh = text[ps]
                    val isCandidateStart = (prevCh in singleSurnameSet) || (tokenBNameProbs[t - 1] >= 0.15)
                    if (FastChineseNer.isChineseChar(prevCh) && prevCh !in nonBoundaryBlocked && isCandidateStart) {
                        tokenLabels[t - 1] = "B-name"
                        tokenProbs[t - 1] = maxOf(tokenProbs[t - 1], tokenBNameProbs[t - 1])
                    }
                }
            }
        }

        val allSpans = ArrayList<SpanTag>()
        var curType: String? = null
        var curStart = -1
        var curEnd = -1
        var probSum = 0.0
        var probCnt = 0
        var lastProb = 0.0

        fun flushSpan() {
            val tp = curType
            if (tp != null && curStart >= 0 && curEnd > curStart && probCnt > 0) {
                allSpans.add(SpanTag(tp, curStart, curEnd, probSum / probCnt, lastProb))
            }
            curType = null
            curStart = -1
            curEnd = -1
            probSum = 0.0
            probCnt = 0
            lastProb = 0.0
        }

        for (t in seq.inputIds.indices) {
            val s = seq.tokenStarts[t]
            val e = seq.tokenEnds[t]
            if (s < 0) {
                flushSpan()
                continue
            }
            val label = tokenLabels[t]
            val prob = tokenProbs[t]

            when {
                label.startsWith("S-") -> {
                    flushSpan()
                    allSpans.add(SpanTag(label.substring(2), s, e, prob, prob))
                }
                label.startsWith("B-") -> {
                    flushSpan()
                    curType = label.substring(2)
                    curStart = s
                    curEnd = e
                    probSum = prob
                    probCnt = 1
                    lastProb = prob
                }
                label.startsWith("I-") -> {
                    val tp = label.substring(2)
                    if (curType == tp) {
                        curEnd = e
                        probSum += prob
                        probCnt++
                        lastProb = prob
                    } else {
                        flushSpan()
                        curType = tp
                        curStart = s
                        curEnd = e
                        probSum = prob
                        probCnt = 1
                        lastProb = prob
                    }
                }
                else -> flushSpan()
            }
        }
        flushSpan()

        val nonPersonSpans = allSpans.filter { it.type != "name" && it.type != "position" }
        val nameSpans = allSpans.filter { it.type == "name" }
        val entities = ArrayList<NerEntity>()

        for (sp in nameSpans) {
            val finalStart = sp.start
            var finalEnd = sp.end
            var isTitle = false

            // 1. 称谓后缀融合（如 秦+叔、李+长老）
            if (finalEnd < text.length) {
                val tail = text.substring(finalEnd)
                val matchedTitle = orderedTitles.firstOrNull { tail.startsWith(it) }
                if (matchedTitle != null && (finalEnd - finalStart + matchedTitle.length) <= 5) {
                    finalEnd += matchedTitle.length
                    isTitle = true
                }
            }

            // 2. 源头防吞字切断：对于非复姓且未带称谓的 3 字实体 ABX，若右跨双字 (X+后一字) 构成高频汉语动作/副词词组，
            //    同时满足尾字置信偏低或属典型动作尾字/不具备强人名用字特征且右两字未成词，直接切断 X 还原为 AB。
            if (!isTitle && (finalEnd - finalStart) == 3 && finalEnd < text.length) {
                val firstTwo = text.substring(finalStart, finalStart + 2)
                val firstChar = text[finalStart]
                val lastChar = text[finalEnd - 1]
                val nextChar = text[finalEnd]
                if (firstTwo !in compoundSet && firstChar in singleSurnameSet && lastChar !in singleTitleSet) {
                    val crossBigram = text.substring(finalEnd - 1, finalEnd + 1)
                    val nextBigram = if (finalEnd + 1 < text.length) text.substring(finalEnd, finalEnd + 2) else ""
                    val rightIsCommonWord = (crossBigram in commonBigrams) && (nextBigram !in commonBigrams)
                    val nextIsComplement = nextChar in verbComplementNextChars && lastChar in swallowedSet
                    val weakOrVerbTail = sp.lastTokenProb < 0.88 ||
                        lastChar in swallowedSet ||
                        (lastChar !in positiveNameChars)

                    if ((rightIsCommonWord && weakOrVerbTail) || nextIsComplement) {
                        finalEnd -= 1
                    }
                }
            }

            val nameStr = text.substring(finalStart, finalEnd)
            if (nameStr.length in 2..5 && isValidBertName(nameStr, isTitle)) {
                val score = 7.0 + sp.avgProb * 3.0 + (if (isTitle) 1.0 else 0.0)
                entities.add(
                    NerEntity(
                        name = nameStr,
                        start = finalStart,
                        end = finalEnd,
                        score = score,
                        isTitleBased = isTitle
                    )
                )
            }
        }

        // 3. 补充强称谓实体（如 山大爷、普渡真君）
        val titleCands = helperNer.extractTitleEntitiesPublic(text)
        for (tc in titleCands) {
            val overlapsName = entities.any { maxOf(it.start, tc.start) < minOf(it.end, tc.end) }
            val overlapsNonPerson = nonPersonSpans.any { maxOf(it.start, tc.start) < minOf(it.end, tc.end) }
            if (!overlapsName && !overlapsNonPerson) {
                entities.add(tc)
            }
        }

        return entities
            .distinctBy { "${it.start}:${it.end}:${it.name}" }
            .sortedBy { it.start }
    }

    private fun isValidBertName(name: String, isTitle: Boolean): Boolean {
        if (name in stopwordSet) return false
        if (name.any { !FastChineseNer.isChineseChar(it) }) return false
        val badChars = charArrayOf('的', '了', '着', '过', '得', '地', '吗', '呢', '吧', '啊', '呀', '我', '你', '他', '她', '它', '在', '从', '把', '被')
        if (name.any { it in badChars }) return false
        if (!isTitle && name.length > 4) return false
        return true
    }

    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        private val cfgJson = Json { ignoreUnknownKeys = true }
    }
}
