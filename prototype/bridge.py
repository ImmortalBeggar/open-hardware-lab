#!/usr/bin/env python3
"""
OHL dashboard bridge — zero dependencies, stdlib only.

Why this exists: browsers cannot open raw TCP sockets, so a web page can never speak
the OHWL v2 binary protocol directly. This process sits in between:

    Chrome  --HTTP/WebSocket-->  bridge.py  --OHWL v2/TCP-->  Open Hardware Lab daemon

It reuses the official SDK (termux_sdk/open_hw_lab.py) so protocol details stay in one place.

Run:
    python3 prototype/bridge.py [--port 8099] [--token TOKEN]

Then open http://127.0.0.1:8099 in Chrome on the same device.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import socket
import struct
import sys
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

HERE = os.path.dirname(os.path.abspath(__file__))
SDK_DIR = os.path.join(os.path.dirname(HERE), "termux_sdk")
sys.path.insert(0, SDK_DIR)

import open_hw_lab as ohl  # noqa: E402

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
INDEX = os.path.join(HERE, "index.html")


# --------------------------------------------------------------------------- websocket
def ws_accept_key(key: str) -> str:
    return base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()


def ws_frame(payload: bytes, opcode: int = 0x1) -> bytes:
    """Server -> client frame (never masked)."""
    n = len(payload)
    if n < 126:
        head = struct.pack("!BB", 0x80 | opcode, n)
    elif n < 65536:
        head = struct.pack("!BBH", 0x80 | opcode, 126, n)
    else:
        head = struct.pack("!BBQ", 0x80 | opcode, 127, n)
    return head + payload


def ws_read(conn: socket.socket) -> tuple[int, bytes] | None:
    """Read one client frame (masked). Returns None on clean close."""
    head = _recv(conn, 2)
    if len(head) < 2:
        return None
    b0, b1 = head[0], head[1]
    opcode = b0 & 0x0F
    masked = b1 & 0x80
    ln = b1 & 0x7F
    if ln == 126:
        ln = struct.unpack("!H", _recv(conn, 2))[0]
    elif ln == 127:
        ln = struct.unpack("!Q", _recv(conn, 8))[0]
    mask = _recv(conn, 4) if masked else b"\0\0\0\0"
    data = _recv(conn, ln) if ln else b""
    if masked:
        data = bytes(d ^ mask[i % 4] for i, d in enumerate(data))
    return opcode, data


def _recv(conn: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        try:
            chunk = conn.recv(n - len(buf))
        except OSError:
            break
        if not chunk:
            break
        buf.extend(chunk)
    return bytes(buf)


# --------------------------------------------------------------------------- bridge
class Bridge:
    def __init__(self, token: str | None = None):
        self.token = token or ohl.find_token()
        # Shows up in the consent notification as "web-dashboard".
        self.label = "web-dashboard"
        self._lock = threading.Lock()

    def client(self) -> "ohl.OpenHardwareLab":
        c = ohl.OpenHardwareLab(token=self.token)
        c.label = self.label
        c.connect()
        return c

    # -- one-shot calls, each on its own connection (daemon is per-connection) --
    def call(self, fn, *a, **kw):
        c = self.client()
        try:
            return fn(c, *a, **kw)
        finally:
            c.close()

    def info(self):
        return self.call(lambda c: c.info())

    def modules(self):
        return self.call(lambda c: c.list_modules())

    def snapshot_all(self):
        return self.call(lambda c: c.snapshot_all())

    def scan(self):
        return self.call(lambda c: c.scan())

    def logs(self, n=200):
        return self.call(lambda c: c.logs(n))

    def toggle(self, mod_id: int, enable: bool):
        return self.call(lambda c: c.toggle(mod_id, enable))

    def exec_cmd(self, mod_id: int, cmd: str):
        return self.call(lambda c: c.exec(mod_id, cmd))

    def status(self) -> dict:
        """Fast health probe used by the UI to show a banner."""
        try:
            t0 = time.time()
            ping = self.call(lambda c: c.ping())
            return {
                "connected": True,
                "ping": ping,
                "latency_ms": round((time.time() - t0) * 1000, 1),
                "token": bool(self.token),
            }
        except Exception as e:
            return {
                "connected": False,
                "token": bool(self.token),
                "error": _explain(e),
            }


def _explain(e: Exception) -> str:
    s = str(e)
    if isinstance(e, ConnectionRefusedError) or "cannot connect" in s or "cannot reach" in s:
        return ("Daemon not reachable on 127.0.0.1:47820. Open the Open Hardware Lab app "
                "and tap START SERVICE.")
    if "no token" in s.lower():
        return "No token found. Open the app once so it writes Downloads/ohl_token.txt."
    return f"{type(e).__name__}: {s}"


# --------------------------------------------------------------------------- http
class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    bridge: Bridge = None  # set in main()

    def log_message(self, fmt, *args):
        if os.environ.get("OHL_BRIDGE_VERBOSE"):
            sys.stderr.write("[bridge] " + (fmt % args) + "\n")

    # ---- helpers ----
    def _send(self, code: int, body: bytes, ctype: str):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _json(self, obj, code: int = 200):
        self._send(code, json.dumps(obj).encode(), "application/json")

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        try:
            if u.path in ("/", "/index.html"):
                with open(INDEX, "rb") as f:
                    self._send(200, f.read(), "text/html; charset=utf-8")
            elif u.path == "/api/status":
                self._json(self.bridge.status())
            elif u.path == "/api/info":
                self._json(self.bridge.info())
            elif u.path == "/api/modules":
                self._json(self.bridge.modules())
            elif u.path == "/api/scan":
                self._json(self.bridge.scan())
            elif u.path == "/api/snapshot_all":
                self._json(self.bridge.snapshot_all())
            elif u.path == "/api/logs":
                n = int(q.get("n", ["200"])[0])
                self._send(200, self.bridge.logs(n).encode(), "text/plain; charset=utf-8")
            elif u.path == "/ws":
                self._ws(q)
            else:
                self._send(404, b"not found", "text/plain")
        except Exception as e:
            self._json({"error": _explain(e), "trace": traceback.format_exc(limit=3)}, 500)

    def do_POST(self):
        u = urlparse(self.path)
        ln = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(ln) if ln else b"{}"
        try:
            body = json.loads(raw or b"{}")
        except ValueError:
            return self._json({"error": "bad json"}, 400)
        try:
            if u.path == "/api/toggle":
                res = self.bridge.toggle(int(body["module"]), bool(body["enable"]))
                self._json({"ok": True, "result": res})
            elif u.path == "/api/exec":
                res = self.bridge.exec_cmd(int(body["module"]), str(body["command"]))
                self._json({"ok": True, "result": res})
            else:
                self._json({"error": "not found"}, 404)
        except Exception as e:
            self._json({"error": _explain(e), "trace": traceback.format_exc(limit=3)}, 500)

    # ---- websocket stream ----
    def _ws(self, q):
        mods = []
        for part in (q.get("mods", [""])[0] or "").split(","):
            part = part.strip()
            if part:
                mods.append(int(part, 16) if part.lower().startswith("0x") else int(part))
        hz = int(q.get("hz", ["0"])[0] or 0)

        key = self.headers.get("Sec-WebSocket-Key")
        if not key:
            return self._send(400, b"websocket only", "text/plain")
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", ws_accept_key(key))
        self.end_headers()
        conn = self.connection
        # blocking reads for the reader thread; we stop it by closing the socket
        conn.settimeout(None)

        stop = threading.Event()

        def reader():
            # drain client control frames; close on CLOSE or socket end
            try:
                while not stop.is_set():
                    fr = _ws_read_safe(conn)
                    if fr is None or fr[0] == 0x8:
                        break
            finally:
                stop.set()

        threading.Thread(target=reader, daemon=True).start()

        if not mods:
            try:
                conn.sendall(ws_frame(json.dumps({"type": "error",
                                                  "error": "no modules requested"}).encode()))
            except OSError:
                pass
            stop.set()
            return

        # one daemon connection per module: the daemon streams a single module per subscription
        c = None
        try:
            c = self.bridge.client()
        except Exception as e:
            try:
                conn.sendall(ws_frame(json.dumps({"type": "error", "error": _explain(e)}).encode()))
            except OSError:
                pass
            return

        streams = []
        for m in mods:
            try:
                streams.append((m, c.stream(m, rate_hz=hz, count=0, timeout=30.0)))
            except Exception as e:
                try:
                    conn.sendall(ws_frame(json.dumps(
                        {"type": "error", "module": m, "error": _explain(e)}).encode()))
                except OSError:
                    pass

        send_lock = threading.Lock()

        def pump(mod_id, gen):
            try:
                for ts_ns, vals in gen:
                    if stop.is_set():
                        break
                    payload = json.dumps({"type": "sample", "module": mod_id,
                                          "ts": ts_ns, "values": [round(v, 6) for v in vals]})
                    with send_lock:
                        conn.sendall(ws_frame(payload.encode()))
            except Exception:
                pass

        threads = [threading.Thread(target=pump, args=(m, g), daemon=True) for m, g in streams]
        for t in threads:
            t.start()
        while not stop.is_set() and any(t.is_alive() for t in threads):
            time.sleep(0.2)
        stop.set()
        try:
            conn.sendall(ws_frame(b"", opcode=0x8))
        except OSError:
            pass
        try:
            c.close()
        except Exception:
            pass
        self.close_connection = True


def _ws_read_safe(conn) -> tuple[int, bytes] | None:
    try:
        return ws_read(conn)
    except Exception:
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8099)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--token", default=None)
    a = ap.parse_args()

    Handler.bridge = Bridge(a.token)
    st = Handler.bridge.status()
    print(f"OHL bridge on http://{a.host}:{a.port}")
    print(f"  token: {'found' if st.get('token') else 'MISSING'}")
    print(f"  daemon: {'up' if st.get('connected') else 'down -> ' + str(st.get('error'))}")
    srv = ThreadingHTTPServer((a.host, a.port), Handler)
    srv.daemon_threads = True
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
