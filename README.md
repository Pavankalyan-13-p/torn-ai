# Torn AI

> **Status: Active Beta Development (`v1.0.0-beta.4`)**  
> Torn AI is currently under active beta development. Core features, on-device LLM inference, and Windows companion `wss://` pairing are evolving; please review [Feature Status & Known Limitations](#feature-status--known-limitations) before using in production.

**Created and Built by PavanKalyan** (Pavan Kalyan Sankranthi)

Torn AI is a local-first, privacy-focused native **Android AI Assistant** (`com.pavankalyan.tornai`, Kotlin + Jetpack Compose) paired with a zero-dependency **Python Windows Companion** (`windows-companion/torn_windows.py`).

It combines deterministic, permission-gated phone and PC automation with configurable AI providers (OpenAI, Gemini, OpenAI-compatible, or local HTTPS endpoints) while keeping API keys, PIN hashes, and device pairing secrets inside Android Keystore-backed encrypted storage.

---

## Architecture

```mermaid
flowchart LR
    subgraph Android["Torn AI Android App (Kotlin + Jetpack Compose)"]
        UI["8 Compose Screens\n(Assistant, Tasks, Phone, Memory,\nDashboard, Devices, Security, Settings)"]
        Planner["Local Multi-Action Planner\n(LOW / MEDIUM / HIGH Risk)"]
        Executor["Action Executor\n(Official Android APIs & Intents)"]
        Store["SQLite Store\n(Memory, Tasks, Reminders, Audit)"]
        Keystore["Android Keystore\n(EncryptedSharedPreferences)"]
        OptIn["Opt-In Services\n(Notification Listener & Accessibility)"]
    end

    subgraph Cloud["AI Provider (User-Configured)"]
        LLM["OpenAI / Gemini / Compatible\n(HTTPS Only)"]
    end

    subgraph PC["Windows Companion (Python 3 Stdlib)"]
        WS["RFC6455 WebSocket Server\n(Pairing Code + HMAC-SHA256 Auth)"]
        Allow["Allowlisted Commands\n(status, open_url, media,\nsync_memory, open_app, file_receive)"]
        Inbox["Designated inbox/ & audit.log"]
    end

    UI --> Planner
    Planner --> Executor
    Planner -->|"Open-ended queries"| LLM
    Executor --> Store
    Executor --> OptIn
    Keystore -->|"API Key"| LLM
    Keystore -->|"HMAC Secret"| WS
    Executor <-->|"wss://host:8765/torn (TLS + HMAC)"| WS
    WS --> Allow
    Allow --> Inbox
```

For full wire-protocol details, see [PROTOCOL.md](PROTOCOL.md).

---

## Features

### Android App (`app/`)
- **8 Jetpack Compose Screens (Material 3):** Assistant (animated AI core, chat, voice input/output), Agent Tasks, Phone Control, Personal Memory, Daily Dashboard, Connected Devices, Security Center, and Settings (including **About Torn AI**).
- **Starts Empty:** No pre-seeded personal routines, schedules, memories, or credentials.
- **On-Device LLM & Local AI (Zero-Key):**
  - **MediaPipe Tasks GenAI Runtime (`0.10.22`):** Automatically checks device compatibility (`arm64-v8a`, RAM, free storage) and downloads an open-weights `.task` model (`SmolLM 135M`, `Qwen 2.5 0.5B`, or `Qwen 2.5 1.5B` Q8) for genuine offline conversations without API keys.
  - **Offline Calculator & Memory Q&A:** Evaluates math expressions (`125 × 24`, `25% of 200`, `(45 + 15) / 3`) and retrieves saved Personal Memories offline.
  - **Local LLM Server Support:** Optionally point to an Ollama or `llama.cpp` endpoint (`http://127.0.0.1:11434/v1/chat/completions`) with zero paid API keys.
  - **Cloud Providers (Optional):** Supports OpenAI, Gemini, and OpenAI-compatible HTTPS endpoints via **Settings**, with a built-in **Test connection** button. API keys are stored only in Android Keystore-backed `EncryptedSharedPreferences`.
- **Multi-Action Planner & Risk Tiers:** Splits compound commands (e.g., `"Open YouTube and play a song"`) into steps classified as `LOW`, `MEDIUM`, or `HIGH` risk. `HIGH`-risk actions (message/email drafts, screen taps, PC app launches, PC file transfers) require explicit user confirmation. Includes pause/resume/cancel, Emergency Stop, Guest/Privacy/High-Security modes, and an on-device audit log.
- **Official Android Capabilities (Permission-Gated):**
  - Installed app search & launch
  - Timers & alarms (`AlarmClock` intents)
  - Calendar event insertion intent
  - Contacts search (`READ_CONTACTS`)
  - SMS & email drafts (prepared only — never auto-sent)
  - Web search & URL open
  - Media key dispatch
  - Reminders (`AlarmManager` + notifications)
  - `SpeechRecognizer` + `TextToSpeech` (English, Telugu, Hindi, French, and Romanized Telugu keyword/language detection)
  - Biometric (`BiometricPrompt`) + salted/iterated SHA-256 PIN lock
- **Opt-In System Services:**
  - **Notification Listener:** Summarizes active notifications only on explicit request.
  - **Accessibility Screen Assistance:** Reads visible screen text and performs confirmed tap-by-text actions only when enabled in Android Settings; displays a persistent in-app indicator, never reads password fields or `FLAG_SECURE` windows, and halts immediately on Emergency Stop.
- **Local Storage:** On-device SQLite (`torn_ai.db`) with JSON export/import. Credential-like entries (passwords, OTPs, API keys, card numbers) are refused by Personal Memory.

### Windows Companion (`windows-companion/`)
- **Zero External Dependencies:** Pure Python 3.10+ standard library (custom RFC6455 WebSocket server).
- **Pairing & Authentication:** 6-character expiring, single-use pairing codes with attempt limits, followed by HMAC-SHA256 challenge-response authentication.
- **Strict Command Allowlist:** `status`, `open_url` (`https://`-only), `media`, `sync_memory`, `revoke_self`, plus `HIGH`-risk `open_app` (PC allowlist only) and `file_receive` (5 MiB max, safe extensions only, saved to `inbox/`). **No arbitrary shell execution, ever.**
- **Device Management & Audit:** `--list-devices`, `--revoke <device_id>`, and `audit.log`.

---

## Feature Status & Known Limitations

We document only what is implemented and verified:

| Component | Status | Notes |
|---|---|---|
| Windows Companion Protocol (`tests/test_protocol.py`) | **Tested (20/20 passing)** | Verified `wss://` TLS 1.2+ encryption, untrusted cert & plain `ws://` rejection, pairing, HMAC auth, allowlist, HIGH confirmation, file limits, revocation, and audit logging. |
| Android JVM Unit Tests (`PlannerTest.kt`) | **Tested in CI (10 tests)** | Covers multi-action splitting, HIGH-risk classification, timer/alarm parsing, Romanized Telugu & French detection, credential refusal, and PIN hashing. |
| Android On-Device Features | **Implemented, awaiting physical device QA** | Voice recognition/TTS, Accessibility snapshot/tap, Notification Listener summaries, BiometricPrompt, and exact alarms use official Android APIs and require physical handset verification. |
| Windows Media & App Launch | **Platform-guarded** | Enforced by allowlist/confirmation; Windows API key/app dispatch requires a live Windows desktop session to verify end-to-end. |
| Background Wake Word | **Not supported** | In-app microphone tap only (with optional in-app `"Hey Torn"` prefix stripping). |
| Windows Transport Security | **Encrypted (`wss://`) + HMAC-SHA256** | Uses TLS 1.2+ with system CA validation or Keystore-pinned SHA-256 certificate fingerprint. |

---

## Screenshots

> *Physical-device screenshots of the 8 Jetpack Compose screens will be added here after on-device QA testing.*

---

## Installation & Usage

### 1. Android App

#### Option A — Android Studio (Recommended)
1. Install [Android Studio](https://developer.android.com/studio) (includes JDK 17).
2. Open the repository root folder (`torn-ai/`) and let Gradle sync (AGP 8.5.2, Kotlin 2.0.20, Compose BOM `2024.09.03`).
3. Connect an Android device (API 26+) with USB debugging or start an emulator.
4. Click **Run `app`**, or use **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.

#### Option B — Command Line
Requires JDK 17 and Android SDK Platform 34 + Build Tools `34.0.0` (`ANDROID_HOME` set or `local.properties` configured):
```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

#### First Run Setup
1. **Personal Memory:** Torn AI starts empty. Add personal context in **Memory** or say `"remember that ..."`.
2. **AI Provider:** Go to **Settings → AI provider**, choose your provider, enter a model (e.g., `gpt-4o-mini` or `gemini-2.0-flash`), and enter your API key. Your key stays in Android Keystore-backed storage.
3. **Optional Permissions:** Grant microphone, contacts, notifications, or opt-in Notification Access / Screen Assistance only when needed.
4. **App Lock:** Configure a PIN and/or biometric unlock in **Security**.

### 2. Windows Companion

See [windows-companion/README.md](windows-companion/README.md) for full details:
```bash
cd windows-companion
cp config.example.json config.json
python torn_windows.py
```
Enter the printed 6-character pairing code and PC IP in **Torn AI → Devices → Pair → Connect (verified)**.

---

## Testing

### Windows Companion Protocol Tests
```bash
python windows-companion/tests/test_protocol.py
```

### Android Unit Tests & Build
```bash
./gradlew test assembleDebug
```

Automated CI runs both suites on push and pull requests via [.github/workflows/ci.yml](.github/workflows/ci.yml).

---

## Security & Privacy

Please review [SECURITY.md](SECURITY.md) for our security architecture, transport guidance, and vulnerability reporting process. Never commit `.env`, `config.json`, `*.jks`, or `*.keystore` files (see [.gitignore](.gitignore) and [.env.example](.env.example)).

---

## Creator & Maintainer

- **Creator & Project Owner:** Pavan Kalyan Sankranthi (**PavanKalyan**)
- **Founder & Lead Maintainer:** PavanKalyan
- **GitHub Profile:** [Pavankalyan-13-p](https://github.com/Pavankalyan-13-p)

See [AUTHORS.md](AUTHORS.md), [CREDITS.md](CREDITS.md), [CONTRIBUTING.md](CONTRIBUTING.md), and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) for authorship, acknowledgments, and community guidelines.

---

## License

This project is licensed under the **MIT License** — see [LICENSE](LICENSE) for details.
