package com.multitts.assigner.voicepack

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * 原版 HuggingFace Piper (`*.onnx` + `*.onnx.json`) 离线语音包转译器：
 *   1. 读取 `*.onnx.json` 中的 `phoneme_id_map`，按 sherpa-onnx 规范生成 `tokens.txt`；
 *   2. 提取 `audio.sample_rate`、`num_speakers`、`speaker_id_map`、`espeak.voice`；
 *   3. 按 Protobuf wire format（ModelProto.metadata_props = field 14, wireType 2 -> tag 0x72）
 *      幂等扫描已有 metadata key 并流式追加缺失项，零外部 protobuf 库依赖即可让原版 Piper 模型直跑 Sherpa-ONNX。
 */
object PiperOnnxMetadataPatcher {

    private val json = Json { ignoreUnknownKeys = true }

    data class PiperJsonInfo(
        val voiceName: String,
        val sampleRate: Int,
        val numSpeakers: Int,
        val espeakVoice: String,
        val speakerIdMap: Map<String, Int>,
        val phonemeTokensLines: List<String>
    )

    data class PatchedPiperResult(
        val onnxFile: File,
        val tokensFile: File,
        val jsonInfo: PiperJsonInfo,
        val appendedMetadataKeys: List<String>
    )

    fun parsePiperConfigJson(jsonText: String, fallbackVoiceName: String): PiperJsonInfo {
        val root = json.parseToJsonElement(jsonText).jsonObject
        val audioObj = root["audio"]?.jsonObject
        val sampleRate = audioObj?.get("sample_rate")?.jsonPrimitive?.intOrNull ?: 22050
        val numSpeakers = root["num_speakers"]?.jsonPrimitive?.intOrNull ?: 1
        val espeakVoice = root["espeak"]?.jsonObject?.get("voice")?.jsonPrimitive?.content.orEmpty()

        val speakerIdMap = LinkedHashMap<String, Int>()
        root["speaker_id_map"]?.jsonObject?.forEach { (name, elem) ->
            elem.jsonPrimitive.intOrNull?.let { sid ->
                speakerIdMap[name] = sid
            }
        }

        val tokenLines = ArrayList<String>()
        root["phoneme_id_map"]?.jsonObject?.forEach { (symbol, elem) ->
            if (symbol == "\n") return@forEach
            val firstId = runCatching {
                when {
                    elem.toString().startsWith("[") -> {
                        val raw = elem.toString().trim().removePrefix("[").removeSuffix("]")
                        raw.split(',').firstOrNull()?.trim()?.toIntOrNull()
                    }
                    else -> elem.jsonPrimitive.intOrNull
                }
            }.getOrNull()
            if (firstId != null) {
                tokenLines.add("$symbol $firstId")
            }
        }

        return PiperJsonInfo(
            voiceName = fallbackVoiceName.ifBlank { "piper_voice" },
            sampleRate = sampleRate,
            numSpeakers = maxOf(numSpeakers, speakerIdMap.size, 1),
            espeakVoice = espeakVoice,
            speakerIdMap = speakerIdMap,
            phonemeTokensLines = tokenLines
        )
    }

    /** 将原版 HuggingFace Piper (`onnxFile` + `jsonFile`) 转译为 Sherpa-ONNX 兼容目录结构 */
    fun patchPiperModelInPlace(
        onnxFile: File,
        jsonFile: File,
        tokensOutFile: File,
        hasEspeakData: Boolean
    ): PatchedPiperResult {
        val jsonText = jsonFile.readText(StandardCharsets.UTF_8)
        val fallbackName = onnxFile.nameWithoutExtension
        val info = parsePiperConfigJson(jsonText, fallbackName)

        if (!tokensOutFile.exists() || tokensOutFile.length() == 0L) {
            tokensOutFile.parentFile?.mkdirs()
            tokensOutFile.writeText(info.phonemeTokensLines.joinToString("\n") + "\n", StandardCharsets.UTF_8)
        }

        val requiredMeta = linkedMapOf(
            "model_type" to "vits",
            "comment" to "piper",
            "sample_rate" to info.sampleRate.toString(),
            "num_speakers" to info.numSpeakers.toString(),
            "voice" to (info.espeakVoice.ifBlank { info.voiceName }),
            "has_espeak" to if (hasEspeakData || info.espeakVoice.isNotBlank()) "1" else "0"
        )

        val existingKeys = readExistingMetadataKeys(onnxFile)
        val missing = requiredMeta.filterKeys { it !in existingKeys }
        if (missing.isNotEmpty()) {
            val encodedTail = encodeMetadataProps(missing)
            RandomAccessFile(onnxFile, "rw").use { raf ->
                raf.seek(raf.length())
                raf.write(encodedTail)
            }
        }

        return PatchedPiperResult(
            onnxFile = onnxFile,
            tokensFile = tokensOutFile,
            jsonInfo = info,
            appendedMetadataKeys = missing.keys.toList()
        )
    }

