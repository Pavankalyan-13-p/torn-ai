# Security Policy

**Torn AI** is designed with local-first privacy, explicit user consent, and
strict privilege boundaries.

## Security Architecture Summary

- **Android Keystore Storage:** AI provider API keys, salted/iterated SHA-256 PIN hashes, and Windows companion pairing secrets are stored exclusively in `EncryptedSharedPreferences` backed by Android Keystore (`AES256_GCM` / `AES256_SIV`).
- **No Credential Memory:** `Store` and `Security.credentialLike` refuse to store passwords, OTPs, API keys, private keys, PINs, or payment details in Personal Memory.
- **Explicit Consent & Risk Tiers:** Actions are classified as `LOW`, `MEDIUM`, or `HIGH`. `HIGH`-risk actions (drafting messages/emails, screen taps, opening PC apps, sending files to PC) require explicit on-screen confirmation.
- **Opt-In System Services:** Notification Access and Screen Assistance (Accessibility) are disabled until the user enables them in Android Settings. Password fields and `FLAG_SECURE` windows are never read, and Emergency Stop immediately disables screen actions and cancels active tasks.
- **Windows Companion:** Uses encrypted TLS (`wss://`, TLS 1.2+) with strict system CA validation or SHA-256 certificate fingerprint pinning, pairing-code + HMAC-SHA256 challenge-response authentication, strict command allowlisting, and designated `inbox/` file limits (5 MiB, safe extensions only). It never executes arbitrary shell commands.
- **Cleartext Disabled:** `network_security_config.xml` sets `cleartextTrafficPermitted="false"` globally. Private TLS keys (`*.pem`, `*.key`) and `config.json` are excluded in `.gitignore`.

## Reporting a Vulnerability

If you discover a security vulnerability in Torn AI:

1. **Do not** open a public GitHub issue.
2. Contact the Lead Maintainer (**PavanKalyan** / Pavan Kalyan Sankranthi) privately via GitHub Security Advisories (once published) or direct maintainer contact.
3. Include a clear description, reproduction steps, and potential impact. We will acknowledge and address verified reports as quickly as possible.
