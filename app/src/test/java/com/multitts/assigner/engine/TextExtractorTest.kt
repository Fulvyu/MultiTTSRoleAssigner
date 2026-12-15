package com.multitts.assigner.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TextExtractorTest {

    @Test
    fun extractUtf8AndGbkTxtCorrectly() {
        val sampleText = "第一章 初入江湖\n李追远皱了皱眉，问道：“这是哪里？”\n秦叔笑道：“跟我来。”\n"

        // UTF-8 测试
        val utf8Res = TextExtractor.extractAll("book.txt", ByteArrayInputStream(sampleText.toByteArray(StandardCharsets.UTF_8)))
        assertEquals(3, utf8Res.paragraphs.size)
        assertTrue(utf8Res.detectedFormat.contains("UTF-8"))
        assertEquals("李追远皱了皱眉，问道：“这是哪里？”", utf8Res.paragraphs[1])

        // GBK/GB18030 测试
        val gbkBytes = sampleText.toByteArray(Charset.forName("GB18030"))
        val gbkRes = TextExtractor.extractAll("book_gbk.txt", ByteArrayInputStream(gbkBytes))
        assertEquals(3, gbkRes.paragraphs.size)
        assertTrue(gbkRes.detectedFormat.contains("GB"))
        assertEquals("秦叔笑道：“跟我来。”", gbkRes.paragraphs[2])
    }

    @Test
    fun extractEpubFollowsSpineOrderAndStripsHtml() {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """
                <?xml version="1.0"?>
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
                  <manifest>
                    <item id="ch2" href="Text/chapter2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch1" href="Text/chapter1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/Text/chapter1.xhtml"))
            zos.write(
                """
                <html><head><title>第一章</title><style>.a{color:red}</style></head>
                <body><h1>第一章</h1><p>李追远说道：&ldquo;出发。&rdquo;</p></body></html>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("OEBPS/Text/chapter2.xhtml"))
            zos.write(
                """
                <html><body><script>console.log('x');</script><p>山大爷叹道：“小心。”</p></body></html>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()
        }

        val res = TextExtractor.extractAll("novel.epub", ByteArrayInputStream(bos.toByteArray()))
        assertEquals("EPUB", res.detectedFormat)
        assertEquals(listOf("第一章", "李追远说道：“出发。”", "山大爷叹道：“小心。”"), res.paragraphs)
    }
}
