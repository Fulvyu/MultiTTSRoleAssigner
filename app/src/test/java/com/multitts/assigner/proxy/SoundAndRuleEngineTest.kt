package com.multitts.assigner.proxy

import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SoundEffectPosition
import com.multitts.assigner.proxy.compat.VoicePackCodec
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.proxy.rules.AudioEffectAssetEntry
import com.multitts.assigner.proxy.rules.ImportedPackKind
import com.multitts.assigner.proxy.rules.MultiTtsRuleCodec
import com.multitts.assigner.proxy.rules.SoundAndRuleEngine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

class SoundAndRuleEngineTest {

    private fun resolveAssetFile(rel: String): File {
        val candidates = listOf(File("src/main/assets/$rel"), File("app/src/main/assets/$rel"))
        return candidates.first { it.exists() }
    }

    private fun loadRealBuiltinEngine(): SoundAndRuleEngine {
        val audiosReplaces = resolveAssetFile("presets/audios_replaces.zip").inputStream().use {
            val yaml = MultiTtsRuleCodec.readSingleYamlFromStream("audios_replaces.zip", it, "replaces.yaml")
            MultiTtsRuleCodec.parseReplacesYaml(yaml)
        }
        val soundRoles = resolveAssetFile("presets/audios_roles.zip").inputStream().use {
            val yaml = MultiTtsRuleCodec.readSingleYamlFromStream("audios_roles.zip", it, "roles.yaml")
            MultiTtsRuleCodec.parseSoundRolesYaml(yaml)
        }
        val datetimeRules = resolveAssetFile("presets/reading_datetime.zip").inputStream().use {
            val yaml = MultiTtsRuleCodec.readSingleYamlFromStream("reading_datetime.zip", it, "replaces.yaml")
            MultiTtsRuleCodec.parseReplacesYaml(yaml)
        }
        val polyphoneRules = resolveAssetFile("presets/reading_polyphone.zip").inputStream().use {
            val yaml = MultiTtsRuleCodec.readSingleYamlFromStream("reading_polyphone.zip", it, "replaces.yaml")
            MultiTtsRuleCodec.parseReplacesYaml(yaml)
        }
        val enginePackCandidates = listOf(
            File("src/main/assets/presets/audios_engine_pack.zip"),
            File("app/src/main/assets/presets/audios_engine_pack.zip")
        )
        val audioAssets: List<AudioEffectAssetEntry> = enginePackCandidates.firstOrNull { it.exists() }?.let { zipFile ->
            ZipFile(zipFile).use { zf ->
                val eng = zf.getEntry("engines.yaml")?.let { e ->
                    zf.getInputStream(e).use { it.bufferedReader(StandardCharsets.UTF_8).readText() }
                }
                val cfg = zf.getEntry("config.yaml")!!.let { e ->
                    zf.getInputStream(e).use { it.bufferedReader(StandardCharsets.UTF_8).readText() }
                }
                MultiTtsRuleCodec.parseAudiosEngineConfigYaml(eng, cfg)
            }
        } ?: List(1239) { idx ->
            // CI 环境中大音频包被 gitignore 时的兜底元数据
            AudioEffectAssetEntry(
                speakerId = "audio_audio$idx",
                code = "audio$idx",
                displayName = "音效$idx",
                mp3FileName = "audio-$idx.mp3"
            )
        }

        return SoundAndRuleEngine(
            initialAudiosReplaces = audiosReplaces,
            initialSoundRoles = soundRoles,
            initialAudioAssets = audioAssets,
            initialDatetimeRules = datetimeRules,
            initialPolyphoneRules = polyphoneRules
        )
    }

