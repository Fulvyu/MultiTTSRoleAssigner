package com.multitts.assigner.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 书籍封面管理与异步缓存引擎：
 * - 统一处理本地自选/EPUB 提取封面（filesDir/book_covers）与阅读远程封面下载缓存（cacheDir/book_cover_cache）；
 * - 兼容 Legado 封面地址中的 `,{headers:...}` 扩展后缀、本地文件路径与 content:// Uri；
 * - 提供内存 LruCache 与安全下采样解码，避免封面列表滚动时的 OOM 与重复请求。
 */
object BookCoverStore {

    private const val MAX_COVER_EDGE_PX = 600
    private const val MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val memoryCache: LruCache<String, Bitmap> by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val cacheKb = (maxKb / 16).coerceIn(4 * 1024, 24 * 1024)
        object : LruCache<String, Bitmap>(cacheKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    data class ParsedCoverUrl(
        val cleanUrl: String,
        val headers: Map<String, String> = emptyMap()
    )

    /**
     * 解析可能附带 Legado URL 选项的封面链接（如 `https://host/a.jpg,{"headers":{"Referer":"..."}}`）。
     */
    fun parseLegadoCoverUrl(rawUrl: String): ParsedCoverUrl {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ParsedCoverUrl("")
        val commaBraceIdx = trimmed.indexOf(",{")
        if (commaBraceIdx <= 0) return ParsedCoverUrl(trimmed)

        val clean = trimmed.substring(0, commaBraceIdx).trim()
        val metaRaw = trimmed.substring(commaBraceIdx + 1).trim()
        val headers = LinkedHashMap<String, String>()
        runCatching {
            val obj = json.parseToJsonElement(metaRaw) as? JsonObject ?: return@runCatching
            val headersEl = obj["headers"]
            when (headersEl) {
                is JsonObject -> {
                    headersEl.forEach { (k, v) ->
                        val text = (v as? JsonPrimitive)?.contentOrNull
                        if (!text.isNullOrBlank()) headers[k] = text
                    }
                }
                is JsonPrimitive -> {
                    val innerStr = headersEl.contentOrNull
                    if (!innerStr.isNullOrBlank()) {
                        val innerObj = json.parseToJsonElement(innerStr) as? JsonObject
                        innerObj?.forEach { (k, v) ->
                            val text = (v as? JsonPrimitive)?.contentOrNull
                            if (!text.isNullOrBlank()) headers[k] = text
                        }
                    }
                }
                else -> Unit
            }
        }
        return ParsedCoverUrl(cleanUrl = clean, headers = headers)
    }

    private fun localCoversDir(context: Context): File =
        File(context.filesDir, "book_covers").apply { mkdirs() }

    private fun remoteCacheDir(context: Context): File =
        File(context.cacheDir, "book_cover_cache").apply { mkdirs() }

    /**
     * 将封面图片字节下采样压缩后存入应用私有目录，并清理该书旧封面文件。
     */
    fun saveBookCoverBytes(
        context: Context,
        bookId: Long,
        rawBytes: ByteArray
    ): String? {
        if (rawBytes.isEmpty()) return null
        val bitmap = decodeSampledBitmap(rawBytes, MAX_COVER_EDGE_PX) ?: return null
        val dir = localCoversDir(context)
        // 清理该书此前保存的旧封面，避免残留占用空间
        dir.listFiles()?.forEach { old ->
            if (old.name.startsWith("book_${bookId}_")) {
                memoryCache.remove("local:${old.absolutePath}")
                old.delete()
            }
        }
        val outFile = File(dir, "book_${bookId}_${System.currentTimeMillis()}.jpg")
        return runCatching {
            FileOutputStream(outFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, fos)
            }
            memoryCache.put("local:${outFile.absolutePath}", bitmap)
            outFile.absolutePath
        }.getOrNull()
    }

