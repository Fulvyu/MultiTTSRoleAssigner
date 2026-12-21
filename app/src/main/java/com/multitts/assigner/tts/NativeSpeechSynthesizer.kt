package com.multitts.assigner.tts

import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.OnlineTtsClient
import com.multitts.assigner.proxy.bridge.ProxyDiagnosticsTracker
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.VoiceSwitchStatus
import com.multitts.assigner.proxy.rules.AudioEffectDecoder
import com.multitts.assigner.proxy.rules.AutoSoundEffectMatcher
import com.multitts.assigner.proxy.rules.SoundAndRuleRepository
import com.multitts.assigner.proxy.rules.SoundEffectMixMode
import com.multitts.assigner.proxy.rules.SoundEffectPlayStyle
import com.multitts.assigner.voicepack.InstalledVoicePack
import com.multitts.assigner.voicepack.InstalledVoicePackStore
import com.multitts.assigner.voicepack.VoicePackCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

/**
 * 独立原生语音合成与混音总控中心（v7.0.0：完全替代原版 MultiTTS 下游转发）：
 *   1. 根据发音人 ID 精准分流至 Sherpa-ONNX 离线模型 / 原生在线引擎 / Rhino JS 插件；
 *   2. 智能双模音效编排：
 *        - TRANSIENT (短促插播)：按句首/句末加入顺序播放队列；
 *        - AMBIENT (环境叠音)：自动压低音量并施加淡入淡出，与对应旁白人声叠加混音输出；
 *   3. 初始空白零预装时，优雅兜底已导入的首个可用音色或清晰上报 NO_VOICE_PACK_INSTALLED。
 */