    private fun newCoordinator(engine: SoundAndRuleEngine): AttributionCoordinator {
        val nerModel = resolveAssetFile("ner_model.json").inputStream().use { NerModelData.load(it) }
        val voices = resolveAssetFile("voice_catalog.json").inputStream().use { VoicePackCodec.loadCatalogJson(it) }
        val bigrams = HashSet<String>(48000).apply {
            resolveAssetFile("ner/common_bigrams.txt").bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.forEach { w ->
                    val t = w.trim()
                    if (t.length == 2) add(t)
                }
            }
        }
        val reg = RoleRegistry(nerModel, initialVoices = voices)
        val sm = DialogueStateMachine(nerModel, reg).apply { commonBigrams = bigrams }
        return AttributionCoordinator(
            roleRegistry = reg,
            stateMachine = sm,
            modelLifecycleManager = ModelLifecycleManager(null, nerModel),
            soundAndRuleEngine = engine
        )
    }

    @Test
    fun test_load_all_builtin_packs_and_detect_kind() {
        val engine = loadRealBuiltinEngine()
        val counts = engine.getCurrentRuleCounts()
        assertTrue("应编译超过 1100 条 Audios 替换规则，实际: ${counts.soundReplaceActiveCount}", counts.soundReplaceActiveCount >= 1100)
        assertTrue("应解析超过 1100 条音效角色映射，实际: ${counts.soundRolesCount}", counts.soundRolesCount >= 1100)
        assertEquals("应激活 36 条日期/时间/金额主规则+不可见字符规则", 36, counts.datetimeActiveCount)
        assertTrue("应加载安全同音多音词规则", counts.polyphoneSafeCount >= 350)
        assertTrue("应自动识别并拦截含尾随空格高危多音词规则", counts.polyphoneBlockedSpaceCount >= 6)
        assertTrue("应识别并分类拉丁拼音多音词规则", counts.polyphonePinyinCount >= 240)

        // 自动包类型识别校验
        val rolesBytes = resolveAssetFile("presets/audios_roles.zip").readBytes()
        assertEquals(ImportedPackKind.AUDIOS_ROLES, MultiTtsRuleCodec.inspectImportedBytes("roles.zip", rolesBytes).first)
        val repBytes = resolveAssetFile("presets/audios_replaces.zip").readBytes()
        assertEquals(ImportedPackKind.AUDIOS_REPLACES, MultiTtsRuleCodec.inspectImportedBytes("rep.zip", repBytes).first)
        val dtBytes = resolveAssetFile("presets/reading_datetime.zip").readBytes()
        assertEquals(ImportedPackKind.READING_DATETIME, MultiTtsRuleCodec.inspectImportedBytes("dt.zip", dtBytes).first)
        val ppBytes = resolveAssetFile("presets/reading_polyphone.zip").readBytes()
        assertEquals(ImportedPackKind.READING_POLYPHONE, MultiTtsRuleCodec.inspectImportedBytes("pp.zip", ppBytes).first)
    }

    @Test
    fun test_audios_sound_effects_trigger_sentence_start_and_end() = runTest {
        val engine = loadRealBuiltinEngine()
        val coordinator = newCoordinator(engine)

        val p = "他推开沉重的木门，轻手轻脚地走了进去，门外传来一阵急促的脚步声。“砰！”大门被一脚踹开，林七夜脸色一变，“有人闯进来了！”"
        val decStart = coordinator.attributeParagraph(
            bookName = "音效测试书",
            paragraph = p,
            settings = ProxySettings(soundEffectPosition = SoundEffectPosition.SENTENCE_START)
        )

        val effects = decStart.filter { it.segment.type == SegmentType.SOUND_EFFECT }
        assertTrue("句首应触发推门、脚步或破门等至少 2 个音效，实际: ${effects.map { it.segment.text }}", effects.size >= 2)
        effects.forEach { ef ->
            assertTrue("音效 speakerId 必须带 audio_ 前缀", ef.assignedVoiceId.startsWith("audio_"))
        }

        // 校验对应语音切片中绝不含 (xxx音效) 咒语，也绝不含残留的拟声词空引号 ‘、’
        val spokenTexts = decStart.filter { it.segment.type != SegmentType.SOUND_EFFECT }.joinToString(" ") { it.segment.text }
        assertFalse("朗读人声绝对不能包含 (xxx音效) 文字: $spokenTexts", spokenTexts.contains("音效)"))
        assertFalse("不能把拟声词剥离残壳 ‘、’ 念出来: $spokenTexts", spokenTexts.contains("‘、’"))

        // 验证句末触发模式：首个音效应在第一段叙述人声之后触发
        val pDoor = "他用力推开沉重的木门走了进去。"
        val decEnd = coordinator.attributeParagraph(
            bookName = "音效句末书",
            paragraph = pDoor,
            settings = ProxySettings(soundEffectPosition = SoundEffectPosition.SENTENCE_END)
        )
        val firstSfxIdx = decEnd.indexOfFirst { it.segment.type == SegmentType.SOUND_EFFECT }
        val firstSpeechIdx = decEnd.indexOfFirst { it.segment.type == SegmentType.NARRATION }
        assertTrue("句末触发模式下音效索引($firstSfxIdx)应位于人声索引($firstSpeechIdx)之后", firstSfxIdx > firstSpeechIdx)
    }

    @Test
    fun test_camera_and_prosody_protection_no_word_splitting() = runTest {
        val engine = loadRealBuiltinEngine()
        val coordinator = newCoordinator(engine)
        val settings = ProxySettings(enableProsodyProtection = true, allowLatinPinyinRules = false)

        val cases = listOf(
            "走廊角落的摄像头正对着他们。",
            "走廊上那一个“摄像头”闪烁着红光。",
            "她抬头看了一眼所谓的‘摄像头’，心里微微发紧。",
            "头顶的摄像头扫过房间，里面藏着两\u200B个石头。"
        )
        for (line in cases) {
            val decs = coordinator.attributeParagraph("断句测试书", line, settings)
            val speechDecs = decs.filter { it.segment.type != SegmentType.SOUND_EFFECT }
            val mergedSpeech = speechDecs.joinToString("|") { it.segment.text }
            assertTrue("「摄像头」三字必须完整连续保留且不被拆断或转拼音: $mergedSpeech", mergedSpeech.contains("摄像头"))
            assertFalse("断句保护下不得出现 头/tóu 拼音空格拆词: $mergedSpeech", mergedSpeech.contains("tóu"))
            assertFalse("不可见零宽字符必须已被清除: $mergedSpeech", mergedSpeech.contains("\u200B"))
            // 短强调引号 “摄像头” / ‘摄像头’ 不得把一句拆成多个人声片段
            val cameraSegments = speechDecs.filter { it.segment.text.contains("摄像头") }
            assertEquals("整句话包含摄像头的旁白应连贯在同一片段内，实际拆出了 ${cameraSegments.size} 段: ${speechDecs.map { it.segment.text }}", 1, speechDecs.size)
        }
    }

    @Test
    fun test_system_chapter_bridge_and_datetime_polyphone_rules() = runTest {
        val engine = loadRealBuiltinEngine()
        val coordinator = newCoordinator(engine)

        // 1. 章节标题与系统提示桥接：不能残留 <<标题>> / <<系统>> / [e6]
        val titleSysText = "第12章 午夜惊变\n【叮！获得任务奖励：￥500，请在2026-12-16下午3:30pm前确认！】"
        val decs = ArrayList<com.multitts.assigner.proxy.compat.AttributionDecision>()
        for (line in titleSysText.lines()) {
            decs.addAll(coordinator.attributeParagraph("系统章节书", line, ProxySettings()))
        }
        val combinedSpeech = decs.filter { it.segment.type != SegmentType.SOUND_EFFECT }.joinToString(" | ") { it.segment.text }
        assertFalse("不能念出 <<标题>> 或 <<系统>>: $combinedSpeech", combinedSpeech.contains("<<"))
        assertFalse("不能念出 [e6] 情绪标注: $combinedSpeech", combinedSpeech.contains("[e"))
        assertTrue("日期应转为中文朗读: $combinedSpeech", combinedSpeech.contains("2026年12月16日"))
        assertTrue("时间应转为中文朗读: $combinedSpeech", combinedSpeech.contains("下午3点30分"))
        assertTrue("金额应转为中文朗读: $combinedSpeech", combinedSpeech.contains("500元"))
        assertTrue("章节或系统应触发至少 1 个转场/提示音效", decs.any { it.segment.type == SegmentType.SOUND_EFFECT })

        // 2. 多音词安全汉字规则 vs 拉丁拼音开关验证
        val safeOnly = engine.applyReadingRulesToSpeechText(
            "干嘛呢？我要出差，这是抽中了还是头发微卷？",
            ProxySettings(allowLatinPinyinRules = false, enableProsodyProtection = true)
        ).first
        assertTrue("安全同音字规则(干嘛->淦蔴 / 抽中->抽仲)应默认生效: $safeOnly", safeOnly.contains("淦蔴") && safeOnly.contains("抽仲"))
        assertFalse("关闭拉丁拼音开关时不该产出 juǎn: $safeOnly", safeOnly.contains("juǎn"))

        val withPinyin = engine.applyReadingRulesToSpeechText(
            "她披头散发，头发微卷。",
            ProxySettings(allowLatinPinyinRules = true, enableProsodyProtection = true)
        ).first
        assertTrue("开启拼音开关后拼音规则生效(fà): $withPinyin", withPinyin.contains("fà"))
        assertFalse("即使开启拼音开关也绝不放行带空格拆字的 头/tóu : $withPinyin", withPinyin.contains("tóu"))
    }

    @Test
    fun test_indexed_execution_matches_sequential_100_percent() {
        val engine = loadRealBuiltinEngine()
        val settings = ProxySettings(soundEffectPosition = SoundEffectPosition.SENTENCE_START)
        val samples = listOf(
            "他推开沉重的木门，轻手轻脚地走了进去，走廊上的摄像头闪烁着微弱的红光，门外传来一阵急促的脚步声。",
            "“砰！”大门被一脚踹开，林七夜脸色一变，抬头看向头顶的摄像头，“有人闯进来了！”",
            "窗外电闪雷鸣，暴雨倾盆而下，他端起桌上的茶杯喝了一口热水。",
            "第15章 暗夜潜行",
            "【叮！系统警告：宿主当前生命值仅剩10%，请尽快寻找安全屋。】",
            "拳风呼啸，两人交手数十回合，木桌瞬间四分五裂，碎木屑漫天飞舞。",
            "他掏出打火机点燃香烟，深深吸了一口，随即拨通了电话。",
            "走廊里回荡着高跟鞋咔哒咔哒的声响，门锁咔嚓一声弹开了。",
            "一条大狼狗冲着门外狂吠起来，猫咪受惊喵呜叫了一声窜上房梁。",
            "这是一段没有任何特殊动作的普通叙事文本，测试基线速度。"
        )

        var indexedTotalMs = 0L
        for (sample in samples) {
            val t0 = System.currentTimeMillis()
            val indexedOut = engine.preprocessParagraphForSoundEffects(sample, settings).text
            indexedTotalMs += (System.currentTimeMillis() - t0)
            val sequentialOut = engine.preprocessSequentialWithoutIndexForTest(sample, settings)
            assertEquals("倒排索引加速结果必须与全量顺序遍历 100% 一致: $sample", sequentialOut, indexedOut)
        }
        assertTrue("10 段总耗时应合理可控 (实际 ${indexedTotalMs}ms)", indexedTotalMs < 5000L)
    }

    @Test
    fun test_wav_merge_with_custom_gaps_and_volume_scaling() {
        // 生成含非零采样点的 16bit PCM WAV 检验音量缩放与多间隙合并
        val sampleRate = 24000
        val samples = ByteArray(2400 * 2) // 100ms
        val bb = ByteBuffer.wrap(samples).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 2400) bb.putShort(10000)

        val scaledPcm = WavAudioUtils.applyVolumeTo16BitPcm(samples, 0.5f)
        val s0 = ByteBuffer.wrap(scaledPcm).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt()
        assertEquals(5000, s0)

        val wav1 = WavAudioUtils.wrapPcmAsWav(scaledPcm, sampleRate, 1, 16)
        val wav2 = WavAudioUtils.buildSilentWav(sampleRate, 80)
        val merged = WavAudioUtils.mergeWavsWithGaps(listOf(wav1 to 25, ByteArray(0) to 90, wav2 to 0))
        val parsed = WavAudioUtils.parseWavOrNull(merged)
        assertNotNull(parsed)
        assertEquals(sampleRate, parsed!!.sampleRate)
        // 100ms(4800B) + 25ms(1200B) + 80ms(3840B) = 9840B
        assertEquals(9840, parsed.pcmBytes.size)

        // 验证旧版 ProxySettings JSON 无缝兼容新字段默认值
        val legacyJson = """{"httpServerPort":18775,"activeBookTitle":"诡秘之主"}"""
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<ProxySettings>(legacyJson)
        assertTrue(decoded.enableSoundEffects)
        assertEquals(0.85f, decoded.soundEffectVolume, 0.01f)
        assertEquals(SoundEffectPosition.SENTENCE_START, decoded.soundEffectPosition)
        assertTrue(decoded.enableProsodyProtection)
        assertFalse(decoded.allowLatinPinyinRules)
    }
}