    /**
     * 从相册或系统文件选择器返回的 Uri 导入封面图并持久化到应用私有目录。
     */
    suspend fun importBookCoverFromUri(
        context: Context,
        bookId: Long,
        uri: Uri
    ): String? = withContext(Dispatchers.IO) {
        val raw = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_DOWNLOAD_BYTES * 2) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrNull() ?: return@withContext null
        saveBookCoverBytes(context, bookId, raw)
    }

    /**
     * 删除指定路径的本地封面文件并清理内存缓存。
     */
    fun deleteLocalCover(localCoverPath: String) {
        val path = localCoverPath.trim()
        if (path.isEmpty()) return
        memoryCache.remove("local:$path")
        runCatching { File(path).delete() }
    }

    /**
     * 按优先级加载书籍封面 Bitmap：本地自定义/内嵌封面 > 远程/阅读封面缓存 > 下载并缓存。
     */
    suspend fun loadCoverBitmap(
        context: Context,
        localCoverPath: String,
        coverUrl: String
    ): Bitmap? = withContext(Dispatchers.IO) {
        val cleanLocal = localCoverPath.trim()
        if (cleanLocal.isNotEmpty()) {
            val cacheKey = "local:$cleanLocal"
            memoryCache.get(cacheKey)?.let { return@withContext it }
            val file = File(cleanLocal)
            if (file.exists() && file.isFile) {
                val bmp = decodeSampledBitmap(file, MAX_COVER_EDGE_PX)
                if (bmp != null) {
                    memoryCache.put(cacheKey, bmp)
                    return@withContext bmp
                }
            }
        }

        val parsed = parseLegadoCoverUrl(coverUrl)
        val url = parsed.cleanUrl
        if (url.isEmpty()) return@withContext null

        val urlKey = "url:$url"
        memoryCache.get(urlKey)?.let { return@withContext it }

        val bmp: Bitmap? = when {
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> {
                loadOrFetchRemoteCover(context, parsed)
            }
            url.startsWith("content://", ignoreCase = true) -> {
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(url))?.use { inp ->
                        decodeSampledBitmap(inp.readBytes(), MAX_COVER_EDGE_PX)
                    }
                }.getOrNull()
            }
            url.startsWith("file://", ignoreCase = true) -> {
                val path = Uri.parse(url).path
                if (!path.isNullOrBlank()) decodeSampledBitmap(File(path), MAX_COVER_EDGE_PX) else null
            }
            url.startsWith("/") -> {
                decodeSampledBitmap(File(url), MAX_COVER_EDGE_PX)
            }
            else -> null
        }

        if (bmp != null) {
            memoryCache.put(urlKey, bmp)
        }
        bmp
    }

    private fun loadOrFetchRemoteCover(context: Context, parsed: ParsedCoverUrl): Bitmap? {
        val cacheFile = File(remoteCacheDir(context), "${sha256Hex(parsed.cleanUrl)}.img")
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            decodeSampledBitmap(cacheFile, MAX_COVER_EDGE_PX)?.let { return it }
            cacheFile.delete()
        }

        return runCatching {
            val builder = Request.Builder()
                .url(parsed.cleanUrl)
                .header(
                    "User-Agent",
                    parsed.headers["User-Agent"]
                        ?: parsed.headers["user-agent"]
                        ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
                )
            parsed.headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true)) {
                    builder.header(k, v)
                }
            }
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > MAX_DOWNLOAD_BYTES) return@use null
                val bmp = decodeSampledBitmap(bytes, MAX_COVER_EDGE_PX) ?: return@use null
                runCatching { cacheFile.writeBytes(bytes) }
                bmp
            }
        }.getOrNull()
    }

    private fun decodeSampledBitmap(file: File, maxEdge: Int): Bitmap? {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
    }

    private fun decodeSampledBitmap(bytes: ByteArray, maxEdge: Int): Bitmap? {
        if (bytes.isEmpty()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()
    }

    private fun computeInSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (w / 2 >= maxEdge && h / 2 >= maxEdge) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { b -> "%02x".format(b) }
    }
}
