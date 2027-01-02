package com.multitts.assigner.proxy.bridge

import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.compat.ProxySettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * 轻量零依赖本地 HTTP TTS 服务端（完全适配 HapeLee/legado-with-MD3 v3.26.34）：
 *   - GET/POST /tts : 接收 speakText / speakSpeed / scale / bookName，执行智能归属并直控 MultiTTS 拼接音频；
 *   - GET /legado/http-tts.json : 输出符合 legado-with-MD3 规范的 HTTP TTS 配置 JSON（单线程串行合成保证语序）；
 *   - GET /health : 探活接口。
 */
class LegadoHttpTtsServer(
    private val coordinator: AttributionCoordinator,
    private val downstream: MultiTtsDownstreamClient,
    private val diagnostics: ProxyDiagnosticsTracker = ProxyDiagnosticsTracker(),
    private val audioPreloader: ChapterAudioPreloader? = null,
    private val onLiveTtsActivity: (() -> Unit)? = null,
    private val settingsProvider: () -> ProxySettings
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val synthesisOrderMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var listeningPort: Int = 18775
        private set

    @Synchronized
    fun start(port: Int) {
        if (isRunning && listeningPort == port) {
            diagnostics.recordServerError(null)
            return
        }
        stop()
        val ss = ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        listeningPort = port
        isRunning = true
        diagnostics.recordServerError(null)

        acceptJob = scope.launch {
            while (isRunning && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                launch {
                    handleConnection(client)
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
    }

    private suspend fun handleConnection(socket: Socket) {
        socket.use { sock ->
            try {
                val realtimeLlmMs = settingsProvider().localLlmTimeoutMs.coerceIn(300L, 120_000L).toInt()
                sock.soTimeout = maxOf(30_000, realtimeLlmMs + 15_000)
                val input = BufferedInputStream(sock.getInputStream())
                val req = readHttpRequest(input) ?: return
                val originHeader = req.headers["origin"]
                if (!originHeader.isNullOrBlank()) {
                    writeResponse(
                        sock,
                        403,
                        "text/plain; charset=utf-8",
                        "Forbidden: cross-origin request rejected".toByteArray(StandardCharsets.UTF_8)
                    )
                    return
                }
                val pathOnly = req.target.substringBefore('?')
                val queryParams = parseFormParams(req.target.substringAfter('?', ""))

                when (pathOnly) {
                    "/health" -> {
                        val body = """{"status":"ok","port":$listeningPort}""".toByteArray(StandardCharsets.UTF_8)
                        writeResponse(sock, 200, "application/json; charset=utf-8", body)
                    }
                    "/legado/http-tts.json" -> {
                        val cfg = buildLegadoHttpTtsJson(listeningPort).toByteArray(StandardCharsets.UTF_8)
                        writeResponse(sock, 200, "application/json; charset=utf-8", cfg)
                    }
                    "/tts" -> {
                        val params = LinkedHashMap<String, String>(queryParams)
                        if (req.method.equals("POST", ignoreCase = true) && req.body.isNotEmpty()) {
                            val bodyStr = String(req.body, StandardCharsets.UTF_8)
                            val ct = req.headers["content-type"].orEmpty().lowercase()
                            if (ct.contains("application/json") || bodyStr.trimStart().startsWith("{")) {
                                runCatching {
                                    val obj = json.parseToJsonElement(bodyStr).jsonObject
                                    obj.forEach { (k, v) -> params[k] = v.jsonPrimitive.content }
                                }
                            } else {
                                params.putAll(parseFormParams(bodyStr))
                            }
                        }

                        val text = (params["text"] ?: params["speakText"]).orEmpty()
                        val rawSpeed = (params["speed"] ?: params["speakSpeed"])?.toIntOrNull()
                        val speed = normalizeIncomingSpeed(rawSpeed, params["scale"])
                        val book = (params["book"] ?: params["bookName"]).orEmpty().ifBlank { "默认小说" }
                        val resolvedBook = coordinator.bookGroupResolver?.invoke(book)?.trim()?.ifEmpty { "默认小说" } ?: book
                        val lookahead = params["nextText"]

                        diagnostics.recordIncomingRequest(
                            channel = "阅读 HTTP 代理",
                            bookName = resolvedBook,
                            textPreview = text
                        )
                        onLiveTtsActivity?.invoke()

                        val settings = settingsProvider()
                        // 0ms 快路径：若整章音频预读引擎已提前合成该段 WAV，直接秒返，零卡顿！
                        val preloadedWav = audioPreloader?.lookupCachedWav(resolvedBook, text, settings)
                        val wavBytes = if (preloadedWav != null && preloadedWav.size > 44) {
                            audioPreloader.onParagraphServed(resolvedBook, text, settings)
                            // 仅轻量更新诊断日志与状态机上下文，跳过 ONNX/LLM 推理，受互斥锁串行保护防止乱序
                            scope.launch {
                                runCatching {
                                    synthesisOrderMutex.withLock {
                                        coordinator.attributeParagraph(
                                            bookName = book,
                                            paragraph = text,
                                            settings = settings,
                                            lookaheadParagraph = lookahead,
                                            recordToLiveLog = true,
                                            skipNeuralInference = true
                                        )
                                    }
                                }
                            }
                            preloadedWav
                        } else {
                            audioPreloader?.onLiveRequestStart()
                            try {
                                synthesisOrderMutex.withLock {
                                    val detailed = coordinator.attributeParagraphDetailed(
                                        bookName = book,
                                        paragraph = text,
                                        settings = settings,
                                        lookaheadParagraph = lookahead,
                                        recordToLiveLog = true
                                    )
                                    if (detailed.skippedByFilter) {
                                        WavAudioUtils.buildSilentWav(24000, 30)
                                    } else {
                                        val wavChunks = downstream.synthesizeDecisionsWav(
                                            decisions = detailed.decisions,
                                            bookKey = resolvedBook,
                                            speed = speed,
                                            settings = settings,
                                            roleRegistry = coordinator.roleRegistry,
                                            diagnostics = diagnostics,
                                            originalParagraph = detailed.filteredParagraph
                                        )
                                        wavChunks.wavBytes
                                    }
                                }
                            } finally {
                                audioPreloader?.onLiveRequestEnd()
                                audioPreloader?.onParagraphServed(resolvedBook, text, settings)
                            }
                        }
                        writeResponse(sock, 200, "audio/wav", wavBytes)
                    }
                    else -> {
                        val msg = "Not Found: $pathOnly".toByteArray(StandardCharsets.UTF_8)
                        writeResponse(sock, 404, "text/plain; charset=utf-8", msg)
                    }
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t::class.java.simpleName
                diagnostics.recordRequestError("HTTP 请求处理异常: $msg")
                runCatching {
                    writeResponse(
                        sock,
                        500,
                        "text/plain; charset=utf-8",
                        "SmartProxy Internal Error".toByteArray(StandardCharsets.UTF_8)
                    )
                }
            }
        }
    }

    private fun readHttpRequest(input: BufferedInputStream): ParsedHttpRequest? {
        val headerBuf = ByteArrayOutputStream(1024)
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            headerBuf.write(b)
            when (state) {
                0 -> state = if (b == '\r'.code) 1 else 0
                1 -> state = if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> state = if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) {
                    val rawHeaders = headerBuf.toString(StandardCharsets.UTF_8.name())
                    val lines = rawHeaders.split("\r\n").filter { it.isNotEmpty() }
                    if (lines.isEmpty()) return null
                    val reqLine = lines[0].split(' ')
                    if (reqLine.size < 2) return null
                    val headers = HashMap<String, String>()
                    for (idx in 1 until lines.size) {
                        val colon = lines[idx].indexOf(':')
                        if (colon > 0) {
                            headers[lines[idx].substring(0, colon).trim().lowercase()] =
                                lines[idx].substring(colon + 1).trim()
                        }
                    }
                    val isChunked = headers["transfer-encoding"]
                        ?.contains("chunked", ignoreCase = true) == true
                    val body = if (isChunked) {
                        readChunkedBody(input)
                    } else {
                        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
                        readFixedBody(input, contentLength)
                    }
                    return ParsedHttpRequest(reqLine[0], reqLine[1], headers, body)
                } else {
                    state = 0
                }
            }
            if (headerBuf.size() > 65536) return null
        }
    }

    private fun readFixedBody(input: BufferedInputStream, contentLength: Int): ByteArray {
        if (contentLength <= 0) return ByteArray(0)
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(body, read, contentLength - read)
            if (n <= 0) break
            read += n
        }
        return if (read == contentLength) body else body.copyOf(read)
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream(1024)
        while (out.size() < MAX_BODY_BYTES) {
            val sizeLine = readLineCrlf(input) ?: break
            val hexPart = sizeLine.substringBefore(';').trim()
            if (hexPart.isEmpty()) continue
            val chunkSize = hexPart.toIntOrNull(16) ?: break
            if (chunkSize <= 0) {
                // 消费尾随空行/trailer
                while (true) {
                    val trailer = readLineCrlf(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            val toRead = minOf(chunkSize, MAX_BODY_BYTES - out.size())
            val buf = readFixedBody(input, toRead)
            out.write(buf)
            // 丢弃该 chunk 末尾紧跟的 CRLF
            readLineCrlf(input)
        }
        return out.toByteArray()
    }

    private fun readLineCrlf(input: BufferedInputStream): String? {
        val lineBuf = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (lineBuf.size() == 0) null else lineBuf.toString(StandardCharsets.UTF_8.name())
            }
            if (b == '\n'.code) {
                val arr = lineBuf.toByteArray()
                val len = if (arr.isNotEmpty() && arr[arr.size - 1] == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, len, StandardCharsets.UTF_8)
            }
            lineBuf.write(b)
            if (lineBuf.size() > 8192) {
                return lineBuf.toString(StandardCharsets.UTF_8.name())
            }
        }
    }

    private fun writeResponse(socket: Socket, status: Int, contentType: String, body: ByteArray) {
        val statusText = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        val out = socket.getOutputStream()
        out.write(headers)
        out.write(body)
        out.flush()
    }

    private fun parseFormParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = safeUrlDecode(pair.substring(0, eq))
                val v = safeUrlDecode(pair.substring(eq + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun safeUrlDecode(raw: String): String {
        return runCatching {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        }.recoverCatching {
            val sanitized = raw.replace(Regex("""%(?![0-9a-fA-F]{2})"""), "%25")
            URLDecoder.decode(sanitized, StandardCharsets.UTF_8.name())
        }.getOrDefault(raw)
    }

    private data class ParsedHttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    companion object {
        private const val MAX_BODY_BYTES = 2_000_000

        /**
         * 将阅读 MD3（默认 speakSpeed=10 表示 1.0x）或标准 1..100（50 表示 1.0x）语速统一归一化为内部 50=1.0x 刻度。
         */
        internal fun normalizeIncomingSpeed(rawSpeed: Int?, scaleHint: String? = null): Int {
            if (rawSpeed == null || rawSpeed <= 0) return 50
            val isLegadoScale = scaleHint.equals("legado", ignoreCase = true) ||
                (scaleHint.isNullOrBlank() && rawSpeed in 1..25)
            return if (isLegadoScale) {
                (rawSpeed * 5).coerceIn(20, 150)
            } else {
                rawSpeed.coerceIn(10, 200)
            }
        }

        /** 生成可直接导入 HapeLee/legado-with-MD3 (3.26.34) 的 HTTP TTS JSON */
        fun buildLegadoHttpTtsJson(port: Int = 18775): String {
            val postConfig = """{"method":"POST","body":"text={{java.encodeURI(speakText)}}&speed={{speakSpeed}}&scale=legado&book={{java.encodeURI(typeof book!=='undefined'&&book?book.name:(typeof bookName!=='undefined'?bookName:'默认小说'))}}"}"""
            val arr = buildJsonArray {
                add(
                    buildJsonObject {
                        put("id", 18775001L)
                        put("name", "MultiTTS 听书助手 (智能代理)")
                        put("url", "http://127.0.0.1:$port/tts,$postConfig")
                        put("contentType", "audio/wav")
                        put("concurrentRate", "0")
                        put("synthesisThreadCount", 1)
                        put("loginCheckJs", "")
                        put("lastUpdateTime", System.currentTimeMillis())
                    }
                )
            }
            return arr.toString()
        }

        /** 生成一键唤起 legado-with-MD3 导入协议的 URL */
        fun buildLegadoImportUri(port: Int = 18775): String {
            val src = URLEncoder.encode("http://127.0.0.1:$port/legado/http-tts.json", StandardCharsets.UTF_8.name())
            return "legado://import/httpTTS?src=$src"
        }
    }
}
