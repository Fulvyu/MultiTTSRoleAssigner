package com.multitts.assigner.proxy

import com.multitts.assigner.proxy.bridge.WavAudioUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class WavAudioUtilsMixTest {

    private fun readMonoSamples(wav: ByteArray): ShortArray {
        val parsed = WavAudioUtils.parseWavOrNull(wav)!!
        val count = parsed.pcmBytes.size / 2
        val out = ShortArray(count)
        ByteBuffer.wrap(parsed.pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private fun buildConstWav(sampleRate: Int, durationMs: Int, amplitude: Short): ByteArray {
        val count = (sampleRate * durationMs / 1000).coerceAtLeast(1)
        val pcm = ByteArray(count * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) bb.putShort(amplitude)
        return WavAudioUtils.wrapPcmAsWav(pcm, sampleRate, 1, 16)
    }

    @Test
    fun test_float_pcm_to_wav_clamping_and_roundtrip() {
        val floats = floatArrayOf(0.5f, -0.5f, 1.8f, -2.0f, 0.0f)
        val wav = WavAudioUtils.floatPcmToWav(floats, 24000)
        val parsed = WavAudioUtils.parseWavOrNull(wav)
        assertNotNull(parsed)
        assertEquals(24000, parsed!!.sampleRate)

        val samples = readMonoSamples(wav)
        assertEquals(5, samples.size)
        assertTrue(abs(samples[0] - 16383) <= 2)
        assertTrue(abs(samples[1] + 16383) <= 2)
        assertEquals(32767, samples[2].toInt())
        assertEquals(-32768, samples[3].toInt())
        assertEquals(0, samples[4].toInt())
    }

    @Test
    fun test_mix_overlay_wav_cross_samplerate_fade_and_clipping_guard() {
        // 人声：24000Hz 300ms 常值 10000
        val speechWav = buildConstWav(sampleRate = 24000, durationMs = 300, amplitude = 10000)
        // 环境音1：不同采样率 16000Hz 较短 100ms 常值 10000
        val shortEffect = buildConstWav(sampleRate = 16000, durationMs = 100, amplitude = 10000)

        val mixedShort = WavAudioUtils.mixOverlayWav(speechWav, shortEffect, effectVolume = 0.5f)
        val parsedShort = WavAudioUtils.parseWavOrNull(mixedShort)!!
        assertEquals(24000, parsedShort.sampleRate)
        val outShort = readMonoSamples(mixedShort)
        // 输出时长严格对齐人声长度
        assertEquals(24000 * 300 / 1000, outShort.size)
        // 第一个采样受淡入增益 (~0) 影响应接近原始人声 10000
        assertTrue("起始淡入边缘应平滑贴近人声: ${outShort[0]}", outShort[0] in 9990..10100)
        // 中段 (1200 处约 50ms，正处于效果内) 应混合升高至约 15000
        assertTrue("叠加段峰值应抬升: ${outShort[1200]}", outShort[1200] in 14000..15500)
        // 后段超出 100ms 环境音时长，应回归纯人声 10000
        assertEquals(10000, outShort.last().toInt())

        // 环境音2：比人声更长且双方接近满幅 -> 升采样至较高 48000Hz，验证自动裁切与软限幅防止溢出回绕为负数
        val loudSpeech = buildConstWav(sampleRate = 24000, durationMs = 200, amplitude = 30000)
        val loudLongEffect = buildConstWav(sampleRate = 48000, durationMs = 800, amplitude = 30000)
        val mixedLoud = WavAudioUtils.mixOverlayWav(loudSpeech, loudLongEffect, effectVolume = 0.8f)
        val parsedLoud = WavAudioUtils.parseWavOrNull(mixedLoud)!!
        assertEquals(48000, parsedLoud.sampleRate)
        val outLoud = readMonoSamples(mixedLoud)
        assertEquals(48000 * 200 / 1000, outLoud.size)
        assertTrue("叠音相加绝不可回绕溢出为负数", outLoud.all { it >= 0 })
        assertTrue("中间段应受软限幅约束在安全范围内: ${outLoud[4800]}", outLoud[4800].toInt() in 28000..32767)
    }
}
