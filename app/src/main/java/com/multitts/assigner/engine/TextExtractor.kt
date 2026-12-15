package com.multitts.assigner.engine

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * 小说文本提取器：支持 TXT 自动编码探测（UTF-8 / UTF-16 / GB18030）与 EPUB 流式章节解析。
 */
object TextExtractor {

    private val GB18030: Charset = runCatching { Charset.forName("GB18030") }
        .getOrElse { Charset.forName("GBK") }

    data class ExtractResult(
        val paragraphs: List<String>,
        val totalChars: Long,
        val detectedFormat: String
    )

    /**
     * 探测字节数组编码，优先识别 BOM，其次严格校验 UTF-8，失败则回退到 GB18030。
     */
    fun detectCharset(sample: ByteArray): Pair<Charset, Int> {
        if (sample.size >= 3 &&
            sample[0] == 0xEF.toByte() &&
            sample[1] == 0xBB.toByte() &&
            sample[2] == 0xBF.toByte()
        ) {
            return StandardCharsets.UTF_8 to 3
        }
        if (sample.size >= 2) {
            if (sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) {
                return StandardCharsets.UTF_16LE to 2
            }
            if (sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) {
                return StandardCharsets.UTF_16BE to 2
            }
        }

        // 截去样本尾部可能被劈断的 UTF-8 多字节残留（最多 3 字节）后再做严格校验
        var checkLen = sample.size
        if (checkLen > 8) {
            for (back in 1..3) {
                val b = sample[checkLen - back].toInt() and 0xFF
                if ((b and 0xC0) == 0x80) {
                    continue
                } else if (b >= 0xC0) {
                    checkLen -= back
                    break
                } else {
                    break
                }
            }
        }

        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(sample, 0, checkLen))
            StandardCharsets.UTF_8 to 0
        } catch (_: Exception) {
            GB18030 to 0
        }
    }

    /**
     * 按文件名自动选择 TXT 或 EPUB 解析模式并流式输出非空段落。
     */
    fun extract(
        fileName: String,
        inputStream: InputStream,
        onParagraph: (String) -> Unit
    ): Pair<Long, String> {
        val lower = fileName.lowercase()
        return if (lower.endsWith(".epub")) {
            val chars = extractEpub(inputStream, onParagraph)
            chars to "EPUB"
        } else {
            val (chars, charsetName) = extractTxt(inputStream, onParagraph)
            chars to "TXT($charsetName)"
        }
    }

    /**
     * 提取全量文本段落（适合单测与中小文件）。
     */
    fun extractAll(fileName: String, inputStream: InputStream): ExtractResult {
        val list = ArrayList<String>()
        val (chars, fmt) = extract(fileName, inputStream) { list.add(it) }
        return ExtractResult(list, chars, fmt)
    }

    /**
     * 流式读取 TXT：仅缓存前 64KB 探测编码，再用 SequenceInputStream 拼接顺读全文。
     */
    fun extractTxt(
        inputStream: InputStream,
        onParagraph: (String) -> Unit
    ): Pair<Long, String> {
        val buffered = BufferedInputStream(inputStream)
        val probeSize = 64 * 1024
        val probeBuf = ByteArray(probeSize)
        var readTotal = 0
        while (readTotal < probeSize) {
            val n = buffered.read(probeBuf, readTotal, probeSize - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        val sample = if (readTotal == probeSize) probeBuf else probeBuf.copyOf(readTotal)
        val (charset, bomLen) = detectCharset(sample)

        val headStream = ByteArrayInputStream(sample, bomLen, (sample.size - bomLen).coerceAtLeast(0))
        val fullStream = SequenceInputStream(headStream, buffered)

        var totalChars = 0L
        BufferedReader(InputStreamReader(fullStream, charset)).use { reader ->
            var line: String? = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    totalChars += trimmed.length
                    onParagraph(trimmed)
                }
                line = reader.readLine()
            }
        }
        return totalChars to charset.name()
    }

    /**
     * 解析 EPUB 压缩包，按 container.xml -> OPF spine 顺序提取章节正文章节并按段落输出。
     */
    fun extractEpub(
        inputStream: InputStream,
        onParagraph: (String) -> Unit
    ): Long {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val normName = entry.name.replace('\\', '/').trimStart('/')
                    val lower = normName.lowercase()
                    val isTextAsset = lower == "mimetype" ||
                        lower.endsWith(".xml") ||
                        lower.endsWith(".opf") ||
                        lower.endsWith(".ncx") ||
                        lower.endsWith(".xhtml") ||
                        lower.endsWith(".html") ||
                        lower.endsWith(".htm")
                    if (isTextAsset && entry.size <= 25L * 1024 * 1024) {
                        entries[normName] = readAllBytes(zis)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val orderedChapterKeys = resolveEpubSpineOrder(entries)
        var totalChars = 0L
        for (key in orderedChapterKeys) {
            val bytes = entries[key] ?: continue
            val html = bytes.toString(StandardCharsets.UTF_8)
            val plain = htmlToPlainText(html)
            for (line in plain.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    totalChars += trimmed.length
                    onParagraph(trimmed)
                }
            }
        }
        return totalChars
    }

    private fun readAllBytes(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun resolveEpubSpineOrder(entries: Map<String, ByteArray>): List<String> {
        val containerXml = entries["META-INF/container.xml"]?.toString(StandardCharsets.UTF_8)
        var opfPath: String? = null
        if (containerXml != null) {
            val m = Regex("""full-path\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(containerXml)
            opfPath = m?.groupValues?.getOrNull(1)?.replace('\\', '/')?.trimStart('/')
        }
        if (opfPath == null || !entries.containsKey(opfPath)) {
            opfPath = entries.keys.firstOrNull { it.lowercase().endsWith(".opf") }
        }

        if (opfPath != null && entries.containsKey(opfPath)) {
            val opfText = entries.getValue(opfPath).toString(StandardCharsets.UTF_8)
            val opfDir = opfPath.substringBeforeLast('/', "")
            val idToHref = HashMap<String, String>()
            val itemRegex = Regex("""<item\b([^>]+)/?>""", RegexOption.IGNORE_CASE)
            val idRegex = Regex("""\bid\s*=\s*["']([^"']+)["']""")
            val hrefRegex = Regex("""\bhref\s*=\s*["']([^"']+)["']""")

            for (match in itemRegex.findAll(opfText)) {
                val attrs = match.groupValues[1]
                val id = idRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
                val href = hrefRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
                val resolved = resolvePath(opfDir, href)
                idToHref[id] = resolved
            }

            val spinePaths = ArrayList<String>()
            val itemRefRegex = Regex("""<itemref\b([^>]+)/?>""", RegexOption.IGNORE_CASE)
            val idRefRegex = Regex("""\bidref\s*=\s*["']([^"']+)["']""")
            for (match in itemRefRegex.findAll(opfText)) {
                val idRef = idRefRegex.find(match.groupValues[1])?.groupValues?.getOrNull(1) ?: continue
                val path = idToHref[idRef] ?: continue
                if (entries.containsKey(path)) {
                    spinePaths.add(path)
                }
            }
            if (spinePaths.isNotEmpty()) {
                return spinePaths
            }
        }

        // 回退：按路径顺序提取所有 HTML/XHTML 文件
        return entries.keys
            .filter {
                val l = it.lowercase()
                l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm")
            }
            .sorted()
    }

    private fun resolvePath(baseDir: String, rel: String): String {
        val cleanRel = rel.substringBefore('#').substringBefore('?').replace('\\', '/')
        val combined = if (baseDir.isEmpty()) cleanRel else "$baseDir/$cleanRel"
        val parts = ArrayDeque<String>()
        for (seg in combined.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return parts.joinToString("/")
    }

    private val BLOCK_STRIP_REGEX = Regex("""<(head|script|style)\b[^>]*>[\s\S]*?</\1>""", RegexOption.IGNORE_CASE)
    private val BLOCK_NEWLINE_REGEX = Regex("""</?(p|div|br|h[1-6]|li|tr|blockquote|section|article)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ANY_TAG_REGEX = Regex("""<[^>]+>""")
    private val NUMERIC_ENTITY_REGEX = Regex("""&#(x?)([0-9a-fA-F]+);""")

    internal fun htmlToPlainText(html: String): String {
        var s = BLOCK_STRIP_REGEX.replace(html, "")
        s = BLOCK_NEWLINE_REGEX.replace(s, "\n")
        s = ANY_TAG_REGEX.replace(s, "")
        s = s.replace("&nbsp;", " ")
            .replace("&quot;", "\"")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&lsquo;", "‘")
            .replace("&rsquo;", "’")
            .replace("&hellip;", "…")
            .replace("&mdash;", "—")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
        s = NUMERIC_ENTITY_REGEX.replace(s) { m ->
            val isHex = m.groupValues[1].equals("x", ignoreCase = true)
            val code = m.groupValues[2].toIntOrNull(if (isHex) 16 else 10)
            if (code != null && code in 1..0x10FFFF) {
                String(Character.toChars(code))
            } else {
                ""
            }
        }
        return s
    }
}
