package com.multitts.assigner.proxy

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.engine.SmallModelVerifyOptions
import com.multitts.assigner.proxy.attribution.BookScriptEntry
import com.multitts.assigner.proxy.attribution.BookScriptStore
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.inference.BatchDialogueQuery
import com.multitts.assigner.proxy.inference.LocalLlamaServerBackend
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.io.path.createTempDirectory

class BookScriptAndQwen35ParsingTest {

    @Test
    fun `stripThinkingContent cleans complete and unclosed Qwen3_5 think blocks across all parsers`() {
        val rawClosed = "<think>\n候选：0=旁白 1=路人 2=林动 3=绫清竹。\n从上文来看“你找死”应是2林动。\n</think>\n2"
        assertEquals("2", LocalLlamaServerBackend.stripThinkingContent(rawClosed))

        val candidates = listOf("林动" to "男", "绫清竹" to "女")
        assertEquals("林动", LocalLlamaServerBackend.parseChoiceIndex(rawClosed, candidates))

        // 未闭合的 <think> 被截断时，绝不能把思考过程里的"0"或"1"误当答案
        val rawUnclosed = "<think>首先看0号旁白和1号路人..."
        assertEquals("", LocalLlamaServerBackend.stripThinkingContent(rawUnclosed))
        assertNull(LocalLlamaServerBackend.parseChoiceIndex(rawUnclosed, candidates))

        // 姓名核验与称谓归并同样应免疫思考块干扰
        val verifyRaw = "<THINK>分析杨间道是吞字问题</THINK>\nFIX:杨间"
        assertEquals("FIX:杨间", LocalLlamaServerBackend.parseNameVerificationReply(verifyRaw, "杨间道"))

        val aliasRaw = "<think>1号林动符合</think>\n林动"
        assertEquals("林动", LocalLlamaServerBackend.parseTitleAliasMatchReply(aliasRaw, listOf("林动", "林炎")))

        // 章节人物综合体检解析
        val auditRaw = """
            <think>主角青年男性</think>
            NAME: KEEP
            MERGE: 张道流
            GENDER: MALE
            AGE: MATURE
            MORE: NO
        """.trimIndent()
        val verdict = LocalLlamaServerBackend.parseChapterRoleAuditReply(
            raw = auditRaw,
            originalName = "张道长",
            knownRoster = listOf("张道流", "李四"),
            titleCandidates = listOf("张道流"),
            options = SmallModelVerifyOptions()
        )
        assertNotNull(verdict)
        assertEquals("KEEP", verdict!!.nameAction)
        assertEquals("张道流", verdict.mergeTarget)
        assertEquals(Gender.MALE, verdict.gender)
        assertEquals(AgeGroup.MATURE, verdict.ageGroup)

        // 块级批注批量解码
        val items = listOf(
            BatchDialogueQuery(index = 0, utterance = "怎么回事？"),
            BatchDialogueQuery(index = 2, utterance = "别动，有埋伏。")
        )
        val batchRaw = "<think>推理过程0:0 1:1</think>\n[0]: 2\n[2]: 3\n"
        val parsedBatch = LocalLlamaServerBackend.parseBatchChoiceReplies(batchRaw, items, candidates)
        assertEquals("林动", parsedBatch[0])
        assertEquals("绫清竹", parsedBatch[2])
        assertEquals(2, parsedBatch.size)
    }

    @Test
    fun `model variant detection distinguishes specialist non-thinking and thinking Qwen35 models`() {
        assertTrue(LocalLlamaServerBackend.isSpecialistDialogueModel("/sdcard/multitts-dialogue-qwen3.5-4b-q4_k_m.gguf"))
        assertFalse(LocalLlamaServerBackend.mayEmitThinkingChain("/sdcard/multitts-dialogue-qwen3.5-4b-q4_k_m.gguf"))

        assertFalse(LocalLlamaServerBackend.isSpecialistDialogueModel("Qwen3-4B-Instruct-2507-Q4_K_M.gguf"))
        assertFalse(LocalLlamaServerBackend.mayEmitThinkingChain("Qwen3-4B-Instruct-2507-Q4_K_M.gguf"))

        assertFalse(LocalLlamaServerBackend.isSpecialistDialogueModel("Qwen3.5-4B-Q4_K_M.gguf"))
        assertTrue(LocalLlamaServerBackend.mayEmitThinkingChain("Qwen3.5-4B-Q4_K_M.gguf"))

        assertEquals(SpecialRoles.NARRATOR_KEY, LocalLlamaServerBackend.parseChoiceIndex("0", listOf("林动" to "男")))
    }

