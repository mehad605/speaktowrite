package com.mhm.speaktowrite.models

import android.app.ActivityManager
import android.content.Context
import android.os.Build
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
        val totalCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(bigCores)
        // Empirically verified on Helio G85 (2x A75 + 6x A55, RMX2193):
        // 4 threads beats 2 threads by 22-37% across both Moonshine v2 and Parakeet 110M
        // without the tiny-matrix contention seen at 6+ threads or noticeable RAM increase.
        val threads = if (totalCores >= 6) 4 else bigCores.coerceIn(2, totalCores)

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

    private const val LARGE_MODEL_BYTES = 150L * 1024L * 1024L

    /**
     * Selects the optimal sherpa-onnx provider string (with SessionConfig file)
     * based on model total weight size and architecture.
     *
     * Verified directly on RMX2193 (ARMv8.2-A asimddp):
     * - `force_spinning_stop=1` + `intra_op.spin_duration_us=100` matches full-spin speed
     *   while reducing idle worker CPU ticks to 0 between utterances.
     * - Keeping KleidiAI active yields ~30-40% faster inference than disabling it.
     */
    fun buildProviderString(
        context: Context,
        totalModelBytes: Long,
        preferXnnpack: Boolean,
        threads: Int
    ): String {
        val cfgDir = File(context.filesDir, "ort_cfg").apply { mkdirs() }
        val isTiny = totalModelBytes in 1L until TINY_MODEL_BYTES
        val isLarge = totalModelBytes >= LARGE_MODEL_BYTES
        val commonSessionFlags =
            "SessionConfig.session.force_spinning_stop=1\n" +
                "SessionConfig.session.intra_op.spin_duration_us=100\n" +
                "SessionConfig.session.inter_op.allow_spinning=0\n" +
                "SessionConfig.session.set_denormal_as_zero=1\n"

        if (preferXnnpack && isTiny) {
            val cfg = File(cfgDir, "xnnpack_tiny.cfg")
            writeIfChanged(
                cfg,
                "intra_op_num_threads=$threads\n" + commonSessionFlags
            )
            return "xnnpack:${cfg.absolutePath}"
        }

        if (!isLarge) {
            val cfg = File(cfgDir, "cpu_fast.cfg")
            writeIfChanged(cfg, commonSessionFlags)
            return "cpu:${cfg.absolutePath}"
        }

        // For >= 150 MB models (SenseVoice, Parakeet 0.6B, Whisper Base, etc.),
        // disable ORT prepacking to reduce private arena overhead on <= 4 GB phones
        // while keeping KleidiAI dot-product kernels active.
        val largeCfg = File(cfgDir, "cpu_large_low_ram.cfg")
        writeIfChanged(
            largeCfg,
            "SessionConfig.session.disable_prepacking=1\n" + commonSessionFlags
        )
        return "cpu:${largeCfg.absolutePath}"
    }

    /**
     * Returns true when the OS / OEM ROM (e.g. ColorOS / RealmeUI) has restricted
     * background execution (`RUN_ANY_IN_BACKGROUND = ignore`), which blocks
     * AccessibilityService.startForeground() even when Doze whitelist is granted.
     */
    fun isBackgroundRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.isBackgroundRestricted == true
    }

    private fun writeIfChanged(file: File, content: String) {
        if (!file.exists() || file.readText() != content) {
            file.writeText(content)
        }
    }
}
