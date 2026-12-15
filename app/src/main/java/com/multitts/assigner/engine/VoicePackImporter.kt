package com.multitts.assigner.engine

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/**
 * 动态语音包导入器：支持用户从手机导入新的 MultiTTS 语音包 `.zip` 或 `config.yaml`，
 * 自动提取发音人并按同套规则归池与拟人度评分。
 */
object VoicePackImporter {

    private val FIELD_LINE_REGEX = Regex("""^\s+([a-zA-Z0-9_]+):\s*(.*)$""")

    /**
     * 基于 FileChannel 从 ZIP 末尾中央目录直接定位读取 engines.yaml 与 config.yaml，
     * 完全跳过大体积模型/音频载荷，也不产生任何磁盘复制；不支持随机寻址时返回 null 交由流式通道兜底。
     */
    fun importFromChannelOrNull(fileName: String, channel: FileChannel): List<VoiceProfile>? {
        if (!fileName.lowercase().endsWith(".zip")) return null
        val fileSize = channel.size()
        if (fileSize < 22L) return null

        val tailSize = minOf(fileSize, 65_557L).toInt()
        val tail = readExact(channel, fileSize - tailSize, tailSize) ?: return null
        val eocdPos = findEocdOffset(tail) ?: return null

        val cdSize = u32(tail, eocdPos + 12)
        val cdOffset = u32(tail, eocdPos + 16)
        if (cdSize == 0xFFFF_FFFFL ||
            cdOffset == 0xFFFF_FFFFL ||
            cdSize <= 0L ||
            cdSize > 32L * 1024L * 1024L ||
            cdOffset < 0L ||
            cdOffset + cdSize > fileSize
        ) {
            return null
        }

        val cdBuf = readExact(channel, cdOffset, cdSize.toInt()) ?: return null
        var enginesText: String? = null
        var configText: String? = null
        var off = 0

        while (off + 46 <= cdBuf.size) {
            if (u32(cdBuf, off) != 0x0201_4b50L) return null
            val method = u16(cdBuf, off + 10)
            val compSize = u32(cdBuf, off + 20)
            val uncompSize = u32(cdBuf, off + 24)
            val nameLen = u16(cdBuf, off + 28)
            val extraLen = u16(cdBuf, off + 30)
            val commentLen = u16(cdBuf, off + 32)
            val localOffset = u32(cdBuf, off + 42)
            val nextOff = off + 46 + nameLen + extraLen + commentLen
            if (nextOff > cdBuf.size) return null

            if (compSize == 0xFFFF_FFFFL || localOffset == 0xFFFF_FFFFL) return null

            val entryName = String(cdBuf, off + 46, nameLen, StandardCharsets.UTF_8)
            val base = entryName.replace('\\', '/').substringAfterLast('/').lowercase()
            if (base == "engines.yaml" || base == "config.yaml") {
                if (compSize > 16L * 1024L * 1024L) return null
                val lfh = readExact(channel, localOffset, 30) ?: return null
                if (u32(lfh, 0) != 0x0403_4b50L) return null
                val lNameLen = u16(lfh, 26)
                val lExtraLen = u16(lfh, 28)
                val dataStart = localOffset + 30L + lNameLen + lExtraLen
                if (dataStart + compSize > fileSize) return null

                val rawBytes = readExact(channel, dataStart, compSize.toInt()) ?: return null
                val text = when (method) {
                    0 -> rawBytes.toString(StandardCharsets.UTF_8)
                    8 -> inflateRawDeflate(rawBytes, uncompSize.toInt().coerceIn(256, 4 * 1024 * 1024))
                    else -> return null
                }
                if (base == "engines.yaml" && enginesText == null) {
                    enginesText = text
                } else if (base == "config.yaml" && configText == null) {
                    configText = text
                }
                if (enginesText != null && configText != null) break
            }
            off = nextOff
        }

        val cfg = configText ?: throw IllegalArgumentException("压缩包中未找到 MultiTTS config.yaml")
        return parseYamlPair(enginesText, cfg)
    }

