package com.multitts.assigner.engine

import android.content.Context
import android.net.Uri
import android.os.Build
import com.multitts.assigner.data.model.LegadoBookInfo
import com.multitts.assigner.data.model.LegadoChapterInfo
import com.multitts.assigner.data.model.LegadoConnectionMode
import com.multitts.assigner.data.model.LegadoRangeMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class LegadoConfig(
    val mode: LegadoConnectionMode = LegadoConnectionMode.PROVIDER,
    val customPackage: String = "",
    val httpBaseUrl: String = "http://127.0.0.1:1122"
)

data class LegadoBookshelfResponse(
    val channelLabel: String,
    val books: List<LegadoBookInfo>,
    val resolvedAuthority: String? = null
)

/**
 * Legado 阅读（MD3 / 原版变体）双通道联动客户端：
 *   1. PROVIDER 模式：通过 Android ReaderProvider 免配置直连本机阅读书架、目录与净化正文；
 *   2. HTTP 模式：兼容阅读开启 Web 服务后的局域网/本机 HTTP REST 接口（默认 1122 端口）。
 */
object LegadoClient {

    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    private data class ProviderCandidate(
        val authority: String,
        val displayLabel: String
    )

    private val defaultProviders = listOf(
        ProviderCandidate("io.legato.kazusa.readerProvider", "阅读 MD3"),
        ProviderCandidate("io.legato.kazusa.debug.readerProvider", "阅读 MD3 (Debug)"),
        ProviderCandidate("io.legado.app.release.readerProvider", "阅读 Legado"),
        ProviderCandidate("io.legado.app.readerProvider", "阅读 Legado"),
        ProviderCandidate("io.legado.app.beta.readerProvider", "阅读 Legado Beta")
    )

