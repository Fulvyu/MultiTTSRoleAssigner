package com.multitts.assigner.proxy.rules

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 音效包与朗读规则本地仓库（v6.2.0 零内置纯外部按需导入版）：
 *   1. 不在 APK 内置任何音效/规则预设，新装全空，绝不擅自篡改原版 MultiTTS 行为；
 *   2. 支持 5 个独立分项导入与独立清空（音效引擎 MP3 包 / 音效角色 / 音效替换规则 / 日期金额规则 / 多音词规则）；
 *   3. Audios 音效包单文件存于 `filesDir/sound_rules/`，以 `ZipFile` 中央目录毫秒读取 MP3，不拆碎片文件。
 */
class SoundAndRuleRepository(
    private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val baseDir: File by lazy {
        File(context.filesDir, "sound_rules").apply { mkdirs() }
    }

    val engine: SoundAndRuleEngine = SoundAndRuleEngine()

    private val _stats = MutableStateFlow(SoundAndRuleStats())
    val stats: StateFlow<SoundAndRuleStats> = _stats.asStateFlow()

    private val _customRules = MutableStateFlow<List<CustomReadingRule>>(emptyList())
    val customRules: StateFlow<List<CustomReadingRule>> = _customRules.asStateFlow()

    @Volatile
    private var currentSources = SoundAndRuleEngine.RuleSourceBundle()

    @Volatile
    private var activeAudioZipFile: File? = null

    private val zipReadLock = Any()
    private var openedZipFile: ZipFile? = null
    private var zipEntryByBaseName: Map<String, ZipEntry> = emptyMap()

    fun initializeAsync() {
        scope.launch {
            reloadAllInternal()
        }
    }

    suspend fun ensureInitialized() = withContext(Dispatchers.IO) {
        if (!_stats.value.initialized) {
            reloadAllInternal()
        }
    }

    /** 读取指定音效 MP3 原始字节（例如 `audio-04.mp3`） */
    fun readAudioEffectMp3Bytes(mp3FileName: String): ByteArray? {
        if (mp3FileName.isBlank()) return null
        val baseLower = mp3FileName.substringAfterLast('/').lowercase()
        synchronized(zipReadLock) {
            val zf = ensureOpenedAudioZip() ?: return null
            val entry = zipEntryByBaseName[baseLower] ?: return null
            return runCatching {
                zf.getInputStream(entry).use { it.readBytes() }
            }.getOrNull()
        }
    }

    /** 按用户选中的明确槽位导入对应配置包 */
    suspend fun importPackForKind(
        expectedKind: ImportedPackKind,
        fileName: String,
        inputStream: InputStream
    ): ImportPackResult = withContext(Dispatchers.IO) {
        val rawBytes = inputStream.readBytes()
        val yamls = if (fileName.lowercase().endsWith(".zip")) {
            MultiTtsRuleCodec.inspectImportedBytes(fileName, rawBytes).second
        } else {
            val text = rawBytes.toString(StandardCharsets.UTF_8)
            when (expectedKind) {
                ImportedPackKind.AUDIOS_ENGINE -> mapOf("config.yaml" to text)
                ImportedPackKind.AUDIOS_ROLES -> mapOf("roles.yaml" to text)
                else -> mapOf("replaces.yaml" to text)
            }
        }
        savePackBytesAndReload(expectedKind, fileName, rawBytes, yamls)
    }

    /** 自动识别并导入 MultiTTS `.zip` 或 `.yaml`（兼容多选批量导入） */
    suspend fun importZipOrYaml(fileName: String, inputStream: InputStream): ImportPackResult =
        withContext(Dispatchers.IO) {
            val rawBytes = inputStream.readBytes()
            val (kind, yamls) = MultiTtsRuleCodec.inspectImportedBytes(fileName, rawBytes)
            savePackBytesAndReload(kind, fileName, rawBytes, yamls)
        }

    private fun savePackBytesAndReload(
        kind: ImportedPackKind,
        fileName: String,
        rawBytes: ByteArray,
        yamls: Map<String, String>
    ): ImportPackResult {
        return when (kind) {
            ImportedPackKind.AUDIOS_ENGINE -> {
                if (yamls["config.yaml"].isNullOrBlank() && !fileName.lowercase().endsWith(".zip")) {
                    error("未找到 Audios config.yaml")
                }
                val dstZip = File(baseDir, CUSTOM_ENGINE_ZIP)
                val tmpZip = File(baseDir, "$CUSTOM_ENGINE_ZIP.tmp")
                if (fileName.lowercase().endsWith(".zip")) {
                    FileOutputStream(tmpZip).use { it.write(rawBytes) }
                } else {
                    ZipOutputStream(FileOutputStream(tmpZip)).use { zos ->
                        zos.putNextEntry(ZipEntry("config.yaml"))
                        zos.write(rawBytes)
                        zos.closeEntry()
                    }
                }
                if (dstZip.exists()) dstZip.delete()
                tmpZip.renameTo(dstZip)
                closeOpenedZip()
                reloadAllInternal()
                val count = _stats.value.audioAssetsCount
                ImportPackResult(kind, count, "已导入 Audios 音效引擎（共 $count 个音效）")
            }

            ImportedPackKind.AUDIOS_ROLES -> {
                val yaml = yamls["roles.yaml"] ?: error("未在文件内找到 roles.yaml")
                File(baseDir, CUSTOM_ROLES_YAML).writeText(yaml, StandardCharsets.UTF_8)
                reloadAllInternal()
                val count = _stats.value.soundRolesCount
                ImportPackResult(kind, count, "已导入 Audios 音效角色表（$count 条映射）")
            }

            ImportedPackKind.AUDIOS_REPLACES -> {
                val yaml = yamls["replaces.yaml"] ?: error("未在文件内找到 replaces.yaml")
                File(baseDir, CUSTOM_AUDIOS_REPLACES_YAML).writeText(yaml, StandardCharsets.UTF_8)
                reloadAllInternal()
                val count = _stats.value.soundReplaceActiveCount
                ImportPackResult(kind, count, "已导入 Audios 音效替换规则（$count 条生效）")
            }

            ImportedPackKind.READING_DATETIME -> {
                val yaml = yamls["replaces.yaml"] ?: error("未在文件内找到 replaces.yaml")
                File(baseDir, CUSTOM_DATETIME_YAML).writeText(yaml, StandardCharsets.UTF_8)
                reloadAllInternal()
                val count = _stats.value.datetimeActiveCount
                ImportPackResult(kind, count, "已导入日期/时间/金额朗读规则（$count 条主规则）")
            }

            ImportedPackKind.READING_POLYPHONE -> {
                val yaml = yamls["replaces.yaml"] ?: error("未在文件内找到 replaces.yaml")
                File(baseDir, CUSTOM_POLYPHONE_YAML).writeText(yaml, StandardCharsets.UTF_8)
                reloadAllInternal()
                val counts = engine.getCurrentRuleCounts()
                ImportPackResult(
                    kind,
                    counts.polyphoneSafeCount + counts.polyphonePinyinCount,
                    "已导入多音词规则（安全 ${counts.polyphoneSafeCount} 条，屏蔽高危空格 ${counts.polyphoneBlockedSpaceCount} 条）"
                )
            }
        }
    }

    /** 独立清空指定类型的外部配置包 */
    suspend fun clearPack(kind: ImportedPackKind) = withContext(Dispatchers.IO) {
        when (kind) {
            ImportedPackKind.AUDIOS_ENGINE -> {
                closeOpenedZip()
                activeAudioZipFile = null
                File(baseDir, CUSTOM_ENGINE_ZIP).delete()
            }
            ImportedPackKind.AUDIOS_ROLES -> File(baseDir, CUSTOM_ROLES_YAML).delete()
            ImportedPackKind.AUDIOS_REPLACES -> File(baseDir, CUSTOM_AUDIOS_REPLACES_YAML).delete()
            ImportedPackKind.READING_DATETIME -> File(baseDir, CUSTOM_DATETIME_YAML).delete()
            ImportedPackKind.READING_POLYPHONE -> File(baseDir, CUSTOM_POLYPHONE_YAML).delete()
        }
        reloadAllInternal()
    }

    /** 清除全部外部导入的音效与朗读规则包（回到纯空状态） */
    suspend fun clearAllPacks() = withContext(Dispatchers.IO) {
        closeOpenedZip()
        activeAudioZipFile = null
        listOf(
            CUSTOM_ENGINE_ZIP,
            CUSTOM_ROLES_YAML,
            CUSTOM_AUDIOS_REPLACES_YAML,
            CUSTOM_DATETIME_YAML,
            CUSTOM_POLYPHONE_YAML
        ).forEach { File(baseDir, it).delete() }
        reloadAllInternal()
    }

    fun hasAnySoundEffectsReady(): Boolean {
        val st = _stats.value
        return (st.audioAssetsCount > 0 || st.soundRolesCount > 0) && st.soundReplaceActiveCount > 0
    }

    fun hasAnyReadingRulesReady(): Boolean {
        val st = _stats.value
        return st.datetimeActiveCount > 0 ||
            st.polyphoneSafeCount > 0 ||
            st.polyphonePinyinCount > 0 ||
            _customRules.value.any { it.enabled }
    }

    suspend fun addCustomRule(name: String, source: String, target: String, isRegex: Boolean) =
        withContext(Dispatchers.IO) {
            if (source.isEmpty()) return@withContext
            val next = _customRules.value + CustomReadingRule(
                id = "${System.currentTimeMillis()}_${_customRules.value.size}",
                name = name.ifBlank { "$source -> $target" },
                source = source,
                target = target,
                isRegex = isRegex,
                enabled = true
            )
            persistAndApplyCustomRules(next)
        }

    suspend fun toggleCustomRule(id: String) = withContext(Dispatchers.IO) {
        val next = _customRules.value.map { if (it.id == id) it.copy(enabled = !it.enabled) else it }
        persistAndApplyCustomRules(next)
    }

    suspend fun deleteCustomRule(id: String) = withContext(Dispatchers.IO) {
        val next = _customRules.value.filterNot { it.id == id }
        persistAndApplyCustomRules(next)
    }

    private fun persistAndApplyCustomRules(list: List<CustomReadingRule>) {
        File(baseDir, CUSTOM_USER_RULES_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
        _customRules.value = list
        currentSources = currentSources.copy(customRules = list)
        engine.updateCustomRules(list, currentSources)
    }

    @Synchronized
    private fun reloadAllInternal() {
        // 1. 用户导入的 Audios 音效包 .zip
        val customEngineFile = File(baseDir, CUSTOM_ENGINE_ZIP)
        var engineSrcLabel = "未导入"
        val effectiveEngineZip: File? = if (customEngineFile.exists() && customEngineFile.length() > 64L) {
            engineSrcLabel = "已导入"
            customEngineFile
        } else {
            null
        }
        activeAudioZipFile = effectiveEngineZip
        closeOpenedZip()

        val audioAssets = if (effectiveEngineZip != null) {
            runCatching { loadEngineAssetsFromZip(effectiveEngineZip) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        // 2. Audios 配套角色表
        val (rolesYaml, rolesSrc) = loadCustomTextOnly(CUSTOM_ROLES_YAML)
        val soundRoles = if (!rolesYaml.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseSoundRolesYaml(rolesYaml) }.getOrDefault(emptyList())
        } else emptyList()

        // 3. Audios 配套替换规则
        val (audiosRepYaml, audiosRepSrc) = loadCustomTextOnly(CUSTOM_AUDIOS_REPLACES_YAML)
        val audiosReplaces = if (!audiosRepYaml.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseReplacesYaml(audiosRepYaml) }.getOrDefault(emptyList())
        } else emptyList()

        // 4. 时间/日期/金额朗读规则
        val (dtYaml, dtSrc) = loadCustomTextOnly(CUSTOM_DATETIME_YAML)
        val datetimeRules = if (!dtYaml.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseReplacesYaml(dtYaml) }.getOrDefault(emptyList())
        } else emptyList()

        // 5. 多音词替换规则
        val (ppYaml, ppSrc) = loadCustomTextOnly(CUSTOM_POLYPHONE_YAML)
        val polyphoneRules = if (!ppYaml.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseReplacesYaml(ppYaml) }.getOrDefault(emptyList())
        } else emptyList()

        // 6. 用户自定义规则
        val userRules = loadCustomRulesFromDisk()
        _customRules.value = userRules

        currentSources = SoundAndRuleEngine.RuleSourceBundle(
            audiosReplaces = audiosReplaces,
            soundRoles = soundRoles,
            audioAssets = audioAssets,
            datetimeRules = datetimeRules,
            polyphoneRules = polyphoneRules,
            customRules = userRules
        )

        engine.updateAll(
            audiosReplaces = audiosReplaces,
            soundRoles = soundRoles,
            audioAssets = audioAssets,
            datetimeRules = datetimeRules,
            polyphoneRules = polyphoneRules,
            customRules = userRules
        )

        val counts = engine.getCurrentRuleCounts()
        _stats.value = SoundAndRuleStats(
            initialized = true,
            audioAssetsCount = counts.audioAssetsCount,
            enginePackSource = engineSrcLabel,
            soundRolesCount = counts.soundRolesCount,
            soundRolesSource = rolesSrc,
            soundReplaceActiveCount = counts.soundReplaceActiveCount,
            soundReplacesSource = audiosRepSrc,
            datetimeActiveCount = counts.datetimeActiveCount,
            datetimeSource = dtSrc,
            polyphoneSafeCount = counts.polyphoneSafeCount,
            polyphoneBlockedSpaceCount = counts.polyphoneBlockedSpaceCount,
            polyphonePinyinCount = counts.polyphonePinyinCount,
            polyphoneSource = ppSrc
        )
    }

    private fun loadCustomRulesFromDisk(): List<CustomReadingRule> {
        val f = File(baseDir, CUSTOM_USER_RULES_JSON)
        if (!f.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<CustomReadingRule>>(f.readText(StandardCharsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun loadCustomTextOnly(customFile: String): Pair<String?, String> {
        val cf = File(baseDir, customFile)
        if (cf.exists() && cf.length() > 0L) {
            return runCatching { cf.readText(StandardCharsets.UTF_8) }.getOrNull() to "已导入"
        }
        return null to "未导入"
    }

    private fun loadEngineAssetsFromZip(zipFile: File): List<AudioEffectAssetEntry> {
        ZipFile(zipFile).use { zf ->
            var enginesYaml: String? = null
            var configYaml: String? = null
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
                if (base == "engines.yaml") {
                    enginesYaml = zf.getInputStream(e).use { it.bufferedReader(StandardCharsets.UTF_8).readText() }
                } else if (base == "config.yaml") {
                    configYaml = zf.getInputStream(e).use { it.bufferedReader(StandardCharsets.UTF_8).readText() }
                }
            }
            val cfg = configYaml ?: return emptyList()
            return MultiTtsRuleCodec.parseAudiosEngineConfigYaml(enginesYaml, cfg)
        }
    }

    private fun ensureOpenedAudioZip(): ZipFile? {
        openedZipFile?.let { return it }
        val file = activeAudioZipFile ?: return null
        if (!file.exists()) return null
        return runCatching {
            val zf = ZipFile(file)
            val map = HashMap<String, ZipEntry>(1400)
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (!e.isDirectory) {
                    val base = e.name.replace('\\', '/').substringAfterLast('/').lowercase()
                    if (base.endsWith(".mp3") || base.endsWith(".wav") || base.endsWith(".ogg")) {
                        map[base] = e
                    }
                }
            }
            zipEntryByBaseName = map
            openedZipFile = zf
            zf
        }.getOrNull()
    }

    private fun closeOpenedZip() {
        synchronized(zipReadLock) {
            runCatching { openedZipFile?.close() }
            openedZipFile = null
            zipEntryByBaseName = emptyMap()
        }
    }

    companion object {
        private const val CUSTOM_ENGINE_ZIP = "custom_audios_engine.zip"
        private const val CUSTOM_ROLES_YAML = "custom_audios_roles.yaml"
        private const val CUSTOM_AUDIOS_REPLACES_YAML = "custom_audios_replaces.yaml"
        private const val CUSTOM_DATETIME_YAML = "custom_reading_datetime.yaml"
        private const val CUSTOM_POLYPHONE_YAML = "custom_reading_polyphone.yaml"
        private const val CUSTOM_USER_RULES_JSON = "custom_user_rules.json"
    }
}
