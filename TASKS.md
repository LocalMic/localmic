# LocalMic — Phased Implementation & Verification Checklist

## Phase 1: Project Scaffold, `oss`/`play` Flavors & Conflict State Machine
- [ ] Verify standalone Kotlin + Jetpack Compose project scaffold (`org.localmic.app`, `compileSdk = 37`, `targetSdk = 36`, `minSdk = 33`) with `oss` and `play` product flavors and Gradle wrapper.
- [ ] Verify `downloadSherpaAar` fetches `sherpa-onnx-2.0.3.aar` into `app/libs/` (`arm64-v8a`, `x86_64`) cleanly.
- [ ] Configure `AndroidManifest.xml` (`RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`, `WAKE_LOCK`, `BLUETOOTH_CONNECT`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `INTERNET` — explicitly NO `READ_PHONE_STATE`).
- [ ] Implement `AudioConflictStateMachine.kt` (`OnModeChangedListener`, `AudioRecordingCallback`, `ACTION_MICROPHONE_MUTE_CHANGED`, `MicSourcePolicy` with `setPreferredDevice` and media-active guard).
- [ ] Implement `CaptureForegroundService.kt` with `16kHz` `AudioRecord` (`2048`-sample reads, `setPrivacySensitive(false)`), strict `localmic:AudioCaptureLock` WakeLock release on pause, and dynamic persistent notification.
- [ ] **Verification Gate 1:** `./gradlew assembleOssDebug assemblePlayDebug testOssDebugUnitTest lintOssDebug` passes; unit tests verify state transitions across `LISTENING -> PAUSED_CALL -> LISTENING` and WakeLock release on every pause state.

## Phase 2: Silero VAD Ring Buffer, Opus Codec, ASR Engines & Model Lab
- [ ] Bundle `silero_vad.onnx` and `sherpa-onnx-moonshine-tiny-en-int8` assets and implement version-checked extraction in `ModelManager.kt`.
- [ ] Implement `SileroVadProcessor.kt` with `400ms` pre-roll circular buffer, `300ms` min-speech filter, `1200ms` trailing cutoff, and `25s-30s` RMS valley soft-split.
- [ ] Implement `OpusChunkEncoder.kt` (`MediaCodec` + `MediaMuxer` OGG/Opus) AND `AudioChunkDecoder.kt` (`MediaExtractor` + `MediaCodec` -> `16kHz FloatArray`).
- [ ] Implement `AsrEngineActor.kt` (single-thread `Mutex` guard), `SherpaOfflineTranscriber.kt`, and `AndroidNativeTranscriber.kt` (`Dispatchers.Main` + `ParcelFileDescriptor.createPipe()` via `EXTRA_AUDIO_SOURCE` + Moonshine fallback).
- [ ] Implement `AudioVaultManager.kt` (ephemeral `cacheDir` delete for Free; `filesDir/audio_vault/` persistence + TTL/GB quota pruning for Pro).
- [ ] **Verification Gate 2:** Unit/instrumentation test encodes 5s PCM audio -> `.ogg` -> decodes back via `AudioChunkDecoder` -> runs `SherpaOfflineTranscriber` without JNI leaks.

## Phase 3: Utilitarian Blueprint UI, Onboarding, Audio Scrubber & Model Lab
- [ ] Build `BlueprintTheme.kt` (`0.dp` elevation, `1.dp` hairline borders, tabular monospace tokens, dark/light palettes) and `OnboardingScreen.kt` (permissions + battery optimization + recording consent acknowledgment).
- [ ] Build `CaptureDashboardScreen.kt` (telemetry status bar, real-time `Canvas` VAD waveform + threshold line, `ECO | BALANCED | PERFORMANCE` matrix, live feed).
- [ ] Build `TranscriptFeedScreen.kt` (FTS4 instant search, inline audio playback scrubber for Vault items, `.md`/`.txt`/`.ogg` Share & Export, 1-tap "Re-transcribe with Model X").
- [ ] Build `ModelLabScreen.kt` (resumable downloads for `Moonshine Base` and `Parakeet TDT 0.6B int8` + side-by-side RTF, latency, heap delta, and transcript diff runner).
- [ ] Implement Quick Settings `TileService` (`unlockAndRun`), actionable Bluetooth connect notification, and `<25%` battery auto-Eco fallback.
- [ ] **Verification Gate 3:** App launches on Pixel/Emulator, completes onboarding, displays live VAD oscilloscope, records speech without clipping leading syllables, and benchmarks Moonshine Tiny RTF in Model Lab.

## Phase 4: Durable Outbox, Markdown SAF & Universal Webhooks
- [ ] Implement `PrefixCommandParser.kt` and `RoutingEngine.kt` writing durable `OutboxJobEntity` rows and firing `org.localmic.TRANSCRIPT_READY` broadcasts.
- [ ] Implement `MarkdownFolderDestination.kt` using `ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission` to append timestamped entries to `YYYY-MM-DD.md`.
- [ ] Implement `WebhookDestination.kt` (`localmic.capture.v1` JSON + optional multipart audio) and `RemoteWhisperTranscriber.kt` (OpenAI-compatible `/v1/audio/transcriptions` with 3s timeout and automatic local fallback).
- [ ] Build `RoutingSettingsScreen.kt` with "Send Test Utterance" diagnostics for Webhooks, Remote ASR, and Markdown folder sync.
- [ ] **Verification Gate 4:** Airplane-mode test queues webhook jobs in `OutboxJobEntity` and flushes them in chronological order with idempotency UUIDs once Wi-Fi reconnects.

## Phase 5: Open-Core Billing Split & Play Store Compliance Package
- [ ] Implement `OssEntitlementRepository` (`src/oss`) and `PlayBillingEntitlementRepository` (`src/play`, Google Play Billing v9.1.0 monthly/annual/lifetime SKUs).
- [ ] Verify `AudioRetentionWorker.kt` sweeps orphaned ephemeral cache files hourly and enforces Pro Vault storage caps.
- [ ] Validate `./gradlew assembleOssRelease` (zero proprietary blobs) and `./gradlew bundlePlayRelease` (`targetSdk = 36` compliant), then capture the 40-second Play Console `FOREGROUND_SERVICE_MICROPHONE` demo video.
