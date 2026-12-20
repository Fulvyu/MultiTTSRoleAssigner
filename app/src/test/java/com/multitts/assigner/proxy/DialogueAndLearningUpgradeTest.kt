package com.multitts.assigner.proxy

import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.attribution.CorrectionLearningEngine
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.attribution.TextSegmenter
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.inference.LocalLlamaServerBackend
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DialogueAndLearningUpgradeTest {

    private fun loadNerModel(): NerModelData {
        val file = listOf(File("src/main/assets/ner_model.json"), File("app/src/main/assets/ner_model.json"))
            .first { it.exists() }
        return file.inputStream().use { NerModelData.load(it) }
    }

    private fun createEngine(): Triple<DialogueStateMachine, RoleRegistry, CorrectionLearningEngine> {
        val ner = loadNerModel()
        val registry = RoleRegistry(ner, initialVoices = emptyList())
        val learning = CorrectionLearningEngine(correctionDao = null)
        val sm = DialogueStateMachine(ner, registry).apply {
            learningEngine = learning
        }
        return Triple(sm, registry, learning)
    }

    @Test
    fun consecutiveDoubleQuotedThoughtsStayWithThinkerAndDoNotFlipDialoguePair() {
        val (sm, _, _) = createEngine()
        val book = "测试心理书"

        // 先建立 张三 与 李四 的对话对
        val p1 = "张三道：“今晚必须查清楚。”"
        sm.processParagraph(book, p1, TextSegmenter.segmentParagraph(p1))
        val p2 = "李四问道：“你有什么线索？”"
        sm.processParagraph(book, p2, TextSegmenter.segmentParagraph(p2))

        // 张三进入双引号心理描写
        val p3 = "张三心中暗道：“这只鬼的规律难道是触发式的？”"
        val r3 = sm.processParagraph(book, p3, TextSegmenter.segmentParagraph(p3))
        val d3 = r3.first { it.segment.type == SegmentType.THOUGHT || it.segment.type == SegmentType.DIALOGUE }
        assertEquals("张三", d3.speakerKey)

        // 下一段无提示词的连续双引号心理描写，绝不能被 Ping-Pong 翻转成李四
        val p4 = "“不对，如果真是那样的话，刚才那个人早就死了。”"
        val r4 = sm.processParagraph(book, p4, TextSegmenter.segmentParagraph(p4))
        val d4 = r4.first { it.segment.type == SegmentType.THOUGHT || it.segment.type == SegmentType.DIALOGUE }
        assertEquals("张三", d4.speakerKey)
        assertEquals(SegmentType.THOUGHT, d4.segment.type)
    }

    @Test
    fun unquotedPlainTextThoughtsAreSegmentedAndContinued() {
        val (sm, _, _) = createEngine()
        val book = "测试无引号心理"

        // 段内心理引导 + 无引号心理
        val p1 = "杨间心中暗道，这东西绝对不能碰。"
        val segs1 = TextSegmenter.segmentParagraph(p1, enableThoughtAttribution = true)
        assertTrue("应切分出 THOUGHT 片段", segs1.any { it.type == SegmentType.THOUGHT })
        val r1 = sm.processParagraph(book, p1, segs1)
        val t1 = r1.first { it.segment.type == SegmentType.THOUGHT }
        assertEquals("杨间", t1.speakerKey)

        // 紧接着的纯文本无引号反问心理段，应自动晋升为 THOUGHT 并归属杨间
        val p2 = "难道刚才那个人已经死了？"
        val r2 = sm.processParagraph(book, p2, TextSegmenter.segmentParagraph(p2))
        assertEquals(1, r2.size)
        assertEquals(SegmentType.THOUGHT, r2[0].segment.type)
        assertEquals("杨间", r2[0].speakerKey)
    }

    @Test
    fun sandwichedActionBetweenTwoDialoguesDoesNotStealFirstDialogue() {
        val (sm, _, _) = createEngine()
        val book = "测试夹心动作"

        // 建立张三与李四对话上下文（上一句是李四说的）
        val p1 = "张三道：“今晚必须行动。”"
        sm.processParagraph(book, p1, TextSegmenter.segmentParagraph(p1))
        val p2 = "李四道：“里面太危险了。”"
        sm.processParagraph(book, p2, TextSegmenter.segmentParagraph(p2))

        // 经典夹心句式：“无提示词的话” + 另一角色动作。 + “第二段话”
        val p3 = "“你确定不进去吗？”李四皱了皱眉，深吸一口气。“我必须去。”"
        val r3 = sm.processParagraph(book, p3, TextSegmenter.segmentParagraph(p3))
        val dialogues = r3.filter { it.segment.type == SegmentType.DIALOGUE }
        assertEquals(2, dialogues.size)
        assertEquals("前一段无提示词对话应属于张三，不能被李四的后置动作抢麦", "张三", dialogues[0].speakerKey)
        assertEquals("后一段对话应由前置动作归属给李四", "李四", dialogues[1].speakerKey)
    }

    @Test
    fun sameSpeakerContinuationAndThreePersonGroupAmbiguity() {
        val (sm, _, _) = createEngine()
        val book = "测试连说与群像"

        val p1 = "张三道：“这件事比我们想象的复杂得多，绝对不能掉以轻心。”"
        sm.processParagraph(book, p1, TextSegmenter.segmentParagraph(p1))
        val p2 = "李四道：“你先说说昨晚查到了什么。”"
        sm.processParagraph(book, p2, TextSegmenter.segmentParagraph(p2))
        val p3 = "张三道：“昨晚我去调取了大楼外围的全部监控录像，整整看了三个小时。”"
        sm.processParagraph(book, p3, TextSegmenter.segmentParagraph(p3))

        // 张三带连接词连续分多段说明，应继续归属张三
        val p4 = "“而且我发现后门那边根本没有任何人进出过的痕迹。”"
        val r4 = sm.processParagraph(book, p4, TextSegmenter.segmentParagraph(p4))
        assertEquals("张三", r4.first { it.segment.type == SegmentType.DIALOGUE }.speakerKey)

        // 第三人王五入场与众人并列对视后，无提示词对白必须标记歧义交由模型裁决
        val p5 = "张三、李四和王五站在大厅里，脸色都很难看。"
        sm.processParagraph(book, p5, TextSegmenter.segmentParagraph(p5))
        val p6 = "“那问题到底出在哪里？”"
        val r6 = sm.processParagraph(book, p6, TextSegmenter.segmentParagraph(p6))
        val d6 = r6.first { it.segment.type == SegmentType.DIALOGUE }
        assertTrue("3 人群像无提示词对白应标记歧义交由小模型裁决", d6.isAmbiguous)
        assertTrue("候选池应包含第三人王五", d6.candidateScores.containsKey("王五"))
    }

    @Test
    fun correctionLearningEngineLearnsOnlineWeightsAndInjectsFewShotPrompt() = runBlocking {
        val learning = CorrectionLearningEngine(correctionDao = null)
        val book = "诡秘之主"

        // 用户纠错：把带“啧啧，愚蠢”的台词从 错判的克莱恩 纠正为 阿尔杰，且属于同人续说
        val count = learning.recordCorrection(
            bookKey = book,
            utteranceText = "啧啧，愚蠢的家伙，连这点常识都不懂。",
            contextSnippet = "船舱里一片沉默。“啧啧，愚蠢的家伙，连这点常识都不懂。”",
            segmentType = SegmentType.DIALOGUE,
            predictedSpeaker = "克莱恩",
            correctedSpeaker = "阿尔杰",
            prevSpeakerBeforeThis = "阿尔杰"
        )
        assertEquals(1, count)
        assertEquals("阿尔杰", learning.lookupExactCorrection(book, "啧啧，愚蠢的家伙，连这点常识都不懂。"))

        // 在线口癖权重应给 阿尔杰 加正分、给 克莱恩 减分
        val scores = learning.scoreCandidatesForUtterance(
            bookKey = book,
            utteranceText = "啧啧，真是愚蠢。",
            candidates = listOf("克莱恩", "阿尔杰")
        )
        assertTrue((scores["阿尔杰"] ?: 0.0) > 0.0)
        assertTrue((scores["克莱恩"] ?: 0.0) < 0.0)

        // 单书风格偏置应自动向“续说”倾斜
        assertTrue(learning.getBookStyleBias(book).continueVsSwitchBias > 0.0)

        // Few-Shot 检索并注入 GGUF Prompt
        val fewShots = learning.retrieveFewShotExamples(
            bookKey = book,
            currentParagraph = "“啧啧，你还是这么天真。”",
            targetUtterance = "啧啧，你还是这么天真。",
            candidates = listOf("克莱恩" to "男", "阿尔杰" to "男")
        )
        assertTrue(fewShots.isNotEmpty())
        val prompt = LocalLlamaServerBackend.buildClosedChoicePrompt(
            recentAnnotatedLines = listOf("[阿尔杰] “海面起雾了。”"),
            targetUtterance = "啧啧，你还是这么天真。",
            candidates = listOf("克莱恩" to "男", "阿尔杰" to "男"),
            currentParagraph = "“啧啧，你还是这么天真。”",
            fewShotExamples = fewShots
        )
        assertTrue(prompt.contains("【历史人工纠错参考】"))
        assertTrue(prompt.contains("阿尔杰"))
        assertNotNull(prompt)
        assertFalse(prompt.isBlank())
    }
}
