package com.mhm.speaktowrite.models

import java.io.File

/**
 * Pure-JVM model topology detector supporting all sherpa-onnx 2.0.4 architectures
 * without brittle filename prefix or directory-name collisions.
 */
object ModelDetector {
    const val MANIFEST_FILE = ".stw_manifest"

    enum class Architecture {
        ONLINE_TRANSDUCER,
        ONLINE_PARAFORMER,
        ONLINE_ZIPFORMER2_CTC,
        ONLINE_NEMO_CTC,
        ONLINE_TONE_CTC,
        MOONSHINE_V1,
        MOONSHINE_V2,
        WHISPER,
        SENSE_VOICE,
        PARAFORMER,
        CANARY,
        COHERE_TRANSCRIBE,
        FIRE_RED_ASR,
        FIRE_RED_ASR_CTC,
        FUNASR_NANO,
        QWEN3_ASR,
        DOLPHIN,
        OMNILINGUAL_CTC,
        MEDASR_CTC,
        W2V_BERT_CTC,
        ZIPFORMER_CTC,
        WENET_CTC,
        TELESPEECH_CTC,
        NEMO_CTC,
        OFFLINE_NEMO_TRANSDUCER,
        OFFLINE_TRANSDUCER,
        KALDI
    }

    data class DetectedModel(
        val architecture: Architecture,
        val isOnline: Boolean,
        val supportsHotwords: Boolean,
        val preferXnnpack: Boolean,
        val totalModelBytes: Long,
        val tokens: String = "",
        val bpeVocab: String = "",
        val model: String = "",
        val encoder: String = "",
        val decoder: String = "",
        val joiner: String = "",
        val preprocessor: String = "",
        val uncachedDecoder: String = "",
        val cachedDecoder: String = "",
        val mergedDecoder: String = "",
        val convFrontend: String = "",
        val encoderAdaptor: String = "",
        val llm: String = "",
        val embedding: String = "",
        val tokenizer: String = "",
        val modelDir: String = ""
    )

    fun writeManifest(dir: File, architectureHint: String? = null, isOnline: Boolean? = null) {
        try {
            val sb = StringBuilder()
            if (!architectureHint.isNullOrBlank()) sb.append("architecture=").append(architectureHint).append('\n')
            if (isOnline != null) sb.append("is_online=").append(isOnline).append('\n')
            File(dir, MANIFEST_FILE).writeText(sb.toString())
        } catch (_: Exception) {
        }
    }

