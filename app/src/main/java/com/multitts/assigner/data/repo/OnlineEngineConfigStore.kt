package com.multitts.assigner.data.repo

import android.content.Context
import com.multitts.assigner.data.model.VoiceProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * MultiTTS 在线/离线引擎元数据。
 * 不改 Room 表结构，通过独立 JSON 文件持久化以保持老用户覆盖安装零迁移风险。
 */
@Serializable
data class OnlineEngineMeta(
    val engineCode: String,
    val engineName: String = "",
    val engineType: String = "",
    val isOnline: Boolean = false,
    val rawParam: String = "",
    val urlTemplate: String = "",
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val bodyTemplate: String = "",
    val contentType: String = ""
)

@Serializable
data class OnlineEngineRegistrySnapshot(
    val engines: Map<String, OnlineEngineMeta> = emptyMap(),
    val onlineVoiceIds: Set<String> = emptySet(),
    val voiceParams: Map<String, String> = emptyMap()
)

/**
 * 在线引擎配置与音色在线标记持久化仓库（纯 Kotlin + 可选 File/Context，便于 JVM 单元测试）。
 */
class OnlineEngineConfigStore(
    private val storageFile: File? = null
) {
    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()
    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<OnlineEngineRegistrySnapshot> = _state.asStateFlow()

    fun current(): OnlineEngineRegistrySnapshot = _state.value

    private fun loadInitial(): OnlineEngineRegistrySnapshot {
        val file = storageFile ?: return OnlineEngineRegistrySnapshot()
        if (!file.exists() || file.length() <= 0L) return OnlineEngineRegistrySnapshot()
        return runCatching {
            val raw = file.readText(StandardCharsets.UTF_8)
            json.decodeFromString<OnlineEngineRegistrySnapshot>(raw)
        }.getOrDefault(OnlineEngineRegistrySnapshot())
    }

    private fun persistLocked(snapshot: OnlineEngineRegistrySnapshot) {
        _state.value = snapshot
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(snapshot), StandardCharsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }
    }

    /** 合并导入的引擎元信息、在线/离线音色 ID 集合以及单发音人附加 param */
    fun mergeImported(
        engines: List<OnlineEngineMeta>,
        onlineIds: Set<String>,
        offlineIds: Set<String>,
        voiceParams: Map<String, String> = emptyMap()
    ) {
        synchronized(lock) {
            val cur = _state.value
            val nextEngines = cur.engines.toMutableMap()
            for (meta in engines) {
                if (meta.engineCode.isNotBlank()) {
                    nextEngines[meta.engineCode] = meta
                }
            }
            val nextOnlineIds = cur.onlineVoiceIds.toMutableSet()
            nextOnlineIds.removeAll(offlineIds)
            nextOnlineIds.addAll(onlineIds)

            val nextParams = cur.voiceParams.toMutableMap()
            for ((vid, param) in voiceParams) {
                if (param.isNotBlank()) {
                    nextParams[vid] = param
                } else {
                    nextParams.remove(vid)
                }
            }
            persistLocked(
                OnlineEngineRegistrySnapshot(
                    engines = nextEngines,
                    onlineVoiceIds = nextOnlineIds,
                    voiceParams = nextParams
                )
            )
        }
    }

    fun removeEngine(engineCode: String) {
        synchronized(lock) {
            val cur = _state.value
            val prefix = "${engineCode}_"
            val nextEngines = cur.engines.toMutableMap().apply { remove(engineCode) }
            val nextOnlineIds = cur.onlineVoiceIds.filterNot { it.startsWith(prefix) }.toSet()
            val nextParams = cur.voiceParams.filterKeys { !it.startsWith(prefix) }
            persistLocked(
                OnlineEngineRegistrySnapshot(
                    engines = nextEngines,
                    onlineVoiceIds = nextOnlineIds,
                    voiceParams = nextParams
                )
            )
        }
    }

    fun clearAll() {
        synchronized(lock) {
            persistLocked(OnlineEngineRegistrySnapshot())
        }
    }

    fun getEngineMeta(engineCode: String): OnlineEngineMeta? {
        return _state.value.engines[engineCode]
    }

    fun getVoiceParam(voiceId: String): String {
        return _state.value.voiceParams[voiceId].orEmpty()
    }

    fun isVoiceOnline(
        voiceId: String,
        engineCode: String = "",
        speakerCode: String = ""
    ): Boolean {
        val snap = _state.value
        if (voiceId in snap.onlineVoiceIds) return true
        val resolvedEngine = engineCode.ifBlank { voiceId.substringBefore('_', "") }
        val meta = snap.engines[resolvedEngine]
        if (meta != null) {
            if (meta.isOnline) return true
            if (meta.engineType.equals("http", ignoreCase = true) ||
                meta.engineType.equals("web", ignoreCase = true) ||
                meta.engineType.equals("online", ignoreCase = true)
            ) {
                return true
            }
            if (meta.urlTemplate.isNotBlank()) return true
        }
        val param = snap.voiceParams[voiceId].orEmpty()
        if (param.contains("http://", ignoreCase = true) || param.contains("https://", ignoreCase = true)) {
            return true
        }
        if (resolvedEngine.lowercase() in KNOWN_ONLINE_ENGINE_CODES && meta?.engineType != "inner") {
            return true
        }
        val resolvedSpeaker = speakerCode.ifBlank { voiceId.substringAfter('_', "") }
        if (resolvedEngine.lowercase() in EDGE_LIKE_ENGINE_CODES && EDGE_NEURAL_REGEX.matches(resolvedSpeaker)) {
            return true
        }
        return false
    }

    fun applyOnlineFlags(profiles: List<VoiceProfile>): List<VoiceProfile> {
        val snap = _state.value
        return profiles.map { p ->
            val online = p.isOnline || isVoiceOnline(p.id, p.engineCode, p.speakerCode)
            val param = p.engineParam.ifBlank { snap.voiceParams[p.id].orEmpty() }
            if (online == p.isOnline && param == p.engineParam) {
                p
            } else {
                p.copy(isOnline = online, engineParam = param)
            }
        }
    }

    companion object {
        private const val FILE_NAME = "online_engines.json"

        val KNOWN_ONLINE_ENGINE_CODES = setOf(
            "mstrans", "edge", "edge_tts", "ms_edge", "azure",
            "xfpeiyin", "huoshan", "volc_online", "tts_online"
        )
        val EDGE_LIKE_ENGINE_CODES = setOf("mstrans", "edge", "edge_tts", "ms_edge")
        private val EDGE_NEURAL_REGEX = Regex("""^[a-z]{2}-[A-Z]{2}-.+Neural$""")

        /**
         * 统一判定导入发音人是否为在线音色（依据 Speaker.type / engines.yaml type / param / 已知在线引擎编码）。
         */
        fun inferIsOnline(
            engineCode: String,
            engineType: String = "",
            speakerType: Int? = null,
            rawParam: String = ""
        ): Boolean {
            if (speakerType == 1) return true
            if (engineType.equals("http", ignoreCase = true) ||
                engineType.equals("web", ignoreCase = true) ||
                engineType.equals("online", ignoreCase = true)
            ) {
                return true
            }
            if (rawParam.contains("http://", ignoreCase = true) ||
                rawParam.contains("https://", ignoreCase = true)
            ) {
                return true
            }
            if (engineCode.lowercase() in KNOWN_ONLINE_ENGINE_CODES && speakerType != 0) {
                return true
            }
            return false
        }
    }
}
