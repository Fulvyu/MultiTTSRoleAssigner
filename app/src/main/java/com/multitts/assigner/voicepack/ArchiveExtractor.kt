package com.multitts.assigner.voicepack

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * 统一语音包归档预扫描与安全解压工具：
 *   1. 支持 .zip / .tar.bz2 / .tbz2 / .tar.gz / .tgz / .tar / 单文件 / 本地目录；
 *   2. 对 .zip 优先走 ZipFile 中央目录零解压预扫描，可在 10ms 内识别出 GB 级商业闭源离线包并拦截；
 *   3. 严格防 Zip-Slip 路径穿越，并兼容中文 GBK 文件名压缩包。
 */
object ArchiveExtractor {

    enum class ArchiveKind {
        ZIP,
        TAR_BZ2,
        TAR_GZ,
        TAR,
        SINGLE_FILE
    }

    fun detectArchiveKind(fileName: String): ArchiveKind {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".zip") -> ArchiveKind.ZIP
            lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz") -> ArchiveKind.TAR_BZ2
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveKind.TAR_GZ
            lower.endsWith(".tar") -> ArchiveKind.TAR
            else -> ArchiveKind.SINGLE_FILE
        }
    }

    /** 毫秒级预扫描本地压缩包内的条目路径列表（对 .zip 不解压数据直接读中央目录） */
    fun quickListEntriesFromFile(file: File): List<String> {
        return when (detectArchiveKind(file.name)) {
            ArchiveKind.ZIP -> listZipEntries(file)
            ArchiveKind.TAR_BZ2, ArchiveKind.TAR_GZ, ArchiveKind.TAR -> {
                // Tar 格式无中央目录，返回空表由后续流式安全提取处理（开源 tar 包通常不会是商业闭源包）
                emptyList()
            }
            ArchiveKind.SINGLE_FILE -> listOf(file.name)
        }
    }

    private fun listZipEntries(file: File): List<String> {
        return runCatching {
            readZipEntryNames(file, StandardCharsets.UTF_8)
        }.recoverCatching {
            readZipEntryNames(file, Charset.forName("GBK"))
        }.getOrDefault(emptyList())
    }

    private fun readZipEntryNames(file: File, charset: Charset): List<String> {
        val out = ArrayList<String>(128)
        ZipFile(file, charset).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (!e.isDirectory) {
                    out.add(e.name.replace('\\', '/'))
                }
            }
        }
        return out
    }

    /** 将本地文件安全解压/复制到 targetDir，返回解压后的根目录（自动剥离无意义单层顶层目录） */
    fun extractFileToDir(sourceFile: File, targetDir: File): File {
        targetDir.mkdirs()
        when (detectArchiveKind(sourceFile.name)) {
            ArchiveKind.ZIP -> extractZipFile(sourceFile, targetDir)
            ArchiveKind.TAR_BZ2 -> FileInputStream(sourceFile).use { fis ->
                BZip2CompressorInputStream(BufferedInputStream(fis)).use { bz2 ->
                    extractTarStream(bz2, targetDir)
                }
            }
            ArchiveKind.TAR_GZ -> FileInputStream(sourceFile).use { fis ->
                GzipCompressorInputStream(BufferedInputStream(fis)).use { gz ->
                    extractTarStream(gz, targetDir)
                }
            }
            ArchiveKind.TAR -> FileInputStream(sourceFile).use { fis ->
                extractTarStream(BufferedInputStream(fis), targetDir)
            }
            ArchiveKind.SINGLE_FILE -> {
                val dst = File(targetDir, sanitizeFileName(sourceFile.name))
                sourceFile.inputStream().use { input ->
                    FileOutputStream(dst).use { out -> input.copyTo(out, 64 * 1024) }
                }
            }
        }
        return resolveEffectiveRoot(targetDir)
    }

    /** 将任意 InputStream（如 Android SAF Uri）安全解压/写入 targetDir */
    fun extractStreamToDir(
        fileName: String,
        inputStream: InputStream,
        targetDir: File,
        onEntryName: ((String) -> Unit)? = null
    ): File {
        targetDir.mkdirs()
        when (detectArchiveKind(fileName)) {
            ArchiveKind.ZIP -> extractZipStream(inputStream, targetDir, onEntryName)
            ArchiveKind.TAR_BZ2 -> BZip2CompressorInputStream(BufferedInputStream(inputStream)).use { bz2 ->
                extractTarStream(bz2, targetDir, onEntryName)
            }
            ArchiveKind.TAR_GZ -> GzipCompressorInputStream(BufferedInputStream(inputStream)).use { gz ->
                extractTarStream(gz, targetDir, onEntryName)
            }
            ArchiveKind.TAR -> extractTarStream(BufferedInputStream(inputStream), targetDir, onEntryName)
            ArchiveKind.SINGLE_FILE -> {
                onEntryName?.invoke(fileName)
                val dst = File(targetDir, sanitizeFileName(fileName))
                FileOutputStream(dst).use { out -> inputStream.copyTo(out, 64 * 1024) }
            }
        }
        return resolveEffectiveRoot(targetDir)
    }

    /** 将本地源目录递归安全复制到 targetDir */
    fun copyDirectoryToDir(sourceDir: File, targetDir: File): File {
        targetDir.mkdirs()
        val canonicalSrc = sourceDir.canonicalFile
        canonicalSrc.walkTopDown().forEach { src ->
            val rel = src.relativeTo(canonicalSrc).path
            if (rel.isEmpty()) return@forEach
            val dst = resolveSafeEntryFile(targetDir, rel) ?: return@forEach
            if (src.isDirectory) {
                dst.mkdirs()
            } else {
                dst.parentFile?.mkdirs()
                src.inputStream().use { inp ->
                    FileOutputStream(dst).use { out -> inp.copyTo(out, 64 * 1024) }
                }
            }
        }
        return resolveEffectiveRoot(targetDir)
    }

    private fun extractZipFile(zipFile: File, targetDir: File) {
        val ok = runCatching {
            extractZipFileWithCharset(zipFile, targetDir, StandardCharsets.UTF_8)
        }.isSuccess
        if (!ok) {
            extractZipFileWithCharset(zipFile, targetDir, Charset.forName("GBK"))
        }
    }

    private fun extractZipFileWithCharset(zipFile: File, targetDir: File, charset: Charset) {
        ZipFile(zipFile, charset).use { zf ->
            val entries = zf.entries()
            val buf = ByteArray(64 * 1024)
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name.replace('\\', '/')
                if (shouldSkipEntry(name)) continue
                val dst = resolveSafeEntryFile(targetDir, name) ?: continue
                if (entry.isDirectory) {
                    dst.mkdirs()
                } else {
                    dst.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { inp ->
                        FileOutputStream(dst).use { out ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun extractZipStream(
        inputStream: InputStream,
        targetDir: File,
        onEntryName: ((String) -> Unit)? = null
    ) {
        val buf = ByteArray(64 * 1024)
        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/')
                onEntryName?.invoke(name)
                if (!shouldSkipEntry(name)) {
                    val dst = resolveSafeEntryFile(targetDir, name)
                    if (dst != null) {
                        if (entry.isDirectory) {
                            dst.mkdirs()
                        } else {
                            dst.parentFile?.mkdirs()
                            FileOutputStream(dst).use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun extractTarStream(
        inputStream: InputStream,
        targetDir: File,
        onEntryName: ((String) -> Unit)? = null
    ) {
        val buf = ByteArray(64 * 1024)
        TarArchiveInputStream(inputStream).use { tis ->
            var entry = tis.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/')
                onEntryName?.invoke(name)
                if (!shouldSkipEntry(name)) {
                    val dst = resolveSafeEntryFile(targetDir, name)
                    if (dst != null) {
                        if (entry.isDirectory) {
                            dst.mkdirs()
                        } else if (entry.isFile) {
                            dst.parentFile?.mkdirs()
                            FileOutputStream(dst).use { out ->
                                while (true) {
                                    val n = tis.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
                entry = tis.nextEntry
            }
        }
    }

    /** 若解压目录下只有一个非隐藏子文件夹且没有平级文件，返回该子文件夹以便模型/配置探测 */
    fun resolveEffectiveRoot(dir: File): File {
        var cur = dir
        repeat(3) {
            val children = cur.listFiles()?.filter { !it.name.startsWith(".") && it.name != "__MACOSX" } ?: return cur
            if (children.size == 1 && children[0].isDirectory) {
                cur = children[0]
            } else {
                return cur
            }
        }
        return cur
    }

    private fun shouldSkipEntry(entryName: String): Boolean {
        val trimmed = entryName.trim()
        if (trimmed.isEmpty()) return true
        val parts = trimmed.split('/')
        return parts.any { it == "__MACOSX" || it == ".DS_Store" || it.startsWith("._") }
    }

    private fun resolveSafeEntryFile(targetDir: File, entryName: String): File? {
        val clean = entryName.replace('\\', '/').trimStart('/')
        if (clean.isEmpty() || clean.contains("..")) return null
        val targetCanonical = targetDir.canonicalPath
        val out = File(targetDir, clean)
        val outCanonical = runCatching { out.canonicalPath }.getOrNull() ?: return null
        if (outCanonical != targetCanonical && !outCanonical.startsWith(targetCanonical + File.separator)) {
            return null
        }
        return out
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.replace('\\', '/').substringAfterLast('/').ifBlank { "imported_pack.bin" }
    }
}
