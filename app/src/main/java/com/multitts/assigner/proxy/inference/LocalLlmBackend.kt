package com.multitts.assigner.proxy.inference

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.engine.BookChapterLocator
import com.multitts.assigner.engine.ChapterReadMode
import com.multitts.assigner.engine.LocatedChapter
import com.multitts.assigner.engine.SmallModelVerifyOptions
import com.multitts.assigner.proxy.attribution.CorrectionLearningEngine
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.rules.NoiseAction
import com.multitts.assigner.proxy.rules.ScriptCleanDirective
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
 * 端侧小模型回读原文章节后给出的综合人物体检裁决。
 */
data class ChapterRoleAuditVerdict(
    val nameAction: String = "KEEP", // "KEEP" | "DROP" | "FIX:<真实人名>"
    val mergeTarget: String? = null, // 若与已知真名为同一人，返回目标人名
    val gender: Gender? = null,      // MALE / FEMALE / null(不改)
    val ageGroup: AgeGroup? = null,  // CHILD / YOUNG / MATURE / ELDER / null(不改)
    val needMoreContext: Boolean = false // AI 判断当前片段线索不足，请求自动扩大到整章
)

/**
 * 批量对白归属推理条目（供离线全书剧本预标注等块级上下文批处理场景使用）。
 */
data class BatchDialogueQuery(
    val index: Int,
    val utterance: String,
    val isThought: Boolean = false,
    val previousSpeakerHint: String? = null
)

/**
 * 增强档端侧小参数 LLM 封闭单选后端接口。
 */
interface LocalLlmBackend {
    /** 动态热更新实时与离线/后台推理超时（毫秒），不重载已驻留内存的模型 */
    fun updateTimeouts(realtimeTimeoutMs: Long, offlineTimeoutMs: Long) {}

