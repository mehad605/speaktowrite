package com.mhm.speaktowrite.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTrimUtilTest {

    @Test
    fun pureSilenceReturnsEmptyArray() {
        val silent = FloatArray(16000) { 0.0001f }
        val trimmed = AudioTrimUtil.trimSilence(silent)
        assertEquals(0, trimmed.size)
    }

    @Test
    fun trimsLeadingAndTrailingSilenceWithPadding() {
        val samples = FloatArray(16000 * 3) { 0f }
        // Speech burst in middle [1.0s .. 1.5s]
        for (i in 16000 until 24000) {
            samples[i] = 0.4f
        }
        val trimmed = AudioTrimUtil.trimSilence(samples)
        assertTrue(trimmed.isNotEmpty())
        assertTrue(trimmed.size < samples.size)
        // Must contain the speech burst
        assertTrue(trimmed.any { it > 0.3f })
    }

    @Test
    fun preservesSoftSpeechWithoutAgcBoost() {
        val samples = FloatArray(16000 * 2) { 0f }
        // Soft speech burst (~0.004 amplitude, e.g. VOICE_RECOGNITION without hardware AGC)
        for (i in 12000 until 18000) {
            samples[i] = 0.004f
        }
        val trimmed = AudioTrimUtil.trimSilence(samples)
        assertTrue(trimmed.isNotEmpty())
        assertTrue(trimmed.any { it >= 0.004f })
    }

    @Test
    fun chunkedTrimMatchesFloatTrimAndClearsChunks() {
        val chunks = mutableListOf<ShortArray>()
        val total = 16000 * 3
        val flat = ShortArray(total)
        for (i in 16000 until 24000) {
            flat[i] = 10000 // ~0.305 amplitude
        }
        var off = 0
        while (off < total) {
            val len = minOf(1280, total - off)
            chunks.add(flat.copyOfRange(off, off + len))
            off += len
        }
        val trimmed = AudioTrimUtil.trimSilenceChunks(chunks, total)
        assertTrue(chunks.isEmpty())
        assertTrue(trimmed.isNotEmpty())
        assertTrue(trimmed.size < total)
        assertTrue(trimmed.any { it > 0.25f })
    }

    @Test
    fun chunkedPureSilenceReturnsEmpty() {
        val chunks = mutableListOf(ShortArray(16000) { 2 }, ShortArray(16000) { -2 })
        val trimmed = AudioTrimUtil.trimSilenceChunks(chunks, 32000)
        assertTrue(chunks.isEmpty())
        assertEquals(0, trimmed.size)
    }
}
