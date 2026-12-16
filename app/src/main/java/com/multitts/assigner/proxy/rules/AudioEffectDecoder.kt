package com.multitts.assigner.proxy.rules

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.LruCache
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import java.io.ByteArrayOutputStream

/**
 * 基于 Android 原生 MediaExtractor + MediaCodec 解码内存 MP3/OGG/WAV 为单声道 16-bit WAV：
 *   - 0 临时文件：通过 MediaDataSource 直接从字节数组喂给解压器；
 *   - 自动监听 INFO_OUTPUT_FORMAT_CHANGED 刷新采样率与声道数；
 *   - 内置 LRU 原始单声道 PCM 缓存（按文件名索引），调节音量时无需重新解码 MP3。
 */
class AudioEffectDecoder {

    private data class CachedMonoPcm(
        val sampleRate: Int,
        val mono16Pcm: ByteArray
    )

    private val cacheLock = Any()
    private val pcmCache = LruCache<String, CachedMonoPcm>(48)

    /** 将压缩音效音频字节解码为标准 WAV，并按 volume (0.3~1.2) 缩放音量 */
    fun decodeAudioBytesToWav(cacheKey: String, rawAudioBytes: ByteArray, volume: Float = 0.85f): ByteArray? {
        if (rawAudioBytes.isEmpty()) return null
        val cached = synchronized(cacheLock) { pcmCache.get(cacheKey) }
        val basePcm = cached ?: run {
            val decoded = decodeUncachedMonoPcm(rawAudioBytes) ?: return null
            synchronized(cacheLock) {
                pcmCache.put(cacheKey, decoded)
            }
            decoded
        }
        val scaledPcm = WavAudioUtils.applyVolumeTo16BitPcm(basePcm.mono16Pcm, volume)
        return WavAudioUtils.wrapPcmAsWav(scaledPcm, sampleRate = basePcm.sampleRate, channels = 1, bitsPerSample = 16)
    }

    /** 一次性解码动态合成音频字节（不占用固定音效 LRU 缓存） */
    fun decodeTransientToWav(rawAudioBytes: ByteArray, volume: Float = 1.0f): ByteArray? {
        if (rawAudioBytes.isEmpty()) return null
        val decoded = decodeUncachedMonoPcm(rawAudioBytes) ?: return null
        val scaledPcm = WavAudioUtils.applyVolumeTo16BitPcm(decoded.mono16Pcm, volume)
        return WavAudioUtils.wrapPcmAsWav(scaledPcm, sampleRate = decoded.sampleRate, channels = 1, bitsPerSample = 16)
    }

    fun clearCache() {
        synchronized(cacheLock) { pcmCache.evictAll() }
    }

    private fun decodeUncachedMonoPcm(rawAudioBytes: ByteArray): CachedMonoPcm? {
        // 如果输入本身就已经是 WAV，直接解析无需走 MediaCodec
        WavAudioUtils.parseWavOrNull(rawAudioBytes)?.let { parsed ->
            return CachedMonoPcm(parsed.sampleRate, WavAudioUtils.toMono16Bit(parsed))
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return runCatching {
            val dataSource = object : MediaDataSource() {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position < 0 || position >= rawAudioBytes.size) return -1
                    val avail = rawAudioBytes.size - position.toInt()
                    val toCopy = minOf(size, avail)
                    System.arraycopy(rawAudioBytes, position.toInt(), buffer, offset, toCopy)
                    return toCopy
                }

                override fun getSize(): Long = rawAudioBytes.size.toLong()
                override fun close() {}
            }
            extractor.setDataSource(dataSource)

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) return null

            extractor.selectTrack(audioTrackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            var outSampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48000
            var outChannels = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 1

            val pcmBos = ByteArrayOutputStream(rawAudioBytes.size * 4)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            val deadlineNs = System.nanoTime() + 3_000_000_000L

            while (!outputEos && System.nanoTime() < deadlineNs) {
                if (!inputEos) {
                    val inIdx = codec!!.dequeueInputBuffer(8000L)
                    if (inIdx >= 0) {
                        val inBuf = codec!!.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec!!.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                codec!!.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec!!.dequeueOutputBuffer(bufferInfo, 8000L)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec!!.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            val chunk = ByteArray(bufferInfo.size)
                            outBuf.position(bufferInfo.offset)
                            outBuf.get(chunk)
                            pcmBos.write(chunk)
                        }
                        codec!!.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec!!.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

            val rawPcm = pcmBos.toByteArray()
            if (rawPcm.isEmpty()) return null
            val mono16 = WavAudioUtils.toMono16Bit(
                WavAudioUtils.PcmAudio(
                    sampleRate = outSampleRate.coerceIn(8000, 96000),
                    channels = outChannels.coerceIn(1, 2),
                    bitsPerSample = 16,
                    pcmBytes = rawPcm
                )
            )
            CachedMonoPcm(outSampleRate.coerceIn(8000, 96000), mono16)
        }.getOrNull().also {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
