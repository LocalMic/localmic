# Privacy Policy for LocalMic

**Effective Date:** November 28, 2026  
**Application:** LocalMic (`org.localmic.app` and `org.localmic.app.oss`)  
**Developer:** [INSERT LEGAL ENTITY OR DEVELOPER NAME]  
**Privacy Contact:** privacy@localmic.org  

## 1. Core Local-First Guarantee
LocalMic is an on-device voice capture and transcription application. **We do not operate cloud transcription servers, user accounts, analytics trackers, or advertising SDKs.** We never collect, upload, store, sell, or have access to your microphone audio, voice recordings, or transcripts on developer-controlled servers.

## 2. Permissions & Data Processed On-Device
* **Microphone Audio (`android.permission.RECORD_AUDIO` & `FOREGROUND_SERVICE_MICROPHONE`):** LocalMic accesses your device microphone (or connected Bluetooth headset) only when you explicitly start a capture session via the app interface, Quick Settings tile, or notification action. While active, Android displays a persistent foreground notification with a one-tap **Stop** button.
* **Local Speech-to-Text Processing:** Audio is processed locally on your device in RAM and local app storage using embedded speech-activity detection (Silero VAD) and offline speech recognition models (`sherpa-onnx` or Android's built-in on-device speech recognizer).
* **No Call Recording:** LocalMic does not record cellular phone calls or VoIP calls and automatically pauses microphone capture whenever another call or camera app claims audio priority.

## 3. Data Storage, Retention, and Deletion Controls
All transcripts and optional audio files remain strictly on your device unless you configure an external destination:
* **Free Tier (Ephemeral Audio):** Temporary speech audio buffers are deleted from local cache immediately after on-device transcription completes. Only text transcripts are stored in your local SQLite database.
* **Pro Audio Vault (Optional Local Retention):** If you enable the Raw Audio Vault, VAD-trimmed `.ogg` or `.wav` clips are stored exclusively in private app storage on your device according to your chosen retention window (`7 days`, `30 days`, `90 days`, or custom storage cap) and automatically pruned thereafter.
* **How to Delete Your Data:** Because we hold zero data on external servers, you have immediate 100% deletion control on your device at any time by:
  1. Deleting individual transcripts or audio clips inside LocalMic,
  2. Tapping **Settings -> Clear All Transcripts & Audio Vault** inside LocalMic, or
  3. Uninstalling LocalMic or clearing App Storage in Android Settings.

## 4. User-Configured Outbound Routing (Optional)
If you configure optional routing features—such as appending Markdown files to a local folder (`ACTION_OPEN_DOCUMENT_TREE`), sending transcripts to an Android app via Intent, or posting JSON/audio payloads to a user-supplied Webhook or custom local/Tailscale server—data is transmitted **directly from your device to the endpoint you specify** (over HTTPS where configured). Developer servers never act as an intermediary. Anything sent to a third-party service (such as Zapier, Make, Slack, or Notion) is governed by that service's privacy policy.

## 5. Third-Party SDKs & Distribution Channels
* **FOSS Build (`org.localmic.app.oss`):** Contains zero proprietary or third-party network SDKs. Network access (`INTERNET`) is used solely when you manually download open-source speech models from GitHub/Hugging Face or configure your own outbound webhooks.
* **Google Play Store Build (`org.localmic.app`):** Includes the official **Google Play Billing Library** (`com.android.billingclient`) solely to process and verify optional Pro subscriptions or one-time unlocks on-device through Google Play. Payment details are handled directly by Google Play under the [Google Privacy Policy](https://policies.google.com/privacy); we never receive your credit card or billing address.

## 6. Children's Privacy
LocalMic is a general-audience productivity utility not directed at children under 13, and we do not knowingly collect personal information from anyone, including children.

## 7. Recording Law Responsibility
Recording conversations may require the consent of one or all participants depending on your local jurisdiction. Users are solely responsible for complying with applicable federal, state, and local recording and consent laws when operating LocalMic.

## 8. Contact Us
For privacy questions or inquiries regarding LocalMic, contact **[INSERT LEGAL ENTITY OR DEVELOPER NAME]** at **privacy@localmic.org**.

---

## Appendix: In-App First-Launch Prominent Consent Copy (For `OnboardingScreen.kt`)
Wire behind an explicit checkbox + affirmative **"Agree & Continue"** button before requesting `RECORD_AUDIO`:

> **Local-Only Audio Processing & Recording Consent**  
> LocalMic captures microphone audio in the background only when you start a session, displaying a persistent notification while active. All speech detection and transcription happen locally on your device—no audio or text is ever sent to LocalMic servers. You are responsible for obtaining any required consent from others before recording conversations in your jurisdiction.
