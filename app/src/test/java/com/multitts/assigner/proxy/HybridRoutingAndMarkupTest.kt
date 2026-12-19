package com.multitts.assigner.proxy

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.AssignOptions
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.data.repo.OnlineEngineMeta
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.VoiceAssigner
import com.multitts.assigner.engine.VoicePackImporter
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.bridge.MultiTtsMarkupInjector
import com.multitts.assigner.proxy.bridge.OnlineTtsClient
import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.InferenceTier
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.UtteranceSegment
import com.multitts.assigner.proxy.compat.toVoiceSpeaker
import com.multitts.assigner.proxy.rules.ReplaceRuleItem
import com.multitts.assigner.proxy.rules.SoundAndRuleEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HybridRoutingAndMarkupTest {

    private fun loadNerModel(): NerModelData {
        val candidates = listOf(
            File("src/main/assets/ner_model.json"),
            File("app/src/main/assets/ner_model.json")
        )
        return candidates.first { it.exists() }.inputStream().use { NerModelData.load(it) }
    }

    @Test
    fun test_markup_injection_explicit_bucket_and_colon_rule() {
        val model = loadNerModel()
        val voices = listOf(
            VoiceProfile(
                id = "bytedance_BV119_24k",
                engineCode = "bytedance",
                engineName = "字节离线",
                speakerCode = "BV119_24k",
                displayName = "男主音色",
                speakerName = "字节离线•男主音色",
                gender = Gender.MALE,
                pool = VoicePool.YOUNG_MALE,
                tier = VoiceTier.S,
                naturalnessScore = 96.0
            ).toVoiceSpeaker(),
            VoiceProfile(
                id = "microsoft_zh-CN-XiaoxiaoNeural",
                engineCode = "microsoft",
                engineName = "微软离线",
                speakerCode = "zh-CN-XiaoxiaoNeural",
                displayName = "晓晓",
                speakerName = "微软离线•晓晓",
                gender = Gender.FEMALE,
                pool = VoicePool.YOUNG_FEMALE,
                tier = VoiceTier.S,
                naturalnessScore = 98.0
            ).toVoiceSpeaker()
        )
        val reg = RoleRegistry(
            modelData = model,
            initialVoices = voices,
            initialRoles = listOf(
                RoleEntry(
                    name = "林北",
                    group = "测试书",
                    speakerId = "bytedance_BV119_24k",
                    speakerName = "字节离线•男主音色",
                    gender = Gender.MALE,
                    isDynamic = false
                )
            )
        )

        val paragraph = "林北说道“小心前方！”话音刚落，门卫大喊“站住别动”接着【系统提示：前方高能】"
        val q1Start = paragraph.indexOf("“小心前方！”")
        val q1End = q1Start + "“小心前方！”".length
        val q2Start = paragraph.indexOf("“站住别动”")
        val q2End = q2Start + "“站住别动”".length
        val sysStart = paragraph.indexOf("【系统提示：前方高能】")
        val sysEnd = sysStart + "【系统提示：前方高能】".length

        val decisions = listOf(
            AttributionDecision(
                segment = UtteranceSegment(0, SegmentType.DIALOGUE, "小心前方！", "“小心前方！”", q1Start, q1End),
                speakerKey = "林北",
                speakerDisplayName = "林北",
                assignedVoiceId = "bytedance_BV119_24k",
                assignedVoiceName = "男主音色",
                gender = Gender.MALE,
                confidence = 0.99,
                tierUsed = InferenceTier.STATE_MACHINE,
                reason = "显式"
            ),
            AttributionDecision(
                segment = UtteranceSegment(1, SegmentType.DIALOGUE, "站住别动", "“站住别动”", q2Start, q2End),
                speakerKey = "门卫",
                speakerDisplayName = "门卫",
                assignedVoiceId = "bytedance_BV119_24k",
                assignedVoiceName = "青年男",
                gender = Gender.MALE,
                confidence = 0.85,
                tierUsed = InferenceTier.STATE_MACHINE,
                reason = "动态"
            ),
            AttributionDecision(
                segment = UtteranceSegment(2, SegmentType.SYSTEM, "系统提示：前方高能", "【系统提示：前方高能】", sysStart, sysEnd),
                speakerKey = "__SYSTEM__",
                speakerDisplayName = "系统提示",
                assignedVoiceId = "microsoft_zh-CN-XiaoxiaoNeural",
                assignedVoiceName = "晓晓",
                gender = Gender.FEMALE,
                confidence = 1.0,
                tierUsed = InferenceTier.SYSTEM_RULE,
                reason = "系统"
            )
        )

        // 1. 默认设置：已知角色直注真名，临时龙套回落通用路人桶“青年男”，紧跟汉字自动补冒号，系统保留原貌
        val res1 = MultiTtsMarkupInjector.injectRoleMarkup(
            originalParagraph = paragraph,
            decisions = decisions,
            roleRegistry = reg,
            bookGroup = "测试书",
            settings = ProxySettings(fallbackDynamicRoleToGenericBucket = true, injectSystemMarkup = false)
        )
        assertEquals(2, res1.injectedCount)
        assertTrue("紧跟汉字 '道' 后应自动补冒号并注 <<林北>>: ${res1.annotatedText}", res1.annotatedText.contains("林北说道：“<<林北>>小心前方！”"))
        assertTrue("未登记动态角色回落青年男且前导 '喊' 补冒号: ${res1.annotatedText}", res1.annotatedText.contains("门卫大喊：“<<青年男>>站住别动”"))
        assertTrue("默认保留系统提示原貌: ${res1.annotatedText}", res1.annotatedText.endsWith("【系统提示：前方高能】"))

        // 2. 已含 <<>> 不重复注入
        val alreadyTagged = "“<<林北>>别再重注！”"
        val decRepeat = listOf(
            AttributionDecision(
                segment = UtteranceSegment(0, SegmentType.DIALOGUE, "别再重注！", alreadyTagged, 0, alreadyTagged.length),
                speakerKey = "林北",
                speakerDisplayName = "林北",
                assignedVoiceId = "bytedance_BV119_24k",
                assignedVoiceName = "男主音色",
                gender = Gender.MALE,
                confidence = 0.99,
                tierUsed = InferenceTier.STATE_MACHINE,
                reason = "显式"
            )
        )
        val resRepeat = MultiTtsMarkupInjector.injectRoleMarkup(alreadyTagged, decRepeat, reg, "测试书", ProxySettings())
        assertEquals(0, resRepeat.injectedCount)
        assertEquals(alreadyTagged, resRepeat.annotatedText)

        // 3. 关闭路人桶开关后直接注原人名
        val resDirectName = MultiTtsMarkupInjector.injectRoleMarkup(
            originalParagraph = paragraph,
            decisions = decisions,
            roleRegistry = reg,
            bookGroup = "测试书",
            settings = ProxySettings(fallbackDynamicRoleToGenericBucket = false, injectSystemMarkup = true)
        )
        assertTrue("关闭路人桶开关应直注门卫: ${resDirectName.annotatedText}", resDirectName.annotatedText.contains("“<<门卫>>站住别动”"))
        assertTrue("开启系统注入应注 <<系统提示>>: ${resDirectName.annotatedText}", resDirectName.annotatedText.contains("<<系统提示>>"))
    }

    @Test
    fun test_polyphone_rules_strictly_preserve_role_markup_tags() {
        // 假设多音词会把“长”改为“张”或把“主角”改掉，角色标签内部也绝不允许被破坏
        val engine = SoundAndRuleEngine(
            initialPolyphoneRules = listOf(
                ReplaceRuleItem(name = "村长读音", regex = false, source = "长", target = "zhǎng", activate = true),
                ReplaceRuleItem(name = "重读", regex = false, source = "重", target = "众", activate = true)
            )
        )
        val input = "“<<老村长>>前面路很重，小心！”"
        val out = engine.applyReadingRulesToSpeechText(
            text = input,
            settings = ProxySettings(enableReadingRules = true, allowLatinPinyinRules = true, enableProsodyProtection = true),
            collectTraces = false,
            preserveRoleMarkup = true
        ).first

        assertTrue("<<老村长>> 角色标签必须丝毫无损: $out", out.contains("<<老村长>>"))
        assertTrue("台词正文应被正常替换(众): $out", out.contains("很众"))
    }

    @Test
    fun test_multitts_multi_engine_online_offline_and_voice_pool_import() {
        val multiEnginesYaml = """
            - !!org.nobody.multitts.tts.engine.Engine
              code: 'microsoft'
              name: '微软离线'
              type: 'inner'
            - !!org.nobody.multitts.tts.engine.Engine
              code: 'mstrans'
              name: '微软在线Neural'
              type: 'http'
              param: '{"url":"https://example.tts/synth?text={{speakText}}&voice={{voiceCode}}","method":"GET"}'
        """.trimIndent()

        val multiConfigYaml = """
            microsoft:
            - !!org.nobody.multitts.tts.speaker.Speaker
              code: 'zh-CN-YunxiNeural'
              name: '云希离线'
              gender: 1
              sampleRate: 24000
              type: 0
            mstrans:
            - !!org.nobody.multitts.tts.speaker.Speaker
              code: 'zh-CN-XiaoxiaoNeural'
              name: '晓晓在线'
              gender: 0
              sampleRate: 24000
              type: 1
        """.trimIndent()

        val pack = VoicePackImporter.parseYamlPairRich(multiEnginesYaml, multiConfigYaml)
        assertEquals(2, pack.voices.size)
        val yunxi = pack.voices.first { it.id == "microsoft_zh-CN-YunxiNeural" }
        val xiaoxiao = pack.voices.first { it.id == "mstrans_zh-CN-XiaoxiaoNeural" }
        assertFalse("type=0 应识别为离线", yunxi.isOnline)
        assertTrue("type=1 + http 应识别为在线", xiaoxiao.isOnline)
        assertEquals("微软离线", yunxi.engineName)
        assertEquals("微软在线Neural", xiaoxiao.engineName)

        // voice_pool.yaml 导入（跳过停用项与 Audios 音效组）
        val voicePoolYaml = """
            - !!org.nobody.multitts.tts.role.VoiceItem
              activate: true
              group: '微软在线'
              name: '云希在线'
              value: 'mstrans_zh-CN-YunxiNeural'
            - !!org.nobody.multitts.tts.role.VoiceItem
              activate: false
              group: '停用组'
              name: '不应导入'
              value: 'bytedance_BV001'
            - !!org.nobody.multitts.tts.role.VoiceItem
              activate: true
              group: '🎶Audios音效'
              name: '推门'
              value: 'audio_audio04'
            - !!org.nobody.multitts.tts.role.VoiceItem
              activate: true
              group: '字节离线'
              name: '武侠男声'
              value: 'bytedance_BV119_24k'
        """.trimIndent()
        val poolPack = VoicePackImporter.importPackFromStream(
            "voice_pool.yaml",
            ByteArrayInputStream(voicePoolYaml.toByteArray(StandardCharsets.UTF_8))
        )
        assertEquals(2, poolPack.voices.size)
        assertTrue(poolPack.voices.first { it.id == "mstrans_zh-CN-YunxiNeural" }.isOnline)
        assertFalse(poolPack.voices.first { it.id == "bytedance_BV119_24k" }.isOnline)

        // 测试 .zip 包流式解析
        val zipBos = ByteArrayOutputStream()
        ZipOutputStream(zipBos).use { zos ->
            zos.putNextEntry(ZipEntry("engines.yaml"))
            zos.write(multiEnginesYaml.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("config.yaml"))
            zos.write(multiConfigYaml.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val zipPack = VoicePackImporter.importPackFromStream("mixed_pack.zip", ByteArrayInputStream(zipBos.toByteArray()))
        assertEquals(2, zipPack.voices.size)
        assertTrue(zipPack.engines.first { it.engineCode == "mstrans" }.isOnline)
    }

    @Test
    fun test_voice_source_scope_filtering_and_hybrid_routing_plan() {
        val offlineMale = VoiceProfile(
            id = "bytedance_BV119_24k",
            engineCode = "bytedance",
            engineName = "字节离线",
            speakerCode = "BV119_24k",
            displayName = "武侠男",
            speakerName = "字节离线•武侠男",
            gender = Gender.MALE,
            pool = VoicePool.YOUNG_MALE,
            tier = VoiceTier.S,
            naturalnessScore = 95.0,
            isOnline = false
        )
        val onlineMale = VoiceProfile(
            id = "mstrans_zh-CN-YunxiNeural",
            engineCode = "mstrans",
            engineName = "微软在线",
            speakerCode = "zh-CN-YunxiNeural",
            displayName = "云希在线",
            speakerName = "微软在线•云希在线",
            gender = Gender.MALE,
            pool = VoicePool.YOUNG_MALE,
            tier = VoiceTier.S,
            naturalnessScore = 99.0,
            isOnline = true
        )
        val roles = listOf(RoleItem(name = "男主", dialogueCount = 20, totalCount = 40, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG))
        val engines = setOf("bytedance", "mstrans")

        val onlyOffline = VoiceAssigner.assign(
            roles, listOf(offlineMale, onlineMale), emptyMap(),
            AssignOptions(enabledEngines = engines, voiceSourceScope = VoiceSourceScope.OFFLINE_ONLY)
        ).roles.first()
        assertEquals("仅离线应跳过分更高但属在线的音色", "bytedance_BV119_24k", onlyOffline.speakerId)

        val onlyOnline = VoiceAssigner.assign(
            roles, listOf(offlineMale, onlineMale), emptyMap(),
            AssignOptions(enabledEngines = engines, voiceSourceScope = VoiceSourceScope.ONLINE_ONLY)
        ).roles.first()
        assertEquals("仅在线应选在线音色", "mstrans_zh-CN-YunxiNeural", onlyOnline.speakerId)

        // 验证下游智能路由决策：纯离线整段直通 vs 含在线/本地音效混拼路由
        val store = OnlineEngineConfigStore(null)
        store.mergeImported(
            engines = listOf(OnlineEngineMeta(engineCode = "mstrans", isOnline = true)),
            onlineIds = setOf("mstrans_zh-CN-YunxiNeural"),
            offlineIds = setOf("bytedance_BV119_24k")
        )
        val client = MultiTtsDownstreamClient(context = null, onlineEngineConfigStore = store)
        val offlineDec = AttributionDecision(
            segment = UtteranceSegment(0, SegmentType.DIALOGUE, "你好", "“你好”", 0, 4),
            speakerKey = "张三",
            speakerDisplayName = "张三",
            assignedVoiceId = "bytedance_BV119_24k",
            assignedVoiceName = "武侠男",
            gender = Gender.MALE,
            confidence = 0.95,
            tierUsed = InferenceTier.STATE_MACHINE,
            reason = "显式"
        )
        val markupSettings = ProxySettings(downstreamMode = DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH)
        assertEquals(
            MultiTtsDownstreamClient.BatchRoutingPlan.WHOLE_PARAGRAPH_MARKUP_PASSTHROUGH,
            client.inspectBatchRoutingPlan(listOf(offlineDec), markupSettings, null, "“你好”")
        )

        val mixedDec = offlineDec.copy(assignedVoiceId = "mstrans_zh-CN-YunxiNeural", assignedVoiceCode = "zh-CN-YunxiNeural")
        assertEquals(
            MultiTtsDownstreamClient.BatchRoutingPlan.SEGMENTED_HYBRID_ROUTING,
            client.inspectBatchRoutingPlan(listOf(offlineDec, mixedDec), markupSettings, null, "“你好”“我来了”")
        )
    }

    @Test
    fun test_online_http_template_and_edge_sec_ms_gec() {
        val meta = OnlineEngineMeta(
            engineCode = "customhttp",
            engineName = "定制HTTP",
            engineType = "http",
            isOnline = true,
            urlTemplate = "https://tts.example.org/synth?speaker={{voiceCode}}&speed={{speed}}",
            method = "POST",
            headers = mapOf("X-Voice" to "{{voiceCode}}"),
            bodyTemplate = """{"text":"{{speakText}}","voice":"{{voice}}","speed":{{speakSpeed}}}"""
        )
        val spec = OnlineTtsClient.buildHttpRequestSpec(
            meta = meta,
            voiceParam = "",
            text = "你好\"世界\"",
            speakerCode = "female_01",
            speed = 60
        )
        assertNotNull(spec)
        assertEquals("POST", spec!!.method)
        assertTrue(spec.url.contains("speaker=female_01"))
        assertTrue(spec.url.contains("speed=60"))
        assertTrue("JSON body 应自动转义引号", spec.body.contains("""你好\"世界\""""))

        // 验证 Edge Sec-MS-GEC SHA-256 为标准 64 位十六进制大写字符串，且同 5 分钟窗口幂等
        val gec1 = OnlineTtsClient.buildEdgeSecMsGec(1_700_000_100L)
        val gec2 = OnlineTtsClient.buildEdgeSecMsGec(1_700_000_250L)
        assertEquals(64, gec1.length)
        assertEquals(gec1, gec2)
        val ssml = OnlineTtsClient.buildEdgeSsml("A & B <测试>", "zh-CN-XiaoxiaoNeural", 50)
        assertTrue(ssml.contains("A &amp; B &lt;测试&gt;"))
        assertTrue(ssml.contains("rate='+0%'"))
    }
}