    /**
     * 基于近期上下文与编号候选池，从候选角色中选择最可能说出 targetUtterance 的人物。
     * @return Pair(选中的角色名, 依据简述)；不可用或超时返回 null 交由状态机安全降级。
     */
    suspend fun chooseSpeaker(
        recentAnnotatedLines: List<String>,
        targetUtterance: String,
        candidates: List<Pair<String, String>>,
        currentParagraph: String? = null,
        allowBlockForLock: Boolean = true,
        fewShotExamples: List<CorrectionLearningEngine.FewShotCorrectionExample> = emptyList()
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

    /**
     * 回到定位到的原文章节进行通读与综合判断（吞字净化 + 称谓真名归并 + 性别/年龄段纠偏）。
     */
    suspend fun auditRoleInChapter(
        roleName: String,
        chapter: LocatedChapter,
        knownRoster: List<String>,
        titleCandidates: List<String>,
        options: SmallModelVerifyOptions
    ): ChapterRoleAuditVerdict? = null

    /**
     * 灰色可疑广告/非正文片段三态复核：
     *   - 返回 KEEP：明确属于小说剧情/对话/描写，保留原文；
     *   - 返回 SKIP：整段均为盗版广告、网址推广、作者感言、求票或感谢打赏，整段跳过；
     *   - 返回 TRIM：段内夹杂局部广告/感谢尾巴，返回待删子串（经原文存在性校验）或删减后正文；
     *   - 返回 null：模型不可用、正忙或超时，交由调用方保守放行。
     */
    suspend fun judgeNoiseParagraph(
        paragraph: String,
        suspectReason: String = "",
        contextBefore: List<String> = emptyList(),
        contextAfter: List<String> = emptyList(),
        allowBlockForLock: Boolean = true,
        lowPriority: Boolean = false,
        timeoutMs: Long = 10_000L
    ): ScriptCleanDirective? = null

    /**
     * 批量对白归属推理：对同一上下文片段内的多条待裁决句返回 `index -> Pair(角色名, 依据简述)`。
     * 默认回退为逐条调用 [chooseSpeaker]；支持批处理的后端可复用上下文一次解码多句。
     */
    suspend fun chooseSpeakersBatch(
        items: List<BatchDialogueQuery>,
        recentAnnotatedLines: List<String>,
        candidates: List<Pair<String, String>>,
        contextAfter: List<String> = emptyList(),
        allowBlockForLock: Boolean = true,
        lowPriority: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onProgressPulse: (() -> Unit)? = null
    ): Map<Int, Pair<String, String>> {
        if (items.isEmpty() || candidates.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Int, Pair<String, String>>(items.size)
        val rolling = recentAnnotatedLines.toMutableList()
        for (item in items) {
            if (isCancelled()) break
            onProgressPulse?.invoke()
            val ctx = if (!item.previousSpeakerHint.isNullOrBlank()) {
                (rolling + "前句说话人:${item.previousSpeakerHint}").takeLast(6)
            } else {
                rolling.takeLast(6)
            }
            val picked = chooseSpeaker(
                recentAnnotatedLines = ctx,
                targetUtterance = item.utterance,
                candidates = candidates,
                allowBlockForLock = allowBlockForLock
            )
            if (picked != null) {
                result[item.index] = picked
                val tag = if (item.isThought) "心理" else "对话"
                rolling.add("[${picked.first}($tag)] ${item.utterance.take(90)}")
            }
        }
        return result
    }

    suspend fun probeReady(): Boolean
    fun isModelLoadedInMemory(): Boolean = false
    fun lastLoadError(): String? = null
    fun lastLoadMs(): Long = 0L
    fun lastInferenceMs(): Long = 0L
    fun resetLoadFailureCircuitBreaker() {}
    suspend fun runSelfTest(): LlmSelfTestResult = LlmSelfTestResult(
        ok = probeReady(),
        errorDetail = lastLoadError()
    )
    fun release()
}

/** 端侧 LLM 一键实测推理诊断结果 */
@Serializable
data class LlmSelfTestResult(
    val ok: Boolean,
    val loadMs: Long = 0L,
    val inferMs: Long = 0L,
    val rawOutput: String = "",
    val parsedSpeaker: String = "",
    val compatPatched: Boolean = false,
    val compatMessage: String = "",
    val errorDetail: String? = null
)

/** 外置 GGUF 模型文件头检视信息 */
@Serializable
data class GgufInspection(
    val isValid: Boolean,
    val fileName: String,
    val fileSizeMb: Long,
    val formatVersion: Int = 0,
    val tensorCount: Long = 0,
    val estimatedRamMb: Long = 0,
    val advice: String,
    val architecture: String = "",
    val modelName: String = "",
    val blockCount: Int = 0,
    val needsCompatPatch: Boolean = false,
    val compatSummary: String = ""
)

/**
 * 零依赖 GGUF 二进制头检查器：深度解析外部 .gguf 合法性、架构、张量布局与内存兼容性。
 */
object GgufHeaderInspector {
    fun inspect(file: File): GgufInspection = GgufCompatPatcher.inspectDeep(file)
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
    timeoutMs: Long = 1000L,
    offlineTimeoutMs: Long = 30_000L,
    private val onActivityPulse: (() -> Unit)? = null
) : LocalLlmBackend {

    @Volatile
    private var realtimeTimeoutMs: Long = timeoutMs.coerceIn(MIN_REALTIME_TIMEOUT_MS, MAX_REALTIME_TIMEOUT_MS)

    @Volatile
    private var offlineTimeoutMs: Long = offlineTimeoutMs.coerceIn(MIN_OFFLINE_TIMEOUT_MS, MAX_OFFLINE_TIMEOUT_MS)

    private val inferenceMutex = Mutex()
    @Volatile
    private var embeddedModel: LlamaModel? = null
    @Volatile
    private var pendingRelease: Boolean = false
    @Volatile
    private var lastErrorMessage: String? = null
    @Volatile
    private var failedFileFingerprint: String? = null
    @Volatile
    private var lastLoadDurationMs: Long = 0L
    @Volatile
    private var lastInferDurationMs: Long = 0L
    @Volatile
    private var lastCompatPatchNotice: String = ""

    private val client = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .writeTimeout(1000, TimeUnit.MILLISECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    override fun updateTimeouts(realtimeTimeoutMs: Long, offlineTimeoutMs: Long) {
        this.realtimeTimeoutMs = realtimeTimeoutMs.coerceIn(MIN_REALTIME_TIMEOUT_MS, MAX_REALTIME_TIMEOUT_MS)
        this.offlineTimeoutMs = offlineTimeoutMs.coerceIn(MIN_OFFLINE_TIMEOUT_MS, MAX_OFFLINE_TIMEOUT_MS)
    }

    internal fun currentRealtimeTimeoutMs(): Long = realtimeTimeoutMs

    internal fun currentOfflineTimeoutMs(): Long = offlineTimeoutMs

    override fun isModelLoadedInMemory(): Boolean = embeddedModel?.isLoaded == true

    override fun lastLoadError(): String? = lastErrorMessage

    override fun lastLoadMs(): Long = lastLoadDurationMs

    override fun lastInferenceMs(): Long = lastInferDurationMs

    override fun resetLoadFailureCircuitBreaker() {
        failedFileFingerprint = null
        lastErrorMessage = null
    }

    override suspend fun probeReady(): Boolean = withContext(Dispatchers.IO) {
        if (ggufModelPath.isNotBlank()) {
            val f = File(ggufModelPath)
            if (f.exists()) {
                if (ensureEmbeddedModelLoaded() != null) return@withContext true
            } else {
                lastErrorMessage = "已配置的 GGUF 模型文件不存在：${f.name}"
            }
        }
        val base = endpointBaseUrl.trimEnd('/')
        if (!isLoopbackUrl(base)) return@withContext false
        val req = Request.Builder().url("$base/health").get().build()
        runCatching {
            client.newCall(req).execute().use { resp -> resp.isSuccessful }
        }.getOrDefault(false)
    }

    override suspend fun runSelfTest(): LlmSelfTestResult = withContext(Dispatchers.IO) {
        resetLoadFailureCircuitBreaker()
        lastCompatPatchNotice = ""
        val hasGguf = ggufModelPath.isNotBlank() && File(ggufModelPath).exists()
        var patched = false
        var patchMsg = ""
        if (hasGguf) {
            val file = File(ggufModelPath)
            val preInspect = GgufCompatPatcher.inspectDeep(file)
            if (!preInspect.isValid) {
                lastErrorMessage = preInspect.advice
                return@withContext LlmSelfTestResult(ok = false, errorDetail = preInspect.advice)
            }
            if (preInspect.needsCompatPatch) {
                val patchRes = GgufCompatPatcher.ensureEngineCompatible(file)
                if (!patchRes.success) {
                    lastErrorMessage = patchRes.message
                    return@withContext LlmSelfTestResult(ok = false, errorDetail = patchRes.message)
                }
                patched = patchRes.patched
                patchMsg = patchRes.message
                lastCompatPatchNotice = patchRes.message
            }
        }
        val tLoad0 = System.currentTimeMillis()
        val ready = probeReady()
        val loadCost = if (lastLoadDurationMs > 0L) lastLoadDurationMs else (System.currentTimeMillis() - tLoad0)
        if (!ready) {
            return@withContext LlmSelfTestResult(
                ok = false,
                loadMs = loadCost,
                compatPatched = patched,
                compatMessage = patchMsg,
                errorDetail = lastErrorMessage ?: "内置引擎加载失败且本机 $endpointBaseUrl 无响应"
            )
        }
        val tInf0 = System.currentTimeMillis()
        val candidates = listOf("林深" to "男", "苏晴" to "女")
        val picked = chooseSpeaker(
            recentAnnotatedLines = listOf("苏晴翻开调查卷宗，眉头微微皱起。"),
            targetUtterance = "记录显示现场的时间线有几处对不上，你那边查到什么线索了吗？",
            candidates = candidates,
            currentParagraph = "“记录显示现场的时间线有几处对不上，你那边查到什么线索了吗？”",
            allowBlockForLock = true
        )
        val inferCost = System.currentTimeMillis() - tInf0
        lastInferDurationMs = inferCost
        if (picked != null) {
            LlmSelfTestResult(
                ok = true,
                loadMs = loadCost,
                inferMs = inferCost,
                rawOutput = "${picked.first} (${picked.second})",
                parsedSpeaker = picked.first,
                compatPatched = patched,
                compatMessage = patchMsg.ifBlank { lastCompatPatchNotice }
            )
        } else {
            LlmSelfTestResult(
                ok = false,
                loadMs = loadCost,
                inferMs = inferCost,
                compatPatched = patched,
                compatMessage = patchMsg.ifBlank { lastCompatPatchNotice },
                errorDetail = lastErrorMessage ?: "模型已加载但推理未返回有效选项，请检查模型格式或增大超时限制"
            )
        }
    }

    override suspend fun chooseSpeaker(
        recentAnnotatedLines: List<String>,
        targetUtterance: String,
        candidates: List<Pair<String, String>>,
        currentParagraph: String?,
        allowBlockForLock: Boolean,
        fewShotExamples: List<CorrectionLearningEngine.FewShotCorrectionExample>
    ): Pair<String, String>? = withContext(Dispatchers.IO) {
        val prompt = buildClosedChoicePrompt(
            recentAnnotatedLines = recentAnnotatedLines,
            targetUtterance = targetUtterance,
            candidates = candidates,
            currentParagraph = currentParagraph,
            fewShotExamples = fewShotExamples
        )
        val maxIdx = minOf(candidates.size + 1, 9)
        val grammar = "root ::= [0-$maxIdx]"

        // 1. 优先使用内置 llama.cpp 进程内直跑已导入的 GGUF 专项/通用模型
        if (ggufModelPath.isNotBlank() && File(ggufModelPath).exists()) {
            val isSpecialist = isSpecialistDialogueModel(ggufModelPath)
            val mayThink = mayEmitThinkingChain(ggufModelPath)
            val adaptedPrompt = if (mayThink && !prompt.endsWith("/no_think")) {
                "$prompt\n/no_think"
            } else {
                prompt
            }
            val maxTok = when {
                isSpecialist -> 4
                mayThink -> 160
                else -> 16
            }
            val out = completeEmbedded(
                systemPrompt = DIALOGUE_SYSTEM_PROMPT,
                userPrompt = adaptedPrompt,
                maxTokens = maxTok,
                callTimeoutMs = if (allowBlockForLock) offlineTimeoutMs else realtimeTimeoutMs,
                allowBlockForLock = allowBlockForLock
            )
            val parsed = parseChoiceIndex(stripThinkingContent(out), candidates)
            if (parsed != null) {
                val tag = if (isSpecialist) "内置llama.cpp专项单选" else "内置llama.cpp自适应单选"
                return@withContext parsed to tag
            }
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

        val httpTimeoutMs = if (allowBlockForLock) offlineTimeoutMs else realtimeTimeoutMs
        val rawText = runCatching {
            val callClient = client.newBuilder()
                .readTimeout(httpTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
            callClient.newCall(req).execute().use { resp ->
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
                callTimeoutMs = offlineTimeoutMs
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
            val callClient = client.newBuilder()
                .readTimeout(offlineTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
            callClient.newCall(req).execute().use { resp ->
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
                callTimeoutMs = offlineTimeoutMs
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
            val callClient = client.newBuilder()
                .readTimeout(offlineTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
            callClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val respStr = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(respStr).jsonObject
                obj["content"]?.jsonPrimitive?.content
                    ?: obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
            }
        }.getOrNull() ?: return@withContext null

        parseTitleAliasMatchReply(rawText, candidateNames)?.takeIf { it != "NONE" }
    }

    override suspend fun auditRoleInChapter(
        roleName: String,
        chapter: LocatedChapter,
        knownRoster: List<String>,
        titleCandidates: List<String>,
        options: SmallModelVerifyOptions
    ): ChapterRoleAuditVerdict? = withContext(Dispatchers.IO) {
        val cleanName = roleName.trim()
        if (cleanName.isEmpty()) return@withContext null

        suspend fun runFullChapterPass(): ChapterRoleAuditVerdict? {
            val chunks = BookChapterLocator.chunkFullChapter(
                fullText = chapter.fullText,
                chunkSize = 1500,
                overlap = 160,
                maxChunks = 4
            )
            val clueNotes = mutableListOf<String>()
            chunks.forEachIndexed { idx, chunk ->
                val cluePrompt = buildChapterChunkCluePrompt(cleanName, chapter.chapterTitle, idx + 1, chunks.size, chunk)
                val note = runSingleCompletion(
                    systemPrompt = "你是中文小说人物线索提取器，用一句话总结该段中关于目标人物的真名、称谓、性别与年龄线索，无则输出NONE。",
                    userPrompt = cluePrompt,
                    maxTokens = 48,
                    callTimeoutMs = offlineTimeoutMs
                )?.trim()
                if (!note.isNullOrBlank() && !note.uppercase().startsWith("NONE")) {
                    clueNotes.add("第${idx + 1}段线索：${note.take(80)}")
                }
            }
            val sb = StringBuilder()
            if (clueNotes.isNotEmpty()) {
                sb.append("【整章分段通读线索】\n")
                clueNotes.forEach { sb.append(it).append('\n') }
                sb.append("\n【角色核心原文片段】\n")
            }
            sb.append(chapter.focusedWindow.take(1100))
            val prompt = buildChapterRoleAuditPrompt(
                roleName = cleanName,
                chapterTitle = chapter.chapterTitle,
                excerpt = sb.toString(),
                knownRoster = knownRoster,
                titleCandidates = titleCandidates,
                options = options,
                allowRequestMore = false
            )
            val raw = runSingleCompletion(
                systemPrompt = "你是中文小说配音人物校对助手。严格按要求的键值行输出，不要多余解释。",
                userPrompt = prompt,
                maxTokens = 56,
                callTimeoutMs = offlineTimeoutMs
            ) ?: return null
            return parseChapterRoleAuditReply(
                raw = raw,
                originalName = cleanName,
                knownRoster = knownRoster,
                titleCandidates = titleCandidates,
                options = options
            )
        }

        if (options.readMode == ChapterReadMode.FULL_CHAPTER && chapter.fullText.length > 1800) {
            return@withContext runFullChapterPass()
        }

        val canExpandToFull = chapter.fullText.length > chapter.focusedWindow.length + 300
        val prompt = buildChapterRoleAuditPrompt(
            roleName = cleanName,
            chapterTitle = chapter.chapterTitle,
            excerpt = chapter.focusedWindow.take(1700),
            knownRoster = knownRoster,
            titleCandidates = titleCandidates,
            options = options,
            allowRequestMore = canExpandToFull
        )
        val raw = runSingleCompletion(
            systemPrompt = "你是中文小说配音人物校对助手。严格按要求的键值行输出，不要多余解释。",
            userPrompt = prompt,
            maxTokens = 56,
            callTimeoutMs = offlineTimeoutMs
        ) ?: return@withContext null

        val firstVerdict = parseChapterRoleAuditReply(
            raw = raw,
            originalName = cleanName,
            knownRoster = knownRoster,
            titleCandidates = titleCandidates,
            options = options
        ) ?: return@withContext null

        // 若 AI 主动判断当前片段线索不足（MORE: YES），自动扩大到整章分段通读
        if (firstVerdict.needMoreContext && canExpandToFull) {
            return@withContext runFullChapterPass() ?: firstVerdict
        }
        firstVerdict
    }

    override suspend fun judgeNoiseParagraph(
        paragraph: String,
        suspectReason: String,
        contextBefore: List<String>,
        contextAfter: List<String>,
        allowBlockForLock: Boolean,
        lowPriority: Boolean,
        timeoutMs: Long
    ): ScriptCleanDirective? = withContext(Dispatchers.IO) {
        val target = paragraph.trim()
        if (target.isEmpty()) return@withContext null
        val prompt = buildNoiseJudgePrompt(target, suspectReason, contextBefore, contextAfter)
        val sysPrompt = "你是中文网文听书清洗裁判，只输出一行结果：KEEP、SKIP 或 DEL:待删子串（多处用||分隔），禁止解释。"

        val effectiveTimeoutMs = timeoutMs.coerceIn(MIN_REALTIME_TIMEOUT_MS, MAX_OFFLINE_TIMEOUT_MS)

        // 1. 优先内置 llama.cpp 进程内推理
        if (ggufModelPath.isNotBlank() && File(ggufModelPath).exists()) {
            val out = completeEmbedded(
                systemPrompt = sysPrompt,
                userPrompt = prompt,
                maxTokens = 64,
                callTimeoutMs = effectiveTimeoutMs,
                allowBlockForLock = allowBlockForLock,
                lowPriority = lowPriority
            )
            if (out != null) {
                return@withContext parseNoiseJudgeReply(out, target)
            }
            if (!allowBlockForLock) return@withContext null
        }

        // 2. 本机回环 llama-server /completion
        val base = endpointBaseUrl.trimEnd('/')
        if (!isLoopbackUrl(base)) return@withContext null
        val bodyObj = buildJsonObject {
            put("prompt", "$sysPrompt\n$prompt")
            put("n_predict", 64)
            put("temperature", 0.0)
            put("cache_prompt", true)
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url("$base/completion")
            .post(bodyObj.toString().toRequestBody(mediaType))
            .build()
        val raw = runCatching {
            val extendedClient = client.newBuilder()
                .readTimeout(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
            extendedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val respStr = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(respStr).jsonObject
                obj["content"]?.jsonPrimitive?.content
                    ?: obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
            }
        }.getOrNull() ?: return@withContext null
        parseNoiseJudgeReply(raw, target)
    }

    private suspend fun runSingleCompletion(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        callTimeoutMs: Long
    ): String? {
        if (ggufModelPath.isNotBlank() && File(ggufModelPath).exists()) {
            val out = completeEmbedded(
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = maxTokens,
                callTimeoutMs = callTimeoutMs
            )
            if (out != null) return out
        }
        val base = endpointBaseUrl.trimEnd('/')
        if (!isLoopbackUrl(base)) return null
        val bodyObj = buildJsonObject {
            put("prompt", "$systemPrompt\n$userPrompt")
            put("n_predict", maxTokens)
            put("temperature", 0.0)
            put("cache_prompt", true)
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url("$base/completion")
            .post(bodyObj.toString().toRequestBody(mediaType))
            .build()
        return runCatching {
            val extendedClient = client.newBuilder()
                .readTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
            extendedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val respStr = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(respStr).jsonObject
                obj["content"]?.jsonPrimitive?.content
                    ?: obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
            }
        }.getOrNull()
    }

    override fun release() {
        pendingRelease = true
        // 若当前无推理持锁则立即释放；若 JNI 正在执行中则交由推理结束时的 finally 安全释放，杜绝并发野指针风险
        if (inferenceMutex.tryLock()) {
            try {
                releaseEmbeddedLocked()
            } finally {
                inferenceMutex.unlock()
            }
        }
    }

    private fun releaseEmbeddedLocked() {
        val model = embeddedModel
        embeddedModel = null
        if (model != null) {
            try {
                Llama.releaseModel(model)
            } catch (_: Throwable) {
            }
        }
    }

    override suspend fun chooseSpeakersBatch(
        items: List<BatchDialogueQuery>,
        recentAnnotatedLines: List<String>,
        candidates: List<Pair<String, String>>,
        contextAfter: List<String>,
        allowBlockForLock: Boolean,
        lowPriority: Boolean,
        isCancelled: () -> Boolean,
        onProgressPulse: (() -> Unit)?
    ): Map<Int, Pair<String, String>> = withContext(Dispatchers.IO) {
        if (items.isEmpty() || candidates.isEmpty() || isCancelled()) return@withContext emptyMap()
        onActivityPulse?.invoke()
        val hasGguf = ggufModelPath.isNotBlank() && File(ggufModelPath).exists()
        val result = LinkedHashMap<Int, Pair<String, String>>(items.size)

        // 专项微调模型（按单句单数字 Prompt 分布训练）：共享热模型逐条串行推进（保持最高准确率）
        if (hasGguf && isSpecialistDialogueModel(ggufModelPath)) {
            val rolling = recentAnnotatedLines.toMutableList()
            var consecutiveNulls = 0
            for (item in items) {
                if (isCancelled()) break
                onProgressPulse?.invoke()
                onActivityPulse?.invoke()
                val ctx = if (!item.previousSpeakerHint.isNullOrBlank()) {
                    (rolling + "前句说话人:${item.previousSpeakerHint}").takeLast(6)
                } else {
                    rolling.takeLast(6)
                }
                val prompt = buildClosedChoicePrompt(
                    recentAnnotatedLines = ctx,
                    targetUtterance = item.utterance,
                    candidates = candidates
                )
                val out = completeEmbedded(
                    systemPrompt = DIALOGUE_SYSTEM_PROMPT,
                    userPrompt = prompt,
                    maxTokens = 4,
                    callTimeoutMs = if (allowBlockForLock) offlineTimeoutMs else realtimeTimeoutMs,
                    allowBlockForLock = allowBlockForLock,
                    lowPriority = lowPriority
                )
                val picked = parseChoiceIndex(stripThinkingContent(out), candidates)
                if (picked != null) {
                    consecutiveNulls = 0
                    result[item.index] = picked to "内置llama.cpp专项批量"
                    val tag = if (item.isThought) "心理" else "对话"
                    rolling.add("[$picked($tag)] ${item.utterance.take(90)}")
                } else {
                    consecutiveNulls++
                    if (consecutiveNulls >= 3 && !isModelLoadedInMemory()) {
                        break
                    }
                }
            }
            return@withContext result
        }

        // 通用大/中模型（如 Qwen3.5-2B/4B、Qwen3-4B-Instruct）：同一片段打包一次推理，显著节省预填开销
        val mayThink = hasGguf && mayEmitThinkingChain(ggufModelPath)
        val batchPrompt = buildBatchClosedChoicePrompt(
            items = items,
            recentAnnotatedLines = recentAnnotatedLines,
            candidates = candidates,
            contextAfter = contextAfter,
            appendNoThink = mayThink
        )
        onProgressPulse?.invoke()
        val rawBatch = if (hasGguf) {
            completeEmbedded(
                systemPrompt = BATCH_DIALOGUE_SYSTEM_PROMPT,
                userPrompt = batchPrompt,
                maxTokens = if (mayThink) 220 else (items.size * 10 + 16).coerceIn(32, 96),
                callTimeoutMs = if (allowBlockForLock) offlineTimeoutMs else realtimeTimeoutMs,
                allowBlockForLock = allowBlockForLock,
                lowPriority = lowPriority
            )
        } else {
            val base = endpointBaseUrl.trimEnd('/')
            if (isLoopbackUrl(base)) {
                runSingleCompletion(
                    systemPrompt = BATCH_DIALOGUE_SYSTEM_PROMPT,
                    userPrompt = batchPrompt,
                    maxTokens = (items.size * 10 + 24).coerceIn(48, 128),
                    callTimeoutMs = if (allowBlockForLock) offlineTimeoutMs else realtimeTimeoutMs
                )
            } else null
        }

        val parsedMap = parseBatchChoiceReplies(rawBatch, items, candidates)
        parsedMap.forEach { (idx, speaker) ->
            result[idx] = speaker to if (hasGguf) "内置llama.cpp块级批注" else "本地LLM块级批注"
        }

        // 若少数句子被截断或未严格按行输出，仅在模型仍健康且未取消时对缺漏条目单句补齐
        if (result.size < items.size && !isCancelled() && (!hasGguf || isModelLoadedInMemory())) {
            val rolling = recentAnnotatedLines.toMutableList()
            var consecutiveFallbackFails = 0
            for (item in items) {
                if (isCancelled()) break
                val existing = result[item.index]
                if (existing != null) {
                    val tag = if (item.isThought) "心理" else "对话"
                    rolling.add("[${existing.first}($tag)] ${item.utterance.take(90)}")
                    continue
                }
                onProgressPulse?.invoke()
                onActivityPulse?.invoke()
                val single = chooseSpeaker(
                    recentAnnotatedLines = rolling.takeLast(6),
                    targetUtterance = item.utterance,
                    candidates = candidates,
                    allowBlockForLock = allowBlockForLock
                )
                if (single != null) {
                    consecutiveFallbackFails = 0
                    result[item.index] = single
                    val tag = if (item.isThought) "心理" else "对话"
                    rolling.add("[${single.first}($tag)] ${item.utterance.take(90)}")
                } else {
                    consecutiveFallbackFails++
                    if (consecutiveFallbackFails >= 2) {
                        // 连续单句补齐失败（如模型异常或超时），及时收手避免同批次反复空耗
                        break
                    }
                }
            }
        }
        result
    }

    private fun fileFingerprint(file: File): String =
        "${file.absolutePath}|${file.length()}|${file.lastModified()}"

    private suspend fun ensureEmbeddedModelLoaded(): LlamaModel? {
        if (pendingRelease) return null
        embeddedModel?.takeIf { it.isLoaded }?.let { return it }
        if (ggufModelPath.isBlank()) return null
        val file = File(ggufModelPath)
        if (!file.exists() || !file.isFile) {
            lastErrorMessage = "模型文件不存在：${file.name}"
            return null
        }
        val currentFp = fileFingerprint(file)
        if (failedFileFingerprint == currentFp) {
            // 同一份已失败的模型文件触发熔断，避免后台预读反复从磁盘加载造成发热与耗电
            return null
        }
        return inferenceMutex.withLock {
            if (pendingRelease) return@withLock null
            embeddedModel?.takeIf { it.isLoaded }?.let { return@withLock it }
            val lockFp = fileFingerprint(file)
            if (failedFileFingerprint == lockFp) return@withLock null

            // 加载前自动检测是否为新版 Qwen3.5 融合张量格式（attn_qkv_gate / ssm_beta_alpha），必要时原地零损适配
            val compatRes = GgufCompatPatcher.ensureEngineCompatible(file)
            if (!compatRes.success) {
                lastErrorMessage = compatRes.message
                failedFileFingerprint = fileFingerprint(file)
                return@withLock null
            }
            if (compatRes.patched) {
                lastCompatPatchNotice = compatRes.message
            }

            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
            val isLargeModel = file.length() >= 1_100L * 1024L * 1024L
            val threads = if (isLargeModel) {
                (cores / 2).coerceIn(4, 6).coerceAtMost(cores)
            } else {
                (cores / 2).coerceIn(2, 4)
            }
            val primaryCtx = if (isLargeModel || cores >= 8) 4096 else 2048
            val ctxAttempts = if (primaryCtx > 2048) listOf(primaryCtx, 2048) else listOf(primaryCtx)
            var lastErr: Throwable? = null
            var loaded: LlamaModel? = null
            val t0 = System.currentTimeMillis()
            for (ctxSize in ctxAttempts) {
                try {
                    val candidate = Llama.loadModel(
                        modelPath = file.absolutePath,
                        config = LlamaConfig(
                            contextSize = ctxSize,
                            threads = threads,
                            temperature = 0.0f
                        )
                    )
                    if (candidate.isLoaded) {
                        loaded = candidate
                        break
                    }
                } catch (t: Throwable) {
                    lastErr = t
                }
            }
            if (loaded != null && loaded.isLoaded) {
                embeddedModel = loaded
                lastLoadDurationMs = System.currentTimeMillis() - t0
                lastErrorMessage = null
                failedFileFingerprint = null
                loaded
            } else {
                val errDetail = lastErr?.let { e ->
                    val raw = e.message?.trim().orEmpty()
                    if (raw.isNotEmpty()) "${e::class.java.simpleName}: $raw" else e::class.java.simpleName
                } ?: "引擎返回空句柄（可能是可用内存不足或架构不支持）"
                lastErrorMessage = "内置 llama.cpp 加载失败（$errDetail）"
                failedFileFingerprint = fileFingerprint(file)
                null
            }
        }
    }

    private suspend fun completeEmbedded(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        callTimeoutMs: Long,
        allowBlockForLock: Boolean = true,
        lowPriority: Boolean = false
    ): String? {
        if (pendingRelease) return null
        onActivityPulse?.invoke()
        if (!allowBlockForLock) {
            // 实时听书绝不阻塞等锁：若后台预读或上一条 JNI 推理仍在占用，0ms 秒退交由规则兜底防卡死
            if (embeddedModel?.isLoaded != true) return null
            if (!inferenceMutex.tryLock()) return null
            return try {
                if (pendingRelease) return null
                val active = embeddedModel?.takeIf { it.isLoaded } ?: return null
                withTimeoutOrNull(callTimeoutMs) {
                    runLlamaCompleteWithPriority(active, systemPrompt, userPrompt, maxTokens, lowPriority)
                }
            } finally {
                if (pendingRelease) {
                    releaseEmbeddedLocked()
                }
                inferenceMutex.unlock()
                onActivityPulse?.invoke()
            }
        }
        ensureEmbeddedModelLoaded() ?: return null
        return inferenceMutex.withLock {
            try {
                if (pendingRelease) return@withLock null
                val active = embeddedModel?.takeIf { it.isLoaded } ?: return@withLock null
                withTimeoutOrNull(callTimeoutMs) {
                    runLlamaCompleteWithPriority(active, systemPrompt, userPrompt, maxTokens, lowPriority)
                }
            } finally {
                if (pendingRelease) {
                    releaseEmbeddedLocked()
                }
                onActivityPulse?.invoke()
            }
        }
    }

    private suspend fun runLlamaCompleteWithPriority(
        model: LlamaModel,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        lowPriority: Boolean
    ): String? {
        val prevPriority = if (lowPriority) {
            runCatching { android.os.Process.getThreadPriority(android.os.Process.myTid()) }.getOrNull()
        } else {
            null
        }
        if (lowPriority) {
            // 仅轻微礼让前台 UI（nice=+1），绝不使用 THREAD_PRIORITY_BACKGROUND 避免后台/息屏被系统 cgroup 冻结限核
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE) }
        }
        return try {
            val t0 = System.currentTimeMillis()
            val raw = Llama.complete(
                model = model,
                prompt = userPrompt,
                systemPrompt = systemPrompt,
                maxTokens = maxTokens
            ).text
            lastInferDurationMs = System.currentTimeMillis() - t0
            stripThinkingContent(raw)
        } catch (t: Throwable) {
            lastErrorMessage = "推理执行异常：${t.message ?: t::class.java.simpleName}"
            null
        } finally {
            if (prevPriority != null) {
                runCatching { android.os.Process.setThreadPriority(prevPriority) }
            }
        }
    }

    companion object {
        const val DIALOGUE_SYSTEM_PROMPT =
            "你是中文小说对白与心理归属专家。结合前文动作神态与对话轮换，判断【目标句】的发声归属，只输出对应编号（0=旁白，1=路人，2~9=候选角色）。"

        const val BATCH_DIALOGUE_SYSTEM_PROMPT =
            "你是中文小说对白与心理归属专家。请结合前文语境与对话交替规律，为每条带编号的【待判句】选择说话人编号（0=旁白，1=路人，2~9=候选角色）。每行只输出 `句号:角色编号`，例如 `0:2`，不要输出任何解释。"

        private val THINK_BLOCK_REGEX = Regex("(?is)<think>.*?</think>")
        private val UNCLOSED_THINK_REGEX = Regex("(?is)<think>.*$")
        private val CLOSE_THINK_TAG_REGEX = Regex("(?i)</think>")

        /**
         * 剥离 Qwen3/Qwen3.5 等推理模型可能输出的 `<think>...</think>` 或未闭合思考前缀。
         */
        internal fun stripThinkingContent(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var cleaned = THINK_BLOCK_REGEX.replace(raw, "")
            cleaned = UNCLOSED_THINK_REGEX.replace(cleaned, "")
            cleaned = CLOSE_THINK_TAG_REGEX.replace(cleaned, "")
            return cleaned.trim()
        }

        internal fun isSpecialistDialogueModel(modelPathOrName: String): Boolean {
            val name = File(modelPathOrName).name.lowercase()
            return name.contains("multitts") || name.contains("dialogue")
        }

        internal fun mayEmitThinkingChain(modelPathOrName: String): Boolean {
            if (isSpecialistDialogueModel(modelPathOrName)) return false
            val name = File(modelPathOrName).name.lowercase()
            if (name.contains("instruct-2507") || name.contains("no_think") || name.contains("nothink")) {
                return false
            }
            return name.contains("qwen3") || name.contains("thinking") || name.contains("r1")
        }

        internal fun buildBatchClosedChoicePrompt(
            items: List<BatchDialogueQuery>,
            recentAnnotatedLines: List<String>,
            candidates: List<Pair<String, String>>,
            contextAfter: List<String> = emptyList(),
            appendNoThink: Boolean = false
        ): String {
            val sb = StringBuilder(960)
            sb.append("候选：0=旁白，1=路人")
            candidates.take(8).forEachIndexed { idx, (name, genderLabel) ->
                sb.append("，").append(idx + 2).append('=').append(name).append('(').append(genderLabel).append(')')
            }
            if (recentAnnotatedLines.isNotEmpty()) {
                sb.append("\n前文：\n")
                for (line in recentAnnotatedLines.takeLast(6)) {
                    sb.append(line.take(120)).append('\n')
                }
            }
            sb.append("待判句列表：\n")
            for (item in items) {
                val typeLabel = if (item.isThought) "心理" else "对话"
                sb.append('[').append(item.index).append("](").append(typeLabel)
                if (!item.previousSpeakerHint.isNullOrBlank()) {
                    sb.append(",前句:").append(item.previousSpeakerHint)
                }
                sb.append(") ").append(item.utterance.take(140)).append('\n')
            }
            if (contextAfter.isNotEmpty()) {
                sb.append("下文参考：\n")
                for (line in contextAfter.take(2)) {
                    sb.append(line.take(100)).append('\n')
                }
            }
            sb.append("请严格按 `句号:角色编号` 逐行输出：")
            if (appendNoThink) {
                sb.append("\n/no_think")
            }
            return sb.toString()
        }

        internal fun parseBatchChoiceReplies(
            raw: String?,
            items: List<BatchDialogueQuery>,
            candidates: List<Pair<String, String>>
        ): Map<Int, String> {
            val cleaned = stripThinkingContent(raw)
            if (cleaned.isBlank()) return emptyMap()
            val expectedIndices = items.map { it.index }.toSet()
            val out = LinkedHashMap<Int, String>(items.size)
            val linePattern = Regex("""^\s*\[?(\d+)]?\s*[:：=\-\s]+\s*(\d)""")
            for (line in cleaned.lineSequence()) {
                val m = linePattern.find(line) ?: continue
                val qIdx = m.groupValues[1].toIntOrNull() ?: continue
                if (qIdx !in expectedIndices) continue
                val choiceDigit = m.groupValues[2]
                val speaker = parseChoiceIndex(choiceDigit, candidates) ?: continue
                out[qIdx] = speaker
            }
            return out
        }

        internal fun buildClosedChoicePrompt(
            recentAnnotatedLines: List<String>,
            targetUtterance: String,
            candidates: List<Pair<String, String>>,
            currentParagraph: String? = null,
            fewShotExamples: List<CorrectionLearningEngine.FewShotCorrectionExample> = emptyList()
        ): String {
            val sb = StringBuilder(640)
            sb.append("候选：0=旁白，1=路人")
            candidates.take(8).forEachIndexed { idx, (name, genderLabel) ->
                sb.append("，").append(idx + 2).append('=').append(name).append('(').append(genderLabel).append(')')
            }
            if (fewShotExamples.isNotEmpty()) {
                sb.append("\n【历史人工纠错参考】\n")
                fewShotExamples.take(3).forEachIndexed { idx, ex ->
                    sb.append("例").append(idx + 1).append("：")
                    if (ex.contextSnippet.isNotBlank()) {
                        sb.append(ex.contextSnippet.take(55)).append(" ")
                    }
                    sb.append("目标句「").append(ex.utteranceText.take(45)).append("」=> ")
                        .append(ex.correctedSpeaker).append('(').append(ex.segmentTypeLabel).append(")\n")
                }
            }
            sb.append("\n前文：\n")
            for (line in recentAnnotatedLines.takeLast(6)) {
                sb.append(line.take(130)).append('\n')
            }
            val markedParagraph = buildMarkedCurrentParagraph(currentParagraph, targetUtterance)
            sb.append("当前段：\n").append(markedParagraph.take(220)).append('\n')
            sb.append("编号：")
            return sb.toString()
        }

        private fun buildMarkedCurrentParagraph(currentParagraph: String?, targetUtterance: String): String {
            val cleanTarget = targetUtterance.trim()
            if (currentParagraph.isNullOrBlank()) {
                return "【目标句：$cleanTarget】"
            }
            val quotedPairs = listOf("“$cleanTarget”", "「$cleanTarget」", "\"$cleanTarget\"")
            for (q in quotedPairs) {
                if (currentParagraph.contains(q)) {
                    return currentParagraph.replaceFirst(q, "【目标句：$cleanTarget】")
                }
            }
            if (cleanTarget.isNotEmpty() && currentParagraph.contains(cleanTarget)) {
                return currentParagraph.replaceFirst(cleanTarget, "【目标句：$cleanTarget】")
            }
            return "${currentParagraph.take(110)} 【目标句：$cleanTarget】"
        }

        internal fun buildNameVerificationPrompt(
            candidateName: String,
            contexts: List<String>,
            knownRoster: List<String>
        ): String {
            val sb = StringBuilder(384)
            sb.append("你是中文小说人名校对器。判断候选词是否为准确人名，尤其注意是否误吞了末尾动词（如「林深道」实际应为「林深」）。\n")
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
            val cleaned = stripThinkingContent(raw)
            val line = cleaned.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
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
            val cleaned = stripThinkingContent(raw)
            val line = cleaned.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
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
            val cleaned = stripThinkingContent(raw)
            if (cleaned.isBlank()) return null
            val digit = cleaned.firstOrNull { it in '0'..'9' } ?: return null
            return when (val idx = digit - '0') {
                0 -> SpecialRoles.NARRATOR_KEY
                1 -> SpecialRoles.PASSERBY_KEY
                else -> {
                    val candIdx = idx - 2
                    if (candIdx in candidates.indices) candidates[candIdx].first else null
                }
            }
        }

        internal fun buildChapterChunkCluePrompt(
            roleName: String,
            chapterTitle: String,
            chunkIndex: Int,
            totalChunks: Int,
            chunkText: String
        ): String {
            return buildString(chunkText.length + 180) {
                append("章节：《").append(chapterTitle).append("》（第").append(chunkIndex).append('/').append(totalChunks).append("段）\n")
                append("目标候选人物：「").append(roleName).append("」\n")
                append("正文：\n").append(chunkText).append("\n")
                append("请用一句简短中文概括本段中关于「").append(roleName).append("」的真实姓名、称谓关系、性别或年龄线索；若未出现或无线索则输出 NONE：\n线索：")
            }
        }

        internal fun buildChapterRoleAuditPrompt(
            roleName: String,
            chapterTitle: String,
            excerpt: String,
            knownRoster: List<String>,
            titleCandidates: List<String>,
            options: SmallModelVerifyOptions,
            allowRequestMore: Boolean = false
        ): String {
            val sb = StringBuilder(excerpt.length + 480)
            sb.append("请阅读以下小说章节片段，对候选人物「").append(roleName).append("」做综合校对。\n")
            sb.append("章节：《").append(chapterTitle).append("》\n")
            if (knownRoster.isNotEmpty()) {
                sb.append("本书主要角色：").append(knownRoster.take(20).joinToString("、")).append('\n')
            }
            if (options.checkTitleAliasMerge && titleCandidates.isNotEmpty()) {
                sb.append("可能为同一人的候选真名：").append(titleCandidates.take(8).joinToString("、")).append('\n')
            }
            sb.append("章节正文：\n").append(excerpt).append("\n\n")
            sb.append("请严格按以下格式逐行输出（不要写任何解释）：\n")
            if (options.checkNamePurify) {
                sb.append("NAME: KEEP 或 DROP 或 FIX:真实人名（若误吞末尾动词如林深道则输出 FIX:林深；若非人名输出 DROP）\n")
            }
            if (options.checkTitleAliasMerge) {
                sb.append("MERGE: 对应真名 或 NONE（若「").append(roleName).append("」与上述某角色是同一人，如周道长=周明远，输出该真名）\n")
            }
            if (options.checkGenderAndAge) {
                sb.append("GENDER: MALE 或 FEMALE 或 UNKNOWN\n")
                sb.append("AGE: CHILD 或 YOUNG 或 MATURE 或 ELDER 或 UNKNOWN\n")
            }
            if (allowRequestMore) {
                sb.append("MORE: YES 或 NO（若当前片段线索不足以确定归并或性别，输出 YES 自动扩读整章）\n")
            }
            sb.append("结果：\n")
            return sb.toString()
        }

        internal fun parseChapterRoleAuditReply(
            raw: String?,
            originalName: String,
            knownRoster: List<String>,
            titleCandidates: List<String>,
            options: SmallModelVerifyOptions
        ): ChapterRoleAuditVerdict? {
            val cleanedRaw = stripThinkingContent(raw)
            if (cleanedRaw.isBlank()) return null
            var nameAction = "KEEP"
            var mergeTarget: String? = null
            var gender: Gender? = null
            var ageGroup: AgeGroup? = null
            var needMoreContext = false
            var parsedAny = false

            val allowedMergePool = (titleCandidates + knownRoster).filter { it != originalName }.toSet()

            for (rawLine in cleanedRaw.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val upper = line.uppercase()
                val sepIdx = line.indexOfFirst { it == ':' || it == '：' }
                val valuePart = if (sepIdx >= 0) line.substring(sepIdx + 1).trim() else ""

                when {
                    options.checkNamePurify && (upper.startsWith("NAME:") || upper.startsWith("NAME：")) -> {
                        parsedAny = true
                        val parsedName = parseNameVerificationReply(valuePart, originalName)
                        if (parsedName != null) nameAction = parsedName
                    }
                    options.checkTitleAliasMerge && (upper.startsWith("MERGE:") || upper.startsWith("MERGE：")) -> {
                        parsedAny = true
                        val valStr = valuePart
                        val valUpper = valStr.uppercase()
                        if (!valUpper.startsWith("NONE") && valStr != "无" && valStr != "否") {
                            val hit = allowedMergePool.firstOrNull { valStr == it || valStr.contains(it) }
                            if (hit != null) {
                                mergeTarget = hit
                            } else {
                                val cleaned = valStr.replace(Regex("""[^\u4E00-\u9FFFa-zA-Z0-9·]"""), "").trim()
                                if (cleaned.length in 2..5 && cleaned != originalName && cleaned in allowedMergePool) {
                                    mergeTarget = cleaned
                                }
                            }
                        }
                    }
                    options.checkGenderAndAge && (upper.startsWith("GENDER:") || upper.startsWith("GENDER：")) -> {
                        parsedAny = true
                        val valStr = valuePart
                        val valUpper = valStr.uppercase()
                        gender = when {
                            valUpper.startsWith("MALE") || valStr.contains("男") -> Gender.MALE
                            valUpper.startsWith("FEMALE") || valStr.contains("女") -> Gender.FEMALE
                            else -> null
                        }
                    }
                    options.checkGenderAndAge && (upper.startsWith("AGE:") || upper.startsWith("AGE：")) -> {
                        parsedAny = true
                        val valStr = valuePart
                        val valUpper = valStr.uppercase()
                        ageGroup = when {
                            valUpper.startsWith("CHILD") || valStr.contains("儿童") || valStr.contains("小孩") || valStr.contains("幼童") -> AgeGroup.CHILD
                            valUpper.startsWith("YOUNG") || valStr.contains("少年") || valStr.contains("青年") || valStr.contains("少女") -> AgeGroup.YOUNG
                            valUpper.startsWith("MATURE") || valUpper.startsWith("MIDDLE") || valStr.contains("中年") || valStr.contains("大叔") || valStr.contains("熟女") -> AgeGroup.MATURE
                            valUpper.startsWith("ELDER") || valStr.contains("老年") || valStr.contains("老人") || valStr.contains("老者") || valStr.contains("老妇") -> AgeGroup.ELDER
                            else -> null
                        }
                    }
                    upper.startsWith("MORE:") || upper.startsWith("MORE：") -> {
                        parsedAny = true
                        val valUpper = valuePart.uppercase()
                        needMoreContext = valUpper.startsWith("YES") || valuePart.contains("是") || valuePart.contains("需要")
                    }
                }
            }

            // 容错回退：若模型未带 KEY 前缀但直接输出了 KEEP/DROP/FIX:...
            if (!parsedAny && options.checkNamePurify) {
                val fallback = parseNameVerificationReply(cleanedRaw, originalName)
                if (fallback != null) {
                    nameAction = fallback
                    parsedAny = true
                }
            }

            if (!parsedAny) return null
            return ChapterRoleAuditVerdict(
                nameAction = nameAction,
                mergeTarget = mergeTarget,
                gender = gender,
                ageGroup = ageGroup,
                needMoreContext = needMoreContext
            )
        }

        internal fun buildNoiseJudgePrompt(
            paragraph: String,
            suspectReason: String,
            contextBefore: List<String>,
            contextAfter: List<String>
        ): String {
            val sb = StringBuilder(512)
            sb.append("任务：判断目标段落是否包含盗版网站广告/网址、求月票/求订阅/打赏感谢、作者感言等非小说正文内容。\n")
            if (contextBefore.isNotEmpty()) {
                sb.append("【前文】\n")
                contextBefore.takeLast(2).forEach { sb.append(it.take(120)).append('\n') }
            }
            sb.append("【目标段落】\n").append(paragraph.take(360)).append('\n')
            if (suspectReason.isNotBlank()) {
                sb.append("【可疑线索】").append(suspectReason).append('\n')
            }
            if (contextAfter.isNotEmpty()) {
                sb.append("【后文】\n")
                contextAfter.take(2).forEach { sb.append(it.take(120)).append('\n') }
            }
            sb.append("判定标准：\n")
            sb.append("1. 若整段是正常小说剧情、描写或角色台词（含剧情内出现的网站/论坛/直播互动）-> 输出 KEEP\n")
            sb.append("2. 若整段都是站外广告、网址提示、作者碎碎念、请假/加更、求票或感谢打赏 -> 输出 SKIP\n")
            sb.append("3. 若正文中夹杂局部广告或感谢尾巴，删除局部后仍有正文 -> 输出 DEL:待删原文子串（精确照抄目标段落中的连续子串，多处用||分隔）\n")
            sb.append("结果：")
            return sb.toString()
        }

        internal fun parseNoiseJudgeReply(raw: String?, originalParagraph: String): ScriptCleanDirective? {
            val cleaned = stripThinkingContent(raw.orEmpty())
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: return null
            val up = cleaned.uppercase()
            return when {
                up == "KEEP" || up.startsWith("KEEP ") || up.startsWith("KEEP：") || up.startsWith("KEEP:") ->
                    ScriptCleanDirective(action = NoiseAction.KEEP, source = "LOCAL_LLM")
                up == "SKIP" || up.startsWith("SKIP ") || up.startsWith("SKIP：") || up.startsWith("SKIP:") ->
                    ScriptCleanDirective(action = NoiseAction.SKIP, source = "LOCAL_LLM")
                up.startsWith("DEL:") || up.startsWith("DEL：") || up.startsWith("TRIM:") || up.startsWith("TRIM：") -> {
                    val sepIdx = cleaned.indexOfAny(charArrayOf(':', '：'))
                    if (sepIdx < 0) return null
                    val payload = cleaned.substring(sepIdx + 1).trim()
                    val subs = payload.split("||")
                        .map { it.trim().trim('"', '“', '”', '`') }
                        .filter { it.length >= 2 && originalParagraph.contains(it) }
                    if (subs.isEmpty()) null else ScriptCleanDirective(
                        action = NoiseAction.TRIM,
                        deleteSubstrings = subs,
                        source = "LOCAL_LLM"
                    )
                }
                up.startsWith("SET:") || up.startsWith("SET：") -> {
                    val sepIdx = cleaned.indexOfAny(charArrayOf(':', '：'))
                    if (sepIdx < 0) return null
                    val payload = cleaned.substring(sepIdx + 1).trim()
                    if (payload.isEmpty() || payload.length >= originalParagraph.length) return null
                    ScriptCleanDirective(
                        action = NoiseAction.TRIM,
                        replacementText = payload,
                        source = "LOCAL_LLM"
                    )
                }
                else -> null
            }
        }

        const val MIN_REALTIME_TIMEOUT_MS = 300L
        const val MAX_REALTIME_TIMEOUT_MS = 120_000L
        const val MIN_OFFLINE_TIMEOUT_MS = 5_000L
        const val MAX_OFFLINE_TIMEOUT_MS = 600_000L

        private fun isLoopbackUrl(url: String): Boolean {
            return url.startsWith("http://127.0.0.1") ||
                url.startsWith("http://localhost") ||
                url.startsWith("https://127.0.0.1") ||
                url.startsWith("https://localhost")
        }
    }
}
