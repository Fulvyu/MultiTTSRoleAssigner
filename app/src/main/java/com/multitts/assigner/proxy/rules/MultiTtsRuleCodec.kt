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

    private val CONFIG_FIELD_REGEX = Regex("""^\s+([a-zA-Z0-9_]+):\s*(.*)$""")
    private val LIST_ITEM_KV_REGEX = Regex("""^(\s*)-\s+([a-zA-Z0-9_]+):(?:\s(.*))?$""")
    private val PLAIN_KV_REGEX = Regex("""^(\s+)([a-zA-Z0-9_]+):(?:\s(.*))?$""")
    private val KNOWN_YAML_LIST_KEYS = setOf(
        "activate", "group", "name", "regex", "source", "target",
        "speakerId", "speakerName", "mode", "isAbstract", "matchAfter", "matchBefore", "message"
    )

    /**
     * 判断单条替换规则是否真正属于 Audios 音效触发/调度规则，
     * 避免多音词规则注释或说明文字偶然包含“音效)”时把整份规则包误归到音效库。
     */
    fun isLikelyAudiosSoundReplaceRule(item: ReplaceRuleItem): Boolean {
        val src = item.source.trim()
        val tgt = item.target.trim()
        val grp = item.group.trim()
        val nm = item.name.trim()
        if (src.isEmpty() || src == "// 注释" || src.contains("₱₱₱₱₱") ||
            src.startsWith("⚠️ 写在开头") || src.contains("这条正则并无任何作用") ||
            tgt.contains("看什么看，我只是个分类开头")
        ) {
            return false
        }
        return tgt.contains("音效)") ||
            tgt.contains("衔接标题音效") ||
            tgt.contains("衔接正文音效") ||
            tgt.contains("系统对话音效") ||
            grp.contains("Audios音效") ||
            nm.contains("裁判调度方案")
    }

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
     * 专供「朗读修正与多音词规则」页面导入使用：
     * 提取 `.zip` 中的 `replaces.yaml`（或任意包含替换规则的 `.yaml`/`.yml`）或直接读取文本，
     * 自动去除 UTF-8 BOM，绝不误判为音效引擎/音效触发规则。
     */
    fun extractReadingReplacesYaml(fileName: String, rawBytes: ByteArray): String {
        val lower = fileName.lowercase()
        if (!lower.endsWith(".zip")) {
            val text = rawBytes.toString(StandardCharsets.UTF_8).removePrefix("\uFEFF")
            if (text.contains("org.nobody.multitts.tts.role.RoleConfig") && !text.contains("source:")) {
                throw IllegalArgumentException("该文件是角色配置（roles.yaml），请在书库或音效库导入")
            }
            if (text.contains("org.nobody.multitts.tts.speaker.Speaker") && !text.contains("source:")) {
                throw IllegalArgumentException("该文件是发音人配置（config.yaml），请在音色库导入")
            }
            return text
        }

        var exactReplaces: String? = null
        val otherYamls = ArrayList<Pair<String, String>>()
        ZipInputStream(rawBytes.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val base = entry.name.replace('\\', '/').substringAfterLast('/').lowercase()
                    if (base == "replaces.yaml") {
                        exactReplaces = readUtf8(zis).removePrefix("\uFEFF")
                    } else if ((base.endsWith(".yaml") || base.endsWith(".yml")) &&
                        base != "engines.yaml" && base != "config.yaml" && base != "roles.yaml"
                    ) {
                        otherYamls.add(base to readUtf8(zis).removePrefix("\uFEFF"))
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        if (!exactReplaces.isNullOrBlank()) return exactReplaces!!
        val fallback = otherYamls.firstOrNull { (_, txt) ->
            txt.contains("source:") || txt.contains("target:") || txt.contains("activate:")
        }?.second ?: otherYamls.firstOrNull()?.second
        return fallback ?: throw IllegalArgumentException("压缩包中未找到替换规则 .yaml 文件：$fileName")
    }

    /**
     * 读取导入的字节流并自动识别其所属 5 类配置包。
     */
    fun inspectImportedBytes(fileName: String, rawBytes: ByteArray): Pair<ImportedPackKind, Map<String, String>> {
        val lower = fileName.lowercase()
        val yamls = LinkedHashMap<String, String>()
        val extraYamls = ArrayList<Pair<String, String>>()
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
                                yamls[base] = readUtf8(zis).removePrefix("\uFEFF")
                            }
                            base.endsWith(".yaml") || base.endsWith(".yml") -> {
                                extraYamls.add(base to readUtf8(zis).removePrefix("\uFEFF"))
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            if (!yamls.containsKey("replaces.yaml") && !yamls.containsKey("roles.yaml") && !yamls.containsKey("config.yaml")) {
                val guessed = extraYamls.firstOrNull { (_, txt) ->
                    txt.contains("source:") || txt.contains("target:") || txt.contains("activate:")
                }?.second
                if (!guessed.isNullOrBlank()) {
                    yamls["replaces.yaml"] = guessed
                }
            }
        } else {
            val text = rawBytes.toString(StandardCharsets.UTF_8).removePrefix("\uFEFF")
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
                val parsedItems = parseReplacesYaml(rep)
                val nonEmptyItems = parsedItems.filter { it.source.isNotBlank() && it.source.trim() != "// 注释" }
                val soundRuleCount = nonEmptyItems.count { isLikelyAudiosSoundReplaceRule(it) }
                val looksLikeAudiosReplaces = soundRuleCount >= 3 ||
                    (soundRuleCount > 0 && nonEmptyItems.isNotEmpty() && soundRuleCount * 2 >= nonEmptyItems.size)
                when {
                    looksLikeAudiosReplaces -> ImportedPackKind.AUDIOS_REPLACES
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

    /**
     * 兼容多种 MultiTTS YAML 变体的列表对象解析器：
     *   - 自动剥离 UTF-8 BOM；
     *   - 兼容 `- activate:` 开头、任意字段顺序开头（如 `- name:` / `- group:` / `- source:`）、缩进列表及 `- !!org.nobody...` 类标签；
     *   - 严格支持 `|-` / `|` / `>-` / `>` 多行块与缩进续行。
     */
    private fun parseTopLevelListMaps(yamlText: String): List<Map<String, String>> {
        val cleaned = yamlText.removePrefix("\uFEFF")
        val lines = cleaned.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val list = ArrayList<Map<String, String>>()
        var currentMap: LinkedHashMap<String, String>? = null
        var currentItemIndent = 0
        var i = 0

        fun flushCurrent() {
            val m = currentMap ?: return
            if (m.isNotEmpty()) list.add(m)
            currentMap = null
        }

        fun consumeValue(
            map: LinkedHashMap<String, String>,
            key: String,
            valRaw: String,
            fieldIndent: Int
        ): Int {
            val trimmedVal = valRaw.trim()
            if (trimmedVal == "|-" || trimmedVal == "|" || trimmedVal == ">-" || trimmedVal == ">") {
                val sb = StringBuilder()
                var j = i + 1
                var blockIndent = -1
                while (j < lines.size) {
                    val nxt = lines[j]
                    if (nxt.isEmpty()) {
                        sb.append('\n')
                        j++
                        continue
                    }
                    val ind = nxt.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) nxt.length else it }
                    if (ind <= fieldIndent) break
                    if (blockIndent < 0) blockIndent = ind
                    val cut = minOf(blockIndent, ind)
                    sb.append(nxt.substring(cut)).append('\n')
                    j++
                }
                map[key] = sb.toString().trimEnd('\r', '\n')
                return j
            } else {
                val valBuf = StringBuilder(valRaw)
                var j = i + 1
                while (j < lines.size) {
                    val nxt = lines[j]
                    if (nxt.isEmpty()) break
                    val ind = nxt.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }
                    val nxtTrim = nxt.trimStart()
                    if (ind <= fieldIndent || nxtTrim.startsWith("- ") || nxtTrim.startsWith("#")) break
                    // 仅当下一行不是新的同级字段键时才拼作续行
                    val kvCheck = PLAIN_KV_REGEX.matchEntire(nxt)
                    if (kvCheck != null && kvCheck.groupValues[1].length == fieldIndent && kvCheck.groupValues[2] in KNOWN_YAML_LIST_KEYS) {
                        break
                    }
                    valBuf.append(nxtTrim)
                    j++
                }
                map[key] = decodeScalar(valBuf.toString())
                return j
            }
        }

        while (i < lines.size) {
            val ln = lines[i]
            val trimmed = ln.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i++
                continue
            }

            // 兼容 `- !!org.nobody.multitts...` 或 `!!org.nobody.multitts...` 列表项头
            if (trimmed.startsWith("- !!org.nobody.multitts") || trimmed.startsWith("- !!")) {
                flushCurrent()
                currentItemIndent = ln.indexOf('-').coerceAtLeast(0)
                currentMap = LinkedHashMap()
                i++
                continue
            }

            // 兼容任意缩进的 `- key: value` 新条目起始
            val listKv = LIST_ITEM_KV_REGEX.matchEntire(ln)
            if (listKv != null && listKv.groupValues[2] in KNOWN_YAML_LIST_KEYS) {
                flushCurrent()
                val dashIndent = listKv.groupValues[1].length
                currentItemIndent = dashIndent
                val newMap = LinkedHashMap<String, String>()
                currentMap = newMap
                val key = listKv.groupValues[2]
                val valRaw = listKv.groupValues[3]
                i = consumeValue(newMap, key, valRaw, fieldIndent = dashIndent + 2)
                continue
            }

            val map = currentMap
            if (map != null) {
                val plainKv = PLAIN_KV_REGEX.matchEntire(ln)
                if (plainKv != null) {
                    val ind = plainKv.groupValues[1].length
                    if (ind > currentItemIndent) {
                        val key = plainKv.groupValues[2]
                        val valRaw = plainKv.groupValues[3]
                        i = consumeValue(map, key, valRaw, fieldIndent = ind)
                        continue
                    }
                }
            }
            i++
        }
        flushCurrent()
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