class NativeSpeechSynthesizer(
    private val installedPackStore: InstalledVoicePackStore? = null,
    private val onlineEngineConfigStore: OnlineEngineConfigStore? = null,
    private val sherpaManager: SherpaOnnxTtsManager? = null,
    private val onlineTtsClient: OnlineTtsClient? = null,
    private val rhinoPluginClient: RhinoPluginTtsClient? = null,
    private val soundAndRuleRepository: SoundAndRuleRepository? = null,
    private val audioEffectDecoder: AudioEffectDecoder? = null
) {

    /** 合成单条音效片段为 16-bit WAV */
    suspend fun synthesizeSoundEffect(
        cue: String,
        speakerId: String,
        mp3FileName: String,
        displayName: String,
        volume: Float
    ): SynthesisOutcome {
        val repo = soundAndRuleRepository
        val decoder = audioEffectDecoder
        if (repo != null && decoder != null) {
            val rawBytes = withContext(Dispatchers.IO) {
                repo.readSoundEffectAudioBytes(speakerId = speakerId, filePathHint = mp3FileName)
            }
            if (rawBytes != null && rawBytes.isNotEmpty()) {
                val cacheKey = "${speakerId.ifBlank { mp3FileName }}_${mp3FileName.substringAfterLast('/')}"
                val wav = withContext(Dispatchers.Default) {
                    decoder.decodeAudioBytesToWav(cacheKey, rawBytes, volume)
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
        return SynthesisOutcome(
            wavBytes = ByteArray(0),
            status = VoiceSwitchStatus.SOUND_EFFECT_SKIPPED,
            detail = "音效跳过(${displayName.ifBlank { cue }})"
        )
    }

    /**
     * 统一编排一段话内的全部发声切片（人声 + 双模音效），返回无缝合并后的最终 WAV。
     */
    suspend fun synthesizeDecisionsWav(
        decisions: List<AttributionDecision>,
        speed: Int,
        settings: ProxySettings,
        roleRegistry: RoleRegistry? = null,
        diagnostics: ProxyDiagnosticsTracker? = null
    ): SynthesizedBatchResult {
        if (decisions.isEmpty()) {
            return SynthesizedBatchResult(
                wavBytes = WavAudioUtils.buildSilentWav(24000, 80),
                dialogueTotal = 0,
                dialogueHits = 0,
                soundEffectsTriggered = 0,
                lastFallbackDetail = null
            )
        }

        // 先分离「背景叠音音效」与「常规播放节点」：每条 AMBIENT 音效自动附着到同段最邻近的人声（优先后面的旁白）
        val ambientBySpeechIndex = HashMap<Int, MutableList<AttributionDecision>>()
        val pendingAmbient = ArrayList<AttributionDecision>()
        val timelineNodes = ArrayList<Pair<Int, AttributionDecision>>(decisions.size)
        var speechIdxCounter = 0
        var lastSpeechIdx = -1

        for (dec in decisions) {
            if (dec.segment.type == SegmentType.SOUND_EFFECT) {
                val effectiveStyle = AutoSoundEffectMatcher.resolveEffectivePlayStyle(
                    intrinsicStyle = dec.soundEffectPlayStyle ?: SoundEffectPlayStyle.TRANSIENT,
                    mixMode = settings.soundEffectMixMode
                )
                if (effectiveStyle == SoundEffectPlayStyle.AMBIENT) {
                    pendingAmbient.add(dec)
                } else {
                    timelineNodes.add(-1 to dec)
                }
            } else {
                val curIdx = speechIdxCounter++
                lastSpeechIdx = curIdx
                if (pendingAmbient.isNotEmpty()) {
                    ambientBySpeechIndex.getOrPut(curIdx) { ArrayList() }.addAll(pendingAmbient)
                    pendingAmbient.clear()
                }
                timelineNodes.add(curIdx to dec)
            }
        }
        // 若段末还有遗留环境音且前面有人声，挂到最后一条人声上；否则按插播处理
        if (pendingAmbient.isNotEmpty()) {
            if (lastSpeechIdx >= 0) {
                ambientBySpeechIndex.getOrPut(lastSpeechIdx) { ArrayList() }.addAll(pendingAmbient)
            } else {
                pendingAmbient.forEach { timelineNodes.add(-1 to it) }
            }
            pendingAmbient.clear()
        }

        val chunksWithPause = ArrayList<Pair<ByteArray, Int>>(timelineNodes.size)
        val triggeredEffectNames = ArrayList<String>()
        var dialogueTotal = 0
        var dialogueHits = 0
        var sfxCount = 0
        var lastFallbackDetail: String? = null

        for ((speechIdx, dec) in timelineNodes) {
            if (dec.segment.type == SegmentType.SOUND_EFFECT) {
                val sfxOutcome = synthesizeSoundEffect(
                    cue = dec.segment.text,
                    speakerId = dec.assignedVoiceId,
                    mp3FileName = dec.assignedVoiceCode,
                    displayName = dec.speakerDisplayName,
                    volume = settings.soundEffectVolume
                )
                diagnostics?.recordSynthesisOutcome(sfxOutcome)
                if (sfxOutcome.wavBytes.size > 44) {
                    chunksWithPause.add(sfxOutcome.wavBytes to settings.soundEffectGapMs)
                    sfxCount++
                    triggeredEffectNames.add(dec.speakerDisplayName.ifBlank { dec.segment.text })
                }
                continue
            }

            val isNar = dec.segment.type == SegmentType.NARRATION
            var speechOutcome = synthesizeSegmentWithDiagnostics(
                text = dec.segment.text,
                voiceId = dec.assignedVoiceId,
                voiceCode = dec.assignedVoiceCode,
                voiceDisplayName = dec.assignedVoiceName,
                isNarration = isNar,
                speed = speed,
                settings = settings,
                roleRegistry = roleRegistry
            )

            // 叠加挂接在本条人声上的持续环境音效
            val overlayList = ambientBySpeechIndex[speechIdx]
            if (!overlayList.isNullOrEmpty() && speechOutcome.wavBytes.size > 44) {
                var currentWav = speechOutcome.wavBytes
                for (ambDec in overlayList) {
                    val ambOutcome = synthesizeSoundEffect(
                        cue = ambDec.segment.text,
                        speakerId = ambDec.assignedVoiceId,
                        mp3FileName = ambDec.assignedVoiceCode,
                        displayName = ambDec.speakerDisplayName,
                        volume = 1.0f // 叠音统一在 mixOverlayWav 中按 overlayVolume 控制
                    )
                    if (ambOutcome.wavBytes.size > 44) {
                        currentWav = withContext(Dispatchers.Default) {
                            WavAudioUtils.mixOverlayWav(
                                speechWav = currentWav,
                                effectWav = ambOutcome.wavBytes,
                                effectVolume = settings.soundEffectOverlayVolume
                            )
                        }
                        diagnostics?.recordSynthesisOutcome(
                            SynthesisOutcome(
                                wavBytes = ByteArray(0),
                                status = VoiceSwitchStatus.LOCAL_SOUND_OVERLAY,
                                detail = "背景叠音(${ambDec.speakerDisplayName.ifBlank { ambDec.segment.text }})"
                            )
                        )
                        sfxCount++
                        triggeredEffectNames.add("${ambDec.speakerDisplayName.ifBlank { ambDec.segment.text }}[叠]")
                    }
                }
                speechOutcome = speechOutcome.copy(wavBytes = currentWav)
            }

            diagnostics?.recordSynthesisOutcome(speechOutcome)
            if (speechOutcome.wavBytes.size > 44) {
                chunksWithPause.add(speechOutcome.wavBytes to settings.pauseBetweenRolesMs)
            }

            if (!isNar) {
                dialogueTotal++
                if (speechOutcome.status == VoiceSwitchStatus.OFFLINE_SHERPA_TTS ||
                    speechOutcome.status == VoiceSwitchStatus.ONLINE_EDGE_TTS ||
                    speechOutcome.status == VoiceSwitchStatus.ONLINE_API_TTS ||
                    speechOutcome.status == VoiceSwitchStatus.ONLINE_HTTP_TTS ||
                    speechOutcome.status == VoiceSwitchStatus.JS_PLUGIN_TTS
                ) {
                    dialogueHits++
                } else {
                    lastFallbackDetail = speechOutcome.detail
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

    /** 合成单段人声（单点试听 & 常规发声入口） */
    suspend fun synthesizeSegmentWithDiagnostics(
        text: String,
        voiceId: String,
        voiceCode: String = "",
        voiceDisplayName: String = "",
        isNarration: Boolean = false,
        speed: Int = 50,
        settings: ProxySettings = ProxySettings(),
        roleRegistry: RoleRegistry? = null
    ): SynthesisOutcome {
        if (text.isBlank()) {
            return SynthesisOutcome(
                wavBytes = WavAudioUtils.buildSilentWav(24000, 60),
                status = VoiceSwitchStatus.NARRATOR_DEFAULT,
                detail = "空白片段"
            )
        }

        val requestedId = voiceId.ifBlank {
            if (isNarration) settings.narratorSpeakerId else settings.defaultMaleSpeakerId
        }
        val candidates = buildCandidatePairs(requestedId, voiceCode, voiceDisplayName, roleRegistry)

        for ((candId, candCode, candName) in candidates) {
            val outcome = trySynthesizeExactVoice(
                text = text,
                voiceId = candId,
                voiceCode = candCode,
                voiceDisplayName = candName,
                speed = speed,
                roleRegistry = roleRegistry
            )
            if (outcome != null && outcome.wavBytes.size > 44) {
                return if (candId == requestedId || requestedId.isBlank()) {
                    outcome
                } else {
                    outcome.copy(
                        status = VoiceSwitchStatus.VOICE_FALLBACK,
                        detail = "兜底切换(${outcome.detail})"
                    )
                }
            }
        }

        val hasAnyPack = installedPackStore?.listAllPacks()
            ?.any { it.enabled && it.category != VoicePackCategory.SOUND_EFFECT && it.category != VoicePackCategory.READING_RULE }
            ?: false

        return if (!hasAnyPack) {
            SynthesisOutcome(
                wavBytes = WavAudioUtils.buildSilentWav(24000, 120),
                status = VoiceSwitchStatus.NO_VOICE_PACK_INSTALLED,
                detail = "尚未在「音色库」导入可用人声语音包"
            )
        } else {
            SynthesisOutcome(
                wavBytes = WavAudioUtils.buildSilentWav(24000, 120),
                status = VoiceSwitchStatus.SILENT_FALLBACK,
                detail = "音色(${voiceDisplayName.ifBlank { requestedId }})合成无返回"
            )
        }
    }

    private suspend fun trySynthesizeExactVoice(
        text: String,
        voiceId: String,
        voiceCode: String,
        voiceDisplayName: String,
        speed: Int,
        roleRegistry: RoleRegistry?
    ): SynthesisOutcome? {
        if (voiceId.isBlank() && voiceCode.isBlank()) return null
        val voiceObj = roleRegistry?.findVoice(voiceId)
        val engineCode = voiceObj?.engineCode?.ifBlank { null } ?: voiceId.substringBefore('_', "")
        val resolvedCode = voiceCode.ifBlank { voiceObj?.speakerCode ?: voiceId.substringAfter('_', voiceId) }
        val label = voiceDisplayName.ifBlank { voiceObj?.displayName ?: resolvedCode }

        val pack = installedPackStore?.findPackForVoiceId(voiceId, engineCode)
        if (pack != null && !pack.enabled) {
            return null
        }

        // 1. 离线 Sherpa-ONNX 模型
        if (pack?.category == VoicePackCategory.OFFLINE_MODEL && sherpaManager != null) {
            val styleMeta = installedPackStore.getVoiceStyleMeta(voiceId)
            val sid = styleMeta?.speakerIndex?.takeIf { it >= 0 }
                ?: resolvedCode.removePrefix("spk_").toIntOrNull()
                ?: 0
            val speedFloat = (speed.coerceIn(10, 200) / 50.0f) * (styleMeta?.defaultSpeed ?: 1.0f)
            val wav = withContext(Dispatchers.Default) {
                sherpaManager.synthesizeWav(pack, sid, text, speedFloat)
            }
            if (wav != null && wav.size > 44) {
                return SynthesisOutcome(
                    wavBytes = wav,
                    status = VoiceSwitchStatus.OFFLINE_SHERPA_TTS,
                    detail = "离线引擎($label)"
                )
            }
        }

        // 2. TTS-Server JS 插件
        if (pack?.category == VoicePackCategory.JS_PLUGIN && rhinoPluginClient != null) {
            val wav = rhinoPluginClient.synthesizeWav(
                pack = pack,
                text = text,
                voiceCode = resolvedCode,
                speed = speed
            )
            if (wav != null && wav.size > 44) {
                return SynthesisOutcome(
                    wavBytes = wav,
                    status = VoiceSwitchStatus.JS_PLUGIN_TTS,
                    detail = "JS插件($label)"
                )
            }
        }

        // 3. 在线引擎直连 (微软 / 火山 / 讯飞 / OpenAI / Legado / MultiTTS HTTP)
        val isOnline = pack?.category == VoicePackCategory.ONLINE_ENGINE ||
            voiceObj?.isOnline == true ||
            onlineEngineConfigStore?.isVoiceOnline(voiceId, engineCode, resolvedCode) == true
        if (isOnline && onlineTtsClient != null) {
            val onlineOutcome = onlineTtsClient.synthesizeOnlineWav(
                text = text,
                voiceId = voiceId,
                engineCode = engineCode,
                speakerCode = resolvedCode,
                voiceDisplayName = label,
                speed = speed
            )
            if (onlineOutcome != null && onlineOutcome.wavBytes.size > 44) {
                return onlineOutcome
            }
        }

        return null
    }

    private fun buildCandidatePairs(
        primaryId: String,
        primaryCode: String,
        primaryName: String,
        roleRegistry: RoleRegistry?
    ): List<Triple<String, String, String>> {
        val out = ArrayList<Triple<String, String, String>>(4)
        val seen = HashSet<String>()

        fun addIfNew(id: String, code: String, name: String) {
            if (id.isBlank() && code.isBlank()) return
            val key = "$id|$code"
            if (seen.add(key)) {
                out.add(Triple(id, code, name))
            }
        }

        addIfNew(primaryId, primaryCode, primaryName)

        // 从 RoleRegistry 挑一个同属已安装可用包里的备用音色兜底
        val availablePacks = installedPackStore?.listAllPacks()
            ?.filter { it.enabled && it.category != VoicePackCategory.SOUND_EFFECT && it.category != VoicePackCategory.READING_RULE }
            .orEmpty()
        val enabledEngines = availablePacks.map { it.engineCode }.toHashSet()

        if (roleRegistry != null) {
            val allVoices = roleRegistry.getAllVoices()
            val backup = allVoices.firstOrNull { v ->
                v.id != primaryId && (enabledEngines.isEmpty() || v.engineCode in enabledEngines)
            }
            if (backup != null) {
                addIfNew(backup.id, backup.speakerCode, backup.displayName)
            }
        }
        return out
    }
}
