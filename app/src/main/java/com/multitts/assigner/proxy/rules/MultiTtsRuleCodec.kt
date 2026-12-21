package com.multitts.assigner.proxy.rules

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * 原版 MultiTTS `replaces.yaml` / `roles.yaml` / `Audios config.yaml` 编解码器，
 * 并负责把 PCRE 风格 `\p{Han}` / `\p{Latin}` 安全规范化为 Android 与桌面 JVM 17 通用正则。
 */
object MultiTtsRuleCodec {

    private val BLOCK_SPLIT_REGEX = Regex("""(?m)^(?=- activate:)""")
    private val FIELD_LINE_REGEX = Regex("""^(?:- |  )([a-zA-Z0-9_]+):(?:\s(.*))?$""")
    private val CONFIG_FIELD_REGEX = Regex("""^\s+([a-zA-Z0-9_]+):\s*(.*)$""")

    /** 解析 MultiTTS `replaces.yaml`（严格处理 `|-` 多行文本、单双引号转义与缩进续行） */
    fun parseReplacesYaml(yamlText: String): List<ReplaceRuleItem> {
        val rawMaps = parseTopLevelListMaps(yamlText)
        val out = ArrayList<ReplaceRuleItem>(rawMaps.size)
        for (m in rawMaps) {
            val activate = m["activate"]?.lowercase() != "false"
            val group = m["group"]?.ifBlank { "默认分组" } ?: "默认分组"
            val name = m["name"].orEmpty().trim()
            val isRegex = m["regex"]?.lowercase() == "true"
            val source = m["source"].orEmpty()
            val target = m["target"].orEmpty()
            if (source.isEmpty() && name.isEmpty()) continue
            out.add(
                ReplaceRuleItem(
                    name = name,
                    group = group,
                    regex = isRegex,
                    source = source,
                    target = target,
                    activate = activate
                )
            )
        }
        return out
    }

    /** 解析 MultiTTS `roles.yaml`（重点提取 `Audios` 音效映射与完整保留 `mode`/`regex`/`speakerId`） */
    fun parseSoundRolesYaml(yamlText: String): List<SoundEffectRoleItem> {
        val rawMaps = parseTopLevelListMaps(yamlText)
        val out = ArrayList<SoundEffectRoleItem>(rawMaps.size)
        for (m in rawMaps) {
            val activate = m["activate"]?.lowercase() != "false"
            val name = m["name"].orEmpty().trim()
            val group = m["group"]?.ifBlank { "默认" } ?: "默认"
            val regex = m["regex"].orEmpty()
            val speakerId = m["speakerId"]?.takeIf { it != "null" }.orEmpty()
            val speakerName = m["speakerName"]?.takeIf { it != "null" }.orEmpty()
            val mode = m["mode"]?.toIntOrNull() ?: 0
            if (speakerId.isBlank() && regex.isBlank()) continue
            out.add(
                SoundEffectRoleItem(
                    name = name,
                    group = group,
                    regex = regex,
                    speakerId = speakerId,
                    speakerName = speakerName,
                    mode = mode,
                    activate = activate
                )
            )
        }
        return out
    }

    /** 解析 Audios 引擎包的 `engines.yaml` + `config.yaml`，产出 `audio_audioXXX -> audio-xxx.mp3` 映射 */
    fun parseAudiosEngineConfigYaml(enginesYaml: String?, configYaml: String): List<AudioEffectAssetEntry> {
        var engineCode = ""
        if (!enginesYaml.isNullOrBlank()) {
            for (line in enginesYaml.lineSequence()) {
                val s = line.trim()
                if (s.startsWith("- code:") || s.startsWith("code:")) {
                    engineCode = decodeScalar(s.substringAfter(':')).trim()
                    break
                }
            }
        }
        if (engineCode.isBlank()) {
            engineCode = configYaml.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.endsWith(':') && !it.startsWith('-') && !it.startsWith('#') }
                ?.removeSuffix(":")
                ?.trim()
                ?: "audio"
        }

