package com.mhm.speaktowrite.models

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.*
import com.mhm.speaktowrite.ServiceLogger
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class LocalTranscriber private constructor(
    private val offlineRecognizer: OfflineRecognizer? = null,
    private val onlineRecognizer: OnlineRecognizer? = null,
    val detected: ModelDetector.DetectedModel
) {
    val isStreaming: Boolean get() = onlineRecognizer != null
    val supportsHotwords: Boolean get() = detected.supportsHotwords

    /**
     * Live streaming session for OnlineRecognizer models.
     * Audio chunks are fed and decoded incrementally while speaking so end-of-speech
     * finalization takes only milliseconds.
     */
    inner class StreamingSession internal constructor(
        private val recognizer: OnlineRecognizer,
        private val stream: OnlineStream
    ) {
        fun acceptSamples(samples: FloatArray, sampleRate: Int = 16000) {
            if (samples.isEmpty()) return
            stream.acceptWaveform(samples, sampleRate)
            while (recognizer.isReady(stream)) {
                recognizer.decode(stream)
            }
        }

        fun finish(): String {
            return try {
                // Append 0.3s tail silence padding so final phoneme flushes cleanly.
                stream.acceptWaveform(FloatArray(4800), 16000)
                stream.inputFinished()
                while (recognizer.isReady(stream)) {
                    recognizer.decode(stream)
                }
                recognizer.getResult(stream).text.trim()
            } finally {
                stream.release()
            }
        }

        fun cancel() {
            try {
                stream.release()
            } catch (_: Exception) {
            }
        }
    }

    fun createStreamingSession(): StreamingSession? {
        val rec = onlineRecognizer ?: return null
        return StreamingSession(rec, rec.createStream())
    }

    fun transcribe(samples: FloatArray, sampleRate: Int = 16000): String {
        if (samples.isEmpty()) return ""
        return if (offlineRecognizer != null) {
            val trimmed = AudioTrimUtil.trimSilence(samples)
            transcribeTrimmed(trimmed, sampleRate)
        } else {
            transcribeTrimmed(samples, sampleRate)
        }
    }

    /**
     * Transcribes pre-trimmed audio samples without re-scanning or re-copying the waveform.
     */
    fun transcribeTrimmed(trimmedSamples: FloatArray, sampleRate: Int = 16000): String {
        if (trimmedSamples.isEmpty()) return ""
        return if (offlineRecognizer != null) {
            val stream = offlineRecognizer.createStream()
            try {
                stream.acceptWaveform(trimmedSamples, sampleRate)
                offlineRecognizer.decode(stream)
                offlineRecognizer.getResult(stream).text.trim()
            } finally {
                stream.release()
            }
        } else if (onlineRecognizer != null) {
            val session = createStreamingSession() ?: return ""
            session.acceptSamples(trimmedSamples, sampleRate)
            session.finish()
        } else {
            ""
        }
    }

    private val released = AtomicBoolean(false)

    fun release() {
        if (!released.compareAndSet(false, true)) return
        try {
            offlineRecognizer?.release()
            onlineRecognizer?.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    companion object {
        private const val TAG = "LocalTranscriber"

        fun supportsHotwords(ctx: Context, modelName: String): Boolean {
            val modelDir = File(ctx.filesDir, "models/$modelName")
            val candidates = ModelDetector.detectAllCandidates(modelDir)
            return candidates.firstOrNull()?.supportsHotwords == true
        }

        fun create(ctx: Context, modelName: String): LocalTranscriber? {
            val modelDir = File(ctx.filesDir, "models/$modelName")
            if (!modelDir.exists()) {
                Log.e(TAG, "Model dir not found: $modelDir")
                return null
            }

            val candidates = ModelDetector.detectAllCandidates(modelDir)
            if (candidates.isEmpty()) {
                Log.e(TAG, "Could not detect any compatible ASR model in $modelDir")
                return null
            }

            val profile = DevicePerformanceProfile.inspect(ctx)
            val settings = SettingsManager(ctx)
            val language = settings.asrLanguage.ifBlank { "en" }

            val hotwordsFile = File(ctx.filesDir, "hotwords.txt")
            val hasHotwords = hotwordsFile.exists() && hotwordsFile.length() > 0

            for (candidate in candidates) {
                val primaryProvider = DevicePerformanceProfile.buildProviderString(
                    context = ctx,
                    totalModelBytes = candidate.totalModelBytes,
                    preferXnnpack = candidate.preferXnnpack,
                    threads = profile.optimalThreads
                )
                val providersToTry = if (primaryProvider.startsWith("xnnpack")) {
                    listOf(
                        primaryProvider,
                        DevicePerformanceProfile.buildProviderString(
                            context = ctx,
                            totalModelBytes = candidate.totalModelBytes,
                            preferXnnpack = false,
                            threads = profile.optimalThreads
                        )
                    )
                } else {
                    listOf(primaryProvider)
                }
                val hotwordsPath = if (hasHotwords && candidate.supportsHotwords) {
                    hotwordsFile.absolutePath
                } else {
                    null
                }

                for (provider in providersToTry) {
                    try {
                        if (candidate.isOnline) {
                            val onlineCfg = buildOnlineConfig(candidate, profile.optimalThreads, provider, hotwordsPath)
                            val recognizer = OnlineRecognizer(assetManager = null, config = onlineCfg)
                            ServiceLogger.i(
                                TAG,
                                "Loaded online ${candidate.architecture} ($modelName) threads=${profile.optimalThreads} provider=$provider"
                            )
                            return LocalTranscriber(onlineRecognizer = recognizer, detected = candidate)
                        } else {
                            val offlineCfg = buildOfflineConfig(
                                c = candidate,
                                threads = profile.optimalThreads,
                                provider = provider,
                                hotwordsPath = hotwordsPath,
                                language = language
                            )
                            val recognizer = OfflineRecognizer(assetManager = null, config = offlineCfg)
                            ServiceLogger.i(
                                TAG,
                                "Loaded offline ${candidate.architecture} ($modelName) threads=${profile.optimalThreads} provider=$provider"
                            )
                            return LocalTranscriber(offlineRecognizer = recognizer, detected = candidate)
                        }
                    } catch (t: Throwable) {
                        ServiceLogger.w(
                            TAG,
                            "Candidate ${candidate.architecture} (provider=$provider) failed for $modelName: ${t.message}"
                        )
                    }
                }
            }

            Log.e(TAG, "All ${candidates.size} detection candidates failed for $modelName")
            return null
        }

        private fun buildOnlineConfig(
            c: ModelDetector.DetectedModel,
            threads: Int,
            provider: String,
            hotwordsPath: String?
        ): OnlineRecognizerConfig {
            val useHotwords = hotwordsPath != null && c.supportsHotwords
            val modelCfg = when (c.architecture) {
                ModelDetector.Architecture.ONLINE_TRANSDUCER -> OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder,
                        joiner = c.joiner
                    ),
                    tokens = c.tokens,
                    bpeVocab = c.bpeVocab,
                    numThreads = threads,
                    provider = provider,
                    modelType = ""
                )
                ModelDetector.Architecture.ONLINE_PARAFORMER -> OnlineModelConfig(
                    paraformer = OnlineParaformerModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "paraformer"
                )
                ModelDetector.Architecture.ONLINE_ZIPFORMER2_CTC -> OnlineModelConfig(
                    zipformer2Ctc = OnlineZipformer2CtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.ONLINE_NEMO_CTC -> OnlineModelConfig(
                    neMoCtc = OnlineNeMoCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.ONLINE_TONE_CTC -> OnlineModelConfig(
                    toneCtc = OnlineToneCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                else -> throw IllegalArgumentException("Not an online architecture: ${c.architecture}")
            }

            return OnlineRecognizerConfig(
                modelConfig = modelCfg,
                decodingMethod = if (useHotwords) "modified_beam_search" else "greedy_search",
                hotwordsFile = hotwordsPath ?: "",
                hotwordsScore = if (useHotwords) 1.5f else 0.0f
            )
        }

        private fun buildOfflineConfig(
            c: ModelDetector.DetectedModel,
            threads: Int,
            provider: String,
            hotwordsPath: String?,
            language: String
        ): OfflineRecognizerConfig {
            val useHotwords = hotwordsPath != null && c.supportsHotwords
            val modelCfg = when (c.architecture) {
                ModelDetector.Architecture.MOONSHINE_V1 -> OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        preprocessor = c.preprocessor,
                        encoder = c.encoder,
                        uncachedDecoder = c.uncachedDecoder,
                        cachedDecoder = c.cachedDecoder
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.MOONSHINE_V2 -> OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        encoder = c.encoder,
                        mergedDecoder = c.mergedDecoder
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.WHISPER -> OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder,
                        language = language
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "whisper"
                )
                ModelDetector.Architecture.SENSE_VOICE -> OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = c.model,
                        language = if (language == "auto") "" else language,
                        useInverseTextNormalization = true
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.PARAFORMER -> OfflineModelConfig(
                    paraformer = OfflineParaformerModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "paraformer"
                )
                ModelDetector.Architecture.CANARY -> OfflineModelConfig(
                    canary = OfflineCanaryModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder,
                        srcLang = language,
                        tgtLang = language,
                        usePnc = true
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.COHERE_TRANSCRIBE -> OfflineModelConfig(
                    cohereTranscribe = OfflineCohereTranscribeModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder,
                        language = language,
                        usePunct = true,
                        useItn = true
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.FIRE_RED_ASR -> OfflineModelConfig(
                    fireRedAsr = OfflineFireRedAsrModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder
                    ),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "fire_red_asr"
                )
                ModelDetector.Architecture.FIRE_RED_ASR_CTC -> OfflineModelConfig(
                    fireRedAsrCtc = OfflineFireRedAsrCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.FUNASR_NANO -> OfflineModelConfig(
                    funasrNano = OfflineFunAsrNanoModelConfig(
                        encoderAdaptor = c.encoderAdaptor,
                        llm = c.llm,
                        embedding = c.embedding,
                        tokenizer = c.tokenizer,
                        language = language,
                        itn = true
                    ),
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.QWEN3_ASR -> OfflineModelConfig(
                    qwen3Asr = OfflineQwen3AsrModelConfig(
                        convFrontend = c.convFrontend,
                        encoder = c.encoder,
                        decoder = c.decoder,
                        tokenizer = c.tokenizer
                    ),
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.DOLPHIN -> OfflineModelConfig(
                    dolphin = OfflineDolphinModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.OMNILINGUAL_CTC -> OfflineModelConfig(
                    omnilingual = OfflineOmnilingualAsrCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.MEDASR_CTC -> OfflineModelConfig(
                    medasr = OfflineMedAsrCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.W2V_BERT_CTC -> OfflineModelConfig(
                    w2vBertCtc = OfflineW2vBertCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                ModelDetector.Architecture.ZIPFORMER_CTC -> OfflineModelConfig(
                    zipformerCtc = OfflineZipformerCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "zipformer2_ctc"
                )
                ModelDetector.Architecture.WENET_CTC -> OfflineModelConfig(
                    wenetCtc = OfflineWenetCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "wenet_ctc"
                )
                ModelDetector.Architecture.TELESPEECH_CTC -> OfflineModelConfig(
                    teleSpeech = c.model,
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "telespeech_ctc"
                )
                ModelDetector.Architecture.NEMO_CTC -> OfflineModelConfig(
                    nemo = OfflineNemoEncDecCtcModelConfig(model = c.model),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider,
                    modelType = "nemo_ctc"
                )
                ModelDetector.Architecture.OFFLINE_NEMO_TRANSDUCER -> OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder,
                        joiner = c.joiner
                    ),
                    tokens = c.tokens,
                    bpeVocab = c.bpeVocab,
                    numThreads = threads,
                    provider = provider,
                    modelType = "nemo_transducer"
                )
                ModelDetector.Architecture.OFFLINE_TRANSDUCER -> OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = c.encoder,
                        decoder = c.decoder,
                        joiner = c.joiner
                    ),
                    tokens = c.tokens,
                    bpeVocab = c.bpeVocab,
                    numThreads = threads,
                    provider = provider,
                    modelType = "transducer"
                )
                ModelDetector.Architecture.KALDI -> OfflineModelConfig(
                    kaldi = KaldiModelConfig(modelDir = c.modelDir),
                    tokens = c.tokens,
                    numThreads = threads,
                    provider = provider
                )
                else -> throw IllegalArgumentException("Not an offline architecture: ${c.architecture}")
            }

            return OfflineRecognizerConfig(
                modelConfig = modelCfg,
                decodingMethod = if (useHotwords) "modified_beam_search" else "greedy_search",
                hotwordsFile = hotwordsPath ?: "",
                hotwordsScore = if (useHotwords) 1.5f else 0.0f
            )
        }
    }
}
