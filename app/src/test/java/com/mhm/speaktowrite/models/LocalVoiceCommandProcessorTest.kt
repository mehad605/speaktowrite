package com.mhm.speaktowrite.models

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalVoiceCommandProcessorTest {

    @Test
    fun replacesCommandsAndDeduplicatesPunctuation() {
        val input = "hello comma how are you question mark period new line test"
        val out = LocalVoiceCommandProcessor.process(input)
        assertEquals("hello, how are you? \n test", out)
    }

    @Test
    fun appliesCustomWordFallbackWhenEnabled() {
        val words = listOf(CustomWord("1", "GitHub"), CustomWord("2", "Qwen3"))
        val out = LocalVoiceCommandProcessor.process(
            input = "push github code for qwen3",
            customWords = words,
            applyCustomWordFallback = true
        )
        assertEquals("push GitHub code for Qwen3", out)
    }
}
