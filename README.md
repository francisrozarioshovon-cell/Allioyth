<div align="center">

# 📱 Allioyth

**Self-Hosted Native Android Notification Bridge, Media Forwarder & Telegram Remote Control Hub**

[![Version](https://img.shields.io/badge/version-v1.4.2-7c3aed?style=for-the-badge)](https://github.com/francisrozarioshovon-cell/Allioyth/releases/latest)
[![Android](https://img.shields.io/badge/Android-9.0%20--%2016%20(API%2028%2B)-3ddc84?style=for-the-badge&logo=android&logoColor=white)](app/build.gradle.kts)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9%20%7C%20JVM%2017-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](app/build.gradle.kts)
[![License](https://img.shields.io/badge/License-MIT-blue?style=for-the-badge)](LICENSE)
[![Zero Root](https://img.shields.io/badge/Root%20%2F%20Shizuku-Not%20Required-10b981?style=for-the-badge)](#why-zero-root--banking-app-safe)
[![Educational Use](https://img.shields.io/badge/Purpose-Educational%20%26%20Personal%20Only-f59e0b?style=for-the-badge)](#%EF%B8%8F-disclaimer--educational-purpose-only)

[Download Latest APK](https://github.com/francisrozarioshovon-cell/Allioyth/releases/latest) · [Bangla PDF Manual](https://github.com/francisrozarioshovon-cell/Allioyth/releases/latest) · [UI Showcase](#-ui-showcase) · [Setup Guide](#-step-by-step-setup-guide) · [Bot Commands](#-telegram-bot-command-reference) · [Build From Source](#%EF%B8%8F-building-from-source)

</div>

---

> [!CAUTION]
> ### ⚠️ Disclaimer — Educational & Personal Use Only
> **Allioyth is published strictly for educational purposes and personal device management.**
>
> - This project demonstrates standard Android architecture concepts including `NotificationListenerService`, `RemoteInput` inline replies, `EncryptedSharedPreferences`, SQLite offline retry queues, `WorkManager` self-healing watchdogs, and direct HTTPS communication with the Telegram Bot API.
> - **You may only install and operate this software on devices that you personally own and control** (for example, forwarding OTPs, calls, and messages from your own spare/secondary SIM phone to your own private Telegram chat).
> - **Unauthorized use is strictly prohibited.** Installing this software on another person's device without their explicit, informed consent may violate privacy, wiretapping, and computer misuse laws in your jurisdiction.
> - The authors and contributors assume **no liability** for any misuse, data loss, carrier charges, or legal consequences arising from the use or modification of this software. See [LICENSE](LICENSE) and [SECURITY.md](SECURITY.md).

---

## ✨ What Is Allioyth?

If you carry a primary smartphone while keeping a **spare/secondary Android phone** at home or in a bag (for a local SIM, banking OTPs, dual-SIM calls, or WhatsApp), **Allioyth** turns that secondary phone into a clean, self-hosted **Telegram bridge**:

- Every **OTP, bank alert, SMS, missed call, and messaging notification** arrives in your **own private Telegram chat** as a richly formatted card.
- **Playable WhatsApp voice notes** (`.opus`), **photos**, and **PDFs** are forwarded directly into Telegram — with optional **Groq Whisper** / **Gemini Flash** Bangla + English transcription and auto-translation.
- **Swipe-reply** to any forwarded WhatsApp, Messenger, or SMS card right from Telegram (with **text or voice notes!**) to reply natively on the spare phone via Android `RemoteInput`.
- Control your spare phone remotely with **`/menu`**, check battery/temperature/RAM/storage, pull recent calls, request GPS location, ring a misplaced phone loudly, lock the screen, or trigger verified **OTA app updates**.
- **100% self-hosted & direct:** No cloud relay server, no subscription, no analytics, **no root, no Shizuku, and no Accessibility Service**.

---

## 📸 UI Showcase

### 1. Allioyth Android App — Obsidian-Violet Dashboard & PIN/Biometric Vault
*Live bridge status, one-tap permission checklist, visual per-app VIP/Mute filter, encrypted `.allioyth` config backup, and PBKDF2 PIN + Biometric lock screen.*

![Allioyth App Dashboard and PIN Vault](docs/images/app-dashboard-vault.jpg)

### 2. Rich Telegram Notification Cards
*Instant OTP Spotlight with Dual-SIM carrier badges, Bangla + English auto-translation, 1-tap inline Mute/Unmute buttons, WhatsApp media cards, Google Contacts caller resolution, and battery overheat warnings.*

![Allioyth Telegram Notification Cards](docs/images/telegram-cards-ui.jpg)

### 3. Interactive Telegram Control Panel (`/menu`) & GPS Location Card (`/loc`)
*14-button remote control deck directly inside your private Telegram chat, complete with one-tap status, call logs, GPS map link, loud finder ring, remote lock, and OTA update controls.*

![Allioyth Telegram Control Panel and Location Card](docs/images/telegram-control-panel.jpg)

---

## 🏗️ System Architecture

Allioyth runs completely on your secondary Android phone and talks **directly** to Telegram's official Bot API over HTTPS — there is no middleman backend.

```mermaid
flowchart LR
    subgraph Phone["📱 Your Secondary Android Phone (Allioyth v1.4.2)"]
        NLS["AllioythNotificationListener<br/>(NotificationListenerService)"]
        CALL["CallStateReceiver<br/>(Missed Calls & Contacts)"]
        ENG["AllioythEngine<br/>(Classifier · OTP · Media · AI)"]
        DB[("SQLite Queue &<br/>Dead-Letter Store")]
        CORE["AllioythCoreService<br/>(Bot Long-Poller & Scheduler)"]
        WD["AllioythWatchdogWorker<br/>(15-min Self-Healing Check)"]
        VAULT["EncryptedSharedPreferences<br/>(AES-256-GCM + PIN Vault)"]
        OTA["AppUpdateManager<br/>(SHA-256 Verified OTA)"]

        NLS --> ENG
        CALL --> ENG
        ENG <--> DB
        CORE <--> ENG
        WD -. keeps alive .-> CORE
        VAULT -. secures secrets .-> ENG
        OTA -. updates .-> CORE
    end

    TG["✈️ Telegram Bot API<br/>(api.telegram.org)"]
    AI["🤖 Optional AI APIs<br/>(Groq Whisper / Gemini Flash)"]
    USER["📲 Your Primary Phone<br/>(Private Telegram Chat)"]

    ENG -- "HTTPS Cards, Voice, Photos & PDFs" --> TG
    ENG -. "Optional Transcription / Translation" .-> AI
    TG <--> USER
    TG -- "Commands (/menu, /sms, /loc) & Swipe-Replies" --> CORE
```

---

## 🚀 Key Features

| Category | Features |
| :--- | :--- |
| **Smart Notification Forwarding** | • **OTP & Bank Spotlight:** Automatically detects banking alerts and 4–8 digit OTP codes, surfacing them in copy-friendly `<code>` blocks that bypass Quiet Hours.<br>• **Dual-SIM Awareness:** Displays active SIM carrier badge on SMS/banking cards.<br>• **Google Contacts Resolution:** Replaces vague `"Unknown"` senders with the real phone number or saved Google Contact name (with optional Truecaller `/lookup`).<br>• **Visual App Filter Picker:** Pick per-app **VIP** (always forward) or **Muted** (always drop) rules, plus custom VIP/Mute regex.<br>• **1-Tap Card Mute:** Tap **🔇 Mute** directly underneath any noisy Telegram card (and toggle back with **🔔 Unmute**). |
| **WhatsApp Media & AI Audio** | • **Playable Voice Notes (`.opus`):** Streams WhatsApp voice notes directly as playable Telegram audio across Android 9–16 (supports legacy storage, `Private/` folders, and `MediaStore` fallback).<br>• **Photos & PDFs:** Forwards incoming WhatsApp images and PDF documents automatically.<br>• **AI Voice-to-Text (Optional):** Transcribe Bangla & English voice notes via **Groq Whisper (`whisper-large-v3-turbo`)** with automatic **Gemini Flash** fallback.<br>• **Auto-Translate (`/translate`):** Optional Gemini-powered instant English translation appended under non-English messages. |
| **2-Way Replies & Outbound SMS** | • **Swipe-Reply (Text & Voice!):** Swipe-reply to any forwarded WhatsApp, Messenger, or SMS card in Telegram — send text or even a Telegram voice note (transcribed via Groq/Gemini) to reply natively via Android `RemoteInput`.<br>• **Send Fresh SMS (`/sms`):** Send an SMS from your spare SIM to any phone number or saved Google Contact name directly from Telegram.<br>• **Smart Away Mode (`/away`):** Auto-reply once per sender with your custom away message while you are unreachable.<br>• **WhatsApp Satellite Mode:** Optional bridge for authorized WhatsApp senders. |
| **Device Health, Safety & Anti-Loss** | • **Battery & Thermal Guard:** Automatic alerts for **Overheat** (configurable °C limit), **90% Charge Full**, **15% Low Battery**, and **5% SOS** with last known GPS coordinates.<br>• **Remote Control (`/menu`):** Battery/temp/RAM/storage telemetry, last 5 calls, GPS location map card, loud finder ring (`/ring` & `/stopring`), and Device Admin screen lock (`/lock`).<br>• **Offline Retry Queue + Watchdog:** SQLite queue preserves every notification during Wi-Fi/data outages and flushes automatically on reconnect; 15-minute `WorkManager` watchdog restarts services automatically. |
| **Security & Native OTA Updates** | • **PIN + Biometric Vault:** Salted `PBKDF2WithHmacSHA256` PIN lock with configurable background auto-lock and fingerprint/face unlock.<br>• **Encrypted Storage & Backups:** Secrets stored in `EncryptedSharedPreferences` (`AES-256-GCM`); export/import full settings as passphrase-encrypted `.allioyth` files.<br>• **Native OTA Auto-Updater:** Checks `version.json` for new releases, verifies `SHA-256`, pops up an in-app update dialog, and supports remote `/update` and `/update now` from Telegram while preserving all settings and PIN. |

### Why Zero Root & Banking-App Safe?
Many Android automation tools require **Root**, **Shizuku**, or **Accessibility Services**, which frequently trigger security warnings or blocks in mobile banking apps. Allioyth deliberately uses **only standard Android APIs** (`NotificationListenerService`, `ForegroundService`, `WorkManager`, `TelephonyManager`, and optional `DeviceAdminReceiver`) so banking apps remain unaffected.

---

## 🤖 Telegram Bot Command Reference

Send any command directly to your own private bot chat (or tap `/menu` for buttons):

| Command | Arguments / Usage | Description |
| :--- | :--- | :--- |
| `/menu` | — | Opens the 14-button interactive **Allioyth Control Panel**. |
| `/help` | — | Displays the compact command cheat sheet inside Telegram. |
| `/ping` | — | Quick liveness check with version and local device timestamp. |
| `/status` | — | Reports battery %, charging source, temperature, SIM, free RAM, storage, Quiet/Away/Translate flags, and queue counts. |
| `/missed` | — | Lists the last 5 calls resolved against Google Contacts. |
| `/sms` | `/sms <number_or_name> <text>` | Sends a fresh SMS from the secondary phone's SIM (resolves contact names automatically). |
| `/reply` | `/reply <text>` | Replies to the latest replyable notification *(tip: you can also swipe-reply with text or a voice message directly on any card!)*. |
| `/away` | `/away on <msg>` · `/away off` | Toggles Smart Away auto-reply or sets a custom away message. |
| `/translate` | `/translate on\|off` | Toggles Gemini auto-translation to English on forwarded cards. |
| `/voice` | — | Fetches, plays, and optionally transcribes the latest WhatsApp voice note from storage. |
| `/lookup` | `/lookup <phone_number>` | Looks up a phone number via Google Contacts and (if configured) Truecaller. |
| `/loc` | — | Fetches GPS/network coordinates and returns a clickable Google Maps location card. |
| `/ring` / `/stopring` | — | Plays a loud alarm ringtone on the phone to help locate it, and stops the ring. |
| `/lock` | — | Immediately locks the phone screen *(requires optional Device Admin permission)*. |
| `/quiet` | `/quiet on\|off` | Toggles Smart Quiet Hours (OTPs, banks, VIPs, and calls still bypass Quiet Hours). |
| `/mute` / `/unmute` | `/mute <app_or_name>` | Adds or removes an app/sender filter rule immediately. |
| `/cleanup` | `/cleanup [days]` | Scans and cleans old WhatsApp media files to free up storage on low-capacity phones. |
| `/health` | — | Runs a self-diagnostic health report (listener binding, queue status, API status). |
| `/flush` | — | Immediately flushes any queued offline notifications. |
| `/update` | `/update` · `/update now` | Checks for a newer Allioyth release via `version.json`, verifies SHA-256, and downloads/prompts installation. |

---

## 📋 Step-by-Step Setup Guide

> **Prefer a visual Bangla walkthrough?** Download **`Allioyth_v1.3_Bangla_Manual.pdf`** (8-page illustrated guide with diagrams) from the [Latest GitHub Release](https://github.com/francisrozarioshovon-cell/Allioyth/releases/latest).

### Step 1: Create Your Private Telegram Bot & Find Your Chat ID

1. Open Telegram and message **[@BotFather](https://t.me/BotFather)**:
   - Send `/newbot`, choose a display name (e.g., `My Spare Phone`), and a username ending in `bot`.
   - Copy the **HTTP API Bot Token** (looks like `123456789:ABCdef...`).
2. Open your new bot's chat and tap **Start** (required so Telegram allows the bot to message you).
3. Message **[@userinfobot](https://t.me/userinfobot)** (or [@RawDataBot](https://t.me/RawDataBot)) to copy your numeric **Chat ID** (e.g., `987654321`).

### Step 2: Install Allioyth APK

1. Download **`Allioyth-v1.4.2.apk`** from the [Releases](https://github.com/francisrozarioshovon-cell/Allioyth/releases/latest) page onto your secondary Android phone (Android 9.0–16).
2. Enable **"Install unknown apps"** for your browser or file manager if prompted, then install.
3. Open **Allioyth** and create your **4–8 digit Vault PIN** (you can optionally enable Fingerprint/Biometric unlock in Settings).

### Step 3: Configure Bot Credentials

1. Open the **Settings** tab inside Allioyth.
2. Paste your **Telegram Bot Token** and **Telegram Chat ID**.
3. Give the phone a friendly **Device Name** (e.g., `Spare-SIM-Phone`).
4. Tap **Save** and press **Send Test Card** on the Home tab — you should receive a live confirmation card in Telegram within seconds!

### Step 4: Grant Required Android Permissions

On the **Home** tab, Allioyth displays a live checklist of permissions. Grant only what you want to use:

| Permission | Required For | Optional? |
| :--- | :--- | :---: |
| **Notification Access** (`BIND_NOTIFICATION_LISTENER_SERVICE`) | Core notification forwarding, OTP detection, 2-way swipe-reply | Required |
| **Ignore Battery Optimizations** | Keeping the background bridge alive 24/7 | Strongly Recommended |
| **Contacts, Phone & Call Log** | Showing real contact names instead of `"Unknown"` & `/missed` | Recommended |
| **Send SMS** | Outbound `/sms <number_or_name> <text>` from Telegram | Optional |
| **Location** | `/loc` command & 5% Low-Battery SOS coordinates | Optional |
| **Media / All Files Access** | Forwarding WhatsApp voice notes, photos, PDFs & `/cleanup` | Optional |
| **Install Unknown Apps** | In-app & `/update now` OTA upgrades | Optional |
| **Device Admin** | Remote `/lock` screen lock command | Optional |

### Step 5: Keep Allioyth Alive on Aggressive OEMs (Huawei EMUI / Realme ColorOS / Xiaomi MIUI)

Many budget/secondary Android phones aggressively kill background apps. Follow the quick steps for your OEM:

- **Huawei / Honor (EMUI 9–12):** `Settings → Battery → App launch` → find **Allioyth** → switch from *Manage automatically* to **Manage manually** → enable **Auto-launch**, **Secondary launch**, and **Run in background**.
- **Realme / Oppo / OnePlus (ColorOS / OxygenOS):** `App Info → Battery usage` → enable **Allow background activity** and **Allow auto-launch**; lock Allioyth in Recents.
- **Xiaomi / Redmi / Poco (MIUI / HyperOS):** `App Info → Autostart` (ON) + `Battery saver → No restrictions`.
- **Samsung (One UI):** `Battery → Background usage limits → Never sleeping apps` → add **Allioyth**.

### Step 6: Optional AI & Lookup API Keys (All Free-Tier Friendly)

Inside **Settings**, you can optionally add:
- **Groq API Key** ([console.groq.com](https://console.groq.com)): Ultra-fast **Whisper `large-v3-turbo`** voice note transcription (Bangla + English).
- **Google Gemini API Key** ([aistudio.google.com](https://aistudio.google.com)): Fallback voice transcription, voice summarization, and `/translate` English auto-translation.
- **Truecaller Installation ID** *(optional)*: Enables `/lookup <number>` caller enrichment when a number is not in Google Contacts.

---

## 🛠️ Building From Source

### Prerequisites
- **JDK 17**
- **Android SDK** with **API 35** (`compileSdk = 35`, `minSdk = 28`, `targetSdk = 35`)
- **Gradle 8.x** (or Android Studio Ladybug+)

### Clone, Test & Build

```bash
git clone https://github.com/francisrozarioshovon-cell/Allioyth.git
cd Allioyth

# Point Gradle to your local Android SDK (local.properties is git-ignored)
echo "sdk.dir=/path/to/android-sdk" > local.properties

# Run all 21 JUnit tests (OTP parser, classifier, encryption, OTA manifest, cards)
gradle testDebugUnitTest --no-daemon

# Build a debug APK
gradle assembleDebug --no-daemon
```

### Signed Release Builds (Optional)

Release signing reads environment variables so **no keystore or password ever touches source control**. If unset, `assembleRelease` safely falls back to debug signing.

```bash
export ALLIOYTH_KEYSTORE_PATH="/path/to/your-release.jks"
export ALLIOYTH_KS_PASS="your-keystore-password"
export ALLIOYTH_KEY_ALIAS="allioyth"
export ALLIOYTH_KEY_PASS="your-key-password"

gradle assembleRelease --no-daemon
```

> **Forking & Self-Hosting OTA Updates:** If you build with your own signing key, fork this repository, update `DEFAULT_MANIFEST_URL` in [`AppUpdateManager.kt`](app/src/main/java/com/allioyth/forward/update/AppUpdateManager.kt) (or paste your custom manifest URL inside **Settings → Update Manifest URL**), and host your own `version.json` with your APK URL and `sha256`.

---

## 🗂️ Project Structure

```text
Allioyth/
├── app/
│   ├── build.gradle.kts                      # Android SDK 35, Kotlin 1.9, ProGuard & env-var release signing
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml           # Permissions, NotificationListener, CoreService, FileProvider
│       │   └── java/com/allioyth/forward/
│       │       ├── AllioythApp.kt            # Application entry & WorkManager watchdog bootstrap
│       │       ├── data/
│       │       │   ├── AllioythDb.kt         # SQLite offline retry queue, dead-letter store & activity logs
│       │       │   └── ConfigStore.kt        # AES-256-GCM EncryptedSharedPreferences + JSON import/export
│       │       ├── engine/
│       │       │   ├── AllioythEngine.kt     # Core forwarding, media pipeline, bot commands & telemetry
│       │       │   ├── CardFormatter.kt      # Rich Telegram HTML card templates & inline keyboards
│       │       │   ├── ContactsHelper.kt     # Google Contacts, CallLog, Dual-SIM & WhatsApp media scanner
│       │       │   ├── NotificationClassifier.kt # OTP/Bank detection, VIP/Mute rules & Quiet Hours
│       │       │   ├── ReplyRegistry.kt      # RemoteInput cache for 2-way Telegram swipe-reply
│       │       │   └── TelegramApi.kt        # OkHttp Telegram Bot API, Groq Whisper & Gemini clients
│       │       ├── receiver/Receivers.kt     # BootReceiver, CallStateReceiver, AllioythDeviceAdmin
│       │       ├── security/
│       │       │   ├── ConfigBackupCrypto.kt # PBKDF2 + AES-256-GCM encrypted .allioyth backup engine
│       │       │   └── PinManager.kt         # Salted PBKDF2 PIN hash & lock state
│       │       ├── service/
│       │       │   ├── AllioythCoreService.kt        # Persistent foreground service & Telegram poller
│       │       │   ├── AllioythNotificationListener.kt # NotificationListenerService bridge
│       │       │   └── AllioythWatchdogWorker.kt     # 15-minute self-healing watchdog
│       │       ├── ui/
│       │       │   ├── MainActivity.kt       # 4-tab Obsidian-Violet Material UI (Home, Logs, Tools, Settings)
│       │       │   └── PinLockActivity.kt    # PIN & Biometric vault unlock screen
│       │       └── update/
│       │           └── AppUpdateManager.kt   # Manifest fetcher, SHA-256 verifier & PackageInstaller bridge
│       └── test/java/com/allioyth/forward/
│           └── AllioythEngineTest.kt         # 21 unit tests covering core parsing, crypto & OTA logic
├── docs/images/                              # UI showcase screenshots
├── version.json                              # Public OTA release manifest
├── SECURITY.md                               # Security model & responsible disclosure policy
├── CONTRIBUTING.md                           # Contribution & testing guide
└── LICENSE                                   # MIT License
```

---

## ❓ Troubleshooting

<details>
<summary><strong>Notifications stop forwarding after a few hours</strong></summary>

1. Disable Android Battery Optimization for **Allioyth** and configure your OEM's App Launch / Autostart allowlist (see **Step 5** above).
2. Send `/health` to your bot — if Notification Listener shows disconnected, toggle **Notification Access** off and back on once in Android Settings.
</details>

<details>
<summary><strong>WhatsApp voice notes, photos, or PDFs aren't attaching</strong></summary>

1. Grant **Voice / Media Storage Access** on the Allioyth **Home** tab (on Android 11+, grant **All Files Access** so Allioyth can read `Android/media/com.whatsapp/WhatsApp/Media/`).
2. Ensure WhatsApp has **Media Auto-Download** enabled so incoming files are saved to storage when notifications arrive.
</details>

<details>
<summary><strong>Bot doesn't respond to <code>/menu</code> or commands</strong></summary>

1. Verify you opened your bot chat in Telegram and tapped **Start**.
2. Double-check that your numeric **Chat ID** matches the exact Telegram account messaging the bot (Allioyth silently ignores commands from any unauthorized Chat ID for security).
3. Ensure **Telegram Bot Poller** is toggled ON in Settings.
</details>

<details>
<summary><strong>In-place OTA update says "App not installed"</strong></summary>

Android requires APK updates to be signed with the **same signing certificate** as the installed app. Always install official releases from this repository's [GitHub Releases](https://github.com/francisrozarioshovon-cell/Allioyth/releases), or if switching from a self-compiled debug build, export an encrypted `.allioyth` config backup first, uninstall the old build, install the release APK, and restore your backup.
</details>

---

## 📜 Legal Disclaimer & License

**Educational Purpose Only:** Allioyth is an open-source educational demonstration and personal utility intended solely for managing your own Android devices with your own Telegram bot. Do **not** deploy this software on any device you do not own or without the explicit, informed consent of the device owner.

Licensed under the **MIT License** — see [LICENSE](LICENSE) for full terms.