    fun detectAllCandidates(modelDir: File): List<DetectedModel> {
        if (!modelDir.exists() || !modelDir.isDirectory) return emptyList()

        // Some archives unpack into a nested single subfolder.
        val effectiveDir = resolveModelRoot(modelDir)
        val files = effectiveDir.listFiles()?.filter { it.isFile } ?: emptyList()
        val totalBytes = files.filter {
            it.name.endsWith(".onnx") || it.name.endsWith(".ort") ||
                it.name.endsWith(".weights") || it.name.endsWith(".mdl")
        }.sumOf { it.length() }

        val dirHint = (modelDir.name + "/" + effectiveDir.name).lowercase()
        val manifest = readManifest(effectiveDir).ifEmpty { readManifest(modelDir) }
        val manifestArch = manifest["architecture"]?.takeIf { it.isNotBlank() }
        val manifestOnline = manifest["is_online"]?.toBooleanStrictOrNull()

        val tokens = findExactOrContains(files, "tokens", listOf(".txt")) ?: ""
        val bpeVocab = findExactOrContains(files, "bpe", listOf(".model", ".vocab")) ?: ""

        // 1. Kaldi
        val finalMdl = files.firstOrNull { it.name == "final.mdl" }
        val fstFile = files.firstOrNull { it.name.endsWith(".fst") }
        if (finalMdl != null && fstFile != null) {
            return listOf(
                DetectedModel(
                    architecture = Architecture.KALDI,
                    isOnline = false,
                    supportsHotwords = false,
                    preferXnnpack = false,
                    totalModelBytes = totalBytes,
                    tokens = tokens,
                    modelDir = effectiveDir.absolutePath
                )
            )
        }

        // 2. Qwen3-ASR (conv_frontend + encoder + decoder + tokenizer)
        val convFrontend = findModelFile(files, listOf("conv_frontend", "conv-frontend"))
        val tokenizerDir = effectiveDir.listFiles()?.firstOrNull { it.isDirectory && it.name.contains("tokenizer", true) }
            ?: files.firstOrNull { it.name.contains("tokenizer") }
        if (convFrontend != null) {
            val enc = findModelFile(files, listOf("encoder")) ?: ""
            val dec = findModelFile(files, listOf("decoder")) ?: ""
            if (enc.isNotEmpty() && dec.isNotEmpty()) {
                return listOf(
                    DetectedModel(
                        architecture = Architecture.QWEN3_ASR,
                        isOnline = false,
                        supportsHotwords = false,
                        preferXnnpack = false,
                        totalModelBytes = totalBytes,
                        encoder = enc,
                        decoder = dec,
                        convFrontend = convFrontend,
                        tokenizer = tokenizerDir?.absolutePath ?: effectiveDir.absolutePath
                    )
                )
            }
        }

        // 3. FunASR-Nano (encoder_adaptor + llm + embedding + tokenizer)
        val encAdaptor = findModelFile(files, listOf("encoder_adaptor", "encoder-adaptor"))
        val llm = findModelFile(files, listOf("llm"))
        val embedding = findModelFile(files, listOf("embedding"))
        if (encAdaptor != null && llm != null && embedding != null) {
            return listOf(
                DetectedModel(
                    architecture = Architecture.FUNASR_NANO,
                    isOnline = false,
                    supportsHotwords = false,
                    preferXnnpack = false,
                    totalModelBytes = totalBytes,
                    encoderAdaptor = encAdaptor,
                    llm = llm,
                    embedding = embedding,
                    tokenizer = tokenizerDir?.absolutePath ?: effectiveDir.absolutePath
                )
            )
        }

        if (tokens.isEmpty()) return emptyList()

        // 4. Moonshine v1 (preprocess + encode + uncached_decode + cached_decode)
        val preprocess = findModelFile(files, listOf("preprocess"))
        val uncached = findModelFile(files, listOf("uncached_decode", "uncached-decode"))
        val cached = findModelFile(files, listOf("cached_decode", "cached-decode"))
        if (preprocess != null && uncached != null && cached != null) {
            val enc = findModelFile(files, listOf("encode")) ?: return emptyList()
            return listOf(
                DetectedModel(
                    architecture = Architecture.MOONSHINE_V1,
                    isOnline = false,
                    supportsHotwords = false,
                    preferXnnpack = true,
                    totalModelBytes = totalBytes,
                    tokens = tokens,
                    preprocessor = preprocess,
                    encoder = enc,
                    uncachedDecoder = uncached,
                    cachedDecoder = cached
                )
            )
        }

        // 5. Moonshine v2 (encoder + merged_decoder / decoder_model_merged)
        val mergedDecoder = findModelFile(files, listOf("merged_decoder", "decoder_model_merged", "merged-decoder"))
        if (mergedDecoder != null) {
            val enc = findModelFile(files, listOf("encoder")) ?: return emptyList()
            return listOf(
                DetectedModel(
                    architecture = Architecture.MOONSHINE_V2,
                    isOnline = false,
                    supportsHotwords = false,
                    preferXnnpack = true,
                    totalModelBytes = totalBytes,
                    tokens = tokens,
                    encoder = enc,
                    mergedDecoder = mergedDecoder
                )
            )
        }

        val encoder = findModelFile(files, listOf("encoder"))
        val decoder = findModelFile(files, listOf("decoder"))
        val joiner = findModelFile(files, listOf("joiner"))

        // 6. 3-file Transducers (encoder + decoder + joiner)
        if (encoder != null && decoder != null && joiner != null) {
            val isExplicitOnline = manifestOnline == true ||
                manifestArch == Architecture.ONLINE_TRANSDUCER.name ||
                dirHint.contains("streaming") ||
                dirHint.contains("online") ||
                encoder.contains("chunk", ignoreCase = true)

            val online = DetectedModel(
                architecture = Architecture.ONLINE_TRANSDUCER,
                isOnline = true,
                supportsHotwords = true,
                preferXnnpack = false,
                totalModelBytes = totalBytes,
                tokens = tokens,
                bpeVocab = bpeVocab,
                encoder = encoder,
                decoder = decoder,
                joiner = joiner
            )
            val nemoOffline = DetectedModel(
                architecture = Architecture.OFFLINE_NEMO_TRANSDUCER,
                isOnline = false,
                supportsHotwords = true,
                preferXnnpack = false,
                totalModelBytes = totalBytes,
                tokens = tokens,
                bpeVocab = bpeVocab,
                encoder = encoder,
                decoder = decoder,
                joiner = joiner
            )
            val genericOffline = nemoOffline.copy(architecture = Architecture.OFFLINE_TRANSDUCER)

            return when {
                isExplicitOnline -> listOf(online, nemoOffline, genericOffline)
                dirHint.contains("nemo") || dirHint.contains("parakeet") -> listOf(nemoOffline, genericOffline, online)
                else -> listOf(genericOffline, nemoOffline, online)
            }
        }

        // 7. 2-file Encoder + Decoder (Whisper, Canary, Cohere, FireRedASR, Online Paraformer)
        if (encoder != null && decoder != null) {
            val whisper = DetectedModel(
                architecture = Architecture.WHISPER,
                isOnline = false,
                supportsHotwords = false,
                preferXnnpack = false,
                totalModelBytes = totalBytes,
                tokens = tokens,
                encoder = encoder,
                decoder = decoder
            )
            val canary = whisper.copy(architecture = Architecture.CANARY)
            val cohere = whisper.copy(architecture = Architecture.COHERE_TRANSCRIBE)
            val fireRed = whisper.copy(architecture = Architecture.FIRE_RED_ASR)
            val onlineParaformer = DetectedModel(
                architecture = Architecture.ONLINE_PARAFORMER,
                isOnline = true,
                supportsHotwords = false,
                preferXnnpack = false,
                totalModelBytes = totalBytes,
                tokens = tokens,
                encoder = encoder,
                decoder = decoder
            )

            return when {
                manifestArch == Architecture.CANARY.name || dirHint.contains("canary") -> listOf(canary, whisper)
                manifestArch == Architecture.COHERE_TRANSCRIBE.name || dirHint.contains("cohere") -> listOf(cohere, whisper)
                manifestArch == Architecture.FIRE_RED_ASR.name || dirHint.contains("firered") -> listOf(fireRed, whisper)
                manifestOnline == true || dirHint.contains("streaming") || dirHint.contains("online") ->
                    listOf(onlineParaformer, whisper)
                else -> listOf(whisper, canary, cohere, fireRed, onlineParaformer)
            }
        }

        // 8. Single-file models (SenseVoice, Paraformer, Dolphin, Omnilingual, MedASR, CTCs)
        val singleModel = findModelFile(files, listOf("model"))
            ?: files.firstOrNull { it.name.endsWith(".onnx") || it.name.endsWith(".ort") }?.absolutePath
            ?: return emptyList()

        val singleCandidates = buildSingleModelCandidates(
            dirHint = dirHint,
            manifestArch = manifestArch,
            manifestOnline = manifestOnline,
            modelPath = singleModel,
            tokens = tokens,
            bpeVocab = bpeVocab,
            totalBytes = totalBytes
        )
        return singleCandidates
    }

