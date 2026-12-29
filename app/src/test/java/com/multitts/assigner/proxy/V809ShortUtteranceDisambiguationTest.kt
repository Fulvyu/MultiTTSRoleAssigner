package com.multitts.assigner.proxy

import com.multitts.assigner.engine.BookResourceExporter
import com.multitts.assigner.engine.ExportedChapter
import com.multitts.assigner.engine.HardDialogueFilterMode
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.BookScriptEntry
import com.multitts.assigner.proxy.attribution.BookScriptStore
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.ChapterAudioPreloader
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.io.path.createTempDirectory

class V809ShortUtteranceDisambiguationTest {

    private fun loadNerModelData(): NerModelData {
        val assetFile = File("src/main/assets/ner_model.json")
        return assetFile.inputStream().use { NerModelData.load(it) }
    }

    private fun createCoordinator(store: BookScriptStore): AttributionCoordinator {
        val modelData = loadNerModelData()
        val registry = RoleRegistry(modelData)
        val sm = DialogueStateMachine(modelData, registry)
        val lifecycle = ModelLifecycleManager(context = null, nerModelData = modelData)
        return AttributionCoordinator(
            roleRegistry = registry,
            stateMachine = sm,
            modelLifecycleManager = lifecycle,
            bookScriptStore = store
        )
    }

