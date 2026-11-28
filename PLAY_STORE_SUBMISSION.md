# LocalMic (`org.localmic.app`) — Google Play Store Submission Guide

## 1. Pre-Upload Verification Checklist
- [ ] **Play Console Account Type:** Verified **Organization** account (`LienLogic Data LLC` - bypasses the 14-day / 12-tester personal-account gate).
- [x] **Live Privacy Policy URL:** Published `PRIVACY.md` as a static HTML page at `https://localmic.org/privacy` (verified HTTP `200`, Cloudflare TLS, no login wall).
- [x] **Build Artifact:** Built & signed `app/build/outputs/bundle/playRelease/app-play-release.aab` via `./gradlew bundlePlayRelease` (`targetSdk = 36`, signed with 4096-bit RSA upload key `localmic_upload`, SHA-256 `3B:D7:19:F5:A6:57:B8:6D:15:44:3F:97:5F:39:47:50:E3:9F:A4:E7:32:99:AB:67:69:EB:55:24:76:6C:77:E9`; staged in `build/release-dist/`).
- [x] **Manifest Audit:** Confirmed `AndroidManifest.xml` in `playRelease` contains **NO** `READ_PHONE_STATE`, `PROCESS_OUTGOING_CALLS`, `CAPTURE_AUDIO_OUTPUT`, `SYSTEM_ALERT_WINDOW`, or `BIND_ACCESSIBILITY_SERVICE`.
- [ ] **Play Billing Products Active:** Create and activate SKUs in **Monetize -> Products** *before* uploading the `.aab` to Internal Testing so `BillingClient` resolves product details during review:
  - Subscription ID: `localmic_pro_sub` (Base plans: `monthly-499` at `$4.99/mo`, `annual-3900` at `$39.00/yr`)
  - One-time Product ID: `localmic_pro_lifetime` (`$59.00` non-consumable)

---

## 2. App Content -> Foreground Service Permissions (`FOREGROUND_SERVICE_MICROPHONE`)

Google Play requires both a written justification and a video link demonstrating user-initiated start, visible persistent notification, and user-initiated stop.

### 2.1 Console Form Selections
* **Permission:** `FOREGROUND_SERVICE_MICROPHONE`
* **Category Checkboxes to Select:**
  * `[x]` **Audio / Voice Recorder** (Primary)
  * `[x]` **Speech-to-text / Dictation / Transcription** (If listed separately in Console UI)

### 2.2 Copy-Paste Justification Text (Under 500 Characters)
> LocalMic is a user-initiated voice recorder and offline speech-to-text utility. Users explicitly tap Start Capture in the app or Quick Settings tile to record lectures, meetings, and personal voice notes while switching apps or locking their screen. Deferring or interrupting microphone capture would cause permanent loss of spoken audio. While recording, LocalMic displays a persistent foreground notification showing active mic status and a one-tap Stop button.

### 2.3 Required Demo Video Script (30-45 Seconds, Unlisted YouTube URL)
* **Live Unlisted YouTube Demo URL (Paste into Play Console FGS Form):** `https://youtu.be/f3K1QDfnW9Y` *(Shorts URL: `https://youtube.com/shorts/f3K1QDfnW9Y`)*
* **Local Master Video File:** `build/release-dist/foreground_service_microphone_demo_40s.mp4`

Recorded directly on Pixel 11 Pro (`Screen Recorder -> Show touches ON`) in portrait orientation with no edits or cuts:
1. **0:00-0:08 (Onboarding & Consent):** Launch LocalMic fresh, check the prominent **Local-Only Audio Processing & Recording Consent** box, tap **Agree & Continue**, and grant Android's system `RECORD_AUDIO` and `POST_NOTIFICATIONS` prompts.
2. **0:08-0:15 (User-Initiated Start):** On the main dashboard, tap **START CAPTURE** and speak clearly for 4 seconds so the live VAD waveform visibly reacts.
3. **0:15-0:25 (Background Execution & Notification Proof):** Swipe home to exit the app, then pull down the Android notification shade to clearly show:
   - Android's green top-right microphone privacy indicator dot, and
   - LocalMic's persistent notification (`LocalMic: Listening (Balanced Mode)`) with its **[STOP]** action button.
4. **0:25-0:33 (Core Value Proof):** Tap the notification to reopen LocalMic, showing your spoken sentence transcribed in the chronological feed.
5. **0:33-0:40 (Clean Termination):** Swipe down the notification shade (or use the dashboard toggle), tap **[STOP]**, and show the persistent notification and green mic dot disappearing immediately.

---

## 3. App Content -> Data Safety Form (Exact Answers)

