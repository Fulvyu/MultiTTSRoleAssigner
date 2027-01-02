package com.multitts.assigner

import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.model.BookshelfLayoutMode
import com.multitts.assigner.data.repo.AppSettings
import com.multitts.assigner.engine.BookChapterLocator
import com.multitts.assigner.engine.BookCoverStore
import com.multitts.assigner.engine.LegadoClient
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.TextExtractor
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BookshelfCoversAndVerifyGatingTest {

    @Test
    fun parseLegadoBookshelfExtractsCoverAndPrefersCustomCover() {
        val raw = """
            {
              "isSuccess": true,
              "errorMsg": "",
              "data": [
                {
                  "bookUrl": "https://example.com/book/1",
                  "name": "神秘复苏",
                  "author": "佛前献花",
                  "origin": "https://example.com",
                  "originName": "示例书源",
                  "totalChapterNum": 1432,
                  "durChapterIndex": 120,
                  "durChapterTime": 1790000000000,
                  "coverUrl": "https://img.example.com/default.jpg",
                  "customCoverUrl": "https://img.example.com/custom.jpg"
                },
                {
                  "bookUrl": "https://example.com/book/2",
                  "name": "轮回乐园",
                  "author": "那一只蚊子",
                  "origin": "https://example.com",
                  "originName": "示例书源",
                  "totalChapterNum": 4480,
                  "durChapterIndex": 200,
                  "durChapterTime": 1780000000000,
                  "coverUrl": "https://img.example.com/2.jpg",
                  "customCoverUrl": ""
                }
              ]
            }
        """.trimIndent()

        val books = LegadoClient.parseBookshelfJson(raw).getOrThrow()
        assertEquals(2, books.size)
        assertEquals("https://img.example.com/custom.jpg", books[0].resolvedCoverUrl())
        assertEquals("https://img.example.com/2.jpg", books[1].resolvedCoverUrl())
    }

    @Test
    fun parseLegadoCoverUrlExtractsHeadersSuffix() {
        val raw = """https://cdn.example.com/cover/101.jpg,{"headers":{"Referer":"https://example.com/","User-Agent":"Legado"}}"""
        val parsed = BookCoverStore.parseLegadoCoverUrl(raw)
        assertEquals("https://cdn.example.com/cover/101.jpg", parsed.cleanUrl)
        assertEquals("https://example.com/", parsed.headers["Referer"])
        assertEquals("Legado", parsed.headers["User-Agent"])

        val plain = BookCoverStore.parseLegadoCoverUrl("https://cdn.example.com/plain.png")
        assertEquals("https://cdn.example.com/plain.png", plain.cleanUrl)
        assertTrue(plain.headers.isEmpty())
    }

    @Test
    fun extractTxtInfersAuthorFromFileNameAndHeadLines() {
        val authorFromFile = TextExtractor.inferAuthorFromFileNameAndHead(
            "《大奉打更人》（校对版全本）作者：卖报小郎君.txt",
            listOf("第一章 牢狱之灾", "许七安悠悠醒来。")
        )
        assertEquals("卖报小郎君", authorFromFile)

        val authorFromHead = TextExtractor.inferAuthorFromFileNameAndHead(
            "宿命之环.txt",
            listOf("宿命之环", "作者：爱潜水的乌贼", "第一章 梦境")
        )
        assertEquals("爱潜水的乌贼", authorFromHead)
    }

    @Test
    fun extractEpubWithMetadataReadsAuthorCoverAndSpineCount() {
        val fakeCover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write(
                """
                <package>
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>夜的命名术</dc:title>
                    <dc:creator>会说话的肘子</dc:creator>
                    <meta name="cover" content="cover-img"/>
                  </metadata>
                  <manifest>
                    <item id="cover-img" href="Images/cover.jpg" media-type="image/jpeg"/>
                    <item id="ch1" href="Text/ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="Text/ch2.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/Images/cover.jpg"))
            zos.write(fakeCover)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/Text/ch1.xhtml"))
            zos.write("<html><body><h1>第一章 庆尘</h1><p>庆尘抬头望向夜空。</p></body></html>".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/Text/ch2.xhtml"))
            zos.write("<html><body><h1>第二章 倒计时</h1><p>手表上的数字开始跳动。</p></body></html>".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }

        val paragraphs = mutableListOf<String>()
        val result = TextExtractor.extractWithMetadata("夜的命名术.epub", ByteArrayInputStream(bos.toByteArray())) {
            paragraphs.add(it)
        }
        assertEquals("EPUB", result.detectedFormat)
        assertEquals("会说话的肘子", result.metadata.author)
        assertEquals(2, result.metadata.spineChapterCount)
        assertNotNull(result.metadata.coverBytes)
        assertArrayEquals(fakeCover, result.metadata.coverBytes)
        assertEquals(2, paragraphs.count { BookChapterLocator.isChapterHeading(it) })
    }

    @Test
    fun bookProjectEntityResolvesEffectiveScannedChapters() {
        val localBook = BookProjectEntity(
            title = "测试书",
            fileName = "test.txt",
            format = "TXT(UTF-8)",
            totalChars = 50000L,
            totalChapters = 120,
            scannedChapters = 88
        )
        assertEquals(88, localBook.effectiveScannedChapters())

        val legacyLegado = BookProjectEntity(
            title = "阅读书",
            fileName = "Legado·阅读书",
            format = "阅读网文",
            totalChars = 50000L,
            legadoBookUrl = "https://example.com/b",
            legadoLastChapterIndex = 49,
            legadoScannedChapters = 35
        )
        assertEquals(35, legacyLegado.effectiveScannedChapters())
    }

    @Test
    fun localSmallModelInstallationRequiresExistingNonEmptyGgufFile() {
        val mgr = ModelLifecycleManager(context = null, nerModelData = NerModelData())
        // 即使 localLlmEndpoint 保持默认本地地址，未配置 GGUF 时也必须判定为未安装
        assertFalse(mgr.hasInstalledLocalLlm(ProxySettings(ggufModelPath = "")))
        assertFalse(mgr.hasInstalledLocalLlm(ProxySettings(ggufModelPath = "Z:/non_existent_model.gguf")))

        val tempGguf = File.createTempFile("test_small_model_", ".gguf")
        try {
            // 空文件不算已安装
            assertFalse(mgr.hasInstalledLocalLlm(ProxySettings(ggufModelPath = tempGguf.absolutePath)))
            // 写入非空内容后判定为已安装
            tempGguf.writeBytes(byteArrayOf(0x47, 0x47, 0x55, 0x46))
            assertTrue(mgr.hasInstalledLocalLlm(ProxySettings(ggufModelPath = tempGguf.absolutePath)))
        } finally {
            tempGguf.delete()
        }
    }

    @Test
    fun appSettingsPreservesBookshelfLayoutAndSubTabAcrossUnrelatedUpdates() {
        val gridOnLegado = AppSettings()
            .copy(bookshelfLayoutMode = BookshelfLayoutMode.GRID, lastBooksSubTab = 1)
        val afterSync = gridOnLegado.copy(lastMultiTtsSyncMs = 123456789L)
        assertEquals(BookshelfLayoutMode.GRID, afterSync.bookshelfLayoutMode)
        assertEquals(1, afterSync.lastBooksSubTab)
        assertEquals(123456789L, afterSync.lastMultiTtsSyncMs)
    }
}
