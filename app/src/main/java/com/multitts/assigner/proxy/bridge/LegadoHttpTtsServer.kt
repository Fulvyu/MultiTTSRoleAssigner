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
 *   - GET/POST /tts : 接收 speakText / speakSpeed / bookName，执行智能归属并拼接 MultiTTS 音频流；
 *   - GET /legado/http-tts.json : 输出符合 legado-with-MD3 规范的 HTTP TTS 配置 JSON；
 *   - GET /health : 探活接口。
 */
class LegadoHttpTtsServer(
    private val coordinator: AttributionCoordinator,
    private val downstream: MultiTtsDownstreamClient,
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
        if (isRunning && listeningPort == port) return
        stop()
        val ss = ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        listeningPort = port
        isRunning = true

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

    private fun handleConnection(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 20000
            val input = BufferedInputStream(sock.getInputStream())
            val req = readHttpRequest(input) ?: return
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
                    val speed = (params["speed"] ?: params["speakSpeed"])?.toIntOrNull() ?: 50
                    val book = (params["book"] ?: params["bookName"]).orEmpty().ifBlank { "默认小说" }
                    val lookahead = params["nextText"]

                    val wavBytes = runBlocking {
                        synthesisOrderMutex.withLock {
                            val settings = settingsProvider()
                            val decisions = coordinator.attributeParagraph(
                                bookName = book,
                                paragraph = text,
                                settings = settings,
                                lookaheadParagraph = lookahead,
                                recordToLiveLog = true
                            )
                            val wavChunks = ArrayList<ByteArray>(decisions.size)
                            for (dec in decisions) {
                                val wav = downstream.synthesizeSegmentWav(
                                    text = dec.segment.text,
                                    voiceCode = dec.assignedVoiceId,
                                    speed = speed,
                                    settings = settings
                                )
                                wavChunks.add(wav)
                            }
                            WavAudioUtils.mergeWavs(wavChunks, settings.pauseBetweenRolesMs)
                        }
                    }
                    writeResponse(sock, 200, "audio/wav", wavBytes)
                }
                else -> {
                    val msg = "Not Found: $pathOnly".toByteArray(StandardCharsets.UTF_8)
                    writeResponse(sock, 404, "text/plain; charset=utf-8", msg)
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
                    val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 2_000_000) ?: 0
                    val body = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(body, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    return ParsedHttpRequest(reqLine[0], reqLine[1], headers, body.copyOf(read))
                } else {
                    state = 0
                }
            }
            if (headerBuf.size() > 65536) return null
        }
    }

    private fun writeResponse(socket: Socket, status: Int, contentType: String, body: ByteArray) {
        val statusText = if (status == 200) "OK" else "Not Found"
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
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
                val k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8.name())
                val v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                map[k] = v
            }
        }
        return map
    }

    private data class ParsedHttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    companion object {
        /** 生成可直接导入 HapeLee/legado-with-MD3 (3.26.34) 的 HTTP TTS JSON */
        fun buildLegadoHttpTtsJson(port: Int = 18775): String {
            val postConfig = """{"method":"POST","body":"text={{java.encodeURI(speakText)}}&speed={{speakSpeed}}&book={{java.encodeURI(typeof book!=='undefined'&&book?book.name:(typeof bookName!=='undefined'?bookName:'默认小说'))}}"}"""
            val arr = buildJsonArray {
                add(
                    buildJsonObject {
                        put("id", 18775001L)
                        put("name", "MultiTTS 听书助手 (智能代理)")
                        put("url", "http://127.0.0.1:$port/tts,$postConfig")
                        put("contentType", "audio/wav")
                        put("concurrentRate", "0")
                        put("loginCheckJs", "")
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
