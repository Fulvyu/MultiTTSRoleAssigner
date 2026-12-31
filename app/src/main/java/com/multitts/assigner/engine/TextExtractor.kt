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

    data class BookMetadata(
        val title: String = "",
        val author: String = "",
        val coverBytes: ByteArray? = null,
        val spineChapterCount: Int = 0
    )

    data class ExtractWithMetaResult(
        val totalChars: Long,
        val detectedFormat: String,
        val metadata: BookMetadata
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
     * 按文件名自动选择 TXT 或 EPUB 解析模式并流式输出非空段落，同时提取作者、EPUB 封面与章节结构元数据。
     */
    fun extractWithMetadata(
        fileName: String,
        inputStream: InputStream,
        onParagraph: (String) -> Unit
    ): ExtractWithMetaResult {
        val lower = fileName.lowercase()
        return if (lower.endsWith(".epub")) {
            val (chars, meta) = extractEpubWithMetadata(inputStream, onParagraph)
            val fallbackAuthor = meta.author.ifBlank { inferAuthorFromFileNameAndHead(fileName, emptyList()) }
            ExtractWithMetaResult(
                totalChars = chars,
                detectedFormat = "EPUB",
                metadata = meta.copy(author = fallbackAuthor)
            )
        } else {
            val headLines = ArrayList<String>(28)
            val (chars, charsetName) = extractTxt(inputStream) { para ->
                if (headLines.size < 28) headLines.add(para)
                onParagraph(para)
            }
            val author = inferAuthorFromFileNameAndHead(fileName, headLines)
            ExtractWithMetaResult(
                totalChars = chars,
                detectedFormat = "TXT($charsetName)",
                metadata = BookMetadata(author = author)
            )
        }
    }

    /**
     * 仅快速提取 EPUB/TXT 书籍元数据与封面（适合老书补全封面或关联原文时使用）。
     */
    fun extractMetadataOnly(fileName: String, inputStream: InputStream): BookMetadata {
        val lower = fileName.lowercase()
        return if (lower.endsWith(".epub")) {
            extractEpubWithMetadata(inputStream, onParagraph = null).second.let { meta ->
                if (meta.author.isBlank()) {
                    meta.copy(author = inferAuthorFromFileNameAndHead(fileName, emptyList()))
                } else {
                    meta
                }
            }
        } else {
            val headLines = ArrayList<String>(28)
            runCatching {
                val buffered = BufferedInputStream(inputStream)
                val probeSize = 32 * 1024
                val probeBuf = ByteArray(probeSize)
                var readTotal = 0
                while (readTotal < probeSize) {
                    val n = buffered.read(probeBuf, readTotal, probeSize - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                val sample = if (readTotal == probeSize) probeBuf else probeBuf.copyOf(readTotal)
                val (charset, bomLen) = detectCharset(sample)
                val text = String(sample, bomLen, (sample.size - bomLen).coerceAtLeast(0), charset)
                for (line in text.lineSequence()) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        headLines.add(trimmed)
                        if (headLines.size >= 28) break
                    }
                }
            }
            BookMetadata(author = inferAuthorFromFileNameAndHead(fileName, headLines))
        }
    }

    private val FILENAME_AUTHOR_PATTERNS = listOf(
        Regex("""(?:作者|著|by)\s*[:：\-]?\s*([^\s【】\[\]()（）《》/\\|,，。;；]{1,24})""", RegexOption.IGNORE_CASE)
    )
    private val HEAD_AUTHOR_PATTERN = Regex(
        """^\s*(?:本书作者|原作者|作者|作\s*者|文|著)\s*[:：]\s*(.{1,28})$"""
    )

    /**
     * 从文件名或正文开头若干行推断作者名（如 `《大奉打更人》作者：卖报小郎君.txt`）。
     */
    fun inferAuthorFromFileNameAndHead(fileName: String, headLines: List<String>): String {
        val base = fileName.substringBeforeLast('.').trim()
        for (regex in FILENAME_AUTHOR_PATTERNS) {
            val m = regex.find(base)
            val raw = m?.groupValues?.getOrNull(1)?.let { sanitizeAuthorName(it) }.orEmpty()
            if (raw.isNotEmpty()) return raw
        }
        for (line in headLines.take(25)) {
            if (line.length > 60) continue
            val m = HEAD_AUTHOR_PATTERN.find(line) ?: continue
            val raw = sanitizeAuthorName(m.groupValues[1])
            if (raw.isNotEmpty()) return raw
        }
        return ""
    }

    private fun sanitizeAuthorName(raw: String): String {
        var s = raw.trim()
            .replace(Regex("""[（(【\[][^）)】\]]*[）)】\]]"""), "")
            .trim()
            .trimEnd('著', '文', '作', '.', '。', ',', '，', ';', '；', '/', '|', '-', '_')
            .trim()
        if (s.length > 24 || s.isBlank()) return ""
        if (s.contains("http", ignoreCase = true) || s.contains("www.", ignoreCase = true)) return ""
        return s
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
     * 解析 EPUB 压缩包，按 container.xml -> OPF spine 顺序提取章节正文并按段落输出。
     */
    fun extractEpub(
        inputStream: InputStream,
        onParagraph: (String) -> Unit
    ): Long {
        return extractEpubWithMetadata(inputStream, onParagraph).first
    }

    private fun extractEpubWithMetadata(
        inputStream: InputStream,
        onParagraph: ((String) -> Unit)?
    ): Pair<Long, BookMetadata> {
        val textEntries = LinkedHashMap<String, ByteArray>()
        val imageEntries = LinkedHashMap<String, ByteArray>()
        val maxImageBytes = 8L * 1024 * 1024
        val maxTotalImagesBytes = 16L * 1024 * 1024
        var collectedImageBytes = 0L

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
                    val isImageAsset = lower.endsWith(".jpg") ||
                        lower.endsWith(".jpeg") ||
                        lower.endsWith(".png") ||
                        lower.endsWith(".webp")
                    if (isTextAsset && entry.size <= 25L * 1024 * 1024) {
                        textEntries[normName] = readAllBytes(zis)
                    } else if (isImageAsset && entry.size <= maxImageBytes && collectedImageBytes < maxTotalImagesBytes) {
                        val isLikelyCover = lower.contains("cover") || lower.contains("title") || imageEntries.size < 6
                        if (isLikelyCover) {
                            val bytes = readAllBytesLimited(zis, maxImageBytes.toInt())
                            if (bytes != null && bytes.isNotEmpty()) {
                                imageEntries[normName] = bytes
                                collectedImageBytes += bytes.size
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val opfInfo = parseEpubOpfInfo(textEntries)
        val orderedChapterKeys = resolveEpubSpineOrder(textEntries)
        var totalChars = 0L
        if (onParagraph != null) {
            for (key in orderedChapterKeys) {
                val bytes = textEntries[key] ?: continue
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
        }

        val coverBytes = resolveEpubCoverBytes(opfInfo, textEntries, imageEntries)
        val metadata = BookMetadata(
            title = opfInfo.title,
            author = sanitizeAuthorName(opfInfo.author),
            coverBytes = coverBytes,
            spineChapterCount = orderedChapterKeys.size
        )
        return totalChars to metadata
    }

    private data class EpubOpfInfo(
        val opfDir: String = "",
        val title: String = "",
        val author: String = "",
        val coverImagePath: String? = null,
        val coverHtmlPath: String? = null
    )

    private fun parseEpubOpfInfo(entries: Map<String, ByteArray>): EpubOpfInfo {
        val containerXml = entries["META-INF/container.xml"]?.toString(StandardCharsets.UTF_8)
        var opfPath: String? = null
        if (containerXml != null) {
            val m = Regex("""full-path\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(containerXml)
            opfPath = m?.groupValues?.getOrNull(1)?.replace('\\', '/')?.trimStart('/')
        }
        if (opfPath == null || !entries.containsKey(opfPath)) {
            opfPath = entries.keys.firstOrNull { it.lowercase().endsWith(".opf") }
        }
        if (opfPath == null || !entries.containsKey(opfPath)) return EpubOpfInfo()

        val opfText = entries.getValue(opfPath).toString(StandardCharsets.UTF_8)
        val opfDir = opfPath.substringBeforeLast('/', "")

        val title = Regex("""<dc:title\b[^>]*>([\s\S]*?)</dc:title>""", RegexOption.IGNORE_CASE)
            .find(opfText)?.groupValues?.getOrNull(1)?.let { htmlToPlainText(it).trim() }.orEmpty()
        val author = Regex("""<dc:creator\b[^>]*>([\s\S]*?)</dc:creator>""", RegexOption.IGNORE_CASE)
            .find(opfText)?.groupValues?.getOrNull(1)?.let { htmlToPlainText(it).trim() }.orEmpty()

        val idToHref = HashMap<String, String>()
        val idToMediaType = HashMap<String, String>()
        var epub3CoverPath: String? = null
        var fallbackIdCoverPath: String? = null

        val itemRegex = Regex("""<item\b([^>]+)/?>""", RegexOption.IGNORE_CASE)
        val idRegex = Regex("""\bid\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val hrefRegex = Regex("""\bhref\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val mediaTypeRegex = Regex("""\bmedia-type\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val propertiesRegex = Regex("""\bproperties\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        for (match in itemRegex.findAll(opfText)) {
            val attrs = match.groupValues[1]
            val id = idRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
            val href = hrefRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
            val mediaType = mediaTypeRegex.find(attrs)?.groupValues?.getOrNull(1).orEmpty()
            val props = propertiesRegex.find(attrs)?.groupValues?.getOrNull(1).orEmpty()
            val resolved = resolvePath(opfDir, href)
            idToHref[id] = resolved
            idToMediaType[id] = mediaType
            if (props.split(Regex("\\s+")).any { it.equals("cover-image", ignoreCase = true) }) {
                epub3CoverPath = resolved
            }
            if (fallbackIdCoverPath == null &&
                mediaType.startsWith("image/", ignoreCase = true) &&
                (id.contains("cover", ignoreCase = true) || resolved.substringAfterLast('/').contains("cover", ignoreCase = true))
            ) {
                fallbackIdCoverPath = resolved
            }
        }

        // EPUB 2: <meta name="cover" content="coverId" />
        var epub2CoverPath: String? = null
        val metaRegex = Regex("""<meta\b([^>]+)/?>""", RegexOption.IGNORE_CASE)
        val nameRegex = Regex("""\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val contentRegex = Regex("""\bcontent\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (match in metaRegex.findAll(opfText)) {
            val attrs = match.groupValues[1]
            val name = nameRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
            if (name.equals("cover", ignoreCase = true)) {
                val contentId = contentRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
                val mapped = idToHref[contentId]
                if (mapped != null) {
                    epub2CoverPath = mapped
                    break
                }
            }
        }

        // Guide reference type="cover"
        var coverHtmlPath: String? = null
        val refRegex = Regex("""<reference\b([^>]+)/?>""", RegexOption.IGNORE_CASE)
        val typeRegex = Regex("""\btype\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (match in refRegex.findAll(opfText)) {
            val attrs = match.groupValues[1]
            val type = typeRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
            if (type.equals("cover", ignoreCase = true)) {
                val href = hrefRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
                coverHtmlPath = resolvePath(opfDir, href)
                break
            }
        }

        return EpubOpfInfo(
            opfDir = opfDir,
            title = title,
            author = author,
            coverImagePath = epub3CoverPath ?: epub2CoverPath ?: fallbackIdCoverPath,
            coverHtmlPath = coverHtmlPath
        )
    }

    private fun resolveEpubCoverBytes(
        opfInfo: EpubOpfInfo,
        textEntries: Map<String, ByteArray>,
        imageEntries: Map<String, ByteArray>
    ): ByteArray? {
        if (imageEntries.isEmpty()) return null
        fun findImage(path: String?): ByteArray? {
            if (path.isNullOrBlank()) return null
            imageEntries[path]?.let { return it }
            val lower = path.lowercase()
            return imageEntries.entries.firstOrNull { it.key.lowercase() == lower }?.value
        }

        findImage(opfInfo.coverImagePath)?.let { return it }

        // 回退：解析 cover.xhtml 中的 <img> 或 SVG <image>
        val htmlKey = opfInfo.coverHtmlPath
        if (htmlKey != null && textEntries.containsKey(htmlKey)) {
            val html = textEntries.getValue(htmlKey).toString(StandardCharsets.UTF_8)
            val htmlDir = htmlKey.substringBeforeLast('/', "")
            val srcMatch = Regex("""(?:src|xlink:href|href)\s*=\s*["']([^"']+\.(?:jpg|jpeg|png|webp))["']""", RegexOption.IGNORE_CASE)
                .find(html)
            val imgRel = srcMatch?.groupValues?.getOrNull(1)
            if (imgRel != null) {
                findImage(resolvePath(htmlDir, imgRel))?.let { return it }
            }
        }

        // 最后回退：文件名包含 cover 的图片
        return imageEntries.entries
            .firstOrNull { it.key.substringAfterLast('/').contains("cover", ignoreCase = true) }
            ?.value
    }

    private fun readAllBytesLimited(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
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
