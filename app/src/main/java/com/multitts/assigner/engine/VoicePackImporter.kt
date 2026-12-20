package com.multitts.assigner.engine

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.data.repo.OnlineEngineMeta
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/**
 * 动态语音包导入器：支持用户从手机导入 MultiTTS 原版 `.zip`、多引擎 `config.yaml`/`engines.yaml` 或 `voice_pool.yaml`，
 * 自动提取离线/在线引擎配置与全部发音人并按同套规则归池与拟人度评分（支持 ZIP64 >4GB 中央目录直读）。
 */
object VoicePackImporter {

    private val json = Json { ignoreUnknownKeys = true }

    data class ImportedVoicePack(
        val voices: List<VoiceProfile>,
        val engines: List<OnlineEngineMeta>,
        val voiceParams: Map<String, String> = emptyMap()
    )

    internal data class EngineDecl(
        val code: String,
        val name: String,
        val type: String = "",
        val param: String = ""
    )

    /**
     * 基于 FileChannel 从 ZIP 末尾中央目录直接定位读取 engines.yaml / config.yaml / voice_pool.yaml，
     * 完整支持标准 ZIP 与 ZIP64 (>4GB)，跳过 GB 级语音数据；不支持随机寻址时返回 null 交由流式兜底。
     */
    fun importPackFromChannelOrNull(fileName: String, channel: FileChannel): ImportedVoicePack? {
        if (!fileName.lowercase().endsWith(".zip")) return null
        val fileSize = channel.size()
        if (fileSize < 22L) return null

        val tailSize = minOf(fileSize, 65_557L).toInt()
        val tail = readExact(channel, fileSize - tailSize, tailSize) ?: return null
        val eocdPos = findEocdOffset(tail) ?: return null

        var cdSize = u32(tail, eocdPos + 12)
        var cdOffset = u32(tail, eocdPos + 16)
        if (cdSize == 0xFFFF_FFFFL || cdOffset == 0xFFFF_FFFFL) {
            val zip64Loc = readZip64CdInfo(channel, fileSize, eocdPos, tailSize) ?: return null
            cdSize = zip64Loc.first
            cdOffset = zip64Loc.second
        }
        if (cdSize <= 0L || cdSize > 32L * 1024L * 1024L || cdOffset < 0L || cdOffset + cdSize > fileSize) {
            return null
        }

        val cdBuf = readExact(channel, cdOffset, cdSize.toInt()) ?: return null
        var enginesText: String? = null
        var configText: String? = null
        var voicePoolText: String? = null
        var off = 0

        while (off + 46 <= cdBuf.size) {
            if (u32(cdBuf, off) != 0x0201_4b50L) return null
            val method = u16(cdBuf, off + 10)
            var compSize = u32(cdBuf, off + 20)
            var uncompSize = u32(cdBuf, off + 24)
            val nameLen = u16(cdBuf, off + 28)
            val extraLen = u16(cdBuf, off + 30)
            val commentLen = u16(cdBuf, off + 32)
            var localOffset = u32(cdBuf, off + 42)
            val nextOff = off + 46 + nameLen + extraLen + commentLen
            if (nextOff > cdBuf.size) return null

            if (compSize == 0xFFFF_FFFFL || uncompSize == 0xFFFF_FFFFL || localOffset == 0xFFFF_FFFFL) {
                val z64 = parseZip64ExtraField(
                    cdBuf = cdBuf,
                    extraStart = off + 46 + nameLen,
                    extraLen = extraLen,
                    rawUncomp = uncompSize,
                    rawComp = compSize,
                    rawLocalOff = localOffset
                ) ?: return null
                uncompSize = z64.first
                compSize = z64.second
                localOffset = z64.third
            }

            val entryName = String(cdBuf, off + 46, nameLen, StandardCharsets.UTF_8)
            val base = entryName.replace('\\', '/').substringAfterLast('/').lowercase()
            if (base == "engines.yaml" || base == "config.yaml" || base == "voice_pool.yaml") {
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
                    8 -> inflateRawDeflate(rawBytes, uncompSize.toInt().coerceIn(256, 8 * 1024 * 1024))
                    else -> return null
                }
                when (base) {
                    "engines.yaml" -> if (enginesText == null) enginesText = text
                    "config.yaml" -> if (configText == null) configText = text
                    "voice_pool.yaml" -> if (voicePoolText == null) voicePoolText = text
                }
                if (enginesText != null && configText != null) break
            }
            off = nextOff
        }

