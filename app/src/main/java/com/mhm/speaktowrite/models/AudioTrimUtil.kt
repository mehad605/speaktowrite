package com.mhm.speaktowrite.models

import kotlin.math.abs

/**
 * Zero-allocation-overhead leading/trailing silence trimmer for offline ASR.
 * Keeps a small padding margin so clipped plosives/breaths at word boundaries remain intact.
 */
object AudioTrimUtil {
    private const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
    private const val SILENCE_THRESHOLD = 0.008f
    private const val PAD_FRAMES = 8 // 160 ms padding on each side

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
}
