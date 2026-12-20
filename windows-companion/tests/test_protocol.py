#!/usr/bin/env python3
"""Executed protocol tests for the Torn AI Windows companion.

Starts the real server on localhost and speaks the real WebSocket protocol
with a stdlib client. Run:  python3 tests/test_protocol.py
Prints PASS/FAIL per test and a summary; exits non-zero on any failure.
"""
import base64
import hashlib
import hmac
import json
import os
import secrets
import socket
import ssl
import struct
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import torn_windows as jw  # noqa: E402

RESULTS = []


def check(name, condition, detail=""):
    RESULTS.append((name, bool(condition)))
    print(f"{'PASS' if condition else 'FAIL'}  {name}" + (f"  ({detail})" if detail else ""))


class WSClient:
    """Minimal masked-frame WebSocket client over TLS (stdlib only)."""

    def __init__(self, host, port, ssl_context):
        raw = socket.create_connection((host, port), timeout=10)
        self.sock = ssl_context.wrap_socket(raw, server_hostname=host)
        key = base64.b64encode(secrets.token_bytes(16)).decode()
        self.sock.sendall((
            f"GET /torn HTTP/1.1\r\nHost: {host}:{port}\r\nUpgrade: websocket\r\n"
            f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
        ).encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("handshake closed")
            resp += chunk
        assert b"101" in resp.split(b"\r\n")[0], resp[:200]

    def send(self, obj):
        data = json.dumps(obj).encode()
        mask = secrets.token_bytes(4)
        header = bytes([0x81])
        if len(data) < 126:
            header += bytes([0x80 | len(data)])
        elif len(data) < 65536:
            header += bytes([0x80 | 126]) + struct.pack(">H", len(data))
        else:
            header += bytes([0x80 | 127]) + struct.pack(">Q", len(data))
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        self.sock.sendall(header + mask + masked)

    def recv(self):
        head = jw.recv_exact(self.sock, 2)
        length = head[1] & 0x7F
        if length == 126:
            length = struct.unpack(">H", jw.recv_exact(self.sock, 2))[0]
        elif length == 127:
            length = struct.unpack(">Q", jw.recv_exact(self.sock, 8))[0]
        raw = jw.recv_exact(self.sock, length) if length else b""
        return json.loads(raw.decode())

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def auth(client, device_id, secret):
    nonce_client = secrets.token_hex(16)
    client.send({"type": "auth", "device_id": device_id, "nonce_client": nonce_client})
    challenge = client.recv()
    assert challenge["type"] == "challenge", challenge
    proof = hmac.new(secret.encode(), f"{nonce_client}:{challenge['nonce_server']}".encode(),
                     hashlib.sha256).hexdigest()
    client.send({"type": "auth_response", "hmac": proof})
    return client.recv()


def main():
    tmp = tempfile.mkdtemp(prefix="torn-ai-test-")
    cert_path = os.path.join(tmp, "cert.pem")
    key_path = os.path.join(tmp, "key.pem")
    jw.generate_self_signed_cert(cert_path, key_path, "127.0.0.1")
    server_ssl = jw.create_tls_context(cert_path, key_path)
    client_ssl = ssl.create_default_context(cafile=cert_path)

    config = {"host": "127.0.0.1", "port": 0, "inbox_dir": os.path.join(tmp, "inbox"),
              "audit_log": os.path.join(tmp, "audit.log"), "devices": {}}
    config_path = os.path.join(tmp, "config.json")
    companion = jw.Companion(config, config_path)

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", 0))
    port = server.getsockname()[1]
    server.listen(8)

    def accept_loop():
        while True:
            try:
                raw_client, addr = server.accept()
            except OSError:
                return
            def handle(rc=raw_client, a=addr):
                try:
                    tls_client = server_ssl.wrap_socket(rc, server_side=True)
                except (ssl.SSLError, OSError):
                    rc.close()
                    return
                jw.handle_client(tls_client, a, companion)
            threading.Thread(target=handle, daemon=True).start()

    threading.Thread(target=accept_loop, daemon=True).start()
    time.sleep(0.2)

    # 0a. Untrusted TLS client (without pinned/CA cert) is rejected
    untrusted_ssl = ssl.create_default_context()
    rejected_untrusted = False
    try:
        WSClient("127.0.0.1", port, untrusted_ssl).close()
    except ssl.SSLError:
        rejected_untrusted = True
    check("untrusted TLS certificate rejected", rejected_untrusted)

    # 0b. Plain unencrypted ws:// connection is rejected
    rejected_plain = False
    try:
        s = socket.create_connection(("127.0.0.1", port), timeout=5)
        s.sendall(b"GET /torn HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
        resp = s.recv(1024)
        s.close()
        rejected_plain = (not resp.startswith(b"HTTP/1.1 101"))
    except (OSError, ssl.SSLError):
        rejected_plain = True
    check("plain unencrypted ws:// connection rejected", rejected_plain)

    # 1. Wrong pairing code rejected
    code = companion.new_pair_code()
    c = WSClient("127.0.0.1", port, client_ssl)
    c.send({"type": "pair", "code": "WRONG1", "device_name": "TestPhone"})
    msg = c.recv()
    check("wrong pairing code rejected", msg["type"] == "pair_rejected", str(msg))
    c.close()

    # 2. Correct pairing succeeds and issues device_id + secret
    c = WSClient("127.0.0.1", port, client_ssl)
    c.send({"type": "pair", "code": code, "device_name": "TestPhone"})
    msg = c.recv()
    check("pairing with correct code succeeds", msg["type"] == "pair_ok" and msg.get("device_id") and msg.get("secret"))
    device_id, secret = msg["device_id"], msg["secret"]
    c.close()

    # 3. Pairing code is single-use
    c = WSClient("127.0.0.1", port, client_ssl)
    c.send({"type": "pair", "code": code, "device_name": "Attacker"})
    msg = c.recv()
    check("pairing code is single-use", msg["type"] == "pair_rejected")
    c.close()

    # 4. Command before auth rejected
    c = WSClient("127.0.0.1", port, client_ssl)
    c.send({"type": "command", "id": "1", "name": "status", "args": {}, "confirmed": False})
    msg = c.recv()
    check("command before auth rejected", msg["type"] == "result" and not msg["ok"])
    c.close()

    # 5. Auth with wrong secret rejected
    c = WSClient("127.0.0.1", port, client_ssl)
    msg = auth(c, device_id, "deadbeef" * 8)
    check("auth with wrong secret rejected", msg["type"] == "auth_rejected", str(msg))
    c.close()

    # 6. Auth with correct secret succeeds (only then 'connected')
    c = WSClient("127.0.0.1", port, client_ssl)
    msg = auth(c, device_id, secret)
    check("HMAC auth succeeds", msg["type"] == "auth_ok", str(msg))

    # 7. Allowlisted LOW command works
    c.send({"type": "command", "id": "2", "name": "status", "args": {}, "confirmed": False})
    msg = c.recv()
    check("allowlisted status command works", msg["ok"] and "online" in msg["detail"])

    # 8. Non-allowlisted command rejected (no arbitrary shell)
    c.send({"type": "command", "id": "3", "name": "shell", "args": {"cmd": "whoami"}, "confirmed": True})
    msg = c.recv()
    check("non-allowlisted shell command rejected", not msg["ok"] and "allowlist" in msg["detail"])

    # 9. HIGH command without confirmation rejected
    c.send({"type": "command", "id": "4", "name": "open_app", "args": {"app": "notepad"}, "confirmed": False})
    msg = c.recv()
    check("HIGH open_app without confirmation rejected",
          not msg["ok"] and "confirmation_required" in msg["detail"])

    # 10. HIGH command with confirmation + allowlisted app accepted
    c.send({"type": "command", "id": "5", "name": "open_app", "args": {"app": "notepad"}, "confirmed": True})
    msg = c.recv()
    check("HIGH open_app with confirmation accepted", msg["ok"], str(msg))

    # 11. Non-allowlisted app rejected even with confirmation
    c.send({"type": "command", "id": "6", "name": "open_app", "args": {"app": "cmd"}, "confirmed": True})
    msg = c.recv()
    check("non-allowlisted app rejected", not msg["ok"])

    # 12. open_url requires https
    c.send({"type": "command", "id": "7", "name": "open_url",
            "args": {"url": "http://example.com"}, "confirmed": False})
    msg = c.recv()
    check("open_url rejects plain http", not msg["ok"])

    # 13. file_receive enforces type limits
    c.send({"type": "command", "id": "8", "name": "file_receive",
            "args": {"name": "evil.exe", "base64": base64.b64encode(b"MZ").decode()}, "confirmed": True})
    msg = c.recv()
    check("file_receive rejects .exe", not msg["ok"])

    # 14. file_receive accepts allowed type and writes to inbox
    c.send({"type": "command", "id": "9", "name": "file_receive",
            "args": {"name": "note.txt", "base64": base64.b64encode(b"hello Torn AI").decode()}, "confirmed": True})
    msg = c.recv()
    inbox_file = os.path.join(tmp, "inbox", "note.txt")
    check("file_receive saves allowed file to inbox",
          msg["ok"] and os.path.exists(inbox_file) and open(inbox_file).read() == "hello Torn AI")

    # 15. sync_memory stores owner-approved items
    c.send({"type": "command", "id": "10", "name": "sync_memory",
            "args": {"items": [{"category": "Test", "text": "marker"}]}, "confirmed": True})
    msg = c.recv()
    check("sync_memory stores items", msg["ok"] and os.path.exists(os.path.join(tmp, "inbox", "synced-memory.json")))
    c.close()

    # 16. Revoked device cannot auth
    check("revoke returns True", companion.revoke(device_id))
    c = WSClient("127.0.0.1", port, client_ssl)
    msg = auth(c, device_id, secret)
    check("revoked device rejected at auth", msg["type"] == "auth_rejected" and "revoked" in msg["detail"])
    c.close()

    # 17. Audit log written
    audit = open(os.path.join(tmp, "audit.log")).read()
    check("audit log records pair/auth/command/revoke",
          all(k in audit for k in ("pair.ok", "auth.ok", "command.rejected", "device.revoked")))

    server.close()
    passed = sum(1 for _, ok in RESULTS if ok)
    print(f"\n{passed}/{len(RESULTS)} protocol tests passed, {len(RESULTS) - passed} failed")
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
