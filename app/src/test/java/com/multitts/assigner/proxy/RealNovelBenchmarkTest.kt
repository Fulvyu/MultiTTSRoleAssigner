package com.multitts.assigner.proxy

import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.attribution.TextSegmenter
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.VoicePackCodec
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.OnnxBertNer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RealNovelBenchmarkTest {

    private fun loadAssetsData(): Pair<NerModelData, List<com.multitts.assigner.proxy.compat.VoiceSpeaker>> {
        val modelFile = resolveAssetFile("ner_model.json")
        val catalogFile = resolveFixtureFile("voice_catalog.json")
        val nerModel = modelFile.inputStream().use { NerModelData.load(it) }
        val voices = catalogFile.inputStream().use { VoicePackCodec.loadCatalogJson(it) }
        return nerModel to voices
    }

    private fun resolveFixtureFile(rel: String): File {
        val candidates = listOf(
            File("src/test/resources/fixtures/$rel"),
            File("app/src/test/resources/fixtures/$rel")
        )
        return candidates.first { it.exists() }
    }

    private fun loadCommonBigrams(): Set<String> {
        val set = HashSet<String>(48000)
        resolveAssetFile("ner/common_bigrams.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { w ->
                val t = w.trim()
                if (t.length == 2) set.add(t)
            }
        }
        return set
    }

    private fun resolveAssetFile(rel: String): File {
        val candidates = listOf(
            File("src/main/assets/$rel"),
            File("app/src/main/assets/$rel")
        )
        return candidates.first { it.exists() }
    }

    private fun readBenchmarkLines(name: String): List<String> {
        val stream = javaClass.classLoader!!.getResourceAsStream("benchmarks/$name")
            ?: error("Missing benchmark resource: $name")
        return stream.bufferedReader(Charsets.UTF_8).readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    @Test
    fun benchmark_test1_fangjing_monologue_coldStart_and_onnx() {
        val (nerModel, voices) = loadAssetsData()
        val lines = readBenchmarkLines("test1.txt")

        // 1. 冷启动（无 roles.zip 预先导入）状态机评测
        runTest1WithExtractor(nerModel, voices, lines, bertNer = null)

        // 2. 真实 12 层 BERT INT8 ONNX 模型协同状态机评测
        val onnxFile = resolveAssetFile("ner/model.int8.onnx")
        val vocabFile = resolveAssetFile("ner/vocab.txt")
        val cfgFile = resolveAssetFile("ner/config.json")
        val bigramsFile = resolveAssetFile("ner/common_bigrams.txt")
        OnnxBertNer(
            modelFilePath = onnxFile.absolutePath,
            vocabStream = vocabFile.inputStream(),
            configStream = cfgFile.inputStream(),
            auxModel = nerModel,
            numThreads = 2,
            commonBigramsStream = bigramsFile.inputStream()
        ).use { bert ->
            runTest1WithExtractor(nerModel, voices, lines, bertNer = bert)
        }
    }

    private fun runTest1WithExtractor(
        nerModel: NerModelData,
        voices: List<com.multitts.assigner.proxy.compat.VoiceSpeaker>,
        lines: List<String>,
        bertNer: OnnxBertNer?
    ) {
        val registry = RoleRegistry(nerModel, initialVoices = voices)
        val sm = DialogueStateMachine(nerModel, registry).apply { commonBigrams = loadCommonBigrams() }
        if (bertNer != null) {
            sm.customNerExtractor = { clause -> bertNer.extractBatch(listOf(clause), 1, 128).firstOrNull().orEmpty() }
        }

        val dialogueSpeakers = ArrayList<String>()
        for (i in lines.indices) {
            val segs = TextSegmenter.segmentParagraph(lines[i])
            val lookahead = lines.getOrNull(i + 1)
            val res = sm.processParagraph("神秘复苏_测试1", lines[i], segs, lookahead)
            for (r in res) {
                if (r.segment.type == SegmentType.DIALOGUE) {
                    dialogueSpeakers.add(r.speakerKey)
                    println("[测试1-${if (bertNer != null) "ONNX" else "FAST"}] ${r.speakerKey} (${"%.2f".format(r.confidence)}) | ${r.reason} | ${r.segment.text.take(26)}")
                }
            }
        }

        assertEquals("测试1 应当提取出全部 9 句对话", 9, dialogueSpeakers.size)
        val correct = dialogueSpeakers.count { it == "方镜" }
        println("测试1准确率: $correct / ${dialogueSpeakers.size}")
        assertEquals("测试1 所有 9 句羊皮纸自述必须全部归属方镜", 9, correct)
    }

    @Test
    fun benchmark_test2_yangjian_liuxiaoyu_coldStart_rolesZip_and_onnx() {
        val (nerModel, voices) = loadAssetsData()
        val lines = readBenchmarkLines("test2.txt")

        val expectedSpeakers = listOf(
            "刘小雨", // L8  (跨段纯动作继承)
            "杨间",   // L9  (杨间道)
            "刘小雨", // L10 (问句后Ping-Pong)
            "刘小雨", // L11 (单人长陈述续说)
            "刘小雨", // L12 (长陈述续说 + Lookahead L13杨间)
            "杨间",   // L13 (杨间道：)
            "刘小雨", // L15-Q1 (相邻双引号同组继承)
            "刘小雨", // L15-Q2 (刘小雨道)
            "刘小雨", // L17 (刘小雨道)
            "杨间",   // L19 (分号 杨间道；)
            "刘小雨", // L20 (问句后Ping-Pong)
            "刘小雨", // L23 (刘小雨道)
            "杨间",   // L24 (无说/道：电话那头杨间...心一沉：)
            "刘小雨", // L25 (刘小雨道)
            "杨间",   // L26 (杨间道)
            "刘小雨", // L27 (刘小雨道：)
            "杨间",   // L28 (杨间道)
            "刘小雨", // L29 (刘小雨道)
            "杨间",   // L30 (短问答Ping-Pong)
            "刘小雨", // L31 (刘小雨道：)
            "杨间",   // L32 (杨间道)
            "刘小雨", // L33 (反问+反驳Ping-Pong)
            "杨间",   // L34 (无说/道：“......”杨间脸一黑)
            "杨间",   // L37 (杨间道)
            "刘小雨", // L38 (无说/道：“等，等等。”刘小雨...制止了他)
            "杨间",   // L39 (杨间道)
            "刘小雨", // L40 (分号 刘小雨道；)
            "杨间",   // L41 (短应答Ping-Pong “好吧。”)
            "刘小雨", // L43 (分号 刘小雨...然后道；)
            "杨间",   // L44 (杨间疑问道)
            "刘小雨", // L45 (分号 刘小雨愣了一下道；)
            "杨间",   // L46-Q1 (夹心句 杨间道：)
            "杨间",   // L46-Q2 (夹心句 杨间道：)
            "刘小雨", // L47 (无说/道：“......”刘小雨...皱起了眉头)
            "杨间",   // L52 (杨间道)
            "刘小雨", // L53 (刘小雨又忽的问道)
            "杨间",   // L54 (无说/道：“还好...”杨间挂掉了电话)
            "杨间"    // L55 (排除王彬/王海燕后，代词他共指杨间)
        )
        assertEquals(38, expectedSpeakers.size)

        // 1. 完全冷启动（未预先导入 roles.zip）
        runTest2WithSetup(nerModel, voices, lines, expectedSpeakers, preloadRoles = false, bertNer = null)

        // 2. 预导入原版 MultiTTS roles.zip 角色
        runTest2WithSetup(nerModel, voices, lines, expectedSpeakers, preloadRoles = true, bertNer = null)

        // 3. 真实 12 层 BERT INT8 ONNX 深度学习引擎协同状态机评测
        val onnxFile = resolveAssetFile("ner/model.int8.onnx")
        val vocabFile = resolveAssetFile("ner/vocab.txt")
        val cfgFile = resolveAssetFile("ner/config.json")
        val bigramsFile = resolveAssetFile("ner/common_bigrams.txt")
        OnnxBertNer(
            modelFilePath = onnxFile.absolutePath,
            vocabStream = vocabFile.inputStream(),
            configStream = cfgFile.inputStream(),
            auxModel = nerModel,
            numThreads = 2,
            commonBigramsStream = bigramsFile.inputStream()
        ).use { bert ->
            runTest2WithSetup(nerModel, voices, lines, expectedSpeakers, preloadRoles = false, bertNer = bert)
        }
    }

    private fun runTest2WithSetup(
        nerModel: NerModelData,
        voices: List<com.multitts.assigner.proxy.compat.VoiceSpeaker>,
        lines: List<String>,
        expected: List<String>,
        preloadRoles: Boolean,
        bertNer: OnnxBertNer?
    ) {
        val preRoles = if (preloadRoles) {
            listOf(
                RoleEntry(name = "杨间", group = "神秘复苏_测试2", speakerId = "zh-CN-YunxiNeural", speakerName = "微软•云希", gender = Gender.MALE),
                RoleEntry(name = "刘小雨", group = "神秘复苏_测试2", speakerId = "zh-CN-XiaoxiaoNeural", speakerName = "微软•晓晓", gender = Gender.FEMALE)
            )
        } else emptyList()

        val registry = RoleRegistry(nerModel, initialVoices = voices, initialRoles = preRoles)
        val sm = DialogueStateMachine(nerModel, registry).apply { commonBigrams = loadCommonBigrams() }
        if (bertNer != null) {
            sm.customNerExtractor = { clause -> bertNer.extractBatch(listOf(clause), 1, 128).firstOrNull().orEmpty() }
        }
        val settings = ProxySettings()

        val actual = ArrayList<String>()
        val assignedVoices = HashMap<String, String>()
        for (i in lines.indices) {
            val segs = TextSegmenter.segmentParagraph(lines[i])
            val lookahead = lines.getOrNull(i + 1)
            val res = sm.processParagraph("神秘复苏_测试2", lines[i], segs, lookahead)
            for (r in res) {
                if (r.segment.type == SegmentType.DIALOGUE) {
                    val v = registry.resolveOrAssignVoice("神秘复苏_测试2", r.speakerKey, settings, lines[i], r.gender)
                    assignedVoices[r.speakerKey] = v.voiceCode
                    actual.add(r.speakerKey)
                    println("[测试2-${if (bertNer != null) "ONNX" else if (preloadRoles) "ZIP" else "COLD"}] #${actual.size} -> ${r.speakerKey} (${v.voiceCode}) | ${"%.2f".format(r.confidence)} | ${r.reason} | ${r.segment.text.take(22)}")
                }
            }
        }

        assertEquals("测试2 对话总数应当为 38", expected.size, actual.size)
        var hit = 0
        for (idx in expected.indices) {
            if (actual[idx] == expected[idx]) {
                hit++
            } else {
                println("MISMATCH at #${idx + 1}: expected=${expected[idx]}, actual=${actual[idx]}")
            }
        }
        println("测试2准确率 (${if (bertNer != null) "ONNX" else if (preloadRoles) "roles.zip" else "冷启动"}): $hit / ${expected.size}")
        assertEquals("测试2 全部 38 处对话归属必须 100% 准确", expected.size, hit)
        assertTrue("刘小雨和杨间必须分配互不相同的音色", assignedVoices["杨间"] != assignedVoices["刘小雨"])
        val yangjianGender = registry.findVoice(assignedVoices["杨间"]!!)?.gender
        val liuxiaoyuGender = registry.findVoice(assignedVoices["刘小雨"]!!)?.gender
        assertEquals("杨间必须分配男性音色", Gender.MALE, yangjianGender)
        assertEquals("刘小雨必须分配女性音色", Gender.FEMALE, liuxiaoyuGender)
    }
}
