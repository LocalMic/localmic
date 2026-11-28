# LocalMic (`localmic-android`) — Technical Specification v2.1

## 1. Product Vision & Open-Core Architecture
**LocalMic** (`org.localmic.app`) is a standalone, local-first Android background voice capture, transcription, and routing engine built for all-day operation with zero cloud subscription paywalls and zero proprietary hardware lock-in.

It runs 100% independently on Android silicon while acting as an open, zero-middleman audio-to-text pipe into external apps, Markdown vaults, local servers, and webhooks.

### 1.1 Gradle Product Flavors (Zero-Friction Open Core)
Configure `flavorDimensions += "distribution"` in `app/build.gradle.kts`:
* **`oss` Flavor (`src/oss/kotlin`):** 100% FOSS build for GitHub Releases (`localmic.org`), F-Droid, and local developer testing. Contains zero proprietary Google Play Billing dependencies; binds `OssEntitlementRepository`.
* **`play` Flavor (`src/play/kotlin`):** Official Google Play Store `.aab` build. Binds `PlayBillingEntitlementRepository` (Google Play Billing Library `9.1.0`, local purchase verification, zero backend server required).

### 1.2 Free vs. Pro Feature Matrix ($4.99/mo, $39/yr, or $59 Lifetime)
* **Free Tier:**
  * Unlimited all-day capture across `ECO`, `BALANCED`, and `PERFORMANCE` modes.
  * Bundled offline ASR (`Moonshine Tiny EN`) + downloadable models + Model Lab benchmark tool.
  * Searchable Room/SQLite feed, manual `.md`/`.txt` export, and Android Share Sheet.
  * Ephemeral audio handling: speech chunks are purged from `cacheDir` immediately upon transcript commit.
