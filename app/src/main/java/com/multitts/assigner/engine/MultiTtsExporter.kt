package com.multitts.assigner.engine

import com.multitts.assigner.data.model.RoleItem
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * MultiTTS 兼容配置导出器：
 * 严格遵循 `!!org.nobody.multitts.tts.role.RoleConfig` 规范生成 `roles.yaml` 并打包为 `.zip`。
 */
object MultiTtsExporter {

    private val YAML_RESERVED = setOf("null", "true", "false", "yes", "no", "on", "off", "~")
    private val NUMERIC_LIKE = Regex("""^[+-]?(\d+\.?\d*|\.\d+)$""")

    /**
     * 生成纯文本 `roles.yaml` 内容（仅导出已分配音色且未隐藏的角色）。
     */
    fun buildRolesYaml(
        bookGroup: String,
        roles: List<RoleItem>,
        genericRoles: List<RoleItem> = emptyList()
    ): String {
        val sb = StringBuilder(4096)
        sb.append("!!org.nobody.multitts.tts.role.RoleConfig\n")
        sb.append("roles:\n")

        val safeGroup = bookGroup.ifBlank { "默认小说" }
        val exportList = (genericRoles + roles).filter { !it.isHidden && !it.speakerId.isNullOrBlank() }

        for (role in exportList) {
            val sid = role.speakerId ?: continue
            val sname = role.speakerName?.ifBlank { sid } ?: sid
            val regex = role.buildRegex()

            sb.append("- activate: true\n")
            sb.append("  group: ").append(formatYamlScalar(safeGroup)).append('\n')
            sb.append("  isAbstract: false\n")
            sb.append("  matchAfter: true\n")
            sb.append("  matchBefore: true\n")
            sb.append("  message: null\n")
            sb.append("  mode: 2\n")
            sb.append("  name: ").append(formatYamlScalar(role.name)).append('\n')
            sb.append("  regex: ").append(formatYamlScalar(regex)).append('\n')
            sb.append("  speakerId: ").append(formatYamlScalar(sid)).append('\n')
            sb.append("  speakerName: ").append(formatYamlScalar(sname)).append('\n')
        }
        return sb.toString()
    }

    /**
     * 将 `roles.yaml` 直接打包写入输出流形成标准 MultiTTS `.zip` 配置包。
     */
    fun writeZip(
        outputStream: OutputStream,
        bookGroup: String,
        roles: List<RoleItem>,
        genericRoles: List<RoleItem> = emptyList()
    ) {
        val yamlBytes = buildRolesYaml(bookGroup, roles, genericRoles).toByteArray(StandardCharsets.UTF_8)
        ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
            val entry = ZipEntry("roles.yaml")
            zos.putNextEntry(entry)
            zos.write(yamlBytes)
            zos.closeEntry()
        }
    }

    fun buildZipBytes(
        bookGroup: String,
        roles: List<RoleItem>,
        genericRoles: List<RoleItem> = emptyList()
    ): ByteArray {
        val bos = ByteArrayOutputStream()
        writeZip(bos, bookGroup, roles, genericRoles)
        return bos.toByteArray()
    }

    /**
     * 安全格式化 YAML 标量：常规安全文本原样输出以贴近 MultiTTS 原生风格；
     * 若含 YAML 控制前缀、冒号空格、换行、引号、首尾空格或关键字，则使用单引号安全转义。
     */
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
}
