package com.multitts.assigner.proxy.inference

import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * 增强档端侧小参数 LLM 封闭单选后端接口。
 */
interface LocalLlmBackend {
    /**
     * 基于近期上下文与编号候选池，从候选角色中选择最可能说出 targetUtterance 的人物。
     * @return Pair(选中的角色名, 依据简述)；不可用或超时返回 null 交由状态机安全降级。
     */
    suspend fun chooseSpeaker(
        recentAnnotatedLines: List<String>,
        targetUtterance: String,
        candidates: List<Pair<String, String>>
    ): Pair<String, String>?

    /**
     * 人名二次复核（判断候选名是否有效、是否为吞字误判如“杨间道”->“杨间”或非人名噪声）。
     * 返回值约定：
     *   - "KEEP"：保留原名
     *   - "DROP"：非人名噪声，应屏蔽
     *   - "FIX:<真实人名>"：修正或合并为指定人名
     *   - null：模型不可用或超时，交由调用方保留原结果
     */
    suspend fun verifyCharacterName(
        candidateName: String,
        contexts: List<String>,
        knownRoster: List<String>
    ): String? = null

    /**
     * 称谓别名归并裁决（当书中存在多个同姓真名时，判断如“张道长”是否与某候选真名如“张道流”为同一人）。
     * @return 命中的候选真名，若不是同一人或无法确定则返回 null。
     */
    suspend fun matchTitleAliasToFullName(
        aliasName: String,
        aliasContexts: List<String>,
        candidates: List<Pair<String, List<String>>>
    ): String? = null

    suspend fun probeReady(): Boolean
    fun isModelLoadedInMemory(): Boolean = false
    fun release()
}

/** 外置 GGUF 模型文件头检视信息 */
@Serializable
data class GgufInspection(
    val isValid: Boolean,
    val fileName: String,
    val fileSizeMb: Long,
    val formatVersion: Int = 0,
    val tensorCount: Long = 0,
    val estimatedRamMb: Long = 0,
    val advice: String
)

/**
 * 零依赖 GGUF 二进制头检查器：验证用户导入的外部 .gguf 合法性并评估手机内存兼容性。
 */
object GgufHeaderInspector {
    private const val GGUF_MAGIC_LE = 0x46554747 // 'G','G','U','F'

    fun inspect(file: File): GgufInspection {
        if (!file.exists() || !file.isFile || file.length() < 24) {
            return GgufInspection(
                isValid = false,
                fileName = file.name,
                fileSizeMb = 0,
                advice = "文件不存在或不是有效的 GGUF 模型文件"
            )
        }
        val sizeMb = file.length() / (1024L * 1024L)
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val buf = ByteArray(24)
                raf.readFully(buf)
                val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                val magic = bb.int
                val version = bb.int
                val tensorCount = bb.long
                if (magic != GGUF_MAGIC_LE) {
                    return@runCatching GgufInspection(
                        isValid = false,
                        fileName = file.name,
                        fileSizeMb = sizeMb,
                        advice = "魔数校验失败，文件不是标准 GGUF 格式"
                    )
                }
                // 经验估算：Q4 量化权重 + 1024 上下文 KV Cache 约占文件大小的 1.35x + 160MB 运行开销
                val estRam = (sizeMb * 1.35 + 160).toLong()
                val advice = when {
                    estRam <= 750 -> "轻量级 GGUF（预计占内存 ~${estRam}MB），8GB 内存手机可稳妥运行"
                    estRam <= 1550 -> "中等体积 GGUF（预计占内存 ~${estRam}MB），推荐 12GB+ 内存手机或开启门控节省唤醒"
                    else -> "大体积模型（预计占内存 ~${estRam}MB），后台与阅读+MultiTTS同驻较易被杀，建议换用 0.5B~1.5B Q4"
                }
                GgufInspection(
                    isValid = true,
                    fileName = file.name,
                    fileSizeMb = sizeMb,
                    formatVersion = version,
                    tensorCount = tensorCount,
                    estimatedRamMb = estRam,
                    advice = advice
                )
            }
        }.getOrElse {
            GgufInspection(
                isValid = false,
                fileName = file.name,
                fileSizeMb = sizeMb,
                advice = "读取 GGUF 文件头失败: ${it.message}"
            )
        }
    }
}

