package com.mhm.speaktowrite.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelDetectorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun createFiles(dirName: String, vararg names: String): File {
        val dir = tmp.newFolder(dirName)
        names.forEach { File(dir, it).writeBytes(byteArrayOf(1, 2, 3)) }
        return dir
    }

    @Test
    fun detectsMoonshineV2Ort() {
        val dir = createFiles(
            "sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27",
            "encoder_model.ort", "decoder_model_merged.ort", "tokens.txt"
        )
        val c = ModelDetector.detectAllCandidates(dir)
        assertTrue(c.isNotEmpty())
        assertEquals(ModelDetector.Architecture.MOONSHINE_V2, c.first().architecture)
        assertFalse(c.first().isOnline)
        assertTrue(c.first().preferXnnpack)
    }

    @Test
    fun detectsMoonshineV1() {
        val dir = createFiles(
            "sherpa-onnx-moonshine-tiny-en-int8",
            "preprocess.onnx", "encode.int8.onnx", "uncached_decode.int8.onnx", "cached_decode.int8.onnx", "tokens.txt"
        )
        val c = ModelDetector.detectAllCandidates(dir)
        assertEquals(ModelDetector.Architecture.MOONSHINE_V1, c.first().architecture)
    }

    @Test
    fun detectsPrefixedWhisperEncoderAndDecoder() {
        val dir = createFiles(
            "sherpa-onnx-whisper-base.en",
            "base.en-encoder.int8.onnx", "base.en-decoder.int8.onnx", "base.en-tokens.txt"
        )
        val c = ModelDetector.detectAllCandidates(dir)
        assertEquals(ModelDetector.Architecture.WHISPER, c.first().architecture)
        assertTrue(c.first().encoder.endsWith("base.en-encoder.int8.onnx"))
        assertTrue(c.first().decoder.endsWith("base.en-decoder.int8.onnx"))
    }

    @Test
    fun senseVoiceDoesNotCollideWithNemoCtc() {
        val dir = createFiles(
            "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09",
            "model.int8.onnx", "tokens.txt"
        )
        val c = ModelDetector.detectAllCandidates(dir)
        assertEquals(ModelDetector.Architecture.SENSE_VOICE, c.first().architecture)
    }

    @Test
    fun paraformerDoesNotCollideWithNemoCtc() {
        val dir = createFiles(
            "sherpa-onnx-paraformer-zh-2024",
            "model.int8.onnx", "tokens.txt"
        )
        val c = ModelDetector.detectAllCandidates(dir)
        assertEquals(ModelDetector.Architecture.PARAFORMER, c.first().architecture)
    }

    @Test
    fun detectsOnlineTransducerFromManifestEvenWhenFolderRenamed() {
        val dir = createFiles(
            "my_custom_renamed_folder",
            "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt"
        )
        ModelDetector.writeManifest(dir, ModelDetector.Architecture.ONLINE_TRANSDUCER.name, isOnline = true)
        val c = ModelDetector.detectAllCandidates(dir)
        assertEquals(ModelDetector.Architecture.ONLINE_TRANSDUCER, c.first().architecture)
        assertTrue(c.first().isOnline)
        assertTrue(c.first().supportsHotwords)
    }

    @Test
    fun detectsParakeetOfflineTransducerVsGenericTransducer() {
        val nemoDir = createFiles(
            "sherpa-onnx-nemo-parakeet-tdt-0.6b-redux-int4",
            "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"
        )
        assertEquals(ModelDetector.Architecture.OFFLINE_NEMO_TRANSDUCER, ModelDetector.detectAllCandidates(nemoDir).first().architecture)

        val zipDir = createFiles(
            "icefall-zipformer-en",
            "encoder.int8.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt"
        )
        assertEquals(ModelDetector.Architecture.OFFLINE_TRANSDUCER, ModelDetector.detectAllCandidates(zipDir).first().architecture)
    }

    @Test
    fun detectsQwen3FunAsrCanaryDolphinOmnilingualMedAsr() {
        val qwen = createFiles("qwen3-asr", "conv_frontend.onnx", "encoder.onnx", "decoder.onnx", "tokenizer.json")
        assertEquals(ModelDetector.Architecture.QWEN3_ASR, ModelDetector.detectAllCandidates(qwen).first().architecture)

        val funasr = createFiles("funasr-nano", "encoder_adaptor.onnx", "llm.int8.onnx", "embedding.onnx", "tokenizer.json")
        assertEquals(ModelDetector.Architecture.FUNASR_NANO, ModelDetector.detectAllCandidates(funasr).first().architecture)

        val canary = createFiles("canary-180m", "encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt")
        assertEquals(ModelDetector.Architecture.CANARY, ModelDetector.detectAllCandidates(canary).first().architecture)

        val dolphin = createFiles("dolphin-base", "model.int8.onnx", "tokens.txt")
        assertEquals(ModelDetector.Architecture.DOLPHIN, ModelDetector.detectAllCandidates(dolphin).first().architecture)

        val omni = createFiles("omnilingual-asr-300m", "model.int8.onnx", "tokens.txt")
        assertEquals(ModelDetector.Architecture.OMNILINGUAL_CTC, ModelDetector.detectAllCandidates(omni).first().architecture)

        val med = createFiles("medasr-ctc-en", "model.int8.onnx", "tokens.txt")
        assertEquals(ModelDetector.Architecture.MEDASR_CTC, ModelDetector.detectAllCandidates(med).first().architecture)
    }
}
