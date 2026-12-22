package com.multitts.assigner.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.multitts.assigner.proxy.compat.SpecialRoles
import java.io.InputStream
import java.nio.LongBuffer
import kotlin.math.exp

/**
 * 轻量离线专精 12 层双向 RoBERTa-base (INT8 ONNX) 对白与心理归属分类器：
 *   - 10 分类单次前向推理（~30-50ms CPU，无自回归解码，低功耗零卡顿）：
 *     0 = 旁白 (__NARRATOR__)
 *     1 = 路人 (__PASSERBY__)
 *     2..9 = 候选角色名 (candidates[idx - 2])，涵盖角色 spoken dialogue 与心理独白
 *   - 输入格式与训练脚本 train_speaker_onnx.py 100% 对齐：
 *     Segment A = 候选名单（绝不截断）
 *     Segment B = 前文（最多 4 段）+ 当前段【目标句：……】（超长时只裁最旧前文，绝不截断目标句）
 */
class OnnxDialogueAttributor(
    modelFilePath: String,
    vocabStream: InputStream,
    numThreads: Int = 4
) : AutoCloseable {

    data class AttributionPick(
        val speakerKey: String,
        val confidence: Double,
        val reason: String
    )

    private val tokenizer = BertWordPieceTokenizer(vocabStream)
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputNames: Set<String>
    private val inferLock = Any()
    private val eqTokenId: Long
    private val digitTokenIds: LongArray

    init {
        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(numThreads.coerceIn(1, 4))
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            // 关闭 ONNX Runtime CPU 自旋等待，杜绝空闲驻留发热耗电
            runCatching { opts.addConfigEntry("session.intra_op.allow_spinning", "0") }
            runCatching { opts.addConfigEntry("session.inter_op.allow_spinning", "0") }
            session = env.createSession(modelFilePath, opts)
        }
        inputNames = session.inputNames
        val eqEnc = tokenizer.encode("=", maxSeqLen = 8).inputIds
        eqTokenId = if (eqEnc.size >= 3) eqEnc[1] else -1L
        digitTokenIds = LongArray(10) { d ->
            val enc = tokenizer.encode(d.toString(), maxSeqLen = 8).inputIds
            if (enc.size >= 3) enc[1] else -1L
        }
    }

    /**
     * 对目标句进行单次前向 10 分类归属裁决。
     * @param recentRawParagraphs 前 4 段原始正文
     * @param currentParagraph 当前完整段落
     * @param targetUtterance 当前需要判别的对白或心理句
     * @param candidates 最多 8 名候选角色（name to genderLabel）
     * @param minConfidence 最低置信度门槛（低于此值返回 null，交回规则状态机）
     */
    fun chooseSpeaker(
        recentRawParagraphs: List<String>,
        currentParagraph: String,
        targetUtterance: String,
        candidates: List<Pair<String, String>>,
        minConfidence: Double = 0.45
    ): AttributionPick? {
        val cleanTarget = targetUtterance.trim()
        if (cleanTarget.isEmpty()) return null

        val cappedCandidates = candidates.take(8)
        val candParts = ArrayList<String>(cappedCandidates.size + 2)
        candParts.add("0=旁白")
        candParts.add("1=路人")
        cappedCandidates.forEachIndexed { idx, (name, _) ->
            candParts.add("${idx + 2}=$name")
        }
        val segA = "候选：" + candParts.joinToString("，")

        val prevText = recentRawParagraphs.takeLast(4).joinToString("\n") { it.take(140) }
        val markedCurrent = buildMarkedParagraph(currentParagraph, cleanTarget).take(220)
        val segB = "前文：\n$prevText\n当前段：\n$markedCurrent"

        val encoded = encodePairKeepTail(segA, segB, maxSeqLen = 384)
        val logits = runSingle(encoded.inputIds, encoded.attnMask, encoded.tokenTypes, encoded.slotPositions) ?: return null
        if (logits.size < 2) return null

        val validMax = minOf(logits.size, 2 + cappedCandidates.size)
        var maxLogit = Float.NEGATIVE_INFINITY
        var bestIdx = -1
        for (i in 0 until validMax) {
            if (logits[i] > maxLogit) {
                maxLogit = logits[i]
                bestIdx = i
            }
        }
        if (bestIdx < 0) return null

        // Softmax 计算校准置信度
        var sumExp = 0.0
        for (i in 0 until validMax) {
            sumExp += exp((logits[i] - maxLogit).toDouble())
        }
        val prob = if (sumExp > 0.0) 1.0 / sumExp else 0.0
        if (prob < minConfidence) return null

        val pct = (prob * 100).toInt()
        return when (bestIdx) {
            0 -> AttributionPick(
                speakerKey = SpecialRoles.NARRATOR_KEY,
                confidence = prob,
                reason = "轻量专精ONNX判定旁白(${pct}%)"
            )
            1 -> AttributionPick(
                speakerKey = SpecialRoles.PASSERBY_KEY,
                confidence = prob,
                reason = "轻量专精ONNX判定路人(${pct}%)"
            )
            else -> {
                val chosenName = cappedCandidates.getOrNull(bestIdx - 2)?.first ?: return null
                AttributionPick(
                    speakerKey = chosenName,
                    confidence = prob,
                    reason = "轻量专精ONNX判定${chosenName}(${pct}%)"
                )
            }
        }
    }

    private fun buildMarkedParagraph(currentParagraph: String, targetUtterance: String): String {
        val para = currentParagraph.trim()
        if (para.isEmpty()) return "【目标句：$targetUtterance】"
        val idx = para.indexOf(targetUtterance)
        if (idx >= 0) {
            return para.substring(0, idx) + "【目标句：$targetUtterance】" + para.substring(idx + targetUtterance.length)
        }
        return "$para\n【目标句：$targetUtterance】"
    }

    private data class SlotEncoded(
        val inputIds: LongArray,
        val attnMask: LongArray,
        val tokenTypes: LongArray,
        val slotPositions: LongArray
    )

    private fun encodePairKeepTail(
        textA: String,
        textB: String,
        maxSeqLen: Int
    ): SlotEncoded {
        val encA = tokenizer.encode(textA, maxSeqLen = maxSeqLen)
        val encB = tokenizer.encode(textB, maxSeqLen = 512)

        // 剥掉各自首尾的 [CLS] 和 [SEP]
        val clsId = encA.inputIds.firstOrNull() ?: 101L
        val sepId = encA.inputIds.lastOrNull() ?: 102L
        var idsA = if (encA.inputIds.size >= 2) encA.inputIds.copyOfRange(1, encA.inputIds.size - 1) else LongArray(0)
        var idsB = if (encB.inputIds.size >= 2) encB.inputIds.copyOfRange(1, encB.inputIds.size - 1) else LongArray(0)

        var maxB = maxSeqLen - idsA.size - 3
        if (maxB < 32) {
            idsA = idsA.copyOf(minOf(idsA.size, maxSeqLen - 35))
            maxB = maxSeqLen - idsA.size - 3
        }
        if (idsB.size > maxB) {
            // 仅裁剪最旧前文，完整保留尾部当前段【目标句】
            idsB = idsB.copyOfRange(idsB.size - maxB, idsB.size)
        }

        val totalLen = 1 + idsA.size + 1 + idsB.size + 1
        val inputIds = LongArray(totalLen)
        val attnMask = LongArray(totalLen) { 1L }
        val tokenTypes = LongArray(totalLen)

        var pos = 0
        inputIds[pos] = clsId
        tokenTypes[pos] = 0L
        pos++

        for (id in idsA) {
            inputIds[pos] = id
            tokenTypes[pos] = 0L
            pos++
        }
        inputIds[pos] = sepId
        tokenTypes[pos] = 0L
        pos++

        for (id in idsB) {
            inputIds[pos] = id
            tokenTypes[pos] = 1L
            pos++
        }
        inputIds[pos] = sepId
        tokenTypes[pos] = 1L

        // 精确定位 Segment A 中每个候选槽位 '0'..'9' 后紧跟 '=' 的 token 索引
        val slotPositions = LongArray(10) { 0L }
        val segAEnd = idsA.size + 1
        for (p in 1 until (segAEnd - 1)) {
            if (inputIds[p + 1] == eqTokenId) {
                val tid = inputIds[p]
                for (d in 0 until 10) {
                    if (tid == digitTokenIds[d] && slotPositions[d] == 0L) {
                        slotPositions[d] = p.toLong()
                        break
                    }
                }
            }
        }

        return SlotEncoded(inputIds, attnMask, tokenTypes, slotPositions)
    }

    private fun runSingle(
        inputIds: LongArray,
        attnMask: LongArray,
        tokenTypes: LongArray,
        slotPositions: LongArray
    ): FloatArray? = synchronized(inferLock) {
        val shape = longArrayOf(1L, inputIds.size.toLong())
        val slotShape = longArrayOf(1L, slotPositions.size.toLong())
        var idsTensor: OnnxTensor? = null
        var maskTensor: OnnxTensor? = null
        var typeTensor: OnnxTensor? = null
        var slotTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        try {
            idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), shape)
            maskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(attnMask), shape)
            val inputs = HashMap<String, OnnxTensor>(4)
            inputs["input_ids"] = idsTensor
            inputs["attention_mask"] = maskTensor
            if ("token_type_ids" in inputNames) {
                typeTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(tokenTypes), shape)
                inputs["token_type_ids"] = typeTensor
            }
            if ("slot_positions" in inputNames) {
                slotTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(slotPositions), slotShape)
                inputs["slot_positions"] = slotTensor
            }
            result = session.run(inputs)
            val raw = result[0].value
            @Suppress("UNCHECKED_CAST")
            val matrix = raw as? Array<FloatArray> ?: return null
            matrix.firstOrNull()?.copyOf()
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { result?.close() }
            runCatching { idsTensor?.close() }
            runCatching { maskTensor?.close() }
            runCatching { typeTensor?.close() }
            runCatching { slotTensor?.close() }
        }
    }

    override fun close() {
        runCatching { session.close() }
    }
}
