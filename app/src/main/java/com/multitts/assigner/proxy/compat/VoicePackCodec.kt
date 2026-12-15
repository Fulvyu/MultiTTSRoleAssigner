package com.multitts.assigner.proxy.compat

import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/**
 * MultiTTS 语音包双向兼容解析器：
 *   1. 支持从本地大体积语音包 .zip 通过 FileChannel EOCD 中央目录毫秒直读 config.yaml / engines.yaml，避免扫描数 GB 音频文件；
 *   2. 支持从普通 InputStream (.zip 或独立 config.yaml) 导入解析；
 *   3. 支持加载内置 voice_catalog.json 与合并 MultiTTS /voices 接口返回的实时音色列表。
 */
object VoicePackCodec {

    private val FIELD_LINE_REGEX = Regex("""^\s+([a-zA-Z0-9_]+):\s*(.*)$""")
    private val json = Json { ignoreUnknownKeys = true }

    /** 解析内置 voice_catalog.json 清单 */
    fun loadCatalogJson(inputStream: InputStream): List<VoiceSpeaker> {
        val text = inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        return json.decodeFromString<VoiceCatalogFile>(text).voices.map { it.toVoiceSpeaker() }
    }

    /**
     * 高速直读本地 .zip 语音包（仅解压 engines.yaml 与 config.yaml，跳过 GB 级语音数据）。
     */
    fun importFromZipFile(zipFile: File): List<VoiceSpeaker> {
        RandomAccessFile(zipFile, "r").use { raf ->
            raf.channel.use { ch ->
                val pair = readYamlPairFromChannel(ch)
                if (pair != null) {
                    return parseYamlPair(pair.first, pair.second)
                }
            }
        }
        return zipFile.inputStream().use { importFromStream(zipFile.name, it) }
    }

    /** 从任意输入流（.zip 或单独 config.yaml）解析发音人列表 */
    fun importFromStream(fileName: String, inputStream: InputStream): List<VoiceSpeaker> {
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

    /** 解析 engines.yaml + config.yaml 文本对 */
    fun parseYamlPair(enginesText: String?, configText: String): List<VoiceSpeaker> {
        val (engineCode, engineName) = parseEngineHeader(enginesText, configText)
        val blocks = configText.split("- !!org.nobody.multitts.tts.speaker.Speaker")
        if (blocks.size <= 1) {
            throw IllegalArgumentException("config.yaml 中未检测到 Speaker 配置项")
        }

        val results = ArrayList<VoiceSpeaker>(blocks.size - 1)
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
            val voiceId = "${engineCode}_$speakerCode"

            val gender = when (voiceId) {
                "bdetts_baiyufan", "bdetts_xiaonanhai" -> Gender.MALE
                else -> when (rawGender) {
                    "0" -> Gender.FEMALE
                    "1" -> Gender.MALE
                    else -> inferGenderFromDesc(displayName, desc)
                }
            }

            val pool = classifyPool(engineCode, displayName, desc, gender)
            val isNarrator = displayName.contains("🎙") || desc.contains("旁白")
            val (tier, score) = scoreNaturalness(
                engineCode = engineCode,
                displayName = displayName,
                desc = desc,
                sampleRate = sampleRate,
                isNarrator = isNarrator,
                indexInPack = idx - 1
            )

            results.add(
                VoiceSpeaker(
                    id = voiceId,
                    engineCode = engineCode,
                    engineName = engineName,
                    speakerCode = speakerCode,
                    displayName = displayName,
                    speakerName = "$engineName•$displayName",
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

    /** 将多个发音人列表合并去重，优先保留自定义导入与高精度信息 */
    fun mergeVoices(base: List<VoiceSpeaker>, incoming: List<VoiceSpeaker>): List<VoiceSpeaker> {
        val map = LinkedHashMap<String, VoiceSpeaker>(base.size + incoming.size)
        for (v in base) {
            map[v.id] = v
        }
        for (v in incoming) {
            map[v.id] = v
        }
        return map.values.sortedByDescending { it.naturalnessScore }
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

    private fun inferGenderFromDesc(displayName: String, desc: String): Gender {
        val combined = "$displayName $desc"
        return when {
            combined.contains("女") || combined.contains("娘") || combined.contains("姐") ||
                combined.contains("妹") || combined.contains("婆") || combined.contains("萝莉") -> Gender.FEMALE
            else -> Gender.MALE
        }
    }

    internal fun classifyPool(
        engineCode: String,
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

    /** 通过 ZIP EOCD 中央目录只提取不超过 4MB 的 engines.yaml 与 config.yaml */
    private fun readYamlPairFromChannel(channel: FileChannel): Pair<String?, String>? {
        return runCatching {
            val fileSize = channel.size()
            if (fileSize < 22) return null
            val tailSize = minOf(fileSize, 65_557L).toInt()
            val tail = readExact(channel, fileSize - tailSize, tailSize) ?: return null
            val eocdOff = findEocdOffset(tail) ?: return null

            val cdSize = u32(tail, eocdOff + 12)
            val cdOffset = u32(tail, eocdOff + 16)
            if (cdSize <= 0 || cdSize > 32L * 1024 * 1024 || cdOffset + cdSize > fileSize) return null

            val cdBytes = readExact(channel, cdOffset, cdSize.toInt()) ?: return null
            var enginesText: String? = null
            var configText: String? = null

            var pos = 0
            while (pos + 46 <= cdBytes.size) {
                val sig = u32(cdBytes, pos)
                if (sig != 0x02014B50L) break
                val method = u16(cdBytes, pos + 10)
                val compSize = u32(cdBytes, pos + 20)
                val uncompSize = u32(cdBytes, pos + 24)
                val nameLen = u16(cdBytes, pos + 28)
                val extraLen = u16(cdBytes, pos + 30)
                val commentLen = u16(cdBytes, pos + 32)
                val localHeaderOff = u32(cdBytes, pos + 42)
                val entryEnd = pos + 46 + nameLen + extraLen + commentLen
                if (entryEnd > cdBytes.size) break

                val entryName = String(cdBytes, pos + 46, nameLen, StandardCharsets.UTF_8)
                val base = entryName.replace('\\', '/').substringAfterLast('/').lowercase()
                if ((base == "engines.yaml" || base == "config.yaml") && compSize in 1..8_000_000) {
                    val text = extractEntryFromLocalHeader(channel, localHeaderOff, method, compSize.toInt(), uncompSize.toInt())
                    if (text != null) {
                        if (base == "engines.yaml") enginesText = text else configText = text
                    }
                }
                pos = entryEnd
            }
            val cfg = configText ?: return null
            enginesText to cfg
        }.getOrNull()
    }

    private fun extractEntryFromLocalHeader(
        channel: FileChannel,
        localHeaderOff: Long,
        method: Int,
        compSize: Int,
        uncompSize: Int
    ): String? {
        val lh = readExact(channel, localHeaderOff, 30) ?: return null
        if (u32(lh, 0) != 0x04034B50L) return null
        val nameLen = u16(lh, 26)
        val extraLen = u16(lh, 28)
        val dataOff = localHeaderOff + 30 + nameLen + extraLen
        val compBytes = readExact(channel, dataOff, compSize) ?: return null
        return when (method) {
            0 -> String(compBytes, StandardCharsets.UTF_8)
            8 -> inflateRawDeflate(compBytes, uncompSize.coerceAtLeast(1024))
            else -> null
        }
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
                if (i + 22 + commentLen == tail.size) return i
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
