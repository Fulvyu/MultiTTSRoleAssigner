package com.multitts.assigner.voicepack

import kotlinx.serialization.Serializable

/** 统一语音包大类 */
@Serializable
enum class VoicePackCategory(val label: String) {
    OFFLINE_MODEL("离线模型"),
    ONLINE_ENGINE("在线引擎"),
    JS_PLUGIN("JS插件"),
    SOUND_EFFECT("音效包"),
    READING_RULE("朗读规则")
}

/** 市面主流语音包细分格式 */
@Serializable
enum class VoicePackFormat(val label: String, val category: VoicePackCategory) {
    SHERPA_KOKORO("Sherpa-ONNX Kokoro", VoicePackCategory.OFFLINE_MODEL),
    SHERPA_MATCHA("Sherpa-ONNX Matcha-TTS", VoicePackCategory.OFFLINE_MODEL),
    SHERPA_VITS("Sherpa-ONNX VITS / MeloTTS", VoicePackCategory.OFFLINE_MODEL),
    SHERPA_PIPER("Sherpa-ONNX Piper", VoicePackCategory.OFFLINE_MODEL),
    PIPER_HF_RAW("原版 HuggingFace Piper (自动转译)", VoicePackCategory.OFFLINE_MODEL),
    SHERPA_KITTEN("Sherpa-ONNX KittenTTS", VoicePackCategory.OFFLINE_MODEL),
    SHERPA_POCKET("Sherpa-ONNX PocketTTS", VoicePackCategory.OFFLINE_MODEL),
    SHERPA_SUPERTONIC("Sherpa-ONNX Supertonic", VoicePackCategory.OFFLINE_MODEL),
    CUSTOM_OFFLINE_JSON("自定义离线语音包 (pack.json)", VoicePackCategory.OFFLINE_MODEL),

    MULTITTS_ONLINE_MSTRANS("微软在线 (Edge / Azure)", VoicePackCategory.ONLINE_ENGINE),
    MULTITTS_ONLINE_HUOSHAN("火山在线 (字节跳动)", VoicePackCategory.ONLINE_ENGINE),
    MULTITTS_ONLINE_XFPEIYIN("讯飞配音 (在线)", VoicePackCategory.ONLINE_ENGINE),
    MULTITTS_ONLINE_NAMIAI("纳米在线 / 自定义网关", VoicePackCategory.ONLINE_ENGINE),
    MULTITTS_ONLINE_HTTP("MultiTTS HTTP 模板引擎", VoicePackCategory.ONLINE_ENGINE),
    LEGADO_HTTP_TTS("Legado 阅读 httpTTS 源", VoicePackCategory.ONLINE_ENGINE),
    OPENAI_COMPATIBLE("OpenAI TTS 兼容接口", VoicePackCategory.ONLINE_ENGINE),

    TTS_SERVER_JS_PLUGIN("TTS-Server JS 插件", VoicePackCategory.JS_PLUGIN),

    MULTITTS_AUDIOS_SFX("MultiTTS Audios 音效包", VoicePackCategory.SOUND_EFFECT),
    GENERIC_AUDIO_SFX("通用音频音效包", VoicePackCategory.SOUND_EFFECT),

    SUPPLEMENT_RULE_PACK("补充朗读/音效规则包", VoicePackCategory.READING_RULE)
}

/** Sherpa-ONNX 离线 TTS 模型架构枚举 */
@Serializable
enum class OfflineModelArchitecture {
    KOKORO,
    MATCHA,
    VITS,
    PIPER,
    KITTEN,
    POCKET,
    SUPERTONIC
}

/** 解压后离线语音包的精准文件映射（全部存储相对于 installDirPath 的相对路径） */
@Serializable
data class OfflineModelSpec(
    val architecture: OfflineModelArchitecture,
    val modelFile: String = "",
    val acousticModelFile: String = "",
    val vocoderFile: String = "",
    val voicesFile: String = "",
    val tokensFile: String = "",
    val lexiconFiles: List<String> = emptyList(),
    val dataDir: String = "",
    val dictDir: String = "",
    val ruleFsts: List<String> = emptyList(),
    val lang: String = "",
    val numSpeakers: Int = 1,
    val sampleRate: Int = 24000,
    // PocketTTS 子模型路径
    val lmFlowFile: String = "",
    val lmMainFile: String = "",
    val encoderFile: String = "",
    val decoderFile: String = "",
    val textConditionerFile: String = "",
    val vocabJsonFile: String = "",
    val tokenScoresJsonFile: String = "",
    // Supertonic 子模型路径
    val durationPredictorFile: String = "",
    val textEncoderFile: String = "",
    val vectorEstimatorFile: String = "",
    val ttsJsonFile: String = "",
    val unicodeIndexerFile: String = "",
    val voiceStyleFile: String = ""
)