    private fun buildSingleModelCandidates(
        dirHint: String,
        manifestArch: String?,
        manifestOnline: Boolean?,
        modelPath: String,
        tokens: String,
        bpeVocab: String,
        totalBytes: Long
    ): List<DetectedModel> {
        fun mk(arch: Architecture, online: Boolean = false) = DetectedModel(
            architecture = arch,
            isOnline = online,
            supportsHotwords = false,
            preferXnnpack = false,
            totalModelBytes = totalBytes,
            tokens = tokens,
            bpeVocab = bpeVocab,
            model = modelPath
        )

        val prioritized = when {
            manifestArch != null -> Architecture.entries.firstOrNull { it.name == manifestArch }
            dirHint.contains("sense-voice") || dirHint.contains("sensevoice") -> Architecture.SENSE_VOICE
            dirHint.contains("paraformer") -> Architecture.PARAFORMER
            dirHint.contains("dolphin") -> Architecture.DOLPHIN
            dirHint.contains("omnilingual") -> Architecture.OMNILINGUAL_CTC
            dirHint.contains("medasr") -> Architecture.MEDASR_CTC
            dirHint.contains("firered") -> Architecture.FIRE_RED_ASR_CTC
            dirHint.contains("w2v") -> Architecture.W2V_BERT_CTC
            dirHint.contains("wenet") -> Architecture.WENET_CTC
            dirHint.contains("telespeech") -> Architecture.TELESPEECH_CTC
            dirHint.contains("t-one") || dirHint.contains("tone") -> Architecture.ONLINE_TONE_CTC
            (manifestOnline == true || dirHint.contains("streaming") || dirHint.contains("online")) &&
                (dirHint.contains("nemo") || dirHint.contains("parakeet")) -> Architecture.ONLINE_NEMO_CTC
            manifestOnline == true || dirHint.contains("streaming") || dirHint.contains("online") ->
                Architecture.ONLINE_ZIPFORMER2_CTC
            dirHint.contains("zipformer") -> Architecture.ZIPFORMER_CTC
            dirHint.contains("nemo") || dirHint.contains("parakeet") -> Architecture.NEMO_CTC
            else -> null
        }

        val fallbackOrder = listOf(
            Architecture.NEMO_CTC,
            Architecture.SENSE_VOICE,
            Architecture.PARAFORMER,
            Architecture.ZIPFORMER_CTC,
            Architecture.DOLPHIN,
            Architecture.OMNILINGUAL_CTC,
            Architecture.MEDASR_CTC,
            Architecture.FIRE_RED_ASR_CTC,
            Architecture.WENET_CTC,
            Architecture.W2V_BERT_CTC,
            Architecture.TELESPEECH_CTC,
            Architecture.ONLINE_ZIPFORMER2_CTC,
            Architecture.ONLINE_NEMO_CTC,
            Architecture.ONLINE_TONE_CTC
        )

        val ordered = if (prioritized != null) {
            listOf(prioritized) + fallbackOrder.filter { it != prioritized }
        } else {
            fallbackOrder
        }

        return ordered.map { arch ->
            val isOnline = arch == Architecture.ONLINE_ZIPFORMER2_CTC ||
                arch == Architecture.ONLINE_NEMO_CTC ||
                arch == Architecture.ONLINE_TONE_CTC
            mk(arch, isOnline)
        }
    }

