package com.multitts.assigner.proxy.bridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 零依赖纯 Kotlin 专业语音 DSP 引擎（基于经典 Sonic / WSOLA 基音同步叠加算法）：
 * - 独立变速不变调（speed: 0.50x ~ 2.00x）
 * - 独立变调不变速（pitch: 0.50x ~ 2.00x）
 * - 彻底摆脱 MultiTTS 离线引擎忽略 Android TextToSpeech.setSpeechRate / setPitch 的限制，
 *   对所有离线/在线音色、试听和阅读 App 听书 100% 实时生效。
 */
object SonicAudioProcessor {

    private const val MINIMUM_PITCH = 65
    private const val MAXIMUM_PITCH = 400
    private const val AMDF_FREQUENCY = 4000

    /**
     * 对 16-bit Little-Endian 单声道 PCM 字节流应用变速不变调 + 变调不变速处理。
     */
    fun processMono16(
        pcmBytes: ByteArray,
        sampleRate: Int,
        speed: Float,
        pitch: Float
    ): ByteArray {
        val safeSpeed = speed.coerceIn(0.5f, 2.0f)
        val safePitch = pitch.coerceIn(0.5f, 2.0f)
        if (abs(safeSpeed - 1.0f) < 0.005f && abs(safePitch - 1.0f) < 0.005f) {
            return pcmBytes
        }
        val numSamples = pcmBytes.size / 2
        if (numSamples < 64) return pcmBytes

        val src = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val inputSamples = ShortArray(numSamples) { i -> src.getShort(i * 2) }

        val engine = SonicStream(
            sampleRate = sampleRate.coerceIn(8000, 96000),
            speed = safeSpeed,
            pitch = safePitch
        )
        engine.queueInput(inputSamples, numSamples)
        engine.queueEndOfStream()

        val outCount = engine.outputFrameCount
        if (outCount <= 0) return pcmBytes
        val outShorts = ShortArray(outCount)
        val readCount = engine.readOutput(outShorts, outCount)
        if (readCount <= 0) return pcmBytes

        val outBytes = ByteArray(readCount * 2)
        val dst = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until readCount) {
            dst.putShort(outShorts[i])
        }
        return outBytes
    }

    private class SonicStream(
        private val sampleRate: Int,
        private val speed: Float,
        private val pitch: Float
    ) {
        private val minPeriod: Int = max(1, sampleRate / MAXIMUM_PITCH)
        private val maxPeriod: Int = max(minPeriod + 1, sampleRate / MINIMUM_PITCH)
        private val maxRequiredFrameCount: Int = 2 * maxPeriod
        private val downSampleBuffer = ShortArray(maxRequiredFrameCount)

        private var inputBuffer = ShortArray(maxRequiredFrameCount * 2)
        private var inputFrameCount = 0

        private var outputBuffer = ShortArray(maxRequiredFrameCount * 2)
        var outputFrameCount = 0
            private set

        private var pitchBuffer = ShortArray(maxRequiredFrameCount * 2)
        private var pitchFrameCount = 0

        private var oldRatePosition = 0
        private var newRatePosition = 0
        private var remainingInputToCopyFrameCount = 0
        private var prevPeriod = 0
        private var prevMinDiff = 0
        private var minDiff = 0
        private var maxDiff = 0

        fun queueInput(samples: ShortArray, count: Int) {
            inputBuffer = ensureSpace(inputBuffer, inputFrameCount, count)
            System.arraycopy(samples, 0, inputBuffer, inputFrameCount, count)
            inputFrameCount += count
            processStreamInput()
        }

        fun queueEndOfStream() {
            val remainingFrameCount = inputFrameCount
            val s = speed / pitch
            val r = pitch
            val expectedOutputFrames = outputFrameCount +
                ((remainingFrameCount / s + pitchFrameCount) / r + 0.5f).toInt()

            inputBuffer = ensureSpace(inputBuffer, inputFrameCount, remainingFrameCount + 2 * maxRequiredFrameCount)
            for (i in 0 until 2 * maxRequiredFrameCount) {
                inputBuffer[remainingFrameCount + i] = 0
            }
            inputFrameCount += 2 * maxRequiredFrameCount
            processStreamInput()
            if (outputFrameCount > expectedOutputFrames) {
                outputFrameCount = expectedOutputFrames
            }
            inputFrameCount = 0
            remainingInputToCopyFrameCount = 0
            pitchFrameCount = 0
        }

        fun readOutput(dest: ShortArray, maxFrames: Int): Int {
            val framesToRead = min(outputFrameCount, maxFrames)
            if (framesToRead <= 0) return 0
            System.arraycopy(outputBuffer, 0, dest, 0, framesToRead)
            outputFrameCount -= framesToRead
            if (outputFrameCount > 0) {
                System.arraycopy(outputBuffer, framesToRead, outputBuffer, 0, outputFrameCount)
            }
            return framesToRead
        }

        private fun ensureSpace(buffer: ShortArray, frameCount: Int, additionalFrames: Int): ShortArray {
            val needed = frameCount + additionalFrames
            if (needed <= buffer.size) return buffer
            val newSize = max(needed, buffer.size + buffer.size / 2 + maxRequiredFrameCount)
            return buffer.copyOf(newSize)
        }

        private fun removeProcessedInputFrames(positionFrames: Int) {
            val remaining = inputFrameCount - positionFrames
            if (remaining > 0) {
                System.arraycopy(inputBuffer, positionFrames, inputBuffer, 0, remaining)
            }
            inputFrameCount = max(0, remaining)
        }

        private fun copyToOutput(samples: ShortArray, positionFrames: Int, frameCount: Int) {
            outputBuffer = ensureSpace(outputBuffer, outputFrameCount, frameCount)
            System.arraycopy(samples, positionFrames, outputBuffer, outputFrameCount, frameCount)
            outputFrameCount += frameCount
        }

        private fun copyInputToOutput(positionFrames: Int): Int {
            val frameCount = min(maxRequiredFrameCount, remainingInputToCopyFrameCount)
            copyToOutput(inputBuffer, positionFrames, frameCount)
            remainingInputToCopyFrameCount -= frameCount
            return frameCount
        }

        private fun downSampleInput(samples: ShortArray, position: Int, skip: Int) {
            val frameCount = maxRequiredFrameCount / skip
            for (i in 0 until frameCount) {
                var value = 0
                val base = position + i * skip
                for (j in 0 until skip) {
                    value += samples[base + j].toInt()
                }
                downSampleBuffer[i] = (value / skip).toShort()
            }
        }

        private fun findPitchPeriodInRange(samples: ShortArray, position: Int, minP: Int, maxP: Int): Int {
            var bestPeriod = 0
            var worstPeriod = 255
            var minD = 1L
            var maxD = 0L
            for (period in minP..maxP) {
                var diff = 0L
                for (i in 0 until period) {
                    diff += abs(samples[position + i].toInt() - samples[position + period + i].toInt())
                }
                if (diff * bestPeriod < minD * period) {
                    minD = diff
                    bestPeriod = period
                }
                if (diff * worstPeriod > maxD * period) {
                    maxD = diff
                    worstPeriod = period
                }
            }
            minDiff = if (bestPeriod > 0) (minD / bestPeriod).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
            maxDiff = if (worstPeriod > 0) (maxD / worstPeriod).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
            return bestPeriod.coerceAtLeast(minP)
        }

        private fun previousPeriodBetter(minD: Int, maxD: Int): Boolean {
            if (minD == 0 || prevPeriod == 0) return false
            if (maxD > minD * 3) return false
            if (minD * 2 <= prevMinDiff * 3) return false
            return true
        }

        private fun findPitchPeriod(samples: ShortArray, position: Int): Int {
            val skip = if (sampleRate > AMDF_FREQUENCY) sampleRate / AMDF_FREQUENCY else 1
            var period: Int
            if (skip == 1) {
                period = findPitchPeriodInRange(samples, position, minPeriod, maxPeriod)
            } else {
                downSampleInput(samples, position, skip)
                period = findPitchPeriodInRange(downSampleBuffer, 0, minPeriod / skip, maxPeriod / skip)
                var minP = period * skip - skip * 4
                var maxP = period * skip + skip * 4
                if (minP < minPeriod) minP = minPeriod
                if (maxP > maxPeriod) maxP = maxPeriod
                period = findPitchPeriodInRange(samples, position, minP, maxP)
            }
            val retPeriod = if (previousPeriodBetter(minDiff, maxDiff)) prevPeriod else period
            prevMinDiff = minDiff
            prevPeriod = period
            return retPeriod
        }

        private fun overlapAdd(
            frameCount: Int,
            out: ShortArray,
            outPosition: Int,
            rampDown: ShortArray,
            rampDownPosition: Int,
            rampUp: ShortArray,
            rampUpPosition: Int
        ) {
            for (i in 0 until frameCount) {
                val sample = (
                    rampDown[rampDownPosition + i].toInt() * (frameCount - i) +
                        rampUp[rampUpPosition + i].toInt() * i
                    ) / frameCount
                out[outPosition + i] = sample.coerceIn(-32768, 32767).toShort()
            }
        }

        private fun skipPitchPeriod(samples: ShortArray, position: Int, s: Float, period: Int): Int {
            val newFrameCount = if (s >= 2.0f) {
                (period / (s - 1.0f)).toInt()
            } else {
                remainingInputToCopyFrameCount = (period * (2.0f - s) / (s - 1.0f)).toInt()
                period
            }
            outputBuffer = ensureSpace(outputBuffer, outputFrameCount, newFrameCount)
            overlapAdd(
                frameCount = newFrameCount,
                out = outputBuffer,
                outPosition = outputFrameCount,
                rampDown = samples,
                rampDownPosition = position,
                rampUp = samples,
                rampUpPosition = position + period
            )
            outputFrameCount += newFrameCount
            return newFrameCount
        }

        private fun insertPitchPeriod(samples: ShortArray, position: Int, s: Float, period: Int): Int {
            val newFrameCount = if (s < 0.5f) {
                (period * s / (1.0f - s)).toInt()
            } else {
                remainingInputToCopyFrameCount = (period * (2.0f * s - 1.0f) / (1.0f - s)).toInt()
                period
            }
            outputBuffer = ensureSpace(outputBuffer, outputFrameCount, period + newFrameCount)
            System.arraycopy(samples, position, outputBuffer, outputFrameCount, period)
            overlapAdd(
                frameCount = newFrameCount,
                out = outputBuffer,
                outPosition = outputFrameCount + period,
                rampDown = samples,
                rampDownPosition = position + period,
                rampUp = samples,
                rampUpPosition = position
            )
            outputFrameCount += period + newFrameCount
            return newFrameCount
        }

        private fun changeSpeed(s: Float) {
            if (inputFrameCount < maxRequiredFrameCount) return
            val frameCount = inputFrameCount
            var positionFrames = 0
            do {
                positionFrames += if (remainingInputToCopyFrameCount > 0) {
                    copyInputToOutput(positionFrames)
                } else {
                    val period = findPitchPeriod(inputBuffer, positionFrames)
                    if (s > 1.0f) {
                        period + skipPitchPeriod(inputBuffer, positionFrames, s, period)
                    } else {
                        insertPitchPeriod(inputBuffer, positionFrames, s, period)
                    }
                }
            } while (positionFrames + maxRequiredFrameCount <= frameCount)
            removeProcessedInputFrames(positionFrames)
        }

        private fun moveNewSamplesToPitchBuffer(originalOutputFrameCount: Int) {
            val frameCount = outputFrameCount - originalOutputFrameCount
            if (frameCount <= 0) return
            pitchBuffer = ensureSpace(pitchBuffer, pitchFrameCount, frameCount)
            System.arraycopy(outputBuffer, originalOutputFrameCount, pitchBuffer, pitchFrameCount, frameCount)
            outputFrameCount = originalOutputFrameCount
            pitchFrameCount += frameCount
        }

        private fun removePitchFrames(frameCount: Int) {
            if (frameCount <= 0) return
            val remaining = pitchFrameCount - frameCount
            if (remaining > 0) {
                System.arraycopy(pitchBuffer, frameCount, pitchBuffer, 0, remaining)
            }
            pitchFrameCount = max(0, remaining)
        }

        private fun interpolate(input: ShortArray, position: Int, oldSampleRate: Int, newSampleRate: Int): Short {
            val left = input[position].toLong()
            val right = input[position + 1].toLong()
            val pos = newRatePosition.toLong() * oldSampleRate
            val leftPosition = oldRatePosition.toLong() * newSampleRate
            val rightPosition = (oldRatePosition + 1L) * newSampleRate
            val ratio = rightPosition - pos
            val width = (rightPosition - leftPosition).coerceAtLeast(1L)
            return ((ratio * left + (width - ratio) * right) / width).coerceIn(-32768L, 32767L).toShort()
        }

        private fun adjustRate(rate: Float, originalOutputFrameCount: Int) {
            if (outputFrameCount == originalOutputFrameCount) return
            var newSampleRate = (sampleRate / rate).toInt().coerceAtLeast(1)
            var oldSampleRate = sampleRate
            while (newSampleRate > 16384 || oldSampleRate > 16384) {
                newSampleRate /= 2
                oldSampleRate /= 2
            }
            moveNewSamplesToPitchBuffer(originalOutputFrameCount)
            var position = 0
            while (position < pitchFrameCount - 1) {
                while ((oldRatePosition + 1) * newSampleRate > newRatePosition * oldSampleRate) {
                    outputBuffer = ensureSpace(outputBuffer, outputFrameCount, 1)
                    outputBuffer[outputFrameCount] = interpolate(pitchBuffer, position, oldSampleRate, newSampleRate)
                    newRatePosition++
                    outputFrameCount++
                }
                oldRatePosition++
                if (oldRatePosition == oldSampleRate) {
                    oldRatePosition = 0
                    newRatePosition = 0
                }
                position++
            }
            removePitchFrames(pitchFrameCount - 1)
        }

        private fun processStreamInput() {
            val originalOutputFrameCount = outputFrameCount
            val s = speed / pitch
            val r = pitch
            if (s > 1.00001f || s < 0.99999f) {
                changeSpeed(s)
            } else {
                copyToOutput(inputBuffer, 0, inputFrameCount)
                inputFrameCount = 0
            }
            if (abs(r - 1.0f) >= 0.0001f) {
                adjustRate(r, originalOutputFrameCount)
            }
        }
    }
}