    /**
     * 从 `.zip`（含 engines.yaml 与 config.yaml）或单独的 `config.yaml` 导入发音人列表。
     */
    fun importFromStream(fileName: String, inputStream: InputStream): List<VoiceProfile> {
        val lower = fileName.lowercase()
        return if (lower.endsWith(".zip")) {
            var enginesText: String? = null
            var configText: String? = null
            ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val base = entry.name.replace('\\', '/').substringAfterLast('/').lowercase()
                        if (base == "engines.yaml") {
                            enginesText = readUtf8(zis)
                        } else if (base == "config.yaml") {
                            configText = readUtf8(zis)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            val cfg = configText ?: throw IllegalArgumentException("压缩包中未找到 MultiTTS config.yaml")
            parseYamlPair(enginesText, cfg)
        } else {
            val cfg = inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            parseYamlPair(null, cfg)
        }
    }

    internal fun parseYamlPair(enginesText: String?, configText: String): List<VoiceProfile> {
        val (engineCodeFromEng, engineNameFromEng) = parseEngineHeader(enginesText, configText)
        val blocks = configText.split("- !!org.nobody.multitts.tts.speaker.Speaker")
        if (blocks.size <= 1) {
            throw IllegalArgumentException("config.yaml 中未检测到 Speaker 配置项")
        }

        val results = ArrayList<VoiceProfile>(blocks.size - 1)
        for (idx in 1 until blocks.size) {
            val fields = HashMap<String, String>()
            for (line in blocks[idx].lineSequence()) {
                val m = FIELD_LINE_REGEX.matchEntire(line) ?: continue
                val key = m.groupValues[1]
                val valStr = stripYamlQuote(m.groupValues[2])
                fields[key] = if (valStr == "null") "" else valStr
            }
            val speakerCode = fields["code"]?.takeIf { it.isNotBlank() } ?: continue
            val displayName = fields["name"]?.takeIf { it.isNotBlank() } ?: speakerCode
            val desc = fields["desc"].orEmpty()
            val sampleRate = fields["sampleRate"]?.toIntOrNull() ?: 16000
            val rawGender = fields["gender"] ?: "1"
            val voiceId = "${engineCodeFromEng}_$speakerCode"

            val gender = when (voiceId) {
                "bdetts_baiyufan", "bdetts_xiaonanhai" -> Gender.MALE
                else -> if (rawGender == "1") Gender.MALE else Gender.FEMALE
            }

            val pool = classifyPool(engineCodeFromEng, speakerCode, displayName, desc, gender)
            val isNarrator = displayName.contains("🎙") || desc.contains("旁白")
            val (tier, score) = scoreNaturalness(
                engineCode = engineCodeFromEng,
                speakerCode = speakerCode,
                displayName = displayName,
                desc = desc,
                sampleRate = sampleRate,
                isNarrator = isNarrator,
                indexInPack = idx - 1
            )

            results.add(
                VoiceProfile(
                    id = voiceId,
                    engineCode = engineCodeFromEng,
                    engineName = engineNameFromEng,
                    speakerCode = speakerCode,
                    displayName = displayName,
                    speakerName = "$engineNameFromEng•$displayName",
                    desc = desc,
                    sampleRate = sampleRate,
                    gender = gender,
                    pool = pool,
                    isNarrator = isNarrator,
                    isDuplicateLowQuality = false,
                    tier = tier,
                    naturalnessScore = score,
                    isCustomImported = true
                )
            )
        }
        return results
    }

    private fun parseEngineHeader(enginesText: String?, configText: String): Pair<String, String> {
        var code = ""
        var name = ""
        if (!enginesText.isNullOrBlank()) {
            for (line in enginesText.lineSequence()) {
                val s = line.trim()
                if (s.startsWith("- code:") || s.startsWith("code:")) {
                    code = stripYamlQuote(s.substringAfter(':'))
                } else if (s.startsWith("name:") && name.isEmpty()) {
                    name = stripYamlQuote(s.substringAfter(':'))
                }
            }
        }
        if (code.isEmpty()) {
            val firstTopKey = configText.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.endsWith(':') && !it.startsWith('-') && !it.startsWith('#') }
                ?.removeSuffix(":")
            code = firstTopKey ?: "custom"
        }
        return code to name.ifEmpty { code }
    }

