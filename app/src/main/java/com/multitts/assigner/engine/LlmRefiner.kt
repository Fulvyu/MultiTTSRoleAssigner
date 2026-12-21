package com.multitts.assigner.engine

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RoleItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class LlmConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String
)

@Serializable
data class LlmRefinedItem(
    val originalName: String,
    val keep: Boolean = true,
    val canonicalName: String = "",
    val aliases: List<String> = emptyList(),
    val gender: String = "UNKNOWN",
    val ageGroup: String = "YOUNG"
)

@Serializable
private data class ChatCompletionResponse(
    val choices: List<Choice> = emptyList()
) {
    @Serializable
    data class Choice(val message: Message = Message())
    @Serializable
    data class Message(val content: String = "")
}

/**
 * 可选 OpenAI 兼容大模型精修客户端（如 DeepSeek / OpenAI）：
 * 用于对离线 NER 抽取出的角色进行深度去噪（过滤非人名误判）、别名合并（如 田老头/老田头）及高精度性别年龄判定。
 */
object LlmRefiner {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * 测试 API 配置连通性，返回 Result<String> 提示结果。
     */
    suspend fun testConnection(config: LlmConfig): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = resolveEndpoint(config.baseUrl)
            val bodyJson = buildJsonObject {
                put("model", config.model.trim())
                put("temperature", 0.0)
                put("max_tokens", 16)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", "请只回复OK")
                    })
                })
            }.toString()

            val reply = executeChatCall(url, config.apiKey.trim(), bodyJson)
            "连接成功，模型响应：${reply.take(30)}"
        }
    }

    /**
     * 分批将角色列表与少量上下文发送给 LLM 进行别名合并、误判剔除与性别年龄精修。
     */
    suspend fun refineRoles(
        config: LlmConfig,
        roles: List<RoleItem>,
        onProgress: ((String) -> Unit)? = null
    ): Result<List<RoleItem>> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.apiKey.isNotBlank()) { "请先在设置中填写 API Key" }
            require(config.baseUrl.isNotBlank()) { "请先在设置中填写 Base URL" }
            require(config.model.isNotBlank()) { "请先在设置中填写模型名称" }

            val active = roles.filter { !it.isHidden }
            if (active.isEmpty()) return@runCatching roles

            val url = resolveEndpoint(config.baseUrl)
            val batchSize = 40
            val batches = active.chunked(batchSize)
            val refinedMap = HashMap<String, LlmRefinedItem>()

            // 提供全量高频人物参考名单，帮助后续批次也能把小名合并到前面出现的主角上
            val topRoster = active.take(30).map { it.name }

            batches.forEachIndexed { idx, batch ->
                onProgress?.invoke("AI 精修中 (${idx + 1}/${batches.size})...")
                val items = requestBatchRefinement(url, config.apiKey.trim(), config.model.trim(), batch, topRoster)
                for (item in items) {
                    refinedMap[item.originalName] = item
                }
            }

            applyRefinements(roles, refinedMap)
        }
    }

    private fun resolveEndpoint(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.startsWith("http://", ignoreCase = true) && !isLocalOrLanHttpUrl(clean)) {
            throw SecurityException("为防止 API Key 明文泄露，公网 AI 接口必须使用 https://（仅本机或局域网允许 http://）")
        }
        return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
    }

    private fun isLocalOrLanHttpUrl(url: String): Boolean {
        val host = url.removePrefix("http://").removePrefix("HTTP://")
            .substringBefore('/').substringBefore(':').trim('[', ']').lowercase()
        if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
        val parts = host.split('.')
        if (parts.size == 4) {
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            if (a == 10) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
        }
        return false
    }

    private fun requestBatchRefinement(
        url: String,
        apiKey: String,
        model: String,
        batch: List<RoleItem>,
        topRoster: List<String>
    ): List<LlmRefinedItem> {
        val inputListText = batch.joinToString("\n") { r ->
            val ctx = r.sampleContexts.take(2).joinToString(" | ")
            "- 名称: ${r.name} | 发言:${r.dialogueCount} | 现有性别:${r.gender.name} | 上下文: $ctx"
        }

        val prompt = """
你是一位中文有声小说角色校对专家。下面是本地程序从小说中抽取出的发言角色列表，以及全书主要人物参考列表。
全书高频主要人物参考：${topRoster.joinToString("、")}

请逐条判断并输出严格的 JSON 数组（不要包含任何额外解释，也不要遗漏条目），每个元素格式如下：
{"originalName":"原名称","keep":true,"canonicalName":"规范主名","aliases":["别名1"],"gender":"MALE|FEMALE|UNKNOWN","ageGroup":"YOUNG|MATURE|ELDER|CHILD"}

规则：
1. 若 originalName 明显不是人物角色（如动作词、地名、泛指词汇、碎片截断词），设 keep=false。
2. 若该角色与参考列表或同批中另一称呼属于同一人（例如 "田老头" 与 "老田头"，或 "罗廷锐" 与 "罗工"），将 canonicalName 设为最正式/常用名，并把另一称呼放入 aliases。
3. 严格依据称谓与上下文判断 gender（MALE/FEMALE/UNKNOWN）与 ageGroup（YOUNG青年/MATURE中年大叔或姨/ELDER老年/CHILD少年儿童）。

待审列表：
$inputListText
""".trim()

        val bodyJson = buildJsonObject {
            put("model", model)
            put("temperature", 0.1)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", "你只输出严格合法的 JSON 数组。")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }.toString()

        val rawContent = executeChatCall(url, apiKey, bodyJson)
        return parseRefinementJson(rawContent)
    }

    internal fun parseRefinementJson(rawContent: String): List<LlmRefinedItem> {
        val cleaned = rawContent
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start < 0 || end <= start) {
            throw IllegalStateException("模型返回格式不是有效 JSON 数组")
        }
        val arrStr = cleaned.substring(start, end + 1)
        return json.decodeFromString<List<LlmRefinedItem>>(arrStr)
    }

    internal fun applyRefinements(
        originalRoles: List<RoleItem>,
        refinedMap: Map<String, LlmRefinedItem>
    ): List<RoleItem> {
        val mergedByCanonical = LinkedHashMap<String, RoleItem>()
        val hiddenList = ArrayList<RoleItem>()

        for (role in originalRoles) {
            if (role.isHidden) {
                hiddenList.add(role)
                continue
            }
            val ref = refinedMap[role.name]
            if (ref == null) {
                val existing = mergedByCanonical[role.name]
                if (existing == null) {
                    mergedByCanonical[role.name] = role
                } else {
                    mergedByCanonical[role.name] = mergeTwo(existing, role)
                }
                continue
            }
            if (!ref.keep) {
                hiddenList.add(role.copy(isHidden = true, speakerId = null, speakerName = null))
                continue
            }

            val canonical = ref.canonicalName.trim().ifEmpty { role.name }
            val gender = runCatching { Gender.valueOf(ref.gender.uppercase()) }.getOrDefault(role.gender)
            val age = runCatching { AgeGroup.valueOf(ref.ageGroup.uppercase()) }.getOrDefault(role.ageGroup)
            val allAliases = (role.aliases + ref.aliases + listOfNotNull(if (canonical != role.name) role.name else null))
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != canonical }
                .distinct()

            val updated = role.copy(
                name = canonical,
                aliases = allAliases,
                gender = gender,
                ageGroup = age
            )

            val existing = mergedByCanonical[canonical]
            if (existing == null) {
                mergedByCanonical[canonical] = updated
            } else {
                mergedByCanonical[canonical] = mergeTwo(existing, updated)
            }
        }

        return mergedByCanonical.values.toList() + hiddenList
    }

    private fun mergeTwo(a: RoleItem, b: RoleItem): RoleItem {
        val mergedAliases = (a.aliases + b.aliases + listOf(b.name))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != a.name }
            .distinct()
        val locked = a.isLocked || b.isLocked
        val sid = if (a.isLocked) a.speakerId else if (b.isLocked) b.speakerId else a.speakerId ?: b.speakerId
        val sname = if (a.isLocked) a.speakerName else if (b.isLocked) b.speakerName else a.speakerName ?: b.speakerName
        return a.copy(
            aliases = mergedAliases,
            dialogueCount = a.dialogueCount + b.dialogueCount,
            totalCount = a.totalCount + b.totalCount,
            gender = if (a.gender != Gender.UNKNOWN) a.gender else b.gender,
            sampleContexts = (a.sampleContexts + b.sampleContexts).distinct().take(6),
            isLocked = locked,
            speakerId = sid,
            speakerName = sname
        )
    }

    private fun executeChatCall(url: String, apiKey: String, bodyJson: String): String {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { resp ->
            val respText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("API 请求失败 (${resp.code}): ${respText.take(200)}")
            }
            val parsed = json.decodeFromString<ChatCompletionResponse>(respText)
            return parsed.choices.firstOrNull()?.message?.content
                ?: throw IllegalStateException("API 未返回有效消息内容")
        }
    }
}
