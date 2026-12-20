# Torn AI Windows Companion

Secure bridge between **Torn AI Mobile** (Android) and your Windows PC.
**Python 3 standard library only — nothing to `pip install`.**

## Quick Start

1. Install Python 3.10+ from [python.org](https://www.python.org/downloads/) (enable "Add python.exe to PATH").
2. Copy `config.example.json` to `config.json`. To let your phone reach the PC
   on your home Wi-Fi, set `"host": "0.0.0.0"` — read the security notice below first.
   Add apps you allow Torn AI to open under `allowed_apps` (`name` → `exe`).
3. Start the companion over encrypted `wss://` (use `--gen-cert` on first run to generate a self-signed TLS certificate and private key):
   ```bash
   python torn_windows.py --gen-cert
   ```
   It prints a **TLS SHA-256 Fingerprint** and a 6-character **pairing code** (valid for 10 minutes, single use).
   Press `Enter` in that window at any time to generate a fresh code.
4. In **Torn AI Mobile → Connected Devices**, enter the PC's IP address
   (run `ipconfig` on the PC), port `8765`, the pairing code, and the printed **TLS SHA-256 Fingerprint** (leave fingerprint blank only if using a publicly trusted CA certificate) → **Pair**,
   then **Connect (verified)**.
5. Windows Firewall will prompt on first run — allow it on **Private** networks only.

## Security Notice

- The channel is **encrypted** (`wss://`, TLS 1.2+) with strict certificate validation (system CA + hostname check, or exact SHA-256 leaf certificate fingerprint pinning stored in Android Keystore) and **authenticated** (pairing code + HMAC-SHA256 challenge-response).
- Never commit `cert.pem`, `key.pem`, or `config.json` (all excluded in `.gitignore`).
- Commands are strictly allowlisted (`status`, `open_url` `https://`-only, `media`,
  `sync_memory`, `revoke_self`, plus HIGH-risk `open_app`/`file_receive` which
  require explicit on-phone confirmation). There is **no arbitrary shell access**, ever.
- `config.json` contains per-device secrets after pairing. Treat it like a
  password file: never share or commit it (it is listed in `.gitignore`).
  Received files are saved to `inbox/` (5 MiB max, safe extensions only).
  All pairing, auth, command, and revocation events are logged to `audit.log`.

## Manage Paired Devices

```bash
python torn_windows.py --list-devices
python torn_windows.py --revoke <device_id>
```

## Tests

```bash
python tests/test_protocol.py
```

Runs the real WebSocket server and protocol suite on localhost: pairing,
wrong/expired codes, HMAC auth, command allowlist, HIGH confirmation, file
size/extension limits, revocation, and audit logging.
