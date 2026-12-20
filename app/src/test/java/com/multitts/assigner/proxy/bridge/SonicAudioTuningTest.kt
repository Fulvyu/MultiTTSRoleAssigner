package com.multitts.assigner.proxy.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SonicAudioTuningTest {

    private fun generateSineWav(
        sampleRate: Int = 24000,
        durationSec: Float = 0.5f,
        freqHz: Double = 200.0,
        amplitude: Double = 10000.0
    ): ByteArray {
        val count = (sampleRate * durationSec).toInt()
        val pcm = ByteArray(count * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val sample = (sin(2.0 * PI * freqHz * i / sampleRate) * amplitude).toInt().coerceIn(-32768, 32767)
            bb.putShort(sample.toShort())
        }
        return WavAudioUtils.wrapPcmAsWav(pcm, sampleRate = sampleRate, channels = 1, bitsPerSample = 16)
    }

    private fun estimateFrequencyHz(pcmBytes: ByteArray, sampleRate: Int): Double {
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val n = pcmBytes.size / 2
        if (n < 100) return 0.0
        var crossings = 0
        var prev = bb.getShort(0).toInt()
        for (i in 1 until n) {
            val cur = bb.getShort(i * 2).toInt()
            if (prev <= 0 && cur > 0) crossings++
            prev = cur
        }
        val durationSec = n.toDouble() / sampleRate.toDouble()
        return crossings / durationSec
    }

    private fun peakAmplitude(pcmBytes: ByteArray): Int {
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val n = pcmBytes.size / 2
        var maxVal = 0
        for (i in 0 until n) {
            val v = abs(bb.getShort(i * 2).toInt())
            if (v > maxVal) maxVal = v
        }
        return maxVal
    }

    @Test
    fun speedDoubleHalvesDurationWhilePreservingPitch() {
        val baseWav = generateSineWav(sampleRate = 24000, durationSec = 0.6f, freqHz = 200.0)
        val baseParsed = WavAudioUtils.parseWavOrNull(baseWav)!!
        val tunedWav = WavAudioUtils.applyAudioTuning(baseWav, speed = 2.0f, pitch = 1.0f, volume = 1.0f)
        val tunedParsed = WavAudioUtils.parseWavOrNull(tunedWav)!!

        val lengthRatio = tunedParsed.pcmBytes.size.toDouble() / baseParsed.pcmBytes.size.toDouble()
        assertTrue("2.0x 语速应将时长压缩至约 0.5x，实际=$lengthRatio", lengthRatio in 0.42..0.58)

        val freq = estimateFrequencyHz(tunedParsed.pcmBytes, tunedParsed.sampleRate)
        assertTrue("2.0x 变速应保持基频约 200Hz，实际=$freq", freq in 175.0..225.0)
    }

    @Test
    fun pitchShiftChangesFrequencyWhilePreservingDuration() {
        val baseWav = generateSineWav(sampleRate = 24000, durationSec = 0.6f, freqHz = 200.0)
        val baseParsed = WavAudioUtils.parseWavOrNull(baseWav)!!
        val tunedWav = WavAudioUtils.applyAudioTuning(baseWav, speed = 1.0f, pitch = 1.5f, volume = 1.0f)
        val tunedParsed = WavAudioUtils.parseWavOrNull(tunedWav)!!

        val lengthRatio = tunedParsed.pcmBytes.size.toDouble() / baseParsed.pcmBytes.size.toDouble()
        assertTrue("1.5x 变调应保持时长约 1.0x，实际=$lengthRatio", lengthRatio in 0.88..1.12)

        val freq = estimateFrequencyHz(tunedParsed.pcmBytes, tunedParsed.sampleRate)
        assertTrue("1.5x 变调应将 200Hz 抬升至约 300Hz，实际=$freq", freq in 265.0..335.0)
    }

    @Test
    fun streamingWavWithUnknownDataChunkSizeIsParsedAndVolumeScaled() {
        val baseWav = generateSineWav(sampleRate = 24000, durationSec = 0.25f, amplitude = 10000.0)
        // 模拟 Android TextToSpeech.synthesizeToFile 写出的 data chunkSize = -1 (0xFFFFFFFF) 流式 WAV 头
        val streamingWav = baseWav.copyOf()
        ByteBuffer.wrap(streamingWav, 40, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(-1)

        val parsed = WavAudioUtils.parseWavOrNull(streamingWav)
        assertNotNull("流式 WAV 头(data=-1)必须能正常解析", parsed)
        assertEquals(baseWav.size - 44, parsed!!.pcmBytes.size)

        val louderWav = WavAudioUtils.applyAudioTuning(streamingWav, speed = 1.0f, pitch = 1.0f, volume = 1.8f)
        val louderParsed = WavAudioUtils.parseWavOrNull(louderWav)!!
        val peak = peakAmplitude(louderParsed.pcmBytes)
        assertTrue("1.8x 音量峰值应显著放大至 ~18000，实际=$peak", peak in 16500..19500)

        val quieterWav = WavAudioUtils.applyAudioTuning(streamingWav, speed = 1.0f, pitch = 1.0f, volume = 0.3f)
        val quieterParsed = WavAudioUtils.parseWavOrNull(quieterWav)!!
        val qPeak = peakAmplitude(quieterParsed.pcmBytes)
        assertTrue("0.3x 音量峰值应缩减至 ~3000，实际=$qPeak", qPeak in 2600..3400)
    }
}
