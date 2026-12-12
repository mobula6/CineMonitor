#!/usr/bin/env python3
"""
probe_bmd.py - Blackmagic Camera Remote Protocol v5.0 diagnostic probe.

Features:
  - Zero-dependency Bonjour discovery (`_bmd-cam-control._tcp`) via macOS `dns-sd`.
  - Zero-dependency WebSocket signaling + SHA-256 double-salt authentication.
  - Captures device info, protocol version, initial SDP Offer, and checks REST API (:4444).
  - Cleanly sends `bye_message` (or `DisconnectEvent` in full WebRTC mode) so the phone never wedges.
  - Never hardcodes any PIN; supply via `--pin` or `BMD_PIN` environment variable.

Usage:
  python3 tools/probe_bmd.py --discover
  python3 tools/probe_bmd.py --host 192.168.1.10 --pin <PIN>
  BMD_PIN=<PIN> python3 tools/probe_bmd.py --host 192.168.1.10 --rest-check
"""

import argparse
import base64
import hashlib
import json
import os
import re
import socket
import ssl
import struct
import subprocess
import sys
import time
import urllib.request
import uuid

PROTO_MAJOR = 5
PROTO_MINOR = 0
_SALT1 = bytes.fromhex("0e7b97a67bd5d0ed")
_SALT2 = bytes.fromhex("55813b6755c037b1")


def password_hash(pin: str, nonce64: bytes) -> str:
    if len(nonce64) != 64:
        raise ValueError(f"Expected 64-byte nonce, got {len(nonce64)}")
    inner = hashlib.sha256(pin.encode("utf-8") + _SALT1).digest()
    return hashlib.sha256(nonce64 + inner + _SALT2).hexdigest()


def run_dnssd(args, secs=3.0) -> str:
    p = subprocess.Popen(
        ["script", "-q", "/dev/null", "dns-sd"] + args,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    time.sleep(secs)
    p.terminate()
    try:
        out, _ = p.communicate(timeout=1.0)
    except Exception:
        p.kill()
        out, _ = p.communicate()
    return out


def discover_cameras(timeout=3.5):
    print(f"[discovery] Browsing _bmd-cam-control._tcp.local. ({timeout}s)...")
    browse = run_dnssd(["-B", "_bmd-cam-control._tcp", "local."], timeout)
    instances = []
    for line in browse.splitlines():
        if "Add" in line and "_bmd-cam-control._tcp." in line:
            name = line.split("_bmd-cam-control._tcp.", 1)[1].strip()
            if name and name not in instances:
                instances.append(name)

    results = []
    for inst in instances:
        res = run_dnssd(["-L", inst, "_bmd-cam-control._tcp", "local."], 2.5)
        m = re.search(r"can be reached at\s+(\S+):(\d+)", res)
        host_local = m.group(1) if m else ""
        port = int(m.group(2)) if m else 2222
        txt_lines = [ln.strip() for ln in res.splitlines() if "=" in ln and "can be reached" not in ln]
        ip = ""
        if host_local:
            lk = run_dnssd(["-G", "v4", host_local], 2.0)
            mi = re.search(r"\b(\d+\.\d+\.\d+\.\d+)\b", lk)
            if mi:
                ip = mi.group(1)
        results.append({
            "instance": inst,
            "hostname": host_local,
            "ip": ip,
            "port": port,
            "txt": txt_lines,
        })
    return results


class SimpleWSClient:
    """Minimal RFC 6455 plain WebSocket client using Python stdlib only."""

    def __init__(self, host: str, port: int, timeout: float = 8.0):
        self.host = host
        self.port = port
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.buf = b""
        self._handshake()

    def _handshake(self):
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        req = (
            f"GET / HTTP/1.1\r\n"
            f"Host: {self.host}:{self.port}\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            f"Sec-WebSocket-Version: 13\r\n\r\n"
        ).encode("utf-8")
        self.sock.sendall(req)
        while b"\r\n\r\n" not in self.buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("Socket closed during WebSocket handshake")
            self.buf += chunk
        hdr, self.buf = self.buf.split(b"\r\n\r\n", 1)
        first_line = hdr.decode("latin1", errors="replace").splitlines()[0]
        if " 101 " not in first_line:
            raise ConnectionError(f"WebSocket upgrade rejected: {first_line}")

    def send_json(self, obj: dict):
        payload = json.dumps(obj).encode("utf-8")
        mask = os.urandom(4)
        header = bytearray([0x81])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header += struct.pack("!H", n)
        else:
            header.append(0x80 | 127)
            header += struct.pack("!Q", n)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + mask + masked)

    def _need(self, n: int):
        while len(self.buf) < n:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise EOFError("WebSocket closed")
            self.buf += chunk

    def recv_frame(self, timeout: float = 5.0):
        self.sock.settimeout(timeout)
        self._need(2)
        b0, b1 = self.buf[0], self.buf[1]
        opcode = b0 & 0x0F
        masked = (b1 & 0x80) != 0
        length = b1 & 0x7F
        off = 2
        if length == 126:
            self._need(off + 2)
            length = struct.unpack("!H", self.buf[off:off + 2])[0]
            off += 2
        elif length == 127:
            self._need(off + 8)
            length = struct.unpack("!Q", self.buf[off:off + 8])[0]
            off += 8
        if masked:
            self._need(off + 4)
            mask = self.buf[off:off + 4]
            off += 4
        self._need(off + length)
        payload = self.buf[off:off + length]
        self.buf = self.buf[off + length:]
        if masked:
            payload = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
        return opcode, payload

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


