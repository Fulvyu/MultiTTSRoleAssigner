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

    @Test
    fun scansAllChaptersWithExactCountsAndSingleChapterSnippetsWithContext() {
        val tmp = File.createTempFile("chap_full_scan_test_", ".txt")
        try {
            val lines = listOf(
                "第一章 论坛里的故事",
                "开场铺垫第一段。",
                "开场铺垫第二段。",
                "杨间躺在被窝里翻着手机，杨队长的威名日后响彻大昌市。",
                "“别吵了。”杨队皱眉说道。",
                "后续收尾第一段。",
                "后续收尾第二段。",
                "第二章 无人提及",
                "这一章全是风景与路人的日常描写。",
                "第三章 再次登场",
                "夜雾弥漫在校园操场。",
                "杨间脚步微顿，冷冷看着面前的杨间幻影。"
            )
            tmp.writeText(lines.joinToString("\n"), StandardCharsets.UTF_8)

            val index = BookChapterLocator.indexParagraphFile(tmp)
            assertEquals(3, index.chapters.size)

            // 同时检索主名与别名（杨队长/杨队有前缀重叠，应按最长不重叠精确计数）
            val hits = index.scanAllRoleChapterHits("杨间", aliases = listOf("杨队", "杨队长"))
            assertEquals(2, hits.size)

            val ch1 = hits[0]
            assertEquals(0, ch1.chapterIndex)
            assertEquals(1, ch1.chapterNumber)
            assertEquals("第一章 论坛里的故事", ch1.chapterTitle)
            // 第一章正文命中：杨间(1) + 杨队长(1) + 杨队(1) = 3 次
            assertEquals(3, ch1.occurrenceCount)
            assertTrue("优先抽取含引号对话段作为摘录", ch1.previewExcerpt.contains("“别吵了。”杨队"))

            val ch3 = hits[1]
            assertEquals(2, ch3.chapterIndex)
            assertEquals(3, ch3.chapterNumber)
            assertEquals("第三章 再次登场", ch3.chapterTitle)
            assertEquals(2, ch3.occurrenceCount)

            // 验证单章按命中自然段逐条拆分及前后各 2 段上下文
            val detail1 = index.readChapterOccurrences(0, "杨间", aliases = listOf("杨队", "杨队长"))
            assertNotNull(detail1)
            assertEquals(3, detail1!!.totalOccurrences)
            assertEquals(2, detail1.snippets.size)
            assertEquals(1, detail1.snippets[0].ordinal)
            assertEquals(2, detail1.snippets[0].matchCountInParagraph)
            assertEquals(listOf("开场铺垫第一段。", "开场铺垫第二段。"), detail1.snippets[0].contextBefore)
            assertEquals(listOf("“别吵了。”杨队皱眉说道。", "后续收尾第一段。"), detail1.snippets[0].contextAfter)

            assertEquals(2, detail1.snippets[1].ordinal)
            assertEquals(1, detail1.snippets[1].matchCountInParagraph)
            assertEquals(listOf("后续收尾第一段。", "后续收尾第二段。"), detail1.snippets[1].contextAfter)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun chapterCacheStoreMergesIncrementsAndScansAccurately() {
        val tmp = File.createTempFile("chap_cache_test_", ".chcache")
        try {
            tmp.delete()
            BookChapterCacheStore.mergeAndSaveChapters(
                tmp,
                mapOf(
                    0 to CachedChapterContent(0, "第一章 初遇", listOf("旁白起句。", "“你好。”江艳笑道。")),
                    2 to CachedChapterContent(2, "第三章 归来", listOf("江姨拎着袋子走进门，江艳也跟在后面。"))
                )
            )
            // 增量追加第二章，验证不覆盖已有章且保持章号升序
            BookChapterCacheStore.mergeAndSaveChapters(
                tmp,
                mapOf(
                    1 to CachedChapterContent(1, "第二章 空白", listOf("这一章没有出现目标人物。"))
                )
            )

            assertEquals(setOf(0, 1, 2), BookChapterCacheStore.readCachedIndices(tmp))

            val hits = BookChapterCacheStore.scanRoleChapterHits(tmp, "江艳", aliases = listOf("江姨"))
            assertEquals(2, hits.size)
            assertEquals(1, hits[0].chapterNumber)
            assertEquals(1, hits[0].occurrenceCount)
            assertEquals(3, hits[1].chapterNumber)
            assertEquals(2, hits[1].occurrenceCount)

            val ch3 = BookChapterCacheStore.readSingleChapter(tmp, 2)
            assertNotNull(ch3)
            assertEquals("第三章 归来", ch3!!.title)
            assertEquals(1, ch3.paragraphs.size)
        } finally {
            tmp.delete()
        }
    }
}
