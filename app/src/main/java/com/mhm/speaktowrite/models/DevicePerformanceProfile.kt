package com.mhm.speaktowrite.models

import android.app.ActivityManager
import android.content.Context
import java.io.File

/**
 * Hardware-aware runtime profile tuned for low-RAM big.LITTLE Android devices
 * (e.g., 4 GB RAM, Helio G85 2x A75 + 6x A55).
 */
data class DeviceProfile(
    val totalRamMb: Long,
    val isLowRamDevice: Boolean,
    val optimalThreads: Int,
    val maxCachedModels: Int,
    val releaseBeforeLoad: Boolean
)

object DevicePerformanceProfile {
    private const val LOW_RAM_THRESHOLD_MB = 4608L // <= 4.5 GB physical RAM (includes 4 GB phones ~3700-4096 MB)
    private const val TINY_MODEL_BYTES = 65L * 1024L * 1024L

    fun inspect(context: Context): DeviceProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamMb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024L * 1024L) else 4096L
        val isLowRam = (am?.isLowRamDevice == true) || totalRamMb <= LOW_RAM_THRESHOLD_MB

        val bigCores = detectBigCoreCount()
        val threads = if (isLowRam) bigCores.coerceIn(1, 2) else bigCores.coerceIn(2, 4)

        return DeviceProfile(
            totalRamMb = totalRamMb,
            isLowRamDevice = isLowRam,
            optimalThreads = threads,
            maxCachedModels = 1,
            releaseBeforeLoad = isLowRam
        )
    }

    /**
     * Counts cores running at >= 95% of max CPU frequency to avoid scheduling
     * ONNX Runtime GEMMs across slow efficiency (LITTLE) cores.
     */
    internal fun detectBigCoreCount(): Int {
        return try {
            val cpuDirs = File("/sys/devices/system/cpu").listFiles { f ->
                f.isDirectory && f.name.matches(Regex("cpu\\d+"))
            } ?: return 2

            val maxFreqs = cpuDirs.mapNotNull { dir ->
                val f = File(dir, "cpufreq/cpuinfo_max_freq")
                if (f.canRead()) f.readText().trim().toLongOrNull() else null
            }
            if (maxFreqs.isEmpty()) return 2

            val peak = maxFreqs.max()
            val bigCount = maxFreqs.count { it >= (peak * 95L) / 100L }
            bigCount.coerceIn(1, 2)
        } catch (_: Exception) {
            2
        }
    }

    /**
     * Selects the optimal sherpa-onnx provider string (with SessionConfig file)
     * based on model total weight size and architecture.
     */
    fun buildProviderString(
        context: Context,
        totalModelBytes: Long,
        preferXnnpack: Boolean,
        threads: Int
    ): String {
        val cfgDir = File(context.filesDir, "ort_cfg").apply { mkdirs() }
        val isTiny = totalModelBytes in 1L until TINY_MODEL_BYTES

        if (preferXnnpack && isTiny) {
            // Tiny Moonshine v2 models benefit from XNNPACK and fit easily with prepacking enabled.
            val cfg = File(cfgDir, "xnnpack_tiny.cfg")
            writeIfChanged(
                cfg,
                "intra_op_num_threads=$threads\n" +
                    "SessionConfig.session.intra_op.allow_spinning=0\n"
            )
            return "xnnpack:${cfg.absolutePath}"
        }

        if (isTiny) {
            val cfg = File(cfgDir, "cpu_tiny.cfg")
            writeIfChanged(cfg, "SessionConfig.session.intra_op.allow_spinning=0\n")
            return "cpu:${cfg.absolutePath}"
        }

        // For >= 65 MB models (Parakeet, Whisper, SenseVoice, Qwen3, etc.):
        // Disable ORT 1.28.2 KleidiAI / MLAS weight prepacking to prevent 2x-3x private heap blowup
        // (verified in k2-fsa/sherpa-onnx#4557 and local Parakeet 110M benchmarks).
        val lowRamCfg = File(cfgDir, "cpu_low_ram.cfg")
        writeIfChanged(
            lowRamCfg,
            "SessionConfig.session.disable_prepacking=1\n" +
                "SessionConfig.mlas.disable_kleidiai=1\n" +
                "SessionConfig.session.intra_op.allow_spinning=0\n"
        )
        return "cpu:${lowRamCfg.absolutePath}"
    }

    private fun writeIfChanged(file: File, content: String) {
        if (!file.exists() || file.readText() != content) {
            file.writeText(content)
        }
    }
}
