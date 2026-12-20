# Torn AI Mobile ↔ Windows Companion Protocol

Version 1. Transport: Encrypted WebSocket over TLS (`wss://<pc-host>:8765/torn`,
TLS 1.2+) with JSON text frames. The channel is both **encrypted** (TLS with
system CA + hostname verification or strict SHA-256 certificate fingerprint
pinning) and **authenticated** (pairing code + HMAC-SHA256 challenge-response).
Never expose the port to the public internet without a firewall or VPN.

## 1. Pairing (once per phone)

1. Owner starts the companion on the PC; it prints a 6-character pairing code
   (valid 10 minutes, single use, max 5 attempts, then invalidated).
2. Phone → PC:
   ```json
   {"type":"pair","code":"AB3K9Q","device_name":"My Phone"}
   ```
3. PC → phone on success (code is consumed):
   ```json
   {"type":"pair_ok","device_id":"<16 hex>","secret":"<64 hex>"}
   ```
   The phone stores `secret` only in Android Keystore-backed encrypted storage.
   The PC stores it in `config.json` — **treat that file like a password file**.
4. On failure: `{"type":"pair_rejected","detail":"wrong pairing code"}`.

## 2. Authentication (every connection)

"Connected" may only be claimed after this handshake completes.

1. Phone → PC: `{"type":"auth","device_id":"…","nonce_client":"<32 hex>"}`
2. PC → phone: `{"type":"challenge","nonce_server":"<32 hex>"}`
3. Phone → PC: `{"type":"auth_response","hmac":"<hex>"}`
   where `hmac = HMAC_SHA256(secret, nonce_client + ":" + nonce_server)`.
4. PC → phone: `{"type":"auth_ok"}` or
   `{"type":"auth_rejected","detail":"unknown device|device revoked|bad proof"}`.

## 3. Commands (authenticated only, allowlist only)

Phone → PC:
```json
{"type":"command","id":"<hex>","name":"status","args":{},"confirmed":false}
```
PC → phone:
```json
{"type":"result","id":"<hex>","ok":true,"detail":"Windows Torn AI online. …"}
```

| Command | Risk | Args | Notes |
|---|---|---|---|
| `status` | LOW | — | Online + paired-device count |
| `open_url` | LOW | `url` | `https://` only |
| `media` | LOW | `action`: play_pause/next/prev/volume_up/volume_down/mute | Windows media keys |
| `sync_memory` | MEDIUM | `items:[{category,text}]` (≤500) | Only owner-approved items; written to `inbox/synced-memory.json` |
| `revoke_self` | MEDIUM | — | Revokes this device on the PC |
| `open_app` | **HIGH** | `app` | Must be in PC `allowed_apps` config; requires `confirmed:true` from on-phone confirmation |
| `file_receive` | **HIGH** | `name`, `base64` | ≤5 MiB; extensions: txt/md/json/pdf/png/jpg/jpeg/csv/docx/xlsx; saved to designated `inbox/` only; requires `confirmed:true` |

Any other command name (including anything shell-like) is rejected:
`{"ok":false,"detail":"command '…' is not on the allowlist"}`.
HIGH commands without confirmation are rejected with
`confirmation_required: …`. There is **no arbitrary shell execution**, ever.

## 4. Revocation

- On the PC: `python torn_windows.py --revoke <device_id>` or edit
  `config.json` (`"revoked": true`). Revoked devices fail authentication.
- On the phone: Connected Devices → Revoke (deletes the stored secret).
- A device can revoke itself with the `revoke_self` command.

## 5. Audit

Both sides keep an audit log (PC: `audit.log`; phone: Security Center) of
pairing, authentication, commands, rejections and revocations. Secrets and
file contents are never logged.
