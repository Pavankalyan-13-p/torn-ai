# Changelog

All notable changes to **Torn AI** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.0] - 2026-12-20

**Created and Built by PavanKalyan (Pavan Kalyan Sankranthi)** — Initial public open-source release preparation.

### Added
- **Torn AI Android App** (`com.pavankalyan.tornai`, Kotlin + Jetpack Compose + Material 3, minSdk 26, targetSdk 34):
  - 8 screens: Assistant (animated core, chat, voice), Agent Tasks, Phone Control, Personal Memory, Daily Dashboard, Connected Devices, Security Center, and Settings (including About Torn AI).
  - Multi-action local planner with `LOW` / `MEDIUM` / `HIGH` risk levels, explicit `HIGH` confirmation, pause/resume/cancel, Emergency Stop, and audit logging.
  - Configurable AI providers (OpenAI, Gemini, OpenAI-compatible, local) with Keystore-backed `EncryptedSharedPreferences` for API keys.
  - Multilingual keyword/intent & TTS/SpeechRecognizer support (English, Telugu, Hindi, French, and Romanized Telugu).
  - Official Android APIs/intents: app search & launch, timers/alarms, calendar insert, contacts search, SMS/email drafts (never auto-sent), reminders (`AlarmManager`), biometric + PIN lock, opt-in Notification Listener and Accessibility Screen Assistance.
  - On-device SQLite storage with JSON export/import and credential-like memory refusal.
- **Torn AI Windows Companion** (`windows-companion/torn_windows.py`, Python 3.10+ stdlib only):
  - RFC6455 WebSocket server with 6-character expiring pairing codes and HMAC-SHA256 challenge-response authentication.
  - Strictly allowlisted commands (`status`, `open_url`, `media`, `sync_memory`, `revoke_self`, `open_app`, `file_receive`), audit logging, and device revocation CLI.
- **Open-Source Repository & CI**:
  - `README.md` with architecture diagrams, `PROTOCOL.md`, `LICENSE` (MIT), `AUTHORS.md`, `CREDITS.md`, `CONTRIBUTING.md`, `SECURITY.md`, `CODE_OF_CONDUCT.md`, `.env.example`, and GitHub Actions CI workflow.