def probe_signaling(host: str, port: int, pin: str, wait_secs: float = 3.0):
    report = {"host": host, "port": port, "authorized": False, "messages": []}
    ws = SimpleWSClient(host, port)
    try:
        cnonce = os.urandom(32)
        info = {
            "uuid": str(uuid.uuid4()),
            "model_name": "MacBook",
            "device_name": "CineMonitor Probe",
            "slate_name": "CineMonitor",
            "proto_major": PROTO_MAJOR,
            "proto_minor": PROTO_MINOR,
        }
        ws.send_json({"type": "hello_request", "data": {"info": info, "nonce": cnonce.hex()}})
        _, raw = ws.recv_frame(timeout=5.0)
        hello = json.loads(raw.decode("utf-8"))
        data = hello.get("data") or {}
        report["hello_status"] = data.get("status")
        report["remote_info"] = data.get("info")
        print("[hello_response]", json.dumps({
            "status": report["hello_status"],
            "remote_info": report["remote_info"],
        }, ensure_ascii=False, indent=2))

        if data.get("status") == "busy":
            print("[warn] Camera reports busy (another controller is connected).")
            return report

        nonce64 = bytes.fromhex(data["nonce"])
        ws.send_json({"type": "conn_request", "data": {"password": password_hash(pin, nonce64)}})
        _, raw2 = ws.recv_frame(timeout=5.0)
        conn = json.loads(raw2.decode("utf-8"))
        status = (conn.get("data") or {}).get("status")
        report["conn_status"] = status
        report["authorized"] = (status == "authorized")
        print(f"[conn_response] status={status}")

        if report["authorized"]:
            deadline = time.time() + wait_secs
            while time.time() < deadline:
                try:
                    op, payload = ws.recv_frame(timeout=max(0.2, deadline - time.time()))
                    if op == 1:
                        m = json.loads(payload.decode("utf-8"))
                        mtype = m.get("type")
                        report["messages"].append(m)
                        print(f"[post-auth] type={mtype}")
                        if mtype == "sdp_offer":
                            sdp = (m.get("data") or {}).get("value", "")
                            print("  SDP lines:", len(sdp.splitlines()), "has_m_line:", "\nm=" in sdp)
                            for ln in sdp.splitlines():
                                if ln.startswith(("m=", "a=rtpmap:", "a=fmtp:", "a=fingerprint:", "a=sctp-port:")):
                                    print("   ", ln)
                            if "\nm=" not in sdp:
                                ws.send_json({
                                    "type": "sdp_answer",
                                    "data": {"value": "v=0\r\no=- 1 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\na=group:BUNDLE\r\n"},
                                })
                except socket.timeout:
                    break
            # Polite pre-DC bye so the phone listener does not wedge for 20s
            ws.send_json({"type": "bye_message", "data": {"reason": "app_suspended"}})
            time.sleep(0.3)
    finally:
        ws.close()
    return report


def probe_rest_api(host: str, port: int = 4444):
    ctx = ssl._create_unverified_context()
    url = f"https://{host}:{port}/control/api/v1/system/product"
    print(f"[rest] Probing {url} ...")
    try:
        req = urllib.request.Request(url, method="GET")
        with urllib.request.urlopen(req, timeout=3.0, context=ctx) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            print(f"[rest] HTTP {resp.status}: {body}")
            return True
    except Exception as e:
        print(f"[rest] Unavailable ({e})")
        return False


def main():
    ap = argparse.ArgumentParser(description="Blackmagic Camera Remote Protocol v5.0 Probe")
    ap.add_argument("--discover", action="store_true", help="Discover _bmd-cam-control._tcp via Bonjour")
    ap.add_argument("--host", help="Camera IP address")
    ap.add_argument("--port", type=int, default=2222, help="Remote Camera port (default: 2222)")
    ap.add_argument("--pin", default=os.environ.get("BMD_PIN", ""), help="Camera PIN (or set BMD_PIN env var)")
    ap.add_argument("--rest-check", action="store_true", help="Also probe HTTPS REST API on port 4444")
    ap.add_argument("--json-out", help="Optional path to write JSON report")
    args = ap.parse_args()

    host = args.host
    port = args.port

    if args.discover or not host:
        cams = discover_cameras()
        print("[discovery] Found:", json.dumps(cams, ensure_ascii=False, indent=2))
        if not host:
            if not cams or not cams[0].get("ip"):
                print("[error] No active _bmd-cam-control._tcp camera found on LAN. Wake iPhone & foreground Blackmagic Camera.")
                return 1
            host = cams[0]["ip"]
            port = cams[0]["port"]

    if args.rest_check:
        probe_rest_api(host, 4444)

    if not args.pin:
        print("[info] No --pin or BMD_PIN provided; skipping authenticated WebSocket handshake.")
        return 0

    report = probe_signaling(host, port, args.pin)
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as f:
            json.dump(report, f, ensure_ascii=False, indent=2)
        print(f"[saved] {args.json_out}")
    return 0 if report.get("authorized") else 2


if __name__ == "__main__":
    sys.exit(main())