* **Pro Tier (Zero-Server Workflow & Audio Vault Unlock):**
  1. **Raw Audio Vault & Re-Transcription:** Persist VAD-trimmed speech chunks (`24 kbps OGG/Opus` or lossless `16kHz WAV`) in `filesDir/audio_vault/` with TTL/quota pruning (`7d`, `30d`, `90d`, `Unlimited` up to configurable GB cap), inline playback scrubber, raw audio export, and 1-tap **"Re-transcribe with Model X"**.
  2. **Silent Markdown Vault Append:** Auto-append timestamped transcripts (and optional relative audio links) to `YYYY-MM-DD.md` via Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE` with `takePersistableUriPermission`) for Obsidian, Logseq, or Syncthing folders.
  3. **Guaranteed Outbox Webhooks & Local Server Pipe:** Durable `WorkManager` outbox dispatching JSON envelopes (`localmic.capture.v1`) or multipart audio to any user-supplied URL (Zapier, Make, n8n, Slack, Discord, custom LAN/Tailscale servers, or OpenAI-compatible `/v1/audio/transcriptions` endpoints).
  4. **Voice-Prefix Command Router:** Deterministic regex/keyword prefix matching (*"Note to Obsidian..."*, *"Task..."*, *"Webhook..."*) routing transcripts to targeted Android Intents (`setPackage` / URI schemes) or custom webhooks without an LLM.
  5. **Smart Hardware & Power Automation:** Lock-screen Quick Settings `TileService`, actionable heads-up prompt on Bluetooth earbud connect, Smart BLE/Phone mic source switching, custom `org.localmic.TRANSCRIPT_READY` broadcast intent (for Tasker/MacroDroid), and automatic fallback to `ECO` mode below 25% battery.

---

## 2. Audio Ingestion, VAD Framing & Power Modes

### 2.1 Foreground Service & WakeLock Discipline (`CaptureForegroundService`)
* **SDK Targets:** `compileSdk = 37`, `targetSdk = 36` (Android 16), `minSdk = 33` (Android 13).
* **Start Contract:** Must call `ServiceCompat.startForeground(this, NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)` within 5 seconds of `onStartCommand`. May ONLY be started from visible UI, Quick Settings `TileService.onClick()` (via `unlockAndRun`), or a user tap on a notification action—never silently from background broadcasts.
* **AudioRecord Configuration:**
  * Sample Rate: `16000 Hz`, `CHANNEL_IN_MONO`, `ENCODING_PCM_16BIT`.
  * Builder flags: `setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)` (flat response without aggressive AGC clipping) and `setPrivacySensitive(false)` so Google Assistant / Gemini can share mic access without permanently killing the stream.
  * Read cadence: Read in `2048`-sample (`128ms`) blocks on a dedicated high-priority IO coroutine to maximize CPU efficiency-core residency, slicing internally into `512`-sample (`32ms`) windows for Silero VAD.
* **WakeLock Lifecycle:** Acquire `PowerManager.PARTIAL_WAKE_LOCK` (`localmic:AudioCaptureLock`) ONLY while in `LISTENING` or `RECORDING_SPEECH` states. Immediately release the WakeLock whenever transitioning to `PAUSED_*` or `IDLE`.

### 2.2 Silero VAD Ring Buffer & Soft-Split Logic (`SileroVadProcessor`)
* **Pre-Roll Circular Buffer (`400ms` / 13 frames):** Continuously retain the last `400ms` of PCM frames while in `LISTENING`. When Silero VAD speech probability crosses threshold (`default = 0.50`), prepend the `400ms` pre-roll so leading consonants and prefix commands are never clipped.
* **Minimum Speech Filter (`300ms`):** Discard transient noise spikes shorter than `300ms` without waking downstream ASR.
* **Utterance Cutoff & Soft Split:**
  * Normal cutoff: `1200ms` of trailing silence (plus `200ms` post-roll padding).
  * Long speech soft-split: Between `25.0s` and `30.0s` of continuous speech, split at the lowest 160ms RMS energy valley; force a hard split at `30.0s` with a `300ms` overlap buffer so words are never lost across boundaries.

### 2.3 The Three Power Modes (`CaptureMode`)
1. **`ECO` (Capture & Dock — ~3-5% / 8hr):**
   * `OpusChunkEncoder` encodes VAD utterances to `16kHz` mono OGG/Opus (`24 kbps`, ~10 MB per speech hour) using `MediaCodec` (`MIMETYPE_AUDIO_OPUS`) + `MediaMuxer` (`MUXER_OUTPUT_OGG`).
   * Enqueues `PendingChunkEntity` in Room; zero on-device ASR runs on battery.
   * `EcoDrainWorker` (`WorkManager` with `requiresCharging` + optional `UNMETERED` network constraint) decodes queued `.ogg` files via `AudioChunkDecoder` into `SherpaOfflineTranscriber` (or uploads to a configured remote ASR endpoint).
2. **`BALANCED` (Live Tensor Low-Power — ~6-9% / 8hr):**
   * Uses Android 13+ `SpeechRecognizer.createOnDeviceSpeechRecognizer(context)` invoked strictly on `Dispatchers.Main`.
   * **Zero-Contention Pipe:** Streams the buffered `16kHz` PCM utterance into `SpeechRecognizer` via `ParcelFileDescriptor.createPipe()` passed to `RecognizerIntent.EXTRA_AUDIO_SOURCE` (`EXTRA_AUDIO_SOURCE_SAMPLING_RATE = 16000`, `EXTRA_AUDIO_SOURCE_ENCODING = ENCODING_PCM_16BIT`). `CaptureForegroundService` never releases `AudioRecord`.
   * Automatic Fallback: If `isOnDeviceRecognitionAvailable()` returns `false` or recognizer emits `ERROR_CLIENT` / `ERROR_RECOGNIZER_BUSY`, transparently fall back to bundled `Moonshine Tiny`.
3. **`PERFORMANCE` (High-Accuracy Local ASR or LAN/Tailscale Offload):**
   * **Local Sub-Mode:** Runs `SherpaOfflineTranscriber` using user-selected model (`Moonshine Tiny`, `Moonshine Base`, or `NeMo Parakeet TDT 0.6B int8`).
   * **Remote Sub-Mode:** If user enables Remote ASR Offload and target host is reachable, POSTs WAV/Opus chunk to any OpenAI-compatible `/v1/audio/transcriptions` endpoint over LAN/Tailscale, automatically falling back to local `SherpaOfflineTranscriber` on timeout (`3000ms` connect timeout) so zero utterances fail.

---

## 3. OS Conflict, Telephony & Smart Bluetooth State Machine

### 3.1 Zero-Permission Conflict Detection (`AudioConflictStateMachine`)
Do **NOT** declare `READ_PHONE_STATE` in `AndroidManifest.xml`. Arbitrate mic access cleanly using zero-permission Android APIs:

| Event / Signal | Detection API | Transition Target | Side Effect |
| :--- | :--- | :--- | :--- |
| User taps Start | UI / Tile / Notification Action | `LISTENING` | Acquire `PARTIAL_WAKE_LOCK`, open `AudioRecord` |
| VAD `prob >= 0.50` | `SileroVadProcessor` | `RECORDING_SPEECH` | Prepend 400ms pre-roll, accumulate PCM |
| Cellular or VoIP call starts | `AudioManager.OnModeChangedListener` (`MODE_IN_CALL`, `MODE_IN_COMMUNICATION`, `MODE_RINGTONE`) | `PAUSED_CALL` | Flush partial speech (>500ms), stop `AudioRecord`, release WakeLock, update notification |
| Camera / Recorder steals mic | `AudioRecordingCallback` (`isClientSilenced == true` while mode is `MODE_NORMAL`) | `PAUSED_MIC_CONFLICT` | Flush partial speech, release WakeLock, wait for unsilence |
| Call ends & mic unsilenced | `mode == MODE_NORMAL && !isClientSilenced` (debounce `500ms`) | `LISTENING` | Re-acquire WakeLock, re-init `AudioRecord`, resume VAD |
| System Mic Privacy Tile OFF | `AudioManager.ACTION_MICROPHONE_MUTE_CHANGED` (`isMicrophoneMute == true`) | `PAUSED_HW_MUTE` | Release WakeLock, surface warning on persistent notification |

### 3.2 Smart Bluetooth Earbud Routing (`MicSourcePolicy`)
* Modes: `PHONE_MIC_ONLY`, `PREFER_BLUETOOTH`, `SMART_AUTO` (default).
* In `SMART_AUTO`: Monitor `AudioDeviceCallback`. When `TYPE_BLE_HEADSET` (LE Audio) or `TYPE_BLUETOOTH_SCO` is connected **AND** `AudioManager.isMusicActive == false`, route input via `audioRecord.setPreferredDevice(btDevice)` (avoiding legacy `startBluetoothSco()`). If music/media playback starts (`AudioPlaybackCallback`), seamlessly switch `preferredDevice` back to internal mic so earbud stereo audio quality is never degraded.
* **Bluetooth Connect Automation (Android 16 Safe):** If capture is `IDLE` when a configured headset connects, post a high-priority heads-up notification with `[Start LocalMic]` PendingIntent action rather than attempting an illegal background FGS start.

---

## 4. `sherpa-onnx` Native Integration & Model Benchmark Lab

### 4.1 Build & JNI Thread-Safety Contract
* **No JitPack Source Builds:** `app/build.gradle.kts` includes `downloadSherpaAar` fetching official prebuilt `sherpa-onnx-2.0.3.aar` (`sha256: 4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50`) from `k2-fsa/sherpa-onnx` GitHub Releases into `app/libs/`, setting `ndk { abiFilters += listOf("arm64-v8a", "x86_64") }`. Never add a separate `com.microsoft.onnxruntime` Gradle dependency.
* **Native Heap & Concurrency Guard (`AsrEngineActor`):** Wrap `Vad` and `OfflineRecognizer` inside a single-threaded dispatcher (`Dispatchers.Default.limitedParallelism(1)`) protected by a `Mutex`. Explicitly invoke `.release()` on old native instances *only* after in-flight `decode()` completes before loading a new model.
* **`AudioChunkDecoder.kt`:** Uses `MediaExtractor` + `MediaCodec` + linear resampler (if needed) to decode `.ogg` or `.wav` files into `16000 Hz` mono `FloatArray` (`[-1.0f, 1.0f]`).

### 4.2 Models & In-App Benchmark Lab (`ModelLabScreen`)
* **Bundled in APK (`assets/models/`):**
  * `silero_vad.onnx` (~1.8 MB)
  * `sherpa-onnx-moonshine-tiny-en-int8` (~30-40 MB; extracted to `filesDir/models/` on first launch if version hash changed).
* **On-Demand Downloadable (`OkHttp` resumable download + SHA-256 check):**
  * `sherpa-onnx-moonshine-base-en-int8` (~95 MB)
  * `sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8` (~620 MB — full punctuation & capitalization)
* **Benchmark Runner:** Select a recorded test clip or any Pro Audio Vault entry and execute across all installed models sequentially. Persist and display: `Model Name`, `Audio Duration (s)`, `Decode Wall Time (ms)`, `RTF (Wall / Audio)`, `Native Heap Delta (MB)`, and `Diff View`.

---

## 5. Data Schema & Guaranteed Outbox (`Room` + `WorkManager`)

### 5.1 Core Room Entities (`CaptureDatabase`)
* **`TranscriptEntity`:**
  * `id: String` (UUIDv7 — time-ordered idempotency key)
  * `createdAtEpochMs: Long`, `durationMs: Long`
  * `text: String`, `cleanText: String`, `matchedPrefixRuleId: String?`
  * `captureMode: String`, `modelId: String`, `inferenceMs: Long`, `rtf: Float`
  * `audioVaultPath: String?`, `audioFormat: String?`, `audioBytes: Long?`
  * `routingStatus: String` (`LOCAL_ONLY`, `QUEUED`, `DELIVERED`, `FAILED`)
* **`PendingChunkEntity` (Eco Queue):** `id: String`, `createdAtEpochMs: Long`, `oggFilePath: String`, `durationMs: Long`, `retryCount: Int`.
* **`OutboxJobEntity` (Durable Routing Queue):** `jobId: String`, `utteranceId: String`, `destinationType: String` (`MARKDOWN_SAF`, `WEBHOOK_JSON`, `WEBHOOK_MULTIPART`, `INTENT_BROADCAST`), `payloadJson: String`, `attemptCount: Int`, `nextRetryEpochMs: Long`, `lastError: String?`.

### 5.2 Standard Outbound Webhook Payload (`localmic.capture.v1`)
~~~json
{
  "schema": "localmic.capture.v1",
  "utterance_id": "019363b4-7c10-7000-8a12-4f91a2c3d4e5",
  "captured_at": "2026-11-25T15:05:10.120Z",
  "duration_ms": 6420,
  "text": "Task: add regression test for opus decoder",
  "routed_body": "add regression test for opus decoder",
  "prefix_tag": "task",
  "engine": {
    "mode": "PERFORMANCE",
    "model": "parakeet-tdt-0.6b-v2-int8",
    "rtf": 0.09
  },
  "device": "Pixel 11 Pro"
}
~~~

---

## 6. Package Architecture

~~~text
org.localmic.app/
├── audio/
│   ├── CaptureForegroundService.kt   # API 36 FGS lifecycle, WakeLock, Notification
│   ├── AudioConflictStateMachine.kt  # OnModeChangedListener, AudioRecordingCallback, MicSourcePolicy
│   ├── SileroVadProcessor.kt         # 400ms pre-roll ring buffer, soft-split, 32ms framing
│   ├── OpusChunkEncoder.kt           # MediaCodec + MediaMuxer OGG/Opus 24kbps writer
│   ├── AudioChunkDecoder.kt          # MediaExtractor + MediaCodec -> 16kHz FloatArray
│   └── AudioVaultManager.kt          # Ephemeral cache vs Pro Vault persistence & LRU/TTL pruning
├── asr/
│   ├── Transcriber.kt                # suspend fun transcribe(pcm16k: FloatArray): TranscriptResult
│   ├── AsrEngineActor.kt             # Single-thread Mutex lifecycle guard for JNI pointers
│   ├── SherpaOfflineTranscriber.kt   # Moonshine & Parakeet TDT wrapper
│   ├── AndroidNativeTranscriber.kt   # Main-thread OnDeviceSpeechRecognizer + ParcelFileDescriptor pipe
│   ├── RemoteWhisperTranscriber.kt   # OpenAI-compatible /v1/audio/transcriptions LAN/Tailscale client
│   └── ModelManager.kt               # Asset unpacker, SHA-256 downloader, Benchmark runner
├── data/
│   ├── CaptureDatabase.kt            # Room DB (Transcript, PendingChunk, OutboxJob, RouteRule)
│   └── Workers.kt                    # EcoDrainWorker, OutboxDispatchWorker, AudioRetentionWorker
├── routing/
│   ├── RoutingEngine.kt              # Evaluates PrefixCommandParser & enqueues OutboxJobEntities
│   ├── PrefixCommandParser.kt        # Case-insensitive prefix stripping ("Task:", "Note:", etc.)
│   ├── MarkdownFolderDestination.kt  # Persistable SAF DocumentFile YYYY-MM-DD.md atomic appender
│   └── WebhookDestination.kt         # OkHttp localmic.capture.v1 JSON & multipart audio sender
├── billing/
│   └── EntitlementRepository.kt      # Interface implemented separately in src/oss and src/play
└── ui/
    ├── theme/BlueprintTheme.kt       # 0.dp elevation, 1.dp hairlines, 2.dp corners, monospace tokens
    ├── OnboardingScreen.kt           # Mic, Notification, Battery Unrestricted, & Consent setup
    ├── CaptureDashboardScreen.kt     # Telemetry header, Canvas VAD oscilloscope, 3-Mode matrix, feed
    ├── TranscriptFeedScreen.kt       # FTS4 search, ExoPlayer inline scrubber, Share, Re-transcribe
    ├── ModelLabScreen.kt             # Model downloads + side-by-side RTF/Heap/Diff benchmark
    └── RoutingSettingsScreen.kt      # Vault policy, SAF picker, Webhook/Server config, Pro paywall
~~~

---

## 7. Utilitarian Blueprint UI System
* **Surfaces & Geometry:** `0.dp` shadow/elevation everywhere. `1.dp` crisp hairline borders (`outlineVariant`), `2.dp` corner radius, exposed grid dividers separating telemetry cells. Zero gradients, blurs, or decorative illustrations.
* **Typography:** Monospaced technical telemetry (`JetBrains Mono` / `Typeface.MONOSPACE` with `tnum` tabular figures) for timestamps, `16kHz` indicators, live VAD probability (`0.00-1.00`), RTF (`0.08x`), and Vault MB usage; clean sans-serif for transcript copy.
* **Color Tokens:**
  * Dark (Default): `#0D0F12` canvas, `#14171D` panel, `#262B36` `1.dp` hairline, `#E6E8EC` primary ink, `#4C9AFF` signal blue, `#FF5630` active speech indicator, `#F59E0B` paused/conflict amber.
  * Light: `#F7F8FA` canvas, `#FFFFFF` panel, `#D8DCE6` `1.dp` hairline, `#111318` primary ink, `#0052CC` signal blue, `#D9381E` active speech indicator.
