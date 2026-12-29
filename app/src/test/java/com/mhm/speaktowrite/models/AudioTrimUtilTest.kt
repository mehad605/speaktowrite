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
}