/** 在线引擎可选鉴权凭证与自定义 HTTP 网关覆盖配置 */
@Serializable
data class OnlineEngineCredentials(
    // 微软 Azure 官方 Speech Key（可选；留空走免配置 Edge Neural）
    val azureKey: String = "",
    val azureRegion: String = "eastasia",
    // 火山引擎官方语音合成 API
    val volcAppId: String = "",
    val volcAccessToken: String = "",
    val volcCluster: String = "volcano_tts",
    // 讯飞开放平台 WebSocket v2
    val xfAppId: String = "",
    val xfApiKey: String = "",
    val xfApiSecret: String = "",
    // OpenAI TTS 兼容 (/v1/audio/speech)
    val openAiBaseUrl: String = "",
    val openAiApiKey: String = "",
    val openAiModel: String = "tts-1",
    // 通用自定义 HTTP 网关覆盖（若填写则优先走该模板）
    val customGatewayUrl: String = "",
    val customGatewayMethod: String = "POST",
    val customGatewayHeaders: Map<String, String> = emptyMap(),
    val customGatewayBody: String = "",
    val customGatewayContentType: String = "application/json; charset=utf-8"
) {
    fun hasAnyCredentialConfigured(): Boolean {
        return azureKey.isNotBlank() ||
            (volcAppId.isNotBlank() && volcAccessToken.isNotBlank()) ||
            (xfAppId.isNotBlank() && xfApiKey.isNotBlank() && xfApiSecret.isNotBlank()) ||
            openAiBaseUrl.isNotBlank() ||
            customGatewayUrl.isNotBlank()
    }
}

/** TTS-Server-Android JS 插件变量声明 */
@Serializable
data class JsVarDef(
    val key: String,
    val label: String = "",
    val hint: String = "",
    val defaultValue: String = ""
)

/** TTS-Server-Android JS 插件规格 */
@Serializable
data class JsPluginSpec(
    val pluginId: String,
    val name: String,
    val author: String = "",
    val version: Int = 1,
    val scriptRelativePath: String,
    val varDefs: Map<String, JsVarDef> = emptyMap(),
    val userVars: Map<String, String> = emptyMap(),
    val defLocale: String = "zh-CN",
    val defVoice: String = "default"
)

/** 单个音色的扩展样式/参数元数据（如 MultiTTS extendUI、默认语速/音量/音调与头像） */
@Serializable
data class VoiceStyleMeta(
    val voiceId: String,
    val avatarRelativePath: String = "",
    val defaultSpeed: Float = 1.0f,
    val defaultPitch: Float = 1.0f,
    val defaultVolume: Float = 1.0f,
    val defaultStyle: String = "",
    val defaultRole: String = "",
    val styleOptions: Map<String, String> = emptyMap(),
    val roleOptions: Map<String, String> = emptyMap(),
    val speakerIndex: Int = -1
)

/** 已安装到应用私有目录的统一语音包记录 */
@Serializable
data class InstalledVoicePack(
    val packId: String,
    val engineCode: String,
    val name: String,
    val category: VoicePackCategory,
    val format: VoicePackFormat,
    val installDirPath: String,
    val diskSizeBytes: Long = 0L,
    val voiceCount: Int = 0,
    val enabled: Boolean = true,
    val importedAtMs: Long = System.currentTimeMillis(),
    val modelSpec: OfflineModelSpec? = null,
    val onlineCredentials: OnlineEngineCredentials? = null,
    val jsPluginSpec: JsPluginSpec? = null,
    val avatarDirPath: String = "",
    val note: String = ""
)

/** 持久化注册表快照 */
@Serializable
data class InstalledVoicePackRegistry(
    val version: Int = 1,
    val packs: Map<String, InstalledVoicePack> = emptyMap(),
    val voiceStyles: Map<String, VoiceStyleMeta> = emptyMap()
)

/** 检测到原版 MultiTTS 商业闭源加密离线包时抛出的友好异常 */
class UnsupportedCommercialOfflinePackException(
    val vendorLabel: String,
    message: String
) : IllegalArgumentException(message)
