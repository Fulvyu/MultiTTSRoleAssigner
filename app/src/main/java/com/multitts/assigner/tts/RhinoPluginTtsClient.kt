package com.multitts.assigner.tts

import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.proxy.rules.AudioEffectDecoder
import com.multitts.assigner.voicepack.InstalledVoicePack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.NativeJavaObject
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * TTS-Server-Android JS 插件执行引擎（基于 Mozilla Rhino）：
 *   1. 在 Android ART 下强制使用 `optimizationLevel = -1` 解释模式执行，杜绝动态字节码加载崩溃；
 *   2. 启用 ClassShutter 安全隔离，仅允许安全的数据/编码/HTTP 桥接调用；
 *   3. 暴露兼容主流社区插件的 `ttsrv` 对象（userVars, httpGet, httpPost, base64, md5, sha256, hmacSha256, urlEncode）；
 *   4. 支持插件返回 ByteArray / InputStream / 兼容 Response，并自动经 AudioEffectDecoder 解码为 WAV。
 */
class RhinoPluginTtsClient(
    private val audioEffectDecoder: AudioEffectDecoder? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6000, TimeUnit.MILLISECONDS)
        .readTimeout(15000, TimeUnit.MILLISECONDS)
        .writeTimeout(6000, TimeUnit.MILLISECONDS)
        .build(),
    private val allowPrivateNetwork: Boolean = false,
    private val maxExecutionTimeMs: Long = 10_000L,
    private val maxInstructionCount: Int = 2_000_000
) {

    private val budgetTracker = ThreadLocal<LongArray>()

    private val sandboxFactory = object : ContextFactory() {
        override fun makeContext(): Context {
            val cx = super.makeContext()
            cx.optimizationLevel = -1
            cx.languageVersion = Context.VERSION_ES6
            cx.setClassShutter(SAFE_CLASS_SHUTTER)
            cx.instructionObserverThreshold = 10_000
            return cx
        }

        override fun observeInstructionCount(cx: Context?, instructionCount: Int) {
            val budget = budgetTracker.get() ?: return
            budget[1] += instructionCount.toLong()
            val elapsed = System.currentTimeMillis() - budget[0]
            if (budget[1] > maxInstructionCount.toLong() || elapsed > maxExecutionTimeMs) {
                throw SecurityException("JS插件执行超时或超出指令上限")
            }
        }
    }

    class TtsrvResponseBody(private val bytes: ByteArray) {
        fun string(): String = String(bytes, StandardCharsets.UTF_8)
        fun bytes(): ByteArray = bytes
        fun byteStream(): InputStream = ByteArrayInputStream(bytes)
    }

    class TtsrvHttpResponse(
        private val statusCode: Int,
        private val bodyBytes: ByteArray,
        private val errMessage: String = ""
    ) {
        fun isSuccessful(): Boolean = statusCode in 200..299
        fun code(): Int = statusCode
        fun message(): String = errMessage
        fun body(): TtsrvResponseBody = TtsrvResponseBody(bodyBytes)
        fun bodyBytes(): ByteArray = bodyBytes
    }

    inner class TtsrvBridge(
        @JvmField val userVars: Scriptable
    ) {
        @JvmOverloads
        fun httpGet(url: String, headers: Map<String, Any?>? = null): TtsrvHttpResponse {
            return executeRequest("GET", url, null, headers)
        }

        @JvmOverloads
        fun httpPost(url: String, body: Any? = null, headers: Map<String, Any?>? = null): TtsrvHttpResponse {
            return executeRequest("POST", url, body, headers)
        }

        @JvmOverloads
        fun httpGetString(url: String, headers: Map<String, Any?>? = null): String {
            return httpGet(url, headers).body().string()
        }

        @JvmOverloads
        fun httpGetBytes(url: String, headers: Map<String, Any?>? = null): ByteArray {
            return httpGet(url, headers).bodyBytes()
        }

        @JvmOverloads
        fun httpPostString(url: String, body: Any? = null, headers: Map<String, Any?>? = null): String {
            return httpPost(url, body, headers).body().string()
        }

        @JvmOverloads
        fun httpPostBytes(url: String, body: Any? = null, headers: Map<String, Any?>? = null): ByteArray {
            return httpPost(url, body, headers).bodyBytes()
        }

        fun urlEncode(text: String): String {
            return URLEncoder.encode(text, StandardCharsets.UTF_8.name()).replace("+", "%20")
        }

        fun base64Encode(data: Any?): String {
            val bytes = toByteArray(data)
            return Base64.getEncoder().encodeToString(bytes)
        }

        fun base64Decode(str: String): ByteArray {
            return Base64.getDecoder().decode(str)
        }

        fun md5Encode(str: String): String = hashHex("MD5", str)

        fun sha256Encode(str: String): String = hashHex("SHA-256", str)

        fun hmacSha256(key: Any?, data: Any?): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(toByteArray(key), "HmacSHA256"))
            return mac.doFinal(toByteArray(data))
        }

        @JvmOverloads
        fun strToBytes(str: String, charset: String = "UTF-8"): ByteArray {
            return str.toByteArray(runCatching { java.nio.charset.Charset.forName(charset) }.getOrDefault(StandardCharsets.UTF_8))
        }

        @JvmOverloads
        fun bytesToStr(bytes: ByteArray, charset: String = "UTF-8"): String {
            return String(bytes, runCatching { java.nio.charset.Charset.forName(charset) }.getOrDefault(StandardCharsets.UTF_8))
        }

        private fun hashHex(algo: String, s: String): String {
            val digest = MessageDigest.getInstance(algo).digest(s.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun toByteArray(data: Any?): ByteArray {
            return when (data) {
                is ByteArray -> data
                is String -> data.toByteArray(StandardCharsets.UTF_8)
                null -> ByteArray(0)
                else -> data.toString().toByteArray(StandardCharsets.UTF_8)
            }
        }

        private fun executeRequest(
            method: String,
            url: String,
            body: Any?,
            headers: Map<String, Any?>?
        ): TtsrvHttpResponse {
            return runCatching {
                validateExternalUrl(url, allowPrivateNetwork)
                val builder = Request.Builder().url(url)
                var contentType = ""
                headers?.forEach { (k, v) ->
                    if (k.isNotBlank() && v != null) {
                        val vStr = v.toString()
                        builder.header(k, vStr)
                        if (k.equals("Content-Type", ignoreCase = true)) {
                            contentType = vStr
                        }
                    }
                }
                if (method == "POST") {
                    val reqBody = when (body) {
                        is ByteArray -> body.toRequestBody(contentType.ifBlank { "application/octet-stream" }.toMediaTypeOrNull())
                        else -> {
                            val str = body?.toString().orEmpty()
                            val ct = contentType.ifBlank {
                                if (str.trimStart().startsWith("{")) "application/json; charset=utf-8"
                                else "application/x-www-form-urlencoded; charset=utf-8"
                            }
                            str.toRequestBody(ct.toMediaTypeOrNull())
                        }
                    }
                    builder.post(reqBody)
                } else {
                    builder.get()
                }
                client.newCall(builder.build()).execute().use { resp ->
                    val contentLen = resp.body?.contentLength() ?: -1L
                    if (contentLen > MAX_RESPONSE_BYTES) {
                        throw SecurityException("插件响应体超出 15MB 限制")
                    }
                    val respBytes = resp.body?.byteStream()?.use { stream ->
                        readBytesCapped(stream, MAX_RESPONSE_BYTES)
                    } ?: ByteArray(0)
                    TtsrvHttpResponse(
                        statusCode = resp.code,
                        bodyBytes = respBytes,
                        errMessage = resp.message
                    )
                }
            }.getOrElse { err ->
                TtsrvHttpResponse(0, ByteArray(0), err.message ?: "Network error")
            }
        }
    }

    suspend fun synthesizeWav(
        pack: InstalledVoicePack,
        text: String,
        voiceCode: String,
        speed: Int = 50
    ): ByteArray? = withContext(Dispatchers.IO) {
        val spec = pack.jsPluginSpec ?: return@withContext null
        val installRoot = File(pack.installDirPath)
        val scriptFile = File(installRoot, spec.scriptRelativePath)
        val rootCanonical = runCatching { installRoot.canonicalPath }.getOrNull() ?: return@withContext null
        val scriptCanonical = runCatching { scriptFile.canonicalPath }.getOrNull() ?: return@withContext null
        if (!scriptCanonical.startsWith(rootCanonical + File.separator) || !scriptFile.exists()) {
            return@withContext null
        }
        val scriptText = scriptFile.readText(StandardCharsets.UTF_8)

        val rawBytes = runCatching {
            executeScriptGetAudio(
                script = scriptText,
                userVars = spec.userVars,
                text = text,
                locale = spec.defLocale.ifBlank { "zh-CN" },
                voice = voiceCode.ifBlank { spec.defVoice },
                speed = (speed.coerceIn(10, 200) / 50.0f),
                volume = 1.0f,
                pitch = 1.0f
            )
        }.getOrNull() ?: return@withContext null

        if (rawBytes.isEmpty()) return@withContext null
        if (WavAudioUtils.parseWavOrNull(rawBytes) != null) return@withContext rawBytes
        audioEffectDecoder?.decodeTransientToWav(rawBytes, 1.0f)
    }

    internal fun executeScriptGetAudio(
        script: String,
        userVars: Map<String, String>,
        text: String,
        locale: String,
        voice: String,
        speed: Float,
        volume: Float,
        pitch: Float
    ): ByteArray? {
        budgetTracker.set(longArrayOf(System.currentTimeMillis(), 0L))
        val cx = sandboxFactory.enterContext()
        return try {
            val scope = cx.initStandardObjects()
            val jsUserVars = cx.newObject(scope)
            userVars.forEach { (k, v) ->
                ScriptableObject.putProperty(jsUserVars, k, v)
            }
            val bridge = TtsrvBridge(jsUserVars)
            ScriptableObject.putProperty(scope, "ttsrv", Context.javaToJS(bridge, scope))
            ScriptableObject.putProperty(scope, "userVars", jsUserVars)

            cx.evaluateString(scope, script, "tts_plugin.js", 1, null)

            // 兼容两种主流写法：顶层 getAudio(...) 或 PluginJS.getAudio(...)
            val pluginObj = scope.get("PluginJS", scope)
            val targetThis: Scriptable = if (pluginObj is Scriptable) pluginObj else scope
            val fnObj = (targetThis.get("getAudioV2", targetThis) as? Function)
                ?: (targetThis.get("getAudio", targetThis) as? Function)
                ?: (scope.get("getAudioV2", scope) as? Function)
                ?: (scope.get("getAudio", scope) as? Function)
                ?: throw IllegalStateException("插件中未找到 getAudio 函数")

            val result = fnObj.call(
                cx,
                scope,
                targetThis,
                arrayOf<Any?>(text, locale, voice, speed.toDouble(), volume.toDouble(), pitch.toDouble())
            )
            unwrapAudioBytes(result)
        } finally {
            budgetTracker.remove()
            Context.exit()
        }
    }

    private fun unwrapAudioBytes(raw: Any?): ByteArray? {
        val unwrapped = if (raw is NativeJavaObject) raw.unwrap() else raw
        return when (unwrapped) {
            is ByteArray -> unwrapped
            is InputStream -> unwrapped.use { it.readBytes() }
            is TtsrvHttpResponse -> unwrapped.bodyBytes()
            is TtsrvResponseBody -> unwrapped.bytes()
            is String -> runCatching { Base64.getDecoder().decode(unwrapped) }.getOrNull()
            else -> null
        }
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 15 * 1024 * 1024

        private val ALLOWED_CLASSES = setOf(
            "[B",
            "com.multitts.assigner.tts.RhinoPluginTtsClient\$TtsrvBridge",
            "com.multitts.assigner.tts.RhinoPluginTtsClient\$TtsrvHttpResponse",
            "com.multitts.assigner.tts.RhinoPluginTtsClient\$TtsrvResponseBody",
            "java.lang.String",
            "java.lang.Object",
            "java.lang.Number",
            "java.lang.Integer",
            "java.lang.Long",
            "java.lang.Double",
            "java.lang.Float",
            "java.lang.Boolean",
            "java.lang.Byte",
            "java.lang.Character",
            "java.lang.StringBuilder",
            "java.util.Map",
            "java.util.HashMap",
            "java.util.LinkedHashMap",
            "java.util.List",
            "java.util.ArrayList",
            "java.io.ByteArrayInputStream",
            "java.io.InputStream"
        )

        private val SAFE_CLASS_SHUTTER = ClassShutter { className ->
            className in ALLOWED_CLASSES
        }

        internal fun validateExternalUrl(url: String, allowPrivateNetwork: Boolean) {
            val parsed = url.trim().toHttpUrlOrNull()
                ?: throw SecurityException("不支持或无效的请求 URL")
            val scheme = parsed.scheme.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw SecurityException("仅允许 http/https 协议请求")
            }
            if (allowPrivateNetwork) return
            val host = parsed.host.lowercase()
            if (host == "localhost" || host == "169.254.169.254" || host.endsWith(".local")) {
                throw SecurityException("禁止插件访问本地或私网地址: $host")
            }
            val addrs = InetAddress.getAllByName(host)
            for (addr in addrs) {
                val raw = addr.address
                val isUniqueLocalV6 = raw.size == 16 && (raw[0].toInt() and 0xFE) == 0xFC
                if (addr.isLoopbackAddress ||
                    addr.isSiteLocalAddress ||
                    addr.isLinkLocalAddress ||
                    addr.isAnyLocalAddress ||
                    addr.isMulticastAddress ||
                    isUniqueLocalV6
                ) {
                    throw SecurityException("禁止插件访问回环或局域网地址: $host")
                }
            }
        }

        private fun readBytesCapped(stream: InputStream, maxBytes: Int): ByteArray {
            val bos = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw SecurityException("插件响应体超出 15MB 限制")
                }
                bos.write(buf, 0, n)
            }
            return bos.toByteArray()
        }
    }
}
