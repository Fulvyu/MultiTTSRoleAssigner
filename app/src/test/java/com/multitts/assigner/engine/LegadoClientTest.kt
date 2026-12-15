package com.multitts.assigner.engine

import com.multitts.assigner.data.model.LegadoRangeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegadoClientTest {

    @Test
    fun parseBookshelfJsonSortsCurrentReadingFirstAndHandlesNullableFields() {
        val raw = """
            {
              "isSuccess": true,
              "errorMsg": "",
              "data": [
                {
                  "bookUrl": "/storage/emulated/0/Books/old.txt",
                  "name": "旧书",
                  "author": "作者甲",
                  "origin": "loc_book",
                  "originName": "old.txt",
                  "totalChapterNum": 120,
                  "durChapterIndex": 10,
                  "durChapterTitle": null,
                  "durChapterTime": 1700000000000,
                  "type": 0
                },
                {
                  "bookUrl": "https://example.com/book/123",
                  "name": "神秘复苏",
                  "author": "佛前献花",
                  "origin": "https://example.com",
                  "originName": "示例书源",
                  "totalChapterNum": 1500,
                  "durChapterIndex": 127,
                  "durChapterTitle": "第128章 鬼域",
                  "durChapterTime": 1790000000000,
                  "latestChapterTitle": "第1500章 终章",
                  "type": 0
                }
              ]
            }
        """.trimIndent()

        val res = LegadoClient.parseBookshelfJson(raw)
        assertTrue(res.isSuccess)
        val books = res.getOrThrow()
        assertEquals(2, books.size)
        // 最近阅读时间最晚的书必须排在第一位，方便置顶显示为“正在阅读”
        assertEquals("神秘复苏", books[0].name)
        assertFalse(books[0].isLocal)
        assertEquals(127, books[0].durChapterIndex)
        assertEquals("第128章 鬼域", books[0].durChapterTitle)

        assertEquals("旧书", books[1].name)
        assertTrue(books[1].isLocal)
        assertEquals("", books[1].durChapterTitle)
    }

    @Test
    fun parseBookshelfJsonHandlesEmptyBookshelfAndErrorsGracefully() {
        val emptyMsg = """{"isSuccess":false,"errorMsg":"还没有添加小说"}"""
        val emptyRes = LegadoClient.parseBookshelfJson(emptyMsg)
        assertTrue(emptyRes.isSuccess)
        assertTrue(emptyRes.getOrThrow().isEmpty())

        val errMsg = """{"isSuccess":false,"errorMsg":"数据库查询异常"}"""
        val errRes = LegadoClient.parseBookshelfJson(errMsg)
        assertTrue(errRes.isFailure)
    }

    @Test
    fun parseChapterListAndContentSplitsCleanParagraphs() {
        val chaptersJson = """
            {
              "isSuccess": true,
              "errorMsg": "",
              "data": [
                {"index": 2, "title": "第2章 教室", "url": "c2", "isVolume": false},
                {"index": 0, "title": "第一卷", "url": "v1", "isVolume": true},
                {"index": 1, "title": "第1章 敲门声", "url": "c1", "isVolume": false}
              ]
            }
        """.trimIndent()
        val chapters = LegadoClient.parseChapterListJson(chaptersJson).getOrThrow()
        assertEquals(listOf(0, 1, 2), chapters.map { it.index })
        assertTrue(chapters[0].isVolume)
        assertFalse(chapters[1].isVolume)

        val contentJson = """
            {
              "isSuccess": true,
              "errorMsg": "",
              "data": "\u3000\u3000杨间冷哼一声：\u201C你算什么东西？\u201D\n\n<img src=\"x.jpg\">\n　　王小明推了推眼镜：“先冷静一下。”  \r\n"
            }
        """.trimIndent()
        val content = LegadoClient.parseBookContentJson(contentJson).getOrThrow()
        val paras = LegadoClient.splitContentToParagraphs(content)
        assertEquals(2, paras.size)
        assertEquals("杨间冷哼一声：“你算什么东西？”", paras[0])
        assertEquals("王小明推了推眼镜：“先冷静一下。”", paras[1])
    }

    @Test
    fun resolveChapterRangeComputesAllFiveModesAccurately() {
        // 1. 围绕当前进度：前20 ~ 后50
        assertEquals(
            80..150,
            LegadoClient.resolveChapterRange(
                mode = LegadoRangeMode.AROUND_CURRENT,
                totalChapters = 500,
                durChapterIndex = 100,
                lastScannedIndex = -1
            )
        )
        // 2. 增量追更：从上次已扫 150 的下一章 (151) 开始
        assertEquals(
            151..210,
            LegadoClient.resolveChapterRange(
                mode = LegadoRangeMode.INCREMENTAL,
                totalChapters = 500,
                durChapterIndex = 160,
                lastScannedIndex = 150
            )
        )
        // 已扫到最后一章时返回空区间，提示暂无新增章节
        assertTrue(
            LegadoClient.resolveChapterRange(
                mode = LegadoRangeMode.INCREMENTAL,
                totalChapters = 100,
                durChapterIndex = 99,
                lastScannedIndex = 99
            ).isEmpty()
        )
        // 3. 已读进度全部
        assertEquals(
            0..100,
            LegadoClient.resolveChapterRange(
                mode = LegadoRangeMode.READ_SO_FAR,
                totalChapters = 500,
                durChapterIndex = 100,
                lastScannedIndex = -1
            )
        )
        // 4. 自定义起止（哪怕起止填反也自动纠偏）
        assertEquals(
            9..29,
            LegadoClient.resolveChapterRange(
                mode = LegadoRangeMode.CUSTOM,
                totalChapters = 500,
                durChapterIndex = 100,
                lastScannedIndex = -1,
                customStartOneBased = 30,
                customEndOneBased = 10
            )
        )
        // 5. 全书所有章节
        assertEquals(
            0..499,
            LegadoClient.resolveChapterRange(
                mode = LegadoRangeMode.FULL_BOOK,
                totalChapters = 500,
                durChapterIndex = 100,
                lastScannedIndex = -1
            )
        )
    }
}
