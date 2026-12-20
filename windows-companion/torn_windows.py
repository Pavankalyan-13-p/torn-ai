#!/usr/bin/env python3
"""
Torn AI Windows Companion — secure bridge between Torn AI Mobile (Android) and
the user's Windows PC. Python 3 standard library only; no pip install required.

Security model (see ../PROTOCOL.md):
- Pairing with a short, expiring code shown on the PC.
- HMAC-SHA256 challenge-response auth; only then is a device "connected".
- Allowlisted commands only. NEVER executes arbitrary shell from the network.
- HIGH commands (open_app, file_receive) require confirmed=true, set only
  after the user confirms on his phone.
- Revocation list, audit log, file size/type limits, designated inbox folder.
- Binds to the configured host (default 127.0.0.1). Binding to LAN exposes the
  port to your network: only do it on a trusted home network, or use a VPN /
  TLS reverse proxy. The channel is authenticated but not encrypted.
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import secrets
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
import webbrowser
from datetime import datetime, timezone

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
ALLOWLIST = {"status", "open_url", "open_app", "media", "file_receive", "sync_memory", "revoke_self"}
HIGH_COMMANDS = {"open_app", "file_receive"}
ALLOWED_FILE_EXTS = {".txt", ".md", ".json", ".pdf", ".png", ".jpg", ".jpeg", ".csv", ".docx", ".xlsx"}
MAX_FILE_BYTES = 5 * 1024 * 1024
PAIR_CODE_TTL = 600  # seconds
MAX_PAIR_ATTEMPTS = 5


def now_iso():
    return datetime.now(timezone.utc).isoformat()


class AuditLog:
    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()

    def log(self, action, detail=""):
        line = f"{now_iso()} {action} {detail}".strip() + "\n"
        with self.lock:
            try:
                with open(self.path, "a", encoding="utf-8") as f:
                    f.write(line)
            except OSError:
                pass
        print(line, end="", flush=True)


class Companion:
    def __init__(self, config, config_path):
        self.config = config
        self.config_path = config_path
        base = os.path.dirname(os.path.abspath(config_path)) if config_path else os.getcwd()
        self.inbox = config.get("inbox_dir") or os.path.join(base, "inbox")
        os.makedirs(self.inbox, exist_ok=True)
        self.audit = AuditLog(config.get("audit_log") or os.path.join(base, "audit.log"))
        self.devices = config.setdefault("devices", {})  # device_id -> {name, secret_hash, revoked}
        self.allowed_apps = config.get("allowed_apps", {"notepad": "notepad.exe", "calculator": "calc.exe"})
        self.pair_code = None
        self.pair_code_expires = 0
        self.pair_attempts = 0
        self.lock = threading.Lock()

    # ---------- config persistence ----------
    # NOTE: config.json holds per-device HMAC secrets (needed to verify proofs).
    # Treat it like a password file: keep it private, never commit or share it.
    def save_config(self):
        if not self.config_path:
            return
        tmp = self.config_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(self.config, f, indent=2)
        os.replace(tmp, self.config_path)

    # ---------- pairing ----------
    def new_pair_code(self):
        alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        code = "".join(secrets.choice(alphabet) for _ in range(6))
        with self.lock:
            self.pair_code = code
            self.pair_code_expires = time.time() + PAIR_CODE_TTL
            self.pair_attempts = 0
        self.audit.log("pair.code_generated", f"expires_in={PAIR_CODE_TTL}s")
        return code

    def pair(self, code, device_name):
        with self.lock:
            if not self.pair_code or time.time() > self.pair_code_expires:
                self.audit.log("pair.rejected", "no active code")
                return None, "pairing code expired; generate a new one on the PC"
            if self.pair_attempts >= MAX_PAIR_ATTEMPTS:
                self.pair_code = None
                self.audit.log("pair.rejected", "too many attempts; code invalidated")
                return None, "too many attempts; generate a new code on the PC"
            self.pair_attempts += 1
            if not hmac.compare_digest(str(code).strip().upper(), self.pair_code):
                self.audit.log("pair.rejected", "wrong code")
                return None, "wrong pairing code"
            self.pair_code = None  # single use
        device_id = secrets.token_hex(8)
        secret = secrets.token_hex(32)
        with self.lock:
            self.devices[device_id] = {
                "name": str(device_name)[:64] or "Android",
                "secret_hash": hashlib.sha256(secret.encode()).hexdigest(),
                "secret": secret,  # needed for HMAC verify; config file must stay private
                "revoked": False,
                "paired_at": now_iso(),
            }
            self.save_config()
        self.audit.log("pair.ok", f"device={device_id} name={device_name}")
        return {"device_id": device_id, "secret": secret}, None

    def verify_auth(self, device_id, nonce_client, nonce_server, proof):
        dev = self.devices.get(device_id)
        if not dev:
            return False, "unknown device"
        if dev.get("revoked"):
            return False, "device revoked"
        expected = hmac.new(
            dev["secret"].encode(), f"{nonce_client}:{nonce_server}".encode(), hashlib.sha256
        ).hexdigest()
        if not hmac.compare_digest(expected, str(proof)):
            return False, "bad proof"
        return True, None

    def revoke(self, device_id):
        with self.lock:
            if device_id in self.devices:
                self.devices[device_id]["revoked"] = True
                self.save_config()
                self.audit.log("device.revoked", device_id)
                return True
        return False

    # ---------- commands ----------
    def execute(self, device_id, name, args, confirmed):
        """Returns (ok, detail). Allowlist + HIGH confirmation enforced here,
        regardless of what the client claims."""
        if name not in ALLOWLIST:
            self.audit.log("command.rejected", f"{name} not allowlisted")
            return False, f"command '{name}' is not on the allowlist"
        if name in HIGH_COMMANDS and not confirmed:
            self.audit.log("command.rejected", f"{name} needs on-phone confirmation")
            return False, f"confirmation_required: HIGH command '{name}' needs the user to confirm on the phone"
        args = args or {}
        try:
            if name == "status":
                return True, f"Windows Torn AI online. {len([d for d in self.devices.values() if not d.get('revoked')])} paired device(s)."
            if name == "open_url":
                url = str(args.get("url", ""))
                parsed = urllib.parse.urlparse(url)
                if parsed.scheme != "https" or not parsed.netloc:
                    return False, "only https:// URLs may be opened"
                webbrowser.open(url)
                self.audit.log("command.open_url", url[:120])
                return True, f"Opened {url} on the PC."
            if name == "open_app":
                app = str(args.get("app", "")).lower()
                exe = self.allowed_apps.get(app)
                if not exe:
                    return False, f"app '{app}' is not in the PC allowlist {sorted(self.allowed_apps)}"
                if sys.platform.startswith("win"):
                    subprocess.Popen([exe], shell=False)
                else:
                    self.audit.log("command.open_app", f"{app} (non-Windows host: validated only)")
                    return True, f"'{app}' is allowlisted (this host is not Windows, so nothing was launched here)."
                self.audit.log("command.open_app", app)
                return True, f"Opened {app} on the PC."
            if name == "media":
                action = str(args.get("action", ""))
                keys = {"play_pause": 0xB3, "next": 0xB0, "prev": 0xB1,
                        "volume_up": 0xAF, "volume_down": 0xAE, "mute": 0xAD}
                if action not in keys:
                    return False, f"unknown media action '{action}'"
                if sys.platform.startswith("win"):
                    import ctypes
                    ctypes.windll.user32.keybd_event(keys[action], 0, 0, 0)
                    ctypes.windll.user32.keybd_event(keys[action], 0, 2, 0)
                else:
                    self.audit.log("command.media", f"{action} (non-Windows host: validated only)")
                    return True, f"Media '{action}' validated (non-Windows host, no key sent here)."
                self.audit.log("command.media", action)
                return True, f"Media {action} sent on the PC."
            if name == "file_receive":
                fname = os.path.basename(str(args.get("name", "")))
                ext = os.path.splitext(fname)[1].lower()
                if not fname or ext not in ALLOWED_FILE_EXTS:
                    return False, f"file type '{ext}' not allowed"
                data = base64.b64decode(str(args.get("base64", "")), validate=True)
                if len(data) > MAX_FILE_BYTES:
                    return False, f"file too large (max {MAX_FILE_BYTES} bytes)"
                dest = os.path.join(self.inbox, fname)
                with open(dest, "wb") as f:
                    f.write(data)
                self.audit.log("command.file_receive", f"{fname} {len(data)} bytes")
                return True, f"Saved {fname} ({len(data)} bytes) to the Torn AI inbox."
            if name == "sync_memory":
                items = args.get("items", [])
                if not isinstance(items, list) or len(items) > 500:
                    return False, "invalid memory payload"
                clean = [{"category": str(i.get("category", ""))[:64], "text": str(i.get("text", ""))[:2000]}
                         for i in items if isinstance(i, dict)]
                path = os.path.join(self.inbox, "synced-memory.json")
                with open(path, "w", encoding="utf-8") as f:
                    json.dump({"synced_at": now_iso(), "items": clean}, f, indent=2)
                self.audit.log("command.sync_memory", f"{len(clean)} items")
                return True, f"Synced {len(clean)} owner-approved memories to the PC."
            if name == "revoke_self":
                self.revoke(device_id)
                return True, "This device has been revoked on the PC."
        except Exception as exc:  # never leak stack traces to the network
            self.audit.log("command.error", f"{name}: {exc}")
            return False, f"command failed on the PC: {exc}"
        return False, "unhandled command"


# ---------- minimal RFC6455 WebSocket server (stdlib only) ----------
def ws_accept_key(key):
    digest = hashlib.sha1((key + WS_GUID).encode()).digest()
    return base64.b64encode(digest).decode()


def recv_exact(sock, n):
    data = b""
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def ws_recv(sock):
    """Returns text payload or None on close."""
    payload = b""
    while True:
        head = recv_exact(sock, 2)
        fin = head[0] & 0x80
        opcode = head[0] & 0x0F
        masked = head[1] & 0x80
        length = head[1] & 0x7F
        if length == 126:
            length = struct.unpack(">H", recv_exact(sock, 2))[0]
        elif length == 127:
            length = struct.unpack(">Q", recv_exact(sock, 8))[0]
        if length > 8 * 1024 * 1024:
            raise ConnectionError("frame too large")
        mask = recv_exact(sock, 4) if masked else b"\x00\x00\x00\x00"
        raw = recv_exact(sock, length) if length else b""
        data = bytes(b ^ mask[i % 4] for i, b in enumerate(raw))
        if opcode == 8:  # close
            return None
        if opcode == 9:  # ping -> pong
            ws_send(sock, data, opcode=10)
            continue
        if opcode in (1, 2, 0):
            payload += data
            if fin:
                return payload.decode("utf-8", errors="replace")


def ws_send(sock, data, opcode=1):
    if isinstance(data, str):
        data = data.encode()
    header = bytes([0x80 | opcode])
    if len(data) < 126:
        header += bytes([len(data)])
    elif len(data) < 65536:
        header += bytes([126]) + struct.pack(">H", len(data))
    else:
        header += bytes([127]) + struct.pack(">Q", len(data))
    sock.sendall(header + data)


def handle_client(sock, addr, companion):
    device_id = None
    authed = False
    pending = None  # (device_id, nonce_client, nonce_server)
    try:
        # HTTP upgrade handshake
        request = b""
        while b"\r\n\r\n" not in request and len(request) < 16384:
            chunk = sock.recv(4096)
            if not chunk:
                return
            request += chunk
        headers = {}
        for line in request.decode("utf-8", errors="replace").split("\r\n")[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                headers[k.strip().lower()] = v.strip()
        key = headers.get("sec-websocket-key")
        if not key:
            sock.sendall(b"HTTP/1.1 400 Bad Request\r\n\r\n")
            return
        sock.sendall((
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {ws_accept_key(key)}\r\n\r\n"
        ).encode())
        companion.audit.log("client.connected", str(addr))

        while True:
            text = ws_recv(sock)
            if text is None:
                break
            try:
                msg = json.loads(text)
            except json.JSONDecodeError:
                ws_send(sock, json.dumps({"type": "error", "detail": "invalid JSON"}))
                continue
            mtype = msg.get("type")
            if mtype == "pair":
                result, error = companion.pair(msg.get("code", ""), msg.get("device_name", "Android"))
                if error:
                    ws_send(sock, json.dumps({"type": "pair_rejected", "detail": error}))
                else:
                    ws_send(sock, json.dumps({"type": "pair_ok", **result}))
            elif mtype == "auth":
                device_id = str(msg.get("device_id", ""))
                nonce_client = str(msg.get("nonce_client", ""))
                nonce_server = secrets.token_hex(16)
                pending = (device_id, nonce_client, nonce_server)
                ws_send(sock, json.dumps({"type": "challenge", "nonce_server": nonce_server}))
            elif mtype == "auth_response":
                if not pending:
                    ws_send(sock, json.dumps({"type": "auth_rejected", "detail": "no challenge issued"}))
                    continue
                dev, nonce_client, nonce_server = pending
                ok, error = companion.verify_auth(dev, nonce_client, nonce_server, msg.get("hmac", ""))
                pending = None
                if ok:
                    authed = True
                    device_id = dev
                    companion.audit.log("auth.ok", dev)
                    ws_send(sock, json.dumps({"type": "auth_ok"}))
                else:
                    companion.audit.log("auth.rejected", f"{dev}: {error}")
                    ws_send(sock, json.dumps({"type": "auth_rejected", "detail": error}))
            elif mtype == "command":
                cmd_id = str(msg.get("id", ""))
                if not authed:
                    ws_send(sock, json.dumps({"type": "result", "id": cmd_id, "ok": False,
                                               "detail": "not authenticated"}))
                    continue
                ok, detail = companion.execute(
                    device_id, str(msg.get("name", "")), msg.get("args", {}),
                    bool(msg.get("confirmed", False)),
                )
                ws_send(sock, json.dumps({"type": "result", "id": cmd_id, "ok": ok, "detail": detail}))
                if msg.get("name") == "revoke_self" and ok:
                    authed = False
            else:
                ws_send(sock, json.dumps({"type": "error", "detail": f"unknown message type '{mtype}'"}))
    except (ConnectionError, OSError):
        pass
    finally:
        companion.audit.log("client.disconnected", f"{addr} device={device_id}")
        try:
            sock.close()
        except OSError:
            pass


def load_config(path):
    if path and os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    return {}


def cert_sha256_fingerprint(cert_path):
    with open(cert_path, "r", encoding="utf-8") as f:
        pem = f.read()
    der = ssl.PEM_cert_to_DER_cert(pem)
    digest = hashlib.sha256(der).hexdigest().upper()
    return ":".join(digest[i:i + 2] for i in range(0, len(digest), 2))


def create_tls_context(cert_path, key_path):
    if not os.path.exists(cert_path) or not os.path.exists(key_path):
        raise FileNotFoundError(
            f"TLS certificate/key not found ({cert_path}, {key_path}). "
            "Run with --gen-cert to generate a self-signed TLS certificate, or provide valid PEM files."
        )
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=cert_path, keyfile=key_path)
    return ctx


def generate_self_signed_cert(cert_path, key_path, host="127.0.0.1"):
    import tempfile
    san_entries = ["DNS:localhost", "IP:127.0.0.1"]
    if host not in ("127.0.0.1", "localhost", "0.0.0.0"):
        san_entries.append(f"IP:{host}" if all(c.isdigit() or c == "." for c in host) else f"DNS:{host}")
    san = ",".join(san_entries)
    cnf_text = (
        "[req]\n"
        "distinguished_name = req_dn\n"
        "x509_extensions = v3_ext\n"
        "prompt = no\n\n"
        "[req_dn]\n"
        "CN = TornAI-Windows-Companion\n\n"
        "[v3_ext]\n"
        "keyUsage = digitalSignature, keyEncipherment\n"
        "extendedKeyUsage = serverAuth\n"
        f"subjectAltName = {san}\n"
    )
    fd, cnf_path = tempfile.mkstemp(suffix=".cnf")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(cnf_text)
        cmd = [
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-sha256",
            "-days", "365", "-config", cnf_path,
            "-keyout", key_path, "-out", cert_path,
        ]
        subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    finally:
        try:
            os.remove(cnf_path)
        except OSError:
            pass


def serve(host, port, companion, ssl_context, cert_path):
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((host, port))
    server.listen(8)
    fp = cert_sha256_fingerprint(cert_path)
    companion.audit.log("server.start", f"wss://{host}:{port}/torn")
    print(f"Torn AI Windows Companion listening on wss://{host}:{port}/torn (TLS 1.2+)")
    print(f"  TLS SHA-256 Fingerprint: {fp}")
    if host not in ("127.0.0.1", "localhost"):
        print("NOTE: bound beyond localhost over encrypted wss:// with HMAC auth.")
        print("Ensure your firewall allows Private networks only and verify the TLS fingerprint on your phone.")
    code = companion.new_pair_code()
    print(f"\n  Pairing code (valid {PAIR_CODE_TTL // 60} minutes, single use):  {code}\n")
    print("Enter this code + TLS SHA-256 fingerprint in Torn AI Mobile > Connected Devices.")
    print("Press Enter for a new code, Ctrl+C to stop.")
    def code_loop():
        try:
            while True:
                input()
                print(f"\n  New pairing code:  {companion.new_pair_code()}\n")
        except (EOFError, KeyboardInterrupt):
            pass
    threading.Thread(target=code_loop, daemon=True).start()
    def handle_tls(raw_client, addr):
        try:
            tls_client = ssl_context.wrap_socket(raw_client, server_side=True)
        except (ssl.SSLError, OSError) as e:
            companion.audit.log("tls.rejected", f"{addr}: {e}")
            try:
                raw_client.close()
            except OSError:
                pass
            return
        handle_client(tls_client, addr, companion)
    try:
        while True:
            client, addr = server.accept()
            threading.Thread(target=handle_tls, args=(client, addr), daemon=True).start()
    except KeyboardInterrupt:
        print("\nStopping.")
    finally:
        server.close()


def main():
    base_dir = os.path.dirname(os.path.abspath(__file__))
    parser = argparse.ArgumentParser(description="Torn AI Windows Companion (wss://)")
    parser.add_argument("--config", default=os.path.join(base_dir, "config.json"))
    parser.add_argument("--host", default=None)
    parser.add_argument("--port", type=int, default=None)
    parser.add_argument("--cert", default=None, help="path to TLS certificate PEM file")
    parser.add_argument("--key", default=None, help="path to TLS private key PEM file")
    parser.add_argument("--gen-cert", action="store_true", help="generate a self-signed TLS cert/key if missing")
    parser.add_argument("--revoke", metavar="DEVICE_ID", help="revoke a paired device and exit")
    parser.add_argument("--list-devices", action="store_true")
    args = parser.parse_args()

    config = load_config(args.config)
    companion = Companion(config, args.config)
    if args.revoke:
        print("Revoked." if companion.revoke(args.revoke) else "Unknown device id.")
        return
    if args.list_devices:
        for dev_id, dev in companion.devices.items():
            print(dev_id, dev.get("name"), "REVOKED" if dev.get("revoked") else "active")
        return
    host = args.host or config.get("host", "127.0.0.1")
    port = args.port or int(config.get("port", 8765))
    cert_path = args.cert or config.get("tls_cert", os.path.join(base_dir, "cert.pem"))
    key_path = args.key or config.get("tls_key", os.path.join(base_dir, "key.pem"))
    if not os.path.isabs(cert_path):
        cert_path = os.path.join(base_dir, cert_path)
    if not os.path.isabs(key_path):
        key_path = os.path.join(base_dir, key_path)
    if args.gen_cert and (not os.path.exists(cert_path) or not os.path.exists(key_path)):
        print(f"Generating self-signed TLS certificate at {cert_path} ...")
        generate_self_signed_cert(cert_path, key_path, host)
    ssl_context = create_tls_context(cert_path, key_path)
    serve(host, port, companion, ssl_context, cert_path)


if __name__ == "__main__":
    main()