Under Google Play's Data Safety definitions:
1. **On-device-only processing** (audio buffers, local SQLite transcripts, Pro Audio Vault files that never leave the user's phone) is **NOT** considered "data collection."
2. **User-initiated outbound transfers** (when a user manually shares a note via Android Share Sheet, selects a local SAF folder, or enters their own webhook URL after reading an in-app disclosure) are exempt from "data sharing" because developer servers never receive or route the payload.

### 3.1 Top-Level Questions
* **Does your app collect or share any of the required user data types?** -> Select **`No`** *(See Section 3.2 note below if Play Console's SDK scanner flags Play Billing).*
* **Privacy Policy URL:** `https://localmic.org/privacy`

### 3.2 Handling Automated Play Billing SDK Warnings (If Prompted)
Google Play Billing (`com.android.billingclient:billing-ktx:9.1.0`) processes payments inside the Google Play Store app rather than sending PII to a LocalMic backend. If Play Console's automated `.aab` scanner displays an advisory banner for `com.android.billingclient` and asks you to declare `Purchase history`:
1. Change top-level answer to **`Yes`**.
2. **Is all of the user data collected by your app encrypted in transit?** -> **`Yes`**
3. **Do you provide a way for users to request that their data is deleted?** -> Select **`No, my app does not allow users to create an account`** *(and check "Data is kept on-device / managed by Google Play purchase records")*.
4. Check **ONLY** `Financial info -> Purchase history`:
   - **Collected** (not Shared)
   - **Processed ephemerally?** -> `No` (managed by Google Play Billing entitlement cache)
   - **Required or Optional?** -> `Data collection is optional` (users can use the Free tier indefinitely without purchasing)
   - **Purpose:** `[x] App functionality` ONLY (leave Analytics, Advertising, Personalization unchecked).
5. Leave **Audio -> Voice or sound recordings** **UNCHECKED**—checking Audio tells Play Store shoppers that *you* upload their recordings to your servers, which contradicts your local-first architecture and triggers unnecessary privacy-badge warnings on your store listing.

---

## 4. Remaining "App Content" Declarations (Rapid Checklist)

| Play Console Section | Exact Selection | Notes |
| :--- | :--- | :--- |
| **App access** | `All functionality is available without special access` | Free capture works immediately; reviewers don't need login credentials. |
| **Ads** | `No, my app does not contain ads` | Removes "Contains ads" badge on Play Store. |
| **Content rating (IARC)** | Category: `Utility, Productivity, Communication, or Other` | Answer **`No`** to all violence, user-generated social sharing, and location prompts -> yields **Everyone / PEGI 3**. |
| **Target audience** | Select **`18 and over`** (or `16-17` + `18 and over`) | **CRITICAL:** Do **NOT** check `Under 13`. Selecting children's age brackets triggers Families Policy restrictions. |
| **Data deletion** | Not required (No account creation) | Confirmed because LocalMic has zero user accounts. |
| **Government apps** | `No` | Standard answer. |
| **Financial features** | `My app doesn't provide any financial features` | In-app subscriptions do not count as banking/financial services. |
| **Health apps** | `My app does not have any health features` | Standard answer. |
| **Advertising ID** | `No` | Confirm no `AD_ID` permission is merged by dependencies. |

---

## 5. Store Listing Guardrails (Anti-Rejection Copy Rules)

Google Play's automated policy bots scan your Title, Short Description, Full Description, and Screenshots for **Stalkerware / Spyware** and **Unauthorized Call Recording** keywords.

### BANNED Words in Store Listing & Screenshots
Never use: *"secret"*, *"hidden"*, *"stealth"*, *"spy"*, *"discreet surveillance"*, *"wiretap"*, *"record phone calls"*, *"call recorder"*, or *"monitor conversations without people knowing"*.

### Approved ASO Store Listing Copy
* **App Name (30 chars max):** `LocalMic: Offline Voice Notes` *(29 chars)*
* **Short Description (80 chars max):** `All-day local voice-to-text recorder. Zero cloud fees, 100% on-device privacy.` *(78 chars)*
* **Full Description Key Points:**
  - **100% On-Device Speech-to-Text:** Capture meetings, lectures, field notes, and daily thoughts directly on your phone's processor—no cloud servers, no account sign-ups, and no monthly minute caps.
  - **Three Smart Battery Modes:** Switch between Eco (ultra-low battery batch capture), Balanced (low-power Tensor speech recognition), and Performance (high-accuracy offline neural models).
  - **Transparent & Respectful Capture:** Always displays a clear active recording notification with one-tap stop controls, and automatically pauses during phone or video calls.
  - **Pro Workflow Routing (Optional):** Automatically append daily Markdown files to Obsidian/local folders, retain raw audio in your local vault, or trigger custom webhooks to your favorite productivity tools.
