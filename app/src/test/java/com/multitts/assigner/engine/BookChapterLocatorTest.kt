package com.multitts.assigner.engine

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.proxy.inference.LocalLlamaServerBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets

class BookChapterLocatorTest {

    @Test
    fun locatesExactChapterByOffsetAndExtractsFocusedWindow() {
        val tmp = File.createTempFile("chap_locator_test_", ".txt")
        try {
            val ch1 = listOf(
                "第一章 诡异开端",
                "夜色深沉，杨间独自走在无人的街道上。",
                "“这里不对劲。”杨间低声说道。"
            )
            val ch2 = listOf(
                "第二章 道观老道",
                "山顶道观香火稀疏，一名中年道士缓步走出。",
                "“贫道张道流，见过施主。”张道长拱手一礼。",
                "众人纷纷称赞张道长法力高强。"
            )
            val lines = ch1 + ch2
            tmp.writeText(lines.joinToString("\n"), StandardCharsets.UTF_8)

            val index = BookChapterLocator.indexParagraphFile(tmp)
            assertEquals(2, index.chapters.size)
            assertEquals("第一章 诡异开端", index.chapters[0].title)
            assertEquals("第二章 道观老道", index.chapters[1].title)

            // 用第二章大致偏移定位张道长
            val ch2Offset = index.chapters[1].startChar + 15L
            val located = index.locateChapterForRole(
                roleName = "张道长",
                firstPos = ch2Offset
            )
            assertNotNull(located)
            assertEquals("第二章 道观老道", located!!.chapterTitle)
            assertTrue(located.focusedWindow.contains("贫道张道流"))
            assertTrue(located.focusedWindow.contains("张道长"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun chunksLongChapterWithOverlap() {
        val para = "这是一段用于测试整章完整通读分段逻辑的中文小说正文段落，包含人物对话与情节推进。"
        val longChapter = (1..120).joinToString("\n") { "第${it}段：$para" }
        val chunks = BookChapterLocator.chunkFullChapter(
            fullText = longChapter,
            chunkSize = 1200,
            overlap = 120,
            maxChunks = 4
        )
        assertEquals(4, chunks.size)
        assertTrue(chunks.all { it.length >= 900 })
    }

    @Test
    fun parsesChapterRoleAuditReplyCorrectly() {
        val opts = SmallModelVerifyOptions(
            checkNamePurify = true,
            checkTitleAliasMerge = true,
            checkGenderAndAge = true
        )
        val raw = """
            NAME: KEEP
            MERGE: 张道流
            GENDER: MALE
            AGE: MATURE
        """.trimIndent()
        val verdict = LocalLlamaServerBackend.parseChapterRoleAuditReply(
            raw = raw,
            originalName = "张道长",
            knownRoster = listOf("杨间", "张道流", "王也"),
            titleCandidates = listOf("张道流", "张伟"),
            options = opts
        )
        assertNotNull(verdict)
        assertEquals("KEEP", verdict!!.nameAction)
        assertEquals("张道流", verdict.mergeTarget)
        assertEquals(Gender.MALE, verdict.gender)
        assertEquals(AgeGroup.MATURE, verdict.ageGroup)

        // 测试吞字修正 + 中文值兼容 + 拒绝不存在的合并目标
        val rawFix = """
            NAME：FIX:杨间
            MERGE：虚构路人
            GENDER：男
            AGE：青年
        """.trimIndent()
        val verdictFix = LocalLlamaServerBackend.parseChapterRoleAuditReply(
            raw = rawFix,
            originalName = "杨间道",
            knownRoster = listOf("杨间", "张道流"),
            titleCandidates = emptyList(),
            options = opts
        )
        assertNotNull(verdictFix)
        assertEquals("FIX:杨间", verdictFix!!.nameAction)
        assertNull(verdictFix.mergeTarget)
        assertEquals(Gender.MALE, verdictFix.gender)
        assertEquals(AgeGroup.YOUNG, verdictFix.ageGroup)
    }
}
