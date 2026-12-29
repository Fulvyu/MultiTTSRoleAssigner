package com.multitts.assigner.proxy.bridge

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.VoicePackCodec
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.compat.VoiceSwitchStatus
import com.multitts.assigner.proxy.compat.VoiceTier
import com.multitts.assigner.proxy.rules.AudioEffectDecoder
import com.multitts.assigner.proxy.rules.SoundAndRuleRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class DownstreamProbeResult(
    val forwarderOnline: Boolean,
    val systemMultiTtsInstalled: Boolean,
    val discoveredVoicesCount: Int,
    val activeChannelName: String,
    val message: String,
    val androidMultiTtsReady: Boolean = false,
    val androidTtsVoiceCount: Int = 0,
    val sampleVoiceNames: List<String> = emptyList()
)

data class SynthesisOutcome(
    val wavBytes: ByteArray,
    val status: VoiceSwitchStatus,
    val detail: String
)

data class SynthesizedBatchResult(
    val wavBytes: ByteArray,
    val dialogueTotal: Int,
    val dialogueHits: Int,
    val soundEffectsTriggered: Int,
    val lastFallbackDetail: String?
)

data class SelfDiagnosticReport(
    val multiTtsInstalled: Boolean,
    val ttsInitOk: Boolean,
    val enumeratedVoiceCount: Int,
    val sampleVoiceNames: List<String>,
    val voiceTests: List<String>,
    val forwarderOnline: Boolean,
    val summary: String
)

/**
 * 下游原版 MultiTTS (org.nobody.multitts) 驱动客户端：
 *   1. DIRECT_ANDROID_TTS（默认推荐）：通过 Android TextToSpeech 绑定 org.nobody.multitts，
 *      采用「独立旁白句柄 + 专用角色切音句柄」双实例机制：
 *      - 旁白从不调用 setVoice(...)，100% 跟随原版 MultiTTS 当前主发音人；
 *      - 对话/主角/系统优先按完整 voiceId（如 bytedance_BV119_24k）匹配 tts.voices 并调 setVoice；
 *      - 若 MultiTTS 音色过多导致 Binder 枚举超限返回空表，自动直构 Voice(voiceId, ...) 调用 setVoice；
 *   2. HTTP_FORWARDER：兼容第三方或支持 ?voice= 参数的本地 HTTP 转发服务 (/forward)，失败时降级直控切音；
 *   3. ANCHOR_COMPAT：针对老版无 setVoice 的 MultiTTS，注入零宽锚点标签配合 roles.yaml 触发角色切音。
 */
