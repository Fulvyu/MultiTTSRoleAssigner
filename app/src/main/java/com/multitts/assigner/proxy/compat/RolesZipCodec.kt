package com.multitts.assigner.proxy.compat

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 原版 MultiTTS 角色配置双向兼容编解码器：
 *   1. 严格读写 `!!org.nobody.multitts.tts.role.RoleConfig` 规范的 `roles.yaml` 与 `.zip` 包；
 *   2. 导入时解析人物正则拆解出完整别名池、书组名与关联的音色性别画像；
 *   3. 回写导出时无损保留所有兼容字段，并支持为无转发器老版 MultiTTS 生成隐形锚点兼容包。
 */
object RolesZipCodec {

    private val YAML_RESERVED = setOf("null", "true", "false", "yes", "no", "on", "off", "~")
    private val NUMERIC_LIKE = Regex("""^[+-]?(\d+\.?\d*|\.\d+)$""")
    private val REGEX_META_CHARS = Regex("""([\\.\[\]{}()*+?^$|])""")
    private val TOP_KEY_VALUE = Regex("""^\s*-\s+([a-zA-Z0-9_]+):\s*(.*)$""")
    private val SUB_KEY_VALUE = Regex("""^\s+([a-zA-Z0-9_]+):\s*(.*)$""")

