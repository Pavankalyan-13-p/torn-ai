# Contributing to Torn AI

Thank you for your interest in contributing to **Torn AI**, created and maintained
by **PavanKalyan** (Pavan Kalyan Sankranthi).

## Code of Conduct

Please read and follow our [Code of Conduct](CODE_OF_CONDUCT.md) in all project
interactions.

## How to Contribute

1. **Fork the repository** and create a feature branch from `main` (e.g., `feat/my-feature` or `fix/issue-description`).
2. **Keep security and privacy first:**
   - Never hardcode API keys, tokens, passwords, or personal data.
   - Preserve the permission-level model (`LOW`, `MEDIUM`, `HIGH` with explicit confirmation for `HIGH`).
   - Do not add arbitrary shell execution to the Windows companion or bypass Android security/privacy protections (`FLAG_SECURE`, password fields).
3. **Run tests before submitting:**
   - Windows Companion protocol suite:
     ```bash
     python windows-companion/tests/test_protocol.py
     ```
   - Android JVM unit tests and debug build:
     ```bash
     ./gradlew test assembleDebug
     ```
4. **Open a Pull Request** with a clear description of the change, why it is needed, and what tests you ran.

## Reporting Bugs & Requesting Features

- Open a GitHub Issue with reproduction steps, Android/Windows version, and relevant logs (never include personal API keys or `config.json` secrets).
- For security vulnerabilities, **do not** open a public issue — see [SECURITY.md](SECURITY.md).