        return when {
            configText != null -> parseYamlPairRich(enginesText, configText)
            voicePoolText != null -> parseVoicePoolYamlRich(voicePoolText)
            else -> throw IllegalArgumentException("压缩包中未找到 MultiTTS config.yaml 或 voice_pool.yaml")
        }
    }

    /** 兼容旧签名：仅返回 VoiceProfile 列表 */
    fun importFromChannelOrNull(fileName: String, channel: FileChannel): List<VoiceProfile>? {
        return importPackFromChannelOrNull(fileName, channel)?.voices
    }

    /** 从 `.zip`、单独 `config.yaml` 或 `voice_pool.yaml` 导入语音包（含在线引擎元信息） */
    fun importPackFromStream(fileName: String, inputStream: InputStream): ImportedVoicePack {
        val lower = fileName.lowercase()
        return if (lower.endsWith(".zip")) {
            var enginesText: String? = null
            var configText: String? = null
            var voicePoolText: String? = null
            ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val base = entry.name.replace('\\', '/').substringAfterLast('/').lowercase()
                        when (base) {
                            "engines.yaml" -> enginesText = readUtf8(zis)
                            "config.yaml" -> configText = readUtf8(zis)
                            "voice_pool.yaml" -> voicePoolText = readUtf8(zis)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            when {
                configText != null -> parseYamlPairRich(enginesText, configText!!)
                voicePoolText != null -> parseVoicePoolYamlRich(voicePoolText!!)
                else -> throw IllegalArgumentException("压缩包中未找到 MultiTTS config.yaml 或 voice_pool.yaml")
            }
        } else {
            val raw = inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            if (raw.contains("org.nobody.multitts.tts.role.VoiceItem") || lower.contains("voice_pool")) {
                parseVoicePoolYamlRich(raw)
            } else {
                parseYamlPairRich(null, raw)
            }
        }
    }

    /** 兼容旧签名：仅返回 VoiceProfile 列表 */
    fun importFromStream(fileName: String, inputStream: InputStream): List<VoiceProfile> {
        return importPackFromStream(fileName, inputStream).voices
    }

    /** 兼容旧内部测试接口 */
    internal fun parseYamlPair(enginesText: String?, configText: String): List<VoiceProfile> {
        return parseYamlPairRich(enginesText, configText).voices
    }

    /**
     * 解析 MultiTTS `engines.yaml` + 多引擎 `config.yaml`（支持单引擎与多引擎混合、离线与在线 `type: 0/1`、`http` `param`）。
     */
    fun parseYamlPairRich(enginesText: String?, configText: String): ImportedVoicePack {
        val declaredEngines = parseAllEngineHeaders(enginesText, configText)
        val engineDeclMap = declaredEngines.associateBy { it.code }.toMutableMap()
        val speakerBlocks = parseConfigSpeakerBlocks(configText)
        if (speakerBlocks.isEmpty()) {
            throw IllegalArgumentException("config.yaml 中未检测到 Speaker 配置项")
        }

        val voices = ArrayList<VoiceProfile>(speakerBlocks.size)
        val voiceParams = LinkedHashMap<String, String>()
        val engineOnlineFlags = HashMap<String, Boolean>()

        speakerBlocks.forEachIndexed { idx, (blockEngineCode, fields) ->
            val engineCode = blockEngineCode.ifBlank { declaredEngines.firstOrNull()?.code ?: "custom" }
            val decl = engineDeclMap.getOrPut(engineCode) {
                EngineDecl(code = engineCode, name = engineCode)
            }
            val engineName = decl.name.ifBlank { engineCode }
            val speakerCode = fields["code"]?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            val displayName = fields["name"]?.takeIf { it.isNotBlank() } ?: speakerCode
            val desc = fields["desc"].orEmpty()
            val sampleRate = fields["sampleRate"]?.toIntOrNull() ?: 16000
            val rawGender = fields["gender"] ?: "1"
            val speakerType = fields["type"]?.toIntOrNull()
            val speakerParam = fields["param"].orEmpty()
            val combinedParam = speakerParam.ifBlank { decl.param }
            val isOnline = OnlineEngineConfigStore.inferIsOnline(
                engineCode = engineCode,
                engineType = decl.type,
                speakerType = speakerType,
                rawParam = combinedParam
            )
            if (isOnline) {
                engineOnlineFlags[engineCode] = true
            }

            val voiceId = "${engineCode}_$speakerCode"
            if (speakerParam.isNotBlank()) {
                voiceParams[voiceId] = speakerParam
            }

            val gender = when (voiceId) {
                "bdetts_baiyufan", "bdetts_xiaonanhai" -> Gender.MALE
                else -> when (rawGender) {
                    "0" -> Gender.FEMALE
                    "1" -> Gender.MALE
                    else -> inferGenderFromDesc(displayName, desc)
                }
            }

            val pool = classifyPool(engineCode, speakerCode, displayName, desc, gender)
            val isNarrator = displayName.contains("🎙") || desc.contains("旁白")
            val (tier, score) = scoreNaturalness(
                engineCode = engineCode,
                speakerCode = speakerCode,
                displayName = displayName,
                desc = desc,
                sampleRate = sampleRate,
                isNarrator = isNarrator,
                isOnline = isOnline,
                indexInPack = idx
            )

            voices.add(
                VoiceProfile(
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
                    isCustomImported = true,
                    isOnline = isOnline,
                    engineParam = speakerParam
                )
            )
        }

        val metas = engineDeclMap.values.map { decl ->
            val anyOnlineVoice = engineOnlineFlags[decl.code] == true
            val engineOnline = anyOnlineVoice || OnlineEngineConfigStore.inferIsOnline(
                engineCode = decl.code,
                engineType = decl.type,
                speakerType = null,
                rawParam = decl.param
            )
            buildOnlineEngineMeta(decl, isOnline = engineOnline)
        }

        return ImportedVoicePack(
            voices = voices,
            engines = metas,
            voiceParams = voiceParams
        )
    }

    /**
     * 解析 MultiTTS 导出的声音池 `voice_pool.yaml`（`!!org.nobody.multitts.tts.role.VoiceItem`）。
     * 自动过滤 `activate: false` 及 `Audios`/音效分组，按第一个 `_` 拆分引擎码与发音人码。
     */
    fun parseVoicePoolYamlRich(voicePoolText: String): ImportedVoicePack {
        val voices = ArrayList<VoiceProfile>()
        val enginesMap = LinkedHashMap<String, OnlineEngineMeta>()
        val normalized = voicePoolText.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.lines()

        var currentFields: MutableMap<String, String>? = null
        var idx = 0

        fun flushCurrent() {
            val fields = currentFields ?: return
            currentFields = null
            val activeStr = fields["activate"]?.lowercase()
            if (activeStr == "false") return
            val group = fields["group"].orEmpty()
            if (group.contains("Audios", ignoreCase = true) || group.contains("音效")) return

            val value = fields["value"]?.takeIf { it.isNotBlank() } ?: return
            val name = fields["name"]?.takeIf { it.isNotBlank() } ?: value
            val desc = fields["desc"].orEmpty()
            val sampleRate = fields["sampleRate"]?.toIntOrNull() ?: 24000
            val speakerType = fields["type"]?.toIntOrNull()
            val rawGender = fields["gender"]

            val splitIdx = value.indexOf('_')
            val engineCode = if (splitIdx > 0) value.substring(0, splitIdx) else "custom"
            val speakerCode = if (splitIdx > 0) value.substring(splitIdx + 1) else value
            val isOnline = OnlineEngineConfigStore.inferIsOnline(
                engineCode = engineCode,
                engineType = "",
                speakerType = speakerType,
                rawParam = ""
            )
            val gender = when (rawGender) {
                "0" -> Gender.FEMALE
                "1" -> Gender.MALE
                else -> inferGenderFromDesc(name, "$group $desc")
            }
            val pool = classifyPool(engineCode, speakerCode, name, "$group $desc", gender)
            val isNarrator = name.contains("🎙") || desc.contains("旁白") || group.contains("旁白")
            val engineName = resolveReadableEngineName(engineCode, group)
            val (tier, score) = scoreNaturalness(
                engineCode = engineCode,
                speakerCode = speakerCode,
                displayName = name,
                desc = desc,
                sampleRate = sampleRate,
                isNarrator = isNarrator,
                isOnline = isOnline,
                indexInPack = idx++
            )

            enginesMap.putIfAbsent(
                engineCode,
                OnlineEngineMeta(
                    engineCode = engineCode,
                    engineName = engineName,
                    engineType = if (isOnline) "online" else "inner",
                    isOnline = isOnline
                )
            )
            voices.add(
                VoiceProfile(
                    id = value,
                    engineCode = engineCode,
                    engineName = engineName,
                    speakerCode = speakerCode,
                    displayName = name,
                    speakerName = "$engineName•$name",
                    desc = desc.ifBlank { group },
                    sampleRate = sampleRate,
                    gender = gender,
                    pool = pool,
                    isNarrator = isNarrator,
                    isDuplicateLowQuality = false,
                    tier = tier,
                    naturalnessScore = score,
                    isCustomImported = true,
                    isOnline = isOnline
                )
            )
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.startsWith("- !!org.nobody.multitts") || trimmed.startsWith("!!org.nobody.multitts")) {
                flushCurrent()
                currentFields = LinkedHashMap()
                continue
            }
            if (trimmed.startsWith("- ") && !trimmed.contains("org.nobody.multitts")) {
                // 新列表项起始可能紧跟字段 `- activate: true`
                flushCurrent()
                currentFields = LinkedHashMap()
                val afterDash = trimmed.removePrefix("- ").trim()
                val colon = afterDash.indexOf(':')
                if (colon > 0) {
                    val k = afterDash.substring(0, colon).trim()
                    val v = stripYamlQuote(afterDash.substring(colon + 1))
                    currentFields!![k] = if (v == "null") "" else v
                }
                continue
            }
            val map = currentFields ?: continue
            val colon = trimmed.indexOf(':')
            if (colon > 0) {
                val k = trimmed.substring(0, colon).trim()
                val v = stripYamlQuote(trimmed.substring(colon + 1))
                map[k] = if (v == "null") "" else v
            }
        }
        flushCurrent()

        if (voices.isEmpty()) {
            throw IllegalArgumentException("voice_pool.yaml 中未检测到有效启用的发音人条目")
        }
        return ImportedVoicePack(
            voices = voices,
            engines = enginesMap.values.toList()
        )
    }

    internal fun parseAllEngineHeaders(enginesText: String?, configText: String): List<EngineDecl> {
        val result = ArrayList<EngineDecl>()
        if (!enginesText.isNullOrBlank()) {
            val normalized = enginesText.replace("\r\n", "\n").replace('\r', '\n')
            val lines = normalized.lines()
            var curFields = LinkedHashMap<String, String>()
            var blockMultilineKey: String? = null
            var blockIndent = 0
            val blockBuf = StringBuilder()

            fun flushFieldBlock() {
                val k = blockMultilineKey ?: return
                curFields[k] = blockBuf.toString().trim()
                blockMultilineKey = null
                blockBuf.clear()
            }

            fun flushEngine() {
                flushFieldBlock()
                val code = curFields["code"]?.takeIf { it.isNotBlank() } ?: return
                val name = curFields["name"]?.takeIf { it.isNotBlank() } ?: code
                val type = curFields["type"].orEmpty()
                val param = curFields["param"].orEmpty()
                result.add(EngineDecl(code = code, name = name, type = type, param = param))
                curFields = LinkedHashMap()
            }

            for (rawLine in lines) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() && blockMultilineKey == null) continue
                if (trimmed.startsWith("#") && blockMultilineKey == null) continue

                val indent = rawLine.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }
                if (blockMultilineKey != null) {
                    if (trimmed.isEmpty() || indent > blockIndent) {
                        if (blockBuf.isNotEmpty()) blockBuf.append('\n')
                        blockBuf.append(if (rawLine.length > blockIndent) rawLine.substring(blockIndent).trimStart() else rawLine)
                        continue
                    } else {
                        flushFieldBlock()
                    }
                }

                if (trimmed.startsWith("- !!org.nobody.multitts") || trimmed.startsWith("- code:")) {
                    flushEngine()
                    if (trimmed.startsWith("- code:")) {
                        curFields["code"] = stripYamlQuote(trimmed.substringAfter(':'))
                    }
                    continue
                }
                if (trimmed.startsWith("- ") && curFields.containsKey("code")) {
                    flushEngine()
                    val kv = trimmed.removePrefix("- ").trim()
                    val colon = kv.indexOf(':')
                    if (colon > 0) {
                        val k = kv.substring(0, colon).trim()
                        val v = kv.substring(colon + 1).trim()
                        curFields[k] = stripYamlQuote(v).let { if (it == "null") "" else it }
                    }
                    continue
                }

                val cleanLine = trimmed.removePrefix("- ").trim()
                val colon = cleanLine.indexOf(':')
                if (colon > 0) {
                    val key = cleanLine.substring(0, colon).trim()
                    val rawVal = cleanLine.substring(colon + 1).trim()
                    if (rawVal == "|" || rawVal == "|-" || rawVal == ">" || rawVal == ">-") {
                        blockMultilineKey = key
                        blockIndent = indent + 2
                        blockBuf.clear()
                    } else {
                        val v = stripYamlQuote(rawVal)
                        curFields[key] = if (v == "null") "" else v
                    }
                }
            }
            flushEngine()
        }

        // 若 engines.yaml 缺失或未涵盖 config.yaml 的顶层 engineCode，从 config.yaml 补充
        val topKeys = extractConfigTopLevelKeys(configText)
        val knownCodes = result.map { it.code }.toHashSet()
        for (tk in topKeys) {
            if (tk !in knownCodes) {
                result.add(EngineDecl(code = tk, name = tk))
                knownCodes.add(tk)
            }
        }
        return result
    }

    private fun extractConfigTopLevelKeys(configText: String): List<String> {
        val out = ArrayList<String>()
        for (rawLine in configText.replace("\r\n", "\n").replace('\r', '\n').lineSequence()) {
            if (rawLine.isBlank() || rawLine.first().isWhitespace()) continue
            val trimmed = rawLine.trim()
            if (trimmed.startsWith('#') || trimmed.startsWith('-')) continue
            if (trimmed.endsWith(':') && trimmed.length > 1) {
                val key = stripYamlQuote(trimmed.removeSuffix(":"))
                if (key.isNotBlank() && key !in out) {
                    out.add(key)
                }
            }
        }
        return out
    }

    /** 按顶层 `<engineCode>:` 区块解析 config.yaml 中所有 Speaker 对象，绝不丢失多引擎归属 */
    private fun parseConfigSpeakerBlocks(configText: String): List<Pair<String, Map<String, String>>> {
        val lines = configText.replace("\r\n", "\n").replace('\r', '\n').lines()
        val out = ArrayList<Pair<String, Map<String, String>>>()
        var currentEngineCode = ""
        var currentFields: MutableMap<String, String>? = null
        var multilineKey: String? = null
        var multilineIndent = 0
        val multilineBuf = StringBuilder()

        fun flushMultiline() {
            val k = multilineKey ?: return
            currentFields?.put(k, multilineBuf.toString().trim())
            multilineKey = null
            multilineBuf.clear()
        }

        fun flushSpeaker() {
            flushMultiline()
            val fields = currentFields ?: return
            currentFields = null
            if (fields.isNotEmpty()) {
                out.add(currentEngineCode to fields)
            }
        }

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }

            if (multilineKey != null) {
                if (trimmed.isEmpty() || indent > multilineIndent) {
                    if (multilineBuf.isNotEmpty()) multilineBuf.append('\n')
                    multilineBuf.append(if (rawLine.length > multilineIndent) rawLine.substring(multilineIndent) else rawLine)
                    continue
                } else {
                    flushMultiline()
                }
            }

            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            // 顶层无缩进 `<engineCode>:` 块头
            if (indent == 0 && !trimmed.startsWith('-') && trimmed.endsWith(':') && trimmed.length > 1) {
                flushSpeaker()
                currentEngineCode = stripYamlQuote(trimmed.removeSuffix(":"))
                continue
            }

            // Speaker 条目起始：兼容带 Java class tag（- !!org.nobody.multitts...）与纯 YAML 列表项（- code: / - name: / - avatar: 等）
            if (trimmed.startsWith("- !!org.nobody.multitts")) {
                flushSpeaker()
                currentFields = LinkedHashMap()
                continue
            }
            if (trimmed.startsWith("- ") && (currentEngineCode.isNotBlank() || currentFields != null)) {
                val afterDash = trimmed.removePrefix("- ").trim()
                val dashColon = afterDash.indexOf(':')
                if (dashColon > 0) {
                    val k = afterDash.substring(0, dashColon).trim()
                    val rawVal = afterDash.substring(dashColon + 1).trim()
                    if (k in SPEAKER_ENTRY_START_KEYS) {
                        flushSpeaker()
                        currentFields = LinkedHashMap()
                        if (rawVal == "|" || rawVal == "|-" || rawVal == ">" || rawVal == ">-") {
                            multilineKey = k
                            multilineIndent = indent + 4
                            multilineBuf.clear()
                        } else {
                            val v = stripYamlQuote(rawVal)
                            currentFields!![k] = if (v == "null") "" else v
                        }
                        continue
                    }
                }
            }

            val fields = currentFields ?: continue
            val colon = trimmed.indexOf(':')
            if (colon > 0 && !trimmed.startsWith("-")) {
                val key = trimmed.substring(0, colon).trim()
                val rawVal = trimmed.substring(colon + 1).trim()
                if (rawVal == "|" || rawVal == "|-" || rawVal == ">" || rawVal == ">-") {
                    multilineKey = key
                    multilineIndent = indent + 2
                    multilineBuf.clear()
                } else {
                    val v = stripYamlQuote(rawVal)
                    fields[key] = if (v == "null") "" else v
                }
            }
        }
        flushSpeaker()
        return out
    }

    internal fun buildOnlineEngineMeta(decl: EngineDecl, isOnline: Boolean): OnlineEngineMeta {
        val raw = decl.param.trim()
        var urlTpl = ""
        var method = "GET"
        var bodyTpl = ""
        var contentType = ""
        val headers = LinkedHashMap<String, String>()

        if (raw.startsWith("{")) {
            runCatching {
                val obj: JsonObject = json.parseToJsonElement(raw).jsonObject
                urlTpl = obj["url"]?.jsonPrimitive?.content
                    ?: obj["endpoint"]?.jsonPrimitive?.content
                    ?: obj["api"]?.jsonPrimitive?.content
                    ?: ""
                method = obj["method"]?.jsonPrimitive?.content?.uppercase()?.ifBlank { "GET" } ?: "GET"
                bodyTpl = obj["body"]?.jsonPrimitive?.content ?: ""
                contentType = obj["contentType"]?.jsonPrimitive?.content ?: ""
                obj["headers"]?.let { hElem ->
                    if (hElem is JsonObject) {
                        hElem.forEach { (k, v) ->
                            headers[k] = v.jsonPrimitive.content
                        }
                    } else {
                        val hStr = hElem.jsonPrimitive.content
                        runCatching {
                            json.parseToJsonElement(hStr).jsonObject.forEach { (k, v) ->
                                headers[k] = v.jsonPrimitive.content
                            }
                        }
                    }
                }
                if (bodyTpl.isNotBlank() && method == "GET") {
                    method = "POST"
                }
            }
        } else if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            val comma = raw.indexOf(",{")
            if (comma > 0) {
                urlTpl = raw.substring(0, comma).trim()
                val jsonTail = raw.substring(comma + 1).trim()
                runCatching {
                    val obj = json.parseToJsonElement(jsonTail).jsonObject
                    method = obj["method"]?.jsonPrimitive?.content?.uppercase()?.ifBlank { "POST" } ?: "POST"
                    bodyTpl = obj["body"]?.jsonPrimitive?.content ?: ""
                    contentType = obj["contentType"]?.jsonPrimitive?.content ?: ""
                    obj["headers"]?.jsonObject?.forEach { (k, v) ->
                        headers[k] = v.jsonPrimitive.content
                    }
                }
            } else {
                urlTpl = raw
            }
        }

        return OnlineEngineMeta(
            engineCode = decl.code,
            engineName = decl.name,
            engineType = decl.type,
            isOnline = isOnline,
            rawParam = raw,
            urlTemplate = urlTpl,
            method = method,
            headers = headers,
            bodyTemplate = bodyTpl,
            contentType = contentType
        )
    }

    private val SPEAKER_ENTRY_START_KEYS = setOf(
        "code", "name", "avatar", "desc", "gender", "locale", "param",
        "pitch", "sampleRate", "speed", "type", "volume", "id", "group", "note", "extendUI"
    )

    internal fun resolveReadableEngineName(engineCode: String, fallbackGroup: String = ""): String {
        return when (engineCode.lowercase()) {
            "microsoft" -> "微软语音"
            "edgetts", "edge", "edge_tts", "ms_edge" -> "Edge接口"
            "mstrans", "azure" -> "微软在线"
            "bytedance", "volcengine", "doubao" -> "字节跳动"
            "bdetts", "baidu" -> "BDeTTS"
            "sougou", "sogou" -> "搜狗离线"
            "isstts" -> "IssTTS"
            "msctts" -> "MscTTS"
            "vcstts" -> "VcsTTS"
            "weread" -> "WeRead"
            "larktts" -> "LarkTTS"
            "samsung" -> "Samsung"
            "vocalizer" -> "Vocalizer"
            "xiaomi", "miai" -> "小米语音"
            "sherpa", "sherpa_onnx", "vits", "kokoro" -> "本地模型"
            "cosyvoice", "fish", "minimax", "openai", "elevenlabs" -> engineCode
            else -> engineCode.ifBlank { fallbackGroup.ifBlank { "自定义引擎" } }
        }
    }

    internal fun inferGenderFromDesc(displayName: String, desc: String): Gender {
        val combined = "$displayName $desc"
        return when {
            combined.contains("女") || combined.contains("娘") || combined.contains("姐") ||
                combined.contains("妹") || combined.contains("婆") || combined.contains("萝莉") ||
                combined.contains("Xiao", ignoreCase = true) -> Gender.FEMALE
            else -> Gender.MALE
        }
    }

    fun classifyPool(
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
        isOnline: Boolean,
        indexInPack: Int
    ): Pair<VoiceTier, Double> {
        val isStar = displayName.contains("★") || displayName.contains("※")
        val isReal = desc.contains("真实")
        val tieBreak = (300 - indexInPack.coerceAtMost(300)) * 0.001

        var base = when {
            engineCode == "microsoft" -> 99.0
            isOnline && sampleRate >= 24000 -> 96.0
            isOnline -> 92.0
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

    /** 解析 ZIP64 End of Central Directory Locator + ZIP64 EOCD 获取 64 位 cdSize / cdOffset */
    private fun readZip64CdInfo(
        channel: FileChannel,
        fileSize: Long,
        eocdOffsetInTail: Int,
        tailSize: Int
    ): Pair<Long, Long>? {
        val eocdFileOffset = fileSize - tailSize + eocdOffsetInTail
        val locFileOffset = eocdFileOffset - 20L
        if (locFileOffset < 0L) return null
        val loc = readExact(channel, locFileOffset, 20) ?: return null
        if (u32(loc, 0) != 0x0706_4b50L) return null
        val z64EocdOffset = u64(loc, 8)
        if (z64EocdOffset < 0L || z64EocdOffset + 56L > fileSize) return null
        val z64 = readExact(channel, z64EocdOffset, 56) ?: return null
        if (u32(z64, 0) != 0x0606_4b50L) return null
        val cdSize = u64(z64, 40)
        val cdOffset = u64(z64, 48)
        return cdSize to cdOffset
    }

    /** 从中央目录条目的 Extra Field (Header ID 0x0001) 解析 64 位长度/偏移 */
    private fun parseZip64ExtraField(
        cdBuf: ByteArray,
        extraStart: Int,
        extraLen: Int,
        rawUncomp: Long,
        rawComp: Long,
        rawLocalOff: Long
    ): Triple<Long, Long, Long>? {
        var pos = extraStart
        val end = minOf(cdBuf.size, extraStart + extraLen)
        while (pos + 4 <= end) {
            val headerId = u16(cdBuf, pos)
            val dataSize = u16(cdBuf, pos + 2)
            pos += 4
            if (pos + dataSize > end) return null
            if (headerId == 0x0001) {
                var cursor = pos
                val uncomp = if (rawUncomp == 0xFFFF_FFFFL && cursor + 8 <= pos + dataSize) {
                    u64(cdBuf, cursor).also { cursor += 8 }
                } else rawUncomp
                val comp = if (rawComp == 0xFFFF_FFFFL && cursor + 8 <= pos + dataSize) {
                    u64(cdBuf, cursor).also { cursor += 8 }
                } else rawComp
                val localOff = if (rawLocalOff == 0xFFFF_FFFFL && cursor + 8 <= pos + dataSize) {
                    u64(cdBuf, cursor)
                } else rawLocalOff
                return Triple(uncomp, comp, localOff)
            }
            pos += dataSize
        }
        return null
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

    private fun u64(buf: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((buf[offset + i].toLong() and 0xFFL) shl (i * 8))
        }
        return v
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
