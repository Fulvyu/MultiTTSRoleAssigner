package com.multitts.assigner.proxy.rules

import com.multitts.assigner.engine.BookResourceExporter
import com.multitts.assigner.engine.ExportedChapter
import com.multitts.assigner.engine.HardDialogueFilterMode
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.BookScriptStore
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.inference.LocalLlmBackend
import com.multitts.assigner.proxy.inference.LocalLlamaServerBackend
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.io.path.createTempDirectory

class AdAndNoiseFilterEngineTest {

    private fun loadNerModelData(): NerModelData {
        val assetFile = File("src/main/assets/ner_model.json")
        return assetFile.inputStream().use { NerModelData.load(it) }
    }

    @Test
    fun `skips standalone piracy domain ads including user sample and obfuscated variants`() {
        val settings = ProxySettings()
        val samples = listOf(
            "请记住本书首发域名：www.rulianshi.cc。入殓师灵异录手机版阅读网址：m.rulianshi.cc",
            "请记住本书首发域名：rulianshi.cc。",
            "一秒记住笔趣阁 www.bqg99.cc，无弹窗免费阅读最新章节！",
            "本章未完，请点击下一页继续阅读。",
            "请记住网址 w w w . r u l i a n s h i . c c",
            "最新章节访问 ｗｗｗ．ｒｕｌｉａｎｓｈｉ．ｃｃ",
            "手机版阅读地址：rulianshi点cc"
        )
        for (s in samples) {
            val res = AdAndNoiseFilterEngine.evaluateParagraph(s, settings)
            assertEquals("应整段跳过：$s", NoiseAction.SKIP, res.action)
            assertTrue("跳过后正文应为空：$s", res.cleanedText.isBlank())
        }
    }

    @Test
    fun `trims inline ads at end or middle of story paragraph while preserving narration`() {
        val settings = ProxySettings()

        val tailAd = "他推开了房门，走廊里一片漆黑。请记住本书首发域名：www.rulianshi.cc。入殓师灵异录手机版阅读网址：m.rulianshi.cc"
        val resTail = AdAndNoiseFilterEngine.evaluateParagraph(tailAd, settings)
        assertEquals(NoiseAction.TRIM, resTail.action)
        assertEquals("他推开了房门，走廊里一片漆黑。", resTail.cleanedText)

        val midAd = "杨间脸色微变。一秒记住笔趣阁www.bqg99.cc，无弹窗免费阅读！门后的黑影缓缓抬起了头。"
        val resMid = AdAndNoiseFilterEngine.evaluateParagraph(midAd, settings)
        assertEquals(NoiseAction.TRIM, resMid.action)
        assertEquals("杨间脸色微变。门后的黑影缓缓抬起了头。", resMid.cleanedText)
    }

    @Test
    fun `cleans chapter title thank-you and bonus suffixes while preserving clean title`() {
        val settings = ProxySettings()

        val cases = listOf(
            "第128章 午夜来电（感谢盟主清风的打赏，求月票！）" to "第128章 午夜来电",
            "第456章 决战前夜【为白银盟主墨离加更】" to "第456章 决战前夜",
            "第789章 终章 感谢各位大佬的礼物！" to "第789章 终章",
            "第一百章 鬼敲门（二合一，求订阅求月票）" to "第一百章 鬼敲门"
        )
        for ((raw, expected) in cases) {
            val res = AdAndNoiseFilterEngine.evaluateParagraph(raw, settings)
            assertEquals("标题后缀应被局部剥离：$raw", NoiseAction.TRIM, res.action)
            assertEquals(expected, res.cleanedText)
            assertEquals(expected, AdAndNoiseFilterEngine.cleanChapterTitle(raw, settings))
        }

        val cleanTitle = "第12章 诡异的敲门声"
        val keepRes = AdAndNoiseFilterEngine.evaluateParagraph(cleanTitle, settings)
        assertEquals(NoiseAction.KEEP, keepRes.action)
        assertEquals(cleanTitle, keepRes.cleanedText)
    }

