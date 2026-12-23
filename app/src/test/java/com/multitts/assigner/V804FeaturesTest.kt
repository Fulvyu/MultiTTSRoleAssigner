package com.multitts.assigner

import com.multitts.assigner.engine.BookExportFormat
import com.multitts.assigner.engine.BookExportOptions
import com.multitts.assigner.engine.BookResourceExporter
import com.multitts.assigner.engine.ExportedChapter
import com.multitts.assigner.engine.HardDialogueFilterMode
import com.multitts.assigner.engine.HardDialogueLayoutMode
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.TextExtractor
import com.multitts.assigner.proxy.attribution.BookScriptEntry
import com.multitts.assigner.proxy.attribution.BookScriptStore
import com.multitts.assigner.proxy.attribution.RoleRegistry
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlin.io.path.createTempDirectory

class V804FeaturesTest {

    private fun loadNerModelData(): NerModelData {
        val assetFile = File("src/main/assets/ner_model.json")
        return assetFile.inputStream().use { NerModelData.load(it) }
    }

    @Test
    fun `BookScriptStore v2 fingerprint disambiguates identical short utterances across paragraphs and compresses drastically`() = runTest {
        val dir = createTempDirectory("script_v2_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val para1 = "杨间站在门口皱眉看着他：“嗯。”"
            val para2 = "江艳轻轻点点头，低声应了一句：“嗯。”"
            val pHash1 = BookScriptStore.paragraphFingerprint(para1)
            val pHash2 = BookScriptStore.paragraphFingerprint(para2)
            val uHash = BookScriptStore.utteranceFingerprint("嗯。")

            assertTrue(BookScriptStore.isParagraphFingerprint(pHash1))
            assertTrue(BookScriptStore.isParagraphFingerprint(pHash2))
            assertTrue(BookScriptStore.isUtteranceFingerprint(uHash))
            assertFalse("不同段落指纹必须不同", pHash1 == pHash2)

            // 构造 v2 紧凑纯指纹 JSON（无台词原文）
            val v2Json = """
                {
                  "v": 2,
                  "b": "神秘复苏",
                  "m": "GEMINI_DIRECT",
                  "s": ["杨间", "江艳", "网友1"],
                  "e": {
                    "1": [
                      ["$pHash1", "$uHash", 0],
                      ["$pHash2", "$uHash", 1],
                      ["$pHash2", "${BookScriptStore.utteranceFingerprint("这事不对劲")}", 0, 1],
                      ["卧槽楼主真神了", 2]
                    ]
                  }
                }
            """.trimIndent()

            val gzBytes = BookScriptStore.gzipCompress(v2Json.toByteArray(StandardCharsets.UTF_8))
            assertTrue(BookScriptStore.isGzipBytes(gzBytes))

            val report = store.importBytesDetailed(gzBytes)
            assertEquals(2, report.detectedSchemaVersion)
            assertEquals(4, report.stats.entryCount)
            assertEquals(2, report.speakerCounts["杨间"])
            assertEquals(1, report.speakerCounts["江艳"])
            assertEquals(1, report.speakerCounts["网友1"])

            // L1 段落+台词双指纹精准消歧：即使不传 chapterIndexHint，两个单字“嗯。”绝不串角
            val hit1 = store.lookup("神秘复苏", "嗯。", paragraphText = para1)
            val hit2 = store.lookup("神秘复苏", "嗯。", paragraphText = para2)
            assertEquals("杨间", hit1?.speaker)
            assertEquals("PARAGRAPH_PAIR_HASH", hit1?.matchLevel)
            assertEquals("江艳", hit2?.speaker)
            assertEquals("PARAGRAPH_PAIR_HASH", hit2?.matchLevel)

            // 心理独白段型保留
            val hitThought = store.lookup("神秘复苏", "这事不对劲", paragraphText = para2)
            assertEquals("杨间", hitThought?.speaker)
            assertEquals("THOUGHT", hitThought?.segmentType)

            // 文本条目正常命中
            val hitNetizen = store.lookup("神秘复苏", "卧槽楼主真神了")
            assertEquals("网友1", hitNetizen?.speaker)

            // 验证角色改名同步剧本
            val renamed = store.renameSpeaker("神秘复苏", "杨间", "杨队")
            assertEquals(2, renamed)
            assertEquals("杨队", store.lookup("神秘复苏", "嗯。", paragraphText = para1)?.speaker)

            // 验证 v2 与 gzip 体积大幅小于 v1 pretty JSON
            val v1Text = store.exportJson("神秘复苏")!!
            val v2Text = store.exportV2Json("神秘复苏", preferFingerprintOnly = true)!!
            val v2Gz = store.exportV2GzipBytes("神秘复苏", preferFingerprintOnly = true)!!
            assertTrue("v2 明文应显著小于 v1: v2=${v2Text.length}, v1=${v1Text.length}", v2Text.length < v1Text.length)
            assertTrue("v2.gz 应显著小于 v1: gz=${v2Gz.size}, v1=${v1Text.length}", v2Gz.size < v1Text.length / 2)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `BookScriptStore parses web-chat direct TSV format seamlessly`() = runTest {
        val dir = createTempDirectory("script_tsv_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val para = "走廊灯光一闪，里面忽然传来一句低语：“快走！”"
            val pHash = BookScriptStore.paragraphFingerprint(para)
            val uHash = BookScriptStore.utteranceFingerprint("快走！")
            val tsv = """
                # book: 测试小说
                # model: GEMINI_WEB
                1	$pHash	$uHash	林动
                1	$pHash	${BookScriptStore.utteranceFingerprint("糟糕被发现了")}	林动	T
            """.trimIndent()

            val report = store.importJsonDetailed(tsv)
            assertEquals("测试小说", report.stats.bookTitle)
            assertEquals(2, report.stats.entryCount)
            assertEquals("林动", store.lookup("测试小说", "快走！", paragraphText = para)?.speaker)
            assertEquals("THOUGHT", store.lookup("测试小说", "糟糕被发现了", paragraphText = para)?.segmentType)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `BookResourceExporter builds valid EPUB readable by TextExtractor and dual-mode hard dialogue bundle with prompt and packer`() {
        val modelData = loadNerModelData()
        val roleRegistry = RoleRegistry(modelData)
        val chapters = listOf(
            ExportedChapter(
                chapterIndexOneBased = 1,
                title = "第一章 初遇",
                paragraphs = listOf(
                    "雨夜的教室里一片寂静，只有风扇发出吱呀的声响。",
                    "杨间说道：“大家都别乱动，把门反锁好。”",
                    "“可是外面好像有什么东西在敲门……”",
                    "“别管它，谁也不许去开灯。”",
                    "江艳心里一阵发毛，暗道：这鬼地方怎么突然停电了？",
                    "“砰！”一声巨响打破了寂静。"
                )
            ),
            ExportedChapter(
                chapterIndexOneBased = 2,
                title = "第二章 抉择 & 暗影",
                paragraphs = listOf(
                    "清晨的雾气还没散去。",
                    "“我们现在就离开这里。”",
                    "“你确定要走这条小路？”"
                )
            )
        )

        // 1. 验证纯 TXT 输出
        val plainTxt = BookResourceExporter.buildPlainTxt("测试灵异", "作者甲", chapters)
        assertTrue(plainTxt.contains("《测试灵异》 作者：作者甲"))
        assertTrue(plainTxt.contains("第一章 初遇"))
        assertTrue(plainTxt.contains("大家都别乱动"))

        // 2. 验证标准 EPUB 结构合法性（首条目为 STORED mimetype，且可被本项目 TextExtractor 完整读回）
        val epubBytes = BookResourceExporter.buildEpubBytes("测试灵异", "作者甲", chapters)
        ZipInputStream(ByteArrayInputStream(epubBytes)).use { zis ->
            val first = zis.nextEntry
            assertNotNull(first)
            assertEquals("mimetype", first!!.name)
            assertEquals(ZipEntry.STORED, first.method)
        }
        val extracted = TextExtractor.extractAll("测试灵异.epub", ByteArrayInputStream(epubBytes))
        assertTrue("EPUB 反向提取应完整还原正文", extracted.paragraphs.any { it.contains("大家都别乱动") })
        assertTrue("EPUB XML 转义符号 & 应正确还原", extracted.paragraphs.any { it.contains("第二章 抉择 & 暗影") })

        // 3. 验证三档筛选与双模式定位文件（文首内嵌提示词 + p/u 指纹 + 坐标）
        val strictSummary = BookResourceExporter.analyzeHardDialogues(
            bookTitle = "测试灵异",
            chapters = chapters,
            stateMachineModelData = modelData,
            roleRegistry = roleRegistry,
            filterMode = HardDialogueFilterMode.STRICT_SAFE
        )
        val allSummary = BookResourceExporter.analyzeHardDialogues(
            bookTitle = "测试灵异",
            chapters = chapters,
            stateMachineModelData = modelData,
            roleRegistry = roleRegistry,
            filterMode = HardDialogueFilterMode.ALL_DIALOGUES
        )
        assertTrue("总对话数应大于 0", allSummary.totalDialogues >= 5)
        assertTrue("严格稳妥档应筛出无主语疑难对话", strictSummary.totalHardDialogues >= 3)
        assertTrue("严格稳妥档应少于或等于全量对话", strictSummary.totalHardDialogues <= allSummary.totalDialogues)

        val compactText = BookResourceExporter.renderCompactContextReport(strictSummary)
        assertTrue("精简上下文版应自带提示词头", compactText.contains("给 AI 的直接任务指令"))
        assertTrue("精简上下文版应包含原文坐标", compactText.contains("坐标: 第"))
        assertTrue("精简上下文版应包含预计算 p/u 指纹标记", Regex("""\[#\d+\.\d+:[DT]\|p[0-9a-f]{11}\|u[0-9a-f]{11}\]""").containsMatchIn(compactText))

        val fulltext = BookResourceExporter.renderFulltextMarkedReport(strictSummary)
        assertTrue("全文标记版应自带提示词头", fulltext.contains("给 AI 的直接任务指令"))
        assertTrue("全文标记版应包含文首快速定位索引", fulltext.contains("## 快速定位索引"))
        assertTrue("全文标记版应保留旁白段落", fulltext.contains("雨夜的教室里一片寂静"))

        // 4. 验证按章分片 ZIP 素材包包含正文、分片定位文件、hard_index.json、pack_v2_script.py 与 PROMPT_AND_SPEC.md
        val dir = createTempDirectory("bundle_zip_test").toFile()
        try {
            val zipFile = File(dir, "bundle.zip")
            BookResourceExporter.writePreannotateBundleZip(
                outputFile = zipFile,
                bookTitle = "测试灵异",
                author = "作者甲",
                chapters = chapters,
                analysis = strictSummary,
                options = BookExportOptions(
                    format = BookExportFormat.PREANNOTATE_BUNDLE,
                    bundleIncludeTxt = true,
                    bundleIncludeEpub = true,
                    layoutMode = HardDialogueLayoutMode.BOTH,
                    chunkSizeChapters = 1
                ),
                rolesYaml = "!!org.nobody.multitts.tts.role.RoleConfig\nroles:\n"
            )
            val entryNames = mutableSetOf<String>()
            ZipInputStream(zipFile.inputStream()).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    entryNames.add(e.name)
                    e = zis.nextEntry
                }
            }
            assertTrue(entryNames.contains("测试灵异.txt"))
            assertTrue(entryNames.contains("测试灵异.epub"))
            assertTrue(entryNames.contains("hard_index.json"))
            assertTrue(entryNames.contains("pack_v2_script.py"))
            assertFalse("内置 Python 脚本不应含非法转义三引号", BookResourceExporter.buildPackV2PythonScript().contains("\\\"\\\"\\\""))
            assertTrue(entryNames.contains("roles.yaml"))
            assertTrue(entryNames.contains("PROMPT_AND_SPEC.md"))
            assertTrue("分片模式应产出 parts/hard_compact_ch0001-0001.txt", entryNames.any { it.startsWith("parts/hard_compact_") })
            assertTrue("分片模式应产出 parts/hard_fulltext_ch0001-0001.txt", entryNames.any { it.startsWith("parts/hard_fulltext_") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