    private fun classifyPool(
        engineCode: String,
        speakerCode: String,
        displayName: String,
        desc: String,
        gender: Gender
    ): VoicePool {
        if (engineCode == "microsoft") {
            return if (gender == Gender.MALE) VoicePool.YOUNG_MALE else VoicePool.YOUNG_FEMALE
        }
        if (displayName.contains("👴") || desc.contains("老头") || desc.contains("老者") || desc.contains("爷爷")) {
            return VoicePool.ELDER_MALE
        }
        if (displayName.contains("🧓") || desc.contains("奶奶") || desc.contains("婆婆") || desc.contains("姥姥")) {
            return VoicePool.ELDER_FEMALE
        }
        if (displayName.contains("🧔") || (gender == Gender.MALE && (desc.contains("中年") || desc.contains("大叔") || desc.contains("丧叔")))) {
            return VoicePool.MATURE_MALE
        }
        if (displayName.contains("🧑") || (gender == Gender.FEMALE && (desc.contains("大妈") || desc.contains("姨") || desc.contains("中年")))) {
            return VoicePool.MATURE_FEMALE
        }
        if (displayName.contains("👦") || displayName.contains("👲") || (gender == Gender.MALE && (desc.contains("少年") || desc.contains("正太") || desc.contains("奶娃")))) {
            return VoicePool.BOY_MALE
        }
        if (displayName.contains("👧") || displayName.contains("👩🏻‍🌾") || (gender == Gender.FEMALE && (desc.contains("少女") || desc.contains("萝莉") || desc.contains("女娃")))) {
            return VoicePool.GIRL_FEMALE
        }
        return if (gender == Gender.MALE) VoicePool.YOUNG_MALE else VoicePool.YOUNG_FEMALE
    }

    private fun scoreNaturalness(
        engineCode: String,
        speakerCode: String,
        displayName: String,
        desc: String,
        sampleRate: Int,
        isNarrator: Boolean,
        indexInPack: Int
    ): Pair<VoiceTier, Double> {
        val isStar = displayName.contains("★") || displayName.contains("※")
        val isReal = desc.contains("真实")
        val tieBreak = (300 - indexInPack.coerceAtMost(300)) * 0.001

        var base = when {
            engineCode == "microsoft" -> 99.0
            engineCode == "bytedance" && sampleRate >= 24000 -> if (isStar) 95.0 else 90.5
            sampleRate >= 24000 && (isStar || isReal) -> 87.5
            sampleRate >= 24000 -> 78.5
            isStar -> 70.0
            engineCode == "sougou" -> 64.0
            else -> 54.0
        }
        if (isNarrator) base -= 15.0

        val tier = when {
            base >= 93.0 -> VoiceTier.S
            base >= 85.0 -> VoiceTier.A
            base >= 74.0 -> VoiceTier.B
            base >= 58.0 -> VoiceTier.C
            else -> VoiceTier.D
        }
        return tier to (base + tieBreak)
    }

    private fun stripYamlQuote(raw: String): String {
        val v = raw.trim()
        if (v.length >= 2 && ((v.startsWith("'") && v.endsWith("'")) || (v.startsWith("\"") && v.endsWith("\"")))) {
            val inner = v.substring(1, v.length - 1)
            return if (v.startsWith("'")) inner.replace("''", "'") else inner
        }
        return v
    }

    private fun readUtf8(zis: ZipInputStream): String {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            bos.write(buf, 0, n)
        }
        return bos.toByteArray().toString(StandardCharsets.UTF_8)
    }

    private fun readExact(channel: FileChannel, offset: Long, size: Int): ByteArray? {
        if (size < 0) return null
        if (size == 0) return ByteArray(0)
        val arr = ByteArray(size)
        val buf = ByteBuffer.wrap(arr)
        var pos = offset
        while (buf.hasRemaining()) {
            val read = channel.read(buf, pos)
            if (read <= 0) return null
            pos += read
        }
        return arr
    }

    private fun findEocdOffset(tail: ByteArray): Int? {
        var i = tail.size - 22
        while (i >= 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() &&
                tail[i + 3] == 0x06.toByte()
            ) {
                val commentLen = u16(tail, i + 20)
                if (i + 22 + commentLen == tail.size) {
                    return i
                }
            }
            i--
        }
        return null
    }

    private fun u16(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }

    private fun inflateRawDeflate(compressed: ByteArray, expectedSizeHint: Int): String {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(compressed)
            val bos = ByteArrayOutputStream(expectedSizeHint)
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count > 0) {
                    bos.write(buf, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            bos.toByteArray().toString(StandardCharsets.UTF_8)
        } finally {
            inflater.end()
        }
    }
}
