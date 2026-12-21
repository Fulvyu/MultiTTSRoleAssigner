package com.multitts.assigner.voicepack

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 统一语音包私有存储与注册表仓库：
 *   - 语音包实体文件统一安装在 `<baseDir>/voice_packs/<packId>/`；
 *   - 元数据原子持久化到 `<baseDir>/installed_voice_packs.json`，零侵入 Room 既有表结构；
 *   - 支持纯 File 构造函数，便于 JVM 单元测试直接验证安装、体积统计与卸载清理。
 */
class InstalledVoicePackStore(
    private val baseDir: File
) {
    constructor(context: Context) : this(context.filesDir)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    val packsRootDir: File = File(baseDir, PACKS_DIR_NAME).apply { mkdirs() }
    private val registryFile: File = File(baseDir, REGISTRY_FILE_NAME)
    private val lock = Any()

    private val _registry = MutableStateFlow(loadInitial())
    val registry: StateFlow<InstalledVoicePackRegistry> = _registry.asStateFlow()

    fun current(): InstalledVoicePackRegistry = _registry.value

    fun allocatePackDir(packId: String): File {
        val safeId = sanitizeId(packId)
        return File(packsRootDir, safeId).apply { mkdirs() }
    }

    fun registerPack(
        pack: InstalledVoicePack,
        styles: Map<String, VoiceStyleMeta> = emptyMap()
    ): InstalledVoicePack {
        synchronized(lock) {
            val dir = File(pack.installDirPath)
            val actualSize = if (dir.exists()) computeDirectoryBytes(dir) else pack.diskSizeBytes
            val finalized = pack.copy(diskSizeBytes = actualSize)
            val cur = _registry.value
            val nextPacks = cur.packs.toMutableMap()
            nextPacks[finalized.packId] = finalized
            val nextStyles = cur.voiceStyles.toMutableMap()
            nextStyles.putAll(styles)
            persistLocked(
                cur.copy(
                    packs = nextPacks,
                    voiceStyles = nextStyles
                )
            )
            return finalized
        }
    }

    fun setPackEnabled(packId: String, enabled: Boolean) {
        synchronized(lock) {
            val cur = _registry.value
            val target = cur.packs[packId] ?: return
            val nextPacks = cur.packs.toMutableMap()
            nextPacks[packId] = target.copy(enabled = enabled)
            persistLocked(cur.copy(packs = nextPacks))
        }
    }

    fun setEngineEnabled(engineCode: String, enabled: Boolean) {
        synchronized(lock) {
            val cur = _registry.value
            var changed = false
            val nextPacks = cur.packs.mapValues { (_, pack) ->
                if (pack.engineCode == engineCode && pack.enabled != enabled) {
                    changed = true
                    pack.copy(enabled = enabled)
                } else {
                    pack
                }
            }
            if (changed) {
                persistLocked(cur.copy(packs = nextPacks))
            }
        }
    }

    fun updateOnlineCredentials(packId: String, credentials: OnlineEngineCredentials) {
        synchronized(lock) {
            val cur = _registry.value
            val target = cur.packs[packId] ?: return
            val nextPacks = cur.packs.toMutableMap()
            nextPacks[packId] = target.copy(onlineCredentials = credentials)
            persistLocked(cur.copy(packs = nextPacks))
        }
    }

    fun updateJsPluginUserVars(packId: String, userVars: Map<String, String>) {
        synchronized(lock) {
            val cur = _registry.value
            val target = cur.packs[packId] ?: return
            val jsSpec = target.jsPluginSpec ?: return
            val nextPacks = cur.packs.toMutableMap()
            nextPacks[packId] = target.copy(jsPluginSpec = jsSpec.copy(userVars = userVars))
            persistLocked(cur.copy(packs = nextPacks))
        }
    }

    fun updateVoiceStyleMeta(voiceId: String, transform: (VoiceStyleMeta) -> VoiceStyleMeta) {
        synchronized(lock) {
            val cur = _registry.value
            val existing = cur.voiceStyles[voiceId] ?: VoiceStyleMeta(voiceId = voiceId)
            val nextStyles = cur.voiceStyles.toMutableMap()
            nextStyles[voiceId] = transform(existing)
            persistLocked(cur.copy(voiceStyles = nextStyles))
        }
    }

    fun deletePack(packId: String): InstalledVoicePack? {
        synchronized(lock) {
            val cur = _registry.value
            val removed = cur.packs[packId] ?: return null
            val dir = File(removed.installDirPath)
            if (dir.exists() && isInsidePacksRoot(dir)) {
                runCatching { dir.deleteRecursively() }
            }
            val nextPacks = cur.packs.toMutableMap().apply { remove(packId) }
            val prefix = "${removed.engineCode}_"
            val stillHasSameEngine = nextPacks.values.any { it.engineCode == removed.engineCode }
            val nextStyles = if (stillHasSameEngine) {
                cur.voiceStyles
            } else {
                cur.voiceStyles.filterKeys { !it.startsWith(prefix) }
            }
            persistLocked(cur.copy(packs = nextPacks, voiceStyles = nextStyles))
            return removed
        }
    }

    fun deletePacksByEngineCode(engineCode: String): List<InstalledVoicePack> {
        val targetIds = _registry.value.packs.values
            .filter { it.engineCode == engineCode }
            .map { it.packId }
        return targetIds.mapNotNull { deletePack(it) }
    }

    fun clearAll() {
        synchronized(lock) {
            runCatching {
                packsRootDir.listFiles()?.forEach { it.deleteRecursively() }
            }
            persistLocked(InstalledVoicePackRegistry())
        }
    }

    fun findPackById(packId: String): InstalledVoicePack? = _registry.value.packs[packId]

    fun findPackByEngineCode(engineCode: String): InstalledVoicePack? {
        if (engineCode.isBlank()) return null
        return _registry.value.packs.values.firstOrNull { it.engineCode == engineCode }
    }

    fun findPackForVoiceId(voiceId: String, engineCodeHint: String = ""): InstalledVoicePack? {
        val code = engineCodeHint.ifBlank { voiceId.substringBefore('_', "") }
        if (code.isNotBlank()) {
            findPackByEngineCode(code)?.let { return it }
        }
        return _registry.value.packs.values.firstOrNull { pack ->
            voiceId.startsWith("${pack.engineCode}_") || voiceId == pack.engineCode
        }
    }

    fun getVoiceStyleMeta(voiceId: String): VoiceStyleMeta? = _registry.value.voiceStyles[voiceId]

    fun listPacksByCategory(category: VoicePackCategory): List<InstalledVoicePack> {
        return _registry.value.packs.values
            .filter { it.category == category }
            .sortedByDescending { it.importedAtMs }
    }

    fun listAllPacks(): List<InstalledVoicePack> {
        return _registry.value.packs.values.sortedByDescending { it.importedAtMs }
    }

    fun totalDiskBytes(): Long = _registry.value.packs.values.sumOf { it.diskSizeBytes }

    private fun isInsidePacksRoot(target: File): Boolean {
        return runCatching {
            val rootPath = packsRootDir.canonicalPath
            val targetPath = target.canonicalPath
            targetPath != rootPath && targetPath.startsWith(rootPath + File.separator)
        }.getOrDefault(false)
    }

    private fun loadInitial(): InstalledVoicePackRegistry {
        if (!registryFile.exists() || registryFile.length() <= 0L) {
            return InstalledVoicePackRegistry()
        }
        return runCatching {
            val raw = registryFile.readText(StandardCharsets.UTF_8)
            json.decodeFromString<InstalledVoicePackRegistry>(raw)
        }.getOrDefault(InstalledVoicePackRegistry())
    }

    private fun persistLocked(next: InstalledVoicePackRegistry) {
        _registry.value = next
        runCatching {
            registryFile.parentFile?.mkdirs()
            val tmp = File(registryFile.parentFile, "${registryFile.name}.tmp")
            tmp.writeText(json.encodeToString(next), StandardCharsets.UTF_8)
            if (registryFile.exists()) registryFile.delete()
            tmp.renameTo(registryFile)
        }
    }

    companion object {
        private const val PACKS_DIR_NAME = "voice_packs"
        private const val REGISTRY_FILE_NAME = "installed_voice_packs.json"

        fun sanitizeId(raw: String): String {
            val clean = raw.replace(Regex("""[^a-zA-Z0-9_\-]"""), "_")
                .trim('_')
                .take(48)
            return clean.ifBlank { "pack_${System.currentTimeMillis()}" }
        }

        fun computeDirectoryBytes(dir: File): Long {
            if (!dir.exists()) return 0L
            if (dir.isFile) return dir.length()
            var total = 0L
            dir.walkTopDown().forEach { f ->
                if (f.isFile) total += f.length()
            }
            return total
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
