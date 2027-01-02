package com.multitts.assigner.proxy

import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.proxy.compat.DownstreamMode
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SoundAndRuleEngineTest {

    private fun resolveAssetFile(rel: String): File {
        val candidates = listOf(File("src/main/assets/$rel"), File("app/src/main/assets/$rel"))
        return candidates.first { it.exists() }
    }

    private fun resolveFixtureFile(rel: String): File {
        val candidates = listOf(File("src/test/resources/fixtures/$rel"), File("app/src/test/resources/fixtures/$rel"))
        return candidates.first { it.exists() }
    }

    private val inlineAudiosRolesYaml = """
        - activate: true
          group: '🎶Audios音效角色'
          mode: 0
          name: '古门开'
          regex: '(古门开音效)'
          speakerId: 'audio_audio04'
          speakerName: '古门开'
        - activate: true
          group: '🎶Audios音效角色'
          mode: 0
          name: '脚步声'
          regex: '(急促脚步音效)'
          speakerId: 'audio_audio12'
          speakerName: '脚步声'
        - activate: true
          group: '🎶Audios音效角色'
          mode: 0
          name: '系统提示音'
          regex: '(系统对话音效)'
          speakerId: 'audio_audio88'
          speakerName: '系统提示音'
        - activate: true
          group: '🎶Audios音效角色'
          mode: 0
          name: '章节转场'
          regex: '(衔接标题音效)'
          speakerId: 'audio_audio91'
          speakerName: '章节转场'
        - activate: true
          group: '🎶Audios音效角色'
          mode: 0
          name: '正文转场'
          regex: '(衔接正文音效)'
          speakerId: 'audio_audio92'
          speakerName: '正文转场'
    """.trimIndent()

    private val inlineAudiosReplacesYaml = """
        - activate: true
          group: '01场景动作音效'
          name: '推开木门'
          regex: true
          source: '((?![^()]*\))(?:推开|拉开)[^，。！？\n]{0,6}?木门)'
          target: '${'$'}1(古门开音效)'
        - activate: true
          group: '01场景动作音效'
          name: '脚步声植入'
          regex: true
          source: '((?![^()]*\))(?:急促的)?脚步声)'
          target: '${'$'}1(急促脚步音效)'
        - activate: false
          group: '99调度方案'
          name: '裁判调度方案一-句首触发'
          regex: true
          source: '^([^，。！？\r\n()]{0,40})(\([^()\r\n]{1,22}音效\))(.*)$'
          target: '${'$'}2${'$'}1${'$'}3'
        - activate: false
          group: '99调度方案'
          name: '裁判调度方案二-句末触发'
          regex: true
          source: '^([^()\r\n]{1,40})(\([^()\r\n]{1,22}音效\))([，。！？]?)(.*)$'
          target: '${'$'}1${'$'}3${'$'}2${'$'}4'
        - activate: true
          group: '99章节与系统桥接'
          name: '章节转场音效'
          regex: true
          source: '^(第\d+章\s+[^\r\n]+)$'
          target: '(衔接标题音效)<<标题>>${'$'}1(衔接正文音效)'
        - activate: true
          group: '99章节与系统桥接'
          name: '系统提示音效桥接'
          regex: true
          source: '【([^】\r\n]+)】'
          target: '(系统对话音效)“<<系统>>[e6]${'$'}1”'
    """.trimIndent()

    private val inlineDatetimeYaml = """
        - activate: true
          group: '主规则-推荐启用'
          name: '日期YYYY-MM-DD'
          regex: true
          source: '(\d{4})-(\d{1,2})-(\d{1,2})'
          target: '${'$'}1年${'$'}2月${'$'}3日'
        - activate: true
          group: '主规则-推荐启用'
          name: '英文pm时间'
          regex: true
          source: '(?i)(\d{1,2}):(\d{2})\s*pm'
          target: '${'$'}1点${'$'}2分'
        - activate: true
          group: '主规则-推荐启用'
          name: '人民币金额'
          regex: true
          source: '￥(\d+)'
          target: '${'$'}1元'
    """.trimIndent()

    private val inlinePolyphoneYaml = """
        - activate: true
          group: '同音安全替换'
          name: '干嘛'
          regex: false
          source: '干嘛'
          target: '淦蔴'
        - activate: true
          group: '同音安全替换'
          name: '抽中'
          regex: false
          source: '抽中'
          target: '抽仲'
        - activate: true
          group: '高危尾随空格拦截测试'
          name: '头/tóu '
          regex: false
          source: '头'
          target: 'tóu '
        - activate: true
          group: '拼音规则测试'
          name: '头发fà'
          regex: false
          source: '头发'
          target: '头fà'
    """.trimIndent()

    private val inlineEngineConfigYaml = """
        audio:
        - !!org.nobody.multitts.tts.speaker.Speaker
          code: audio04
          name: 古门开
          param: audio-04.mp3
          sampleRate: 48000
        - !!org.nobody.multitts.tts.speaker.Speaker
          code: audio12
          name: 脚步声
          param: audio-12.mp3
          sampleRate: 48000
        - !!org.nobody.multitts.tts.speaker.Speaker
          code: audio88
          name: 系统提示音
          param: audio-88.mp3
          sampleRate: 48000
        - !!org.nobody.multitts.tts.speaker.Speaker
          code: audio91
          name: 章节转场
          param: audio-91.mp3
          sampleRate: 48000
        - !!org.nobody.multitts.tts.speaker.Speaker
          code: audio92
          name: 正文转场
          param: audio-92.mp3
          sampleRate: 48000
    """.trimIndent()

    private fun buildTestEngine(): SoundAndRuleEngine {
        val audiosReplaces = MultiTtsRuleCodec.parseReplacesYaml(inlineAudiosReplacesYaml)
        val soundRoles = MultiTtsRuleCodec.parseSoundRolesYaml(inlineAudiosRolesYaml)
        val datetimeRules = MultiTtsRuleCodec.parseReplacesYaml(inlineDatetimeYaml)
        val polyphoneRules = MultiTtsRuleCodec.parseReplacesYaml(inlinePolyphoneYaml)
        val audioAssets = MultiTtsRuleCodec.parseAudiosEngineConfigYaml(null, inlineEngineConfigYaml)
        return SoundAndRuleEngine(
            initialAudiosReplaces = audiosReplaces,
            initialSoundRoles = soundRoles,
            initialAudioAssets = audioAssets,
            initialDatetimeRules = datetimeRules,
            initialPolyphoneRules = polyphoneRules
        )
    }

    private fun buildSingleEntryZip(entryName: String, content: String): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(content.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        return bos.toByteArray()
    }

    private fun newCoordinator(engine: SoundAndRuleEngine): AttributionCoordinator {
        val nerModel = resolveAssetFile("ner_model.json").inputStream().use { NerModelData.load(it) }
        val voices = resolveFixtureFile("voice_catalog.json").inputStream().use { VoicePackCodec.loadCatalogJson(it) }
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
    fun test_load_packs_and_detect_kind() {
        val engine = buildTestEngine()
        val counts = engine.getCurrentRuleCounts()
        assertEquals(6, counts.soundReplaceActiveCount)
        assertEquals(5, counts.soundRolesCount)
        assertEquals(5, counts.audioAssetsCount)
        assertEquals(3, counts.datetimeActiveCount)
        assertEquals(2, counts.polyphoneSafeCount)
        assertEquals(1, counts.polyphoneBlockedSpaceCount)
        assertEquals(1, counts.polyphonePinyinCount)

        // 自动包类型识别校验
        val rolesZip = buildSingleEntryZip("roles.yaml", inlineAudiosRolesYaml)
        assertEquals(ImportedPackKind.AUDIOS_ROLES, MultiTtsRuleCodec.inspectImportedBytes("roles.zip", rolesZip).first)
        val repZip = buildSingleEntryZip("replaces.yaml", inlineAudiosReplacesYaml)
        assertEquals(ImportedPackKind.AUDIOS_REPLACES, MultiTtsRuleCodec.inspectImportedBytes("rep.zip", repZip).first)
        val ppZip = buildSingleEntryZip("replaces.yaml", inlinePolyphoneYaml)
        assertEquals(ImportedPackKind.READING_POLYPHONE, MultiTtsRuleCodec.inspectImportedBytes("pp.zip", ppZip).first)
        val dtZip = buildSingleEntryZip("replaces.yaml", inlineDatetimeYaml)
        assertEquals(ImportedPackKind.READING_DATETIME, MultiTtsRuleCodec.inspectImportedBytes("dt.zip", dtZip).first)
    }

    @Test
    fun test_audios_sound_effects_trigger_sentence_start_and_end() = runTest {
        val engine = buildTestEngine()
        val coordinator = newCoordinator(engine)

        val p = "他推开沉重的木门，轻手轻脚地走了进去，门外传来一阵急促的脚步声。“砰！”林七夜脸色一变，“有人闯进来了！”"
        val decStart = coordinator.attributeParagraph(
            bookName = "音效测试书",
            paragraph = p,
            settings = ProxySettings(
                enableSoundEffects = true,
                enableReadingRules = true,
                soundEffectPosition = SoundEffectPosition.SENTENCE_START
            )
        )

        val effects = decStart.filter { it.segment.type == SegmentType.SOUND_EFFECT }
        assertEquals("句首应触发推门与脚步 2 个音效，实际: ${effects.map { it.segment.text }}", 2, effects.size)
        effects.forEach { ef ->
            assertTrue("音效 speakerId 必须带 audio_ 前缀", ef.assignedVoiceId.startsWith("audio_"))
        }

        val spokenTexts = decStart.filter { it.segment.type != SegmentType.SOUND_EFFECT }.joinToString(" ") { it.segment.text }
        assertFalse("朗读人声绝对不能包含 (xxx音效) 文字: $spokenTexts", spokenTexts.contains("音效)"))

        // 验证句末触发模式：首个音效应在第一段叙述人声之后触发
        val pDoor = "他用力推开沉重的木门走了进去。"
        val decEnd = coordinator.attributeParagraph(
            bookName = "音效句末书",
            paragraph = pDoor,
            settings = ProxySettings(
                enableSoundEffects = true,
                enableReadingRules = true,
                soundEffectPosition = SoundEffectPosition.SENTENCE_END
            )
        )
        val firstSfxIdx = decEnd.indexOfFirst { it.segment.type == SegmentType.SOUND_EFFECT }
        val firstSpeechIdx = decEnd.indexOfFirst { it.segment.type == SegmentType.NARRATION }
        assertTrue("句末触发模式下音效索引($firstSfxIdx)应位于人声索引($firstSpeechIdx)之后", firstSfxIdx > firstSpeechIdx)
    }

    @Test
    fun test_camera_and_prosody_protection_no_word_splitting() = runTest {
        val engine = buildTestEngine()
        val coordinator = newCoordinator(engine)
        val settings = ProxySettings(
            enableSoundEffects = true,
            enableReadingRules = true,
            enableProsodyProtection = true,
            allowLatinPinyinRules = false
        )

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
            assertEquals("整句话包含摄像头的旁白应连贯在同一片段内，实际拆出了 ${speechDecs.size} 段: ${speechDecs.map { it.segment.text }}", 1, speechDecs.size)
        }
    }

    @Test
    fun test_system_chapter_bridge_and_datetime_polyphone_rules() = runTest {
        val engine = buildTestEngine()
        val coordinator = newCoordinator(engine)
        val activeSettings = ProxySettings(
            enableSoundEffects = true,
            enableReadingRules = true,
            enableProsodyProtection = true
        )

        val titleSysText = "第12章 午夜惊变\n【叮！获得任务奖励：￥500，请在2026-12-16下午3:30pm前确认！】"
        val decs = ArrayList<com.multitts.assigner.proxy.compat.AttributionDecision>()
        for (line in titleSysText.lines()) {
            decs.addAll(coordinator.attributeParagraph("系统章节书", line, activeSettings))
        }
        val combinedSpeech = decs.filter { it.segment.type != SegmentType.SOUND_EFFECT }.joinToString(" | ") { it.segment.text }
        assertFalse("不能念出 <<标题>> 或 <<系统>>: $combinedSpeech", combinedSpeech.contains("<<"))
        assertFalse("不能念出 [e6] 情绪标注: $combinedSpeech", combinedSpeech.contains("[e"))
        assertTrue("日期应转为中文朗读: $combinedSpeech", combinedSpeech.contains("2026年12月16日"))
        assertTrue("时间应转为中文朗读: $combinedSpeech", combinedSpeech.contains("3点30分"))
        assertTrue("金额应转为中文朗读: $combinedSpeech", combinedSpeech.contains("500元"))
        assertTrue("章节或系统应触发至少 1 个转场/提示音效", decs.any { it.segment.type == SegmentType.SOUND_EFFECT })

        // 多音词安全汉字规则 vs 拉丁拼音开关验证
        val safeOnly = engine.applyReadingRulesToSpeechText(
            "干嘛呢？这是抽中了还是头发微卷？",
            ProxySettings(enableReadingRules = true, allowLatinPinyinRules = false, enableProsodyProtection = true)
        ).first
        assertTrue("安全同音字规则(干嘛->淦蔴 / 抽中->抽仲)应生效: $safeOnly", safeOnly.contains("淦蔴") && safeOnly.contains("抽仲"))
        assertFalse("关闭拉丁拼音开关时不该产出 fà: $safeOnly", safeOnly.contains("fà"))

        val withPinyin = engine.applyReadingRulesToSpeechText(
            "她头发微卷，头顶闪亮。",
            ProxySettings(enableReadingRules = true, allowLatinPinyinRules = true, enableProsodyProtection = true)
        ).first
        assertTrue("开启拼音开关后拼音规则生效(fà): $withPinyin", withPinyin.contains("fà"))
        assertFalse("即使开启拼音开关也绝不放行带空格拆字的 头/tóu : $withPinyin", withPinyin.contains("tóu"))
    }

    @Test
    fun test_indexed_execution_matches_sequential_100_percent() {
        val engine = buildTestEngine()
        val settings = ProxySettings(enableSoundEffects = true, soundEffectPosition = SoundEffectPosition.SENTENCE_START)
        val samples = listOf(
            "他推开沉重的木门，轻手轻脚地走了进去，门外传来一阵急促的脚步声。",
            "第15章 暗夜潜行",
            "【叮！系统警告：请尽快寻找安全屋。】",
            "这是一段没有任何特殊动作的普通叙事文本。"
        )
        for (sample in samples) {
            val indexedOut = engine.preprocessParagraphForSoundEffects(sample, settings).text
            val sequentialOut = engine.preprocessSequentialWithoutIndexForTest(sample, settings)
            assertEquals("倒排索引加速结果必须与全量顺序遍历一致: $sample", sequentialOut, indexedOut)
        }
    }

    @Test
    fun test_wav_merge_with_custom_gaps_and_volume_scaling() {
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
        assertEquals(9840, parsed.pcmBytes.size)

        // v7.2.0 默认状态兼容测试（默认逐句直控切音，零内置音效/规则）
        val legacyJson = """{"httpServerPort":18775,"activeBookTitle":"诡秘之主"}"""
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<ProxySettings>(legacyJson)
        assertEquals(DownstreamMode.DIRECT_ANDROID_TTS, decoded.downstreamMode)
        assertFalse(decoded.enableSoundEffects)
        assertFalse(decoded.enableReadingRules)
        assertEquals(0.85f, decoded.soundEffectVolume, 0.01f)
        assertEquals(SoundEffectPosition.SENTENCE_START, decoded.soundEffectPosition)
        assertTrue(decoded.enableAutoSoundNameMatch)
        assertTrue(decoded.enableProsodyProtection)
        assertFalse(decoded.allowLatinPinyinRules)
    }

    @Test
    fun test_auto_sound_name_match_fallback_and_lightweight_mode() = runTest {
        // 仅导入音频素材（无任何 replaces.yaml 与 roles.yaml），验证按音效名称兜底触发 & 跳过装饰性标题
        val assets = listOf(
            com.multitts.assigner.proxy.rules.AudioEffectAssetEntry(
                speakerId = "audio_header",
                code = "h1",
                displayName = "⬇️天气环境⬇️",
                mp3FileName = "header.mp3"
            ),
            com.multitts.assigner.proxy.rules.AudioEffectAssetEntry(
                speakerId = "audio_thunder",
                code = "t1",
                displayName = "雷声",
                mp3FileName = "thunder.mp3"
            )
        )
        val engine = SoundAndRuleEngine(initialAudioAssets = assets)
        val coordinator = newCoordinator(engine)

        val lightSettings = ProxySettings(
            inferenceMode = com.multitts.assigner.proxy.compat.InferenceMode.LIGHT_ONNX,
            enableSoundEffects = true,
            enableAutoSoundNameMatch = true,
            soundEffectPosition = SoundEffectPosition.SENTENCE_START
        )
        val decs = coordinator.attributeParagraph(
            bookName = "轻量音效兜底测试",
            paragraph = "窗外突然响起一阵震耳欲聋的雷声，天气环境骤变。",
            settings = lightSettings
        )
        val effects = decs.filter { it.segment.type == SegmentType.SOUND_EFFECT }
        assertEquals("轻量模式下名称兜底应仅命中雷声音效，跳过⬇️天气环境⬇️标题", 1, effects.size)
        assertEquals("audio_thunder", effects.first().assignedVoiceId)

        // 关闭按音效名称自动匹配后不再兜底触发
        val offDecs = coordinator.attributeParagraph(
            bookName = "轻量音效兜底关闭测试",
            paragraph = "窗外突然响起一阵震耳欲聋的雷声。",
            settings = lightSettings.copy(enableAutoSoundNameMatch = false)
        )
        assertTrue(offDecs.none { it.segment.type == SegmentType.SOUND_EFFECT })
    }

    @Test
    fun test_polyphone_yaml_with_sound_comment_is_not_misclassified_as_audios() {
        val polyphoneWithSoundComment = """
            # 说明：本多音词表兼容 Audios音效，请勿误删 (示例音效) 注释
            - activate: true
              group: '多音词（配合Audios音效使用）'
              name: '⚠️ 写在开头说明'
              regex: false
              source: '// 注释'
              target: '本包用于修正多音词，不影响(雷声音效)'
            - activate: true
              group: '常用多音词'
              name: '干嘛'
              regex: false
              source: '干嘛'
              target: '淦蔴'
            - activate: true
              group: '常用多音词'
              name: '银行'
              regex: false
              source: '银行'
              target: '银航'
        """.trimIndent()

        val zipBytes = buildSingleEntryZip("多音词规则.yaml", polyphoneWithSoundComment)
        val (kind, yamls) = MultiTtsRuleCodec.inspectImportedBytes("polyphone.zip", zipBytes)
        assertEquals("含音效注释的多音词包不应被误判为音效触发规则", ImportedPackKind.READING_POLYPHONE, kind)
        assertTrue(yamls.containsKey("replaces.yaml"))

        val extracted = MultiTtsRuleCodec.extractReadingReplacesYaml("polyphone.zip", zipBytes)
        val parsed = MultiTtsRuleCodec.parseReplacesYaml(extracted)
        assertEquals(3, parsed.size)
        assertEquals("银航", parsed.last().target)
    }

    @Test
    fun test_yaml_parser_supports_bom_class_tag_indented_list_and_any_field_order() {
        val exoticYaml = "\uFEFF" + """
            replaces:
              - !!org.nobody.multitts.tts.replace.ReplaceRule
                name: '重来'
                source: '重来'
                target: '崇来'
                regex: false
                activate: true
                group: '类标签分组'
              - name: '调换顺序字段'
                group: '乱序分组'
                source: '血泊'
                target: '血泼'
                regex: false
                activate: true
              - source: '行长'
                target: '航长'
                activate: false
        """.trimIndent()

        val parsed = MultiTtsRuleCodec.parseReplacesYaml(exoticYaml)
        assertEquals("应完整解析带 BOM、缩进、类标签及任意字段顺序的全部 3 条规则", 3, parsed.size)
        assertEquals("重来", parsed[0].name)
        assertEquals("崇来", parsed[0].target)
        assertEquals("类标签分组", parsed[0].group)
        assertEquals("血泼", parsed[1].target)
        assertEquals("乱序分组", parsed[1].group)
        assertEquals("航长", parsed[2].target)
        assertFalse(parsed[2].activate)
    }

    @Test
    fun test_disabled_datetime_main_rule_stays_off() {
        val disabledMainRule = MultiTtsRuleCodec.parseReplacesYaml(
            """
            - activate: false
              group: '主规则-推荐启用'
              name: '人民币金额'
              regex: true
              source: '￥(\d+)'
              target: '${'$'}1元'
            """.trimIndent()
        )
        val engine = SoundAndRuleEngine(initialDatetimeRules = disabledMainRule)
        assertEquals("用户已关闭的主规则不应被强行编译启用", 0, engine.getCurrentRuleCounts().datetimeActiveCount)
        val (spoken, _) = engine.applyReadingRulesToSpeechText(
            text = "他付了￥500。",
            settings = ProxySettings(enableReadingRules = true, enableDatetimeRules = true)
        )
        assertEquals("关闭后不应再替换￥500", "他付了￥500。", spoken)
    }
}