class MultiTtsDownstreamClient(
    private val context: Context?,
    private val soundAndRuleRepository: SoundAndRuleRepository? = null,
    private val audioEffectDecoder: AudioEffectDecoder? = null,
    private val onlineEngineConfigStore: OnlineEngineConfigStore? = null,
    private val onlineTtsClient: OnlineTtsClient? = null
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(15000, TimeUnit.MILLISECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val synthMutex = Mutex()

    // 独立旁白句柄：绝不调用 setVoice(...)，保证跟随原版 MultiTTS 当前主发音人
    private var narratorTts: TextToSpeech? = null
    private var narratorReady: CompletableDeferred<Boolean>? = null

    // 专用角色切音句柄：只用于 setVoice(...) 切换指定角色/系统/主角音色
    private var roleTts: TextToSpeech? = null
    private var roleReady: CompletableDeferred<Boolean>? = null
    private var defaultVoiceSnapshot: Voice? = null
    private var cachedRoleVoices: Set<Voice>? = null
    private var lastRoleVoiceApplied: String? = null

    // 正在执行中的合成句柄，供用户点击停止、切换试听或实时听书抢占后台预读时立即中断
    @Volatile
    private var activeTtsForCancel: TextToSpeech? = null
    @Volatile
    private var activeSynthDone: CompletableDeferred<Boolean>? = null

    // 8774 HTTP 转发器熔断冷却与后台预读实时抢占状态
    @Volatile
    internal var forwarderDeadUntilMs: Long = 0L
    @Volatile
    internal var forwarderHttpAttemptsForTest: Long = 0L
    @Volatile
    private var backgroundSynthRunning: Boolean = false
    @Volatile
    private var activeLiveRequestCount: Int = 0
    @Volatile
    internal var lastLiveRequestEndedAtMs: Long = 0L

    internal fun isForwarderInCooldown(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < forwarderDeadUntilMs

    internal fun resetForwarderCooldown() {
        forwarderDeadUntilMs = 0L
    }

    internal fun markForwarderDead(nowMs: Long = System.currentTimeMillis(), cooldownMs: Long = 60_000L) {
        forwarderDeadUntilMs = nowMs + cooldownMs
    }

    fun notifyLiveRequestStart() {
        activeLiveRequestCount++
        preemptBackgroundSynthesisForLiveRequest()
    }

    fun notifyLiveRequestEnd() {
        activeLiveRequestCount = (activeLiveRequestCount - 1).coerceAtLeast(0)
        lastLiveRequestEndedAtMs = System.currentTimeMillis()
    }

    /** 若当前持有 synthMutex 的是后台预读，立刻中断底层 TTS 合成以秒释放互斥锁给实时听书 */
    fun preemptBackgroundSynthesisForLiveRequest() {
        if (backgroundSynthRunning) {
            cancelActiveSynthesis()
        }
    }

    /** 立即中断正在等待底层 MultiTTS 返回的合成任务（用于试听切换/停止，免等超时） */
    fun cancelActiveSynthesis() {
        activeSynthDone?.complete(false)
        runCatching { activeTtsForCancel?.stop() }
    }

    suspend fun probeStatus(settings: ProxySettings): DownstreamProbeResult = withContext(Dispatchers.IO) {
        val baseUrl = "http://${settings.downstreamHost}:${settings.downstreamPort}"
        val voices = fetchForwarderVoices(baseUrl)
        val forwarderSynthOk = voices != null || probeForwarderEndpoint(baseUrl)
        if (forwarderSynthOk) {
            resetForwarderCooldown()
        }
        val hasPkg = isMultiTtsInstalled()

        var androidReady = false
        var androidVoiceCount = 0
        var samples = emptyList<String>()
        if (hasPkg && context != null) {
            synthMutex.withLock {
                val roleInst = ensureRoleTts(context)
                androidReady = roleInst != null
                if (roleInst != null) {
                    val catalog = getOrFetchVoiceCatalog(roleInst)
                    androidVoiceCount = catalog.size
                    samples = catalog.take(5).map { it.name }
                }
            }
        }

        val effectiveMode = resolveEffectiveMode(settings)
        val onlineVoiceCount = onlineEngineConfigStore?.current()?.onlineVoiceIds?.size ?: 0
        val channel = when {
            effectiveMode == DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH && hasPkg ->
                if (onlineVoiceCount > 0) "MultiTTS <<标注>>直通 + 在线直连路由" else "MultiTTS <<角色名>> 标注直通"
            effectiveMode == DownstreamMode.HTTP_FORWARDER && forwarderSynthOk ->
                "HTTP 转发服务 (${settings.downstreamHost}:${settings.downstreamPort})"
            effectiveMode == DownstreamMode.ANCHOR_COMPAT && hasPkg ->
                "隐形锚点兼容模式 (org.nobody.multitts)"
            hasPkg ->
                "直控原版 MultiTTS (逐句 setVoice 切音)"
            onlineVoiceCount > 0 ->
                "仅在线原生直连 ($onlineVoiceCount 个在线发音人)"
            forwarderSynthOk ->
                "HTTP 转发服务 (${settings.downstreamHost}:${settings.downstreamPort})"
            else ->
                "未检测到原版 MultiTTS (org.nobody.multitts)"
        }

        val msg = when {
            effectiveMode == DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH && hasPkg ->
                "原生 <<角色名>> 标注整段直通已就绪（保留引号与原版音效，需在 MultiTTS 开启「合成对话」并导入 roles.zip）" +
                    if (onlineVoiceCount > 0) "；并支持 $onlineVoiceCount 个在线音色原生混播" else ""
            effectiveMode == DownstreamMode.DIRECT_ANDROID_TTS && hasPkg -> {
                val fwdTag = if (forwarderSynthOk && settings.useDownstreamForwarder) "（HTTP 转发在线，优先直转）" else ""
                if (androidReady) {
                    val countDesc = if (androidVoiceCount > 0) "枚举到 $androidVoiceCount 个真实音色" else "音色表较大将直构 voiceId 切音"
                    "逐句直控切音已就绪$fwdTag（$countDesc）；请在 MultiTTS 关闭「合成对话」，试听与听书共用同一套切音"
                } else {
                    "逐句直控切音已就绪$fwdTag；请在 MultiTTS 关闭「合成对话」，免导出 roles.zip"
                }
            }
            effectiveMode == DownstreamMode.HTTP_FORWARDER && forwarderSynthOk ->
                "已连接 HTTP 转发服务 ($baseUrl)，读取到 ${voices?.size ?: 0} 个发音人"
            effectiveMode == DownstreamMode.ANCHOR_COMPAT && hasPkg ->
                "隐形锚点兼容模式已就绪（需在 MultiTTS 导入锚点兼容包）"
            onlineVoiceCount > 0 ->
                "已加载 $onlineVoiceCount 个在线发音人（可原生直连发声；离线角色需安装原版 MultiTTS）"
            hasPkg ->
                "未探测到有效的 $baseUrl HTTP 转发接口；已可切换为「MultiTTS <<标注>>直通」"
            else ->
                "本机未安装原版 MultiTTS (org.nobody.multitts) 且未导入在线引擎"
        }

        DownstreamProbeResult(
            forwarderOnline = forwarderSynthOk,
            systemMultiTtsInstalled = hasPkg,
            discoveredVoicesCount = voices?.size ?: androidVoiceCount,
            activeChannelName = channel,
            message = msg,
            androidMultiTtsReady = androidReady,
            androidTtsVoiceCount = androidVoiceCount,
            sampleVoiceNames = samples
        )
    }

    /** 从本机原版 MultiTTS 读取暴露给 Android TTS 的真实 Voice.name 集合 */
    suspend fun fetchInstalledAndroidTtsVoiceIds(): Set<String> = synthMutex.withLock {
        val ctx = context ?: return@withLock emptySet()
        val inst = ensureRoleTts(ctx) ?: return@withLock emptySet()
        getOrFetchVoiceCatalog(inst).mapTo(LinkedHashSet()) { it.name }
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

    /** 一键自检原版 MultiTTS 切音能力，返回真实枚举数量、样本名与切音实测结果 */
    suspend fun runSelfDiagnostic(
        testVoices: List<Pair<String, String>>,
        settings: ProxySettings
    ): SelfDiagnosticReport = synthMutex.withLock {
        val hasPkg = isMultiTtsInstalled()
        val baseUrl = "http://${settings.downstreamHost}:${settings.downstreamPort}"
        val forwarderOk = withContext(Dispatchers.IO) { probeForwarderEndpoint(baseUrl) }
        val ctx = context
        if (!hasPkg || ctx == null) {
            return@withLock SelfDiagnosticReport(
                multiTtsInstalled = hasPkg,
                ttsInitOk = false,
                enumeratedVoiceCount = 0,
                sampleVoiceNames = emptyList(),
                voiceTests = emptyList(),
                forwarderOnline = forwarderOk,
                summary = if (!hasPkg) "未检测到原版 MultiTTS (org.nobody.multitts)" else "无应用上下文"
            )
        }

        val roleInst = ensureRoleTts(ctx)
        if (roleInst == null) {
            return@withLock SelfDiagnosticReport(
                multiTtsInstalled = true,
                ttsInitOk = false,
                enumeratedVoiceCount = 0,
                sampleVoiceNames = emptyList(),
                voiceTests = emptyList(),
                forwarderOnline = forwarderOk,
                summary = "绑定 org.nobody.multitts 初始化失败或超时，请先手动打开一次原版 MultiTTS 并授予后台权限"
            )
        }

        val catalog = getOrFetchVoiceCatalog(roleInst)
        val samples = catalog.take(6).map { it.name }
        val results = ArrayList<String>()

        // 1. 测试原生 <<角色名>> 标注直通通道（narratorTts）
        val narInst = ensureNarratorTts(ctx)
        val narBytes = if (narInst != null) {
            synthesizeOnInstance(narInst, "旁白测试。", 50)?.size ?: 0
        } else 0
        results.add("原版 MultiTTS 主通道：${if (narBytes > 44) "成功 (${narBytes}B)" else "未出声"}")

        if (narInst != null && settings.downstreamMode == DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH) {
            val markupSample = "“<<青年男>>你好，我是青年男。”“<<青年女>>收到，切音已就绪。”"
            val markupBytes = synthesizeOnInstance(narInst, markupSample, 50)?.size ?: 0
            results.add("<<角色名>>标注直通：$markupSample -> ${if (markupBytes > 44) "成功产出 ${markupBytes}B" else "未出声"}")
        }

        for ((voiceId, voiceCode) in testVoices.take(2)) {
            if (voiceId.isBlank() && voiceCode.isBlank()) continue
            val (status, detail) = applyVoiceOnRoleTts(roleInst, voiceId, voiceCode, "")
            val wavSize = if (status == VoiceSwitchStatus.CATALOG_MATCH || status == VoiceSwitchStatus.SYNTHETIC_VOICE_OK) {
                synthesizeOnInstance(roleInst, "角色切音测试。", 50)?.size ?: 0
            } else 0
            results.add("直控setVoice($voiceId) -> $detail${if (wavSize > 44) " · 产出 ${wavSize}B" else ""}")
        }

        val catalogNote = if (catalog.isNotEmpty()) {
            "枚举到 ${catalog.size} 个系统音色（样本：${samples.take(3).joinToString(", ")}）"
        } else {
            "tts.voices 返回空（常见于 MultiTTS 音色过多触发 Binder 上限），已自动使用直构 Voice 切音"
        }
        SelfDiagnosticReport(
            multiTtsInstalled = true,
            ttsInitOk = true,
            enumeratedVoiceCount = catalog.size,
            sampleVoiceNames = samples,
            voiceTests = results,
            forwarderOnline = forwarderOk,
            summary = "org.nobody.multitts 已连接：$catalogNote"
        )
    }

    /**
     * 合成单条音效片段：优先本地直接解码已内置/导入的 MP3（不受原版 MultiTTS 静音裁剪影响），
     * 缺失本地包时自动兜底通过 roleTts 调用原版 MultiTTS 的 Audios 音色；均不可用则静默略过。
     */
    suspend fun synthesizeSoundEffect(
        cue: String,
        speakerId: String,
        mp3FileName: String,
        displayName: String,
        settings: ProxySettings
    ): SynthesisOutcome {
        val repo = soundAndRuleRepository
        val decoder = audioEffectDecoder
        if (repo != null && decoder != null && mp3FileName.isNotBlank()) {
            val mp3Bytes = withContext(Dispatchers.IO) { repo.readAudioEffectMp3Bytes(mp3FileName) }
            if (mp3Bytes != null && mp3Bytes.isNotEmpty()) {
                val wav = withContext(Dispatchers.Default) {
                    decoder.decodeAudioBytesToWav(mp3FileName, mp3Bytes, settings.soundEffectVolume)
                }
                if (wav != null && wav.size > 44) {
                    return SynthesisOutcome(
                        wavBytes = wav,
                        status = VoiceSwitchStatus.LOCAL_SOUND_EFFECT,
                        detail = "本地音效(${displayName.ifBlank { cue }})"
                    )
                }
            }
        }

        // 兜底通道：直控原版 MultiTTS 调用 Audios 音色
        val ctx = context
        if (ctx != null && speakerId.isNotBlank()) {
            val fallbackOutcome = synthMutex.withLock {
                val roleInst = ensureRoleTts(ctx)
                if (roleInst != null) {
                    val code = speakerId.removePrefix("audio_")
                    val (status, _) = applyVoiceOnRoleTts(roleInst, speakerId, code, displayName)
                    if (status == VoiceSwitchStatus.CATALOG_MATCH || status == VoiceSwitchStatus.SYNTHETIC_VOICE_OK) {
                        val wav = synthesizeOnInstance(roleInst, "。", 50)
                        if (wav != null && wav.size > 44) {
                            return@withLock SynthesisOutcome(
                                wavBytes = wav,
                                status = VoiceSwitchStatus.MULTITTS_SOUND_EFFECT,
                                detail = "MultiTTS音效(${displayName.ifBlank { cue }})"
                            )
                        }
                    }
                }
                null
            }
            if (fallbackOutcome != null) return fallbackOutcome
        }

        return SynthesisOutcome(
            wavBytes = ByteArray(0),
            status = VoiceSwitchStatus.SOUND_EFFECT_SKIPPED,
            detail = "音效跳过(${displayName.ifBlank { cue }})"
        )
    }

    /**
     * 统一编排一段话内的音效、在线/离线混合人声路由，以及全离线 `<<角色名>>` 整段直通：
     *   - 全离线且未启用/包含本地音效、且处于 MULTITTS_MARKUP_PASSTHROUGH：整段原地注入 `<<角色名>>` 一次直通原版 MultiTTS；
     *   - 含在线音色或包含本地解码 MP3 音效：按发音人逐片路由（在线走原生直连，离线走 `<<角色名>>` 或兼容模式），再无缝混拼 WAV。
     */
    suspend fun synthesizeDecisionsWav(
        decisions: List<AttributionDecision>,
        bookKey: String,
        speed: Int,
        settings: ProxySettings,
        roleRegistry: RoleRegistry? = null,
        diagnostics: ProxyDiagnosticsTracker? = null,
        originalParagraph: String = "",
        isBackgroundPreload: Boolean = false
    ): SynthesizedBatchResult {
        if (isBackgroundPreload && activeLiveRequestCount > 0) {
            return SynthesizedBatchResult(ByteArray(0), 0, 0, 0, null)
        }
        // 整段已被广告/非正文过滤器跳过或无可发声片段时，返回 30ms 极短静音 WAV，杜绝直通模式误读原始段落
        if (decisions.isEmpty()) {
            return SynthesizedBatchResult(
                wavBytes = WavAudioUtils.buildSilentWav(24000, 30),
                dialogueTotal = 0,
                dialogueHits = 0,
                soundEffectsTriggered = 0,
                lastFallbackDetail = null
            )
        }
        val routePlan = inspectBatchRoutingPlan(decisions, settings, roleRegistry, originalParagraph)

        // 路径 A：全离线 <<角色名>> 整段直通（保留原文引号、不拆碎旁白，且 100% 触发原版 MultiTTS 角色与自带规则）
        if (routePlan == BatchRoutingPlan.WHOLE_PARAGRAPH_MARKUP_PASSTHROUGH && originalParagraph.isNotBlank()) {
            val injected = MultiTtsMarkupInjector.injectRoleMarkup(
                originalParagraph = originalParagraph,
                decisions = decisions,
                roleRegistry = roleRegistry,
                bookGroup = bookKey,
                settings = settings
            )
            val speechPayload = if (settings.enableReadingRules && soundAndRuleRepository?.hasAnyReadingRulesReady() == true) {
                soundAndRuleRepository.engine.applyReadingRulesToSpeechText(
                    text = injected.annotatedText,
                    settings = settings,
                    collectTraces = false,
                    preserveRoleMarkup = true
                ).first.ifBlank { injected.annotatedText }
            } else {
                injected.annotatedText
            }
            // 完全以本软件设置的语速为准（忽略阅读 App 的语速滑块，50 = 1.0x）
            val globalSpeed = (50f * settings.globalVoiceSpeed).toInt().coerceIn(25, 100)
            val outcome = synthesizeMarkupPassthroughOnNarrator(
                annotatedText = speechPayload,
                injectedTags = injected.injectedTags,
                speed = globalSpeed,
                pitch = settings.globalVoicePitch,
                volume = settings.globalVoiceVolume,
                isBackgroundPreload = isBackgroundPreload
            )
            if (isBackgroundPreload && (outcome.wavBytes.size <= 44 || activeLiveRequestCount > 0)) {
                return SynthesizedBatchResult(ByteArray(0), 0, 0, 0, null)
            }
            diagnostics?.recordSynthesisOutcome(outcome)
            val dlgTotal = decisions.count { it.segment.type != SegmentType.NARRATION && it.segment.type != SegmentType.SOUND_EFFECT }
            val dlgHits = if (outcome.status == VoiceSwitchStatus.MARKUP_PASSTHROUGH) dlgTotal else 0
            return SynthesizedBatchResult(
                wavBytes = outcome.wavBytes,
                dialogueTotal = dlgTotal,
                dialogueHits = dlgHits,
                soundEffectsTriggered = 0,
                lastFallbackDetail = if (outcome.status == VoiceSwitchStatus.SILENT_FALLBACK) outcome.detail else null
            )
        }

        // 路径 B：混合（在线+离线）、带本地 MP3 音效，或传统逐句控制模式
        val chunksWithPause = ArrayList<Pair<ByteArray, Int>>(decisions.size)
        val triggeredEffectNames = ArrayList<String>()
        var dialogueTotal = 0
        var dialogueHits = 0
        var sfxCount = 0
        var lastFallbackDetail: String? = null

        for (dec in decisions) {
            if (isBackgroundPreload && activeLiveRequestCount > 0) {
                return SynthesizedBatchResult(ByteArray(0), 0, 0, 0, null)
            }
            if (dec.segment.type == SegmentType.SOUND_EFFECT) {
                val outcome = synthesizeSoundEffect(
                    cue = dec.segment.text,
                    speakerId = dec.assignedVoiceId,
                    mp3FileName = dec.assignedVoiceCode,
                    displayName = dec.speakerDisplayName,
                    settings = settings
                )
                diagnostics?.recordSynthesisOutcome(outcome)
                if (outcome.wavBytes.size > 44) {
                    chunksWithPause.add(outcome.wavBytes to settings.soundEffectGapMs)
                    sfxCount++
                    triggeredEffectNames.add(dec.speakerDisplayName.ifBlank { dec.segment.text })
                }
                continue
            }

            val isNar = dec.segment.type == SegmentType.NARRATION
            val onlineVoice = isDecisionOnline(dec, roleRegistry)
            val (segSpeedMul, segPitch, segVolume) = resolveSegmentAudioTuning(dec, settings, roleRegistry)
            // 完全以本软件全局 × 单音色语速为准（忽略阅读 App 的语速滑块，50 = 1.0x）
            val effectiveSegSpeed = (50f * segSpeedMul).toInt().coerceIn(25, 100)
            var outcome: SynthesisOutcome? = null

            if (onlineVoice && onlineTtsClient != null) {
                val engineCode = resolveEngineCode(dec, roleRegistry)
                val speakerCode = resolveSpeakerCode(dec, roleRegistry)
                outcome = onlineTtsClient.synthesizeOnlineWav(
                    text = dec.segment.text,
                    voiceId = dec.assignedVoiceId,
                    engineCode = engineCode,
                    speakerCode = speakerCode,
                    voiceDisplayName = dec.assignedVoiceName,
                    speed = effectiveSegSpeed,
                    pitch = segPitch,
                    volume = segVolume
                )
            }

            if (outcome == null) {
                val subChunks = LongSentenceProsodyStabilizer.splitForOfflineTts(
                    text = dec.segment.text,
                    enabled = settings.enableLongSentenceProsodyProtection,
                    thresholdChars = settings.longSentenceSplitThreshold
                )
                if (subChunks.size <= 1) {
                    val singleText = subChunks.firstOrNull()?.text ?: dec.segment.text
                    outcome = synthesizeOfflineSingleText(
                        text = singleText,
                        dec = dec,
                        bookKey = bookKey,
                        originalParagraph = originalParagraph,
                        isNar = isNar,
                        effectiveSegSpeed = effectiveSegSpeed,
                        segPitch = segPitch,
                        segVolume = segVolume,
                        settings = settings,
                        roleRegistry = roleRegistry,
                        isBackgroundPreload = isBackgroundPreload
                    )
                } else {
                    val subWavsWithGap = ArrayList<Pair<ByteArray, Int>>(subChunks.size)
                    var representativeStatus: VoiceSwitchStatus = if (isNar) VoiceSwitchStatus.NARRATOR_DEFAULT else VoiceSwitchStatus.SILENT_FALLBACK
                    var representativeDetail = ""
                    var prevConvertedFromComma = false
                    for ((subIdx, sub) in subChunks.withIndex()) {
                        if (isBackgroundPreload && activeLiveRequestCount > 0) {
                            return SynthesizedBatchResult(ByteArray(0), 0, 0, 0, null)
                        }
                        val subOut = synthesizeOfflineSingleText(
                            text = sub.text,
                            dec = dec,
                            bookKey = bookKey,
                            originalParagraph = originalParagraph,
                            isNar = isNar,
                            effectiveSegSpeed = effectiveSegSpeed,
                            segPitch = segPitch,
                            segVolume = segVolume,
                            settings = settings,
                            roleRegistry = roleRegistry,
                            isBackgroundPreload = isBackgroundPreload
                        )
                        if (subIdx == 0 || representativeStatus == VoiceSwitchStatus.SILENT_FALLBACK) {
                            representativeStatus = subOut.status
                            representativeDetail = subOut.detail
                        }
                        if (subOut.wavBytes.size > 44) {
                            var processedWav = subOut.wavBytes
                            if (prevConvertedFromComma) {
                                processedWav = WavAudioUtils.trimLeadingSilenceForSeamlessJoin(processedWav)
                            }
                            if (sub.convertedFromComma) {
                                processedWav = WavAudioUtils.trimTrailingSilenceForSeamlessJoin(processedWav)
                            }
                            subWavsWithGap.add(processedWav to sub.pauseAfterMs)
                        }
                        prevConvertedFromComma = sub.convertedFromComma
                    }
                    val mergedSubWav = if (subWavsWithGap.isNotEmpty()) {
                        WavAudioUtils.mergeWavsWithGaps(subWavsWithGap)
                    } else if (isBackgroundPreload) {
                        ByteArray(0)
                    } else {
                        WavAudioUtils.buildSilentWav(24000, 120)
                    }
                    outcome = SynthesisOutcome(
                        wavBytes = mergedSubWav,
                        status = representativeStatus,
                        detail = if (representativeDetail.isNotBlank()) {
                            "$representativeDetail · 长句护航(${subChunks.size}片)"
                        } else {
                            "长句护航(${subChunks.size}片)"
                        }
                    )
                }
            }

            if (isBackgroundPreload && (outcome.wavBytes.size <= 44 || activeLiveRequestCount > 0)) {
                return SynthesizedBatchResult(ByteArray(0), 0, 0, 0, null)
            }
            diagnostics?.recordSynthesisOutcome(outcome)
            if (outcome.wavBytes.size > 44) {
                chunksWithPause.add(outcome.wavBytes to settings.pauseBetweenRolesMs)
            }
            if (!isNar) {
                dialogueTotal++
                if (outcome.status == VoiceSwitchStatus.CATALOG_MATCH ||
                    outcome.status == VoiceSwitchStatus.SYNTHETIC_VOICE_OK ||
                    outcome.status == VoiceSwitchStatus.FORWARDER_HTTP ||
                    outcome.status == VoiceSwitchStatus.ANCHOR_INJECTED ||
                    outcome.status == VoiceSwitchStatus.MARKUP_PASSTHROUGH ||
                    outcome.status == VoiceSwitchStatus.ONLINE_EDGE_TTS ||
                    outcome.status == VoiceSwitchStatus.ONLINE_HTTP_TTS
                ) {
                    dialogueHits++
                } else if (outcome.status == VoiceSwitchStatus.VOICE_REJECTED_FALLBACK) {
                    lastFallbackDetail = outcome.detail
                }
            }
        }

        if (triggeredEffectNames.isNotEmpty()) {
            diagnostics?.recordParagraphSoundEffects(triggeredEffectNames)
        }

        val merged = WavAudioUtils.mergeWavsWithGaps(chunksWithPause)
        return SynthesizedBatchResult(
            wavBytes = merged,
            dialogueTotal = dialogueTotal,
            dialogueHits = dialogueHits,
            soundEffectsTriggered = sfxCount,
            lastFallbackDetail = lastFallbackDetail
        )
    }

    enum class BatchRoutingPlan {
        WHOLE_PARAGRAPH_MARKUP_PASSTHROUGH,
        SEGMENTED_HYBRID_ROUTING
    }

    /** 判定当前段落批处理路由计划（纯函数逻辑，便于单元测试直接校验） */
    fun inspectBatchRoutingPlan(
        decisions: List<AttributionDecision>,
        settings: ProxySettings,
        roleRegistry: RoleRegistry? = null,
        originalParagraph: String = ""
    ): BatchRoutingPlan {
        if (settings.downstreamMode != DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH || originalParagraph.isBlank()) {
            return BatchRoutingPlan.SEGMENTED_HYBRID_ROUTING
        }
        val hasLocalSfx = decisions.any { it.segment.type == SegmentType.SOUND_EFFECT }
        if (hasLocalSfx) {
            return BatchRoutingPlan.SEGMENTED_HYBRID_ROUTING
        }
        val hasOnlineVoice = decisions.any {
            it.segment.type != SegmentType.SOUND_EFFECT && isDecisionOnline(it, roleRegistry)
        }
        val hasPerVoiceTuning = decisions.any { dec ->
            if (dec.segment.type == SegmentType.SOUND_EFFECT) return@any false
            val v = roleRegistry?.findVoice(dec.assignedVoiceId)
                ?: dec.assignedVoiceCode.takeIf { it.isNotBlank() }?.let { roleRegistry?.findVoice(it) }
            v != null && (
                kotlin.math.abs(v.speed - 1.0f) >= 0.01f ||
                    kotlin.math.abs(v.pitch - 1.0f) >= 0.01f ||
                    kotlin.math.abs(v.volume - 1.0f) >= 0.01f
                )
        }
        val hasLongSentenceNeedingSplit = settings.enableLongSentenceProsodyProtection &&
            settings.longSentenceSplitThreshold > 0 &&
            decisions.any { dec ->
                dec.segment.type != SegmentType.SOUND_EFFECT &&
                    LongSentenceProsodyStabilizer.needsSplit(dec.segment.text, settings)
            }
        return if (hasOnlineVoice || hasPerVoiceTuning || hasLongSentenceNeedingSplit) {
            BatchRoutingPlan.SEGMENTED_HYBRID_ROUTING
        } else {
            BatchRoutingPlan.WHOLE_PARAGRAPH_MARKUP_PASSTHROUGH
        }
    }

    private suspend fun synthesizeOfflineSingleText(
        text: String,
        dec: AttributionDecision,
        bookKey: String,
        originalParagraph: String,
        isNar: Boolean,
        effectiveSegSpeed: Int,
        segPitch: Float,
        segVolume: Float,
        settings: ProxySettings,
        roleRegistry: RoleRegistry?,
        isBackgroundPreload: Boolean
    ): SynthesisOutcome {
        return if (settings.downstreamMode == DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH) {
            val needsMarkup = when (dec.segment.type) {
                SegmentType.DIALOGUE, SegmentType.THOUGHT -> true
                SegmentType.SYSTEM -> settings.injectSystemMarkup
                else -> false
            }
            if (needsMarkup) {
                val tag = MultiTtsMarkupInjector.resolveRoleTag(
                    dec = dec,
                    roleRegistry = roleRegistry,
                    bookGroup = bookKey,
                    settings = settings,
                    context = originalParagraph
                )
                val wrapped = MultiTtsMarkupInjector.wrapSingleUtterance(tag, text)
                synthesizeMarkupPassthroughOnNarrator(
                    wrapped,
                    listOf(tag),
                    effectiveSegSpeed,
                    segPitch,
                    segVolume,
                    isBackgroundPreload = isBackgroundPreload
                )
            } else {
                synthesizePlainNarratorSegment(
                    text,
                    effectiveSegSpeed,
                    segPitch,
                    segVolume,
                    isBackgroundPreload = isBackgroundPreload
                )
            }
        } else {
            val anchorTag = if (settings.downstreamMode == DownstreamMode.ANCHOR_COMPAT && !isNar) {
                roleRegistry?.findAnchorTagForSpeaker(bookKey, dec.speakerKey)
            } else {
                null
            }
            synthesizeSegmentWithDiagnostics(
                text = text,
                voiceId = dec.assignedVoiceId,
                voiceCode = dec.assignedVoiceCode,
                voiceDisplayName = dec.assignedVoiceName,
                isNarration = isNar,
                speed = effectiveSegSpeed,
                settings = settings,
                fallbackAnchorTag = anchorTag,
                pitch = segPitch,
                volume = segVolume,
                isBackgroundPreload = isBackgroundPreload
            )
        }
    }

    internal fun isDecisionOnline(dec: AttributionDecision, roleRegistry: RoleRegistry?): Boolean {
        if (dec.segment.type == SegmentType.SOUND_EFFECT) return false
        val voice = roleRegistry?.findVoice(dec.assignedVoiceId)
            ?: dec.assignedVoiceCode.takeIf { it.isNotBlank() }?.let { roleRegistry?.findVoice(it) }
        if (voice?.isOnline == true) return true
        val engineCode = voice?.engineCode ?: dec.assignedVoiceId.substringBefore('_', "")
        val speakerCode = voice?.speakerCode ?: dec.assignedVoiceCode
        return onlineEngineConfigStore?.isVoiceOnline(dec.assignedVoiceId, engineCode, speakerCode) == true
    }

    private fun resolveEngineCode(dec: AttributionDecision, roleRegistry: RoleRegistry?): String {
        val voice = roleRegistry?.findVoice(dec.assignedVoiceId)
        return voice?.engineCode ?: dec.assignedVoiceId.substringBefore('_', "")
    }

    private fun resolveSpeakerCode(dec: AttributionDecision, roleRegistry: RoleRegistry?): String {
        val voice = roleRegistry?.findVoice(dec.assignedVoiceId)
        return voice?.speakerCode ?: dec.assignedVoiceCode.ifBlank { dec.assignedVoiceId.substringAfter('_', dec.assignedVoiceId) }
    }

    private fun resolveSegmentAudioTuning(
        dec: AttributionDecision,
        settings: ProxySettings,
        roleRegistry: RoleRegistry?
    ): Triple<Float, Float, Float> {
        val voice = roleRegistry?.findVoice(dec.assignedVoiceId)
            ?: dec.assignedVoiceCode.takeIf { it.isNotBlank() }?.let { roleRegistry?.findVoice(it) }
        val speedMul = (settings.globalVoiceSpeed * (voice?.speed ?: 1.0f)).coerceIn(0.5f, 2.0f)
        val pitchMul = (settings.globalVoicePitch * (voice?.pitch ?: 1.0f)).coerceIn(0.5f, 2.0f)
        val volumeMul = (settings.globalVoiceVolume * (voice?.volume ?: 1.0f)).coerceIn(0.2f, 2.0f)
        return Triple(speedMul, pitchMul, volumeMul)
    }

    private suspend fun synthesizeMarkupPassthroughOnNarrator(
        annotatedText: String,
        injectedTags: List<String>,
        speed: Int,
        pitch: Float = 1.0f,
        volume: Float = 1.0f,
        isBackgroundPreload: Boolean = false
    ): SynthesisOutcome = synthMutex.withLock {
        if (isBackgroundPreload && activeLiveRequestCount > 0) {
            return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
        }
        val ctx = context
        if (ctx != null) {
            val narInst = ensureNarratorTts(ctx)
            if (narInst != null) {
                if (isBackgroundPreload) backgroundSynthRunning = true
                var wav = try {
                    synthesizeOnInstance(narInst, annotatedText, speed, pitch, volume)
                } finally {
                    if (isBackgroundPreload) backgroundSynthRunning = false
                }
                if (isBackgroundPreload && activeLiveRequestCount > 0) {
                    return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
                }
                if ((wav == null || wav.size <= 44) && !isTtsConnectionAlive(narInst)) {
                    teardownAllTtsConnections()
                    delay(200L)
                    val retryNar = ensureNarratorTts(ctx)
                    if (retryNar != null) {
                        if (isBackgroundPreload) backgroundSynthRunning = true
                        wav = try {
                            synthesizeOnInstance(retryNar, annotatedText, speed, pitch, volume)
                        } finally {
                            if (isBackgroundPreload) backgroundSynthRunning = false
                        }
                    }
                }
                if (wav != null && wav.size > 44) {
                    val tagSummary = injectedTags.distinct().take(3).joinToString("、")
                    val detail = if (tagSummary.isNotBlank()) "标注直通($tagSummary)" else "旁白→MultiTTS主音色"
                    return@withLock SynthesisOutcome(
                        wavBytes = wav,
                        status = if (injectedTags.isNotEmpty()) VoiceSwitchStatus.MARKUP_PASSTHROUGH else VoiceSwitchStatus.NARRATOR_DEFAULT,
                        detail = detail
                    )
                }
            }
        }
        SynthesisOutcome(
            wavBytes = if (isBackgroundPreload) ByteArray(0) else WavAudioUtils.buildSilentWav(24000, 120),
            status = VoiceSwitchStatus.SILENT_FALLBACK,
            detail = "下游 MultiTTS 无响应，已输出静音占位"
        )
    }

    private suspend fun synthesizePlainNarratorSegment(
        text: String,
        speed: Int,
        pitch: Float = 1.0f,
        volume: Float = 1.0f,
        isBackgroundPreload: Boolean = false
    ): SynthesisOutcome = synthMutex.withLock {
        if (isBackgroundPreload && activeLiveRequestCount > 0) {
            return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
        }
        val ctx = context
        if (ctx != null) {
            val narInst = ensureNarratorTts(ctx)
            if (narInst != null) {
                if (isBackgroundPreload) backgroundSynthRunning = true
                var wav = try {
                    synthesizeOnInstance(narInst, text, speed, pitch, volume)
                } finally {
                    if (isBackgroundPreload) backgroundSynthRunning = false
                }
                if (isBackgroundPreload && activeLiveRequestCount > 0) {
                    return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
                }
                if ((wav == null || wav.size <= 44) && !isTtsConnectionAlive(narInst)) {
                    teardownAllTtsConnections()
                    delay(200L)
                    val retryNar = ensureNarratorTts(ctx)
                    if (retryNar != null) {
                        if (isBackgroundPreload) backgroundSynthRunning = true
                        wav = try {
                            synthesizeOnInstance(retryNar, text, speed, pitch, volume)
                        } finally {
                            if (isBackgroundPreload) backgroundSynthRunning = false
                        }
                    }
                }
                if (wav != null && wav.size > 44) {
                    return@withLock SynthesisOutcome(
                        wavBytes = wav,
                        status = VoiceSwitchStatus.NARRATOR_DEFAULT,
                        detail = "旁白→MultiTTS主音色"
                    )
                }
            }
        }
        SynthesisOutcome(
            wavBytes = if (isBackgroundPreload) ByteArray(0) else WavAudioUtils.buildSilentWav(24000, 120),
            status = VoiceSwitchStatus.SILENT_FALLBACK,
            detail = "下游 MultiTTS 无响应，已输出静音占位"
        )
    }

    /** 兼容旧调用方的简化入口 */
    suspend fun synthesizeSegmentWav(
        text: String,
        voiceCode: String,
        speed: Int,
        settings: ProxySettings,
        fallbackAnchorTag: String? = null,
        voiceId: String = voiceCode,
        voiceDisplayName: String = "",
        isNarration: Boolean = false
    ): ByteArray {
        return synthesizeSegmentWithDiagnostics(
            text = text,
            voiceId = voiceId,
            voiceCode = voiceCode,
            voiceDisplayName = voiceDisplayName,
            isNarration = isNarration,
            speed = speed,
            settings = settings,
            fallbackAnchorTag = fallbackAnchorTag
        ).wavBytes
    }

    /** 串行调用原版 MultiTTS 合成单条片段音频并返回切音命中状态 */
    suspend fun synthesizeSegmentWithDiagnostics(
        text: String,
        voiceId: String,
        voiceCode: String = "",
        voiceDisplayName: String = "",
        isNarration: Boolean = false,
        speed: Int = 50,
        settings: ProxySettings = ProxySettings(),
        fallbackAnchorTag: String? = null,
        allowDefaultFallback: Boolean = true,
        pitch: Float = 1.0f,
        volume: Float = 1.0f,
        synthTimeoutMs: Long = if (allowDefaultFallback) DEFAULT_SYNTH_TIMEOUT_MS else AUDITION_SYNTH_TIMEOUT_MS,
        isBackgroundPreload: Boolean = false
    ): SynthesisOutcome = synthMutex.withLock {
        if (isBackgroundPreload && activeLiveRequestCount > 0) {
            return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
        }
        if (text.isBlank()) {
            return@withLock SynthesisOutcome(
                wavBytes = WavAudioUtils.buildSilentWav(24000, 60),
                status = VoiceSwitchStatus.NARRATOR_DEFAULT,
                detail = "空白片段"
            )
        }

        val mode = resolveEffectiveMode(settings)

        // 0. 若本片段本身明确属于在线音色（单点试听或直控调用场景），优先走在线引擎直连
        val resolvedEngine = voiceId.substringBefore('_', "")
        val resolvedSpeaker = voiceCode.ifBlank { voiceId.substringAfter('_', voiceId) }
        val isOnline = onlineEngineConfigStore?.isVoiceOnline(voiceId, resolvedEngine, resolvedSpeaker) == true
        if (isOnline && onlineTtsClient != null) {
            val onlineOutcome = onlineTtsClient.synthesizeOnlineWav(
                text = text,
                voiceId = voiceId,
                engineCode = resolvedEngine,
                speakerCode = resolvedSpeaker,
                voiceDisplayName = voiceDisplayName,
                speed = speed,
                pitch = pitch,
                volume = volume
            )
            if (onlineOutcome != null) {
                return@withLock onlineOutcome
            }
        }

        // 1. HTTP 转发模式（含 60 秒熔断冷却：连接被拒立即熔断，不再循环试探 4 个候选键拖慢每句耗时）
        val shouldTryForwarder = !isForwarderInCooldown() && (
            mode == DownstreamMode.HTTP_FORWARDER ||
                (settings.useDownstreamForwarder && !isNarration)
            )
        if (shouldTryForwarder) {
            val forwarderKeys = buildForwarderVoiceCandidates(voiceId, voiceCode, voiceDisplayName)
            val speedMul = (speed.coerceIn(25, 100) / 50f).coerceIn(0.5f, 2.0f)
            for (candidateKey in forwarderKeys) {
                val res = tryForwarderSynthesizeDetailed(text, candidateKey, 50, settings)
                if (res.wavBytes != null && isValidWavBytes(res.wavBytes)) {
                    resetForwarderCooldown()
                    return@withLock SynthesisOutcome(
                        wavBytes = WavAudioUtils.applyAudioTuning(res.wavBytes, speed = speedMul, pitch = pitch, volume = volume),
                        status = VoiceSwitchStatus.FORWARDER_HTTP,
                        detail = "HTTP转发($candidateKey)"
                    )
                }
                if (res.connectionFailed) {
                    markForwarderDead()
                    break
                }
            }
        }

        // 2. 隐形锚点兼容模式（老版无 setVoice 支持的 MultiTTS）
        if (mode == DownstreamMode.ANCHOR_COMPAT) {
            val ctx = context
            val narTts = if (ctx != null) ensureNarratorTts(ctx) else null
            if (narTts != null) {
                val payloadText = if (!isNarration && !fallbackAnchorTag.isNullOrBlank()) {
                    "$fallbackAnchorTag“$text”"
                } else {
                    text
                }
                if (isBackgroundPreload) backgroundSynthRunning = true
                val wav = try {
                    synthesizeOnInstance(narTts, payloadText, speed, pitch, volume)
                } finally {
                    if (isBackgroundPreload) backgroundSynthRunning = false
                }
                if (isBackgroundPreload && activeLiveRequestCount > 0) {
                    return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
                }
                if (wav != null && wav.size > 44) {
                    val status = if (!isNarration && !fallbackAnchorTag.isNullOrBlank()) {
                        VoiceSwitchStatus.ANCHOR_INJECTED
                    } else {
                        VoiceSwitchStatus.NARRATOR_DEFAULT
                    }
                    return@withLock SynthesisOutcome(
                        wavBytes = wav,
                        status = status,
                        detail = if (status == VoiceSwitchStatus.ANCHOR_INJECTED) "隐形锚点切音($voiceDisplayName)" else "旁白"
                    )
                }
            }
        }

        // 3. 主链路：直控原版 MultiTTS（先目录真匹配 setVoice -> 其次直构 Voice -> 严禁注入原版不支持的 [voice="..."] 防止念出模型名）
        val ctx = context
        if (ctx != null) {
            // 旁白遵循用户选择：跟随原版 MultiTTS 当前勾选的主发音人
            if (isNarration && settings.narratorFollowsMultiTtsDefault) {
                val roleInst = roleTts
                if (roleInst != null && lastRoleVoiceApplied != null) {
                    resetRoleTtsDefaultVoice(roleInst)
                }
                val narInst = ensureNarratorTts(ctx)
                if (narInst != null) {
                    if (isBackgroundPreload) backgroundSynthRunning = true
                    val wav = try {
                        synthesizeOnInstance(narInst, text, speed, pitch, volume)
                    } finally {
                        if (isBackgroundPreload) backgroundSynthRunning = false
                    }
                    if (isBackgroundPreload && activeLiveRequestCount > 0) {
                        return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
                    }
                    if (wav != null && wav.size > 44) {
                        return@withLock SynthesisOutcome(
                            wavBytes = wav,
                            status = VoiceSwitchStatus.NARRATOR_DEFAULT,
                            detail = "旁白→MultiTTS主音色"
                        )
                    }
                }
            } else {
                // 3a) 先尝试从 MultiTTS tts.voices 真实目录或直构 Voice 精准切音
                var roleInst = ensureRoleTts(ctx)
                var switchDetail = "MultiTTS 未匹配到目标音色"
                if (roleInst != null) {
                    var (switchStatus, detail) = applyVoiceOnRoleTts(
                        tts = roleInst,
                        voiceId = voiceId,
                        voiceCode = voiceCode,
                        voiceDisplayName = voiceDisplayName
                    )
                    // 若 setVoice 返回未命中且底层 MultiTTS Binder 已断开（例如前一个故障音色导致 MultiTTS 崩溃），立即自动重连一次
                    if (switchStatus == VoiceSwitchStatus.VOICE_REJECTED_FALLBACK && !isTtsConnectionAlive(roleInst)) {
                        teardownAllTtsConnections()
                        delay(250L)
                        roleInst = ensureRoleTts(ctx)
                        if (roleInst != null) {
                            val reapplied = applyVoiceOnRoleTts(
                                tts = roleInst,
                                voiceId = voiceId,
                                voiceCode = voiceCode,
                                voiceDisplayName = voiceDisplayName
                            )
                            switchStatus = reapplied.first
                            detail = reapplied.second
                        }
                    }
                    switchDetail = detail
                    if (roleInst != null &&
                        (switchStatus == VoiceSwitchStatus.CATALOG_MATCH ||
                            switchStatus == VoiceSwitchStatus.SYNTHETIC_VOICE_OK)
                    ) {
                        if (isBackgroundPreload) backgroundSynthRunning = true
                        var wav = try {
                            synthesizeOnInstance(roleInst, text, speed, pitch, volume, synthTimeoutMs)
                        } finally {
                            if (isBackgroundPreload) backgroundSynthRunning = false
                        }
                        if (isBackgroundPreload && activeLiveRequestCount > 0) {
                            return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
                        }
                        if (wav == null || wav.size <= 44) {
                            val aliveAfterFirst = isTtsConnectionAlive(roleInst)
                            if (!aliveAfterFirst) {
                                // 关键修复：该音色导致 MultiTTS 进程崩溃/断连，立即销毁全部僵尸句柄防止牵连后续所有正常音色；
                                // 不再拿同一个致崩音色二次轰炸 MultiTTS
                                teardownAllTtsConnections()
                                switchDetail = "MultiTTS 合成该音色时崩溃或断连（已自动重置连接，不影响其他音色）"
                            } else if (isBackgroundPreload) {
                                // 后台预读被抢占中断或空音频时不拆连接重试，直接让出互斥锁
                                return@withLock SynthesisOutcome(ByteArray(0), VoiceSwitchStatus.SILENT_FALLBACK, "后台预读让步")
                            } else if (allowDefaultFallback) {
                                // 听书链路偶发空音频且 MultiTTS 仍存活时，允许重置 roleTts 重试一次
                                teardownRoleTts()
                                val retryInst = ensureRoleTts(ctx)
                                if (retryInst != null) {
                                    val (retryStatus, _) = applyVoiceOnRoleTts(
                                        tts = retryInst,
                                        voiceId = voiceId,
                                        voiceCode = voiceCode,
                                        voiceDisplayName = voiceDisplayName
                                    )
                                    if (retryStatus == VoiceSwitchStatus.CATALOG_MATCH ||
                                        retryStatus == VoiceSwitchStatus.SYNTHETIC_VOICE_OK
                                    ) {
                                        wav = synthesizeOnInstance(retryInst, text, speed, pitch, volume, synthTimeoutMs)
                                    }
                                    if ((wav == null || wav.size <= 44) && !isTtsConnectionAlive(retryInst)) {
                                        teardownAllTtsConnections()
                                    }
                                }
                                if (wav == null || wav.size <= 44) {
                                    switchDetail = "已匹配($detail)，但 MultiTTS 返回空音频（请确认该音色在 MultiTTS 内可正常发声）"
                                }
                            } else {
                                // 试听链路：单次超时或空音频直接快速失败并重置默认音色，避免二次等待拉长卡顿
                                resetRoleTtsDefaultVoice(roleInst)
                                if (!isTtsConnectionAlive(roleInst)) {
                                    teardownAllTtsConnections()
                                }
                                switchDetail = "已匹配($detail)，但 MultiTTS 返回空音频或超时（该音色在原版 MultiTTS 内可能已损坏）"
                            }
                        }
                        if (wav != null && wav.size > 44) {
                            return@withLock SynthesisOutcome(
                                wavBytes = wav,
                                status = switchStatus,
                                detail = detail
                            )
                        }
                    }
                }

                // 3b) 若禁止静默回落（例如音色库试听或后台预读），明确返回
                if (!allowDefaultFallback || isBackgroundPreload) {
                    return@withLock SynthesisOutcome(
                        wavBytes = ByteArray(0),
                        status = VoiceSwitchStatus.VOICE_REJECTED_FALLBACK,
                        detail = "切音未命中（$switchDetail），已阻止回落默认音色"
                    )
                }

                // 3c) 听书链路安全降级兜底：直接朗读纯文本，绝不注入 [voice="..."] 避免原版 MultiTTS 将模型名读出
                val narInst = ensureNarratorTts(ctx) ?: roleInst
                if (narInst != null) {
                    val wav = synthesizeOnInstance(narInst, text, speed, pitch, volume)
                    if (wav != null && wav.size > 44) {
                        return@withLock SynthesisOutcome(
                            wavBytes = wav,
                            status = VoiceSwitchStatus.VOICE_REJECTED_FALLBACK,
                            detail = switchDetail
                        )
                    }
                }
            }
        }

        SynthesisOutcome(
            wavBytes = if (allowDefaultFallback && !isBackgroundPreload) WavAudioUtils.buildSilentWav(24000, 120) else ByteArray(0),
            status = VoiceSwitchStatus.SILENT_FALLBACK,
            detail = "下游 MultiTTS 无响应"
        )
    }

    internal fun buildForwarderVoiceCandidates(
        voiceId: String,
        voiceCode: String,
        voiceDisplayName: String
    ): List<String> {
        val rawSpeaker = voiceId.substringAfter('_', "").trim()
        return listOf(voiceCode.trim(), voiceId.trim(), voiceDisplayName.trim(), rawSpeaker)
            .filter { it.isNotBlank() }
            .distinct()
    }

    internal fun pickInlineVoiceTag(
        voiceDisplayName: String,
        voiceCode: String,
        voiceId: String
    ): String {
        val cleanName = voiceDisplayName.trim().replace("\"", "")
        if (cleanName.isNotBlank()) return cleanName
        val cleanCode = voiceCode.trim().replace("\"", "")
        if (cleanCode.isNotBlank()) return cleanCode
        return voiceId.trim().replace("\"", "")
    }

    internal fun buildInlineVoiceTagPayload(text: String, voiceTag: String): String {
        val safeTag = voiceTag.trim().replace("\"", "")
        if (safeTag.isEmpty()) return text
        return "[voice=\"$safeTag\"]$text"
    }

    private fun resolveEffectiveMode(settings: ProxySettings): DownstreamMode {
        return settings.downstreamMode
    }

    private fun applyVoiceOnRoleTts(
        tts: TextToSpeech,
        voiceId: String,
        voiceCode: String,
        voiceDisplayName: String
    ): Pair<VoiceSwitchStatus, String> {
        val candidates = buildCandidateVoiceNames(voiceId, voiceCode)
        if (candidates.isEmpty() && voiceDisplayName.isBlank()) {
            return VoiceSwitchStatus.VOICE_REJECTED_FALLBACK to "未指定目标音色"
        }

        // 若上次已经切在同一个音色，避免无谓 binder 枚举
        val primaryKey = candidates.firstOrNull() ?: voiceDisplayName
        if (lastRoleVoiceApplied == primaryKey && primaryKey.isNotBlank()) {
            val quickCached = cachedRoleVoices?.let { findVoiceInCatalog(it, voiceId, voiceCode, voiceDisplayName) }
            if (quickCached != null) {
                if (runCatching { tts.setVoice(quickCached) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS) {
                    return VoiceSwitchStatus.CATALOG_MATCH to "目录匹配(${quickCached.name})"
                }
            }
        }

        // 1) 优先从 tts.voices 目录精准匹配（阅读 MD3 同款方案）
        val catalog = getOrFetchVoiceCatalog(tts)
        if (catalog.isNotEmpty()) {
            val matched = findVoiceInCatalog(catalog, voiceId, voiceCode, voiceDisplayName)
            if (matched != null) {
                val rc = runCatching { tts.setVoice(matched) }.getOrDefault(TextToSpeech.ERROR)
                if (rc == TextToSpeech.SUCCESS) {
                    lastRoleVoiceApplied = matched.name
                    return VoiceSwitchStatus.CATALOG_MATCH to "目录匹配(${matched.name})"
                }
            }
        }

        // 2) 若目录因 Binder 1MB 上限返回空或未列入，尝试直构 Voice(name, ...) 下发给 MultiTTS
        for (name in candidates) {
            val synthetic = runCatching {
                Voice(
                    name,
                    Locale.CHINA,
                    Voice.QUALITY_NORMAL,
                    Voice.LATENCY_NORMAL,
                    false,
                    emptySet()
                )
            }.getOrNull() ?: continue

            val rc = runCatching { tts.setVoice(synthetic) }.getOrDefault(TextToSpeech.ERROR)
            if (rc == TextToSpeech.SUCCESS) {
                lastRoleVoiceApplied = name
                return VoiceSwitchStatus.SYNTHETIC_VOICE_OK to "直构Voice切音($name)"
            }
        }

        resetRoleTtsDefaultVoice(tts)
        return VoiceSwitchStatus.VOICE_REJECTED_FALLBACK to "MultiTTS未命中($primaryKey)"
    }

    private fun resetRoleTtsDefaultVoice(tts: TextToSpeech) {
        lastRoleVoiceApplied = null
        val defVoice = defaultVoiceSnapshot ?: runCatching { tts.defaultVoice }.getOrNull()
        if (defVoice != null) {
            runCatching { tts.setVoice(defVoice) }
        } else {
            runCatching { tts.setLanguage(Locale.CHINA) }
        }
    }

    fun clearCachedVoiceCatalog() {
        cachedRoleVoices = null
        lastRoleVoiceApplied = null
    }

    private fun getOrFetchVoiceCatalog(tts: TextToSpeech): Set<Voice> {
        cachedRoleVoices?.let { return it }
        val loaded = runCatching { tts.voices }.getOrNull().orEmpty()
        if (loaded.isNotEmpty()) {
            cachedRoleVoices = loaded
        }
        return loaded
    }

    private data class ForwarderHttpResult(
        val wavBytes: ByteArray?,
        val connectionFailed: Boolean = false
    )

    private suspend fun tryForwarderSynthesizeDetailed(
        text: String,
        voiceKey: String,
        speed: Int,
        settings: ProxySettings
    ): ForwarderHttpResult = withContext(Dispatchers.IO) {
        forwarderHttpAttemptsForTest++
        val encodedText = URLEncoder.encode(text, StandardCharsets.UTF_8.name())
        val encodedVoice = URLEncoder.encode(voiceKey, StandardCharsets.UTF_8.name())
        val path = settings.downstreamPathTemplate
            .replace("{{text}}", encodedText)
            .replace("{{voice}}", encodedVoice)
            .replace("{{speed}}", speed.toString())
            .let { if (it.startsWith('/')) it else "/$it" }

        val url = "http://${settings.downstreamHost}:${settings.downstreamPort}$path"
        val req = Request.Builder().url(url).get().build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext ForwarderHttpResult(null, connectionFailed = false)
                ForwarderHttpResult(resp.body?.bytes(), connectionFailed = false)
            }
        } catch (_: Throwable) {
            ForwarderHttpResult(null, connectionFailed = true)
        }
    }

    private suspend fun synthesizeOnInstance(
        tts: TextToSpeech,
        text: String,
        speed: Int,
        pitch: Float = 1.0f,
        volume: Float = 1.0f,
        timeoutMs: Long = DEFAULT_SYNTH_TIMEOUT_MS
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext null
            val speedMul = (speed.coerceIn(25, 100) / 50f).coerceIn(0.5f, 2.0f)
            val safePitch = pitch.coerceIn(0.5f, 2.0f)
            val safeVolume = volume.coerceIn(0.2f, 2.0f)
            // 始终以标准 1.0x 语速/音调让底层 MultiTTS 合成纯净基线音频，随后由内置 Sonic DSP 统一精确处理
            // （彻底解决 MultiTTS 离线引擎忽略 setSpeechRate/setPitch 的问题，且避免部分引擎双重叠加）
            runCatching { tts.setSpeechRate(1.0f) }
            runCatching { tts.setPitch(1.0f) }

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

            val sanitizedText = sanitizeForOfflineTts(text)
            if (sanitizedText.isBlank()) {
                tempFile.delete()
                return@withContext null
            }
            activeTtsForCancel = tts
            activeSynthDone = done
            try {
                val resCode = runCatching {
                    tts.synthesizeToFile(sanitizedText, Bundle(), tempFile, uttId)
                }.getOrDefault(TextToSpeech.ERROR)
                if (resCode != TextToSpeech.SUCCESS) {
                    return@withContext null
                }

                val ok = withTimeoutOrNull(timeoutMs.coerceIn(2500L, 25000L)) { done.await() } ?: false
                if (!ok) {
                    runCatching { tts.stop() }
                }
                val rawBytes = if (ok && tempFile.exists()) tempFile.readBytes() else null
                rawBytes?.let {
                    WavAudioUtils.applyAudioTuning(
                        wavBytes = it,
                        speed = speedMul,
                        pitch = safePitch,
                        volume = safeVolume
                    )
                }
            } catch (ce: CancellationException) {
                runCatching { tts.stop() }
                throw ce
            } finally {
                if (activeSynthDone === done) activeSynthDone = null
                if (activeTtsForCancel === tts) activeTtsForCancel = null
                runCatching { tempFile.delete() }
            }
        }

    /** 探测 Android TextToSpeech 与原版 MultiTTS 的底层 Binder 是否仍存活 */
    private fun isTtsConnectionAlive(tts: TextToSpeech): Boolean {
        val defVoice = runCatching { tts.defaultVoice }.getOrNull()
        if (defVoice != null) return true
        val langRes = runCatching { tts.isLanguageAvailable(Locale.CHINA) }.getOrDefault(TextToSpeech.ERROR)
        return langRes >= TextToSpeech.LANG_AVAILABLE
    }

    private fun teardownRoleTts() {
        runCatching { roleTts?.stop() }
        runCatching { roleTts?.shutdown() }
        roleTts = null
        roleReady = null
        cachedRoleVoices = null
        defaultVoiceSnapshot = null
        lastRoleVoiceApplied = null
    }

    private fun teardownNarratorTts() {
        runCatching { narratorTts?.stop() }
        runCatching { narratorTts?.shutdown() }
        narratorTts = null
        narratorReady = null
    }

    private fun teardownAllTtsConnections() {
        teardownRoleTts()
        teardownNarratorTts()
    }

    private suspend fun ensureNarratorTts(ctx: Context): TextToSpeech? {
        narratorTts?.let { existing ->
            val initOk = narratorReady?.isCompleted == true &&
                runCatching { narratorReady?.getCompleted() == true }.getOrDefault(false)
            if (initOk && isTtsConnectionAlive(existing)) {
                return existing
            }
            teardownNarratorTts()
        }
        val deferred = CompletableDeferred<Boolean>()
        narratorReady = deferred
        val instance = withContext(Dispatchers.Main) {
            TextToSpeech(ctx.applicationContext, { status ->
                deferred.complete(status == TextToSpeech.SUCCESS)
            }, "org.nobody.multitts")
        }
        val ok = withTimeoutOrNull(6000L) { deferred.await() } ?: false
        return if (ok) {
            narratorTts = instance
            instance
        } else {
            runCatching { instance.shutdown() }
            narratorReady = null
            null
        }
    }

    private suspend fun ensureRoleTts(ctx: Context): TextToSpeech? {
        roleTts?.let { existing ->
            val initOk = roleReady?.isCompleted == true &&
                runCatching { roleReady?.getCompleted() == true }.getOrDefault(false)
            if (initOk && isTtsConnectionAlive(existing)) {
                return existing
            }
            teardownRoleTts()
        }
        val deferred = CompletableDeferred<Boolean>()
        roleReady = deferred
        val instance = withContext(Dispatchers.Main) {
            TextToSpeech(ctx.applicationContext, { status ->
                deferred.complete(status == TextToSpeech.SUCCESS)
            }, "org.nobody.multitts")
        }
        val ok = withTimeoutOrNull(6000L) { deferred.await() } ?: false
        return if (ok) {
            roleTts = instance
            defaultVoiceSnapshot = runCatching { instance.defaultVoice }.getOrNull()
            cachedRoleVoices = null
            lastRoleVoiceApplied = null
            instance
        } else {
            runCatching { instance.shutdown() }
            roleReady = null
            null
        }
    }

    /** 精准探活转发器：仅当 /forward 返回 HTTP 200 且内容为音频流时才算在线 */
    private fun probeForwarderEndpoint(baseUrl: String): Boolean {
        val url = "$baseUrl/forward?text=%E6%B5%8B%E8%AF%95&speed=50"
        val req = Request.Builder().url(url).get().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                val bytes = resp.body?.bytes() ?: return@use false
                ct.startsWith("audio/") || isValidWavBytes(bytes)
            }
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
        runCatching { narratorTts?.shutdown() }
        narratorTts = null
        narratorReady = null
        runCatching { roleTts?.shutdown() }
        roleTts = null
        roleReady = null
        cachedRoleVoices = null
        defaultVoiceSnapshot = null
        lastRoleVoiceApplied = null
    }

    companion object {
        const val DEFAULT_SYNTH_TIMEOUT_MS = 12000L
        const val AUDITION_SYNTH_TIMEOUT_MS = 7500L

        internal fun buildCandidateVoiceNames(voiceId: String, voiceCode: String): List<String> {
            val list = ArrayList<String>(3)
            val idTrim = voiceId.trim()
            val codeTrim = voiceCode.trim()
            if (idTrim.isNotEmpty()) list.add(idTrim)
            if (codeTrim.isNotEmpty() && codeTrim != idTrim) list.add(codeTrim)
            return list
        }

        internal fun findVoiceInCatalog(
            catalog: Collection<Voice>,
            voiceId: String,
            voiceCode: String,
            voiceDisplayName: String
        ): Voice? {
            if (catalog.isEmpty()) return null
            val idTrim = voiceId.trim()
            val codeTrim = voiceCode.trim()
            val dispTrim = voiceDisplayName.trim()

            if (idTrim.isNotEmpty()) {
                catalog.firstOrNull { it.name == idTrim }?.let { return it }
                catalog.firstOrNull { it.name.equals(idTrim, ignoreCase = true) }?.let { return it }
            }
            if (codeTrim.isNotEmpty()) {
                catalog.firstOrNull { it.name == codeTrim }?.let { return it }
                catalog.firstOrNull { it.name.endsWith("_$codeTrim") }?.let { return it }
            }
            if (dispTrim.isNotEmpty()) {
                val shortDisp = dispTrim.substringAfter('•').trim()
                if (shortDisp.isNotEmpty()) {
                    catalog.firstOrNull { it.name.contains(shortDisp) }?.let { return it }
                }
            }
            return null
        }

        internal fun sanitizeForOfflineTts(text: String): String {
            val sb = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charCount = Character.charCount(cp)
                val isEmoji = cp in 0x1F000..0x1FAFF ||
                    cp in 0x2600..0x27BF ||
                    cp in 0x2300..0x23FF ||
                    cp == 0xFE0F || cp == 0x200D
                if (!isEmoji) {
                    sb.appendCodePoint(cp)
                }
                i += charCount
            }
            return sb.toString().replace("•", " ").replace("★", "").replace("☆", "").trim()
        }

        internal fun isValidWavBytes(bytes: ByteArray): Boolean {
            return bytes.size > 44 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
        }
    }
}