    @Test
    fun `filters high-confidence author notes and routes ambiguous story lines to suspect pool`() {
        val settings = ProxySettings()

        assertEquals(
            NoiseAction.SKIP,
            AdAndNoiseFilterEngine.evaluateParagraph("PS：今天有点卡文，明天加更两章。", settings).action
        )
        assertEquals(
            NoiseAction.SKIP,
            AdAndNoiseFilterEngine.evaluateParagraph("（本章完）", settings).action
        )
        assertEquals(
            NoiseAction.SKIP,
            AdAndNoiseFilterEngine.evaluateParagraph("书友群号：123456789", settings).action
        )

        val bracketTrim = AdAndNoiseFilterEngine.evaluateParagraph("杨间转身离开了房间。（求月票求订阅！）", settings)
        assertEquals(NoiseAction.TRIM, bracketTrim.action)
        assertEquals("杨间转身离开了房间。", bracketTrim.cleanedText)

        // 对话中剧情本身提到网址：保守保留并标为灰色可疑待大模型复核
        val inDialogueUrl = "杨间皱眉道：“我在 www.ghostforum.com 上看到过这张照片。”"
        val suspectRes = AdAndNoiseFilterEngine.evaluateParagraph(inDialogueUrl, settings)
        assertEquals(NoiseAction.KEEP, suspectRes.action)
        assertTrue("对话内网址应进入灰色可疑区", suspectRes.isSuspectForReview)

        // 章尾无前缀作者碎碎念：保守保留并标为灰色可疑
        val boundaryNote = "今天状态不太好，明天一定双更补给大家，大家晚安。"
        val boundaryRes = AdAndNoiseFilterEngine.evaluateParagraph(
            rawParagraph = boundaryNote,
            settings = settings,
            isChapterBoundary = true
        )
        assertEquals(NoiseAction.KEEP, boundaryRes.action)
        assertTrue("章尾作者碎碎念应进入灰色可疑区", boundaryRes.isSuspectForReview)
    }

    @Test
    fun `whitelist overrides built-in rules and custom rules support whole and partial modes`() {
        val settings = ProxySettings()
        val adLine = "请记住本书首发域名：www.rulianshi.cc"

        val whiteRes = AdAndNoiseFilterEngine.evaluateParagraph(
            rawParagraph = adLine,
            settings = settings,
            whitelist = listOf(AdWhitelistEntry(id = "w1", phrase = "rulianshi.cc"))
        )
        assertEquals(NoiseAction.KEEP, whiteRes.action)
        assertEquals(NoiseCategory.WHITELIST, whiteRes.category)

        val customWhole = AdAndNoiseFilterEngine.evaluateParagraph(
            rawParagraph = "这是一句站内专属水印口号XYZ",
            settings = settings,
            customRules = listOf(
                CustomAdFilterRule(
                    id = "c1",
                    name = "站内口号",
                    pattern = "专属水印口号XYZ",
                    isRegex = false,
                    wholeParagraph = true
                )
            )
        )
        assertEquals(NoiseAction.SKIP, customWhole.action)

        val customPartial = AdAndNoiseFilterEngine.evaluateParagraph(
            rawParagraph = "前方有动静[站内暗记]大家小心。",
            settings = settings,
            customRules = listOf(
                CustomAdFilterRule(
                    id = "c2",
                    name = "暗记剥离",
                    pattern = """\[站内暗记\]""",
                    isRegex = true,
                    wholeParagraph = false
                )
            )
        )
        assertEquals(NoiseAction.TRIM, customPartial.action)
        assertEquals("前方有动静大家小心。", customPartial.cleanedText)
    }

