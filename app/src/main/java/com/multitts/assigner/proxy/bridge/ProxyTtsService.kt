package com.multitts.assigner.proxy.bridge

import android.app.Activity
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import com.multitts.assigner.MultiTtsApp
import kotlinx.coroutines.runBlocking

/**
 * 通用 Android 系统 TTS 引擎服务（TextToSpeechService）：
 * 让不走 HTTP 接口的第三方阅读 App 也能直接使用代理层的跨段对话归属与「当前听书」角色表。
 */
class ProxyTtsService : TextToSpeechService() {

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        return when (lang?.lowercase()) {
            "zh", "zho", "cmn", "chi", "en", "eng" -> TextToSpeech.LANG_AVAILABLE
            else -> TextToSpeech.LANG_AVAILABLE
        }
    }

    override fun onGetLanguage(): Array<String> = arrayOf("zho", "CHN", "")

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        return TextToSpeech.LANG_AVAILABLE
    }

    override fun onStop() {}

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return
        val text = request.charSequenceText?.toString().orEmpty()
        if (text.isBlank()) {
            callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return
        }

        val app = applicationContext as? MultiTtsApp ?: run {
            callback.error()
            return
        }

        val speechRate = request.speechRate.coerceIn(25, 300)
        val normalizedSpeed = ((speechRate / 2.0f).toInt()).coerceIn(20, 150)
        val settings = app.proxySettingsStore.currentSettings()
        val rawBook = "系统TTS默认书"
        val resolvedBook = app.coordinator.bookGroupResolver?.invoke(rawBook)?.trim()?.ifEmpty { "默认小说" } ?: rawBook

        app.diagnostics.recordIncomingRequest(
            channel = "系统 TTS 引擎",
            bookName = resolvedBook,
            textPreview = text
        )
        SmartProxyForegroundService.notifyLiveTtsActivity(app)

        val preloadedWav = app.chapterAudioPreloader.lookupCachedWav(resolvedBook, text, settings)
        var skippedCompletely = false
        val mergedWav = if (preloadedWav != null && preloadedWav.size > 44) {
            app.chapterAudioPreloader.onParagraphServed(resolvedBook, text, settings)
            runCatching {
                runBlocking {
                    app.coordinator.attributeParagraphDetailed(
                        bookName = rawBook,
                        paragraph = text,
                        settings = settings,
                        recordToLiveLog = true,
                        skipNeuralInference = true
                    )
                }
            }
            preloadedWav
        } else {
            app.chapterAudioPreloader.onLiveRequestStart()
            try {
                runBlocking {
                    val detailed = app.coordinator.attributeParagraphDetailed(
                        bookName = rawBook,
                        paragraph = text,
                        settings = settings,
                        recordToLiveLog = true
                    )
                    if (detailed.skippedByFilter) {
                        skippedCompletely = true
                        ByteArray(0)
                    } else {
                        app.downstreamClient.synthesizeDecisionsWav(
                            decisions = detailed.decisions,
                            bookKey = resolvedBook,
                            speed = normalizedSpeed,
                            settings = settings,
                            roleRegistry = app.coordinator.roleRegistry,
                            diagnostics = app.diagnostics,
                            originalParagraph = detailed.filteredParagraph
                        ).wavBytes
                    }
                }
            } finally {
                app.chapterAudioPreloader.onLiveRequestEnd()
                app.chapterAudioPreloader.onParagraphServed(resolvedBook, text, settings)
            }
        }

        if (skippedCompletely) {
            callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return
        }

        val pcm = WavAudioUtils.parseWavOrNull(mergedWav)
        if (pcm == null) {
            callback.error()
            return
        }

        callback.start(pcm.sampleRate, AudioFormat.ENCODING_PCM_16BIT, pcm.channels)
        val maxChunk = callback.maxBufferSize.coerceIn(1024, 16384)
        var offset = 0
        while (offset < pcm.pcmBytes.size) {
            val len = minOf(maxChunk, pcm.pcmBytes.size - offset)
            val ret = callback.audioAvailable(pcm.pcmBytes, offset, len)
            if (ret != TextToSpeech.SUCCESS) break
            offset += len
        }
        callback.done()
    }
}

/** 供系统 TTS 设置面板自检语音包完整性的标准响应 Activity */
class TtsCheckVoiceDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = Intent().apply {
            putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, arrayListOf("zho-CHN"))
            putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, arrayListOf())
        }
        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, intent)
        finish()
    }
}