    @Test
    fun `BookScriptStore supports incremental save fuzzy lookup human correction override and JSON roundtrip`() = runTest {
        val dir = createTempDirectory("book_script_test").toFile()
        try {
            val store = BookScriptStore(testScriptsDir = dir)
            val entriesCh1 = listOf(
                BookScriptEntry(chapterIndex = 1, utterance = "“你竟敢擅闯青阳镇后山？”", speaker = "林啸", source = "LOCAL_LLM"),
                BookScriptEntry(chapterIndex = 1, utterance = "父亲，孩儿知错了", speaker = "林动", source = "SM_FALLBACK")
            )
            store.mergeAndSave("《武动乾坤》", "multitts-dialogue-qwen3.5-2b-q4_k_m.gguf", entriesCh1)

            // 验证去掉引号后的精确命中与模糊去标点命中
            val hit1 = store.lookup("武动乾坤", "你竟敢擅闯青阳镇后山？")
            assertNotNull(hit1)
            assertEquals("林啸", hit1!!.speaker)

            val hitFuzzy = store.lookup("武动乾坤", "你竟敢擅闯青阳镇后山")
            assertNotNull(hitFuzzy)
            assertEquals("林啸", hitFuzzy!!.speaker)

            // 章节断点判定：含 SM_FALLBACK 仍正常统计条数，但若整章都是非 SM_FALLBACK 才算纯完成章
            val stats = store.getStats("武动乾坤")
            assertEquals(2, stats.entryCount)
            assertEquals(1, stats.chapterCount)

            // 验证同类句仅替换 SM_FALLBACK 而不盲目破坏已有高精度
            store.mergeAndSave(
                bookTitle = "武动乾坤",
                modelName = "Qwen3.5-4B",
                newEntries = listOf(
                    BookScriptEntry(chapterIndex = 1, utterance = "父亲，孩儿知错了", speaker = "林青檀", source = "LOCAL_LLM"),
                    BookScriptEntry(chapterIndex = 2, utterance = "你竟敢擅闯青阳镇后山？", speaker = "林琅天", source = "LOCAL_LLM")
                ),
                overwriteExisting = false
            )
            assertEquals("林青檀", store.lookup("武动乾坤", "父亲，孩儿知错了")?.speaker)
            // 验证多章同名台词按 chapterIndexHint 就近歧义消解
            assertEquals("林啸", store.lookup("武动乾坤", "你竟敢擅闯青阳镇后山？", chapterIndexHint = 1)?.speaker)
            assertEquals("林琅天", store.lookup("武动乾坤", "你竟敢擅闯青阳镇后山？", chapterIndexHint = 2)?.speaker)

            // 验证人工纠错实时回写同步覆盖对应条目
            val updated = store.updateSingleEntry("武动乾坤", "父亲，孩儿知错了", "林动", chapterIndexHint = 1)
            assertTrue(updated)
            val afterHuman = store.lookup("武动乾坤", "父亲，孩儿知错了", chapterIndexHint = 1)
            assertEquals("林动", afterHuman?.speaker)
            assertEquals("HUMAN_CORRECTED", afterHuman?.source)

            // 验证标准 JSON 导出与删除后重新导入无损往返
            val exported = store.exportJson("武动乾坤")
            assertNotNull(exported)
            assertTrue(exported!!.contains("\"schemaVersion\": 1"))
            assertTrue(store.deleteScript("武动乾坤"))
            assertNull(store.lookup("武动乾坤", "父亲，孩儿知错了"))

            val reimportedStats = store.importJson(exported)
            assertEquals(3, reimportedStats.entryCount)
            assertEquals(2, reimportedStats.chapterCount)
            assertEquals("林动", store.lookup("武动乾坤", "父亲，孩儿知错了", chapterIndexHint = 1)?.speaker)
        } finally {
            dir.deleteRecursively()
        }
    }
}
