package com.multitts.assigner.voicepack

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.data.repo.OnlineEngineMeta
import com.multitts.assigner.engine.VoicePackImporter
import com.multitts.assigner.proxy.rules.AudioEffectAssetEntry
import com.multitts.assigner.proxy.rules.ImportedPackKind
import com.multitts.assigner.proxy.rules.MultiTtsRuleCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * 市面主流语音包统一探测器与适配器：
 *   - 解压前对 .zip 优先做中央目录预扫描，遇到商业闭源加密包立即友好报错阻止解压 GB 级无用数据；
 *   - 全面识别并适配离线 Sherpa-ONNX (Kokoro/Matcha/VITS/Piper/Kitten/Pocket/Supertonic)、原版 Piper、
 *     自定义 pack.json、MultiTTS 在线包 (微软/火山/讯飞/纳米/HTTP)、Legado httpTTS.json、
 *     OpenAI 兼容、TTS-Server JS 插件、Audios 与通用 MP3/WAV/OGG 音效包，以及补充规则包。
 */
object UniversalVoicePackImporter {

    private val json = Json { ignoreUnknownKeys = true }

    data class UniversalImportResult(
        val installedPack: InstalledVoicePack,
        val voices: List<VoiceProfile> = emptyList(),
        val onlineEngineMetas: List<OnlineEngineMeta> = emptyList(),
        val voiceParams: Map<String, String> = emptyMap(),
        val voiceStyleMetas: Map<String, VoiceStyleMeta> = emptyMap(),
        val soundEffects: List<AudioEffectAssetEntry> = emptyList(),
        val supplementRuleKind: ImportedPackKind? = null,
        val supplementRuleFile: File? = null
    )

    fun importFromFile(
        displayName: String,
        sourceFile: File,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        if (!sourceFile.exists()) {
            throw IllegalArgumentException("找不到语音包文件：$displayName")
        }
        if (sourceFile.isDirectory) {
            return importFromDirectory(displayName, sourceFile, store)
        }

        // 第 1 步：对 .zip 先快速扫描中央目录拦截商业闭源包，避免浪费磁盘解压 4GB 数据
        val preEntries = ArchiveExtractor.quickListEntriesFromFile(sourceFile)
        detectCommercialOfflinePackVendor(preEntries)?.let { vendor ->
            throw UnsupportedCommercialOfflinePackException(vendor, buildCommercialBlockedMessage(vendor))
        }

        val packId = generatePackId(displayName)
        val installDir = store.allocatePackDir(packId)
        return try {
            val contentRoot = ArchiveExtractor.extractFileToDir(sourceFile, installDir)
            inspectAndAdaptExtractedRoot(
                packId = packId,
                displayName = displayName,
                installDir = installDir,
                contentRoot = contentRoot,
                store = store
            )
        } catch (t: Throwable) {
            runCatching { installDir.deleteRecursively() }
            throw t
        }
    }

    fun importFromStream(
        displayName: String,
        inputStream: InputStream,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val packId = generatePackId(displayName)
        val installDir = store.allocatePackDir(packId)
        return try {
            val contentRoot = ArchiveExtractor.extractStreamToDir(displayName, inputStream, installDir)
            inspectAndAdaptExtractedRoot(
                packId = packId,
                displayName = displayName,
                installDir = installDir,
                contentRoot = contentRoot,
                store = store
            )
        } catch (t: Throwable) {
            runCatching { installDir.deleteRecursively() }
            throw t
        }
    }

    fun importFromDirectory(
        displayName: String,
        sourceDir: File,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        if (!sourceDir.exists() || !sourceDir.isDirectory) {
            throw IllegalArgumentException("无效的语音包目录：$displayName")
        }
        val relEntries = sourceDir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(sourceDir).path.replace('\\', '/') }
            .toList()
        detectCommercialOfflinePackVendor(relEntries)?.let { vendor ->
            throw UnsupportedCommercialOfflinePackException(vendor, buildCommercialBlockedMessage(vendor))
        }

