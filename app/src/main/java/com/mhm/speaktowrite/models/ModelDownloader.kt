package com.mhm.speaktowrite.models

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.*
import java.util.concurrent.TimeUnit

data class Model(
    val name: String,
    val archive: String,
    val sizeMb: Int,
    val architectureHint: String? = null,
    val isOnline: Boolean = false,
    val lowRamSafe: Boolean = true,
    val subtitle: String? = null
)

val MODEL_CATALOG = listOf(
    Model(
        name = "Moonshine v2 Tiny",
        archive = "sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27",
        sizeMb = 29,
        architectureHint = ModelDetector.Architecture.MOONSHINE_V2.name,
        isOnline = false,
        lowRamSafe = true,
        subtitle = "29 MB · Ultra-fast EN · Best for low RAM"
    ),
    Model(
        name = "Zipformer Kroko EN",
        archive = "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06",
        sizeMb = 55,
        architectureHint = ModelDetector.Architecture.ONLINE_TRANSDUCER.name,
        isOnline = true,
        lowRamSafe = true,
        subtitle = "55 MB · Live Streaming EN · Hotwords"
    ),
    Model(
        name = "Zipformer Bangla",
        archive = "sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09",
        sizeMb = 83,
        architectureHint = ModelDetector.Architecture.ONLINE_TRANSDUCER.name,
        isOnline = true,
        lowRamSafe = true,
        subtitle = "83 MB · Live Streaming BN · Hotwords"
    ),
    Model(
        name = "Dolphin Base (40 Langs)",
        archive = "sherpa-onnx-dolphin-base-ctc-multi-lang-int8-2025-04-02",
        sizeMb = 77,
        architectureHint = ModelDetector.Architecture.DOLPHIN.name,
        isOnline = false,
        lowRamSafe = true,
        subtitle = "77 MB · Multilingual"
    ),
    Model(
        name = "Parakeet 110M",
        archive = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8",
        sizeMb = 100,
        architectureHint = ModelDetector.Architecture.NEMO_CTC.name,
        isOnline = false,
        lowRamSafe = true,
        subtitle = "100 MB · High accuracy EN"
    ),
    Model(
        name = "SenseVoice Int8",
        archive = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09",
        sizeMb = 158,
        architectureHint = ModelDetector.Architecture.SENSE_VOICE.name,
        isOnline = false,
        lowRamSafe = true,
        subtitle = "158 MB · EN/ZH/JA/KO/YUE + ITN"
    ),
    Model(
        name = "Canary 180M Flash",
        archive = "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8",
        sizeMb = 147,
        architectureHint = ModelDetector.Architecture.CANARY.name,
        isOnline = false,
        lowRamSafe = true,
        subtitle = "147 MB · EN/ES/DE/FR"
    ),
    Model(
        name = "Parakeet 0.6B Int4",
        archive = "sherpa-onnx-nemo-parakeet-tdt-0.6b-redux-int4",
        sizeMb = 174,
        architectureHint = ModelDetector.Architecture.OFFLINE_NEMO_TRANSDUCER.name,
        isOnline = false,
        lowRamSafe = false,
        subtitle = "174 MB · Best EN accuracy (6 GB+ RAM recommended)"
    ),
    Model(
        name = "Whisper Base EN",
        archive = "sherpa-onnx-whisper-base.en",
        sizeMb = 199,
        architectureHint = ModelDetector.Architecture.WHISPER.name,
        isOnline = false,
        lowRamSafe = false,
        subtitle = "199 MB · EN (6 GB+ RAM recommended)"
    )
)

sealed class DownloadState {
    object Idle : DownloadState()
    data class Downloading(val progress: Float, val speedKbps: Int) : DownloadState()
    data class Paused(val progress: Float) : DownloadState()
    data class Extracting(val progress: Float) : DownloadState()
    object Done : DownloadState()
    data class Error(val message: String) : DownloadState()
}

class ModelDownloader(private val context: Context, val model: Model) {
    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state

    private var downloadJob: Job? = null
    @Volatile private var isPaused = false

    companion object {
        private const val BASE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        fun modelDir(ctx: Context, model: Model) = File(ctx.filesDir, "models/${model.archive}")
        fun isInstalled(ctx: Context, model: Model) = modelDir(ctx, model).exists()
        fun delete(ctx: Context, model: Model) = modelDir(ctx, model).deleteRecursively()

        internal fun isSafeArchiveDestination(outDir: File, entryName: String): Boolean {
            val canonicalOut = outDir.canonicalPath
            val prefix = if (canonicalOut.endsWith(File.separator)) canonicalOut else canonicalOut + File.separator
            val destCanonical = File(outDir, entryName).canonicalPath
            return destCanonical.startsWith(prefix)
        }
    }

    private val tmpFile = File(context.cacheDir, "${model.archive}.tar.bz2")
    private val outDir = File(context.filesDir, "models")

    init {
        if (isInstalled(context, model)) {
            _state.value = DownloadState.Done
        } else if (tmpFile.exists()) {
            _state.value = DownloadState.Paused(0f)
        }
    }

