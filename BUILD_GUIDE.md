# LocalMic (`org.localmic.app`) — Master Build Guide & File Index

## 1. Project Snapshot (Canonical Decisions)
- **Brand & Domain:** LocalMic (`localmic.org`, standalone project)
- **Package ID:** `org.localmic.app` (`play` flavor) / `org.localmic.app.oss` (`oss` flavor)
- **Core Proposition:** All-day local Android voice capture + offline STT (`sherpa-onnx` Moonshine / Parakeet + Pixel Tensor native STT) with zero cloud subscriptions.
- **Monetization ($0 Server Cost):** Free unlimited local capture/STT. Paid Pro tier ($4.99/mo, $39/yr, $59 lifetime via Play Billing v9.1.0) unlocks the Raw Audio Vault, silent Markdown SAF folder append, durable Outbox webhooks (`localmic.capture.v1`), voice-prefix routing, and hardware/battery automations.
- **Design System:** Utilitarian architectural blueprint (`0.dp` elevation, `1.dp` hairlines, tabular monospace metrics, dark `#0D0F12` default canvas).

---

## 2. Canonical File Inventory & When Each File Is Used

### Group A: Agent Brain & Root Config (Day 1 — Before Phase 1)
| File Path | Role | When Used |
| :--- | :--- | :--- |
| `AGENTS.md` | Standing guardrails (`compileSdk = 37` / `targetSdk = 36` FGS rules, JNI Mutex safety, no `READ_PHONE_STATE`, Blueprint UI bans) | Auto-loaded by Antigravity on every prompt |
| `SPEC.md` (v2.1) | Full architecture, state machine table, Room schemas, package tree, webhook JSON schema | Read by Antigravity across Phases 1-5 |
| `TASKS.md` (v2.1) | 5-phase checklist with mandatory Gradle/test verification gates | Checked off sequentially Phase 1 -> Phase 5 |
| `.gitignore` | Blocks `app/libs/*.aar`, unpacked `.onnx` models, `build/`, and signing keystores | Before `git init` |

### Group B: Locked Gradle & R8 Toolchain (Day 1 — Phase 1 Turn 1)
| File Path | Role | When Used |
| :--- | :--- | :--- |
| `settings.gradle.kts` | Configures Google + Maven Central repos for `localmic-android` | Phase 1 Gradle sync |
| `build.gradle.kts` | Root plugin declarations (AGP 9.5 built-in Kotlin, Compose, Serialization, KSP, Room) | Phase 1 Gradle sync |
| `gradle.properties` | Enables AndroidX, non-transitive R classes, configuration cache, and 4GB JVM heap | Phase 1 Gradle sync |
| `gradle/libs.versions.toml` | Pins exact versions (`compileSdk = 37`, `targetSdk = 36`, Billing `9.1.0`, Compose BOM `2026.09.00`) | Phase 1-5 builds |
| `app/build.gradle.kts` | Defines `oss`/`play` flavors + SHA-256 verified `downloadSherpaAar` (`sherpa-onnx-2.0.3.aar`) | Phase 1-5 builds |
| `app/proguard-rules.pro` | Protects `com.k2fsa.sherpa.onnx.**` JNI fields & `kotlinx.serialization` DTOs in R8 Full Mode | Phase 5 release shrinking |

### Group C: Flat Blueprint Launcher Icons (Included Day 1)
| File Path | Role | When Used |
| :--- | :--- | :--- |
| `app/src/main/res/drawable/ic_launcher_background.xml` | `#0D0F12` dark canvas + `#1A202C` orthogonal grid | Phase 1 / Phase 3 UI |
| `app/src/main/res/drawable/ic_launcher_foreground.xml` | Schematic condenser mic + `#4C9AFF` brackets + `#FF5630` pip | Phase 1 / Phase 3 UI |
| `app/src/main/res/drawable/ic_launcher_monochrome.xml` | Single-color vector for Android themed icons | Phase 1 / Phase 3 UI |
| `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` | Adaptive icon manifest binding | Phase 1 / Phase 3 UI |
| `app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml` | Round adaptive icon manifest binding | Phase 1 / Phase 3 UI |