        val blocks = configYaml.split("- !!org.nobody.multitts.tts.speaker.Speaker")
        if (blocks.size <= 1) return emptyList()

        val out = ArrayList<AudioEffectAssetEntry>(blocks.size)
        for (i in 1 until blocks.size) {
            val fields = HashMap<String, String>()
            for (line in blocks[i].lineSequence()) {
                val m = CONFIG_FIELD_REGEX.matchEntire(line) ?: continue
                val k = m.groupValues[1]
                val v = decodeScalar(m.groupValues[2])
                if (v != "null") fields[k] = v
            }
            val code = fields["code"]?.trim().orEmpty()
            val param = fields["param"]?.trim().orEmpty()
            if (code.isEmpty()) continue
            val lowerParam = param.lowercase()
            // 跳过分类分隔条目（param 不指向实际音频文件名）
            val isAudioFile = lowerParam.endsWith(".mp3") ||
                lowerParam.endsWith(".wav") ||
                lowerParam.endsWith(".ogg") ||
                lowerParam.endsWith(".m4a")
            if (!isAudioFile) continue

            val name = fields["name"]?.trim()?.ifEmpty { code } ?: code
            val sr = fields["sampleRate"]?.toIntOrNull() ?: 48000
            out.add(
                AudioEffectAssetEntry(
                    speakerId = "${engineCode}_$code",
                    code = code,
                    displayName = name,
                    mp3FileName = param.substringAfterLast('/'),
                    sampleRate = sr
                )
            )
        }
        return out
    }

    /**
     * 读取 `.zip`（提取单个 `.yaml` 文本）或直接读取 `.yaml` 输入流。
     */
    fun readSingleYamlFromStream(fileName: String, inputStream: InputStream, targetYamlName: String): String {
        val lower = fileName.lowercase()
        if (!lower.endsWith(".zip")) {
            return inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }
        var found: String? = null
        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val base = entry.name.replace('\\', '/').substringAfterLast('/').lowercase()
                    if (base == targetYamlName.lowercase()) {
                        found = readUtf8(zis)
                        break
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return found ?: throw IllegalArgumentException("压缩包中未找到 $targetYamlName")
    }

    /**
     * 读取导入的字节流并自动识别其所属 5 类配置包。
     */
    fun inspectImportedBytes(fileName: String, rawBytes: ByteArray): Pair<ImportedPackKind, Map<String, String>> {
        val lower = fileName.lowercase()
        val yamls = LinkedHashMap<String, String>()
        var hasAudioFiles = false
        if (lower.endsWith(".zip")) {
            ZipInputStream(rawBytes.inputStream()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val base = entry.name.replace('\\', '/').substringAfterLast('/').lowercase()
                        when {
                            base.endsWith(".mp3") || base.endsWith(".wav") || base.endsWith(".ogg") -> {
                                hasAudioFiles = true
                            }
                            base == "engines.yaml" || base == "config.yaml" || base == "roles.yaml" || base == "replaces.yaml" -> {
                                yamls[base] = readUtf8(zis)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } else {
            val text = rawBytes.toString(StandardCharsets.UTF_8)
            when {
                text.contains("org.nobody.multitts.tts.role.RoleConfig") -> yamls["roles.yaml"] = text
                text.contains("org.nobody.multitts.tts.speaker.Speaker") -> yamls["config.yaml"] = text
                else -> yamls["replaces.yaml"] = text
            }
        }

        val kind = when {
            yamls.containsKey("config.yaml") && (hasAudioFiles || yamls["engines.yaml"]?.contains("audio") == true) ->
                ImportedPackKind.AUDIOS_ENGINE
            yamls.containsKey("roles.yaml") ->
                ImportedPackKind.AUDIOS_ROLES
            yamls.containsKey("replaces.yaml") -> {
                val rep = yamls["replaces.yaml"].orEmpty()
                when {
                    rep.contains("Audios音效") || rep.contains("音效)") -> ImportedPackKind.AUDIOS_REPLACES
                    rep.contains("朗读修正（主规则") || rep.contains("人民币金额") -> ImportedPackKind.READING_DATETIME
                    else -> ImportedPackKind.READING_POLYPHONE
                }
            }
            else -> throw IllegalArgumentException("无法识别该配置文件类型：$fileName")
        }
        return kind to yamls
    }

    /**
     * 将 PCRE / 现代 ICU 中的 `\p{Han}` 与 `\p{Latin}` 转换为 Android ICU 与桌面 JVM 17 都能编译的 Unicode 区间，
     * 并精准区分是否在 `[...]` 字符类内（类外自动包方括号，类内直接展开区间）。
     */
    fun normalizeRegexForJvmAndAndroid(pattern: String): String {
        if (!pattern.contains("\\p{Han}") && !pattern.contains("\\p{Latin}")) {
            return pattern
        }
        val sb = StringBuilder(pattern.length + 32)
        var inCharClass = 0
        var i = 0
        val n = pattern.length
        while (i < n) {
            val ch = pattern[i]
            if (ch == '\\' && i + 1 < n) {
                if (pattern.startsWith("\\p{Han}", i)) {
                    sb.append(if (inCharClass > 0) "\\u4E00-\\u9FFF" else "[\\u4E00-\\u9FFF]")
                    i += 7
                    continue
                }
                if (pattern.startsWith("\\p{Latin}", i)) {
                    val latinRange = "A-Za-z\\u00C0-\\u024F\\u1E00-\\u1EFF"
                    sb.append(if (inCharClass > 0) latinRange else "[$latinRange]")
                    i += 9
                    continue
                }
                sb.append(ch).append(pattern[i + 1])
                i += 2
                continue
            }
            if (ch == '[') {
                inCharClass++
            } else if (ch == ']' && inCharClass > 0) {
                inCharClass--
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun parseTopLevelListMaps(yamlText: String): List<Map<String, String>> {
        val blocks = BLOCK_SPLIT_REGEX.split(yamlText)
        val list = ArrayList<Map<String, String>>(blocks.size)
        for (block in blocks) {
            if (!block.startsWith("- activate:")) continue
            val map = LinkedHashMap<String, String>()
            val lines = block.split(Regex("""\r?\n"""))
            var i = 0
            while (i < lines.size) {
                val ln = lines[i]
                val mat = FIELD_LINE_REGEX.matchEntire(ln)
                if (mat != null) {
                    val key = mat.groupValues[1]
                    val valRaw = mat.groupValues[2]
                    if (valRaw == "|-" || valRaw == "|" || valRaw == ">-" || valRaw == ">") {
                        val sb = StringBuilder()
                        i++
                        while (i < lines.size && (lines[i].startsWith("    ") || lines[i].isEmpty())) {
                            if (lines[i].startsWith("    ")) {
                                sb.append(lines[i].substring(4))
                            }
                            sb.append('\n')
                            i++
                        }
                        map[key] = sb.toString().trimEnd('\r', '\n')
                        continue
                    } else {
                        val valBuf = StringBuilder(valRaw)
                        while (i + 1 < lines.size && lines[i + 1].startsWith("    ")) {
                            i++
                            valBuf.append(lines[i].trimStart())
                        }
                        map[key] = decodeScalar(valBuf.toString())
                    }
                }
                i++
            }
            list.add(map)
        }
        return list
    }

    private fun decodeScalar(raw: String): String {
        val v = raw.trim()
        if (v == "null" || v == "~") return ""
        if (v.length >= 2 && v.startsWith("'") && v.endsWith("'")) {
            return v.substring(1, v.length - 1).replace("''", "'")
        }
        if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
        }
        return v
    }

    private const val MAX_YAML_ENTRY_BYTES = 10 * 1024 * 1024

    private fun readUtf8(zis: ZipInputStream): String {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_YAML_ENTRY_BYTES) {
                throw IllegalArgumentException("规则 ZIP 条目解压后超过 10MB 安全限制")
            }
            bos.write(buf, 0, n)
        }
        return bos.toByteArray().toString(StandardCharsets.UTF_8)
    }
}