        val packId = generatePackId(displayName)
        val installDir = store.allocatePackDir(packId)
        return try {
            val contentRoot = ArchiveExtractor.copyDirectoryToDir(sourceDir, installDir)
            inspectAndAdaptExtractedRoot(
                packId = packId,
                displayName = displayName,
                installDir = installDir,
                contentRoot = contentRoot,
                store = store
            )
        } catch (t: Throwable) {
            runCatching { installDir.deleteRecursively() }
            throw t
        }
    }

    /** 基于文件条目名检测商业闭源加密离线包 */
    fun detectCommercialOfflinePackVendor(entryNames: List<String>): String? {
        if (entryNames.isEmpty()) return null
        val lower = entryNames.map { it.replace('\\', '/').lowercase() }
        return when {
            lower.any { it.endsWith(".licbag") || it.contains("bytedance/") && it.endsWith("ptl.dat") } -> "字节离线"
            lower.any { it.endsWith("appxsignature.p7x") || it.contains("am_v5_encoder.bin") || it.contains("am_v5_decoder.bin") } -> "微软离线 (UWP)"
            lower.any { it.contains("sougou/acoustic/") || (it.contains("sougou/") && it.endsWith(".bin")) } -> "搜狗离线"
            lower.any { it.contains("bdetts/") && (it.endsWith("licence.dat") || it.endsWith(".voc.dat")) } -> "百度离线"
            else -> null
        }
    }

    private fun buildCommercialBlockedMessage(vendor: String): String {
        return "检测到「$vendor」商业闭源离线语音包。该包内权重采用厂商专有加密/闭源二进制格式，脱离原版 MultiTTS 闭源插件无法合法解码发声。" +
            "请改用 Sherpa-ONNX / Kokoro / VITS / Piper 等开源离线包，或微软/火山/讯飞等在线包与 JS 插件。"
    }

    private fun inspectAndAdaptExtractedRoot(
        packId: String,
        displayName: String,
        installDir: File,
        contentRoot: File,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val allFiles = contentRoot.walkTopDown()
            .filter { it.isFile }
            .toList()
        if (allFiles.isEmpty()) {
            throw IllegalArgumentException("导入内容为空：$displayName")
        }

        val relPaths = allFiles.map { it.relativeTo(installDir).path.replace('\\', '/') }
        detectCommercialOfflinePackVendor(relPaths)?.let { vendor ->
            throw UnsupportedCommercialOfflinePackException(vendor, buildCommercialBlockedMessage(vendor))
        }

        val byLowerName = HashMap<String, File>()
        for (f in allFiles) {
            byLowerName.putIfAbsent(f.name.lowercase(), f)
        }

        val enginesYaml = byLowerName["engines.yaml"]
        val configYaml = byLowerName["config.yaml"]
        val voicePoolYaml = byLowerName["voice_pool.yaml"]
        val rolesYaml = byLowerName["roles.yaml"]
        val replacesYaml = byLowerName["replaces.yaml"]

        val onnxFiles = allFiles.filter { it.extension.equals("onnx", ignoreCase = true) }
        val audioFiles = allFiles.filter {
            it.extension.lowercase() in AUDIO_EXTENSIONS
        }

        // 1. MultiTTS Audios 音效包
        if (configYaml != null && (audioFiles.isNotEmpty() || isAudioEngineConfig(enginesYaml, configYaml))) {
            return adaptMultiTtsAudiosPack(packId, displayName, installDir, enginesYaml, configYaml, store)
        }

        // 2. 无 ONNX 模型但含有音频文件：通用音频音效包
        if (onnxFiles.isEmpty() && audioFiles.isNotEmpty()) {
            return adaptGenericAudioSfxPack(packId, displayName, installDir, contentRoot, audioFiles, store)
        }

        // 3. 离线开源 ONNX 模型家族 (Kokoro / Matcha / VITS / Piper / Kitten / Pocket / Supertonic / pack.json)
        if (onnxFiles.isNotEmpty()) {
            return adaptOfflineOnnxPack(packId, displayName, installDir, contentRoot, allFiles, onnxFiles, store)
        }

        // 4. MultiTTS 在线语音包 / 声音池 YAML
        if (configYaml != null || voicePoolYaml != null) {
            return adaptMultiTtsYamlPack(packId, displayName, installDir, contentRoot, enginesYaml, configYaml, voicePoolYaml, store)
        }

        // 5. 补充朗读/音效规则包 (replaces.yaml / roles.yaml)
        if (replacesYaml != null || rolesYaml != null) {
            return adaptSupplementRulePack(packId, displayName, installDir, replacesYaml ?: rolesYaml!!, store)
        }

        // 6. JS / JSON 单文件或脚本包 (TTS-Server JS 插件 / Legado httpTTS.json / OpenAI 兼容 JSON / 自定义离线 pack.json)
        val jsFile = allFiles.firstOrNull { it.extension.equals("js", ignoreCase = true) }
        val jsonFiles = allFiles.filter { it.extension.equals("json", ignoreCase = true) }
        if (jsFile != null) {
            return adaptTtsServerJsScript(packId, displayName, installDir, jsFile, store)
        }
        for (jf in jsonFiles) {
            val raw = jf.readText(StandardCharsets.UTF_8).trim()
            if (raw.isEmpty()) continue
            if (looksLikeTtsServerJsonPlugin(raw)) {
                return adaptTtsServerJsonPlugin(packId, displayName, installDir, jf, raw, store)
            }
            if (looksLikeLegadoHttpTts(raw)) {
                return adaptLegadoHttpTtsJson(packId, displayName, installDir, raw, store)
            }
            if (looksLikeOpenAiConfigJson(raw)) {
                return adaptOpenAiCompatibleJson(packId, displayName, installDir, raw, store)
            }
        }

        // 兜底检查单文件 YAML（如用户把 config.yaml / replaces.yaml 改了名）
        val yamlFiles = allFiles.filter { it.extension.lowercase() in setOf("yaml", "yml") }
        for (yf in yamlFiles) {
            val raw = yf.readText(StandardCharsets.UTF_8)
            when {
                raw.contains("org.nobody.multitts.tts.speaker.Speaker") || raw.contains("org.nobody.multitts.tts.role.VoiceItem") -> {
                    val isVoicePool = raw.contains("org.nobody.multitts.tts.role.VoiceItem")
                    return adaptMultiTtsYamlPack(
                        packId = packId,
                        displayName = displayName,
                        installDir = installDir,
                        contentRoot = contentRoot,
                        enginesYaml = enginesYaml,
                        configYaml = if (isVoicePool) null else yf,
                        voicePoolYaml = if (isVoicePool) yf else null,
                        store = store
                    )
                }
                raw.contains("org.nobody.multitts.tts.role.RoleConfig") || raw.contains("- activate:") -> {
                    return adaptSupplementRulePack(packId, displayName, installDir, yf, store)
                }
            }
        }

        throw IllegalArgumentException("未能识别的语音包格式：$displayName（未检测到模型、音频或已知配置清单）")
    }

    // =========================================================================
    // 适配器 1：离线 Sherpa-ONNX 家族 + 原版 HuggingFace Piper + pack.json
    // =========================================================================

    private fun adaptOfflineOnnxPack(
        packId: String,
        displayName: String,
        installDir: File,
        contentRoot: File,
        allFiles: List<File>,
        onnxFiles: List<File>,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val packTitle = stripArchiveSuffix(displayName).ifBlank { contentRoot.name }
        val engineCode = "offline_${InstalledVoicePackStore.sanitizeId(packTitle).lowercase().take(20)}_${packId.takeLast(4)}"

        fun rel(f: File?): String = f?.relativeTo(installDir)?.path?.replace('\\', '/') ?: ""

        val byName = allFiles.associateBy { it.name.lowercase() }
        val espeakDir = allFiles.firstOrNull {
            it.parentFile?.name.equals("espeak-ng-data", ignoreCase = true) ||
                it.relativeTo(installDir).path.replace('\\', '/').contains("espeak-ng-data/", ignoreCase = true)
        }?.let { findAncestorNamed(it, installDir, "espeak-ng-data") }

        val dictDir = allFiles.firstOrNull {
            it.relativeTo(installDir).path.replace('\\', '/').contains("/dict/", ignoreCase = true) ||
                it.parentFile?.name.equals("dict", ignoreCase = true)
        }?.let { findAncestorNamed(it, installDir, "dict") }

        val tokensFile = byName["tokens.txt"]
            ?: allFiles.firstOrNull { it.name.lowercase().endsWith("tokens.txt") }
        val voicesBin = byName["voices.bin"]
            ?: allFiles.firstOrNull { it.name.lowercase().endsWith("voices.bin") }
        val lexiconFiles = allFiles.filter {
            val n = it.name.lowercase()
            n == "lexicon.txt" || (n.startsWith("lexicon") && n.endsWith(".txt"))
        }.sortedBy { it.name }
        val ruleFsts = allFiles.filter { it.extension.equals("fst", ignoreCase = true) }.sortedBy { it.name }
        val packJsonFile = byName["pack.json"] ?: byName["voicepack.json"]

        // A. Supertonic (duration_predictor.onnx + text_encoder.onnx + tts.json)
        if (byName.containsKey("duration_predictor.onnx") && byName.containsKey("text_encoder.onnx")) {
            val spec = OfflineModelSpec(
                architecture = OfflineModelArchitecture.SUPERTONIC,
                durationPredictorFile = rel(byName["duration_predictor.onnx"]),
                textEncoderFile = rel(byName["text_encoder.onnx"]),
                vectorEstimatorFile = rel(byName["vector_estimator.onnx"]),
                vocoderFile = rel(byName["vocoder.onnx"]),
                ttsJsonFile = rel(byName["tts.json"]),
                unicodeIndexerFile = rel(byName["unicode_indexer.onnx"] ?: byName["unicode_indexer.json"]),
                voiceStyleFile = rel(byName["voice_style.onnx"] ?: byName["voice_style.bin"]),
                numSpeakers = 4,
                sampleRate = 24000
            )
            return registerOfflineResult(
                packId = packId,
                engineCode = engineCode,
                packTitle = packTitle,
                format = VoicePackFormat.SHERPA_SUPERTONIC,
                installDir = installDir,
                spec = spec,
                customNames = listOf("Supertonic #1", "Supertonic #2", "Supertonic #3", "Supertonic #4"),
                store = store
            )
        }

        // B. PocketTTS (lm_flow.onnx + lm_main.onnx + vocab.json)
        if (byName.containsKey("lm_flow.onnx") && byName.containsKey("lm_main.onnx")) {
            val spec = OfflineModelSpec(
                architecture = OfflineModelArchitecture.POCKET,
                lmFlowFile = rel(byName["lm_flow.onnx"]),
                lmMainFile = rel(byName["lm_main.onnx"]),
                encoderFile = rel(byName["encoder.onnx"]),
                decoderFile = rel(byName["decoder.onnx"]),
                textConditionerFile = rel(byName["text_conditioner.onnx"]),
                vocabJsonFile = rel(byName["vocab.json"]),
                tokenScoresJsonFile = rel(byName["token_scores.json"]),
                numSpeakers = 1,
                sampleRate = 24000
            )
            return registerOfflineResult(
                packId = packId,
                engineCode = engineCode,
                packTitle = packTitle,
                format = VoicePackFormat.SHERPA_POCKET,
                installDir = installDir,
                spec = spec,
                customNames = listOf(packTitle),
                store = store
            )
        }

        // C. KittenTTS / Kokoro (voices.bin + *.onnx + tokens.txt)
        if (voicesBin != null) {
            val mainOnnx = pickMainOnnx(onnxFiles)
            val isKitten = packTitle.contains("kitten", ignoreCase = true) ||
                mainOnnx.name.contains("kitten", ignoreCase = true)
            if (isKitten) {
                val spec = OfflineModelSpec(
                    architecture = OfflineModelArchitecture.KITTEN,
                    modelFile = rel(mainOnnx),
                    voicesFile = rel(voicesBin),
                    tokensFile = rel(tokensFile),
                    dataDir = rel(espeakDir),
                    lexiconFiles = lexiconFiles.map { rel(it) },
                    numSpeakers = 8,
                    sampleRate = 24000
                )
                return registerOfflineResult(
                    packId = packId,
                    engineCode = engineCode,
                    packTitle = packTitle,
                    format = VoicePackFormat.SHERPA_KITTEN,
                    installDir = installDir,
                    spec = spec,
                    customNames = List(8) { "Kitten #${it + 1}" },
                    store = store
                )
            } else {
                val detectedSpeakers = estimateKokoroSpeakerCount(voicesBin, packTitle)
                val kokoroLang = inferKokoroLang(packTitle, lexiconFiles)
                val spec = OfflineModelSpec(
                    architecture = OfflineModelArchitecture.KOKORO,
                    modelFile = rel(mainOnnx),
                    voicesFile = rel(voicesBin),
                    tokensFile = rel(tokensFile),
                    dataDir = rel(espeakDir),
                    dictDir = rel(dictDir),
                    lexiconFiles = lexiconFiles.map { rel(it) },
                    lang = kokoroLang,
                    numSpeakers = detectedSpeakers,
                    sampleRate = 24000
                )
                val kokoroMetas = KokoroAndOpenSourceVoiceCatalog.resolveKokoroSpeakers(detectedSpeakers, packTitle)
                val voices = kokoroMetas.map { m ->
                    VoiceProfile(
                        id = "${engineCode}_${m.code}",
                        engineCode = engineCode,
                        engineName = packTitle,
                        speakerCode = m.code,
                        displayName = m.displayName,
                        speakerName = "$packTitle•${m.displayName}",
                        desc = m.desc,
                        sampleRate = 24000,
                        gender = m.gender,
                        pool = m.pool,
                        tier = m.tier,
                        naturalnessScore = m.score,
                        isCustomImported = true,
                        isOnline = false
                    )
                }
                val styles = kokoroMetas.associate { m ->
                    val vid = "${engineCode}_${m.code}"
                    vid to VoiceStyleMeta(voiceId = vid, speakerIndex = m.speakerId)
                }
                val pack = store.registerPack(
                    InstalledVoicePack(
                        packId = packId,
                        engineCode = engineCode,
                        name = packTitle,
                        category = VoicePackCategory.OFFLINE_MODEL,
                        format = VoicePackFormat.SHERPA_KOKORO,
                        installDirPath = installDir.absolutePath,
                        voiceCount = voices.size,
                        modelSpec = spec,
                        note = "Kokoro 离线多音色模型 (${voices.size} 音色)"
                    ),
                    styles = styles
                )
                return UniversalImportResult(pack, voices = voices, voiceStyleMetas = styles)
            }
        }

        // D. Matcha-TTS (acoustic model + vocos/hifigan vocoder)
        val vocoderFile = onnxFiles.firstOrNull { f ->
            val n = f.name.lowercase()
            n.contains("vocos") || n.contains("hifigan") || n.contains("vocoder")
        }
        if (vocoderFile != null && onnxFiles.size >= 2) {
            val acousticFile = onnxFiles.firstOrNull { it != vocoderFile } ?: onnxFiles.first()
            val spec = OfflineModelSpec(
                architecture = OfflineModelArchitecture.MATCHA,
                acousticModelFile = rel(acousticFile),
                vocoderFile = rel(vocoderFile),
                tokensFile = rel(tokensFile),
                lexiconFiles = lexiconFiles.map { rel(it) },
                dataDir = rel(espeakDir),
                dictDir = rel(dictDir),
                ruleFsts = ruleFsts.map { rel(it) },
                numSpeakers = 1,
                sampleRate = if (vocoderFile.name.contains("16k")) 16000 else 22050
            )
            return registerOfflineResult(
                packId = packId,
                engineCode = engineCode,
                packTitle = packTitle,
                format = VoicePackFormat.SHERPA_MATCHA,
                installDir = installDir,
                spec = spec,
                customNames = listOf(packTitle),
                store = store
            )
        }

        // E. 原版 HuggingFace Piper (*.onnx + *.onnx.json, 无 tokens.txt) -> 自动生成 tokens.txt + 写入 ONNX metadata
        val mainOnnx = pickMainOnnx(onnxFiles)
        val piperJson = allFiles.firstOrNull {
            it.name.equals("${mainOnnx.name}.json", ignoreCase = true) ||
                it.name.lowercase().endsWith(".onnx.json")
        }
        if (piperJson != null && tokensFile == null) {
            val generatedTokens = File(mainOnnx.parentFile, "tokens.txt")
            val patched = PiperOnnxMetadataPatcher.patchPiperModelInPlace(
                onnxFile = mainOnnx,
                jsonFile = piperJson,
                tokensOutFile = generatedTokens,
                hasEspeakData = espeakDir != null
            )
            val numSpeakers = patched.jsonInfo.numSpeakers
            val speakerNames = if (patched.jsonInfo.speakerIdMap.isNotEmpty()) {
                patched.jsonInfo.speakerIdMap.entries.sortedBy { it.value }.map { it.key }
            } else {
                List(numSpeakers) { idx ->
                    if (numSpeakers == 1) packTitle else "$packTitle #${idx + 1}"
                }
            }
            val spec = OfflineModelSpec(
                architecture = OfflineModelArchitecture.PIPER,
                modelFile = rel(mainOnnx),
                tokensFile = rel(patched.tokensFile),
                dataDir = rel(espeakDir),
                lang = patched.jsonInfo.espeakVoice,
                numSpeakers = numSpeakers,
                sampleRate = patched.jsonInfo.sampleRate
            )
            return registerOfflineResult(
                packId = packId,
                engineCode = engineCode,
                packTitle = packTitle,
                format = VoicePackFormat.PIPER_HF_RAW,
                installDir = installDir,
                spec = spec,
                customNames = speakerNames,
                store = store,
                extraNote = "已自动补写 ONNX 元数据与 tokens.txt"
            )
        }

        // F. 通用 VITS / Sherpa-Piper / pack.json
        val customMeta = packJsonFile?.let { parseCustomPackJson(it) }
        val format = when {
            customMeta != null -> VoicePackFormat.CUSTOM_OFFLINE_JSON
            espeakDir != null || packTitle.contains("piper", ignoreCase = true) -> VoicePackFormat.SHERPA_PIPER
            else -> VoicePackFormat.SHERPA_VITS
        }
        val arch = if (format == VoicePackFormat.SHERPA_PIPER) {
            OfflineModelArchitecture.PIPER
        } else {
            OfflineModelArchitecture.VITS
        }
        val existingMetaKeys = PiperOnnxMetadataPatcher.readExistingMetadataKeys(mainOnnx)
        val inferredCount = customMeta?.speakerNames?.size
            ?: estimateVitsSpeakerCount(mainOnnx, packTitle)
        val finalNames = customMeta?.speakerNames ?: List(inferredCount) { idx ->
            if (inferredCount == 1) packTitle else "$packTitle #${idx + 1}"
        }
        val spec = OfflineModelSpec(
            architecture = arch,
            modelFile = rel(mainOnnx),
            tokensFile = rel(tokensFile),
            lexiconFiles = lexiconFiles.map { rel(it) },
            dataDir = rel(espeakDir),
            dictDir = rel(dictDir),
            ruleFsts = ruleFsts.map { rel(it) },
            numSpeakers = finalNames.size,
            sampleRate = customMeta?.sampleRate ?: if (mainOnnx.name.contains("16k")) 16000 else 22050
        )
        val extraHint = if (tokensFile == null && existingMetaKeys.isEmpty()) {
            "提示：未检测到 tokens.txt，若加载失败请确认包内包含完整字典"
        } else ""
        return registerOfflineResult(
            packId = packId,
            engineCode = engineCode,
            packTitle = customMeta?.name?.ifBlank { packTitle } ?: packTitle,
            format = format,
            installDir = installDir,
            spec = spec,
            customNames = finalNames,
            store = store,
            extraNote = extraHint
        )
    }

    private fun registerOfflineResult(
        packId: String,
        engineCode: String,
        packTitle: String,
        format: VoicePackFormat,
        installDir: File,
        spec: OfflineModelSpec,
        customNames: List<String>,
        store: InstalledVoicePackStore,
        extraNote: String = ""
    ): UniversalImportResult {
        val voices = ArrayList<VoiceProfile>(customNames.size)
        val styles = LinkedHashMap<String, VoiceStyleMeta>(customNames.size)

        customNames.forEachIndexed { sid, rawName ->
            val speakerCode = "spk_$sid"
            val voiceId = "${engineCode}_$speakerCode"
            val cleanName = rawName.ifBlank { "$packTitle #${sid + 1}" }
            val (gender, pool) = KokoroAndOpenSourceVoiceCatalog.inferGenderAndPool(
                engineCode = engineCode,
                speakerCode = speakerCode,
                displayName = cleanName,
                desc = "${format.label} 离线音色",
                indexForRoundRobin = sid
            )
            val isHighRate = spec.sampleRate >= 22050
            voices.add(
                VoiceProfile(
                    id = voiceId,
                    engineCode = engineCode,
                    engineName = packTitle,
                    speakerCode = speakerCode,
                    displayName = cleanName,
                    speakerName = "$packTitle•$cleanName",
                    desc = "${spec.sampleRate}Hz · ${format.label}",
                    sampleRate = spec.sampleRate,
                    gender = gender,
                    pool = pool,
                    tier = if (isHighRate) VoiceTier.A else VoiceTier.B,
                    naturalnessScore = (if (isHighRate) 88.0 else 76.0) - sid * 0.005,
                    isCustomImported = true,
                    isOnline = false
                )
            )
            styles[voiceId] = VoiceStyleMeta(voiceId = voiceId, speakerIndex = sid)
        }

        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = engineCode,
                name = packTitle,
                category = VoicePackCategory.OFFLINE_MODEL,
                format = format,
                installDirPath = installDir.absolutePath,
                voiceCount = voices.size,
                modelSpec = spec,
                note = extraNote.ifBlank { "${format.label} · ${voices.size} 个离线音色" }
            ),
            styles = styles
        )
        return UniversalImportResult(pack, voices = voices, voiceStyleMetas = styles)
    }

    // =========================================================================
    // 适配器 2：MultiTTS 在线包（微软/火山/讯飞/纳米/HTTP）含 extendUI 与头像
    // =========================================================================

    private fun adaptMultiTtsYamlPack(
        packId: String,
        displayName: String,
        installDir: File,
        contentRoot: File,
        enginesYaml: File?,
        configYaml: File?,
        voicePoolYaml: File?,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val enginesText = enginesYaml?.readText(StandardCharsets.UTF_8)
        val parsed = if (configYaml != null) {
            VoicePackImporter.parseYamlPairRich(enginesText, configYaml.readText(StandardCharsets.UTF_8))
        } else {
            VoicePackImporter.parseVoicePoolYamlRich(voicePoolYaml!!.readText(StandardCharsets.UTF_8))
        }

        val onlineMetas = parsed.engines.filter { it.isOnline || parsed.voices.any { v -> v.engineCode == it.engineCode && v.isOnline } }
        val onlineVoices = parsed.voices.filter { v ->
            v.isOnline || OnlineEngineConfigStore.inferIsOnline(v.engineCode, "", null, v.engineParam)
        }

        if (onlineVoices.isEmpty() && parsed.voices.isNotEmpty()) {
            // 全是未带权重数据的离线清单，拦截防止导成哑巴音色
            val firstEngine = parsed.voices.first().engineName
            throw UnsupportedCommercialOfflinePackException(
                firstEngine,
                "「$displayName」仅包含离线配置清单 ($firstEngine)，未携带可运行的开源 ONNX 模型权重，也无法解码商业闭源离线格式。"
            )
        }

        val styleMetas = LinkedHashMap<String, VoiceStyleMeta>()
        if (configYaml != null) {
            extractMultiTtsSpeakerExtendMeta(
                configText = configYaml.readText(StandardCharsets.UTF_8),
                installDir = installDir,
                contentRoot = contentRoot,
                out = styleMetas
            )
        }

        val primaryEngine = onlineMetas.firstOrNull()?.engineCode
            ?: onlineVoices.firstOrNull()?.engineCode
            ?: "online_${packId.takeLast(6)}"
        val packTitle = onlineMetas.firstOrNull()?.engineName?.ifBlank { null }
            ?: stripArchiveSuffix(displayName)
        val format = when (primaryEngine.lowercase()) {
            "mstrans", "edge", "edge_tts", "ms_edge" -> VoicePackFormat.MULTITTS_ONLINE_MSTRANS
            "huoshan", "volc_online" -> VoicePackFormat.MULTITTS_ONLINE_HUOSHAN
            "xfpeiyin" -> VoicePackFormat.MULTITTS_ONLINE_XFPEIYIN
            "namiai" -> VoicePackFormat.MULTITTS_ONLINE_NAMIAI
            else -> VoicePackFormat.MULTITTS_ONLINE_HTTP
        }

        val avatarDir = contentRoot.walkTopDown()
            .firstOrNull { it.isDirectory && it.name.equals("avatar", ignoreCase = true) }
            ?.absolutePath
            .orEmpty()

        val finalVoices = onlineVoices.map { v ->
            val genderAndPool = KokoroAndOpenSourceVoiceCatalog.inferGenderAndPool(
                engineCode = v.engineCode,
                speakerCode = v.speakerCode,
                displayName = v.displayName,
                desc = v.desc,
                rawGender = v.gender
            )
            v.copy(
                gender = genderAndPool.first,
                pool = genderAndPool.second,
                isOnline = true,
                isCustomImported = true
            )
        }

        val noteText = when (format) {
            VoicePackFormat.MULTITTS_ONLINE_MSTRANS -> "微软在线免配置直连（可填 Azure Key 解锁多风格）"
            VoicePackFormat.MULTITTS_ONLINE_HUOSHAN -> "火山在线音色包（点击「接口与凭证」填写 AppID/Token 或网关后即可发声）"
            VoicePackFormat.MULTITTS_ONLINE_XFPEIYIN -> "讯飞在线音色包（点击「接口与凭证」填写讯飞凭证或网关后即可发声）"
            VoicePackFormat.MULTITTS_ONLINE_NAMIAI -> "纳米在线音色包（点击「接口与凭证」配置 HTTP 网关地址后发声）"
            else -> "在线 HTTP 模板引擎 (${finalVoices.size} 音色)"
        }

        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = primaryEngine,
                name = packTitle,
                category = VoicePackCategory.ONLINE_ENGINE,
                format = format,
                installDirPath = installDir.absolutePath,
                voiceCount = finalVoices.size,
                onlineCredentials = OnlineEngineCredentials(),
                avatarDirPath = avatarDir,
                note = noteText
            ),
            styles = styleMetas
        )
        return UniversalImportResult(
            installedPack = pack,
            voices = finalVoices,
            onlineEngineMetas = parsed.engines,
            voiceParams = parsed.voiceParams,
            voiceStyleMetas = styleMetas
        )
    }

    // =========================================================================
    // 适配器 3：TTS-Server JS 插件 (.json / .js)
    // =========================================================================

    private fun adaptTtsServerJsonPlugin(
        packId: String,
        displayName: String,
        installDir: File,
        jsonFile: File,
        rawJson: String,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val obj = json.parseToJsonElement(rawJson).jsonObject
        val pluginId = obj["id"]?.jsonPrimitive?.content?.ifBlank { null } ?: "js_${packId.takeLast(6)}"
        val name = obj["name"]?.jsonPrimitive?.content?.ifBlank { null } ?: stripArchiveSuffix(displayName)
        val author = obj["author"]?.jsonPrimitive?.content.orEmpty()
        val version = obj["version"]?.jsonPrimitive?.intOrNull ?: 1
        val defLocale = obj["defLocale"]?.jsonPrimitive?.content ?: "zh-CN"
        val defVoice = obj["defVoice"]?.jsonPrimitive?.content ?: "default"
        val codeText = obj["code"]?.jsonPrimitive?.content
            ?: throw IllegalArgumentException("TTS-Server 插件缺少 code 脚本字段")

        val scriptFile = File(installDir, "plugin.js")
        scriptFile.writeText(codeText, StandardCharsets.UTF_8)

        val varDefs = LinkedHashMap<String, JsVarDef>()
        val userVars = LinkedHashMap<String, String>()
        obj["vars"]?.let { vElem ->
            if (vElem is JsonObject) {
                vElem.forEach { (k, defObj) ->
                    if (defObj is JsonObject) {
                        val label = defObj["label"]?.jsonPrimitive?.content ?: k
                        val hint = defObj["hint"]?.jsonPrimitive?.content.orEmpty()
                        val defVal = defObj["default"]?.jsonPrimitive?.content.orEmpty()
                        varDefs[k] = JsVarDef(key = k, label = label, hint = hint, defaultValue = defVal)
                        if (defVal.isNotEmpty()) userVars[k] = defVal
                    }
                }
            }
        }
        // 同步从 JS 脚本里提取简单 vars 声明兜底
        extractJsVarsFromScript(codeText, varDefs, userVars)

        return registerJsPluginResult(
            packId = packId,
            pluginId = pluginId,
            name = name,
            author = author,
            version = version,
            defLocale = defLocale,
            defVoice = defVoice,
            scriptFile = scriptFile,
            installDir = installDir,
            varDefs = varDefs,
            userVars = userVars,
            store = store
        )
    }

    private fun adaptTtsServerJsScript(
        packId: String,
        displayName: String,
        installDir: File,
        jsFile: File,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val code = jsFile.readText(StandardCharsets.UTF_8)
        if (!code.contains("getAudio")) {
            throw IllegalArgumentException("JS 文件中未检测到 TTS-Server `getAudio` 函数：$displayName")
        }
        val name = extractJsStringProp(code, "name") ?: stripArchiveSuffix(displayName)
        val pluginId = extractJsStringProp(code, "id") ?: "js_${packId.takeLast(6)}"
        val author = extractJsStringProp(code, "author").orEmpty()
        val varDefs = LinkedHashMap<String, JsVarDef>()
        val userVars = LinkedHashMap<String, String>()
        extractJsVarsFromScript(code, varDefs, userVars)

        return registerJsPluginResult(
            packId = packId,
            pluginId = pluginId,
            name = name,
            author = author,
            version = 1,
            defLocale = "zh-CN",
            defVoice = "default",
            scriptFile = jsFile,
            installDir = installDir,
            varDefs = varDefs,
            userVars = userVars,
            store = store
        )
    }

    private fun registerJsPluginResult(
        packId: String,
        pluginId: String,
        name: String,
        author: String,
        version: Int,
        defLocale: String,
        defVoice: String,
        scriptFile: File,
        installDir: File,
        varDefs: Map<String, JsVarDef>,
        userVars: Map<String, String>,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val engineCode = "js_${InstalledVoicePackStore.sanitizeId(pluginId).lowercase().take(20)}"
        val spec = JsPluginSpec(
            pluginId = pluginId,
            name = name,
            author = author,
            version = version,
            scriptRelativePath = scriptFile.relativeTo(installDir).path.replace('\\', '/'),
            varDefs = varDefs,
            userVars = userVars,
            defLocale = defLocale,
            defVoice = defVoice
        )

        val voiceList = listOf(
            VoiceProfile(
                id = "${engineCode}_$defVoice",
                engineCode = engineCode,
                engineName = name,
                speakerCode = defVoice,
                displayName = "$name (默认声线)",
                speakerName = "$name•默认声线",
                desc = if (author.isNotBlank()) "TTS-Server 插件 · 作者 $author" else "TTS-Server JS 插件",
                sampleRate = 24000,
                gender = Gender.FEMALE,
                pool = VoicePool.YOUNG_FEMALE,
                tier = VoiceTier.A,
                naturalnessScore = 91.0,
                isCustomImported = true,
                isOnline = true
            )
        )

        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = engineCode,
                name = name,
                category = VoicePackCategory.JS_PLUGIN,
                format = VoicePackFormat.TTS_SERVER_JS_PLUGIN,
                installDirPath = installDir.absolutePath,
                voiceCount = voiceList.size,
                jsPluginSpec = spec,
                note = if (varDefs.isNotEmpty()) "TTS-Server 插件（含 ${varDefs.size} 个可配变量）" else "TTS-Server JS 插件"
            )
        )
        return UniversalImportResult(pack, voices = voiceList)
    }

    // =========================================================================
    // 适配器 4：Legado httpTTS.json 与 OpenAI TTS 兼容配置
    // =========================================================================

    private fun adaptLegadoHttpTtsJson(
        packId: String,
        displayName: String,
        installDir: File,
        rawJson: String,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val elem = json.parseToJsonElement(rawJson)
        val items: List<JsonObject> = when (elem) {
            is JsonArray -> elem.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
            is JsonObject -> listOf(elem)
            else -> emptyList()
        }
        if (items.isEmpty()) {
            throw IllegalArgumentException("Legado httpTTS 配置为空")
        }

        val engineCode = "legado_${packId.takeLast(6)}"
        val packTitle = stripArchiveSuffix(displayName).ifBlank { "Legado 在线源" }
        val voices = ArrayList<VoiceProfile>(items.size)
        val voiceParams = LinkedHashMap<String, String>()
        val metas = ArrayList<OnlineEngineMeta>()

        items.forEachIndexed { idx, obj ->
            val name = obj["name"]?.jsonPrimitive?.content?.ifBlank { null } ?: "阅读源 #${idx + 1}"
            val rawUrl = obj["url"]?.jsonPrimitive?.content.orEmpty()
            val headerStr = obj["header"]?.jsonPrimitive?.content.orEmpty()
            val contentType = obj["contentType"]?.jsonPrimitive?.content.orEmpty()
            if (rawUrl.isBlank()) return@forEachIndexed

            val speakerCode = "src_$idx"
            val voiceId = "${engineCode}_$speakerCode"
            // 将 Legado header + url 组合进自定义请求描述，交给 OnlineTtsClient 解析执行
            val combinedSpec = buildLegadoCombinedParam(rawUrl, headerStr, contentType)
            voiceParams[voiceId] = combinedSpec
            if (idx == 0) {
                val parsedMeta = parseLegadoUrlToMeta(engineCode, packTitle, rawUrl, headerStr, contentType)
                metas.add(parsedMeta)
            }

            val (gender, pool) = KokoroAndOpenSourceVoiceCatalog.inferGenderAndPool(
                engineCode = engineCode,
                speakerCode = speakerCode,
                displayName = name,
                desc = "Legado httpTTS",
                indexForRoundRobin = idx
            )
            voices.add(
                VoiceProfile(
                    id = voiceId,
                    engineCode = engineCode,
                    engineName = packTitle,
                    speakerCode = speakerCode,
                    displayName = name,
                    speakerName = "$packTitle•$name",
                    desc = "Legado httpTTS 在线源",
                    sampleRate = 24000,
                    gender = gender,
                    pool = pool,
                    tier = VoiceTier.A,
                    naturalnessScore = 90.0 - idx * 0.01,
                    isCustomImported = true,
                    isOnline = true,
                    engineParam = combinedSpec
                )
            )
        }

        if (voices.isEmpty()) {
            throw IllegalArgumentException("Legado httpTTS 中未解析到有效 url")
        }

        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = engineCode,
                name = packTitle,
                category = VoicePackCategory.ONLINE_ENGINE,
                format = VoicePackFormat.LEGADO_HTTP_TTS,
                installDirPath = installDir.absolutePath,
                voiceCount = voices.size,
                onlineCredentials = OnlineEngineCredentials(),
                note = "Legado httpTTS 朗读源 (${voices.size} 条)"
            )
        )
        return UniversalImportResult(
            installedPack = pack,
            voices = voices,
            onlineEngineMetas = metas,
            voiceParams = voiceParams
        )
    }

    private fun adaptOpenAiCompatibleJson(
        packId: String,
        displayName: String,
        installDir: File,
        rawJson: String,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val obj = json.parseToJsonElement(rawJson).jsonObject
        val name = obj["name"]?.jsonPrimitive?.content?.ifBlank { null } ?: stripArchiveSuffix(displayName)
        val baseUrl = obj["apiUrl"]?.jsonPrimitive?.content
            ?: obj["baseUrl"]?.jsonPrimitive?.content
            ?: obj["url"]?.jsonPrimitive?.content
            ?: "https://api.openai.com/v1/audio/speech"
        val apiKey = obj["apiKey"]?.jsonPrimitive?.content.orEmpty()
        val model = obj["model"]?.jsonPrimitive?.content ?: "tts-1"
        val voiceList = buildList {
            obj["voices"]?.let { v ->
                if (v is JsonArray) {
                    v.forEach { add(it.jsonPrimitive.content) }
                }
            }
            if (isEmpty()) {
                add(obj["voice"]?.jsonPrimitive?.content ?: "alloy")
            }
        }

        val engineCode = "openai_${packId.takeLast(6)}"
        val voices = voiceList.mapIndexed { idx, vCode ->
            val (gender, pool) = KokoroAndOpenSourceVoiceCatalog.inferGenderAndPool(
                engineCode = engineCode,
                speakerCode = vCode,
                displayName = vCode,
                desc = "OpenAI TTS ($model)",
                indexForRoundRobin = idx
            )
            VoiceProfile(
                id = "${engineCode}_$vCode",
                engineCode = engineCode,
                engineName = name,
                speakerCode = vCode,
                displayName = vCode,
                speakerName = "$name•$vCode",
                desc = "OpenAI 兼容接口 · $model",
                sampleRate = 24000,
                gender = gender,
                pool = pool,
                tier = VoiceTier.S,
                naturalnessScore = 94.0 - idx * 0.01,
                isCustomImported = true,
                isOnline = true
            )
        }

        val creds = OnlineEngineCredentials(
            openAiBaseUrl = baseUrl,
            openAiApiKey = apiKey,
            openAiModel = model
        )
        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = engineCode,
                name = name,
                category = VoicePackCategory.ONLINE_ENGINE,
                format = VoicePackFormat.OPENAI_COMPATIBLE,
                installDirPath = installDir.absolutePath,
                voiceCount = voices.size,
                onlineCredentials = creds,
                note = "OpenAI TTS 兼容接口 ($model)"
            )
        )
        return UniversalImportResult(
            installedPack = pack,
            voices = voices,
            onlineEngineMetas = listOf(
                OnlineEngineMeta(
                    engineCode = engineCode,
                    engineName = name,
                    engineType = "openai",
                    isOnline = true,
                    urlTemplate = baseUrl
                )
            )
        )
    }

    // =========================================================================
    // 适配器 5：Audios 音效包 & 通用音频文件夹/压缩包 & 补充规则包
    // =========================================================================

    private fun adaptMultiTtsAudiosPack(
        packId: String,
        displayName: String,
        installDir: File,
        enginesYaml: File?,
        configYaml: File,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val assets = MultiTtsRuleCodec.parseAudiosEngineConfigYaml(
            enginesYaml = enginesYaml?.readText(StandardCharsets.UTF_8),
            configYaml = configYaml.readText(StandardCharsets.UTF_8)
        )
        if (assets.isEmpty()) {
            throw IllegalArgumentException("Audios 音效包中未解析到有效的音频条目")
        }
        val engineCode = "sfx_${packId.takeLast(6)}"
        val packTitle = stripArchiveSuffix(displayName).ifBlank { "Audios 音效包" }
        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = engineCode,
                name = packTitle,
                category = VoicePackCategory.SOUND_EFFECT,
                format = VoicePackFormat.MULTITTS_AUDIOS_SFX,
                installDirPath = installDir.absolutePath,
                voiceCount = assets.size,
                note = "Audios 音效包（${assets.size} 条音效，导入即开箱自主触发）"
            )
        )
        return UniversalImportResult(installedPack = pack, soundEffects = assets)
    }

    private fun adaptGenericAudioSfxPack(
        packId: String,
        displayName: String,
        installDir: File,
        contentRoot: File,
        audioFiles: List<File>,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val engineCode = "sfx_${packId.takeLast(6)}"
        val packTitle = stripArchiveSuffix(displayName).ifBlank { "自定义音效包" }
        val assets = audioFiles.sortedBy { it.name }.mapIndexed { idx, file ->
            val relFromRoot = file.relativeTo(contentRoot).path.replace('\\', '/')
            val folderTag = relFromRoot.substringBeforeLast('/', "").substringAfterLast('/').trim()
            val cleanBaseName = file.nameWithoutExtension
                .replace(Regex("""^[0-9_\-\s]+"""), "")
                .ifBlank { file.nameWithoutExtension }
            val label = if (folderTag.isNotBlank() && !cleanBaseName.contains(folderTag)) {
                "$folderTag·$cleanBaseName"
            } else {
                cleanBaseName
            }
            val code = "custom_sfx_$idx"
            AudioEffectAssetEntry(
                speakerId = "${engineCode}_$code",
                code = code,
                displayName = label,
                mp3FileName = file.relativeTo(installDir).path.replace('\\', '/'),
                sampleRate = 48000
            )
        }
        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = engineCode,
                name = packTitle,
                category = VoicePackCategory.SOUND_EFFECT,
                format = VoicePackFormat.GENERIC_AUDIO_SFX,
                installDirPath = installDir.absolutePath,
                voiceCount = assets.size,
                note = "通用音频音效包（${assets.size} 条音频，已自动建立触发索引）"
            )
        )
        return UniversalImportResult(installedPack = pack, soundEffects = assets)
    }

    private fun adaptSupplementRulePack(
        packId: String,
        displayName: String,
        installDir: File,
        ruleFile: File,
        store: InstalledVoicePackStore
    ): UniversalImportResult {
        val rawBytes = ruleFile.readBytes()
        val (kind, _) = MultiTtsRuleCodec.inspectImportedBytes(ruleFile.name, rawBytes)
        val packTitle = stripArchiveSuffix(displayName).ifBlank { kind.label }
        val pack = store.registerPack(
            InstalledVoicePack(
                packId = packId,
                engineCode = "rule_${packId.takeLast(6)}",
                name = packTitle,
                category = VoicePackCategory.READING_RULE,
                format = VoicePackFormat.SUPPLEMENT_RULE_PACK,
                installDirPath = installDir.absolutePath,
                voiceCount = 1,
                note = "已吸收为补充规则：${kind.label}"
            )
        )
        return UniversalImportResult(
            installedPack = pack,
            supplementRuleKind = kind,
            supplementRuleFile = ruleFile
        )
    }

    // =========================================================================
    // 内部解析辅助工具
    // =========================================================================

    private fun isAudioEngineConfig(enginesYaml: File?, configYaml: File): Boolean {
        val engText = enginesYaml?.readText(StandardCharsets.UTF_8).orEmpty()
        if (engText.contains("code: audio", ignoreCase = true) || engText.contains("name: Audios", ignoreCase = true)) {
            return true
        }
        val cfgHead = configYaml.bufferedReader(StandardCharsets.UTF_8).use { r ->
            buildString {
                repeat(40) {
                    val line = r.readLine() ?: return@repeat
                    appendLine(line)
                }
            }
        }
        return cfgHead.trimStart().startsWith("audio:")
    }

    private fun pickMainOnnx(onnxFiles: List<File>): File {
        if (onnxFiles.size == 1) return onnxFiles[0]
        return onnxFiles.firstOrNull { it.name.equals("model.onnx", ignoreCase = true) }
            ?: onnxFiles.maxByOrNull { it.length() }
            ?: onnxFiles.first()
    }

    private fun findAncestorNamed(file: File, stopAt: File, targetDirName: String): File? {
        var cur: File? = file.parentFile
        while (cur != null && cur.absolutePath.length >= stopAt.absolutePath.length) {
            if (cur.name.equals(targetDirName, ignoreCase = true)) return cur
            if (cur == stopAt) break
            cur = cur.parentFile
        }
        return null
    }

    private fun estimateKokoroSpeakerCount(voicesBin: File, packTitle: String): Int {
        // Kokoro voices.bin 为 float32[numSpeakers * 510 * 256] (每个说话人约 522,240 字节)
        val size = voicesBin.length()
        val byShape510 = (size / 522_240L).toInt()
        if (size >= 522_240L && size % 522_240L == 0L && byShape510 in 1..300) {
            return byShape510
        }
        return if (packTitle.contains("1_1", ignoreCase = true) || packTitle.contains("1.1", ignoreCase = true)) {
            103
        } else {
            54
        }
    }

    private fun inferKokoroLang(packTitle: String, lexiconFiles: List<File>): String {
        val names = lexiconFiles.joinToString(" ") { it.name.lowercase() }
        return when {
            packTitle.contains("zh", ignoreCase = true) || names.contains("zh") -> ""
            else -> ""
        }
    }

    private fun estimateVitsSpeakerCount(onnxFile: File, packTitle: String): Int {
        // 常见多说话人命名或 metadata 探测；默认先检查文件名后缀
        val m = Regex("""(?:multi|aishell3|vctk).*?(\d+)""", RegexOption.IGNORE_CASE).find(packTitle)
        val hint = m?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (hint != null && hint in 2..300) return hint
        if (packTitle.contains("aishell3", ignoreCase = true)) return 174
        if (onnxFile.name.contains("aishell3", ignoreCase = true)) return 174
        return 1
    }

    private data class CustomPackJsonMeta(
        val name: String = "",
        val sampleRate: Int = 22050,
        val speakerNames: List<String> = emptyList()
    )

    private fun parseCustomPackJson(file: File): CustomPackJsonMeta? {
        return runCatching {
            val obj = json.parseToJsonElement(file.readText(StandardCharsets.UTF_8)).jsonObject
            val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
            val sr = obj["sampleRate"]?.jsonPrimitive?.intOrNull ?: 22050
            val speakers = obj["speakers"]?.jsonArray?.mapNotNull { elem ->
                runCatching {
                    when (elem) {
                        is JsonObject -> elem["name"]?.jsonPrimitive?.content
                        else -> elem.jsonPrimitive.content
                    }
                }.getOrNull()
            }.orEmpty()
            CustomPackJsonMeta(name = name, sampleRate = sr, speakerNames = speakers)
        }.getOrNull()
    }

    private fun extractMultiTtsSpeakerExtendMeta(
        configText: String,
        installDir: File,
        contentRoot: File,
        out: MutableMap<String, VoiceStyleMeta>
    ) {
        val blocks = VoicePackImporter.parseConfigSpeakerBlocks(configText)
        for ((engineCode, fields) in blocks) {
            val code = fields["code"]?.takeIf { it.isNotBlank() } ?: continue
            val voiceId = "${engineCode}_$code"
            val speed = fields["speed"]?.toFloatOrNull() ?: 1.0f
            val pitch = fields["pitch"]?.toFloatOrNull() ?: 1.0f
            val volume = fields["volume"]?.toFloatOrNull() ?: 1.0f

            val avatarFileName = fields["avatar"].orEmpty().trim()
            val avatarRel = if (avatarFileName.isNotBlank()) {
                val found = File(contentRoot, "$engineCode/avatar/$avatarFileName").takeIf { it.exists() }
                    ?: contentRoot.walkTopDown().firstOrNull { it.isFile && it.name.equals(avatarFileName, ignoreCase = true) }
                found?.relativeTo(installDir)?.path?.replace('\\', '/').orEmpty()
            } else ""

            var defStyle = ""
            var defRole = ""
            val styleOpts = LinkedHashMap<String, String>()
            val roleOpts = LinkedHashMap<String, String>()

            val extRaw = fields["extendUI"].orEmpty().trim()
            if (extRaw.startsWith("[")) {
                runCatching {
                    val arr = json.parseToJsonElement(extRaw).jsonArray
                    for (item in arr) {
                        val obj = item.jsonObject
                        val uiCode = obj["code"]?.jsonPrimitive?.content.orEmpty()
                        val defVal = obj["value"]?.jsonPrimitive?.content.orEmpty()
                        val candMap = LinkedHashMap<String, String>()
                        obj["candidate"]?.jsonObject?.forEach { (k, v) ->
                            candMap[k] = v.jsonPrimitive.content
                        }
                        when (uiCode.lowercase()) {
                            "style" -> {
                                defStyle = defVal
                                styleOpts.putAll(candMap)
                            }
                            "role" -> {
                                defRole = defVal
                                roleOpts.putAll(candMap)
                            }
                        }
                    }
                }
            }

            out[voiceId] = VoiceStyleMeta(
                voiceId = voiceId,
                avatarRelativePath = avatarRel,
                defaultSpeed = speed,
                defaultPitch = pitch,
                defaultVolume = volume,
                defaultStyle = defStyle,
                defaultRole = defRole,
                styleOptions = styleOpts,
                roleOptions = roleOpts
            )
        }
    }

    private fun looksLikeTtsServerJsonPlugin(raw: String): Boolean {
        return raw.startsWith("{") && raw.contains("\"code\"") && raw.contains("getAudio")
    }

    private fun looksLikeLegadoHttpTts(raw: String): Boolean {
        val hasUrl = raw.contains("\"url\"") && (raw.contains("http://", ignoreCase = true) || raw.contains("https://", ignoreCase = true))
        val hasLegadoMacro = raw.contains("speakText") || raw.contains("speakSpeed") || raw.contains("contentType")
        return hasUrl && hasLegadoMacro && !raw.contains("\"code\"")
    }

    private fun looksLikeOpenAiConfigJson(raw: String): Boolean {
        if (!raw.startsWith("{")) return false
        return raw.contains("/v1/audio/speech") ||
            (raw.contains("\"apiUrl\"") && raw.contains("\"voice\"")) ||
            (raw.contains("\"baseUrl\"") && raw.contains("\"model\""))
    }

    private fun extractJsStringProp(code: String, prop: String): String? {
        val m = Regex("""\b$prop\s*:\s*['"]([^'"]+)['"]""").find(code)
        return m?.groupValues?.getOrNull(1)?.trim()
    }

    private fun extractJsVarsFromScript(
        code: String,
        varDefs: MutableMap<String, JsVarDef>,
        userVars: MutableMap<String, String>
    ) {
        val varsBlock = Regex("""\bvars\s*:\s*\{([\s\S]*?)\}""").find(code)?.groupValues?.getOrNull(1) ?: return
        val itemRegex = Regex("""(\w+)\s*:\s*\{([^{}]*)\}""")
        for (m in itemRegex.findAll(varsBlock)) {
            val key = m.groupValues[1]
            val body = m.groupValues[2]
            if (key in varDefs) continue
            val label = Regex("""label\s*:\s*['"]([^'"]*)['"]""").find(body)?.groupValues?.getOrNull(1) ?: key
            val hint = Regex("""hint\s*:\s*['"]([^'"]*)['"]""").find(body)?.groupValues?.getOrNull(1).orEmpty()
            val def = Regex("""default\s*:\s*['"]([^'"]*)['"]""").find(body)?.groupValues?.getOrNull(1).orEmpty()
            varDefs[key] = JsVarDef(key, label, hint, def)
            if (def.isNotEmpty() && key !in userVars) userVars[key] = def
        }
    }

    private fun buildLegadoCombinedParam(rawUrl: String, headerStr: String, contentType: String): String {
        val urlObj = parseLegadoUrlToMeta("tmp", "tmp", rawUrl, headerStr, contentType)
        val headersJson = urlObj.headers.entries.joinToString(",") { (k, v) ->
            "\"${escapeJson(k)}\":\"${escapeJson(v)}\""
        }
        return """{"url":"${escapeJson(urlObj.urlTemplate)}","method":"${urlObj.method}","body":"${escapeJson(urlObj.bodyTemplate)}","contentType":"${escapeJson(urlObj.contentType)}","headers":{$headersJson}}"""
    }

    private fun parseLegadoUrlToMeta(
        engineCode: String,
        engineName: String,
        rawUrl: String,
        headerStr: String,
        contentType: String
    ): OnlineEngineMeta {
        var urlTpl = rawUrl.trim()
        var method = "GET"
        var bodyTpl = ""
        val headers = LinkedHashMap<String, String>()

        val commaIdx = urlTpl.indexOf(",{")
        if (commaIdx > 0) {
            val tail = urlTpl.substring(commaIdx + 1).trim()
            urlTpl = urlTpl.substring(0, commaIdx).trim()
            runCatching {
                val obj = json.parseToJsonElement(tail).jsonObject
                method = obj["method"]?.jsonPrimitive?.content?.uppercase()?.ifBlank { "POST" } ?: "POST"
                bodyTpl = obj["body"]?.jsonPrimitive?.content.orEmpty()
                obj["headers"]?.jsonObject?.forEach { (k, v) ->
                    headers[k] = v.jsonPrimitive.content
                }
            }
        }
        if (headerStr.trimStart().startsWith("{")) {
            runCatching {
                json.parseToJsonElement(headerStr).jsonObject.forEach { (k, v) ->
                    headers[k] = v.jsonPrimitive.content
                }
            }
        }
        if (bodyTpl.isNotBlank() && method == "GET") method = "POST"
        return OnlineEngineMeta(
            engineCode = engineCode,
            engineName = engineName,
            engineType = "legado_http",
            isOnline = true,
            rawParam = rawUrl,
            urlTemplate = urlTpl,
            method = method,
            headers = headers,
            bodyTemplate = bodyTpl,
            contentType = contentType
        )
    }

    private fun escapeJson(s: String): String {
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
    }

    private fun stripArchiveSuffix(name: String): String {
        return name
            .replace(Regex("""\.(tar\.bz2|tar\.gz|tbz2|tgz|zip|tar|json|yaml|yml|js|onnx)$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun generatePackId(displayName: String): String {
        val clean = InstalledVoicePackStore.sanitizeId(stripArchiveSuffix(displayName)).take(24)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(6)
        return "${clean}_$suffix"
    }

    private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "ogg", "m4a", "flac", "aac")
}
