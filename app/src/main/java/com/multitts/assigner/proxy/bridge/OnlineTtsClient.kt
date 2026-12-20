package com.multitts.assigner.proxy.bridge

import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.data.repo.OnlineEngineMeta
import com.multitts.assigner.proxy.compat.VoiceSwitchStatus
import com.multitts.assigner.proxy.rules.AudioEffectDecoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 原生在线发音引擎直连客户端（基于已内置的 OkHttp 4.12.0，无需任何新增外部依赖）：
 *   1. 支持导入 MultiTTS 原版 HTTP 在线引擎（解析 engines.yaml 的 URL / Headers / Body 模板，支持 GET/POST）；
 *   2. 支持导入 MultiTTS 微软在线 Neural 音色（如 mstrans / zh-CN-*Neural），通过 WebSocket + Sec-MS-GEC 签名直连合成；
 *   3. 合成音频自动通过 AudioEffectDecoder 解码为统一 PCM WAV，以便和离线角色与 MP3 音效无缝混拼。
 */
class OnlineTtsClient(
    private val onlineEngineConfigStore: OnlineEngineConfigStore,
    private val audioEffectDecoder: AudioEffectDecoder? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4500, TimeUnit.MILLISECONDS)
        .readTimeout(12000, TimeUnit.MILLISECONDS)
        .writeTimeout(6000, TimeUnit.MILLISECONDS)
        .build()
) {

    data class HttpRequestSpec(
        val url: String,
        val method: String,
        val headers: Map<String, String>,
        val body: String,
        val contentType: String
    )

    suspend fun synthesizeOnlineWav(
        text: String,
        voiceId: String,
        engineCode: String,
        speakerCode: String,
        voiceDisplayName: String,
        speed: Int,
        pitch: Float = 1.0f,
        volume: Float = 1.0f
    ): SynthesisOutcome? {
        if (text.isBlank()) return null

        val resolvedEngine = engineCode.ifBlank { voiceId.substringBefore('_', "") }
        val resolvedSpeaker = speakerCode.ifBlank { voiceId.substringAfter('_', voiceId) }
        val meta = onlineEngineConfigStore.getEngineMeta(resolvedEngine)
        val voiceParam = onlineEngineConfigStore.getVoiceParam(voiceId)

        val speedMul = (speed.coerceIn(25, 100) / 50f).coerceIn(0.5f, 2.0f)

        // 1. 优先尝试 MultiTTS 导入的自定义 HTTP 在线引擎配置
        val httpSpec = buildHttpRequestSpec(
            meta = meta,
            voiceParam = voiceParam,
            text = text,
            speakerCode = resolvedSpeaker,
            speed = 50
        )
        if (httpSpec != null) {
            val rawAudio = executeHttpSynth(httpSpec)
            val wav = decodeAudioBytesToWav(rawAudio)?.let {
                WavAudioUtils.applyAudioTuning(it, speed = speedMul, pitch = pitch, volume = volume)
            }
            if (wav != null && wav.size > 44) {
                return SynthesisOutcome(
                    wavBytes = wav,
                    status = VoiceSwitchStatus.ONLINE_HTTP_TTS,
                    detail = "在线HTTP(${voiceDisplayName.ifBlank { resolvedSpeaker }})"
                )
            }
        }

        // 2. 微软在线 Neural (mstrans / edge / zh-CN-*Neural) WebSocket 直连
        val isEdgeLike = resolvedEngine.lowercase() in OnlineEngineConfigStore.EDGE_LIKE_ENGINE_CODES ||
            EDGE_NEURAL_PATTERN.matches(resolvedSpeaker)
        if (isEdgeLike) {
            val mp3Bytes = synthesizeEdgeNeuralMp3(
                text = text,
                voiceShortName = resolvedSpeaker,
                speed = 50,
                pitch = 1.0f
            )
            val wav = decodeAudioBytesToWav(mp3Bytes)?.let {
                WavAudioUtils.applyAudioTuning(it, speed = speedMul, pitch = pitch, volume = volume)
            }
            if (wav != null && wav.size > 44) {
                return SynthesisOutcome(
                    wavBytes = wav,
                    status = VoiceSwitchStatus.ONLINE_EDGE_TTS,
                    detail = "微软在线(${voiceDisplayName.ifBlank { resolvedSpeaker }})"
                )
            }
        }

        return null
    }

    private suspend fun executeHttpSynth(spec: HttpRequestSpec): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val builder = Request.Builder().url(spec.url)
            for ((k, v) in spec.headers) {
                if (k.isNotBlank()) builder.header(k, v)
            }
            if (spec.method.equals("POST", ignoreCase = true)) {
                val mediaType = spec.contentType.ifBlank {
                    if (spec.body.trimStart().startsWith("{")) "application/json; charset=utf-8"
                    else "application/x-www-form-urlencoded; charset=utf-8"
                }.toMediaTypeOrNull()
                builder.post(spec.body.toRequestBody(mediaType))
            } else {
                builder.get()
            }
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.bytes()
            }
        }.getOrNull()
    }

    private suspend fun synthesizeEdgeNeuralMp3(
        text: String,
        voiceShortName: String,
        speed: Int,
        pitch: Float = 1.0f
    ): ByteArray? = withContext(Dispatchers.IO) {
        val connId = UUID.randomUUID().toString().replace("-", "")
        val url = buildEdgeWebSocketUrl(connId, System.currentTimeMillis() / 1000L)
        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Accept-Encoding", "gzip, deflate, br")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .header("User-Agent", EDGE_USER_AGENT)
            .build()

        val done = CompletableDeferred<ByteArray?>()
        val audioOut = ByteArrayOutputStream(16384)
        var wsRef: WebSocket? = null

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wsRef = webSocket
                val ts = currentEdgeTimestamp()
                val configPayload = buildString {
                    append("X-Timestamp:").append(ts).append("\r\n")
                    append("Content-Type:application/json; charset=utf-8\r\n")
                    append("Path:speech.config\r\n\r\n")
                    append("""{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}""")
                }
                webSocket.send(configPayload)

                val reqId = UUID.randomUUID().toString().replace("-", "")
                val ssml = buildEdgeSsml(text = text, voiceShortName = voiceShortName, speed = speed, pitch = pitch)
                val ssmlPayload = buildString {
                    append("X-RequestId:").append(reqId).append("\r\n")
                    append("Content-Type:application/ssml+xml\r\n")
                    append("X-Timestamp:").append(ts).append("Z\r\n")
                    append("Path:ssml\r\n\r\n")
                    append(ssml)
                }
                webSocket.send(ssmlPayload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    done.complete(audioOut.toByteArray())
                    runCatching { webSocket.close(1000, "done") }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 4) return
                val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val audioStart = 2 + headerLen
                if (audioStart < arr.size && headerLen > 0) {
                    val headerText = String(arr, 2, minOf(headerLen, arr.size - 2), StandardCharsets.UTF_8)
                    if (headerText.contains("Path:audio")) {
                        audioOut.write(arr, audioStart, arr.size - audioStart)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                done.complete(null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) {
                    val buf = audioOut.toByteArray()
                    done.complete(if (buf.isNotEmpty()) buf else null)
                }
            }
        }

        val ws = runCatching { client.newWebSocket(req, listener) }.getOrNull() ?: return@withContext null
        wsRef = ws
        val result = withTimeoutOrNull(12000L) { done.await() }
        if (result == null) {
            runCatching { wsRef?.cancel() }
        }
        result?.takeIf { it.isNotEmpty() }
    }

    private fun decodeAudioBytesToWav(rawBytes: ByteArray?): ByteArray? {
        if (rawBytes == null || rawBytes.isEmpty()) return null
        if (MultiTtsDownstreamClient.isValidWavBytes(rawBytes)) return rawBytes
        return audioEffectDecoder?.decodeTransientToWav(rawBytes, volume = 1.0f)
    }

    companion object {
        private const val EDGE_TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val EDGE_SEC_MS_GEC_VERSION = "1-130.0.2849.68"
        private const val EDGE_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0"
        private val EDGE_NEURAL_PATTERN = Regex("""^[a-z]{2}-[A-Z]{2}-.+Neural$""")

        /**
         * 构造 MultiTTS HTTP 在线引擎请求规格（纯函数，支持 GET/POST、URL 编码与 JSON 转义）。
         */
        fun buildHttpRequestSpec(
            meta: OnlineEngineMeta?,
            voiceParam: String,
            text: String,
            speakerCode: String,
            speed: Int
        ): HttpRequestSpec? {
            val rawUrl = when {
                !meta?.urlTemplate.isNullOrBlank() -> meta!!.urlTemplate
                voiceParam.startsWith("http://", ignoreCase = true) ||
                    voiceParam.startsWith("https://", ignoreCase = true) -> voiceParam
                else -> return null
            }

            val encodedText = urlEncode(text)
            val encodedVoice = urlEncode(speakerCode)
            val encodedParam = urlEncode(voiceParam)
            val rateFloat = String.format(Locale.US, "%.2f", (speed.coerceIn(10, 200) / 50.0))

            fun substituteUrl(tpl: String): String {
                return tpl
                    .replace("{{speakText}}", encodedText)
                    .replace("{{text}}", encodedText)
                    .replace("{{java.encodeURI(speakText)}}", encodedText)
                    .replace("{{voiceCode}}", encodedVoice)
                    .replace("{{voice}}", encodedVoice)
                    .replace("{{speaker}}", encodedVoice)
                    .replace("{{speakSpeed}}", speed.toString())
                    .replace("{{speed}}", speed.toString())
                    .replace("{{rate}}", rateFloat)
                    .replace("{{params[0]}}", encodedParam)
            }

            val finalUrl = substituteUrl(rawUrl)
            if (!finalUrl.startsWith("http://", ignoreCase = true) &&
                !finalUrl.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }

            val bodyTpl = meta?.bodyTemplate.orEmpty()
            val isJsonBody = bodyTpl.trimStart().startsWith("{")
            val substitutedBody = if (bodyTpl.isNotEmpty()) {
                val safeText = if (isJsonBody) jsonEscape(text) else urlEncode(text)
                val safeVoice = if (isJsonBody) jsonEscape(speakerCode) else urlEncode(speakerCode)
                val safeParam = if (isJsonBody) jsonEscape(voiceParam) else urlEncode(voiceParam)
                bodyTpl
                    .replace("{{speakText}}", safeText)
                    .replace("{{text}}", safeText)
                    .replace("{{voiceCode}}", safeVoice)
                    .replace("{{voice}}", safeVoice)
                    .replace("{{speaker}}", safeVoice)
                    .replace("{{speakSpeed}}", speed.toString())
                    .replace("{{speed}}", speed.toString())
                    .replace("{{rate}}", rateFloat)
                    .replace("{{params[0]}}", safeParam)
            } else {
                ""
            }

            val headers = meta?.headers?.mapValues { (_, v) ->
                v.replace("{{voiceCode}}", speakerCode)
                    .replace("{{voice}}", speakerCode)
                    .replace("{{params[0]}}", voiceParam)
            }.orEmpty()

            val method = if (substitutedBody.isNotEmpty() && (meta?.method.isNullOrBlank() || meta?.method == "GET")) {
                "POST"
            } else {
                meta?.method?.ifBlank { "GET" } ?: "GET"
            }

            return HttpRequestSpec(
                url = finalUrl,
                method = method.uppercase(),
                headers = headers,
                body = substitutedBody,
                contentType = meta?.contentType.orEmpty()
            )
        }

        /** 按微软 Edge TTS 最新鉴权协议计算 5 分钟窗口取整后的 SHA-256 `Sec-MS-GEC` 令牌 */
        fun buildEdgeSecMsGec(epochSeconds: Long): String {
            // Windows FileTime 纪元偏移：1601-01-01 至 1970-01-01 共 11644473600 秒
            var ticksSeconds = epochSeconds + 11_644_473_600L
            ticksSeconds -= (ticksSeconds % 300L)
            val fileTimeTicks = ticksSeconds * 10_000_000L
            val input = "$fileTimeTicks$EDGE_TRUSTED_CLIENT_TOKEN"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.US_ASCII))
            return digest.joinToString("") { "%02X".format(it) }
        }

        fun buildEdgeWebSocketUrl(connectionId: String, epochSeconds: Long): String {
            val gec = buildEdgeSecMsGec(epochSeconds)
            return "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
                "?TrustedClientToken=$EDGE_TRUSTED_CLIENT_TOKEN" +
                "&Sec-MS-GEC=$gec" +
                "&Sec-MS-GEC-Version=$EDGE_SEC_MS_GEC_VERSION" +
                "&ConnectionId=$connectionId"
        }

        fun buildEdgeSsml(text: String, voiceShortName: String, speed: Int, pitch: Float = 1.0f): String {
            val pct = ((speed.coerceIn(10, 200) - 50) * 2).coerceIn(-80, 200)
            val rateAttr = if (pct >= 0) "+$pct%" else "$pct%"
            val pitchHz = ((pitch.coerceIn(0.5f, 2.0f) - 1.0f) * 50f).toInt().coerceIn(-50, 50)
            val pitchAttr = if (pitchHz >= 0) "+${pitchHz}Hz" else "${pitchHz}Hz"
            val escapedText = xmlEscape(text)
            val safeVoice = xmlEscape(voiceShortName)
            return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='zh-CN'>" +
                "<voice name='$safeVoice'><prosody pitch='$pitchAttr' rate='$rateAttr' volume='+0%'>$escapedText</prosody></voice>" +
                "</speak>"
        }

        private fun currentEdgeTimestamp(): String {
            val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date())
        }

        private fun urlEncode(s: String): String {
            return URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")
        }

        private fun jsonEscape(s: String): String {
            val sb = StringBuilder(s.length + 8)
            for (c in s) {
                when (c) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun xmlEscape(s: String): String {
            return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
        }
    }
}
