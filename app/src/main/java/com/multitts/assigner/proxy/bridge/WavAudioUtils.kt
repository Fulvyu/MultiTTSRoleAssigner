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
                pcmSize = minOf(chunkSize.coerceAtLeast(0), bytes.size - pos)
                break
            }
            pos += chunkSize + (chunkSize and 1)
        }
        if (pcmOffset < 0 || pcmSize <= 0) return null
        return PcmAudio(
            sampleRate = sampleRate.coerceIn(8000, 96000),
            channels = channels.coerceIn(1, 2),
            bitsPerSample = if (bitsPerSample == 8) 8 else 16,
            pcmBytes = bytes.copyOfRange(pcmOffset, pcmOffset + pcmSize)
        )
    }

    /** 将多个 WAV 片段统一为 24kHz / 16bit / 单声道并穿插可控微停顿，打包为完整 WAV */
    fun mergeWavs(wavChunks: List<ByteArray>, pauseMsBetweenChunks: Int = 90): ByteArray {
        val parsed = wavChunks.mapNotNull { parseWavOrNull(it) }
        if (parsed.isEmpty()) return buildSilentWav(24000, 100)

        val targetRate = parsed.maxOf { it.sampleRate }.coerceIn(16000, 48000)
        val silenceBytesCount = ((targetRate * pauseMsBetweenChunks.coerceIn(0, 600)) / 1000) * 2
        val silence = ByteArray(silenceBytesCount)

        val pcmOut = ByteArrayOutputStream(parsed.sumOf { it.pcmBytes.size } + parsed.size * silenceBytesCount)
        parsed.forEachIndexed { idx, chunk ->
            val mono16 = toMono16Bit(chunk)
            val resampled = if (chunk.sampleRate == targetRate) {
                mono16
            } else {
                resample16BitMono(mono16, chunk.sampleRate, targetRate)
            }
            pcmOut.write(resampled)
            if (idx < parsed.lastIndex && silence.isNotEmpty()) {
                pcmOut.write(silence)
            }
        }
        return wrapPcmAsWav(pcmOut.toByteArray(), sampleRate = targetRate, channels = 1, bitsPerSample = 16)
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

    private fun toMono16Bit(audio: PcmAudio): ByteArray {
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