### Group D: Legal, Onboarding & Store Launch (Phase 3 & Phase 5)
| File Path | Role | When Used |
| :--- | :--- | :--- |
| `PRIVACY.md` | Public policy for `localmic.org/privacy` + first-launch consent checkbox text | Phase 3 (`OnboardingScreen.kt`) & Phase 5 |
| `PLAY_STORE_SUBMISSION.md` | Exact Data Safety answers, `FOREGROUND_SERVICE_MICROPHONE` text, 40s video script, ASO copy | Phase 5 Play Console upload |

---

## 3. Step-by-Step Execution Playbook

### Step 0: Local Mac Pre-Flight (2 Minutes)
1. Confirm JDK 17 or 21 (`java -version`) and Android SDK Platform 37 (`$HOME/Library/Android/sdk`).
2. Verify `local.properties` contains `sdk.dir=/Users/<your-username>/Library/Android/sdk`.
3. Pair Pixel 11 Pro via Wireless Debugging (`adb pair` / `adb connect`).

### Step 1: Phase 1 in Antigravity (Audio Service & Conflict State Machine)
- **Mode:** Fast / Execution mode (all architectural planning is already complete).
- **Prompt:**
  > "Read AGENTS.md, SPEC.md, and TASKS.md carefully. The Gradle build files, ProGuard rules, adaptive icons, and PRIVACY.md are already locked—do NOT downgrade AGP 9.5 built-in Kotlin, alter libs.versions.toml, or add com.microsoft.onnxruntime. Execute Phase 1 from TASKS.md completely: scaffold the Gradle wrapper if missing, package structure under org.localmic.app (plus src/oss and src/play source sets), AndroidManifest.xml, AudioConflictStateMachine.kt (zero READ_PHONE_STATE; use OnModeChangedListener, AudioRecordingCallback, MicSourcePolicy, and mute broadcasts), CaptureForegroundService.kt (16kHz VOICE_RECOGNITION, 2048-sample reads, setPrivacySensitive(false), strict localmic:AudioCaptureLock WakeLock discipline), and thorough unit tests. Run ./gradlew assembleOssDebug assemblePlayDebug testOssDebugUnitTest lintOssDebug and fix all warnings before stopping at Verification Gate 1."

### Step 2: Phase 2 in Antigravity (Silero VAD, Opus Codec & ASR Engines)
- Download `silero_vad.onnx` and `sherpa-onnx-moonshine-tiny-en-quantized` into `app/src/main/assets/models/`.
- **Prompt:**
  > "Execute Phase 2 from TASKS.md: implement `ModelManager.kt` asset extraction, `SileroVadProcessor.kt` (400ms pre-roll + soft-split), `OpusChunkEncoder.kt`, `AudioChunkDecoder.kt`, `AsrEngineActor.kt`, `SherpaOfflineTranscriber.kt`, `AndroidNativeTranscriber.kt` (Main-thread `ParcelFileDescriptor` pipe), and `AudioVaultManager.kt`. Verify with round-trip encode/decode/ASR tests."

### Step 3: Phase 3 in Antigravity (Blueprint Compose UI & Model Lab)
- **Prompt:**
  > "Execute Phase 3 from TASKS.md: build `BlueprintTheme.kt`, `OnboardingScreen.kt` (using the prominent consent text in `PRIVACY.md`), `CaptureDashboardScreen.kt` (live VAD oscilloscope), `TranscriptFeedScreen.kt` (FTS4 + inline audio scrubber), `ModelLabScreen.kt` (RTF/latency benchmark), and the Quick Settings `TileService`."

### Step 4: Phase 4 in Antigravity (Durable Outbox, Obsidian SAF & Webhooks)
- **Prompt:**
  > "Execute Phase 4 from TASKS.md: implement `PrefixCommandParser.kt`, `RoutingEngine.kt`, `MarkdownFolderDestination.kt` (persistable SAF `YYYY-MM-DD.md`), `WebhookDestination.kt` (`localmic.capture.v1`), `RemoteWhisperTranscriber.kt`, and `RoutingSettingsScreen.kt`. Verify offline queueing and chronological flush order."

### Step 5: Phase 5 in Antigravity (Billing Split & Play Store Release)
- **Prompt:**
  > "Execute Phase 5 from TASKS.md: implement `OssEntitlementRepository` in `src/oss` and `PlayBillingEntitlementRepository` (Google Play Billing v9.1.0) in `src/play`, verify `AudioRetentionWorker.kt`, and run `./gradlew assembleOssRelease bundlePlayRelease`."
- Follow `PLAY_STORE_SUBMISSION.md` to record the 40-second Pixel screen capture and submit `app-play-release.aab`.