    /** 轻量扫描 ONNX ModelProto 中的 field 14 (`metadata_props`)，只读取顶层消息字段不加载大权重字节 */
    fun readExistingMetadataKeys(onnxFile: File): Set<String> {
        if (!onnxFile.exists() || onnxFile.length() <= 0L) return emptySet()
        val keys = LinkedHashSet<String>()
        RandomAccessFile(onnxFile, "r").use { raf ->
            val fileLen = raf.length()
            while (raf.filePointer < fileLen) {
                val tag = readVarintOrNull(raf) ?: break
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when (wireType) {
                    0 -> readVarintOrNull(raf) ?: break
                    1 -> {
                        val next = raf.filePointer + 8L
                        if (next > fileLen) break
                        raf.seek(next)
                    }
                    2 -> {
                        val len = readVarintOrNull(raf) ?: break
                        if (len < 0L || raf.filePointer + len > fileLen) break
                        if (fieldNum == 14 && len in 2L..8192L) {
                            val entryBytes = ByteArray(len.toInt())
                            raf.readFully(entryBytes)
                            parseStringStringEntryKey(entryBytes)?.let { keys.add(it) }
                        } else {
                            raf.seek(raf.filePointer + len)
                        }
                    }
                    5 -> {
                        val next = raf.filePointer + 4L
                        if (next > fileLen) break
                        raf.seek(next)
                    }
                    else -> break
                }
            }
        }
        return keys
    }

    private fun parseStringStringEntryKey(bytes: ByteArray): String? {
        var pos = 0
        while (pos < bytes.size) {
            val (tag, nextPos) = readVarintFromBytes(bytes, pos) ?: return null
            pos = nextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when (wireType) {
                0 -> pos = readVarintFromBytes(bytes, pos)?.second ?: return null
                1 -> pos += 8
                2 -> {
                    val (len, strStart) = readVarintFromBytes(bytes, pos) ?: return null
                    val strEnd = strStart + len.toInt()
                    if (len < 0 || strEnd > bytes.size) return null
                    if (fieldNum == 1) {
                        return String(bytes, strStart, len.toInt(), StandardCharsets.UTF_8)
                    }
                    pos = strEnd
                }
                5 -> pos += 4
                else -> return null
            }
        }
        return null
    }

    internal fun encodeMetadataProps(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream(entries.size * 32)
        for ((k, v) in entries) {
            val kBytes = k.toByteArray(StandardCharsets.UTF_8)
            val vBytes = v.toByteArray(StandardCharsets.UTF_8)
            val entryBuf = ByteArrayOutputStream(kBytes.size + vBytes.size + 8)
            // field 1: key (tag 0x0A)
            entryBuf.write(0x0A)
            writeVarint(entryBuf, kBytes.size.toLong())
            entryBuf.write(kBytes)
            // field 2: value (tag 0x12)
            entryBuf.write(0x12)
            writeVarint(entryBuf, vBytes.size.toLong())
            entryBuf.write(vBytes)

            val entryPayload = entryBuf.toByteArray()
            // ModelProto field 14 (metadata_props), wire type 2 => (14 << 3) | 2 = 0x72
            out.write(0x72)
            writeVarint(out, entryPayload.size.toLong())
            out.write(entryPayload)
        }
        return out.toByteArray()
    }

    private fun readVarintOrNull(raf: RandomAccessFile): Long? {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            val b = raf.read()
            if (b < 0) return null
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        return null
    }

    private fun readVarintFromBytes(buf: ByteArray, start: Int): Pair<Long, Int>? {
        var pos = start
        var result = 0L
        var shift = 0
        while (pos < buf.size && shift < 64) {
            val b = buf[pos++].toInt() and 0xFF
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }
}
