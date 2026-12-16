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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 音效包与朗读规则本地仓库：
 *   1. 开箱即用加载内置 `assets/presets/` 下的 5 个 MultiTTS 配置包（含 31.2MB MP3 音效库）；
 *   2. 将内置 `audios_engine_pack.zip` 单文件拷贝至 `filesDir/sound_rules/`，以 `ZipFile` 中央目录毫秒读取 1,239 个 MP3（绝不拆成上千个碎片文件）；
 *   3. 支持用户在 App 内导入新版 `.zip`/`.yaml` 热覆盖任意一类配置，并支持一键恢复内置默认。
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

    /** 导入并覆盖指定 MultiTTS `.zip` 或 `.yaml`（自动识别属于 5 类中的哪一类） */
    suspend fun importZipOrYaml(fileName: String, inputStream: InputStream): ImportPackResult =
        withContext(Dispatchers.IO) {
            val rawBytes = inputStream.readBytes()
            val (kind, yamls) = MultiTtsRuleCodec.inspectImportedBytes(fileName, rawBytes)

            when (kind) {
                ImportedPackKind.AUDIOS_ENGINE -> {
                    val dstZip = File(baseDir, CUSTOM_ENGINE_ZIP)
                    val tmpZip = File(baseDir, "$CUSTOM_ENGINE_ZIP.tmp")
                    if (fileName.lowercase().endsWith(".zip")) {
                        FileOutputStream(tmpZip).use { it.write(rawBytes) }
                    } else {
                        // 仅导入 config.yaml 时的元数据兼容包裹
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
                    ImportPackResult(kind, count, "已更新 Audios 音效引擎（共 $count 个音效）")
                }

                ImportedPackKind.AUDIOS_ROLES -> {
                    val yaml = yamls["roles.yaml"] ?: error("缺少 roles.yaml")
                    File(baseDir, CUSTOM_ROLES_YAML).writeText(yaml, StandardCharsets.UTF_8)
                    reloadAllInternal()
                    val count = _stats.value.soundRolesCount
                    ImportPackResult(kind, count, "已更新 Audios 音效角色表（$count 条映射）")
                }

                ImportedPackKind.AUDIOS_REPLACES -> {
                    val yaml = yamls["replaces.yaml"] ?: error("缺少 replaces.yaml")
                    File(baseDir, CUSTOM_AUDIOS_REPLACES_YAML).writeText(yaml, StandardCharsets.UTF_8)
                    reloadAllInternal()
                    val count = _stats.value.soundReplaceActiveCount
                    ImportPackResult(kind, count, "已更新 Audios 替换规则（$count 条生效）")
                }

                ImportedPackKind.READING_DATETIME -> {
                    val yaml = yamls["replaces.yaml"] ?: error("缺少 replaces.yaml")
                    File(baseDir, CUSTOM_DATETIME_YAML).writeText(yaml, StandardCharsets.UTF_8)
                    reloadAllInternal()
                    val count = _stats.value.datetimeActiveCount
                    ImportPackResult(kind, count, "已更新日期/时间/金额朗读规则（$count 条主规则）")
                }

                ImportedPackKind.READING_POLYPHONE -> {
                    val yaml = yamls["replaces.yaml"] ?: error("缺少 replaces.yaml")
                    File(baseDir, CUSTOM_POLYPHONE_YAML).writeText(yaml, StandardCharsets.UTF_8)
                    reloadAllInternal()
                    val counts = engine.getCurrentRuleCounts()
                    ImportPackResult(
                        kind,
                        counts.polyphoneSafeCount + counts.polyphonePinyinCount,
                        "已更新多音词规则（安全 ${counts.polyphoneSafeCount} 条，自动屏蔽高危空格 ${counts.polyphoneBlockedSpaceCount} 条）"
                    )
                }
            }
        }

    /** 清除全部用户覆盖包，恢复为内置预设 */
    suspend fun resetAllToBuiltinPresets() = withContext(Dispatchers.IO) {
        closeOpenedZip()
        listOf(
            CUSTOM_ENGINE_ZIP,
            CUSTOM_ROLES_YAML,
            CUSTOM_AUDIOS_REPLACES_YAML,
            CUSTOM_DATETIME_YAML,
            CUSTOM_POLYPHONE_YAML
        ).forEach { File(baseDir, it).delete() }
        reloadAllInternal()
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
        // 1. 准备 Audios 音效包 .zip（用户覆盖优先，否则从 assets/presets 同步本地副本以便 ZipFile 随机读 MP3）
        val customEngineFile = File(baseDir, CUSTOM_ENGINE_ZIP)
        val builtinEngineFile = File(baseDir, BUILTIN_ENGINE_ZIP)
        var engineSrcLabel = "未内置"
        val effectiveEngineZip: File? = when {
            customEngineFile.exists() && customEngineFile.length() > 128L -> {
                engineSrcLabel = "已导入自定义"
                customEngineFile
            }
            copyAssetPresetIfNeeded(ASSET_ENGINE_ZIP, builtinEngineFile) -> {
                engineSrcLabel = "内置预设"
                builtinEngineFile
            }
            else -> null
        }
        activeAudioZipFile = effectiveEngineZip
        closeOpenedZip()

        val audioAssets = if (effectiveEngineZip != null) {
            runCatching { loadEngineAssetsFromZip(effectiveEngineZip) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        // 2. Audios 配套角色表
        val (rolesYaml, rolesSrc) = loadTextWithFallback(
            customFile = CUSTOM_ROLES_YAML,
            assetZip = ASSET_ROLES_ZIP,
            innerYamlName = "roles.yaml"
        )
        val soundRoles = if (!rolesYaml.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseSoundRolesYaml(rolesYaml) }.getOrDefault(emptyList())
        } else emptyList()

        // 3. Audios 配套替换规则
        val (audiosRepYaml, audiosRepSrc) = loadTextWithFallback(
            customFile = CUSTOM_AUDIOS_REPLACES_YAML,
            assetZip = ASSET_AUDIOS_REPLACES_ZIP,
            innerYamlName = "replaces.yaml"
        )
        val audiosReplaces = if (!audiosRepYaml.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseReplacesYaml(audiosRepYaml) }.getOrDefault(emptyList())
        } else emptyList()

        // 4. 时间/日期/金额朗读规则
        val (dtYaml, dtSrc) = loadTextWithFallback(
            customFile = CUSTOM_DATETIME_YAML,
            assetZip = ASSET_DATETIME_ZIP,
            innerYamlName = "replaces.yaml"
        )
        val datetimeRules = if (!dtYaml.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseReplacesYaml(dtYaml) }.getOrDefault(emptyList())
        } else emptyList()

        // 5. 多音词替换规则
        val (ppYaml, ppSrc) = loadTextWithFallback(
            customFile = CUSTOM_POLYPHONE_YAML,
            assetZip = ASSET_POLYPHONE_ZIP,
            innerYamlName = "replaces.yaml"
        )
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

    private fun loadTextWithFallback(
        customFile: String,
        assetZip: String,
        innerYamlName: String
    ): Pair<String?, String> {
        val cf = File(baseDir, customFile)
        if (cf.exists() && cf.length() > 0L) {
            return runCatching { cf.readText(StandardCharsets.UTF_8) }.getOrNull() to "已导入自定义"
        }
        val text = runCatching {
            context.assets.open(assetZip).use { stream ->
                MultiTtsRuleCodec.readSingleYamlFromStream("$assetZip.zip", stream, innerYamlName)
            }
        }.getOrNull()
        return text to if (text != null) "内置预设" else "未加载"
    }

    private fun copyAssetPresetIfNeeded(assetPath: String, targetFile: File): Boolean {
        val assetLen = runCatching {
            context.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)
        if (targetFile.exists() && targetFile.length() > 1024L && (assetLen <= 0L || targetFile.length() == assetLen)) {
            return true
        }
        return runCatching {
            val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
            context.assets.open(assetPath).use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, bufferSize = 32768)
                }
            }
            if (targetFile.exists()) targetFile.delete()
            tmp.renameTo(targetFile)
        }.getOrDefault(targetFile.exists() && targetFile.length() > 1024L)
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
        private const val ASSET_ENGINE_ZIP = "presets/audios_engine_pack.zip"
        private const val ASSET_ROLES_ZIP = "presets/audios_roles.zip"
        private const val ASSET_AUDIOS_REPLACES_ZIP = "presets/audios_replaces.zip"
        private const val ASSET_DATETIME_ZIP = "presets/reading_datetime.zip"
        private const val ASSET_POLYPHONE_ZIP = "presets/reading_polyphone.zip"

        private const val BUILTIN_ENGINE_ZIP = "builtin_audios_engine.zip"
        private const val CUSTOM_ENGINE_ZIP = "custom_audios_engine.zip"
        private const val CUSTOM_ROLES_YAML = "custom_audios_roles.yaml"
        private const val CUSTOM_AUDIOS_REPLACES_YAML = "custom_audios_replaces.yaml"
        private const val CUSTOM_DATETIME_YAML = "custom_reading_datetime.yaml"
        private const val CUSTOM_POLYPHONE_YAML = "custom_reading_polyphone.yaml"
        private const val CUSTOM_USER_RULES_JSON = "custom_user_rules.json"
    }
}
