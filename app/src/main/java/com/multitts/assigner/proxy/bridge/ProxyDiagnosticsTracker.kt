package com.multitts.assigner.proxy.bridge

import com.multitts.assigner.proxy.compat.ProxyDiagnosticsSnapshot
import com.multitts.assigner.proxy.compat.VoiceSwitchStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 代理全链路实时诊断状态跟踪器（纯 Kotlin 无 Android 依赖，便于单元测试验证）：
 * 记录来自阅读 MD3 / 系统 TTS 的真实请求次数、文本预览、切音命中率与错误信息。
 */
class ProxyDiagnosticsTracker {
    private val _state = MutableStateFlow(ProxyDiagnosticsSnapshot())
    val state: StateFlow<ProxyDiagnosticsSnapshot> = _state.asStateFlow()

    fun current(): ProxyDiagnosticsSnapshot = _state.value

    fun recordIncomingRequest(channel: String, bookName: String, textPreview: String) {
        _state.update { cur ->
            cur.copy(
                totalRequests = cur.totalRequests + 1L,
                lastChannel = channel,
                lastBookName = bookName,
                lastTextPreview = textPreview.take(40),
                lastRequestAtMs = System.currentTimeMillis(),
                lastError = null
            )
        }
    }

    fun recordSynthesisOutcome(outcome: SynthesisOutcome) {
        val hitInc = when (outcome.status) {
            VoiceSwitchStatus.MARKUP_PASSTHROUGH,
            VoiceSwitchStatus.ONLINE_EDGE_TTS,
            VoiceSwitchStatus.ONLINE_HTTP_TTS,
            VoiceSwitchStatus.CATALOG_MATCH,
            VoiceSwitchStatus.SYNTHETIC_VOICE_OK,
            VoiceSwitchStatus.FORWARDER_HTTP,
            VoiceSwitchStatus.ANCHOR_INJECTED -> 1L
            else -> 0L
        }
        val fallbackInc = when (outcome.status) {
            VoiceSwitchStatus.VOICE_REJECTED_FALLBACK,
            VoiceSwitchStatus.SILENT_FALLBACK -> 1L
            else -> 0L
        }
        val sfxInc = when (outcome.status) {
            VoiceSwitchStatus.LOCAL_SOUND_EFFECT,
            VoiceSwitchStatus.MULTITTS_SOUND_EFFECT -> 1L
            else -> 0L
        }
        _state.update { cur ->
            cur.copy(
                lastVoiceAction = outcome.detail,
                voiceSwitchHits = cur.voiceSwitchHits + hitInc,
                voiceSwitchFallbacks = cur.voiceSwitchFallbacks + fallbackInc,
                soundEffectHits = cur.soundEffectHits + sfxInc
            )
        }
    }

    fun recordParagraphSoundEffects(effectNames: List<String>) {
        val cleaned = effectNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return
        _state.update { cur ->
            cur.copy(lastSoundEffects = cleaned.take(4).joinToString("、"))
        }
    }

    fun recordServerError(errorMsg: String?) {
        _state.update { cur -> cur.copy(serverError = errorMsg) }
    }

    fun recordRequestError(errorMsg: String) {
        _state.update { cur -> cur.copy(lastError = errorMsg) }
    }
}