    fun startOrResume(coroutineScope: CoroutineScope) {
        if (downloadJob?.isActive == true) return
        isPaused = false

        downloadJob = coroutineScope.launch(Dispatchers.IO) {
            try {
                val url = "$BASE_URL/${model.archive}.tar.bz2"
                var downloaded = if (tmpFile.exists()) tmpFile.length() else 0L
                var response = executeDownloadRequest(url, downloaded)

                // Handle HTTP 416 Range Not Satisfiable cleanly without recursive job self-block.
                if (response.code == 416) {
                    response.close()
                    tmpFile.delete()
                    downloaded = 0L
                    response = executeDownloadRequest(url, 0L)
                }

                if (!response.isSuccessful) {
                    val code = response.code
                    response.close()
                    throw IOException("HTTP $code")
                }

                val body = response.body ?: run {
                    response.close()
                    throw IOException("Empty response")
                }
                val isPartial = response.code == 206
                if (!isPartial) {
                    downloaded = 0L
                }
                val contentLength = body.contentLength()
                val total = if (isPartial) downloaded + contentLength else contentLength

                var lastTime = System.currentTimeMillis()
                var bytesSinceLastTime = 0L

                response.use {
                    body.byteStream().use { src ->
                        FileOutputStream(tmpFile, isPartial && downloaded > 0).use { dst ->
                            val buf = ByteArray(64 * 1024)
                            var n: Int
                            while (src.read(buf).also { n = it } != -1) {
                                if (!isActive || isPaused) break

                                dst.write(buf, 0, n)
                                downloaded += n
                                bytesSinceLastTime += n

                                val now = System.currentTimeMillis()
                                if (now - lastTime >= 500) {
                                    val speedKbps = ((bytesSinceLastTime / 1024f) / ((now - lastTime) / 1000f)).toInt()
                                    _state.value = DownloadState.Downloading(
                                        if (total > 0) downloaded.toFloat() / total else 0f,
                                        speedKbps
                                    )
                                    lastTime = now
                                    bytesSinceLastTime = 0L
                                }
                            }
                        }
                    }
                }

                if (isPaused) {
                    _state.value = DownloadState.Paused(if (total > 0) downloaded.toFloat() / total else 0f)
                    return@launch
                }

                if (!isActive) return@launch

                _state.value = DownloadState.Extracting(0f)
                val stagingRoot = File(outDir, ".staging_${model.archive}")
                stagingRoot.deleteRecursively()
                try {
                    extractTarBz2(tmpFile, stagingRoot, tmpFile.length())
                    val extractedFolder = stagingRoot.listFiles()?.firstOrNull { it.isDirectory }
                        ?: stagingRoot
                    ModelDetector.writeManifest(extractedFolder, model.architectureHint, model.isOnline)

                    val finalDir = modelDir(context, model)
                    if (finalDir.exists()) finalDir.deleteRecursively()
                    if (!extractedFolder.renameTo(finalDir)) {
                        extractedFolder.copyRecursively(finalDir, overwrite = true)
                    }
                    tmpFile.delete()
                    _state.value = DownloadState.Done
                } finally {
                    stagingRoot.deleteRecursively()
                }
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    _state.value = DownloadState.Error(e.message ?: "Unknown error")
                }
            }
        }
    }

    private fun executeDownloadRequest(url: String, downloaded: Long) = client.newCall(
        Request.Builder().url(url).apply {
            if (downloaded > 0) addHeader("Range", "bytes=$downloaded-")
        }.build()
    ).execute()

    fun pause() {
        isPaused = true
        downloadJob?.cancel()
    }

    fun cancel() {
        isPaused = false
        downloadJob?.cancel()
        tmpFile.delete()
        _state.value = DownloadState.Idle
    }

    fun deleteModel() {
        cancel()
        delete(context, model)
        _state.value = DownloadState.Idle
    }

    private fun extractTarBz2(archive: File, outDir: File, totalArchiveSize: Long) {
        outDir.mkdirs()
        var bytesRead = 0L
        var lastTime = System.currentTimeMillis()

        val fis = FileInputStream(archive)
        val countingFis = object : FilterInputStream(fis) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val res = super.read(b, off, len)
                if (res != -1) bytesRead += res
                return res
            }
        }

        val bzIn = BZip2CompressorInputStream(BufferedInputStream(countingFis))
        TarArchiveInputStream(bzIn).use { tar ->
            generateSequence { tar.nextEntry }.forEach { entry ->
                require(isSafeArchiveDestination(outDir, entry.name)) {
                    "Path traversal: ${entry.name}"
                }
                val dest = File(outDir, entry.name)
                if (entry.isDirectory) {
                    dest.mkdirs()
                } else {
                    dest.parentFile?.mkdirs()
                    FileOutputStream(dest).use { tar.copyTo(it) }
                }

                val now = System.currentTimeMillis()
                if (now - lastTime >= 500 && totalArchiveSize > 0) {
                    _state.value = DownloadState.Extracting(bytesRead.toFloat() / totalArchiveSize)
                    lastTime = now
                }
            }
        }
        _state.value = DownloadState.Extracting(1f)
    }
}
