# AGENTS.md — AI Agent & Contributor Guide

This file defines the architecture boundaries, coding conventions, verification commands, and **hard invariants** for AI coding agents and contributors working on **Speak to Write**.

---

## 1. Project Overview

- **Package:** `com.mhm.speaktowrite`
- **Language / UI:** Kotlin + Jetpack Compose (Material 3)
- **Min / Target / Compile SDK:** `24` / `36` / `36`
- **ASR Runtime:** `sherpa-onnx-static-link-onnxruntime-2.0.4.aar` (static-linked ONNX Runtime `1.28.2` + `libc++`)
- **Core Entry Points:**
  - `MainActivity.kt` / `ui/main/MainScreen.kt`: Setup, model catalog/download/import, AI polish settings, diagnostics.
  - `SpeakToWriteAccessibilityService.kt`: Persistent floating overlay, audio capture, streaming/offline decode orchestration, text injection, lock-screen visibility.
  - `models/DevicePerformanceProfile.kt`: Hardware-aware thread count & ORT `SessionConfig` generator.
  - `models/LocalTranscriber.kt` & `models/TranscriberManager.kt`: Model lifecycle, single-model low-RAM cache, streaming & offline recognition.
  - `models/AudioTrimUtil.kt`: Zero-copy integer-scan silence trimmer (`trimSilenceChunks`) + float trimmer (`trimSilence`).
  - `models/ModelDetector.kt`: Topology auto-detection for 27+ `sherpa-onnx` architectures.

---

## 2. Build, Lint & Test Commands

Always run the full verification suite after edits:

```bash
./gradlew lint test assembleRelease --no-daemon
```

- Unit tests live under `app/src/test/java/com/mhm/speaktowrite/models/`.
- Release builds use R8 (`isMinifyEnabled = true`, `isShrinkResources = true`) and ABI splits (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`).

---

## 3. Code Style & Conventions

- Keep changes minimal, local, and single-purpose; do not refactor unrelated files.
- Preserve existing comments and docstrings unless they become inaccurate.
- Use `ServiceLogger` for service/model lifecycle logs (writes to `files/service_log.txt` with automatic 200 KB rotation).
- Keep UI state reactive via `StateFlow` / `remember` + `ON_RESUME` lifecycle checks.
- Do not add heavy dependencies or network SDKs; HTTP uses `OkHttp` (`4.12.0`).

---

## 4. Hard Invariants — What NEVER to Touch or Break

These rules were empirically verified on low-RAM ARM64 Android hardware (Realme Narzo 20 / Helio G85, Android 11):

1. **Do NOT disable `EnableCpuMemArena`:** Keeping ORT's CPU memory arena enabled uses less RSS than disabling it.
2. **Do NOT disable KleidiAI (`SessionConfig.mlas.disable_kleidiai=1`) globally:** Disabling KleidiAI on `ARMv8.2-A asimddp` devices degrades inference latency by ~30–40% for negligible (<1 MB) RAM savings. Only gate `disable_prepacking=1` for `>= 150 MB` models.
3. **Do NOT replace `force_spinning_stop=1` + `intra_op.spin_duration_us=100` with `intra_op.allow_spinning=0`:** `allow_spinning=0` adds ~200 ms of futex wake latency per utterance, whereas `force_spinning_stop=1` + `spin_duration_us=100` preserves peak speed with `0` idle CPU ticks between utterances.
4. **Do NOT cap `optimalThreads` at `2` on octa-core big.LITTLE devices:** `4` threads on `>= 6`-core CPUs beats `2` threads by 22–37% without tiny-matrix contention seen at `6+` threads.
5. **Do NOT use `ACTION_SET_TEXT` on non-empty text fields:** Only use `ACTION_SET_TEXT` when `targetNode.text.isNullOrEmpty() || targetNode.isShowingHintText`. Non-empty fields must use `setPrimaryClip` + `ACTION_PASTE` so cursor-position insertion works without overwriting existing text.
6. **Do NOT read `clipboard.primaryClip` unconditionally on Android 10+ (`SDK_INT >= Q`):** Unfocused background clipboard reads are blocked by `ClipboardService` and spam Binder denial errors.
7. **Do NOT change `registerLockScreenReceiver()` back to `RECEIVER_NOT_EXPORTED`:** `ACTION_USER_PRESENT` is broadcast by `com.android.systemui`; `RECEIVER_NOT_EXPORTED` blocks it with `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`.
8. **Do NOT wrap `startForeground()` without a `try/catch`:** OEM ROMs (ColorOS/RealmeUI) can block background `startForeground()` even when Doze-whitelisted. Keep `ensureForegroundPromoted()` retrying on `MainActivity.onResume()` and `startRecording()`.
9. **Do NOT remove `AudioSource.VOICE_RECOGNITION` → `AudioSource.MIC` fallback** or raise `AudioTrimUtil` `SILENCE_THRESHOLD` back to `0.008f` (unboosted `VOICE_RECOGNITION` audio needs `0.0025f` / `SHORT_THRESHOLD = 82` to avoid clipping soft speech).
10. **Do NOT remove `proguard-rules.pro` JNI keep rules** (`-keep class com.k2fsa.sherpa.onnx.** { *; }`).
11. **Do NOT alter `.github/workflows/release.yml` signing/tag-versioning** unless explicitly asked to change CI/CD.
