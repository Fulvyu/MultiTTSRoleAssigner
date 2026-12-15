package com.multitts.assigner.proxy.bridge

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.VoicePackCodec
import com.multitts.assigner.proxy.compat.VoicePool
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.compat.VoiceTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class DownstreamProbeResult(
    val forwarderOnline: Boolean,
    val systemMultiTtsInstalled: Boolean,
    val discoveredVoicesCount: Int,
    val activeChannelName: String,
    val message: String
)

/**
 * 下游原版 MultiTTS 双通道发声客户端：
 *   1. 主通道：直连原版 MultiTTS 本地转发服务 (默认 127.0.0.1:8774)，串行精确指定发音人合成 WAV 并回传；
 *   2. 兜底通道：若当前 MultiTTS 版本无转发服务，自动切回 Android TextToSpeech(org.nobody.multitts) synthesizeToFile，
 *      可选携带隐形锚点标签，确保无转发器设备也能用上智能归属与原版离线语音包。
 */
class MultiTtsDownstreamClient(
    private val context: Context?
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(15000, TimeUnit.MILLISECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val synthMutex = Mutex()
    private var androidTts: TextToSpeech? = null
    private var ttsReady: CompletableDeferred<Boolean>? = null

    suspend fun probeStatus(settings: ProxySettings): DownstreamProbeResult = withContext(Dispatchers.IO) {
        val baseUrl = "http://${settings.downstreamHost}:${settings.downstreamPort}"
        val voices = fetchForwarderVoices(baseUrl)
        val forwarderOk = voices != null || checkSimpleReachable(baseUrl)
        val hasPkg = isMultiTtsInstalled()

        val channel = when {
            settings.useDownstreamForwarder && forwarderOk -> "MultiTTS 本地转发器直连 (精确音色)"
            hasPkg -> "Android TTS 桥接兜底 (org.nobody.multitts)"
            else -> "未检测到 MultiTTS 运行"
        }
        val msg = when {
            forwarderOk -> "已连接 MultiTTS 转发服务 ($baseUrl)，读取到 ${voices?.size ?: 0} 个发音人"
            hasPkg -> "未探测到 ${settings.downstreamPort} 转发端口；建议在 MultiTTS 左上角菜单开启【转发】，或使用系统 TTS 桥接兜底"
            else -> "本机尚未启动 MultiTTS 转发器且未检测到 org.nobody.multitts"
        }

        DownstreamProbeResult(
            forwarderOnline = forwarderOk,
            systemMultiTtsInstalled = hasPkg,
            discoveredVoicesCount = voices?.size ?: 0,
            activeChannelName = channel,
            message = msg
        )
    }

    /** 从 MultiTTS 本地转发服务拉取当前已导入/启用的真实音色列表 */
    suspend fun fetchForwarderVoices(baseUrl: String): List<VoiceSpeaker>? = withContext(Dispatchers.IO) {
        val candidates = listOf("$baseUrl/voices", "$baseUrl/api/voices", "$baseUrl/speakers")
        for (url in candidates) {
            val req = Request.Builder().url(url).get().build()
            val bodyStr = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            }.getOrNull() ?: continue

            val parsed = parseVoicesJson(bodyStr)
            if (parsed.isNotEmpty()) return@withContext parsed
        }
        null
    }

    /** 串行调用原版 MultiTTS 合成单条片段音频（带自动降级兜底） */
    suspend fun synthesizeSegmentWav(
        text: String,
        voiceCode: String,
        speed: Int,
        settings: ProxySettings,
        fallbackAnchorTag: String? = null
    ): ByteArray = synthMutex.withLock {
        if (text.isBlank()) return@withLock WavAudioUtils.buildSilentWav(24000, 60)

        if (settings.useDownstreamForwarder) {
            val wav = tryForwarderSynthesize(text, voiceCode, speed, settings)
            if (wav != null && wav.size > 44) {
                return@withLock wav
            }
        }

        // 兜底通道：Android TextToSpeech (org.nobody.multitts)
        val ttsText = if (!fallbackAnchorTag.isNullOrBlank()) "$fallbackAnchorTag$text" else text
        val bridged = tryAndroidMultiTtsSynthesize(ttsText, speed)
        if (bridged != null && bridged.size > 44) {
            return@withLock bridged
        }

        WavAudioUtils.buildSilentWav(24000, 120)
    }

    private suspend fun tryForwarderSynthesize(
        text: String,
        voiceCode: String,
        speed: Int,
        settings: ProxySettings
    ): ByteArray? = withContext(Dispatchers.IO) {
        val encodedText = URLEncoder.encode(text, StandardCharsets.UTF_8.name())
        val encodedVoice = URLEncoder.encode(voiceCode, StandardCharsets.UTF_8.name())
        val path = settings.downstreamPathTemplate
            .replace("{{text}}", encodedText)
            .replace("{{voice}}", encodedVoice)
            .replace("{{speed}}", speed.toString())
            .let { if (it.startsWith('/')) it else "/$it" }

        val url = "http://${settings.downstreamHost}:${settings.downstreamPort}$path"
        val req = Request.Builder().url(url).get().build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.bytes()
            }
        }.getOrNull()
    }

    private suspend fun tryAndroidMultiTtsSynthesize(text: String, speed: Int): ByteArray? =
        withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext null
            val tts = ensureAndroidTts(ctx) ?: return@withContext null

            val rate = (speed.coerceIn(1, 100) / 50f).coerceIn(0.4f, 2.5f)
            tts.setSpeechRate(rate)

            val tempFile = File(ctx.cacheDir, "mtts_${UUID.randomUUID()}.wav")
            val done = CompletableDeferred<Boolean>()
            val uttId = UUID.randomUUID().toString()

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == uttId) done.complete(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == uttId) done.complete(false)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == uttId) done.complete(false)
                }
            })

            val resCode = tts.synthesizeToFile(text, Bundle(), tempFile, uttId)
            if (resCode != TextToSpeech.SUCCESS) {
                tempFile.delete()
                return@withContext null
            }

            val ok = withTimeoutOrNull(12000L) { done.await() } ?: false
            val bytes = if (ok && tempFile.exists()) tempFile.readBytes() else null
            tempFile.delete()
            bytes
        }

    private suspend fun ensureAndroidTts(ctx: Context): TextToSpeech? {
        androidTts?.let {
            if (ttsReady?.isCompleted == true) return it
        }
        val deferred = CompletableDeferred<Boolean>()
        ttsReady = deferred
        val instance = withContext(Dispatchers.Main) {
            TextToSpeech(ctx.applicationContext, { status ->
                deferred.complete(status == TextToSpeech.SUCCESS)
            }, "org.nobody.multitts")
        }
        val ok = withTimeoutOrNull(5000L) { deferred.await() } ?: false
        return if (ok) {
            androidTts = instance
            instance
        } else {
            runCatching { instance.shutdown() }
            null
        }
    }

    private fun checkSimpleReachable(baseUrl: String): Boolean {
        val req = Request.Builder().url(baseUrl).get().build()
        return runCatching {
            client.newCall(req).execute().use { resp -> resp.code in 200..499 }
        }.getOrDefault(false)
    }

    private fun isMultiTtsInstalled(): Boolean {
        val ctx = context ?: return false
        return runCatching {
            ctx.packageManager.getPackageInfo("org.nobody.multitts", 0)
            true
        }.getOrDefault(false)
    }

    private fun parseVoicesJson(raw: String): List<VoiceSpeaker> {
        return runCatching {
            val root = json.parseToJsonElement(raw)
            val arr = when {
                root is kotlinx.serialization.json.JsonArray -> root
                root is kotlinx.serialization.json.JsonObject && root["data"] != null -> root["data"]!!.jsonArray
                root is kotlinx.serialization.json.JsonObject && root["voices"] != null -> root["voices"]!!.jsonArray
                else -> return emptyList()
            }
            arr.mapIndexedNotNull { idx, elem ->
                val obj = elem.jsonObject
                val code = obj["code"]?.jsonPrimitive?.content
                    ?: obj["voice"]?.jsonPrimitive?.content
                    ?: obj["id"]?.jsonPrimitive?.content
                    ?: return@mapIndexedNotNull null
                val name = obj["name"]?.jsonPrimitive?.content
                    ?: obj["displayName"]?.jsonPrimitive?.content
                    ?: code
                val engine = obj["engine"]?.jsonPrimitive?.content
                    ?: obj["engineCode"]?.jsonPrimitive?.content
                    ?: "multitts"
                val genderNum = obj["gender"]?.jsonPrimitive?.content ?: "1"
                val gender = if (genderNum == "0" || name.contains("女") || name.contains("晓")) Gender.FEMALE else Gender.MALE
                val desc = obj["desc"]?.jsonPrimitive?.content.orEmpty()
                VoiceSpeaker(
                    id = "${engine}_$code",
                    engineCode = engine,
                    engineName = "MultiTTS在线同步",
                    speakerCode = code,
                    displayName = name,
                    speakerName = "$engine•$name",
                    desc = desc,
                    sampleRate = 24000,
                    gender = gender,
                    pool = VoicePackCodec.classifyPool(engine, name, desc, gender),
                    tier = VoiceTier.A,
                    naturalnessScore = 92.0 - idx * 0.01,
                    isCustomImported = true
                )
            }
        }.getOrDefault(emptyList())
    }

    fun release() {
        runCatching { androidTts?.shutdown() }
        androidTts = null
    }
}
