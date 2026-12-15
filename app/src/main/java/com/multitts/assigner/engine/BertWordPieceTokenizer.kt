package com.multitts.assigner.engine

import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * 分词结果及其对应的原字符串精确字符起止索引（-1 表示 [CLS]/[SEP] 等特殊占位符）。
 */
data class EncodedSequence(
    val inputIds: LongArray,
    val attentionMask: LongArray,
    val tokenStarts: IntArray,
    val tokenEnds: IntArray
)

/**
 * 纯 Kotlin 标准中文 BERT WordPiece 分词器：
 * 精确映射每个 token 到原字符串的字符范围 [start, end)，供 BIOES 实体定位。
 */
class BertWordPieceTokenizer(vocabStream: InputStream) {

    private val vocab: HashMap<String, Int>
    private val padId: Int
    private val unkId: Int
    private val clsId: Int
    private val sepId: Int

    init {
        val map = HashMap<String, Int>(24000)
        vocabStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            var idx = 0
            lines.forEach { raw ->
                val tok = raw.trimEnd('\r', '\n')
                map[tok] = idx
                idx++
            }
        }
        vocab = map
        padId = map["[PAD]"] ?: 0
        unkId = map["[UNK]"] ?: 100
        clsId = map["[CLS]"] ?: 101
        sepId = map["[SEP]"] ?: 102
    }

    /**
     * 将短文本编码为单条 BERT 输入序列。
     */
    fun encode(text: String, maxSeqLen: Int = 128): EncodedSequence {
        val ids = ArrayList<Long>(minOf(maxSeqLen, text.length + 2))
        val starts = ArrayList<Int>(minOf(maxSeqLen, text.length + 2))
        val ends = ArrayList<Int>(minOf(maxSeqLen, text.length + 2))

        ids.add(clsId.toLong())
        starts.add(-1)
        ends.add(-1)

        val bodyLimit = (maxSeqLen - 1).coerceAtLeast(1)
        tokenizeInto(text, 0, text.length, bodyLimit, ids, starts, ends)

        ids.add(sepId.toLong())
        starts.add(-1)
        ends.add(-1)

        val len = ids.size
        return EncodedSequence(
            inputIds = LongArray(len) { ids[it] },
            attentionMask = LongArray(len) { 1L },
            tokenStarts = IntArray(len) { starts[it] },
            tokenEnds = IntArray(len) { ends[it] }
        )
    }

    /**
     * 将长段落按字符滑窗分块编码，确保全书扫描长段不漏切任何边界人物。
     */
    fun encodeChunks(text: String, maxSeqLen: Int = 128, strideChars: Int = 96): List<EncodedSequence> {
        if (text.length <= maxSeqLen - 2) {
            return listOf(encode(text, maxSeqLen))
        }
        val chunks = ArrayList<EncodedSequence>()
        val maxBodyChars = (maxSeqLen - 2).coerceAtLeast(16)
        var start = 0
        while (start < text.length) {
            val end = minOf(text.length, start + maxBodyChars)
            val ids = ArrayList<Long>(maxSeqLen)
            val starts = ArrayList<Int>(maxSeqLen)
            val ends = ArrayList<Int>(maxSeqLen)

            ids.add(clsId.toLong())
            starts.add(-1)
            ends.add(-1)
            tokenizeInto(text, start, end, maxSeqLen - 1, ids, starts, ends)
            ids.add(sepId.toLong())
            starts.add(-1)
            ends.add(-1)

            val len = ids.size
            chunks.add(
                EncodedSequence(
                    inputIds = LongArray(len) { ids[it] },
                    attentionMask = LongArray(len) { 1L },
                    tokenStarts = IntArray(len) { starts[it] },
                    tokenEnds = IntArray(len) { ends[it] }
                )
            )
            if (end >= text.length) break
            start += strideChars
        }
        return chunks
    }

    private fun tokenizeInto(
        text: String,
        rangeStart: Int,
        rangeEnd: Int,
        maxIdsSize: Int,
        ids: MutableList<Long>,
        starts: MutableList<Int>,
        ends: MutableList<Int>
    ) {
        var i = rangeStart
        while (i < rangeEnd && ids.size < maxIdsSize) {
            val ch = text[i]
            if (ch.isWhitespace()) {
                i++
                continue
            }
            if (isAsciiAlphaNum(ch)) {
                val wordStart = i
                while (i < rangeEnd && isAsciiAlphaNum(text[i])) i++
                val word = text.substring(wordStart, i).lowercase()
                emitWordPiece(word, wordStart, i, maxIdsSize, ids, starts, ends)
                continue
            }
            // CJK 汉字或标点：直接按单字符查中文 BERT 词表（转小写适配全角字母）
            val tokenStr = ch.lowercaseChar().toString()
            val tid = vocab[tokenStr] ?: unkId
            ids.add(tid.toLong())
            starts.add(i)
            ends.add(i + 1)
            i++
        }
    }

    private fun emitWordPiece(
        word: String,
        origStart: Int,
        origEnd: Int,
        maxIdsSize: Int,
        ids: MutableList<Long>,
        starts: MutableList<Int>,
        ends: MutableList<Int>
    ) {
        if (word.length > 64) {
            ids.add(unkId.toLong())
            starts.add(origStart)
            ends.add(origEnd)
            return
        }
        var cur = 0
        val subIds = ArrayList<Int>(4)
        var isBad = false
        while (cur < word.length) {
            var end = word.length
            var foundId: Int? = null
            while (cur < end) {
                var sub = word.substring(cur, end)
                if (cur > 0) sub = "##$sub"
                val id = vocab[sub]
                if (id != null) {
                    foundId = id
                    break
                }
                end--
            }
            if (foundId == null) {
                isBad = true
                break
            }
            subIds.add(foundId)
            cur = end
        }

        if (isBad) {
            if (ids.size < maxIdsSize) {
                ids.add(unkId.toLong())
                starts.add(origStart)
                ends.add(origEnd)
            }
        } else {
            for (tid in subIds) {
                if (ids.size >= maxIdsSize) break
                ids.add(tid.toLong())
                starts.add(origStart)
                ends.add(origEnd)
            }
        }
    }

    private fun isAsciiAlphaNum(ch: Char): Boolean {
        return (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9')
    }
}