    fun resolveModelRoot(dir: File): File {
        val directHasModel = dir.listFiles()?.any {
            it.isFile && (it.name.endsWith(".onnx") || it.name.endsWith(".ort") || it.name == "final.mdl")
        } == true
        if (directHasModel) return dir

        val subDirs = dir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        if (subDirs.size == 1) {
            return resolveModelRoot(subDirs.first())
        }
        return dir
    }

    private fun readManifest(dir: File): Map<String, String> {
        val f = File(dir, MANIFEST_FILE)
        if (!f.exists()) return emptyMap()
        return try {
            f.readLines().mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null
                else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    internal fun findModelFile(files: List<File>, tokens: List<String>): String? {
        val modelFiles = files.filter { it.name.endsWith(".onnx") || it.name.endsWith(".ort") }
        for (token in tokens) {
            val matches = modelFiles.filter { it.name.contains(token, ignoreCase = true) }
            if (matches.isEmpty()) continue
            // Prefer quantized/int8/ort variants when multiple exist.
            matches.firstOrNull { it.name.endsWith(".ort") }?.let { return it.absolutePath }
            matches.firstOrNull { it.name.contains("int8", ignoreCase = true) }?.let { return it.absolutePath }
            matches.firstOrNull { it.name.contains("quantized", ignoreCase = true) }?.let { return it.absolutePath }
            return matches.first().absolutePath
        }
        return null
    }

    private fun findExactOrContains(files: List<File>, token: String, exts: List<String>): String? {
        val candidates = files.filter { f -> exts.any { f.name.endsWith(it, ignoreCase = true) } }
        return candidates.firstOrNull { it.name.equals("$token${exts.first()}", ignoreCase = true) }?.absolutePath
            ?: candidates.firstOrNull { it.name.contains(token, ignoreCase = true) }?.absolutePath
    }
}
