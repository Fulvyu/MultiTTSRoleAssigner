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
    private val customSfxDir: File by lazy {
        File(baseDir, "custom_sfx").apply { mkdirs() }
    }

    val engine: SoundAndRuleEngine = SoundAndRuleEngine()

    private val _stats = MutableStateFlow(SoundAndRuleStats())
    val stats: StateFlow<SoundAndRuleStats> = _stats.asStateFlow()

    private val _customRules = MutableStateFlow<List<CustomReadingRule>>(emptyList())
    val customRules: StateFlow<List<CustomReadingRule>> = _customRules.asStateFlow()

    private val _readingRules = MutableStateFlow<List<EditableReadingRule>>(emptyList())
    val readingRules: StateFlow<List<EditableReadingRule>> = _readingRules.asStateFlow()

    private val _soundTriggerRules = MutableStateFlow<List<EditableSoundTriggerRule>>(emptyList())
    val soundTriggerRules: StateFlow<List<EditableSoundTriggerRule>> = _soundTriggerRules.asStateFlow()

    private val _userSoundEffects = MutableStateFlow<List<UserSoundEffectItem>>(emptyList())
    val userSoundEffects: StateFlow<List<UserSoundEffectItem>> = _userSoundEffects.asStateFlow()

    private val _packAudioAssets = MutableStateFlow<List<AudioEffectAssetEntry>>(emptyList())
    val packAudioAssets: StateFlow<List<AudioEffectAssetEntry>> = _packAudioAssets.asStateFlow()

    /** 检测到疑似被旧版误归类到「音效触发规则」里的非音效文本替换规则条数（供朗读规则页一键自救迁回或清空） */
    private val _misplacedReadingRuleCount = MutableStateFlow(0)
    val misplacedReadingRuleCount: StateFlow<Int> = _misplacedReadingRuleCount.asStateFlow()

    private val rulesVersionCounter = java.util.concurrent.atomic.AtomicLong(1L)

    fun currentRulesVersion(): Long = rulesVersionCounter.get()

    fun currentCustomRules(): List<CustomReadingRule> = _customRules.value

    /** 从全量 JSON 备份合并恢复用户手动新增的自定义朗读规则（不覆盖外部导入的大体量多音词/日期包） */
    suspend fun mergeCustomRulesFromBackup(rules: List<CustomReadingRule>): Int = withContext(Dispatchers.IO) {
        if (rules.isEmpty()) return@withContext 0
        ensureInitialized()
        val existing = _customRules.value.toMutableList()
        val existingKeys = existing.mapTo(HashSet()) { "${it.source}::${it.target}::${it.isRegex}" }
        var added = 0
        for (r in rules) {
            if (r.source.isEmpty()) continue
            val k = "${r.source}::${r.target}::${r.isRegex}"
            if (k !in existingKeys) {
                existing.add(r)
                existingKeys.add(k)
                added++
            }
        }
        if (added > 0) {
            persistAndApplyCustomRules(existing)
        }
        added
    }

    @Volatile
    private var rawAudiosReplaces: List<ReplaceRuleItem> = emptyList()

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

    /** 读取指定音效音频原始字节（优先自由音效库独立文件，其次 Audios 压缩包） */
    fun readAudioEffectMp3Bytes(mp3FileName: String): ByteArray? {
        if (mp3FileName.isBlank()) return null
        val baseName = mp3FileName.replace('\\', '/').substringAfterLast('/').trim()
        if (baseName.isEmpty() || baseName.contains("..")) return null
        val directFile = File(customSfxDir, baseName)
        val dirCanonical = runCatching { customSfxDir.canonicalPath }.getOrNull() ?: return null
        val fileCanonical = runCatching { directFile.canonicalPath }.getOrNull() ?: return null
        if (!fileCanonical.startsWith(dirCanonical + File.separator)) return null
        if (directFile.exists() && directFile.isFile) {
            return runCatching { directFile.readBytes() }.getOrNull()
        }
        val baseLower = baseName.lowercase()
        synchronized(zipReadLock) {
            val zf = ensureOpenedAudioZip() ?: return null
            val entry = zipEntryByBaseName[baseLower] ?: return null
            return runCatching {
                zf.getInputStream(entry).use { it.readBytes() }
            }.getOrNull()
        }
    }

    /** 自由导入单个音效音频文件（mp3/wav/ogg/m4a），无需任何固定坑位 */
    suspend fun importSingleSoundEffect(
        originalFileName: String,
        inputStream: InputStream,
        triggerKeywords: String = ""
    ): UserSoundEffectItem = withContext(Dispatchers.IO) {
        val rawBytes = readBytesLimited(inputStream, MAX_SINGLE_AUDIO_BYTES)
        if (rawBytes.isEmpty()) error("音频文件为空")
        val cleanBase = originalFileName.substringAfterLast('/').substringAfterLast('\\').trim()
        val ext = cleanBase.substringAfterLast('.', "mp3").lowercase()
        val stem = cleanBase.substringBeforeLast('.').ifBlank { "音效_${System.currentTimeMillis() % 10000}" }
        val id = "sfx_${System.currentTimeMillis()}_${_userSoundEffects.value.size}"
        val storedName = "${id}.${ext}"
        File(customSfxDir, storedName).writeBytes(rawBytes)
        val item = UserSoundEffectItem(
            id = id,
            displayName = stem,
            fileName = storedName,
            triggerKeywords = triggerKeywords.ifBlank { stem },
            enabled = true,
            addedAtMs = System.currentTimeMillis()
        )
        val next = listOf(item) + _userSoundEffects.value
        persistUserSoundEffects(next)
        reloadAllInternal()
        item
    }

    suspend fun updateUserSoundEffect(
        id: String,
        displayName: String,
        triggerKeywords: String,
        enabled: Boolean
    ) = withContext(Dispatchers.IO) {
        val next = _userSoundEffects.value.map { item ->
            if (item.id == id) {
                item.copy(
                    displayName = displayName.trim().ifBlank { item.displayName },
                    triggerKeywords = triggerKeywords.trim(),
                    enabled = enabled
                )
            } else {
                item
            }
        }
        persistUserSoundEffects(next)
        reloadAllInternal()
    }

    suspend fun deleteUserSoundEffect(id: String) = withContext(Dispatchers.IO) {
        val target = _userSoundEffects.value.firstOrNull { it.id == id }
        if (target != null) {
            runCatching { File(customSfxDir, target.fileName).delete() }
        }
        val next = _userSoundEffects.value.filterNot { it.id == id }
        persistUserSoundEffects(next)
        reloadAllInternal()
    }

    suspend fun clearImportedSoundPack() = withContext(Dispatchers.IO) {
        closeOpenedZip()
        activeAudioZipFile = null
        listOf(CUSTOM_ENGINE_ZIP, CUSTOM_ROLES_YAML, CUSTOM_AUDIOS_REPLACES_YAML, CUSTOM_AUDIOS_REPLACES_JSON)
            .forEach { File(baseDir, it).delete() }
        reloadAllInternal()
    }

    private fun persistUserSoundEffects(list: List<UserSoundEffectItem>) {
        File(baseDir, CUSTOM_SFX_INDEX_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
        _userSoundEffects.value = list
    }

    private fun loadUserSoundEffectsFromDisk(): List<UserSoundEffectItem> {
        val f = File(baseDir, CUSTOM_SFX_INDEX_JSON)
        if (!f.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<UserSoundEffectItem>>(f.readText(StandardCharsets.UTF_8))
                .filter { File(customSfxDir, it.fileName).exists() }
        }.getOrDefault(emptyList())
    }

    /** 按用户选中的明确槽位导入对应配置包 */
    suspend fun importPackForKind(
        expectedKind: ImportedPackKind,
        fileName: String,
        inputStream: InputStream
    ): ImportPackResult = withContext(Dispatchers.IO) {
        val rawBytes = readBytesLimited(inputStream, MAX_PACK_IMPORT_BYTES)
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

    /**
     * 专供「朗读修正与多音词规则」页导入使用：
     * 强制只归类到日期/金额或多音词规则，绝不会因注释或个别字段出现“音效)”而误归进音效触发规则。
     */
    suspend fun importReadingRulesZipOrYaml(fileName: String, inputStream: InputStream): ImportPackResult =
        withContext(Dispatchers.IO) {
            val rawBytes = readBytesLimited(inputStream, MAX_PACK_IMPORT_BYTES)
            val yaml = MultiTtsRuleCodec.extractReadingReplacesYaml(fileName, rawBytes)
            val parsed = MultiTtsRuleCodec.parseReplacesYaml(yaml)
            if (parsed.isEmpty()) {
                throw IllegalArgumentException("未在「$fileName」中解析出有效的替换规则条目，请确认文件格式为 MultiTTS replaces.yaml 或包含该文件的 .zip")
            }
            val kind = if (yaml.contains("朗读修正（主规则") || yaml.contains("人民币金额")) {
                ImportedPackKind.READING_DATETIME
            } else {
                ImportedPackKind.READING_POLYPHONE
            }
            savePackBytesAndReload(kind, fileName, rawBytes, mapOf("replaces.yaml" to yaml))
        }

    /** 将误归类到「音效触发规则」里的非音效文本替换规则一键迁回多音词规则库 */
    suspend fun migrateMisplacedSoundTriggerRulesToPolyphone(): Pair<Int, Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val (soundOnly, misplaced) = partitionAudiosReplaces(rawAudiosReplaces)
        if (misplaced.isEmpty()) return@withContext (0 to false)

        val mergedPolyphone = currentSources.polyphoneRules.toMutableList()
        val existingKeys = mergedPolyphone.mapTo(HashSet()) { "${it.source}::${it.target}::${it.regex}" }
        var movedCount = 0
        for (item in misplaced) {
            val key = "${item.source}::${item.target}::${item.regex}"
            if (key !in existingKeys) {
                mergedPolyphone.add(item)
                existingKeys.add(key)
                movedCount++
            }
        }
        File(baseDir, CUSTOM_POLYPHONE_JSON).writeText(json.encodeToString(mergedPolyphone), StandardCharsets.UTF_8)

        if (soundOnly.isEmpty()) {
            File(baseDir, CUSTOM_AUDIOS_REPLACES_YAML).delete()
            File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).delete()
        } else {
            File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).writeText(json.encodeToString(soundOnly), StandardCharsets.UTF_8)
        }
        reloadAllInternal()
        val hasRealSoundLeft = _stats.value.audioAssetsCount > 0 ||
            _userSoundEffects.value.isNotEmpty() ||
            soundOnly.isNotEmpty()
        movedCount.coerceAtLeast(misplaced.size) to !hasRealSoundLeft
    }

    /** 仅清空误归类到「音效触发规则」里的非音效文本替换规则（保留真实音效规则） */
    suspend fun clearMisplacedSoundTriggerRules(): Pair<Int, Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val (soundOnly, misplaced) = partitionAudiosReplaces(rawAudiosReplaces)
        if (misplaced.isEmpty()) return@withContext (0 to false)

        if (soundOnly.isEmpty()) {
            File(baseDir, CUSTOM_AUDIOS_REPLACES_YAML).delete()
            File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).delete()
        } else {
            File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).writeText(json.encodeToString(soundOnly), StandardCharsets.UTF_8)
        }
        reloadAllInternal()
        val hasRealSoundLeft = _stats.value.audioAssetsCount > 0 ||
            _userSoundEffects.value.isNotEmpty() ||
            soundOnly.isNotEmpty()
        misplaced.size to !hasRealSoundLeft
    }

    private fun partitionAudiosReplaces(
        list: List<ReplaceRuleItem>
    ): Pair<List<ReplaceRuleItem>, List<ReplaceRuleItem>> {
        if (list.isEmpty()) return emptyList<ReplaceRuleItem>() to emptyList()
        val soundOnly = ArrayList<ReplaceRuleItem>()
        val misplaced = ArrayList<ReplaceRuleItem>()
        for (item in list) {
            val isComment = item.source.trim().isEmpty() ||
                item.source.trim() == "// 注释" ||
                item.source.contains("₱₱₱₱₱") ||
                item.source.startsWith("⚠️ 写在开头") ||
                item.source.contains("这条正则并无任何作用") ||
                item.target.contains("看什么看，我只是个分类开头")
            if (isComment) continue
            if (MultiTtsRuleCodec.isLikelyAudiosSoundReplaceRule(item)) {
                soundOnly.add(item)
            } else {
                misplaced.add(item)
            }
        }
        return soundOnly to misplaced
    }

    /** 自动识别并导入 MultiTTS `.zip` 或 `.yaml`（兼容多选批量导入） */
    suspend fun importZipOrYaml(fileName: String, inputStream: InputStream): ImportPackResult =
        withContext(Dispatchers.IO) {
            val rawBytes = readBytesLimited(inputStream, MAX_PACK_IMPORT_BYTES)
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
                File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).delete()
                reloadAllInternal()
                val count = _stats.value.soundReplaceActiveCount
                ImportPackResult(kind, count, "已导入音效触发规则（$count 条生效）")
            }

            ImportedPackKind.READING_DATETIME -> {
                val yaml = yamls["replaces.yaml"] ?: error("未在文件内找到 replaces.yaml")
                val parsed = MultiTtsRuleCodec.parseReplacesYaml(yaml)
                if (parsed.isEmpty()) error("未解析出有效的日期/金额替换规则，请检查文件格式")
                File(baseDir, CUSTOM_DATETIME_YAML).writeText(yaml, StandardCharsets.UTF_8)
                File(baseDir, CUSTOM_DATETIME_JSON).delete()
                reloadAllInternal()
                val activeCount = _stats.value.datetimeActiveCount
                val totalCount = currentSources.datetimeRules.size
                ImportPackResult(kind, totalCount, "已导入日期/时间/金额朗读规则（共 $totalCount 条，已启用 $activeCount 条）")
            }

            ImportedPackKind.READING_POLYPHONE -> {
                val yaml = yamls["replaces.yaml"] ?: error("未在文件内找到 replaces.yaml")
                val parsed = MultiTtsRuleCodec.parseReplacesYaml(yaml)
                if (parsed.isEmpty()) error("未解析出有效的多音词替换规则，请检查文件格式")
                File(baseDir, CUSTOM_POLYPHONE_YAML).writeText(yaml, StandardCharsets.UTF_8)
                File(baseDir, CUSTOM_POLYPHONE_JSON).delete()
                reloadAllInternal()
                val counts = engine.getCurrentRuleCounts()
                val totalCount = currentSources.polyphoneRules.size
                ImportPackResult(
                    kind,
                    totalCount,
                    "已导入多音词规则共 $totalCount 条（安全生效 ${counts.polyphoneSafeCount} 条，拦截高危空格 ${counts.polyphoneBlockedSpaceCount} 条）"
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
            ImportedPackKind.AUDIOS_REPLACES -> {
                File(baseDir, CUSTOM_AUDIOS_REPLACES_YAML).delete()
                File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).delete()
            }
            ImportedPackKind.READING_DATETIME -> {
                File(baseDir, CUSTOM_DATETIME_YAML).delete()
                File(baseDir, CUSTOM_DATETIME_JSON).delete()
            }
            ImportedPackKind.READING_POLYPHONE -> {
                File(baseDir, CUSTOM_POLYPHONE_YAML).delete()
                File(baseDir, CUSTOM_POLYPHONE_JSON).delete()
            }
        }
        reloadAllInternal()
    }

    /** 清除全部朗读修正与多音词规则（不影响本地音效库） */
    suspend fun clearAllReadingRules() = withContext(Dispatchers.IO) {
        listOf(
            CUSTOM_DATETIME_YAML,
            CUSTOM_DATETIME_JSON,
            CUSTOM_POLYPHONE_YAML,
            CUSTOM_POLYPHONE_JSON,
            CUSTOM_USER_RULES_JSON
        ).forEach { File(baseDir, it).delete() }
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
            CUSTOM_AUDIOS_REPLACES_JSON,
            CUSTOM_DATETIME_YAML,
            CUSTOM_DATETIME_JSON,
            CUSTOM_POLYPHONE_YAML,
            CUSTOM_POLYPHONE_JSON
        ).forEach { File(baseDir, it).delete() }
        reloadAllInternal()
    }

    suspend fun toggleReadingRule(rule: EditableReadingRule) = withContext(Dispatchers.IO) {
        updateReadingRule(
            rule = rule,
            name = rule.name,
            group = rule.group,
            source = rule.source,
            target = rule.target,
            isRegex = rule.isRegex,
            activate = !rule.activate
        )
    }

    /**
     * 批量开启或关闭当前筛选视图中的朗读修正 / 多音词 / 自定义规则（按桶一次性落盘与重载）。
     * @return 实际发生状态变更的规则条数
     */
    suspend fun batchSetReadingRulesActive(
        rules: List<EditableReadingRule>,
        activate: Boolean
    ): Int = withContext(Dispatchers.IO) {
        if (rules.isEmpty()) return@withContext 0
        val toChange = rules.filter { it.activate != activate }
        if (toChange.isEmpty()) return@withContext 0

        val byBucket = toChange.groupBy { it.bucket }
        var changedCount = 0
        var needFullReload = false

        byBucket[ReadingRuleBucket.CUSTOM]?.let { customTargets ->
            val targetIds = customTargets.map { it.id.removePrefix("custom_") }.toSet()
            val next = _customRules.value.map { item ->
                if (item.id in targetIds && item.enabled != activate) {
                    changedCount++
                    item.copy(enabled = activate)
                } else {
                    item
                }
            }
            persistAndApplyCustomRules(next)
        }

        byBucket[ReadingRuleBucket.DATETIME]?.let { dtTargets ->
            val idxSet = dtTargets.map { it.indexInBucket }.toSet()
            val list = currentSources.datetimeRules.toMutableList()
            var dirty = false
            for (idx in idxSet) {
                if (idx in list.indices && list[idx].activate != activate) {
                    list[idx] = list[idx].copy(activate = activate)
                    changedCount++
                    dirty = true
                }
            }
            if (dirty) {
                File(baseDir, CUSTOM_DATETIME_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
                needFullReload = true
            }
        }

        byBucket[ReadingRuleBucket.POLYPHONE]?.let { polyTargets ->
            val idxSet = polyTargets.map { it.indexInBucket }.toSet()
            val list = currentSources.polyphoneRules.toMutableList()
            var dirty = false
            for (idx in idxSet) {
                if (idx in list.indices && list[idx].activate != activate) {
                    list[idx] = list[idx].copy(activate = activate)
                    changedCount++
                    dirty = true
                }
            }
            if (dirty) {
                File(baseDir, CUSTOM_POLYPHONE_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
                needFullReload = true
            }
        }

        if (needFullReload) {
            reloadAllInternal()
        } else {
            rebuildReadingRulesSnapshot()
        }
        changedCount
    }

    suspend fun updateReadingRule(
        rule: EditableReadingRule,
        name: String,
        group: String,
        source: String,
        target: String,
        isRegex: Boolean,
        activate: Boolean
    ) = withContext(Dispatchers.IO) {
        when (rule.bucket) {
            ReadingRuleBucket.CUSTOM -> {
                val rawId = rule.id.removePrefix("custom_")
                val next = _customRules.value.map { item ->
                    if (item.id == rawId) {
                        item.copy(
                            name = name.trim().ifBlank { "$source -> $target" },
                            source = source,
                            target = target,
                            isRegex = isRegex,
                            enabled = activate
                        )
                    } else item
                }
                persistAndApplyCustomRules(next)
                rebuildReadingRulesSnapshot()
            }

            ReadingRuleBucket.DATETIME -> {
                val list = currentSources.datetimeRules.toMutableList()
                val idx = rule.indexInBucket
                if (idx in list.indices) {
                    list[idx] = list[idx].copy(
                        name = name.trim().ifBlank { list[idx].name },
                        group = group.trim().ifBlank { list[idx].group },
                        source = source,
                        target = target,
                        regex = isRegex,
                        activate = activate
                    )
                    File(baseDir, CUSTOM_DATETIME_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
                    reloadAllInternal()
                }
            }

            ReadingRuleBucket.POLYPHONE -> {
                val list = currentSources.polyphoneRules.toMutableList()
                val idx = rule.indexInBucket
                if (idx in list.indices) {
                    list[idx] = list[idx].copy(
                        name = name.trim().ifBlank { list[idx].name },
                        group = group.trim().ifBlank { list[idx].group },
                        source = source,
                        target = target,
                        regex = isRegex,
                        activate = activate
                    )
                    File(baseDir, CUSTOM_POLYPHONE_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
                    reloadAllInternal()
                }
            }
        }
    }

    suspend fun deleteReadingRule(rule: EditableReadingRule) = withContext(Dispatchers.IO) {
        when (rule.bucket) {
            ReadingRuleBucket.CUSTOM -> {
                val rawId = rule.id.removePrefix("custom_")
                val next = _customRules.value.filterNot { it.id == rawId }
                persistAndApplyCustomRules(next)
                rebuildReadingRulesSnapshot()
            }

            ReadingRuleBucket.DATETIME -> {
                val list = currentSources.datetimeRules.toMutableList()
                val idx = rule.indexInBucket
                if (idx in list.indices) {
                    list.removeAt(idx)
                    File(baseDir, CUSTOM_DATETIME_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
                    reloadAllInternal()
                }
            }

            ReadingRuleBucket.POLYPHONE -> {
                val list = currentSources.polyphoneRules.toMutableList()
                val idx = rule.indexInBucket
                if (idx in list.indices) {
                    list.removeAt(idx)
                    File(baseDir, CUSTOM_POLYPHONE_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
                    reloadAllInternal()
                }
            }
        }
    }

    suspend fun addSoundTriggerRule(
        name: String,
        group: String,
        source: String,
        target: String,
        isRegex: Boolean
    ) = withContext(Dispatchers.IO) {
        if (source.isEmpty()) return@withContext
        val list = rawAudiosReplaces.toMutableList()
        list.add(
            0,
            ReplaceRuleItem(
                name = name.trim().ifBlank { "$source -> $target" },
                group = group.trim().ifBlank { "自定义触发" },
                regex = isRegex,
                source = source,
                target = target,
                activate = true
            )
        )
        File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
        reloadAllInternal()
    }

    suspend fun toggleSoundTriggerRule(rule: EditableSoundTriggerRule) = withContext(Dispatchers.IO) {
        updateSoundTriggerRule(
            rule = rule,
            name = rule.name,
            group = rule.group,
            source = rule.source,
            target = rule.target,
            isRegex = rule.isRegex,
            activate = !rule.activate
        )
    }

    suspend fun updateSoundTriggerRule(
        rule: EditableSoundTriggerRule,
        name: String,
        group: String,
        source: String,
        target: String,
        isRegex: Boolean,
        activate: Boolean
    ) = withContext(Dispatchers.IO) {
        val list = rawAudiosReplaces.toMutableList()
        val idx = rule.index
        if (idx in list.indices) {
            list[idx] = list[idx].copy(
                name = name.trim().ifBlank { list[idx].name },
                group = group.trim().ifBlank { list[idx].group },
                source = source,
                target = target,
                regex = isRegex,
                activate = activate
            )
            File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
            reloadAllInternal()
        }
    }

    suspend fun deleteSoundTriggerRule(rule: EditableSoundTriggerRule) = withContext(Dispatchers.IO) {
        val list = rawAudiosReplaces.toMutableList()
        val idx = rule.index
        if (idx in list.indices) {
            list.removeAt(idx)
            File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).writeText(json.encodeToString(list), StandardCharsets.UTF_8)
            reloadAllInternal()
        }
    }

    suspend fun clearSoundTriggerRules() = withContext(Dispatchers.IO) {
        File(baseDir, CUSTOM_AUDIOS_REPLACES_YAML).delete()
        File(baseDir, CUSTOM_AUDIOS_REPLACES_JSON).delete()
        reloadAllInternal()
    }

    fun hasAnySoundEffectsReady(): Boolean {
        val st = _stats.value
        return st.audioAssetsCount > 0 || (st.soundRolesCount > 0 && st.soundReplaceActiveCount > 0)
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
        rebuildReadingRulesSnapshot()
        rulesVersionCounter.incrementAndGet()
    }

    private fun rebuildReadingRulesSnapshot() {
        val out = ArrayList<EditableReadingRule>(
            currentSources.datetimeRules.size + currentSources.polyphoneRules.size + currentSources.customRules.size
        )
        currentSources.customRules.forEachIndexed { idx, r ->
            out.add(
                EditableReadingRule(
                    id = "custom_${r.id}",
                    bucket = ReadingRuleBucket.CUSTOM,
                    indexInBucket = idx,
                    name = r.name,
                    group = "自定义",
                    source = r.source,
                    target = r.target,
                    isRegex = r.isRegex,
                    activate = r.enabled
                )
            )
        }
        currentSources.datetimeRules.forEachIndexed { idx, r ->
            out.add(
                EditableReadingRule(
                    id = "dt_$idx",
                    bucket = ReadingRuleBucket.DATETIME,
                    indexInBucket = idx,
                    name = r.name.ifBlank { "${r.source} -> ${r.target}" },
                    group = r.group.ifBlank { "日期/金额" },
                    source = r.source,
                    target = r.target,
                    isRegex = r.regex,
                    activate = r.activate
                )
            )
        }
        currentSources.polyphoneRules.forEachIndexed { idx, r ->
            out.add(
                EditableReadingRule(
                    id = "pp_$idx",
                    bucket = ReadingRuleBucket.POLYPHONE,
                    indexInBucket = idx,
                    name = r.name.ifBlank { "${r.source} -> ${r.target}" },
                    group = r.group.ifBlank { "多音词" },
                    source = r.source,
                    target = r.target,
                    isRegex = r.regex,
                    activate = r.activate
                )
            )
        }
        _readingRules.value = out
    }

    private fun loadReplaceRulesWithJsonOverride(jsonFileName: String, yamlFileName: String): Pair<List<ReplaceRuleItem>, String> {
        val jf = File(baseDir, jsonFileName)
        if (jf.exists() && jf.length() > 0L) {
            val parsed = runCatching {
                json.decodeFromString<List<ReplaceRuleItem>>(jf.readText(StandardCharsets.UTF_8))
            }.getOrNull()
            if (parsed != null) {
                return parsed to if (parsed.isNotEmpty()) "已导入" else "未导入"
            }
        }
        val (yamlText, src) = loadCustomTextOnly(yamlFileName)
        val parsed = if (!yamlText.isNullOrBlank()) {
            runCatching { MultiTtsRuleCodec.parseReplacesYaml(yamlText) }.getOrDefault(emptyList())
        } else emptyList()
        return parsed to src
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

        // 3. Audios 配套替换规则（优先读取细则编辑后的 JSON 覆盖）
        val (audiosReplaces, audiosRepSrc) = loadReplaceRulesWithJsonOverride(
            CUSTOM_AUDIOS_REPLACES_JSON,
            CUSTOM_AUDIOS_REPLACES_YAML
        )
        rawAudiosReplaces = audiosReplaces
        _misplacedReadingRuleCount.value = partitionAudiosReplaces(audiosReplaces).second.size
        _soundTriggerRules.value = audiosReplaces.mapIndexed { idx, r ->
            EditableSoundTriggerRule(
                id = "sfxrule_$idx",
                index = idx,
                name = r.name.ifBlank { "${r.source} -> ${r.target}" },
                group = r.group.ifBlank { "默认分组" },
                source = r.source,
                target = r.target,
                isRegex = r.regex,
                activate = r.activate
            )
        }

        // 4. 时间/日期/金额朗读规则（优先读取细则编辑后的 JSON 覆盖）
        val (datetimeRules, dtSrc) = loadReplaceRulesWithJsonOverride(CUSTOM_DATETIME_JSON, CUSTOM_DATETIME_YAML)

        // 5. 多音词替换规则（优先读取细则编辑后的 JSON 覆盖）
        val (polyphoneRules, ppSrc) = loadReplaceRulesWithJsonOverride(CUSTOM_POLYPHONE_JSON, CUSTOM_POLYPHONE_YAML)

        // 6. 用户自定义规则与自由音效库
        val userRules = loadCustomRulesFromDisk()
        _customRules.value = userRules
        val userSfx = loadUserSoundEffectsFromDisk()
        _userSoundEffects.value = userSfx
        _packAudioAssets.value = audioAssets

        val mergedAudioAssets = ArrayList<AudioEffectAssetEntry>(audioAssets.size + userSfx.size).apply {
            addAll(audioAssets)
            userSfx.filter { it.enabled }.forEach { item ->
                add(
                    AudioEffectAssetEntry(
                        speakerId = "usersfx_${item.id}",
                        code = item.id,
                        displayName = item.displayName,
                        mp3FileName = item.fileName
                    )
                )
            }
        }
        val mergedSoundRoles = ArrayList<SoundEffectRoleItem>(soundRoles.size + userSfx.size).apply {
            addAll(soundRoles)
            userSfx.filter { it.enabled }.forEach { item ->
                add(
                    SoundEffectRoleItem(
                        name = item.displayName,
                        group = "自由音效库",
                        regex = "(${item.displayName}音效)",
                        speakerId = "usersfx_${item.id}",
                        speakerName = item.displayName,
                        mode = 0,
                        activate = true
                    )
                )
            }
        }
        val mergedAudiosReplaces = ArrayList<ReplaceRuleItem>(audiosReplaces.size + userSfx.size).apply {
            addAll(audiosReplaces)
            userSfx.filter { it.enabled && it.triggerKeywords.isNotBlank() }.forEach { item ->
                val keywords = item.triggerKeywords
                    .split('|', ',', '，', '、', '\n')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (keywords.isNotEmpty()) {
                    val pattern = keywords.joinToString("|") { Regex.escape(it) }
                    add(
                        ReplaceRuleItem(
                            name = "自由音效:${item.displayName}",
                            group = "自由音效库",
                            regex = true,
                            source = "($pattern)",
                            target = "$1(${item.displayName}音效)",
                            activate = true
                        )
                    )
                }
            }
        }

        currentSources = SoundAndRuleEngine.RuleSourceBundle(
            audiosReplaces = mergedAudiosReplaces,
            soundRoles = mergedSoundRoles,
            audioAssets = mergedAudioAssets,
            datetimeRules = datetimeRules,
            polyphoneRules = polyphoneRules,
            customRules = userRules
        )

        engine.updateAll(
            audiosReplaces = mergedAudiosReplaces,
            soundRoles = mergedSoundRoles,
            audioAssets = mergedAudioAssets,
            datetimeRules = datetimeRules,
            polyphoneRules = polyphoneRules,
            customRules = userRules
        )

        rebuildReadingRulesSnapshot()
        rulesVersionCounter.incrementAndGet()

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

    private fun readBytesLimited(stream: InputStream, maxBytes: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("导入文件超过安全大小上限 (${maxBytes / (1024 * 1024)} MB)")
            }
            bos.write(buf, 0, n)
        }
        return bos.toByteArray()
    }

    companion object {
        private const val MAX_SINGLE_AUDIO_BYTES = 25 * 1024 * 1024
        private const val MAX_PACK_IMPORT_BYTES = 80 * 1024 * 1024
        private const val CUSTOM_ENGINE_ZIP = "custom_audios_engine.zip"
        private const val CUSTOM_ROLES_YAML = "custom_audios_roles.yaml"
        private const val CUSTOM_AUDIOS_REPLACES_YAML = "custom_audios_replaces.yaml"
        private const val CUSTOM_AUDIOS_REPLACES_JSON = "custom_audios_replaces_items.json"
        private const val CUSTOM_DATETIME_YAML = "custom_reading_datetime.yaml"
        private const val CUSTOM_DATETIME_JSON = "custom_reading_datetime_items.json"
        private const val CUSTOM_POLYPHONE_YAML = "custom_reading_polyphone.yaml"
        private const val CUSTOM_POLYPHONE_JSON = "custom_reading_polyphone_items.json"
        private const val CUSTOM_USER_RULES_JSON = "custom_user_rules.json"
        private const val CUSTOM_SFX_INDEX_JSON = "custom_sfx_index.json"
    }
}