    /** 从 `.zip`（含 roles.yaml）或纯 `roles.yaml` 流中导入角色配置列表 */
    fun importFromStream(
        fileName: String,
        inputStream: InputStream,
        knownVoices: List<VoiceSpeaker> = emptyList()
    ): List<RoleEntry> {
        val lower = fileName.lowercase()
        val yamlText = if (lower.endsWith(".zip")) {
            var found: String? = null
            ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val base = entry.name.replace('\\', '/').substringAfterLast('/').lowercase()
                        if (base == "roles.yaml") {
                            found = readUtf8(zis)
                            break
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            found ?: throw IllegalArgumentException("压缩包中未找到 roles.yaml")
        } else {
            inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }
        return parseRolesYaml(yamlText, knownVoices)
    }

    /** 解析 `roles.yaml` 原文，自动跳过总演员表等仅作参照的条目 */
    fun parseRolesYaml(
        yamlText: String,
        knownVoices: List<VoiceSpeaker> = emptyList()
    ): List<RoleEntry> {
        val voiceByCode = HashMap<String, VoiceSpeaker>(knownVoices.size * 2)
        for (v in knownVoices) {
            voiceByCode[v.id] = v
            if (v.speakerCode.isNotBlank()) voiceByCode[v.speakerCode] = v
        }

        val lines = yamlText.lines()
        val rawMaps = ArrayList<MutableMap<String, String>>()
        var currentMap: MutableMap<String, String>? = null
        var inMultilineRegex = false
        var multilineIndent = 0
        val multilineBuf = StringBuilder()

        fun finishMultiline() {
            if (inMultilineRegex && currentMap != null) {
                currentMap!!["regex"] = multilineBuf.toString().trimEnd('\n')
                multilineBuf.clear()
                inMultilineRegex = false
            }
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() && inMultilineRegex) {
                multilineBuf.append('\n')
                continue
            }
            if (inMultilineRegex) {
                val indent = line.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) line.length else it }
                if (indent >= multilineIndent && !trimmed.startsWith("- ")) {
                    multilineBuf.append(line.drop(multilineIndent)).append('\n')
                    continue
                } else {
                    finishMultiline()
                }
            }

            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!!") || trimmed == "roles:") {
                continue
            }

            val topMatch = TOP_KEY_VALUE.matchEntire(line)
            if (topMatch != null) {
                currentMap?.let { rawMaps.add(it) }
                currentMap = LinkedHashMap()
                val k = topMatch.groupValues[1]
                val v = topMatch.groupValues[2].trim()
                if (v == "|") {
                    inMultilineRegex = true
                    multilineIndent = 4
                } else {
                    currentMap!![k] = decodeYamlScalar(v)
                }
                continue
            }

            val subMatch = SUB_KEY_VALUE.matchEntire(line)
            if (subMatch != null && currentMap != null) {
                val k = subMatch.groupValues[1]
                val v = subMatch.groupValues[2].trim()
                if (v == "|") {
                    inMultilineRegex = true
                    val keyStart = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(2)
                    multilineIndent = keyStart + 2
                } else {
                    currentMap[k] = decodeYamlScalar(v)
                }
            }
        }
        finishMultiline()
        currentMap?.let { rawMaps.add(it) }

        val results = ArrayList<RoleEntry>(rawMaps.size)
        for (m in rawMaps) {
            val activate = m["activate"]?.lowercase() != "false"
            val name = m["name"]?.trim().orEmpty()
            if (name.isEmpty()) continue
            // 跳过仅用于参照的总演员表
            if (!activate && (name.contains("总演员表") || name.contains("参照"))) continue

            val rawRegex = m["regex"].orEmpty()
            val speakerId = m["speakerId"]?.takeIf { it != "null" }.orEmpty()
            val speakerName = m["speakerName"]?.takeIf { it != "null" }.orEmpty()
            val group = m["group"]?.takeIf { it.isNotBlank() && it != "null" } ?: "默认小说"
            val isAbstract = m["isAbstract"]?.lowercase() == "true"
            val matchBefore = m["matchBefore"]?.lowercase() != "false"
            val matchAfter = m["matchAfter"]?.lowercase() != "false"
            val mode = m["mode"]?.toIntOrNull() ?: 2

            val extractedAliases = extractAliasesFromRegex(rawRegex, name)
            val matchedVoice = voiceByCode[speakerId]
            val inferredGender = matchedVoice?.gender ?: inferGenderFromRoleMeta(name, speakerName)
            val inferredAge = inferAgeFromRoleMeta(name, speakerName)

            results.add(
                RoleEntry(
                    name = name,
                    group = group,
                    aliases = extractedAliases,
                    rawRegex = rawRegex,
                    speakerId = speakerId,
                    speakerName = speakerName,
                    gender = inferredGender,
                    ageGroup = inferredAge,
                    activate = activate,
                    isAbstract = isAbstract,
                    matchBefore = matchBefore,
                    matchAfter = matchAfter,
                    mode = mode,
                    isLocked = speakerId.isNotBlank(),
                    isDynamic = false
                )
            )
        }
        return results
    }

    /** 构造严格兼容原版 MultiTTS 的 roles.yaml 文本 */
    fun buildRolesYaml(
        bookGroup: String,
        roles: List<RoleEntry>,
        includeMasterCast: Boolean = true
    ): String {
        val safeGroup = bookGroup.trim().ifEmpty { "默认小说" }
        val exportable = roles.filter { it.speakerId.isNotBlank() && it.name.isNotBlank() }

        val sb = StringBuilder(4096)
        sb.append("!!org.nobody.multitts.tts.role.RoleConfig\n")
        sb.append("roles:\n")

        if (includeMasterCast && exportable.isNotEmpty()) {
            val refVoice = exportable.first()
            appendMasterCast(sb, safeGroup, exportable, refVoice.speakerId, refVoice.speakerName.ifBlank { refVoice.speakerId })
        }

        for (role in exportable) {
            val regexStr = role.buildCompatibleRegex().ifBlank { escapeRegexLiteral(role.name) }
            val sname = role.speakerName.ifBlank { role.speakerId }

            sb.append("- activate: ").append(role.activate).append('\n')
            sb.append("  group: ").append(formatYamlScalar(safeGroup)).append('\n')
            sb.append("  isAbstract: ").append(role.isAbstract).append('\n')
            sb.append("  matchAfter: ").append(role.matchAfter).append('\n')
            sb.append("  matchBefore: ").append(role.matchBefore).append('\n')
            sb.append("  message: null\n")
            sb.append("  mode: ").append(role.mode).append('\n')
            sb.append("  name: ").append(formatYamlScalar(role.name)).append('\n')
            sb.append("  regex: ").append(formatYamlScalar(regexStr)).append('\n')
            sb.append("  speakerId: ").append(formatYamlScalar(role.speakerId)).append('\n')
            sb.append("  speakerName: ").append(formatYamlScalar(sname)).append('\n')
        }
        return sb.toString()
    }

    /** 打包标准 MultiTTS `roles.zip` */
    fun writeRolesZip(
        outputStream: OutputStream,
        bookGroup: String,
        roles: List<RoleEntry>,
        includeMasterCast: Boolean = true
    ) {
        val yamlBytes = buildRolesYaml(bookGroup, roles, includeMasterCast).toByteArray(StandardCharsets.UTF_8)
        ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
            zos.putNextEntry(ZipEntry("roles.yaml"))
            zos.write(yamlBytes)
            zos.closeEntry()
        }
    }

    fun buildRolesZipBytes(
        bookGroup: String,
        roles: List<RoleEntry>,
        includeMasterCast: Boolean = true
    ): ByteArray {
        val bos = ByteArrayOutputStream()
        writeRolesZip(bos, bookGroup, roles, includeMasterCast)
        return bos.toByteArray()
    }

    /**
     * 兜底通道专用：当老版 MultiTTS 无内置转发服务时，生成带零宽隐形锚点标签的 roles.yaml
     * 与配套消音 replaces.yaml，确保经由 Android TextToSpeech 桥接也能按标签精准切换音色。
     */
    fun buildAnchorCompatPair(bookGroup: String, roles: List<RoleEntry>): Pair<String, String> {
        val safeGroup = bookGroup.trim().ifEmpty { "智能锚点" }
        val exportable = roles.filter { it.speakerId.isNotBlank() && it.name.isNotBlank() }

        val rolesSb = StringBuilder(4096)
        rolesSb.append("!!org.nobody.multitts.tts.role.RoleConfig\n")
        rolesSb.append("roles:\n")

        val replacesSb = StringBuilder(2048)
        replacesSb.append("# 请合并到 MultiTTS 数据目录下的 replaces.yaml 中，以消去隐形角色锚点发音\n")
        replacesSb.append("replacements:\n")

        exportable.forEachIndexed { idx, role ->
            val tag = anchorTagForIndex(idx + 1)
            val baseRegex = role.buildCompatibleRegex().ifBlank { escapeRegexLiteral(role.name) }
            val combinedRegex = "${escapeRegexLiteral(tag)}|$baseRegex"
            val sname = role.speakerName.ifBlank { role.speakerId }

            rolesSb.append("- activate: true\n")
            rolesSb.append("  group: ").append(formatYamlScalar(safeGroup)).append('\n')
            rolesSb.append("  isAbstract: false\n")
            rolesSb.append("  matchAfter: true\n")
            rolesSb.append("  matchBefore: true\n")
            rolesSb.append("  message: null\n")
            rolesSb.append("  mode: 2\n")
            rolesSb.append("  name: ").append(formatYamlScalar(role.name)).append('\n')
            rolesSb.append("  regex: ").append(formatYamlScalar(combinedRegex)).append('\n')
            rolesSb.append("  speakerId: ").append(formatYamlScalar(role.speakerId)).append('\n')
            rolesSb.append("  speakerName: ").append(formatYamlScalar(sname)).append('\n')

            replacesSb.append("  - pattern: ").append(formatYamlScalar(tag)).append('\n')
            replacesSb.append("    replacement: ''\n")
        }
        return rolesSb.toString() to replacesSb.toString()
    }

    fun anchorTagForIndex(index: Int): String = "\u200B#R%03d#\u200B".format(index)

    internal fun escapeRegexLiteral(raw: String): String =
        REGEX_META_CHARS.replace(raw) { "\\${it.groupValues[1]}" }

    internal fun extractAliasesFromRegex(rawRegex: String, primaryName: String): List<String> {
        if (rawRegex.isBlank()) return emptyList()
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        var escaped = false
        for (ch in rawRegex) {
            if (escaped) {
                cur.append(ch)
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '|') {
                parts.add(cur.toString())
                cur.clear()
            } else {
                cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) parts.add(cur.toString())

        return parts
            .map { cleanRegexToken(it) }
            .filter { it.isNotBlank() && it != primaryName && it.length in 1..12 }
            .distinct()
    }

    private fun cleanRegexToken(token: String): String {
        var s = token.trim()
        while (s.startsWith("(") && s.endsWith(")") && s.length >= 2) {
            s = s.substring(1, s.length - 1)
        }
        s = s.removePrefix("^").removeSuffix("$")
        // 去除常见正则修饰如 .* 或 (?:...)
        if (s.startsWith("?:")) s = s.drop(2)
        if (s.contains(".*") || s.contains(".+") || s.contains("[")) return ""
        return s.trim()
    }

    private fun inferGenderFromRoleMeta(name: String, speakerName: String): Gender {
        val text = "$name $speakerName"
        return when {
            text.contains("女") || text.contains("妹") || text.contains("姐") ||
                text.contains("娘") || text.contains("婆") || text.contains("姑") ||
                text.contains("Xiaoxiao") || text.contains("晓晓") -> Gender.FEMALE
            text.contains("男") || text.contains("哥") || text.contains("叔") ||
                text.contains("爷") || text.contains("伯") || text.contains("Yunxi") || text.contains("云希") -> Gender.MALE
            else -> Gender.UNKNOWN
        }
    }

    private fun inferAgeFromRoleMeta(name: String, speakerName: String): AgeGroup {
        val text = "$name $speakerName"
        return when {
            text.contains("童") || text.contains("娃") || text.contains("正太") || text.contains("萝莉") -> AgeGroup.CHILD
            text.contains("老") || text.contains("爷") || text.contains("婆") || text.contains("奶") -> AgeGroup.OLD
            text.contains("叔") || text.contains("婶") || text.contains("中年") || text.contains("伯") -> AgeGroup.MIDDLE
            else -> AgeGroup.YOUTH
        }
    }

    private fun appendMasterCast(
        sb: StringBuilder,
        group: String,
        roles: List<RoleEntry>,
        castSpeakerId: String,
        castSpeakerName: String
    ) {
        val males = roles.filter { it.gender != Gender.FEMALE }.map { it.allSortedNames().joinToString("｜") }
        val females = roles.filter { it.gender == Gender.FEMALE }.map { it.allSortedNames().joinToString("｜") }

        sb.append("- activate: false\n")
        sb.append("  group: ").append(formatYamlScalar(group)).append('\n')
        sb.append("  isAbstract: false\n")
        sb.append("  matchAfter: true\n")
        sb.append("  matchBefore: true\n")
        sb.append("  message: null\n")
        sb.append("  mode: 2\n")
        sb.append("  name: ⭐总演员表(参照)\n")
        sb.append("  regex: |\n")
        sb.append("    👨🏻男性：\n")
        if (males.isEmpty()) sb.append("    （无）\n") else males.forEach { sb.append("    ").append(it).append('\n') }
        sb.append("    ————————\n")
        sb.append("    👩🏻女性：\n")
        if (females.isEmpty()) sb.append("    （无）\n") else females.forEach { sb.append("    ").append(it).append('\n') }
        sb.append("  speakerId: ").append(formatYamlScalar(castSpeakerId)).append('\n')
        sb.append("  speakerName: ").append(formatYamlScalar(castSpeakerName)).append('\n')
    }

    internal fun formatYamlScalar(raw: String): String {
        if (raw.isEmpty()) return "''"
        val lower = raw.lowercase()
        val hasControlPrefix = raw[0] in charArrayOf('-', '?', ':', '!', '&', '*', '[', ']', '{', '}', '>', '|', '@', '`', '\'', '"', '%', '#')
        val hasDangerousChars = raw.contains(": ") ||
            raw.endsWith(":") ||
            raw.contains(" #") ||
            raw.contains('\n') ||
            raw.contains('\r') ||
            raw.contains('\t') ||
            raw.first().isWhitespace() ||
            raw.last().isWhitespace()
        val looksLikeReserved = lower in YAML_RESERVED || NUMERIC_LIKE.matches(raw)

        return if (!hasControlPrefix && !hasDangerousChars && !looksLikeReserved) {
            raw
        } else {
            val escaped = raw
                .replace("\r\n", " ")
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace("'", "''")
            "'$escaped'"
        }
    }

    private fun decodeYamlScalar(raw: String): String {
        val v = raw.trim()
        if (v == "null" || v == "~") return ""
        if (v.length >= 2 && v.startsWith("'") && v.endsWith("'")) {
            return v.substring(1, v.length - 1).replace("''", "'")
        }
        if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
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
}