/**
 * 纯离线端侧小 LLM 后端：
 *   1. 优先使用 App 内置的 llama.cpp 原生引擎（dev.ffmpegkit.llama）进程内直跑已导入的 .gguf 模型，零外部依赖无需 Termux；
 *   2. 若未导入 .gguf 文件，则回落连接本机 127.0.0.1:8080 (如 Termux / 本地 llama-server，支持 GBNF 语法约束)；
 *   3. 配合外层硬超时保证实时听书绝不卡音，离线人名复核/称谓归并则给予充足推理时间。
 */
class LocalLlamaServerBackend(
    private val endpointBaseUrl: String,
    private val ggufModelPath: String = "",
    timeoutMs: Long = 1000L
) : LocalLlmBackend {

    private val requestTimeoutMs = timeoutMs.coerceIn(300L, 5000L)
    private val inferenceMutex = Mutex()
    @Volatile
    private var embeddedModel: LlamaModel? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(350, TimeUnit.MILLISECONDS)
        .readTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(500, TimeUnit.MILLISECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    override fun isModelLoadedInMemory(): Boolean = embeddedModel?.isLoaded == true

    override suspend fun probeReady(): Boolean = withContext(Dispatchers.IO) {
        if (ggufModelPath.isNotBlank() && File(ggufModelPath).exists()) {
            if (ensureEmbeddedModelLoaded() != null) return@withContext true
        }
        val base = endpointBaseUrl.trimEnd('/')
        if (!isLoopbackUrl(base)) return@withContext false
        val req = Request.Builder().url("$base/health").get().build()
        runCatching {
            client.newCall(req).execute().use { resp -> resp.isSuccessful }
        }.getOrDefault(false)
    }

    override suspend fun chooseSpeaker(
        recentAnnotatedLines: List<String>,
        targetUtterance: String,
        candidates: List<Pair<String, String>>
    ): Pair<String, String>? = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext null

        val prompt = buildClosedChoicePrompt(recentAnnotatedLines, targetUtterance, candidates)
        val maxIdx = minOf(candidates.size, 9)
        val grammar = "root ::= [0-$maxIdx]"

        // 1. 优先使用内置 llama.cpp 进程内直跑已导入的 GGUF 模型
        if (ggufModelPath.isNotBlank() && File(ggufModelPath).exists()) {
            val out = completeEmbedded(
                systemPrompt = "你是中文小说对白角色裁判，只输出一位数字编号。",
                userPrompt = prompt,
                maxTokens = 4,
                callTimeoutMs = maxOf(requestTimeoutMs, 2500L)
            )
            val parsed = parseChoiceIndex(out, candidates)
            if (parsed != null) return@withContext parsed to "内置llama.cpp单选"
        }

        // 2. 回落本机离线 llama-server 回环端口（/completion 支持 GBNF grammar）
        val base = endpointBaseUrl.trimEnd('/')
        if (!isLoopbackUrl(base)) return@withContext null

        val bodyObj = buildJsonObject {
            put("prompt", prompt)
            put("n_predict", 4)
            put("temperature", 0.0)
            put("grammar", grammar)
            put("cache_prompt", true)
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url("$base/completion")
            .post(bodyObj.toString().toRequestBody(mediaType))
            .build()

        val rawText = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val respStr = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(respStr).jsonObject
                obj["content"]?.jsonPrimitive?.content
                    ?: obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
            }
        }.getOrNull() ?: return@withContext null

        val chosen = parseChoiceIndex(rawText, candidates) ?: return@withContext null
        chosen to "本地LLM单选"
    }

    override suspend fun verifyCharacterName(
        candidateName: String,
        contexts: List<String>,
        knownRoster: List<String>
    ): String? = withContext(Dispatchers.IO) {
        val cleanName = candidateName.trim()
        if (cleanName.isEmpty()) return@withContext null
        val prompt = buildNameVerificationPrompt(cleanName, contexts, knownRoster)

        // 1. 优先内置 llama.cpp 进程内推理
        if (ggufModelPath.isNotBlank() && File(ggufModelPath).exists()) {
            val out = completeEmbedded(
                systemPrompt = "你是中文小说人名校对器，只输出 KEEP、DROP 或 FIX:真实人名，不要解释。",
                userPrompt = prompt,
                maxTokens = 16,
                callTimeoutMs = 15_000L
            )
            val parsed = parseNameVerificationReply(out, cleanName)
            if (parsed != null) return@withContext parsed
        }

        // 2. 本机回环 llama-server /completion
        val base = endpointBaseUrl.trimEnd('/')
        if (!isLoopbackUrl(base)) return@withContext null

        val bodyObj = buildJsonObject {
            put("prompt", prompt)
            put("n_predict", 16)
            put("temperature", 0.0)
            put("cache_prompt", true)
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url("$base/completion")
            .post(bodyObj.toString().toRequestBody(mediaType))
            .build()

        val rawText = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val respStr = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(respStr).jsonObject
                obj["content"]?.jsonPrimitive?.content
                    ?: obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
            }
        }.getOrNull() ?: return@withContext null

        parseNameVerificationReply(rawText, cleanName)
    }

    override suspend fun matchTitleAliasToFullName(
        aliasName: String,
        aliasContexts: List<String>,
        candidates: List<Pair<String, List<String>>>
    ): String? = withContext(Dispatchers.IO) {
        val cleanAlias = aliasName.trim()
        if (cleanAlias.isEmpty() || candidates.isEmpty()) return@withContext null
        val candidateNames = candidates.map { it.first }
        val prompt = buildTitleAliasMatchPrompt(cleanAlias, aliasContexts, candidates)

        // 1. 优先内置 llama.cpp 进程内推理
        if (ggufModelPath.isNotBlank() && File(ggufModelPath).exists()) {
            val out = completeEmbedded(
                systemPrompt = "你是中文小说人物同指判定助手，只输出匹配的候选人名、编号或 NONE，不要解释。",
                userPrompt = prompt,
                maxTokens = 16,
                callTimeoutMs = 15_000L
            )
            val parsed = parseTitleAliasMatchReply(out, candidateNames)
            if (parsed != null) return@withContext parsed.takeIf { it != "NONE" }
        }

        // 2. 本机回环 llama-server /completion
        val base = endpointBaseUrl.trimEnd('/')
        if (!isLoopbackUrl(base)) return@withContext null

        val bodyObj = buildJsonObject {
            put("prompt", prompt)
            put("n_predict", 16)
            put("temperature", 0.0)
            put("cache_prompt", true)
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url("$base/completion")
            .post(bodyObj.toString().toRequestBody(mediaType))
            .build()

        val rawText = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val respStr = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(respStr).jsonObject
                obj["content"]?.jsonPrimitive?.content
                    ?: obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
            }
        }.getOrNull() ?: return@withContext null

        parseTitleAliasMatchReply(rawText, candidateNames)?.takeIf { it != "NONE" }
    }

    override fun release() {
        val model = embeddedModel
        embeddedModel = null
        if (model != null) {
            try {
                Llama.releaseModel(model)
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun ensureEmbeddedModelLoaded(): LlamaModel? {
        embeddedModel?.takeIf { it.isLoaded }?.let { return it }
        if (ggufModelPath.isBlank()) return null
        val file = File(ggufModelPath)
        if (!file.exists() || !file.isFile) return null
        return inferenceMutex.withLock {
            embeddedModel?.takeIf { it.isLoaded }?.let { return@withLock it }
            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            val loaded = try {
                Llama.loadModel(
                    modelPath = file.absolutePath,
                    config = LlamaConfig(
                        contextSize = 1024,
                        threads = threads,
                        temperature = 0.0f
                    )
                )
            } catch (_: Throwable) {
                null
            }
            if (loaded != null && loaded.isLoaded) {
                embeddedModel = loaded
                loaded
            } else {
                null
            }
        }
    }

    private suspend fun completeEmbedded(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        callTimeoutMs: Long
    ): String? {
        ensureEmbeddedModelLoaded() ?: return null
        return inferenceMutex.withLock {
            val active = embeddedModel?.takeIf { it.isLoaded } ?: return@withLock null
            withTimeoutOrNull(callTimeoutMs) {
                try {
                    Llama.complete(
                        model = active,
                        prompt = userPrompt,
                        systemPrompt = systemPrompt,
                        maxTokens = maxTokens
                    ).text
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }

    companion object {
        internal fun buildClosedChoicePrompt(
            recentAnnotatedLines: List<String>,
            targetUtterance: String,
            candidates: List<Pair<String, String>>
        ): String {
            val sb = StringBuilder(512)
            sb.append("你是中文小说对白角色裁判。请根据上下文语气与人物关系，判断最后一句对白是谁说的。\n")
            sb.append("候选人：0=未知")
            candidates.take(9).forEachIndexed { idx, (name, genderLabel) ->
                sb.append("，").append(idx + 1).append('=').append(name).append('(').append(genderLabel).append(')')
            }
            sb.append("\n前文：\n")
            for (line in recentAnnotatedLines.takeLast(8)) {
                sb.append(line.take(120)).append('\n')
            }
            sb.append("待判定对白：「").append(targetUtterance.take(140)).append("」\n")
            sb.append("只输出一位数字编号：")
            return sb.toString()
        }

        internal fun buildNameVerificationPrompt(
            candidateName: String,
            contexts: List<String>,
            knownRoster: List<String>
        ): String {
            val sb = StringBuilder(384)
            sb.append("你是中文小说人名校对器。判断候选词是否为准确人名，尤其注意是否误吞了末尾动词（如「杨间道」实际应为「杨间」）。\n")
            if (knownRoster.isNotEmpty()) {
                sb.append("本书高频主要角色：").append(knownRoster.take(20).joinToString("、")).append('\n')
            }
            sb.append("候选词：").append(candidateName).append('\n')
            val ctxPreview = contexts.take(2).joinToString(" | ") { it.take(80) }
            if (ctxPreview.isNotBlank()) {
                sb.append("上下文：").append(ctxPreview).append('\n')
            }
            sb.append("只输出以下三种之一，不要解释：\nKEEP\nDROP\nFIX:真实人名\n结果：")
            return sb.toString()
        }

        internal fun parseNameVerificationReply(raw: String?, originalName: String): String? {
            val line = raw?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() } ?: return null
            val upper = line.uppercase()
            if (upper.startsWith("KEEP")) return "KEEP"
            if (upper.startsWith("DROP")) return "DROP"
            if (upper.startsWith("FIX:") || line.startsWith("FIX：")) {
                val fixed = line.substringAfter(':').substringAfter('：')
                    .replace(Regex("""[^\u4E00-\u9FFFa-zA-Z0-9·]"""), "")
                    .trim()
                if (fixed == originalName) return "KEEP"
                if (fixed.length in 2..6) {
                    return "FIX:$fixed"
                }
            }
            if (line.contains("不是人名") || line.contains("非人名") || line.contains("建议删除")) {
                return "DROP"
            }
            return null
        }

        internal fun buildTitleAliasMatchPrompt(
            aliasName: String,
            aliasContexts: List<String>,
            candidates: List<Pair<String, List<String>>>
        ): String {
            val sb = StringBuilder()
            sb.append("你是中文小说人物同指判定助手。请判断称谓「").append(aliasName).append("」是否与下方某个真实人名是同一人。\n")
            if (aliasContexts.isNotEmpty()) {
                sb.append("「").append(aliasName).append("」例句：")
                    .append(aliasContexts.take(2).joinToString(" | ") { it.take(70) }).append("\n")
            }
            sb.append("候选真实人名：\n")
            candidates.forEachIndexed { idx, (name, ctxs) ->
                sb.append("${idx + 1}. $name")
                if (ctxs.isNotEmpty()) {
                    sb.append("（例句：").append(ctxs.first().take(60)).append("）")
                }
                sb.append("\n")
            }
            sb.append("若确定是同一人，只输出对应人名或编号；若不是同一人或不确定，只输出 NONE：\n结果：")
            return sb.toString()
        }

        internal fun parseTitleAliasMatchReply(raw: String?, candidateNames: List<String>): String? {
            val line = raw?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() } ?: return null
            val upper = line.uppercase()
            if (upper.startsWith("NONE") || line.contains("不确定") || line.contains("不是同一人") || line.contains("无匹配")) {
                return "NONE"
            }
            // 直接命中候选人名
            candidateNames.firstOrNull { line.contains(it) }?.let { return it }
            // 命中编号 1..N
            val digit = line.firstOrNull { it in '1'..'9' }
            if (digit != null) {
                val idx = digit - '1'
                if (idx in candidateNames.indices) return candidateNames[idx]
            }
            return null
        }

        internal fun parseChoiceIndex(raw: String?, candidates: List<Pair<String, String>>): String? {
            if (raw.isNullOrBlank()) return null
            val digit = raw.trim().firstOrNull { it in '0'..'9' } ?: return null
            val idx = digit - '0'
            if (idx <= 0 || idx > candidates.size) return null
            return candidates[idx - 1].first
        }

        private fun isLoopbackUrl(url: String): Boolean {
            return url.startsWith("http://127.0.0.1") ||
                url.startsWith("http://localhost") ||
                url.startsWith("https://127.0.0.1") ||
                url.startsWith("https://localhost")
        }
    }
}
