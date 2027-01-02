package com.multitts.assigner.proxy

import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.attribution.TextSegmenter
import com.multitts.assigner.proxy.bridge.LegadoHttpTtsServer
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.InferenceTier
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.compat.VoicePackCodec
import com.multitts.assigner.proxy.inference.GgufHeaderInspector
import com.multitts.assigner.proxy.inference.LocalLlamaServerBackend
import com.multitts.assigner.proxy.inference.LocalLlmBackend
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.engine.NerModelData
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpecialScenariosAndGatingTest {

    private fun resolveAssetFile(rel: String): File {
        val candidates = listOf(File("src/main/assets/$rel"), File("app/src/main/assets/$rel"))
        return candidates.first { it.exists() }
    }

    private fun resolveFixtureFile(rel: String): File {
        val candidates = listOf(
            File("src/test/resources/fixtures/$rel"),
            File("app/src/test/resources/fixtures/$rel")
        )
        return candidates.first { it.exists() }
    }

    private fun newEnv(): Triple<RoleRegistry, DialogueStateMachine, ModelLifecycleManager> {
        val nerModel = resolveAssetFile("ner_model.json").inputStream().use { NerModelData.load(it) }
        val voices = resolveFixtureFile("voice_catalog.json").inputStream().use { VoicePackCodec.loadCatalogJson(it) }
        val bigrams = HashSet<String>(48000).apply {
            resolveAssetFile("ner/common_bigrams.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { w ->
                    val t = w.trim()
                    if (t.length == 2) add(t)
                }
            }
        }
        val reg = RoleRegistry(nerModel, initialVoices = voices)
        val sm = DialogueStateMachine(nerModel, reg).apply { commonBigrams = bigrams }
        val mgr = ModelLifecycleManager(null, nerModel)
        return Triple(reg, sm, mgr)
    }

    @Test
    fun test_four_special_scenarios() = runTest {
        val (reg, sm, mgr) = newEnv()
        val coordinator = AttributionCoordinator(reg, sm, mgr)
        val settings = ProxySettings(
            enableFirstPersonProtagonist = true,
            enableSystemVoice = true,
            enableThoughtAttribution = true,
            enableNestedQuoteIsolation = true
        )

        // 1. 第一人称“我”与旁白分离 + 2. 系统提示面板专属音色
        val p1 = "我推开房间大门。"
        val p2 = "【叮！检测到诡异复苏，宿主获得临时庇护任务。】"
        val p3 = "我低声道：“看来今晚没法睡觉了。”"

        val d1 = coordinator.attributeParagraph("特例书", p1, settings)
        val d2 = coordinator.attributeParagraph("特例书", p2, settings)
        val d3 = coordinator.attributeParagraph("特例书", p3, settings)

        assertEquals(SpecialRoles.NARRATOR_KEY, d1[0].speakerKey)
        assertEquals(SpecialRoles.SYSTEM_KEY, d2[0].speakerKey)
        assertEquals(SpecialRoles.PROTAGONIST_KEY, d3.last().speakerKey)
        assertNotEquals("第一人称主角音色必须与旁白不同", d1[0].assignedVoiceId, d3.last().assignedVoiceId)
        assertNotEquals("系统提示音色必须与旁白不同", d1[0].assignedVoiceId, d2[0].assignedVoiceId)

        // 3. 对话内嵌转述引号隔离：李四绝对不能抢走张三整句的发言权
        val p4 = "张三冷笑一声说道：“李四昨天跟我说‘千万别进那扇门’，可笑至极。”"
        val d4 = coordinator.attributeParagraph("特例书", p4, settings)
        val dialogueD4 = d4.filter { it.segment.type == SegmentType.DIALOGUE }
        assertEquals("外层双引号必须保持为完整 1 段对白", 1, dialogueD4.size)
        assertEquals("张三", dialogueD4[0].speakerKey)

        // 4. 心理独白归属角色 vs 关闭开关回退旁白
        val p5 = "苏清浅望向窗外。‘这人的眼神怎么如此冰冷？’"
        val d5On = coordinator.attributeParagraph("特例书", p5, settings)
        val thoughtSeg = d5On.first { it.segment.type == SegmentType.THOUGHT }
        assertEquals("苏清浅", thoughtSeg.speakerKey)

        val d5Off = coordinator.attributeParagraph("特例书_关独白", p5, settings.copy(enableThoughtAttribution = false))
        assertTrue("关闭心理独白开关后全段应作为旁白", d5Off.all { it.segment.type == SegmentType.NARRATION })
    }

    @Test
    fun test_vocative_exclusion_and_gated_local_llm_with_timeout_fallback() = runTest {
        val (reg, sm, mgr) = newEnv()
        val coordinator = AttributionCoordinator(reg, sm, mgr)

        // 测试听话人反排除：老张、王涛两人在场，对话内呼唤“老张，你先走！”必须排除老张判给王涛
        val intro = "老张和王涛同时停下脚步。"
        coordinator.attributeParagraph("反排除书", intro, ProxySettings())
        val vocative = "“老张，你先走，我来殿后！”"
        val resVoc = coordinator.attributeParagraph("反排除书", vocative, ProxySettings())
        assertEquals("王涛", resVoc[0].speakerKey)

        // 测试 3 人以上群聊歧义场景：验证增强档门控触发 LocalLlmBackend
        var llmCalledCount = 0
        mgr.customLlmFactory = {
            object : LocalLlmBackend {
                override suspend fun chooseSpeaker(
                    recentAnnotatedLines: List<String>,
                    targetUtterance: String,
                    candidates: List<Pair<String, String>>,
                    currentParagraph: String?,
                    allowBlockForLock: Boolean,
                    fewShotExamples: List<com.multitts.assigner.proxy.attribution.CorrectionLearningEngine.FewShotCorrectionExample>
                ): Pair<String, String>? {
                    llmCalledCount++
                    return "陈默" to "Mock语义裁判"
                }

                override suspend fun probeReady(): Boolean = true
                override fun release() {}
            }
        }

        val enhSettings = ProxySettings(inferenceMode = InferenceMode.ENHANCED_LOCAL_LLM, localLlmTimeoutMs = 800L)
        coordinator.attributeParagraph("群聊书", "赵明、陈默和周林站在大殿中央，气氛沉重。", enhSettings)
        val groupRes = coordinator.attributeParagraph("群聊书", "“别急，再等十秒看看。”", enhSettings)
        assertTrue("多人歧义裸对话应当触发增强档门控 LLM", llmCalledCount >= 1)
        assertEquals(InferenceTier.LOCAL_LLM, groupRes[0].tierUsed)
        assertEquals("陈默", groupRes[0].speakerKey)

        // 测试增强档超时保护：即使后端阻塞超过 400ms，必须在超时内安全降级回状态机结果不抛异常
        mgr.customLlmFactory = {
            object : LocalLlmBackend {
                override suspend fun chooseSpeaker(
                    recentAnnotatedLines: List<String>,
                    targetUtterance: String,
                    candidates: List<Pair<String, String>>,
                    currentParagraph: String?,
                    allowBlockForLock: Boolean,
                    fewShotExamples: List<com.multitts.assigner.proxy.attribution.CorrectionLearningEngine.FewShotCorrectionExample>
                ): Pair<String, String>? {
                    delay(2000L)
                    return "周林" to "不会到达"
                }

                override suspend fun probeReady(): Boolean = true
                override fun release() {}
            }
        }
        val timeoutSettings = enhSettings.copy(localLlmTimeoutMs = 300L)
        val fallbackRes = coordinator.attributeParagraph("超时书", "赵明、陈默、周林对视了一眼。", timeoutSettings)
        assertFalse(fallbackRes.isEmpty())
        val line2 = coordinator.attributeParagraph("超时书", "“谁去推门？”", timeoutSettings)
        assertEquals(InferenceTier.STATE_MACHINE, line2[0].tierUsed)
        assertTrue(line2[0].reason.contains("兜底") || line2[0].reason.contains("降级"))
    }

    @Test
    fun test_wav_merge_gguf_inspector_and_legado_json() {
        // 1. WAV 跨采样率无缝拼接验证
        val wav16k = WavAudioUtils.buildSilentWav(sampleRate = 16000, durationMs = 100)
        val wav24k = WavAudioUtils.buildSilentWav(sampleRate = 24000, durationMs = 150)
        val merged = WavAudioUtils.mergeWavs(listOf(wav16k, wav24k), pauseMsBetweenChunks = 80)
        val parsed = WavAudioUtils.parseWavOrNull(merged)!!
        assertEquals(24000, parsed.sampleRate)
        assertEquals(1, parsed.channels)
        assertTrue(parsed.pcmBytes.size > 10000)

        // 2. GGUF 文件头校验器
        val tmpGguf = File.createTempFile("test_qwen_0.5b", ".gguf")
        try {
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            header.putInt(0x46554747) // GGUF magic
            header.putInt(3)          // version 3
            header.putLong(291L)      // tensor count
            tmpGguf.writeBytes(header.array())

            val info = GgufHeaderInspector.inspect(tmpGguf)
            assertTrue(info.isValid)
            assertEquals(3, info.formatVersion)
            assertEquals(291L, info.tensorCount)
        } finally {
            tmpGguf.delete()
        }

        // 3. 提示词构造与单选索引解析（0=旁白，1=路人，2..9=候选角色）
        val prompt = LocalLlamaServerBackend.buildClosedChoicePrompt(
            recentAnnotatedLines = listOf("张三看着李四，问准备好了吗。"),
            targetUtterance = "出发吧！",
            candidates = listOf("张三" to "男", "李四" to "女"),
            currentParagraph = "李四点了点头：“出发吧！”"
        )
        assertTrue(prompt.contains("0=旁白，1=路人，2=张三(男)，3=李四(女)"))
        assertTrue(prompt.contains("【目标句：出发吧！】"))
        assertEquals(SpecialRoles.NARRATOR_KEY, LocalLlamaServerBackend.parseChoiceIndex("0", listOf("张三" to "男", "李四" to "女")))
        assertEquals(SpecialRoles.PASSERBY_KEY, LocalLlamaServerBackend.parseChoiceIndex("1", listOf("张三" to "男", "李四" to "女")))
        assertEquals("张三", LocalLlamaServerBackend.parseChoiceIndex("2", listOf("张三" to "男", "李四" to "女")))
        assertEquals("李四", LocalLlamaServerBackend.parseChoiceIndex("3", listOf("张三" to "男", "李四" to "女")))

        // 4. Legado HTTP TTS 导入配置校验
        val json = LegadoHttpTtsServer.buildLegadoHttpTtsJson(18775)
        val uri = LegadoHttpTtsServer.buildLegadoImportUri(18775)
        assertTrue(json.contains("127.0.0.1:18775/tts"))
        assertTrue(json.contains("speakText"))
        assertTrue(uri.startsWith("legado://import/httpTTS?src="))
    }

    @Test
    fun test_local_llm_timeouts_update_hot_without_recreating_backend_and_unlock_limits() = runTest {
        val nerModel = resolveAssetFile("ner_model.json").inputStream().use { NerModelData.load(it) }
        val voices = resolveFixtureFile("voice_catalog.json").inputStream().use { VoicePackCodec.loadCatalogJson(it) }

        // 1. 生产实例修改实时/离线超时时热更新同一个后端实例，绝不重建/重载模型
        val mgr = ModelLifecycleManager(null, nerModel)
        val s1 = ProxySettings(
            localLlmEndpoint = "http://127.0.0.1:8080",
            ggufModelPath = "",
            localLlmTimeoutMs = 2_500L,
            localLlmOfflineTimeoutMs = 45_000L
        )
        val backend1 = mgr.acquireLocalLlmOrNull(s1) as LocalLlamaServerBackend
        assertEquals(2_500L, backend1.currentRealtimeTimeoutMs())
        assertEquals(45_000L, backend1.currentOfflineTimeoutMs())

        val s2 = s1.copy(localLlmTimeoutMs = 25_000L, localLlmOfflineTimeoutMs = 240_000L)
        val backend2 = mgr.acquireLocalLlmOrNull(s2) as LocalLlamaServerBackend
        assertTrue("仅修改超时不应重建 LocalLlamaServerBackend 实例", backend1 === backend2)
        assertEquals(25_000L, backend2.currentRealtimeTimeoutMs())
        assertEquals(240_000L, backend2.currentOfflineTimeoutMs())

        // 2. 智能协同模式不再硬锁 1200ms：设为 2500ms 且推理耗时 1500ms 时应成功命中端侧大模型
        val reg = RoleRegistry(nerModel, initialVoices = voices)
        val sm = DialogueStateMachine(nerModel, reg)
        val hybridMgr = ModelLifecycleManager(null, nerModel)
        hybridMgr.customLlmFactory = {
            object : LocalLlmBackend {
                override suspend fun chooseSpeaker(
                    recentAnnotatedLines: List<String>,
                    targetUtterance: String,
                    candidates: List<Pair<String, String>>,
                    currentParagraph: String?,
                    allowBlockForLock: Boolean,
                    fewShotExamples: List<com.multitts.assigner.proxy.attribution.CorrectionLearningEngine.FewShotCorrectionExample>
                ): Pair<String, String>? {
                    delay(1_500L)
                    return "陈默" to "慢速端侧裁判"
                }

                override suspend fun probeReady(): Boolean = true
                override fun release() {}
            }
        }
        val coord = AttributionCoordinator(reg, sm, hybridMgr)
        val hybridSettings = ProxySettings(
            inferenceMode = InferenceMode.SMART_HYBRID,
            localLlmTimeoutMs = 2_500L
        )
        coord.attributeParagraph("宽超时书", "赵明、陈默和周林在院中对峙。", hybridSettings)
        val res = coord.attributeParagraph("宽超时书", "“都先别动。”", hybridSettings)
        assertEquals("放宽实时超时后，1500ms 推理不应再被旧版 1200ms 硬上限截断", InferenceTier.LOCAL_LLM, res[0].tierUsed)
        assertEquals("陈默", res[0].speakerKey)
    }
}