    @Test
    fun `BookScriptStore schema v2 supports clean directives c field, TSV import and dialogue fallback pHash`() = runTest {
        val dir = createTempDirectory("script_clean_v2_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val skipPara = "今天身体不舒服请假一天，明天补更。"
            val keepPara = "杨间皱眉道：“我在 www.ghostforum.com 上见过这张照片。”"
            val trimPara = "杨间低声道：“别碰那扇门。”小站独家首发请收藏。"
            val cleanedTrimPara = "杨间低声道：“别碰那扇门。”"

            val pSkip = BookScriptStore.paragraphFingerprint(skipPara)
            val pKeep = BookScriptStore.paragraphFingerprint(keepPara)
            val pTrim = BookScriptStore.paragraphFingerprint(trimPara)
            val uDlg = BookScriptStore.utteranceFingerprint("别碰那扇门。")

            val v2Json = """
                {
                  "v": 2,
                  "b": "测试灵异录",
                  "m": "GEMINI_PRO",
                  "s": ["杨间"],
                  "e": {
                    "1": [
                      ["$pTrim", "$uDlg", 0]
                    ]
                  },
                  "c": {
                    "$pSkip": "S",
                    "$pKeep": "K",
                    "$pTrim": ["D", "小站独家首发请收藏。"]
                  }
                }
            """.trimIndent()

            val report = store.importBytesDetailed(BookScriptStore.gzipCompress(v2Json.toByteArray(StandardCharsets.UTF_8)))
            assertEquals(1, report.importedEntryCount)
            assertEquals(3, report.importedCleanCount)
            assertEquals(3, report.stats.cleanDirectiveCount)

            assertEquals(NoiseAction.SKIP, store.lookupCleanDirective("测试灵异录", skipPara)?.action)
            assertEquals(NoiseAction.KEEP, store.lookupCleanDirective("测试灵异录", keepPara)?.action)
            val trimDir = store.lookupCleanDirective("测试灵异录", trimPara)
            assertEquals(NoiseAction.TRIM, trimDir?.action)
            assertEquals(listOf("小站独家首发请收藏。"), trimDir?.deleteSubstrings)

            // 验证应用清洗指令后的效果
            val applied = AdAndNoiseFilterEngine.evaluateParagraph(
                rawParagraph = trimPara,
                scriptDirective = trimDir
            )
            assertEquals(NoiseAction.TRIM, applied.action)
            assertEquals(cleanedTrimPara, applied.cleanedText)

            // 验证剥离广告后通过 fallbackParagraphText 依然 L1 双指纹精准命中对白说话人
            val dlgHit = store.lookup(
                bookTitle = "测试灵异录",
                utteranceText = "别碰那扇门。",
                paragraphText = cleanedTrimPara,
                fallbackParagraphText = trimPara
            )
            assertEquals("杨间", dlgHit?.speaker)
            assertEquals("PARAGRAPH_PAIR_HASH", dlgHit?.matchLevel)

            // 验证行式 TSV 纯清洗指令导入
            val tsv = """
                # book: 纯清洗测试书
                $pSkip	SKIP
                $pKeep	KEEP
                $pTrim	DEL:小站独家首发请收藏。
            """.trimIndent()
            val tsvReport = store.importJsonDetailed(tsv)
            assertEquals(3, tsvReport.importedCleanCount)
            assertEquals(NoiseAction.SKIP, store.lookupCleanDirective("纯清洗测试书", skipPara)?.action)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `LocalLlamaServerBackend parses noise judge replies and rejects hallucinated substrings`() {
        val para = "杨间推开了门。神秘小站独家更新。"
        assertEquals(
            NoiseAction.KEEP,
            LocalLlamaServerBackend.parseNoiseJudgeReply("KEEP", para)?.action
        )
        assertEquals(
            NoiseAction.SKIP,
            LocalLlamaServerBackend.parseNoiseJudgeReply("<think>分析</think>\nSKIP", para)?.action
        )
        val validDel = LocalLlamaServerBackend.parseNoiseJudgeReply("DEL:神秘小站独家更新。", para)
        assertNotNull(validDel)
        assertEquals(NoiseAction.TRIM, validDel?.action)
        assertEquals(listOf("神秘小站独家更新。"), validDel?.deleteSubstrings)

        // 幻觉子串（原文不存在）必须被安全拒绝返回 null
        assertNull(LocalLlamaServerBackend.parseNoiseJudgeReply("DEL:根本不存在的广告", para))
    }

    @Test
    fun `AttributionCoordinator skips local LLM review when no GGUF installed and invokes when installed`() = runTest {
        val ner = loadNerModelData()
        val registry = RoleRegistry(ner, initialVoices = emptyList())
        val sm = DialogueStateMachine(ner, registry)

        // 场景 A：未安装本地小模型（ggufModelPath 为空，无 customLlmFactory）-> hasInstalledLocalLlm 必须为 false，直接跳过复核
        val mgrNoModel = ModelLifecycleManager(context = null, nerModelData = ner)
        val settingsNoModel = ProxySettings(
            inferenceMode = InferenceMode.SMART_HYBRID,
            ggufModelPath = "",
            enableAdAndNoiseFilter = true,
            enableLocalLlmNoiseReview = true
        )
        assertFalse("未装本地 GGUF 模型时应检测到未安装", mgrNoModel.hasInstalledLocalLlm(settingsNoModel))

        val coordNoModel = AttributionCoordinator(
            roleRegistry = registry,
            stateMachine = sm,
            modelLifecycleManager = mgrNoModel
        )
        // 灰色可疑对话在未装本地模型时直接保守放行，不触发加载
        val suspectDlg = "杨间皱眉道：“我在 www.ghostforum.com 上见过这张图。”"
        val resNoModel = coordNoModel.attributeParagraphDetailed("测试书", suspectDlg, settingsNoModel, recordToLiveLog = false)
        assertFalse(resNoModel.skippedByFilter)
        assertTrue(resNoModel.decisions.isNotEmpty())

        // 整段高置信广告直接跳过且不污染状态机
        val adRes = coordNoModel.attributeParagraphDetailed(
            "测试书",
            "请记住本书首发域名：www.rulianshi.cc。入殓师灵异录手机版阅读网址：m.rulianshi.cc",
            settingsNoModel,
            recordToLiveLog = false
        )
        assertTrue(adRes.skippedByFilter)
        assertTrue(adRes.decisions.isEmpty())

        // 场景 B：已安装本地模型（通过 customLlmFactory 注入 mock）-> 灰色可疑句成功触发本地复核并跳过
        var judgeCallCount = 0
        val mgrWithModel = ModelLifecycleManager(context = null, nerModelData = ner).apply {
            customLlmFactory = {
                object : LocalLlmBackend {
                    override suspend fun chooseSpeaker(
                        recentAnnotatedLines: List<String>,
                        targetUtterance: String,
                        candidates: List<Pair<String, String>>,
                        currentParagraph: String?,
                        allowBlockForLock: Boolean,
                        fewShotExamples: List<com.multitts.assigner.proxy.attribution.CorrectionLearningEngine.FewShotCorrectionExample>
                    ): Pair<String, String>? = null

                    override suspend fun judgeNoiseParagraph(
                        paragraph: String,
                        suspectReason: String,
                        contextBefore: List<String>,
                        contextAfter: List<String>,
                        allowBlockForLock: Boolean,
                        lowPriority: Boolean,
                        timeoutMs: Long
                    ): ScriptCleanDirective {
                        judgeCallCount++
                        return ScriptCleanDirective(action = NoiseAction.SKIP, source = "LOCAL_LLM")
                    }

                    override suspend fun probeReady(): Boolean = true
                    override fun release() {}
                }
            }
        }
        assertTrue(mgrWithModel.hasInstalledLocalLlm(settingsNoModel))
        val coordWithModel = AttributionCoordinator(
            roleRegistry = registry,
            stateMachine = DialogueStateMachine(ner, registry),
            modelLifecycleManager = mgrWithModel
        )
        val resReviewed = coordWithModel.attributeParagraphDetailed("测试书", suspectDlg, settingsNoModel, recordToLiveLog = false)
        assertEquals(1, judgeCallCount)
        assertTrue("本地模型复核判 SKIP 后应整段跳过", resReviewed.skippedByFilter)
        assertTrue(resReviewed.decisions.isEmpty())
    }

    @Test
    fun `BookResourceExporter routes only suspect noise to preannotation and cleans export chapters`() {
        val ner = loadNerModelData()
        val registry = RoleRegistry(ner, initialVoices = emptyList())
        val chapters = listOf(
            ExportedChapter(
                chapterIndexOneBased = 1,
                title = "第1章 诡异来电（感谢盟主清风打赏，求月票）",
                paragraphs = listOf(
                    "杨间皱眉道：“我在 www.ghostforum.com 上见过这张照片。”",
                    "请记住本书首发域名：www.rulianshi.cc。入殓师灵异录手机版阅读网址：m.rulianshi.cc",
                    "今天状态不太好，明天一定双更补给大家，大家晚安。"
                )
            )
        )

        val summary = BookResourceExporter.analyzeHardDialogues(
            bookTitle = "神秘复苏",
            chapters = chapters,
            stateMachineModelData = ner,
            roleRegistry = registry,
            proxySettings = ProxySettings(),
            filterMode = HardDialogueFilterMode.STRICT_SAFE,
            includeNoiseSuspects = true
        )
        // 高置信广告（第2段）已被直接滤除不占大模型 Token，仅第1段（对话内网址）与第3段（章尾作者碎碎念）入灰区
        assertEquals(2, summary.totalNoiseSuspects)
        val compactReport = BookResourceExporter.renderCompactContextReport(summary)
        assertTrue(compactReport.contains("[#N1.1|"))
        assertTrue(compactReport.contains("[#N1.2|"))
        assertFalse("高置信盗版域名广告不应占大模型 Token", compactReport.contains("www.rulianshi.cc"))

        val indexJson = BookResourceExporter.buildHardIndexJson(summary)
        assertTrue(indexJson.contains("\"noiseSuspects\""))

        // 验证电子书导出同步清洗标题后缀与高置信广告
        val cleanedChapters = BookResourceExporter.cleanChaptersForExport(
            bookTitle = "神秘复苏",
            chapters = chapters,
            proxySettings = ProxySettings()
        )
        assertEquals("第1章 诡异来电", cleanedChapters.first().title)
        assertFalse(cleanedChapters.first().paragraphs.any { it.contains("www.rulianshi.cc") })
    }
}
