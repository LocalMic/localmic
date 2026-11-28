<p align="center">
  <img src="site/assets/github-social-banner-1280x640.png" alt="LocalMic - All-day on-device Android voice capture & offline STT" width="100%">
</p>

# LocalMic (`org.localmic.app`)

**All-day local Android voice capture, offline speech-to-text, and durable workflow routing.**  
Zero cloud transcription fees. Zero user accounts. 100% on-device privacy.

- **Website:** [https://localmic.org](https://localmic.org)
- **Releases (FOSS APK):** [https://github.com/LocalMic/localmic/releases](https://github.com/LocalMic/localmic/releases)
- **Privacy Policy:** [https://localmic.org/privacy](https://localmic.org/privacy)
- **Target Android:** Android 13–16 (`minSdk = 33`, `targetSdk = 36`, `compileSdk = 37`)
- **Open-Core Flavors:**
  - `oss` (`org.localmic.app.oss`) - 100% FOSS build for GitHub Releases & F-Droid; zero proprietary SDKs, all Pro features unlocked out of the box.
  - `play` (`org.localmic.app`) - Google Play Store build; unlimited Free local capture/transcription + optional Google Play Billing v9.1.0 Pro unlock to support ongoing development.

---

## Key Capabilities

1. **Foreground Microphone Engine (`16 kHz` + `400 ms` Pre-Roll)**
   - User-initiated capture via Dashboard or Quick Settings Tile (`TileService.unlockAndRun`) with persistent status notification and 1-tap **Stop**.
   - Zero `READ_PHONE_STATE` permissions; automatically pauses during cellular calls, VoIP, or camera audio preemption (`AudioConflictStateMachine`) and releases WakeLocks immediately on pause.
2. **Three Smart Battery Modes**
   - **Eco:** Ultra-low battery batch capture using VAD-trimmed Opus chunks drained on charger/idle.
   - **Balanced:** Low-power on-device Android `SpeechRecognizer` fed via `ParcelFileDescriptor` pipe with automatic offline Moonshine fallback.
   - **Performance:** High-accuracy offline neural models via `sherpa-onnx` (`Moonshine Tiny/Base` & `Parakeet TDT 0.6B int8`) isolated inside a single-thread native actor.
3. **Instant Search, Audio Vault & Model Lab**
   - Room SQLite + FTS4 full-text transcript search, inline Media3 audio playback scrubber, `.md`/`.txt`/`.ogg` export, and side-by-side RTF/latency benchmarking in Model Lab.
4. **Durable Outbox Routing (`localmic.capture.v1`)**
   - Append daily `YYYY-MM-DD.md` notes directly to Obsidian / SAF folders (`ACTION_OPEN_DOCUMENT_TREE`), dispatch idempotent JSON/multipart webhooks (`OutboxDispatchWorker`), or broadcast `org.localmic.TRANSCRIPT_READY` intents.

---

## Building from Source

Requirements: JDK 17+ and Android SDK Platform 37 (`build-tools;37.0.0`).

```bash
# Build & test the 100% FOSS debug/release APKs (sherpa-onnx + bundled models fetched & SHA-256 verified automatically)
./gradlew assembleOssDebug testOssDebugUnitTest lintOssDebug
./gradlew assembleOssRelease

# Build the Google Play App Bundle
./gradlew bundlePlayRelease
```

If `play-signing.properties` (or `LOCALMIC_KEYSTORE_*` environment variables) is present, Gradle signs `assembleOssRelease` and `bundlePlayRelease` automatically; otherwise it produces unsigned artifacts cleanly for reproducible FOSS / F-Droid CI builds.

---

## License

Licensed under the [Apache License, Version 2.0](LICENSE). Copyright 2026 LienLogic Data LLC.