    private val imgTagRegex = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)

    fun fetchBookshelf(context: Context, config: LegadoConfig): Result<LegadoBookshelfResponse> {
        return when (config.mode) {
            LegadoConnectionMode.PROVIDER -> fetchBookshelfViaProvider(context, config.customPackage)
            LegadoConnectionMode.HTTP -> fetchBookshelfViaHttp(config.httpBaseUrl)
        }
    }

    fun fetchChapterList(
        context: Context,
        config: LegadoConfig,
        bookUrl: String,
        resolvedAuthority: String?
    ): Result<List<LegadoChapterInfo>> {
        return when (config.mode) {
            LegadoConnectionMode.PROVIDER -> {
                val auth = resolvedAuthority ?: resolveActiveAuthority(context, config.customPackage)
                    ?: return Result.failure(IllegalStateException("未连接到阅读软件，请确认阅读已安装或改用 HTTP 模式"))
                val uri = Uri.parse("content://$auth/book/chapter/query")
                    .buildUpon()
                    .appendQueryParameter("url", bookUrl)
                    .build()
                queryProviderJson(context, uri).fold(
                    onSuccess = { parseChapterListJson(it) },
                    onFailure = { Result.failure(it) }
                )
            }
            LegadoConnectionMode.HTTP -> {
                val url = buildHttpUrl(config.httpBaseUrl, "getChapterList", mapOf("url" to bookUrl))
                    ?: return Result.failure(IllegalArgumentException("无效的 HTTP 服务地址：${config.httpBaseUrl}"))
                executeHttpGet(url).fold(
                    onSuccess = { parseChapterListJson(it) },
                    onFailure = { Result.failure(it) }
                )
            }
        }
    }

    fun fetchChapterContent(
        context: Context,
        config: LegadoConfig,
        bookUrl: String,
        chapterIndex: Int,
        resolvedAuthority: String?
    ): Result<String> {
        return when (config.mode) {
            LegadoConnectionMode.PROVIDER -> {
                val auth = resolvedAuthority ?: resolveActiveAuthority(context, config.customPackage)
                    ?: return Result.failure(IllegalStateException("未连接到阅读软件"))
                val uri = Uri.parse("content://$auth/book/content/query")
                    .buildUpon()
                    .appendQueryParameter("url", bookUrl)
                    .appendQueryParameter("index", chapterIndex.toString())
                    .build()
                queryProviderJson(context, uri).fold(
                    onSuccess = { parseBookContentJson(it) },
                    onFailure = { Result.failure(it) }
                )
            }
            LegadoConnectionMode.HTTP -> {
                val url = buildHttpUrl(
                    config.httpBaseUrl,
                    "getBookContent",
                    mapOf("url" to bookUrl, "index" to chapterIndex.toString())
                ) ?: return Result.failure(IllegalArgumentException("无效的 HTTP 服务地址"))
                executeHttpGet(url).fold(
                    onSuccess = { parseBookContentJson(it) },
                    onFailure = { Result.failure(it) }
                )
            }
        }
    }

    /**
     * 按用户所选范围预设计算目标章节 0-based 闭区间。
     */
    fun resolveChapterRange(
        mode: LegadoRangeMode,
        totalChapters: Int,
        durChapterIndex: Int,
        lastScannedIndex: Int,
        customStartOneBased: Int = 1,
        customEndOneBased: Int = totalChapters
    ): IntRange {
        if (totalChapters <= 0) return IntRange.EMPTY
        val maxIdx = totalChapters - 1
        val safeDur = durChapterIndex.coerceIn(0, maxIdx)

        return when (mode) {
            LegadoRangeMode.INCREMENTAL -> {
                if (lastScannedIndex >= maxIdx) {
                    IntRange.EMPTY
                } else {
                    val start = if (lastScannedIndex >= 0) {
                        (lastScannedIndex + 1).coerceIn(0, maxIdx)
                    } else {
                        (safeDur - 20).coerceIn(0, maxIdx)
                    }
                    val end = maxOf(start, minOf(maxIdx, maxOf(safeDur + 50, start + 49)))
                    start..end
                }
            }
            LegadoRangeMode.AROUND_CURRENT -> {
                val start = (safeDur - 20).coerceIn(0, maxIdx)
                val end = (safeDur + 50).coerceIn(start, maxIdx)
                start..end
            }
            LegadoRangeMode.READ_SO_FAR -> 0..safeDur
            LegadoRangeMode.CUSTOM -> {
                val s = (customStartOneBased - 1).coerceIn(0, maxIdx)
                val e = (customEndOneBased - 1).coerceIn(0, maxIdx)
                if (s <= e) s..e else e..s
            }
            LegadoRangeMode.FULL_BOOK -> 0..maxIdx
        }
    }

    /**
     * 将 Legado 返回的单章正文拆分为适配 NER 扫描器的纯净自然段列表。
     */
    fun splitContentToParagraphs(rawContent: String): List<String> {
        if (rawContent.isBlank()) return emptyList()
        return rawContent.lineSequence()
            .map { line ->
                line.replace(imgTagRegex, "")
                    .trim { ch -> ch.isWhitespace() || ch == '\u3000' || ch == '\uFEFF' }
            }
            .filter { it.isNotEmpty() }
            .toList()
    }

    internal fun parseBookshelfJson(rawJson: String): Result<List<LegadoBookInfo>> {
        return runCatching {
            val root = parseReturnDataEnvelope(rawJson)
            if (!root.isSuccess) {
                if (root.errorMsg.contains("还没有添加") || root.errorMsg.contains("无数据")) {
                    return@runCatching emptyList()
                }
                throw IllegalStateException(root.errorMsg.ifBlank { "获取阅读书架失败" })
            }
            val arr = root.data as? JsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val bookUrl = obj.str("bookUrl")
                val name = obj.str("name")
                if (bookUrl.isBlank() || name.isBlank()) return@mapNotNull null
                LegadoBookInfo(
                    bookUrl = bookUrl,
                    name = name,
                    author = obj.str("author"),
                    origin = obj.str("origin"),
                    originName = obj.str("originName"),
                    totalChapterNum = obj.intVal("totalChapterNum"),
                    durChapterIndex = obj.intVal("durChapterIndex"),
                    durChapterTitle = obj.str("durChapterTitle"),
                    durChapterTime = obj.longVal("durChapterTime"),
                    latestChapterTitle = obj.str("latestChapterTitle"),
                    type = obj.intVal("type"),
                    coverUrl = obj.str("coverUrl"),
                    customCoverUrl = obj.str("customCoverUrl")
                )
            }.sortedByDescending { it.durChapterTime }
        }
    }

    internal fun parseChapterListJson(rawJson: String): Result<List<LegadoChapterInfo>> {
        return runCatching {
            val root = parseReturnDataEnvelope(rawJson)
            if (!root.isSuccess) {
                throw IllegalStateException(root.errorMsg.ifBlank { "获取阅读目录失败" })
            }
            val arr = root.data as? JsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                LegadoChapterInfo(
                    index = obj.intVal("index"),
                    title = obj.str("title").ifBlank { "第${obj.intVal("index") + 1}章" },
                    url = obj.str("url"),
                    isVolume = obj.boolVal("isVolume")
                )
            }.sortedBy { it.index }
        }
    }

    internal fun parseBookContentJson(rawJson: String): Result<String> {
        return runCatching {
            val root = parseReturnDataEnvelope(rawJson)
            if (!root.isSuccess) {
                throw IllegalStateException(root.errorMsg.ifBlank { "获取章节正文失败" })
            }
            val prim = root.data as? JsonPrimitive
            val text = if (prim != null && prim !is JsonNull) prim.contentOrNull.orEmpty() else ""
            if (text.isBlank()) {
                throw IllegalStateException("该章节暂无正文内容")
            }
            text
        }
    }

    private data class ReturnDataEnvelope(
        val isSuccess: Boolean,
        val errorMsg: String,
        val data: JsonElement?
    )

    private fun parseReturnDataEnvelope(rawJson: String): ReturnDataEnvelope {
        val obj = json.parseToJsonElement(rawJson) as? JsonObject
            ?: throw IllegalStateException("阅读接口返回了非 JSON 对象")
        return ReturnDataEnvelope(
            isSuccess = obj.boolVal("isSuccess", default = false),
            errorMsg = obj.str("errorMsg"),
            data = obj["data"]
        )
    }

    private fun buildCandidateList(customPackage: String): List<ProviderCandidate> {
        val list = ArrayList<ProviderCandidate>()
        val trimmed = customPackage.trim()
        if (trimmed.isNotEmpty()) {
            val auth = if (trimmed.endsWith(".readerProvider")) trimmed else "$trimmed.readerProvider"
            list.add(ProviderCandidate(auth, "自定义包名 ($trimmed)"))
        }
        for (def in defaultProviders) {
            if (list.none { it.authority == def.authority }) {
                list.add(def)
            }
        }
        return list
    }

    @Suppress("DEPRECATION")
    private fun resolveActiveAuthority(context: Context, customPackage: String): String? {
        val pm = context.packageManager
        for (cand in buildCandidateList(customPackage)) {
            val providerInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveContentProvider(cand.authority, android.content.pm.PackageManager.ComponentInfoFlags.of(0))
            } else {
                pm.resolveContentProvider(cand.authority, 0)
            }
            if (providerInfo != null) {
                return cand.authority
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun fetchBookshelfViaProvider(
        context: Context,
        customPackage: String
    ): Result<LegadoBookshelfResponse> {
        val pm = context.packageManager
        val candidates = buildCandidateList(customPackage)
        var lastError: Throwable? = null

        for (cand in candidates) {
            val providerInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveContentProvider(cand.authority, android.content.pm.PackageManager.ComponentInfoFlags.of(0))
            } else {
                pm.resolveContentProvider(cand.authority, 0)
            }
            // 对于用户显式输入的自定义包名，即使 resolveContentProvider 未匹配也尝试直查一次
            val shouldTryQuery = providerInfo != null ||
                (customPackage.isNotBlank() && cand == candidates.first())
            if (!shouldTryQuery) continue

            val uri = Uri.parse("content://${cand.authority}/books/query")
            val jsonRes = queryProviderJson(context, uri)
            if (jsonRes.isSuccess) {
                val parsed = parseBookshelfJson(jsonRes.getOrThrow())
                if (parsed.isSuccess) {
                    return Result.success(
                        LegadoBookshelfResponse(
                            channelLabel = "已直连 · ${cand.displayLabel}",
                            books = parsed.getOrThrow(),
                            resolvedAuthority = cand.authority
                        )
                    )
                } else {
                    lastError = parsed.exceptionOrNull()
                }
            } else {
                lastError = jsonRes.exceptionOrNull()
            }
        }

        val hint = if (lastError != null) {
            "直连阅读接口异常：${lastError.message}；你也可在右上角「连接」切到 HTTP Web 服务模式"
        } else {
            "未检测到本机安装的 Legado 阅读软件（已探测 io.legato.kazusa 及原版变体）。若你使用的是魔改包名，请点击右上角「连接」填写包名或改用 HTTP Web 服务。"
        }
        return Result.failure(IllegalStateException(hint))
    }

    private fun fetchBookshelfViaHttp(baseUrl: String): Result<LegadoBookshelfResponse> {
        val url = buildHttpUrl(baseUrl, "getBookshelf", emptyMap())
            ?: return Result.failure(IllegalArgumentException("无效的 HTTP 服务地址：$baseUrl"))
        return executeHttpGet(url).fold(
            onSuccess = { body ->
                parseBookshelfJson(body).map { books ->
                    LegadoBookshelfResponse(
                        channelLabel = "HTTP · ${baseUrl.removePrefix("http://").removePrefix("https://")}",
                        books = books,
                        resolvedAuthority = null
                    )
                }
            },
            onFailure = { err ->
                Result.failure(
                    IllegalStateException("无法连接阅读 Web 服务 ($baseUrl)：${err.message ?: "请先在阅读软件中开启 Web 服务"}")
                )
            }
        )
    }

    private fun queryProviderJson(context: Context, uri: Uri): Result<String> {
        return runCatching {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
                ?: throw IllegalStateException("目标阅读软件未响应或未导出 ReaderProvider")
            cursor.use { c ->
                if (!c.moveToFirst()) {
                    throw IllegalStateException("阅读接口返回了空游标")
                }
                c.getString(0) ?: throw IllegalStateException("阅读接口返回空结果")
            }
        }
    }

    private fun buildHttpUrl(baseUrl: String, endpoint: String, params: Map<String, String>): String? {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) return null
        val parsed = "$cleanBase/$endpoint".toHttpUrlOrNull() ?: return null
        val builder = parsed.newBuilder()
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun executeHttpGet(url: String): Result<String> {
        return runCatching {
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}")
                }
                resp.body?.string() ?: throw IllegalStateException("响应体为空")
            }
        }
    }

    private fun JsonObject.str(key: String, default: String = ""): String {
        val el = this[key] ?: return default
        return if (el is JsonPrimitive && el !is JsonNull) el.contentOrNull ?: default else default
    }

    private fun JsonObject.intVal(key: String, default: Int = 0): Int {
        val el = this[key] ?: return default
        return if (el is JsonPrimitive && el !is JsonNull) {
            el.intOrNull ?: el.doubleOrNull?.toInt() ?: default
        } else {
            default
        }
    }

    private fun JsonObject.longVal(key: String, default: Long = 0L): Long {
        val el = this[key] ?: return default
        return if (el is JsonPrimitive && el !is JsonNull) {
            el.longOrNull ?: el.doubleOrNull?.toLong() ?: default
        } else {
            default
        }
    }

    private fun JsonObject.boolVal(key: String, default: Boolean = false): Boolean {
        val el = this[key] ?: return default
        return if (el is JsonPrimitive && el !is JsonNull) {
            el.booleanOrNull ?: default
        } else {
            default
        }
    }
}
