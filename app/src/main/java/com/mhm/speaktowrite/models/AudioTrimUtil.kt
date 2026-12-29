package com.mhm.speaktowrite.models

import kotlin.math.abs

/**
 * Zero-allocation-overhead leading/trailing silence trimmer for offline ASR.
 * Keeps a small padding margin so clipped plosives/breaths at word boundaries remain intact.
 */
object AudioTrimUtil {
    private const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
    private const val SILENCE_THRESHOLD = 0.0025f
    private const val SHORT_THRESHOLD = 82 // ~0.0025 * 32768
    private const val INV_SHORT_MAX = 1.0f / 32768.0f
    private const val PAD_FRAMES = 12 // 240 ms padding on each side

    fun trimSilence(samples: FloatArray): FloatArray {
        if (samples.size <= FRAME_SAMPLES * (PAD_FRAMES * 2 + 2)) {
            return samples
        }

        val numFrames = samples.size / FRAME_SAMPLES
        var firstSpeech = -1
        var lastSpeech = -1

        for (f in 0 until numFrames) {
            val start = f * FRAME_SAMPLES
            var peak = 0f
            for (i in start until start + FRAME_SAMPLES) {
                val v = abs(samples[i])
                if (v > peak) peak = v
            }
            if (peak >= SILENCE_THRESHOLD) {
                if (firstSpeech == -1) firstSpeech = f
                lastSpeech = f
            }
        }

        if (firstSpeech == -1) {
            // Entire recording is digital/ambient silence -> skip heavy inference.
            return FloatArray(0)
        }

        val startSample = ((firstSpeech - PAD_FRAMES).coerceAtLeast(0)) * FRAME_SAMPLES
        val endSample = ((lastSpeech + PAD_FRAMES + 1) * FRAME_SAMPLES).coerceAtMost(samples.size)

        if (startSample == 0 && endSample == samples.size) return samples
        return samples.copyOfRange(startSample, endSample)
    }

    /**
     * Scans recorded PCM-16 chunks directly in integer math and converts ONLY the
     * non-silent sample range into a single FloatArray, avoiding duplicate full-buffer
     * float allocations on low-RAM phones.
     */
    fun trimSilenceChunks(chunks: MutableList<ShortArray>, totalSamples: Int): FloatArray {
        if (totalSamples <= 0 || chunks.isEmpty()) return FloatArray(0)

        var startSample = 0
        var endSample = totalSamples

        if (totalSamples > FRAME_SAMPLES * (PAD_FRAMES * 2 + 2)) {
            var firstSpeech = -1
            var lastSpeech = -1
            var frameIndex = 0
            var inFrameCount = 0
            var framePeak = 0

            for (chunkIdx in 0 until chunks.size) {
                val chunk = chunks[chunkIdx]
                for (i in chunk.indices) {
                    val v = abs(chunk[i].toInt())
                    if (v > framePeak) framePeak = v
                    inFrameCount++
                    if (inFrameCount == FRAME_SAMPLES) {
                        if (framePeak >= SHORT_THRESHOLD) {
                            if (firstSpeech == -1) firstSpeech = frameIndex
                            lastSpeech = frameIndex
                        }
                        frameIndex++
                        inFrameCount = 0
                        framePeak = 0
                    }
                }
            }

            if (firstSpeech == -1) {
                chunks.clear()
                return FloatArray(0)
            }

            startSample = ((firstSpeech - PAD_FRAMES).coerceAtLeast(0)) * FRAME_SAMPLES
            endSample = ((lastSpeech + PAD_FRAMES + 1) * FRAME_SAMPLES).coerceAtMost(totalSamples)
        }

        val outLen = (endSample - startSample).coerceAtLeast(0)
        if (outLen == 0) {
            chunks.clear()
            return FloatArray(0)
        }

        val out = FloatArray(outLen)
        var globalPos = 0
        var outIdx = 0
        for (chunkIdx in 0 until chunks.size) {
            val chunk = chunks[chunkIdx]
            val chunkStart = globalPos
            val chunkEnd = globalPos + chunk.size
            if (chunkEnd > startSample && chunkStart < endSample) {
                val from = (startSample - chunkStart).coerceAtLeast(0)
                val to = (endSample - chunkStart).coerceAtMost(chunk.size)
                for (i in from until to) {
                    out[outIdx++] = chunk[i].toFloat() * INV_SHORT_MAX
                }
            }
            globalPos = chunkEnd
            if (globalPos >= endSample) break
        }
        chunks.clear()
        return out
    }
}
