package com.multitts.assigner.proxy.bridge

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 零依赖 PCM / WAV 音频解析、采样率统一、声道归一与无缝拼接工具。
 * 解决跨不同 MultiTTS 离线语音引擎（如 16kHz 搜狗混搭 24kHz 微软/字节）直接拼接导致破音变调的问题。
 */
object WavAudioUtils {

    data class PcmAudio(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val pcmBytes: ByteArray
    )

    fun parseWavOrNull(bytes: ByteArray): PcmAudio? {
        if (bytes.size < 44) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) {
            return null
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 1
        var sampleRate = 24000
        var bitsPerSample = 16
        var pcmOffset = -1
        var pcmSize = 0

        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4)
            pos += 8
            if (chunkId == "fmt " && chunkSize >= 16 && pos + chunkSize <= bytes.size) {
                channels = bb.getShort(pos + 2).toInt() and 0xFFFF
                sampleRate = bb.getInt(pos + 4)
                bitsPerSample = bb.getShort(pos + 14).toInt() and 0xFFFF
            } else if (chunkId == "data") {
                pcmOffset = pos
                val remaining = (bytes.size - pos).coerceAtLeast(0)
                // 兼容 Android TextToSpeech.synthesizeToFile 写出的流式 WAV 头（data 长度可能为 0 或 0xFFFFFFFF/-1）
                pcmSize = if (chunkSize <= 0 || chunkSize > remaining) remaining else chunkSize
                break
            }
            if (chunkSize < 0) break
            pos += chunkSize + (chunkSize and 1)
        }
        if (pcmOffset < 0 || pcmSize <= 0) return null
        val alignedSize = if (bitsPerSample == 8) pcmSize else (pcmSize and 1.inv())
        if (alignedSize <= 0) return null
        return PcmAudio(
            sampleRate = sampleRate.coerceIn(8000, 96000),
            channels = channels.coerceIn(1, 2),
            bitsPerSample = if (bitsPerSample == 8) 8 else 16,
            pcmBytes = bytes.copyOfRange(pcmOffset, pcmOffset + alignedSize)
        )
    }

    /** 将多个 WAV 片段统一为统一采样率/16bit/单声道并穿插可控微停顿，打包为完整 WAV */
    fun mergeWavs(wavChunks: List<ByteArray>, pauseMsBetweenChunks: Int = 90): ByteArray {
        val gap = pauseMsBetweenChunks.coerceIn(0, 600)
        return mergeWavsWithGaps(wavChunks.map { it to gap })
    }

    /** 支持为每个片段单独指定紧随其后的微停顿毫秒数（例如音效后衔接 25ms，角色间衔接 90ms），自动过滤空音频 */
    fun mergeWavsWithGaps(chunksWithPauseAfterMs: List<Pair<ByteArray, Int>>): ByteArray {
        val parsed = chunksWithPauseAfterMs.mapNotNull { (bytes, gapMs) ->
            parseWavOrNull(bytes)?.let { it to gapMs.coerceIn(0, 600) }
        }
        if (parsed.isEmpty()) return buildSilentWav(24000, 100)

        val targetRate = parsed.maxOf { it.first.sampleRate }.coerceIn(16000, 48000)
        val estimatedSize = parsed.sumOf { (pcm, gapMs) ->
            pcm.pcmBytes.size + ((targetRate * gapMs) / 1000) * 2
        }
        val pcmOut = ByteArrayOutputStream(estimatedSize.coerceAtLeast(1024))
        parsed.forEachIndexed { idx, (chunk, gapMs) ->
            val mono16 = toMono16Bit(chunk)
            val resampled = if (chunk.sampleRate == targetRate) {
                mono16
            } else {
                resample16BitMono(mono16, chunk.sampleRate, targetRate)
            }
            pcmOut.write(resampled)
            if (idx < parsed.lastIndex && gapMs > 0) {
                val silenceBytes = ((targetRate * gapMs) / 1000) * 2
                if (silenceBytes > 0) {
                    pcmOut.write(ByteArray(silenceBytes))
                }
            }
        }
        return wrapPcmAsWav(pcmOut.toByteArray(), sampleRate = targetRate, channels = 1, bitsPerSample = 16)
    }

    /**
     * 温和裁剪 WAV 尾部多余纯静音并施加线性微淡出（用于长句逗号拆片改为句号收尾后的自然无缝拼接）。
     * 采用保守低能量阈值（<= 220 / 32768，约 -43 dBFS），绝不误切任何轻声或清辅音尾音。
     */
    fun trimTrailingSilenceForSeamlessJoin(
        wavBytes: ByteArray,
        keepTailMs: Int = 45,
        fadeOutMs: Int = 4,
        silenceThreshold: Int = 220
    ): ByteArray {
        val parsed = parseWavOrNull(wavBytes) ?: return wavBytes
        val pcm = toMono16Bit(parsed)
        val totalSamples = pcm.size / 2
        if (totalSamples < 64) return wavBytes

        val src = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        var lastVoiceIdx = -1
        for (i in totalSamples - 1 downTo 0) {
            if (kotlin.math.abs(src.getShort(i * 2).toInt()) > silenceThreshold) {
                lastVoiceIdx = i
                break
            }
        }
        if (lastVoiceIdx < 0) return wavBytes

        val keepSamples = (parsed.sampleRate * keepTailMs.coerceIn(10, 300)) / 1000
        val newEndExclusive = (lastVoiceIdx + 1 + keepSamples).coerceAtMost(totalSamples)
        if (newEndExclusive >= totalSamples) return wavBytes

        val trimmed = pcm.copyOf(newEndExclusive * 2)
        val fadeSamples = ((parsed.sampleRate * fadeOutMs.coerceIn(0, 20)) / 1000).coerceAtMost(newEndExclusive)
        if (fadeSamples > 1) {
            val bb = ByteBuffer.wrap(trimmed).order(ByteOrder.LITTLE_ENDIAN)
            val fadeStart = newEndExclusive - fadeSamples
            for (k in 0 until fadeSamples) {
                val idx = fadeStart + k
                val factor = (fadeSamples - 1 - k).toFloat() / fadeSamples.toFloat()
                val v = (bb.getShort(idx * 2).toFloat() * factor).toInt().coerceIn(-32768, 32767)
                bb.putShort(idx * 2, v.toShort())
            }
        }
        return wrapPcmAsWav(trimmed, sampleRate = parsed.sampleRate, channels = 1, bitsPerSample = 16)
    }

    /**
     * 温和裁剪 WAV 片首多余纯静音并施加线性微淡入，避免长句拆片后出现双倍停顿或接缝咔嗒声。
     */
    fun trimLeadingSilenceForSeamlessJoin(
        wavBytes: ByteArray,
        keepHeadMs: Int = 20,
        fadeInMs: Int = 4,
        silenceThreshold: Int = 220
    ): ByteArray {
        val parsed = parseWavOrNull(wavBytes) ?: return wavBytes
        val pcm = toMono16Bit(parsed)
        val totalSamples = pcm.size / 2
        if (totalSamples < 64) return wavBytes

        val src = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        var firstVoiceIdx = -1
        for (i in 0 until totalSamples) {
            if (kotlin.math.abs(src.getShort(i * 2).toInt()) > silenceThreshold) {
                firstVoiceIdx = i
                break
            }
        }
        if (firstVoiceIdx <= 0) return wavBytes

        val keepSamples = (parsed.sampleRate * keepHeadMs.coerceIn(5, 150)) / 1000
        val newStart = (firstVoiceIdx - keepSamples).coerceAtLeast(0)
        if (newStart <= 0) return wavBytes

        val newCount = totalSamples - newStart
        val trimmed = pcm.copyOfRange(newStart * 2, totalSamples * 2)
        val fadeSamples = ((parsed.sampleRate * fadeInMs.coerceIn(0, 20)) / 1000).coerceAtMost(newCount)
        if (fadeSamples > 1) {
            val bb = ByteBuffer.wrap(trimmed).order(ByteOrder.LITTLE_ENDIAN)
            for (k in 0 until fadeSamples) {
                val factor = (k + 1).toFloat() / fadeSamples.toFloat()
                val v = (bb.getShort(k * 2).toFloat() * factor).toInt().coerceIn(-32768, 32767)
                bb.putShort(k * 2, v.toShort())
            }
        }
        return wrapPcmAsWav(trimmed, sampleRate = parsed.sampleRate, channels = 1, bitsPerSample = 16)
    }

    /**
     * 对完整 WAV 字节流应用内置 Sonic DSP 调音：
     * - 独立变速不变调（speed: 0.50x ~ 2.00x）
     * - 独立变调不变速（pitch: 0.50x ~ 2.00x）
     * - 防破音软限幅音量调节（volume: 0.20x ~ 2.00x）
     */
    fun applyAudioTuning(
        wavBytes: ByteArray,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
        volume: Float = 1.0f
    ): ByteArray {
        val safeSpeed = speed.coerceIn(0.5f, 2.0f)
        val safePitch = pitch.coerceIn(0.5f, 2.0f)
        val safeVolume = volume.coerceIn(0.2f, 2.0f)
        val needSpeedOrPitch = kotlin.math.abs(safeSpeed - 1.0f) >= 0.005f ||
            kotlin.math.abs(safePitch - 1.0f) >= 0.005f
        val needVolume = kotlin.math.abs(safeVolume - 1.0f) >= 0.005f
        if (!needSpeedOrPitch && !needVolume) return wavBytes

        val parsed = parseWavOrNull(wavBytes) ?: return wavBytes
        var pcm = toMono16Bit(parsed)
        if (needSpeedOrPitch) {
            pcm = SonicAudioProcessor.processMono16(
                pcmBytes = pcm,
                sampleRate = parsed.sampleRate,
                speed = safeSpeed,
                pitch = safePitch
            )
        }
        if (needVolume) {
            pcm = applyVolumeTo16BitPcm(pcm, safeVolume)
        }
        return wrapPcmAsWav(pcm, sampleRate = parsed.sampleRate, channels = 1, bitsPerSample = 16)
    }

    /** 对完整 WAV 字节流应用音量增益并重新封装 WAV（若增益接近 1.0 或非 PCM WAV 则原样返回） */
    fun scaleWavVolume(wavBytes: ByteArray, volume: Float): ByteArray {
        return applyAudioTuning(wavBytes, speed = 1.0f, pitch = 1.0f, volume = volume)
    }

    /** 对 16-bit Little-Endian PCM 做音量缩放（>1.0x 时采用平滑软限幅防削波失真） */
    fun applyVolumeTo16BitPcm(pcmBytes: ByteArray, volume: Float): ByteArray {
        val gain = volume.coerceIn(0.1f, 2.0f)
        if (kotlin.math.abs(gain - 1.0f) < 0.005f) return pcmBytes
        val samples = pcmBytes.size / 2
        if (samples <= 0) return pcmBytes
        val src = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArray(samples * 2)
        val dst = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        if (gain <= 1.0f) {
            for (i in 0 until samples) {
                val scaled = (src.getShort(i * 2).toFloat() * gain).toInt().coerceIn(-32768, 32767)
                dst.putShort(scaled.toShort())
            }
        } else {
            // 超过 0.85 满量程时进入 tanh 软膝压缩，放大音量到 1.5x~2.0x 时响亮清晰且不破音
            val knee = 0.85f
            val headroom = 1.0f - knee
            for (i in 0 until samples) {
                val norm = (src.getShort(i * 2).toFloat() / 32768f) * gain
                val limited = when {
                    norm > knee -> knee + headroom * kotlin.math.tanh(((norm - knee) / headroom).toDouble()).toFloat()
                    norm < -knee -> -knee - headroom * kotlin.math.tanh(((-norm - knee) / headroom).toDouble()).toFloat()
                    else -> norm
                }
                val sample = (limited * 32767f).toInt().coerceIn(-32768, 32767)
                dst.putShort(sample.toShort())
            }
        }
        return out
    }

    fun buildSilentWav(sampleRate: Int = 24000, durationMs: Int = 120): ByteArray {
        val samples = (sampleRate * durationMs.coerceIn(20, 2000)) / 1000
        val pcm = ByteArray(samples * 2)
        return wrapPcmAsWav(pcm, sampleRate = sampleRate, channels = 1, bitsPerSample = 16)
    }

    fun wrapPcmAsWav(pcmBytes: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val totalDataLen = pcmBytes.size
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort()) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
        }
        val out = ByteArray(44 + totalDataLen)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcmBytes, 0, out, 44, totalDataLen)
        return out
    }

    internal fun toMono16Bit(audio: PcmAudio): ByteArray {
        if (audio.bitsPerSample == 16 && audio.channels == 1) return audio.pcmBytes
        if (audio.bitsPerSample == 16 && audio.channels == 2) {
            val frames = audio.pcmBytes.size / 4
            val out = ByteArray(frames * 2)
            val src = ByteBuffer.wrap(audio.pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            val dst = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frames) {
                val left = src.short.toInt()
                val right = src.short.toInt()
                dst.putShort(((left + right) / 2).toShort())
            }
            return out
        }
        // 8bit 兜底转 16bit
        val frames = audio.pcmBytes.size / audio.channels
        val out = ByteArray(frames * 2)
        val dst = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = (audio.pcmBytes[i * audio.channels].toInt() and 0xFF) - 128
            dst.putShort((v shl 8).toShort())
        }
        return out
    }

    private fun resample16BitMono(srcBytes: ByteArray, srcRate: Int, dstRate: Int): ByteArray {
        val srcLen = srcBytes.size / 2
        if (srcLen <= 1 || srcRate == dstRate) return srcBytes
        val dstLen = ((srcLen.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val src = ByteBuffer.wrap(srcBytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArray(dstLen * 2)
        val dst = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until dstLen) {
            val pos = i.toDouble() * srcRate / dstRate
            val idx0 = pos.toInt().coerceIn(0, srcLen - 1)
            val idx1 = (idx0 + 1).coerceIn(0, srcLen - 1)
            val frac = pos - idx0
            val s0 = src.getShort(idx0 * 2).toDouble()
            val s1 = src.getShort(idx1 * 2).toDouble()
            val sample = (s0 + (s1 - s0) * frac).toInt().coerceIn(-32768, 32767)
            dst.putShort(sample.toShort())
        }
        return out
    }
}