    @Test
    fun `standalone short utterances never collapse to first chapter speaker and auto-anchor per chapter`() = runTest {
        val dir = createTempDirectory("v809_anchor_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val pEn = BookScriptStore.paragraphFingerprint("“嗯。”")
            val uEn = BookScriptStore.utteranceFingerprint("嗯。")
            val pCh41Long = BookScriptStore.paragraphFingerprint("“学校已经封锁了，这书总要读的吧，我准备回老家读书。”")
            val uCh41Long = BookScriptStore.utteranceFingerprint("学校已经封锁了，这书总要读的吧，我准备回老家读书。")
            val pCh46Long = BookScriptStore.paragraphFingerprint("“大昌市七中那边已经拉起警戒线，谁都不许进去。”")
            val uCh46Long = BookScriptStore.utteranceFingerprint("大昌市七中那边已经拉起警戒线，谁都不许进去。")

            val v2Json = """
                {
                  "v": 2,
                  "b": "神秘复苏",
                  "m": "GEMINI",
                  "s": ["周正", "杨间", "江艳", "苗小善"],
                  "e": {
                    "3": [
                      ["$pEn", "$uEn", 0]
                    ],
                    "41": [
                      ["$pCh41Long", "$uCh41Long", 3],
                      ["$pEn", "$uEn", 1]
                    ],
                    "46": [
                      ["$pCh46Long", "$uCh46Long", 1],
                      ["$pEn", "$uEn", 2]
                    ]
                  }
                }
            """.trimIndent()
            store.importJsonDetailed(v2Json)

            // 1. 无章节锚定时，独立“嗯。” / “嗯？”绝不退回第 3 章周正
            assertNull(store.lookup("神秘复苏", "嗯。", paragraphText = "“嗯。”"))
            assertNull(store.lookup("神秘复苏", "嗯？", paragraphText = "“嗯？”"))

            // 2. 完整实时听书流程测试：章节自锚定 -> 同章唯一命中 -> 防二次误吸 -> 章节标题重置 -> 下一章重锚定
            val coordinator = createCoordinator(store)
            val settings = ProxySettings(inferenceMode = InferenceMode.LIGHT_ONNX, enableAdAndNoiseFilter = false)

            // 尚未锚定时，前面是苗小善和杨间对话，独立“嗯。”不应命中周正
            coordinator.attributeParagraph("神秘复苏", "苗小善看着对面问道：“你真打算现在回去？”", settings)
            val unanchored = coordinator.attributeParagraph("神秘复苏", "“嗯？”", settings)
            val unanchoredDlg = unanchored.first { it.segment.type == SegmentType.DIALOGUE }
            assertNotEquals("未锚定时绝不能错误归给第3章周正", "周正", unanchoredDlg.speakerDisplayName)
            assertFalse(unanchoredDlg.reason.startsWith("离线剧本预标注命中"))

            // 播放第 41 章全书唯一长句 -> 自动锚定到第 41 章
            val anchor41 = coordinator.attributeParagraph("神秘复苏", "“学校已经封锁了，这书总要读的吧，我准备回老家读书。”", settings)
            assertEquals("苗小善", anchor41.first { it.segment.type == SegmentType.DIALOGUE }.speakerDisplayName)
            assertEquals(41, coordinator.getAnchoredScriptChapter("神秘复苏"))

            // 第 41 章唯一的独立“嗯。”精准命中第 41 章杨间
            val hit41 = coordinator.attributeParagraph("神秘复苏", "“嗯。”", settings)
            val hit41Dlg = hit41.first { it.segment.type == SegmentType.DIALOGUE }
            assertEquals("杨间", hit41Dlg.speakerDisplayName)
            assertTrue(hit41Dlg.reason.startsWith("离线剧本预标注命中"))

            // 第 41 章剧本只有 1 条“嗯。”，同章若再出现未入表的第二句独立“嗯？”，应跳过剧本交回状态机
            val secondEnIn41 = coordinator.attributeParagraph("神秘复苏", "“嗯？”", settings)
            assertFalse(
                "同章唯一冲突短句已消费后，后续未入表“嗯”不应重复硬吸剧本",
                secondEnIn41.first { it.segment.type == SegmentType.DIALOGUE }.reason.startsWith("离线剧本预标注命中")
            )

            // 遇到新章节标题 -> 自动清空第 41 章锚点
            coordinator.attributeParagraph("神秘复苏", "第四十六章 诡异敲门声", settings)
            assertNull("章节标题后应自动清除旧章锚点", coordinator.getAnchoredScriptChapter("神秘复苏"))

            // 新章锚定前遇到独立“嗯。”绝不误用第 41 章锚点
            val before46Anchor = coordinator.attributeParagraph("神秘复苏", "“嗯。”", settings)
            assertFalse(before46Anchor.first { it.segment.type == SegmentType.DIALOGUE }.reason.startsWith("离线剧本预标注命中"))

            // 播放第 46 章唯一长句 -> 自动锚定第 46 章，随后独立“嗯。”精准命中江艳
            coordinator.attributeParagraph("神秘复苏", "“大昌市七中那边已经拉起警戒线，谁都不许进去。”", settings)
            assertEquals(46, coordinator.getAnchoredScriptChapter("神秘复苏"))
            val hit46 = coordinator.attributeParagraph("神秘复苏", "“嗯。”", settings)
            assertEquals("江艳", hit46.first { it.segment.type == SegmentType.DIALOGUE }.speakerDisplayName)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `same chapter duplicate short utterances preserve conflict and prevParagraphHash L0 resolves precisely`() = runTest {
        val dir = createTempDirectory("v809_prevhash_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val pEn = BookScriptStore.paragraphFingerprint("“嗯。”")
            val uEn = BookScriptStore.utteranceFingerprint("嗯。")

            // 1. 旧版无 qHash：同章两条不同说话人的独立“嗯。”导入落盘时必须同时保留，查表因同章冲突安全返回 null
            val legacySameChapConflict = """
                {
                  "v": 2,
                  "b": "旧剧本测试",
                  "s": ["周正", "张伟"],
                  "e": {
                    "75": [
                      ["$pEn", "$uEn", 0],
                      ["$pEn", "$uEn", 1]
                    ]
                  }
                }
            """.trimIndent()
            val legacyReport = store.importJsonDetailed(legacySameChapConflict)
            assertEquals("同章两条独立短句应全部保留而不被主键覆盖", 2, legacyReport.stats.entryCount)
            // 再次重复导入同一份剧本应保持幂等（仍为 2 条）
            val reimportReport = store.importJsonDetailed(legacySameChapConflict)
            assertEquals("重复导入同章多条短句应保持幂等", 2, reimportReport.stats.entryCount)
            assertNull(
                "同章存在多说话人冲突且无 qHash 时应安全回退实时引擎",
                store.lookup("旧剧本测试", "嗯。", chapterIndexHint = 75, paragraphText = "“嗯。”")
            )

            // 2. 新版带 qHash（前一段指纹）：同章两句独立“嗯。”经 gzip 导出/导入往返后由 L0 精准区分
            val prev1 = "王小明推了推眼镜，平静地看着杨间：“你确定要把这件东西带走？”"
            val prev2 = "张伟凑过来小声嘀咕道：“腿哥，这玩意看着怪渗人的，咱们真要留着吗？”"
            val q1 = BookScriptStore.prevParagraphFingerprint(prev1)
            val q2 = BookScriptStore.prevParagraphFingerprint(prev2)
            assertTrue(BookScriptStore.isPrevParagraphFingerprint(q1))
            assertNotEquals(q1, q2)

            val v2WithPrevHash = """
                {
                  "v": 2,
                  "b": "新剧本测试",
                  "s": ["杨间", "张伟"],
                  "e": {
                    "75": [
                      ["$pEn", "$uEn", 0, "$q1"],
                      ["$pEn", "$uEn", 1, "$q2"]
                    ]
                  }
                }
            """.trimIndent()
            val gz = BookScriptStore.gzipCompress(v2WithPrevHash.toByteArray(StandardCharsets.UTF_8))
            store.importBytesDetailed(gz)

            val hit1 = store.lookup("新剧本测试", "嗯。", paragraphText = "“嗯。”", prevParagraphText = prev1)
            val hit2 = store.lookup("新剧本测试", "嗯。", paragraphText = "“嗯。”", prevParagraphText = prev2)
            assertNotNull(hit1)
            assertNotNull(hit2)
            assertEquals("杨间", hit1!!.speaker)
            assertEquals("PREV_PARAGRAPH_PAIR_HASH", hit1.matchLevel)
            assertEquals("张伟", hit2!!.speaker)
            assertEquals("PREV_PARAGRAPH_PAIR_HASH", hit2.matchLevel)

            // 导出再导入后 qHash 完整无损
            val exportedGz = store.exportV2GzipBytes("新剧本测试", preferFingerprintOnly = true)!!
            assertTrue(store.deleteScript("新剧本测试"))
            store.importBytesDetailed(exportedGz)
            assertEquals("杨间", store.lookup("新剧本测试", "嗯。", paragraphText = "“嗯。”", prevParagraphText = prev1)?.speaker)
            assertEquals("张伟", store.lookup("新剧本测试", "嗯。", paragraphText = "“嗯。”", prevParagraphText = prev2)?.speaker)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `explicit L1 speaker is never overwritten by weak single-utterance fallback and manual correction does not pollute whole book`() = runTest {
        val dir = createTempDirectory("v809_guard_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val pEn = BookScriptStore.paragraphFingerprint("“嗯。”")
            val uEn = BookScriptStore.utteranceFingerprint("嗯。")

            // 场景 A：局部预标注剧本里只有第 3 章周正一人说过“嗯。”（distinctSpeakers == 1）
            store.mergeAndSave(
                bookTitle = "护盾测试",
                modelName = "TEST",
                newEntries = listOf(
                    BookScriptEntry(
                        chapterIndex = 3,
                        utterance = "",
                        speaker = "周正",
                        paragraphHash = pEn,
                        utteranceHash = uEn,
                        source = "AI_DIRECT"
                    )
                )
            )

            // 1. 即使全书剧本里只有周正 1 人，带显式说话人的“苗小善道：‘嗯。’”绝不可被单台词指纹覆盖成周正
            val coordinator = createCoordinator(store)
            val settings = ProxySettings(inferenceMode = InferenceMode.LIGHT_ONNX, enableAdAndNoiseFilter = false)
            val decs = coordinator.attributeParagraph("护盾测试", "苗小善笑着说道：“嗯。”", settings)
            val dlg = decs.first { it.segment.type == SegmentType.DIALOGUE }
            assertEquals("苗小善", dlg.speakerDisplayName)
            assertFalse("显式说话人绝不能被离线剧本弱匹配覆盖", dlg.reason.startsWith("离线剧本预标注命中"))

            // 2. 跨章无锚点遇到独立“嗯。”，同样因为属于独立短句（<4字），绝不把第3章周正吸到全书
            assertNull(store.lookup("护盾测试", "嗯。", paragraphText = "“嗯。”"))
            assertNull(store.lookup("护盾测试", "嗯。", chapterIndexHint = 500, paragraphText = "“嗯。”"))
            assertEquals("周正", store.lookup("护盾测试", "嗯。", chapterIndexHint = 3, paragraphText = "“嗯。”")?.speaker)

            // 场景 B：人工纠偏防污染全书
            store.mergeAndSave(
                bookTitle = "纠偏隔离",
                modelName = "TEST",
                newEntries = listOf(
                    BookScriptEntry(chapterIndex = 3, speaker = "周正", paragraphHash = pEn, utteranceHash = uEn),
                    BookScriptEntry(chapterIndex = 41, speaker = "杨间", paragraphHash = pEn, utteranceHash = uEn),
                    BookScriptEntry(chapterIndex = 46, speaker = "江艳", paragraphHash = pEn, utteranceHash = uEn)
                )
            )
            // 未传章号对短句纠偏 -> 必须拒绝批量覆写全书
            assertFalse(
                store.updateSingleEntry(
                    bookTitle = "纠偏隔离",
                    utteranceText = "嗯。",
                    newSpeaker = "张伟",
                    chapterIndexHint = -1,
                    paragraphText = "“嗯。”"
                )
            )
            assertEquals("周正", store.lookup("纠偏隔离", "嗯。", chapterIndexHint = 3, paragraphText = "“嗯。”")?.speaker)
            assertEquals("杨间", store.lookup("纠偏隔离", "嗯。", chapterIndexHint = 41, paragraphText = "“嗯。”")?.speaker)
            assertEquals("江艳", store.lookup("纠偏隔离", "嗯。", chapterIndexHint = 46, paragraphText = "“嗯。”")?.speaker)

            // 传入精确章号 41 纠偏 -> 仅更新第 41 章，不影响第 3 章和第 46 章
            assertTrue(
                store.updateSingleEntry(
                    bookTitle = "纠偏隔离",
                    utteranceText = "嗯。",
                    newSpeaker = "张伟",
                    chapterIndexHint = 41,
                    paragraphText = "“嗯。”"
                )
            )
            assertEquals("周正", store.lookup("纠偏隔离", "嗯。", chapterIndexHint = 3, paragraphText = "“嗯。”")?.speaker)
            assertEquals("张伟", store.lookup("纠偏隔离", "嗯。", chapterIndexHint = 41, paragraphText = "“嗯。”")?.speaker)
            assertEquals("江艳", store.lookup("纠偏隔离", "嗯。", chapterIndexHint = 46, paragraphText = "“嗯。”")?.speaker)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `exporter populates distinct prevParagraphHash for same-chapter short replies and audio cache isolates short keys`() {
        val modelData = loadNerModelData()
        val registry = RoleRegistry(modelData)
        val chapters = listOf(
            ExportedChapter(
                chapterIndexOneBased = 1,
                title = "第一章 测试同章双嗯",
                paragraphs = listOf(
                    "王小明冷静地注视着眼前的黄金箱子。",
                    "“嗯。”",
                    "江艳拉了拉杨间的衣角，眼神有些紧张。",
                    "“嗯。”"
                )
            )
        )
        val summary = BookResourceExporter.analyzeHardDialogues(
            bookTitle = "测试书",
            chapters = chapters,
            stateMachineModelData = modelData,
            roleRegistry = registry,
            filterMode = HardDialogueFilterMode.ALL_DIALOGUES
        )
        val items = summary.chapters.first().hardItems
        assertEquals(2, items.size)
        assertEquals(items[0].paragraphHash, items[1].paragraphHash)
        assertTrue(BookScriptStore.isPrevParagraphFingerprint(items[0].prevParagraphHash))
        assertTrue(BookScriptStore.isPrevParagraphFingerprint(items[1].prevParagraphHash))
        assertNotEquals("同章两句独立“嗯。”必须记录不同的前一段指纹 q...", items[0].prevParagraphHash, items[1].prevParagraphHash)

        val hardIndex = BookResourceExporter.buildHardIndexJson(summary)
        assertTrue(hardIndex.contains(items[0].prevParagraphHash))
        assertTrue(hardIndex.contains(items[1].prevParagraphHash))
        assertTrue(BookResourceExporter.buildPackV2PythonScript().contains("q_hash"))

        // 验证章节标题判定（中英文边界无误杀）
        assertTrue(AttributionCoordinator.isLikelyChapterHeading("第四十一章 鬼敲门"))
        assertTrue(AttributionCoordinator.isLikelyChapterHeading("第3章"))
        assertTrue(AttributionCoordinator.isLikelyChapterHeading("Chapter 12 Awakening"))
        assertFalse(AttributionCoordinator.isLikelyChapterHeading("第一章的内容他早就忘光了。"))
        assertFalse(AttributionCoordinator.isLikelyChapterHeading("“第一章写得真吓人。”"))

        // 验证音频预读短句缓存隔离
        assertTrue(ChapterAudioPreloader.isContextSensitiveShortParagraph("“嗯。”", "嗯"))
        assertTrue(ChapterAudioPreloader.isContextSensitiveShortParagraph("“好吧。”", "好吧"))
        assertTrue(ChapterAudioPreloader.isContextSensitiveShortParagraph("“走吧。”", "走吧"))
        assertTrue(ChapterAudioPreloader.isContextSensitiveShortParagraph("“怎么回事？”", "怎么回事"))
        assertFalse(ChapterAudioPreloader.isContextSensitiveShortParagraph("杨间慢慢推开了教室的后门走了出去。", "杨间慢慢推开了教室的后门走了出去"))

        val k1 = ChapterAudioPreloader.buildContextAudioKey("神秘复苏", "好吧", "sig1", "杨间回头看了他一眼。")
        val k2 = ChapterAudioPreloader.buildContextAudioKey("神秘复苏", "好吧", "sig1", "江艳抿了抿嘴唇低声道。")
        assertNotEquals("不同前文下的短句 WAV 缓存键必须隔离", k1, k2)
    }

    @Test
    fun `real preannotated script disambiguates standalone en across chapters without collapsing to ZhouZheng`() = runTest {
        val realScript = listOf(
            File("../../预标注/神秘复苏_script.json.gz"),
            File("../预标注/神秘复苏_script.json.gz")
        ).firstOrNull { it.exists() } ?: return@runTest

        val dir = createTempDirectory("v809_real_script_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val report = store.importBytesDetailed(realScript.readBytes())
            // 验证保留同章重复条目（全部 34383 条无损保留）
            assertEquals(report.importedEntryCount, report.stats.entryCount)

            // 1. 未锚定时，所有高频独立短句都不应坍缩到全书首个说话人（周正/青年女/杨间等）
            assertNull("未锚定时独立“嗯。”绝不能归给周正", store.lookup("神秘复苏", "嗯。", paragraphText = "“嗯。”"))
            assertNull("未锚定时独立“嗯？”绝不能归给周正", store.lookup("神秘复苏", "嗯？", paragraphText = "“嗯？”"))
            assertNull("未锚定时独立“啊！”绝不能归给青年女", store.lookup("神秘复苏", "啊！", paragraphText = "“啊！”"))
            assertNull("未锚定时独立“什么？”绝不能固定归给一人", store.lookup("神秘复苏", "什么？", paragraphText = "“什么？”"))

            // 2. 精确锚定对应章节时，各章唯一的独立“嗯。”各自命中正确说话人
            assertEquals("周正", store.lookup("神秘复苏", "嗯。", chapterIndexHint = 3, paragraphText = "“嗯。”")?.speaker)
            assertEquals("张伟", store.lookup("神秘复苏", "嗯。", chapterIndexHint = 20, paragraphText = "“嗯。”")?.speaker)
            assertEquals("杨间", store.lookup("神秘复苏", "嗯。", chapterIndexHint = 41, paragraphText = "“嗯。”")?.speaker)
            assertEquals("江艳", store.lookup("神秘复苏", "嗯。", chapterIndexHint = 46, paragraphText = "“嗯。”")?.speaker)

            // 3. 当章（如第 4 章）剧本无独立“嗯。”时，绝不跨章借用第 3 章周正
            assertNull("第 4 章无“嗯。”记录时绝不跨章借用第 3 章周正", store.lookup("神秘复苏", "嗯。", chapterIndexHint = 4, paragraphText = "“嗯。”"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
