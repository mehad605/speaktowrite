package com.mhm.speaktowrite.models

import android.content.Context
import com.mhm.speaktowrite.ServiceLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

object TranscriberManager {
    private const val TAG = "TranscriberManager"

    // On <= 4.5 GB RAM devices (e.g., Realme Narzo 20), keep strictly 1 recognizer
    // in memory and release BEFORE loading the next to avoid 2x-3x OOM spikes.
    private val transcriberCache = LinkedHashMap<String, LocalTranscriber>(2, 0.75f, true)
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loadJob: Job? = null
    private var reloadJob: Job? = null

    val transcriber: LocalTranscriber?
        get() = synchronized(transcriberCache) { currentModel.value?.let { transcriberCache[it] } }

    val isLoading = MutableStateFlow(false)
    val currentModel = MutableStateFlow<String?>(null)

    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError

    fun init(context: Context) {
        val saved = context.getSharedPreferences("speaktowrite_prefs", Context.MODE_PRIVATE)
            .getString("selected_model", null)
        ServiceLogger.i(TAG, "init() — saved model = $saved")
        if (saved != null) {
            loadModel(context, saved)
        }
    }

    fun loadModel(context: Context, modelName: String) {
        val alreadyLoaded = synchronized(transcriberCache) { transcriberCache.containsKey(modelName) }
        if (currentModel.value == modelName && alreadyLoaded) {
            ServiceLogger.d(TAG, "loadModel($modelName) skipped — already active")
            return
        }

        context.getSharedPreferences("speaktowrite_prefs", Context.MODE_PRIVATE)
            .edit().putString("selected_model", modelName).apply()
        currentModel.value = modelName

        if (alreadyLoaded) {
            ServiceLogger.i(TAG, "loadModel($modelName) — INSTANT SWITCH from cache")
            synchronized(transcriberCache) { transcriberCache[modelName] }
            return
        }

        executeModelLoad(context.applicationContext, modelName)
    }

    fun reloadModel(context: Context) {
        val current = currentModel.value ?: return
        reloadJob?.cancel()
        val appCtx = context.applicationContext
        reloadJob = managerScope.launch {
            delay(1500)
            executeModelLoad(appCtx, current)
        }
    }

    fun releaseAll() {
        synchronized(transcriberCache) {
            transcriberCache.values.forEach { it.release() }
            transcriberCache.clear()
        }
    }

    private fun executeModelLoad(appCtx: Context, modelName: String) {
        loadJob?.cancel()
        val profile = DevicePerformanceProfile.inspect(appCtx)
        ServiceLogger.i(
            TAG,
            "loadModel($modelName) starting (ram=${profile.totalRamMb}MB lowRam=${profile.isLowRamDevice} threads=${profile.optimalThreads})"
        )

        isLoading.value = true
        _loadError.value = null

        loadJob = managerScope.launch {
            try {
                // On low-RAM devices, release any previous recognizer BEFORE allocating
                // the new ONNX Runtime sessions so peak RSS never doubles.
                if (profile.releaseBeforeLoad) {
                    val toRelease = synchronized(transcriberCache) {
                        val copy = transcriberCache.values.toList()
                        transcriberCache.clear()
                        copy
                    }
                    toRelease.forEach { it.release() }
                }

                val newTranscriber = LocalTranscriber.create(appCtx, modelName)
                    ?: throw IllegalStateException("Failed to instantiate model")

                val evicted = mutableListOf<LocalTranscriber>()
                synchronized(transcriberCache) {
                    transcriberCache.put(modelName, newTranscriber)?.let { evicted.add(it) }
                    while (transcriberCache.size > profile.maxCachedModels) {
                        val eldestKey = transcriberCache.entries.firstOrNull { it.key != modelName }?.key
                            ?: break
                        transcriberCache.remove(eldestKey)?.let { evicted.add(it) }
                    }
                }
                evicted.forEach { it.release() }
                ServiceLogger.i(TAG, "loadModel($modelName) SUCCESS")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val reason = "${e.javaClass.simpleName}: ${e.message}"
                ServiceLogger.e(TAG, "loadModel($modelName) FAILED — $reason", e)
                _loadError.value = reason
            } finally {
                isLoading.value = false
            }
        }
    }

    fun getInstalledModels(context: Context): List<Pair<String, String>> {
        val modelsRoot = File(context.filesDir, "models")
        if (!modelsRoot.exists()) return emptyList()

        val catalogMap = MODEL_CATALOG.associateBy { it.archive }
        val dirs = modelsRoot.listFiles()?.filter { it.isDirectory } ?: return emptyList()

        return dirs.mapNotNull { dir ->
            val archive = dir.name
            val display = catalogMap[archive]?.name ?: archive.take(24)
            archive to display
        }
    }
}
