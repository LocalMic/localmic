# AGENTS.md — LocalMic (`org.localmic.app`)

## 1. Source of Truth & Execution Loop
- **Architecture & Schemas:** Read `SPEC.md` before creating new packages or database entities. LocalMic is a 100% standalone brand and codebase (`org.localmic.app`, schema `localmic.capture.v1`)—do not couple package names, intents, or schemas to external projects.
- **Work Queue:** Execute `TASKS.md` sequentially by phase. Do not advance past a Verification Gate until all checks pass.
- **Autonomous CLI Verification (Run before completing any task):**
  - `./gradlew assembleOssDebug testOssDebugUnitTest lintOssDebug`
  - When touching billing or flavors: `./gradlew assemblePlayDebug`

## 2. Stack & Kotlin Rules
- **SDKs & Toolchain:** AGP 9.5.0 (built-in Kotlin—do NOT apply legacy `org.jetbrains.kotlin.android` or `kotlinOptions`), `compileSdk = 37`, `targetSdk = 36` (Android 16), `minSdk = 33` (Android 13), Kotlin 2.4+, JVM target 17.
- **Concurrency:** Structured Kotlin Coroutines + `StateFlow` only. BANNED: `GlobalScope`, RxJava, `LiveData`, blocking I/O on `Dispatchers.Main`.
- **Main-Thread Exception:** Android `SpeechRecognizer` MUST be created, invoked, and destroyed strictly on `Dispatchers.Main`, fed via `ParcelFileDescriptor.createPipe()` (`RecognizerIntent.EXTRA_AUDIO_SOURCE`) so `CaptureForegroundService` never yields hardware `AudioRecord`.
- **Serialization & Storage:** `kotlinx.serialization` (JSON), Room (with FTS4 for transcripts), `WorkManager` for durable queues (`EcoDrainWorker`, `OutboxDispatchWorker`, `AudioRetentionWorker`), `OkHttp` for network/downloads.

## 3. JNI & `sherpa-onnx` Memory Safety (CRITICAL)
- **Dependency Rule:** `app/build.gradle.kts` already fetches prebuilt `sherpa-onnx-2.0.3.aar` (`sha256: 4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50`) from `k2-fsa/sherpa-onnx` GitHub Releases into `app/libs/` via `downloadSherpaAar`.
- **BANNED Dependencies:** NEVER pull `sherpa-onnx` via JitPack (times out compiling C++) and NEVER add `com.microsoft.onnxruntime` (causes fatal duplicate `libonnxruntime.so` symbol collisions).
- **ABI Filter:** Keep `ndk.abiFilters` restricted to `"arm64-v8a"` and `"x86_64"`.
- **Single-Thread Native Actor:** All `Vad` and `OfflineRecognizer` JNI calls MUST run inside `AsrEngineActor` (`Dispatchers.Default.limitedParallelism(1)` guarded by a `Mutex`).
- **Lifecycle Hygiene:** Wait for in-flight `acceptWaveform`/`decode` calls to finish before invoking `.release()` on native objects during model swaps or service shutdown. Never expose JNI wrapper instances to ViewModels or Compose state.
- **Audio Input Format:** `sherpa-onnx` accepts `16000 Hz` mono normalized `FloatArray` (`[-1.0f, 1.0f]`) only. Decode `.ogg`/`.wav` files through `AudioChunkDecoder` (`MediaExtractor` + `MediaCodec`) before inference.

## 4. Android 16 (`targetSdk = 36`) & OS Audio Constraints
- **Foreground Service Contract:** Declare `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MICROPHONE`. Call `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_MICROPHONE)` within 5 seconds of `onStartCommand`.
- **No Illegal Background Starts:** Start `CaptureForegroundService` ONLY from visible Activity UI, `TileService.unlockAndRun`, or an explicit user tap on a `PendingIntent` notification action. NEVER auto-start from `BOOT_COMPLETED` or background Bluetooth broadcasts (post an actionable heads-up notification instead).
- **Zero Phone Permission:** NEVER add `READ_PHONE_STATE`. Detect call/VoIP/camera preemption solely via `AudioManager.OnModeChangedListener` (`MODE_IN_CALL`, `MODE_IN_COMMUNICATION`, `MODE_RINGTONE`) and `AudioRecordingCallback.isClientSilenced`.
- **AudioRecord Setup:** Use `AudioSource.VOICE_RECOGNITION`, `16000 Hz` mono `PCM_16BIT`, `2048`-sample reads, and `setPrivacySensitive(false)`. Prepend a `400ms` pre-roll ring buffer on Silero VAD trigger so leading consonants are never clipped.
- **WakeLock Discipline:** Hold `PARTIAL_WAKE_LOCK` (`localmic:AudioCaptureLock`) ONLY in `LISTENING` or `RECORDING_SPEECH`. Release immediately upon entering `IDLE`, `PAUSED_CALL`, `PAUSED_MIC_CONFLICT`, or `PAUSED_HW_MUTE`.
- **URI & File Sharing:** Use `FileProvider` with `FLAG_GRANT_READ_URI_PERMISSION` for all shared exports, and `takePersistableUriPermission` for Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`) Markdown vault folders.

## 5. Open-Core Flavor Isolation (`oss` vs. `play`)
- `src/main` and `src/oss` MUST remain 100% FOSS with zero Google Play Billing or proprietary SDK imports.
- Gate all Pro capabilities (Raw Audio Vault persistence, SAF auto-append, Outbox webhooks, Prefix command router, Automation rules) behind the `EntitlementRepository` interface (`OssEntitlementRepository` in `src/oss`, `PlayBillingEntitlementRepository` using Billing `9.1.0` in `src/play`).

## 6. Utilitarian Blueprint UI System (Jetpack Compose)
- **Geometry & Surfaces:** Flat architectural instrumentation aesthetic. `0.dp` elevation/shadow everywhere, `1.dp` hairline borders (`outlineVariant`), `2.dp` max corner radius, exposed grid dividers.
- **BANNED UI Patterns:** Gradients, glassmorphism, blurs, drop shadows, Material You pastel blobs, decorative illustrations, spring/bounce animations.
- **Typography:** Tabular monospace (`FontFamily.Monospace`, `fontFeatureSettings = "tnum"`) for all metrics (`kHz`, VAD `0.00-1.00`, latency `ms`, `RTF`, Vault `MB`, `[HH:MM:SS]` timestamps); clean sans-serif for transcript text.
- **Palette:** High-contrast dark (`#0D0F12` canvas, `#14171D` surface, `#262B36` hairline, `#4C9AFF` signal blue, `#FF5630` active speech, `#F59E0B` paused amber) and light (`#F7F8FA` canvas, `#FFFFFF` surface, `#D8DCE6` hairline, `#0052CC` signal blue, `#D9381E` active speech).
