#!/usr/bin/env python3
"""
Ptilo — Open Hardware Lab (OHL) - Termux / shell SDK.  Zero dependencies.

Transport: TCP 127.0.0.1:47820 (loopback only) + shared token.
The daemon writes the token to Downloads/ohl_token.txt; this client finds it automatically.
Wire protocol stays OHWL v2 for backward compatibility.

Quick start (one copy-paste):
    curl -fsSL https://raw.githubusercontent.com/ImmortalBeggar/ptilo/main/termux_sdk/ptilo.py -o ~/ptilo.py && python3 ~/ptilo.py up

Commands:
    up                     start the app service if possible, then show info
    info | about | scan | list
    sensors [on|off|max]     sensor presets: enable all / disable all / unlock max rate
    defaults                apply the tier-aware safe module loadout
    access [status | mode ask|allow|deny | allow|deny <label> | clear [label]]
                            who may use the daemon, and when it must ask you first
    update [check|channel] [beta|stable]   beta update channel (install is app-only)
    push <file> [name]      upload a file to Google Drive (needs PTILO_DRIVE_TOKEN)
    manifest [file]         write a hardware_manifest.json snapshot
    logcsv <id> <sec> [hz] [file]   stream one module to CSV
    experiment <name> [sec] [hz]    bundle manifest + CSV + logs + CITATION.bib
    new <name> [path]               scaffold a hot-loadable .ptiloexp script
    run <file.ptiloexp|.ohlexp> [outdir]  execute a script into a bundle
    scripts [dir]                   list .ptiloexp/.ohlexp scripts (~/ohl-scripts)
    logs [n]
    enable|disable <id>     id accepts 0x20 or 32
    snapshot <id> | snapshot-all | watch <id> [sec]
    stream <id> [hz] [count]  push samples at hz (0 = module default), count 0 = endless
    exec <id> <cmd...>      run a module command (cpu bench, gpu bench, npu conv ...)
    bench                  quick CPU + GPU benchmark via exec
    panic | ping

Mesh Labs (offline, daemon required):
    mesh peers                list discovered mesh peers
    mesh rooms                list known mesh rooms
    mesh ping <host:port>     raw OHWL PING to a peer, round-trip ms
    mesh exec <host:port> <mod_id> <cmd...>
                              run a module command directly on a remote peer
    mesh score <mod_id>       show peers advertising the module

Telegram bridge (bring-your-own API id/hash from my.telegram.org):
    tg <command>            standalone Telethon client for chats / topic forums / files
                            (setup, login, me, dialogs, create-group, create-forum,
                             create-topic, topics, send, sendfile, history, watch, join)

Compute shortcuts (real hardware work, not simulations):
    gpu [size] [iters]                     GPU throughput benchmark
    shader <w> <h> <fragment-shader>       run GLSL on the GPU, prints digest + sample
    shadersave <w> <h> <out.png> <glsl>    run GLSL on the GPU and save the pixel output
    audio rms|fft|tone|chirp ...           audio DSP (mic / tone / ultrasonic chirp)
    models                                 list .tflite models the daemon can load
    infer <model> [v1,v2,...]              run a .tflite model (NNAPI/GPU delegate)
    inferbench <model> [n]                 timed inference runs, mean/min/max ms
    delegate cpu|nnapi|gpu|auto            pick the inference accelerator

Hardware I/O (all real device hardware):
    gnss [info|status|raw [n]|rawsave]     fix + satellites, raw clock/pseudorange epochs
    nmea [n]                               last n raw NMEA sentences (default 40)
    nmeasave                               save the NMEA ring buffer to a .nmea file
    rate <id> <hz>                         change a sensor sample rate (0 = default)
    cam [info|luma|motion] [id] [frames]   camera luminance / motion energy
    ble [scan] [ms]                        scan nearby BLE devices
    wifi [scan] [ms]                       scan nearby Wi-Fi access points
    torch [on|off|toggle]                  camera flashlight
    usb [list]                             list attached USB/OTG devices
    usb permission <n|vid:pid>             request USB access (system dialog)
    usb open <n|vid:pid> [interface]       claim interface, locate bulk endpoints
    usb read [bytes] [timeout-ms]          bulk IN  -> hex + ascii
    usb write text <string> | write hex <..>   bulk OUT
    usb control <reqType> <req> <value> <index> <len|hex|->
    usb close | usb status
    nfc                                    NFC adapter state
    alarm <id> [--above X|--below Y] [--axis N] [--hz N] [--seconds S]
                                           edge-triggered monitor: vibrate/say on cross
    vibrate [ms] [amp] | vibrate pattern a,b,c | vibrate stop
    say <text>                             text-to-speech
    stt [info|listen [ms] [lang]|stop]     speech-to-text via the system recognizer
    display [info|modes|hdr|brightness]    panel matrix: refresh, modes, HDR, brightness
    touch [info|setup|on [s]|off|watch [s]]  buttons + digitizer via accessibility
    hardware                               run a quick probe of all of the above

Files produced by the app (camera shots, WAV recordings, shader PNGs):
    shot [cameraId]                        capture a JPEG on the device
    record [ms]                            record a WAV from the microphone
    outls [dir]                            list files produced by the daemon
    pull <remote> [local]                  download a file to this shell
"""
from __future__ import annotations

import datetime
import json
import urllib.request
import math
import os
import re
import socket
import struct
import subprocess
import sys
import time
from typing import Any, Dict, List, Optional, Tuple

MAGIC = b"OHWL"
VERSION = 2
SDK_VERSION = "0.18.0"
HOST = "127.0.0.1"
PORT = int(os.environ.get("OHL_PORT", "47820"))
PORT_FALLBACKS = [PORT, 47821, 47822, 47823]
TOKEN_ENV = "OHL_TOKEN"

TOKEN_PATHS = [
    os.environ.get("OHL_TOKEN_FILE", ""),
    "/sdcard/Download/ohl_token.txt",
    "/storage/emulated/0/Download/ohl_token.txt",
    "/sdcard/Downloads/ohl_token.txt",
    os.path.expanduser("~/ohl_token.txt"),
    os.path.expanduser("~/storage/downloads/ohl_token.txt"),
    "/data/user/0/ai.antigem/files/usr/tmp/ohl_token.txt",
    "/data/user/0/ai.antigem/files/home/ohl_token.txt",
]

OP_PING, OP_SCAN, OP_LIST, OP_TOGGLE = 0x00, 0x01, 0x02, 0x03
OP_EXEC, OP_SNAPSHOT, OP_SNAPSHOT_ALL, OP_INFO = 0x04, 0x05, 0x06, 0x07
OP_HELLO, OP_LOGS, OP_PANIC = 0x08, 0x09, 0x7F
OP_FILE, OP_FILES = 0x0A, 0x0B
OP_SUBSCRIBE, OP_UNSUBSCRIBE = 0x0C, 0x0D
OP_DEFAULTS = 0x0E
OP_COMPUTE_OFFLOAD = 0x44
OP_UPDATE = 0x19
OP_ACCESS = 0x1A
OP_DOCTOR = 0x7E
OP_PANIC = 0x7F
FLAG_PUSH = 0x01

ST_OK = 0x00
STATUS_NAMES = {
    0x00: "OK", 0x01: "BAD_REQUEST", 0x02: "NOT_FOUND", 0x03: "DENIED",
    0x04: "NOT_ENABLED", 0x05: "PANICKED", 0x06: "INTERNAL", 0x07: "TOO_LARGE",
}
FLAG_ENABLE, FLAG_EXPOSE_TERMUX, FLAG_EXPOSE_SET = 0x01, 0x02, 0x04

# Friendly module ids
MOD_CPU, MOD_GPU, MOD_NPU = 0x01, 0x02, 0x03
MOD_MAG, MOD_ACCEL, MOD_GYRO, MOD_BARO, MOD_LIGHT, MOD_PROX = 0x04, 0x05, 0x06, 0x07, 0x08, 0x09
MOD_TORCH, MOD_POWER = 0x0B, 0x0D
MOD_AUDIO, MOD_LITERT = 0x0A, 0x11
MOD_GNSS, MOD_CAMERA, MOD_BLE, MOD_WIFI = 0x0C, 0x0E, 0x0F, 0x10
MOD_USB, MOD_NFC, MOD_HAPTICS, MOD_TTS = 0x12, 0x13, 0x14, 0x15
MOD_STT, MOD_DISPLAY, MOD_TOUCH = 0x16, 0x17, 0x18


class OhlError(RuntimeError):
    def __init__(self, status: int, message: str):
        self.status = status
        self.status_name = STATUS_NAMES.get(status, f"0x{status:02x}")
        super().__init__(f"OHWL {self.status_name} (0x{status:02x}): {message}")


def find_token() -> Optional[str]:
    t = os.environ.get(TOKEN_ENV)
    if t:
        return t.strip()
    for p in TOKEN_PATHS:
        if not p:
            continue
        try:
            if os.path.isfile(p):
                s = open(p, "r", encoding="utf-8", errors="ignore").read().strip()
                if s:
                    return s
        except Exception:
            continue
    return None


def start_service() -> bool:
    """Best effort: ask Android to start the foreground service."""
    cmds = [
        ["am", "startservice", "-n", "com.openhwlab/.core.OpenHwLabService"],
        ["am", "start", "-n", "com.openhwlab/.ui.MainActivity"],
    ]
    for c in cmds:
        try:
            if subprocess.run(c, capture_output=True, timeout=8).returncode == 0:
                return True
        except Exception:
            continue
    return False


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise OhlError(0x06, "connection closed")
        buf.extend(chunk)
    return bytes(buf)


class OpenHardwareLab:
    def __init__(self, host: str = HOST, port: int = PORT, token: Optional[str] = None, timeout: float = 45.0):
        self.host, self.port = host, port
        self.token = token or find_token()
        # Self-declared label shown in the app's consent notification. It is a hint, not proof
        # of identity: any app that can read the token can claim any label.
        self.label = (os.environ.get("OHL_CLIENT")
                      or ("termux" if os.environ.get("TERMUX_VERSION") else "python"))
        self.timeout = timeout
        self.sock: Optional[socket.socket] = None
        self._authed = False

    def connect(self) -> "OpenHardwareLab":
        if self.sock is not None and self._authed:
            return self
        self._authed = False
        self.sock = None
        if not self.token:
            raise OhlError(0x03, "no token found. Open the Open Hardware Lab app once "
                                "(or set OHL_TOKEN / OHL_TOKEN_FILE).")
        last_err: Optional[Exception] = None
        for port in PORT_FALLBACKS:
            try:
                s = socket.create_connection((self.host, port), timeout=3.0)
                s.settimeout(self.timeout)
                self.sock = s
                self.port = port
                break
            except OSError as e:
                last_err = e
        if self.sock is None:
            raise last_err or OhlError(0x06, "cannot connect")
        self._authed = True
        self._rpc(OP_HELLO, payload=self._hello_payload(), _no_autoconnect=True)
        return self

    def _hello_payload(self) -> bytes:
        return (self.token + "\n" + self.label).encode()

    def close(self) -> None:
        if self.sock is not None:
            try:
                self.sock.close()
            finally:
                self.sock = None
        self._authed = False

    def __enter__(self) -> "OpenHardwareLab":
        return self.connect()

    def __exit__(self, a, b, c) -> None:
        self.close()

    def _recv(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf)) if self.sock else b""
            if not chunk:
                raise OhlError(0x06, "connection closed")
            buf.extend(chunk)
        return bytes(buf)

    def _rpc(self, op: int, mod_id: int = 0, flags: int = 0, payload: bytes = b"", _no_autoconnect: bool = False) -> Tuple[int, bytes]:
        if not _no_autoconnect and (self.sock is None or not self._authed):
            self.connect()
        if self.sock is None:
            raise OhlError(0x06, "not connected")
        self.sock.sendall(struct.pack("<4sBBBBI", MAGIC, VERSION, op & 0xFF, mod_id & 0xFF, flags & 0xFF, len(payload)) + payload)
        try:
            head = self._recv(20)
        except socket.timeout:
            raise OhlError(
                0x06,
                "daemon did not answer in time. If this is the first request from this client, "
                "approve the access notification (or set ACCESS CONTROL to ALLOW in the app)."
            )
        magic, ver, status, _mod, _fl, ts_ns, rlen = struct.unpack("<4sBBBBQI", head)
        if magic != MAGIC:
            raise OhlError(0x06, f"bad magic {magic!r}")
        if ver != VERSION:
            raise OhlError(0x06, f"protocol mismatch (daemon {ver}, client {VERSION})")
        body = self._recv(rlen) if rlen else b""
        if status != ST_OK:
            raise OhlError(status, body.decode("utf-8", errors="replace"))
        return ts_ns, body

    # ---- API ----
    def ping(self) -> str:
        return self._rpc(OP_PING)[1].decode()

    def info(self) -> Dict[str, Any]:
        return json.loads(self._rpc(OP_INFO)[1])

    def apply_defaults(self) -> Dict[str, Any]:
        """Enable the tier-aware safe defaults on the daemon (power + accel/mag/baro)."""
        return json.loads(self._rpc(OP_DEFAULTS)[1])

    def scan(self) -> Dict[str, Any]:
        return json.loads(self._rpc(OP_SCAN)[1])

    def access(self, command: str = "status") -> Dict[str, Any]:
        """Read or change the consent policy. e.g. `access`, `access mode allow`.

        Changing policy needs approval in ASK mode, so a prompt may appear.
        """
        return json.loads(self._rpc(OP_ACCESS, payload=command.encode())[1])

    def update(self, command: str = "") -> Dict[str, Any]:
        """Beta update channel. `update`, `update check`, `update channel beta`.

        Installing is deliberately app-only: the user confirms in Android's installer.
        """
        return json.loads(self._rpc(OP_UPDATE, payload=command.encode())[1])

    def list_modules(self) -> Dict[str, Any]:
        return json.loads(self._rpc(OP_LIST)[1])

    def read_file_chunk(self, path: str, offset: int = 0):
        """Return (total_size, chunk_bytes) for a daemon-produced file."""
        ts, body = self._rpc(OP_FILE, payload=struct.pack("<I", offset) + path.encode())
        total = struct.unpack("<I", body[:4])[0]
        return total, body[4:]

    def list_files(self, path: str = "") -> str:
        return self._rpc(OP_FILES, payload=path.encode())[1].decode("utf-8", errors="replace")

    def logs(self, n: int = 100) -> str:
        return self._rpc(OP_LOGS, payload=bytes([min(max(n, 1), 255)]))[1].decode("utf-8", errors="replace")

    def snapshot(self, mod_id: int) -> Tuple[int, List[float]]:
        ts, body = self._rpc(OP_SNAPSHOT, mod_id=mod_id)
        n = len(body) // 4
        return ts, (list(struct.unpack("<" + "f" * n, body)) if n else [])

    def snapshot_all(self) -> Dict[str, Any]:
        return json.loads(self._rpc(OP_SNAPSHOT_ALL)[1])

    def stream(self, mod_id: int, rate_hz: int = 0, count: int = 0, timeout: float = 45.0):
        """Yield (ts_ns, values) push frames from a dedicated streaming connection.

        rate_hz 0 asks the daemon for the module's configured rate; count 0 streams until
        the caller stops. The connection is closed and the stream unsubscribed on exit.
        """
        token = self.token or find_token()
        if not token:
            raise OhlError(0x03, "no token found. Open the Open Hardware Lab app once.")
        sock = None
        last_err: Optional[Exception] = None
        for port in PORT_FALLBACKS:
            try:
                sock = socket.create_connection((self.host, port), timeout=3.0)
                sock.settimeout(timeout)
                self.port = port
                break
            except OSError as e:
                last_err = e
                sock = None
        if sock is None:
            raise last_err or OhlError(0x06, "cannot connect")

        def read_resp():
            magic, ver, status, _mod, fl, ts_ns, rlen = struct.unpack(
                "<4sBBBBQI", _recv_exact(sock, 20))
            if magic != MAGIC:
                raise OhlError(0x06, f"bad magic {magic!r}")
            if ver != VERSION:
                raise OhlError(0x06, f"protocol mismatch (daemon {ver}, client {VERSION})")
            body = _recv_exact(sock, rlen) if rlen else b""
            if status != ST_OK:
                raise OhlError(status, body.decode("utf-8", errors="replace"))
            return fl, ts_ns, body

        try:
            hello = (token + "\n" + self.label).encode()
            sock.sendall(struct.pack("<4sBBBBI", MAGIC, VERSION, OP_HELLO, 0, 0, len(hello)) + hello)
            read_resp()
            sub = struct.pack("<I", max(0, int(rate_hz)))
            sock.sendall(struct.pack("<4sBBBBI", MAGIC, VERSION, OP_SUBSCRIBE,
                                     mod_id & 0xFF, 0, len(sub)) + sub)
            read_resp()  # subscribe ack
            n = 0
            while count <= 0 or n < count:
                fl, ts_ns, body = read_resp()
                if not (fl & FLAG_PUSH):
                    continue
                k = len(body) // 4
                vals = list(struct.unpack("<" + "f" * k, body[:k * 4])) if k else []
                n += 1
                yield ts_ns, vals
        finally:
            try:
                sock.sendall(struct.pack("<4sBBBBI", MAGIC, VERSION, OP_UNSUBSCRIBE,
                                         mod_id & 0xFF, 0, 0))
            except Exception:
                pass
            try:
                sock.close()
            except Exception:
                pass

    def toggle(self, mod_id: int, enable: bool, expose: bool = True) -> str:
        flags = (FLAG_ENABLE if enable else 0) | FLAG_EXPOSE_SET | (FLAG_EXPOSE_TERMUX if expose else 0)
        return self._rpc(OP_TOGGLE, mod_id=mod_id, flags=flags)[1].decode()

    def enable(self, m: int) -> str:
        return self.toggle(m, True)

    def disable(self, m: int) -> str:
        return self.toggle(m, False)

    def exec(self, mod_id: int, command: str) -> str:
        return self._rpc(OP_EXEC, mod_id=mod_id, payload=command.encode())[1].decode("utf-8", errors="replace")

    def panic(self) -> str:
        return self._rpc(OP_PANIC)[1].decode()

    # ---- raw-socket OHWL to a remote peer (mesh direct exec / ping) ----
    def _ohwl_raw(self, host: str, port: int, op: int, mod_id: int, flags: int, payload: bytes,
                  timeout: float = 5.0) -> Tuple[int, bytes]:
        """Send one OHWL v2 frame to host:port and return (status, body)."""
        import socket as _socket
        s = _socket.create_connection((host, port), timeout=timeout)
        try:
            s.settimeout(timeout)
            s.sendall(struct.pack("<4sBBBBI", MAGIC, VERSION, op & 0xFF, mod_id & 0xFF,
                                  flags & 0xFF, len(payload)) + payload)
            head = self._recv_n(s, 20)
            magic, ver, status, _mod, _fl, ts_ns, rlen = struct.unpack("<4sBBBBQI", head)
            if magic != MAGIC:
                raise OhlError(0x06, f"bad magic from {host}:{port}")
            body = self._recv_n(s, rlen) if rlen else b""
            return status, body
        finally:
            s.close()

    def _recv_n(self, s, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            chunk = s.recv(n - len(buf))
            if not chunk:
                raise OhlError(0x06, "connection closed by peer")
            buf.extend(chunk)
        return bytes(buf)


def _id(s: str) -> int:
    s = s.strip().lower()
    return int(s, 16) if s.startswith("0x") else int(s, 0)


def exec_json(ohl: OpenHardwareLab, mod_id: int, command: str) -> Dict[str, Any]:
    """Run a module command that answers JSON; never raises on a non-JSON reply."""
    raw = ohl.exec(mod_id, command)
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, dict) else {"result": parsed}
    except (ValueError, TypeError):
        return {"raw": str(raw)}


def out(obj: Any) -> None:
    print(json.dumps(obj, indent=2, ensure_ascii=False) if isinstance(obj, (dict, list)) else obj)


def ensure_up(ohl: OpenHardwareLab) -> None:
    try:
        ohl.connect()
        return
    except (ConnectionRefusedError, socket.timeout, OSError) as e:
        if isinstance(e, OhlError):
            raise
    if not find_token():
        print("No token found — open the Open Hardware Lab app once to create it.", file=sys.stderr)
    start_service()
    for _ in range(12):
        try:
            time.sleep(0.5)
            ohl.connect()
            return
        except Exception:
            continue
    raise OhlError(0x06, "cannot reach the daemon. Open the app, tap Start service, then retry.")




def _stamp() -> str:
    return datetime.datetime.now().strftime("%Y%m%d-%H%M%S")


def _iso_now() -> str:
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def build_manifest(ohl: OpenHardwareLab) -> Dict[str, Any]:
    info = ohl.info()
    scan = ohl.scan()
    listing = ohl.list_modules()
    return {
        "generatedAt": _iso_now(),
        "software": {
            "name": "Open Hardware Lab",
            "version": info.get("version"),
            "protocol": info.get("protocol", VERSION),
            "sdk": SDK_VERSION,
            "license": "MIT",
        },
        "device": scan,
        "modules": listing.get("modules", []),
        "enabledCount": listing.get("enabledCount"),
        "panicked": listing.get("panicked"),
    }


def _citation(name: str) -> str:
    return (
        "@misc{ohl,\n"
        f"  title        = {{Open Hardware Lab experiment: {name}}},\n"
        "  author       = {Gorky Abrol (ImmortalBeggar) and friends},\n"
        f"  year         = {{{datetime.date.today().year}}},\n"
        "  note         = {Android hardware instrumentation via the OHWL v2 protocol},\n"
        "  howpublished = {MIT-licensed software; datasets CC BY-SA 4.0}\n"
        "}\n"
    )


def cmd_sensors(ohl: OpenHardwareLab, args: List[str]) -> int:
    """Sensor presets: sensors | sensors on | sensors off | sensors max."""
    sub = args[0].lower() if args else "list"
    mods = ohl.list_modules().get("modules", [])
    sensors = [m for m in mods if m.get("category") == "Sensor"]
    if sub in ("list", "ls"):
        out(ohl.scan().get("sensors", []))
        return 0
    if sub not in ("on", "off", "max", "unlock"):
        print("usage: sensors [list|on|off|max]", file=sys.stderr)
        return 2
    result = {"requested": sub, "ok": [], "skipped": []}
    for m in sensors:
        mid = m["id"]
        try:
            if sub == "max":
                ohl.exec(mid, "rate max")
            if sub in ("on", "max"):
                ohl.enable(mid)
            else:
                ohl.toggle(mid, False)
            result["ok"].append(m["key"])
        except OhlError as e:
            result["skipped"].append({"key": m["key"], "why": str(e)})
    result["enabled"] = len([m for m in sensors if m["enabled"]])
    out(result)
    return 0


def cmd_touch(ohl: OpenHardwareLab, args: List[str]) -> int:
    """Touch & buttons: info | setup | on [s] | off | watch [s] | events [n] | keys [n]."""
    sub = args[0].lower() if args else "info"
    ohl.enable(MOD_TOUCH)
    if sub in ("info", "status", "setup"):
        out(exec_json(ohl, MOD_TOUCH, sub if sub != "status" else "info"))
        return 0
    if sub in ("on", "start", "capture"):
        secs = args[1] if len(args) > 1 else "30"
        res = exec_json(ohl, MOD_TOUCH, "on " + secs)
        out(res)
        if res.get("error"):
            print("Enable Settings > Accessibility > Installed services > Open Hardware Lab,")
            print('turn on "Touch & buttons", then run this again.', file=sys.stderr)
            return 1
        return 0
    if sub in ("off", "stop"):
        out(exec_json(ohl, MOD_TOUCH, "off"))
        return 0
    if sub == "events":
        out(exec_json(ohl, MOD_TOUCH, "events " + (args[1] if len(args) > 1 else "50")))
        return 0
    if sub == "keys":
        out(exec_json(ohl, MOD_TOUCH, "keys " + (args[1] if len(args) > 1 else "50")))
        return 0
    if sub == "wait":
        ms = args[1] if len(args) > 1 else "5000"
        seq = (" " + args[2]) if len(args) > 2 else ""
        out(exec_json(ohl, MOD_TOUCH, "wait " + ms + seq))
        return 0
    if sub == "clear":
        out(exec_json(ohl, MOD_TOUCH, "clear"))
        return 0
    if sub == "watch":
        # Turn capture on, then print each event as it lands until the window ends.
        secs = int(args[1]) if len(args) > 1 and args[1].isdigit() else 15
        started = exec_json(ohl, MOD_TOUCH, "on %d" % secs)
        if started.get("error"):
            out(started)
            return 1
        print("capturing for %ds - tap the screen now (touches are not delivered)" % secs,
              file=sys.stderr)
        seq, deadline = 0, time.time() + secs
        while time.time() < deadline:
            res = exec_json(ohl, MOD_TOUCH, "wait 1000 %d" % seq)
            ev = res.get("event")
            if ev:
                seq = ev.get("seq", seq)
                pts = ev.get("pt") or []
                print("seq=%s %-12s p=%s (%.0f, %.0f) pr=%.2f" % (
                    ev.get("seq"), ev.get("a"), ev.get("p"),
                    ev.get("x", 0.0), ev.get("y", 0.0), ev.get("pr", 0.0)))
                if len(pts) > 1:
                    print("   pointers: " + " ".join(
                        "(%.0f,%.0f)" % (p.get("x", 0), p.get("y", 0)) for p in pts))
        exec_json(ohl, MOD_TOUCH, "off")
        return 0
    print("usage: touch [info|setup|on [s]|off|watch [s]|events [n]|keys [n]|wait [ms] [seq]|clear]",
          file=sys.stderr)
    return 2


def cmd_manifest(ohl: OpenHardwareLab, args: List[str]) -> int:
    m = build_manifest(ohl)
    if args:
        path = os.path.expanduser(args[0])
        with open(path, "w") as f:
            json.dump(m, f, indent=2)
        out({"path": os.path.abspath(path), "modules": len(m["modules"])})
    else:
        out(m)
    return 0


def cmd_logcsv(ohl: OpenHardwareLab, args: List[str]) -> int:
    if not args:
        print("usage: logcsv <id> <seconds> [hz] [file]", file=sys.stderr)
        return 2
    mid = _id(args[0])
    secs = float(args[1]) if len(args) > 1 else 5.0
    hz = float(args[2]) if len(args) > 2 else 20.0
    path = os.path.expanduser(args[3]) if len(args) > 3 else f"ohl-{mid:02x}-{_stamp()}.csv"
    ohl.enable(mid)
    count = max(1, int(secs * hz))
    rows = 0
    with open(path, "w") as f:
        for ts, vals in ohl.stream(mid, int(hz), count):
            if rows == 0:
                f.write("ts_ns," + ",".join(f"v{i}" for i in range(len(vals))) + "\n")
            f.write(str(ts) + "," + ",".join(repr(float(v)) for v in vals) + "\n")
            rows += 1
    out({"path": os.path.abspath(path), "rows": rows, "id": mid, "hz": hz, "seconds": secs})
    return 0


def cmd_experiment(ohl: OpenHardwareLab, args: List[str]) -> int:
    name = args[0] if args else "experiment"
    secs = float(args[1]) if len(args) > 1 else 10.0
    hz = float(args[2]) if len(args) > 2 else 10.0
    safe = re.sub(r"[^A-Za-z0-9._-]+", "-", name).strip("-")[:48] or "experiment"
    root = os.path.join(os.path.expanduser("~"), "ohl-experiments", f"{safe}-{_stamp()}")
    os.makedirs(root, exist_ok=True)

    manifest = build_manifest(ohl)
    with open(os.path.join(root, "hardware_manifest.json"), "w") as f:
        json.dump(manifest, f, indent=2)

    enabled = [m for m in manifest["modules"] if m.get("enabled")]
    rows = 0
    keys: List[str] = []
    with open(os.path.join(root, "sensors.csv"), "w") as f:
        f.write("ts_ns,id,key,values\n")
        end = time.time() + max(0.1, secs)
        interval = 1.0 / max(0.1, hz)
        while time.time() < end:
            snap = ohl.snapshot_all()
            ts = snap.get("tsNs", 0)
            for s in snap.get("snapshots", []):
                vals = s.get("values") or []
                if not vals:
                    continue
                key = s.get("key", "")
                if key not in keys:
                    keys.append(key)
                f.write(f"{ts},{s.get('id')},{key}," + ";".join(repr(float(v)) for v in vals) + "\n")
                rows += 1
            time.sleep(interval)

    with open(os.path.join(root, "daemon.log"), "w") as f:
        f.write(ohl.logs(400))
    with open(os.path.join(root, "CITATION.bib"), "w") as f:
        f.write(_citation(name))
    with open(os.path.join(root, "README.md"), "w") as f:
        f.write(
            f"# {name}\n\n"
            f"Generated {manifest['generatedAt']} by ptilo.py {SDK_VERSION}.\n\n"
            f"- device: {manifest['device'].get('model') or manifest['device'].get('device') or 'unknown'}\n"
            f"- modules: {len(manifest['modules'])} total, {len(enabled)} enabled\n"
            f"- samples: {rows} rows over {secs:g}s at {hz:g} Hz\n"
            f"- files: hardware_manifest.json, sensors.csv, daemon.log, CITATION.bib\n\n"
            "Software: MIT. Datasets: CC BY-SA 4.0.\n"
        )
    out({"dir": os.path.abspath(root), "rows": rows, "seconds": secs, "hz": hz,
         "keys": keys, "modules": len(manifest["modules"]), "enabled": len(enabled)})
    return 0




# --------------------------------------------------------------------------- #
# .ptiloexp hot-loadable experiment scripts                                       #
#                                                                               #
# A .ptiloexp file is plain JSON. It needs no APK rebuild: it orchestrates the    #
# modules that are already running. Module refs accept "0x20", 32, or a key.    #
# --------------------------------------------------------------------------- #

def _safe_slug(name: str) -> str:
    return re.sub(r"[^A-Za-z0-9._-]+", "-", str(name)).strip("-")[:48] or "experiment"


def _module_map(listing: Dict[str, Any]) -> Dict[str, int]:
    mm: Dict[str, int] = {}
    for m in listing.get("modules", []):
        key = m.get("key")
        mid = m.get("id")
        if key is not None and mid is not None:
            mm[str(key)] = int(mid)
    return mm


def _resolve_ref(ref: Any, mm: Dict[str, int]) -> int:
    if isinstance(ref, int):
        return ref
    s = str(ref).strip()
    low = s.lower()
    if low.startswith("0x"):
        return int(low, 16)
    if low.isdigit():
        return int(low)
    if s in mm:
        return mm[s]
    hits = [v for k, v in mm.items() if k.lower() == low or k.startswith(s)]
    if len(hits) == 1:
        return hits[0]
    raise ValueError(f"unknown module reference: {ref!r}")


def _series_stats(path: str) -> Dict[str, Any]:
    """Per-key, per-axis count/min/max/mean/std for a CSV written by a step."""
    groups: Dict[str, List[List[float]]] = {}
    try:
        with open(path) as f:
            header = f.readline().rstrip("\n").split(",")
            has_key = "key" in header
            ki = header.index("key") if has_key else -1
            vi = header.index("values") if "values" in header else -1
            for line in f:
                parts = line.rstrip("\n").split(",")
                if len(parts) < 2:
                    continue
                try:
                    if has_key and vi >= 0:
                        key = parts[ki] if ki < len(parts) else "?"
                        raw = parts[vi] if vi < len(parts) else ""
                        vals = [float(x) for x in raw.split(";") if x != ""]
                    else:
                        key = os.path.basename(path)
                        vals = [float(x) for x in parts[1:] if x != ""]
                except ValueError:
                    continue
                if vals:
                    groups.setdefault(key, []).append(vals)
    except OSError:
        return {}
    out_map: Dict[str, Any] = {}
    for key, rows in groups.items():
        axes = max((len(r) for r in rows), default=0)
        per_axis = []
        for a in range(axes):
            col = [r[a] for r in rows if a < len(r)]
            n = len(col)
            if not n:
                continue
            mean = sum(col) / n
            var = sum((x - mean) ** 2 for x in col) / n
            per_axis.append({"axis": a, "n": n, "min": min(col), "max": max(col),
                             "mean": mean, "std": math.sqrt(var)})
        out_map[key] = {"rows": len(rows), "axes": per_axis}
    return out_map


OHLEXP_TEMPLATE: Dict[str, Any] = {
    "$schema": "ohlexp/1",
    "name": "my-experiment",
    "description": "Module refs accept 0x21, 33, or a module key. Edit steps, then: "
                   "python3 ~/ptilo.py run this-file.ptiloexp",
    "enable": ["0x20", "0x21"],
    "steps": [
        {"type": "settle", "seconds": 1},
        {"type": "sample", "seconds": 10, "hz": 20, "file": "sensors.csv"},
        {"type": "stream", "module": "0x20", "hz": 100, "seconds": 5,
         "file": "accel-highrate.csv"},
        {"type": "command", "module": "0x0C", "command": "status",
         "file": "gnss-status.json"},
    ],
}


def cmd_new(ohl: OpenHardwareLab, args: List[str]) -> int:
    name = _safe_slug(args[0]) if args else "my-experiment"
    if len(args) > 1:
        path = os.path.expanduser(args[1])
    else:
        base = os.path.join(os.path.expanduser("~"), "ptilo-scripts")
        os.makedirs(base, exist_ok=True)
        path = os.path.join(base, f"{name}.ptiloexp")
    os.makedirs(os.path.dirname(os.path.abspath(path)) or ".", exist_ok=True)
    spec = dict(OHLEXP_TEMPLATE)
    spec["name"] = name
    with open(path, "w") as f:
        json.dump(spec, f, indent=2)
        f.write("\n")
    out({"path": os.path.abspath(path), "name": name})
    return 0


def cmd_scripts(ohl: OpenHardwareLab, args: List[str]) -> int:
    base = os.path.expanduser(args[0]) if args else os.path.join(os.path.expanduser("~"),
                                                                 "ohl-scripts")
    found = []
    if os.path.isdir(base):
        for entry in sorted(os.listdir(base)):
            if entry.endswith(".ptiloexp") or entry.endswith(".ohlexp"):
                full = os.path.join(base, entry)
                found.append({"name": entry, "path": os.path.abspath(full),
                              "bytes": os.path.getsize(full)})
    out({"dir": os.path.abspath(base), "scripts": found})
    return 0


def cmd_run(ohl: OpenHardwareLab, args: List[str]) -> int:
    if not args:
        print("usage: run <file.ptiloexp> [outdir]", file=sys.stderr)
        return 2
    path = os.path.expanduser(args[0])
    with open(path) as f:
        spec = json.load(f)
    if not isinstance(spec, dict):
        print("error: .ptiloexp must be a JSON object", file=sys.stderr)
        return 2
    name = _safe_slug(spec.get("name") or os.path.splitext(os.path.basename(path))[0])
    stamp = _stamp()
    root = (os.path.expanduser(args[1]) if len(args) > 1
            else os.path.join(os.path.expanduser("~"), "ohl-experiments", f"{name}-{stamp}"))
    os.makedirs(root, exist_ok=True)

    listing = ohl.list_modules()
    mm = _module_map(listing)

    enabled = []
    errors: List[str] = []
    for ref in spec.get("enable", []) or []:
        try:
            mid = _resolve_ref(ref, mm)
            ohl.enable(mid)
            enabled.append(mid)
        except Exception as e:  # keep going: a missing sensor must not kill the run
            errors.append(f"enable {ref!r}: {e}")

    manifest = build_manifest(ohl)
    manifest["script"] = {"file": os.path.abspath(path), "name": name,
                          "schema": spec.get("$schema", "ohlexp/1"),
                          "enabledByScript": enabled}
    with open(os.path.join(root, "hardware_manifest.json"), "w") as f:
        json.dump(manifest, f, indent=2)

    summary: Dict[str, Any] = {"generatedAt": _iso_now(), "script": name,
                               "source": os.path.abspath(path), "steps": [],
                               "files": {}, "errors": errors}
    command_results: List[Dict[str, Any]] = []

    steps = spec.get("steps", [])
    for i, step in enumerate(steps):
        if not isinstance(step, dict):
            summary["steps"].append({"index": i, "type": "invalid", "error": "not an object"})
            continue
        stype = str(step.get("type", "")).strip()
        rec: Dict[str, Any] = {"index": i, "type": stype}
        try:
            if stype == "settle":
                secs = float(step.get("seconds", 1))
                time.sleep(max(0.0, secs))
                rec["seconds"] = secs
            elif stype == "sample":
                secs = float(step.get("seconds", 5))
                hz = float(step.get("hz", 10))
                fname = step.get("file") or f"sample-{i:02d}.csv"
                fpath = os.path.join(root, fname)
                subset = None
                if step.get("modules"):
                    subset = {_resolve_ref(r, mm) for r in step["modules"]}
                rows = 0
                with open(fpath, "w") as f:
                    f.write("ts_ns,id,key,values\n")
                    end = time.time() + max(0.1, secs)
                    interval = 1.0 / max(0.1, hz)
                    while time.time() < end:
                        snap = ohl.snapshot_all()
                        ts = snap.get("tsNs", 0)
                        for sn in snap.get("snapshots", []):
                            sid = int(sn.get("id"))
                            if subset is not None and sid not in subset:
                                continue
                            vals = sn.get("values") or []
                            if not vals:
                                continue
                            f.write(f"{ts},{sid},{sn.get('key', '')}," +
                                    ";".join(repr(float(v)) for v in vals) + "\n")
                            rows += 1
                        time.sleep(interval)
                rec.update(file=fname, rows=rows, seconds=secs, hz=hz)
                summary["files"][fname] = _series_stats(fpath)
            elif stype == "stream":
                ref = step.get("module", step.get("id"))
                mid = _resolve_ref(ref, mm)
                secs = float(step.get("seconds", 5))
                hz = int(step.get("hz", 50))
                fname = step.get("file") or f"stream-{i:02d}-{mid:02x}.csv"
                fpath = os.path.join(root, fname)
                ohl.enable(mid)
                count = max(1, int(secs * hz))
                rows = 0
                with open(fpath, "w") as f:
                    for ts, vals in ohl.stream(mid, hz, count):
                        if rows == 0:
                            f.write("ts_ns," + ",".join(f"v{a}" for a in range(len(vals)))
                                    + "\n")
                        f.write(str(ts) + "," +
                                ",".join(repr(float(v)) for v in vals) + "\n")
                        rows += 1
                rec.update(file=fname, rows=rows, seconds=secs, hz=hz, module=mid)
                summary["files"][fname] = _series_stats(fpath)
            elif stype == "command":
                ref = step.get("module", step.get("id"))
                mid = _resolve_ref(ref, mm)
                command = str(step.get("command", step.get("cmd", "info")))
                resp = ohl.exec(mid, command)
                rec.update(module=mid, command=command, bytes=len(resp))
                command_results.append({"index": i, "module": mid,
                                        "command": command, "response": resp})
                fname = step.get("file")
                if fname:
                    with open(os.path.join(root, fname), "w") as f:
                        f.write(resp)
                    rec["file"] = fname
            else:
                raise ValueError(f"unknown step type: {stype!r}")
        except Exception as e:
            rec["error"] = str(e)
            summary["errors"].append(f"step {i} ({stype}): {e}")
        summary["steps"].append(rec)

    with open(os.path.join(root, "commands.json"), "w") as f:
        json.dump(command_results, f, indent=2)
    summary["commandCount"] = len(command_results)
    with open(os.path.join(root, "summary.json"), "w") as f:
        json.dump(summary, f, indent=2)
    with open(os.path.join(root, "daemon.log"), "w") as f:
        f.write(ohl.logs(400))
    with open(os.path.join(root, "CITATION.bib"), "w") as f:
        f.write(_citation(name))

    files_desc = "\n".join(
        f"- `{fname}` — {sum(g['rows'] for g in groups.values())} rows"
        for fname, groups in summary["files"].items())
    with open(os.path.join(root, "README.md"), "w") as f:
        f.write(
            f"# {name}\n\n"
            f"Run {summary['generatedAt']} by ptilo.py {SDK_VERSION} from `{os.path.basename(path)}`.\n\n"
            f"- steps: {len(steps)}\n"
            f"- commands: {len(command_results)}\n"
            f"- errors: {len(summary['errors'])}\n\n"
            f"## Data files\n\n{files_desc or '- (none)'}\n\n"
            "Files: hardware_manifest.json, summary.json, commands.json, daemon.log, "
            "CITATION.bib.\n\n"
            "Software: MIT. Datasets: CC BY-SA 4.0.\n"
        )
    out({"dir": os.path.abspath(root), "steps": len(steps),
         "files": sorted(summary["files"]), "commands": len(command_results),
         "errors": summary["errors"], "enabled": enabled})
    return 0 if not summary["errors"] else 1




def _resolve_arg(ohl: OpenHardwareLab, ref: str) -> int:
    try:
        return _id(ref)
    except ValueError:
        return _resolve_ref(ref, _module_map(ohl.list_modules()))


def cmd_alarm(ohl: OpenHardwareLab, args: List[str]) -> int:
    """Edge-triggered threshold monitor over a module stream.

    Zero-rebuild early warning: watch any sensor, and on a rising edge either just log
    the event, pulse the vibration motor, or speak through TTS. Stops after --seconds
    (0 = until Ctrl-C) and prints a summary.
    """
    if not args:
        print("usage: alarm <id> [--above X|--below Y] [--axis N] [--hz N] "
              "[--seconds S] [--vibrate] [--say TEXT] [--csv file] [--quiet]",
              file=sys.stderr)
        return 2
    ref = args[0]
    above: Optional[float] = None
    below: Optional[float] = None
    axis = 0
    hz = 20
    secs = 0.0
    do_vibrate = False
    say_text: Optional[str] = None
    csv_path: Optional[str] = None
    quiet = False
    i = 1
    while i < len(args):
        a = args[i]
        if a in ("--above", "--below", "--axis", "--hz", "--seconds", "--say", "--csv"):
            if i + 1 >= len(args):
                print(f"error: {a} needs a value", file=sys.stderr)
                return 2
            v = args[i + 1]
            i += 2
            if a == "--above":
                above = float(v)
            elif a == "--below":
                below = float(v)
            elif a == "--axis":
                axis = int(v)
            elif a == "--hz":
                hz = max(1, int(v))
            elif a == "--seconds":
                secs = max(0.0, float(v))
            elif a == "--say":
                say_text = v
            elif a == "--csv":
                csv_path = v
        elif a == "--vibrate":
            do_vibrate = True
            i += 1
        elif a == "--quiet":
            quiet = True
            i += 1
        else:
            print(f"error: unknown option {a!r}", file=sys.stderr)
            return 2
    if above is None and below is None:
        print("error: give --above and/or --below", file=sys.stderr)
        return 2

    mid = _resolve_arg(ohl, ref)
    ohl.enable(mid)
    if do_vibrate:
        ohl.enable(MOD_HAPTICS)
    if say_text:
        ohl.enable(MOD_TTS)

    count = max(1, int(secs * hz)) if secs > 0 else 0
    csv_f = open(os.path.expanduser(csv_path), "w") if csv_path else None
    if csv_f:
        csv_f.write("ts_ns,value,triggered\n")

    samples = 0
    events = 0
    lo = float("inf")
    hi = float("-inf")
    total = 0.0
    last_fire = 0.0
    trig_state = False
    summary: Dict[str, Any] = {"module": mid, "axis": axis, "hz": hz,
                               "above": above, "below": below}
    try:
        for ts, vals in ohl.stream(mid, hz, count):
            if not vals:
                continue
            x = float(vals[axis]) if axis < len(vals) else float(vals[0])
            samples += 1
            lo = min(lo, x)
            hi = max(hi, x)
            total += x
            now = x > above if above is not None else False
            if below is not None:
                now = now or x < below
            if csv_f:
                csv_f.write(f"{ts},{x!r},{int(now)}\n")
            # Rising edge only, with a 1 s cooldown so a vibration doesn't retrigger.
            if now and not trig_state and (time.time() - last_fire) >= 1.0:
                events += 1
                last_fire = time.time()
                event = {"event": "threshold", "tsNs": ts, "module": mid,
                         "value": x, "axis": axis, "n": events}
                if not quiet:
                    out(event)
                try:
                    if do_vibrate:
                        ohl.exec(MOD_HAPTICS, "pulse 180 220")
                    if say_text:
                        ohl.exec(MOD_TTS, "say " + say_text)
                except Exception as e:
                    event["actionError"] = str(e)
            trig_state = now
    except KeyboardInterrupt:
        pass
    finally:
        if csv_f:
            csv_f.close()
    summary.update({
        "samples": samples,
        "events": events,
        "min": None if samples == 0 else lo,
        "max": None if samples == 0 else hi,
        "mean": None if samples == 0 else total / samples,
    })
    if csv_path:
        summary["csv"] = os.path.abspath(os.path.expanduser(csv_path))
    out(summary)
    return 0


def cmd_mesh(ohl: OpenHardwareLab, args: List[str]) -> int:
    """Mesh Labs: discover peers/rooms and run OHWL commands directly on a peer.

    Usage:
        mesh peers               list discovered mesh peers (from OHWL INFO)
        mesh rooms               list known mesh rooms
        mesh ping <host:port>    raw OHWL PING to a peer, report round-trip ms
        mesh exec <host:port> <mod_id> <command...>
                                 run a module command directly on a remote peer
        mesh score <mod_id>      show peers advertising the module
    """
    if not args:
        print("usage: mesh <peers|rooms|ping|exec|score> ...", file=sys.stderr)
        return 2
    sub = args[0].lower()
    rest = args[1:]

    if sub == "peers":
        info = ohl.info()
        peers = info.get("meshPeerList", [])
        if not peers:
            print("no mesh peers discovered")
            return 0
        print(f"{'id':<12} {'host':<22} modules")
        for p in peers:
            print(f"{p.get('id','')[:12]:<12} {p.get('host',''):<22} {p.get('modules','')}")
        print(f"{len(peers)} peer(s)")
        return 0

    if sub == "rooms":
        info = ohl.info()
        rooms = info.get("meshRooms", 0)
        print(f"{rooms} room(s) known")
        return 0

    if sub == "ping":
        if not rest:
            print("usage: mesh ping <host:port>", file=sys.stderr)
            return 2
        host, port_s = rest[0].rsplit(":", 1)
        port = int(port_s)
        import time as _time
        t0 = _time.monotonic()
        try:
            status, body = ohl._ohwl_raw(host, port, OP_PING, 0, 0x00, b"")
            dt = (_time.monotonic() - t0) * 1000
            print(f"pong from {host}:{port} in {dt:.0f} ms (status={status})")
        except Exception as e:
            print(f"ping to {host}:{port} failed: {e}", file=sys.stderr)
            return 1
        return 0

    if sub == "exec":
        if len(rest) < 3:
            print("usage: mesh exec <host:port> <mod_id> <command...>", file=sys.stderr)
            return 2
        target, mod_s, *command = rest
        host, port_s = target.rsplit(":", 1)
        port = int(port_s)
        mod_id = _id(mod_s)
        payload = " ".join(command).encode()
        try:
            status, body = ohl._ohwl_raw(host, port, OP_EXEC, mod_id, 0x00, payload)
            print(body.decode("utf-8", errors="replace"), end="")
        except Exception as e:
            print(f"exec to {target} failed: {e}", file=sys.stderr)
            return 1
        return 0

    if sub == "score":
        if not rest:
            print("usage: mesh score <mod_id>", file=sys.stderr)
            return 2
        mod_id = _id(rest[0])
        info = ohl.info()
        peers = info.get("meshPeerList", [])
        hits = [p for p in peers if str(mod_id) in [m for m in p.get("modules", [])]
                or f"0x{mod_id:02X}" in [m for m in p.get("modules", [])]]
        if not hits:
            print(f"no peer advertises module 0x{mod_id:02X}")
            return 0
        print(f"peers advertising 0x{mod_id:02X}:")
        for p in hits:
            print(f"  {p.get('id','')[:12]}  {p.get('host','')}")
        return 0

    print(f"unknown mesh subcommand: {sub}", file=sys.stderr)
    return 2


def main(argv: List[str]) -> int:
    if len(argv) < 2:
        print(__doc__.strip())
        return 2
    cmd, args = argv[1].lower(), argv[2:]
    # Telegram bridge is standalone (no OHWL daemon needed): run your own
    # Telethon client against Telegram with bring-your-own API id/hash.
    if cmd == "tg":
        from ptilo_telegram import main as tg_main
        return tg_main(args)
    ohl = OpenHardwareLab()
    try:
        if cmd == "up":
            ensure_up(ohl)
            out({"info": ohl.info(), "token": "found" if ohl.token else "missing"})
            return 0
        ensure_up(ohl)
        if cmd == "ping":
            out(ohl.ping())
        elif cmd == "info":
            out(ohl.info())
        elif cmd == "about":
            info = ohl.info()
            out({
                "name": info.get("name", "Open Hardware Lab"),
                "version": info.get("version"),
                "protocol": "OHWL v%d" % info.get("protocol", 2),
                "transport": "loopback TCP + shared token",
                "port": info.get("port"),
                "modules": info.get("moduleCount"),
                "enabled": info.get("enabledCount"),
                "sdk": SDK_VERSION,
                "license": "MIT",
                "datasets": "CC BY-SA 4.0 (per blueprint)",
                "licenseFile": "LICENSE",
                "code": "github.com/ImmortalBeggar/ptilo",
                "author": "Gorky Abrol (ImmortalBeggar) and friends",
                "telegram": "https://t.me/Fellow_cultivators_chat_group",
                "help": "in-app Help & info, or `ohl <command> -h`",
                "protocolModules": info.get("moduleCount"),
            })
        elif cmd == "defaults":
            out(ohl.apply_defaults())
        elif cmd == "access":
            out(ohl.access(" ".join(args).strip()))
        elif cmd == "update":
            out(ohl.update(" ".join(args).strip()))
        elif cmd == "push":
            if not args:
                print("usage: push <file> [name]", file=sys.stderr); return 2
            path = args[0]
            name = args[1] if len(args) > 1 else os.path.basename(path)
            tok = os.environ.get("PTILO_DRIVE_TOKEN") or os.environ.get("OHL_DRIVE_TOKEN")
            if not tok:
                tf = os.path.expanduser("~/ptilo_drive_token.txt")
                if os.path.isfile(tf):
                    tok = open(tf).read().strip()
            if not tok:
                print("No Drive token. Set PTILO_DRIVE_TOKEN or save it to ~/ptilo_drive_token.txt", file=sys.stderr); return 2
            import uuid, mimetypes
            boundary = "ptilo-" + uuid.uuid4().hex
            meta = json.dumps({"name": name}).encode()
            data = open(path, "rb").read()
            mime = mimetypes.guess_type(name)[0] or "application/octet-stream"
            body = (b"--"+boundary.encode()+b"\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"+meta+b"\r\n--"+boundary.encode()+b"\r\nContent-Type: "+mime.encode()+b"\r\n\r\n"+data+b"\r\n--"+boundary.encode()+b"--\r\n")
            req = urllib.request.Request("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,webViewLink",
                data=body, headers={"Authorization":"Bearer "+tok, "Content-Type":"multipart/related; boundary="+boundary})
            try:
                resp = urllib.request.urlopen(req, timeout=60).read().decode()
                out(json.loads(resp))
            except Exception as e:
                print(f"push failed: {e}", file=sys.stderr); return 1
        elif cmd == "manifest":
            return cmd_manifest(ohl, args)
        elif cmd == "logcsv":
            return cmd_logcsv(ohl, args)
        elif cmd == "experiment":
            return cmd_experiment(ohl, args)
        elif cmd == "new":
            return cmd_new(ohl, args)
        elif cmd == "run":
            return cmd_run(ohl, args)
        elif cmd == "scripts":
            return cmd_scripts(ohl, args)
        elif cmd == "scan":
            s = ohl.scan()
            s.pop("sensors", None)
            out(s)
        elif cmd == "sensors":
            return cmd_sensors(ohl, args)
        elif cmd == "list":
            d = ohl.list_modules()
            mods = d.get("modules", [])
            print(f"{len(mods)} modules • {d.get('enabledCount')} enabled • panicked={d.get('panicked')}")
            print(f"{'id':>6}  {'en':<3} {'ok':<3} {'cat':<9} key")
            for m in mods:
                print(f"0x{m['id']:02X}    {str(m['enabled'])[0]}   {str(m['supported'])[0]}   "
                      f"{m['category'][:9]:<9} {m['key']}")
        elif cmd == "logs":
            out(ohl.logs(int(args[0]) if args else 100))
        elif cmd in ("enable", "disable"):
            if not args:
                print(f"usage: {cmd} <id>", file=sys.stderr); return 2
            out(ohl.toggle(_id(args[0]), cmd == "enable"))
        elif cmd == "snapshot":
            ts, vals = ohl.snapshot(_id(args[0]))
            out({"tsNs": ts, "values": vals})
        elif cmd == "snapshot-all":
            out(ohl.snapshot_all())
        elif cmd == "exec":
            if len(args) < 2:
                print("usage: exec <id> <command...>", file=sys.stderr); return 2
            out(ohl.exec(_id(args[0]), " ".join(args[1:])))
        elif cmd == "doctor":
            out(ohl.exec(_id("0x7e"), " ".join(args) if args else "status"))
        elif cmd == "mesh":
            return cmd_mesh(ohl, args)
        elif cmd == "bench":
            ohl.enable(MOD_CPU); ohl.enable(MOD_GPU); ohl.enable(MOD_NPU)
            out({"cpu": ohl.exec(MOD_CPU, "bench 300"),
                 "gpu": ohl.exec(MOD_GPU, "bench 1024 256"),
                 "npu": ohl.exec(MOD_NPU, "conv 128")})
        elif cmd == "watch":
            mod = _id(args[0])
            interval = float(args[1]) if len(args) > 1 else 1.0
            while True:
                ts, vals = ohl.snapshot(mod)
                print(json.dumps({"tsNs": ts, "values": vals}))
                time.sleep(interval)
        elif cmd == "gpu":
            ohl.enable(MOD_GPU)
            size = int(args[0]) if args else 1024
            iters = int(args[1]) if len(args) > 1 else 256
            out(ohl.exec(MOD_GPU, f"bench {size} {iters}"))
        elif cmd == "shader":
            if len(args) < 3:
                print("usage: shader <w> <h> <fragment-shader>", file=sys.stderr); return 2
            ohl.enable(MOD_GPU)
            out(ohl.exec(MOD_GPU, f"shader {args[0]} {args[1]} " + " ".join(args[2:])))
        elif cmd == "shadersave":
            if len(args) < 4:
                print("usage: shadersave <w> <h> <out.png> <fragment-shader>", file=sys.stderr); return 2
            ohl.enable(MOD_GPU)
            out(ohl.exec(MOD_GPU, f"shadersave {args[0]} {args[1]} {args[2]} " + " ".join(args[3:])))
        elif cmd == "audio":
            ohl.enable(MOD_AUDIO)
            out(ohl.exec(MOD_AUDIO, " ".join(args) if args else "info"))
        elif cmd == "models":
            ohl.enable(MOD_LITERT)
            out(ohl.exec(MOD_LITERT, "list"))
        elif cmd == "infer":
            if not args:
                print("usage: infer <model.tflite> [v1,v2,...]", file=sys.stderr); return 2
            ohl.enable(MOD_LITERT)
            out(ohl.exec(MOD_LITERT, "run " + " ".join(args)))
        elif cmd == "inferbench":
            if not args:
                print("usage: inferbench <model.tflite> [runs]", file=sys.stderr); return 2
            ohl.enable(MOD_LITERT)
            out(ohl.exec(MOD_LITERT, "bench " + " ".join(args)))
        elif cmd == "delegate":
            if not args:
                print("usage: delegate cpu|nnapi|gpu|auto", file=sys.stderr); return 2
            ohl.enable(MOD_LITERT)
            out(ohl.exec(MOD_LITERT, "delegate " + args[0]))
        elif cmd == "gnss":
            ohl.enable(MOD_GNSS)
            out(ohl.exec(MOD_GNSS, " ".join(args) if args else "info"))
        elif cmd == "nmea":
            ohl.enable(MOD_GNSS)
            out(ohl.exec(MOD_GNSS, "nmea" + (" " + args[0] if args else "")))
        elif cmd == "nmeasave":
            ohl.enable(MOD_GNSS)
            out(ohl.exec(MOD_GNSS, "nmeasave"))
        elif cmd == "rate":
            if len(args) < 2:
                print("usage: rate <id> <hz|max>   (max/0 = SENSOR_DELAY_FASTEST)", file=sys.stderr); return 2
            mid = _id(args[0])
            ohl.enable(mid)
            out(ohl.exec(mid, "rate " + args[1]))
        elif cmd == "cam":
            ohl.enable(MOD_CAMERA)
            out(ohl.exec(MOD_CAMERA, " ".join(args) if args else "info"))
        elif cmd == "ble":
            ohl.enable(MOD_BLE)
            out(ohl.exec(MOD_BLE, " ".join(args) if args else "info"))
        elif cmd == "wifi":
            ohl.enable(MOD_WIFI)
            out(ohl.exec(MOD_WIFI, " ".join(args) if args else "info"))
        elif cmd == "torch":
            ohl.enable(MOD_TORCH)
            out(ohl.exec(MOD_TORCH, args[0] if args else "toggle"))
        elif cmd == "usb":
            ohl.enable(MOD_USB)
            out(ohl.exec(MOD_USB, " ".join(args) if args else "list"))
        elif cmd == "nfc":
            ohl.enable(MOD_NFC)
            out(ohl.exec(MOD_NFC, "info"))
        elif cmd == "alarm":
            return cmd_alarm(ohl, args)
        elif cmd == "vibrate":
            ohl.enable(MOD_HAPTICS)
            if not args or args[0] in ("info", "stop"):
                command = args[0] if args else "info"
            elif args[0] == "pattern":
                command = " ".join(args)
            else:
                command = "pulse " + " ".join(args)
            out(ohl.exec(MOD_HAPTICS, command))
        elif cmd == "say":
            if not args:
                print("usage: say <text...>", file=sys.stderr); return 2
            ohl.enable(MOD_TTS)
            out(ohl.exec(MOD_TTS, "say " + " ".join(args)))
        elif cmd == "stt":
            ohl.enable(MOD_STT)
            out(ohl.exec(MOD_STT, " ".join(args) if args else "info"))
        elif cmd == "display":
            ohl.enable(MOD_DISPLAY)
            out(ohl.exec(MOD_DISPLAY, " ".join(args) if args else "info"))
        elif cmd == "touch":
            return cmd_touch(ohl, args)
        elif cmd == "hardware":
            result = {}
            for key, mid, command in (
                ("gnss", MOD_GNSS, "info"),
                ("camera", MOD_CAMERA, "info"),
                ("ble", MOD_BLE, "info"),
                ("wifi", MOD_WIFI, "info"),
                ("usb", MOD_USB, "list"),
                ("nfc", MOD_NFC, "info"),
                ("haptics", MOD_HAPTICS, "info"),
                ("tts", MOD_TTS, "info"),
            ):
                try:
                    ohl.enable(mid)
                    result[key] = ohl.exec(mid, command)
                except OhlError as e:
                    result[key] = {"error": str(e)}
            out(result)
        elif cmd == "shot":
            ohl.enable(MOD_CAMERA)
            out(ohl.exec(MOD_CAMERA, "capture" + (" " + args[0] if args else "")))
        elif cmd == "record":
            ohl.enable(MOD_AUDIO)
            out(ohl.exec(MOD_AUDIO, "record" + (" " + args[0] if args else "")))
        elif cmd == "outls":
            out(ohl.list_files(args[0] if args else ""))
        elif cmd == "pull":
            if not args:
                print("usage: pull <remote-path> [local-path]", file=sys.stderr); return 2
            remote = args[0]
            local = args[1] if len(args) > 1 else os.path.basename(remote.rstrip("/"))
            total, chunk = ohl.read_file_chunk(remote, 0)
            data = bytearray(chunk)
            while len(data) < total:
                _, chunk = ohl.read_file_chunk(remote, len(data))
                if not chunk:
                    break
                data.extend(chunk)
            with open(local, "wb") as f:
                f.write(data)
            out({"local": os.path.abspath(local), "remote": remote, "bytes": len(data)})
        elif cmd == "stream":
            if not args:
                print("usage: stream <id> [hz] [count]", file=sys.stderr); return 2
            mid = _id(args[0])
            hz = int(args[1]) if len(args) > 1 else 0
            limit = int(args[2]) if len(args) > 2 else 0
            ohl.enable(mid)
            try:
                for ts_ns, values in ohl.stream(mid, hz, limit):
                    sys.stdout.write(json.dumps({"tsNs": ts_ns, "values": values}) + "\n")
                    sys.stdout.flush()
            except KeyboardInterrupt:
                pass
        elif cmd == "panic":
            out(ohl.panic())
        else:
            print(f"unknown command: {cmd}", file=sys.stderr); return 2
        return 0
    except OhlError as e:
        print(str(e), file=sys.stderr)
        return 1
    except Exception as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    finally:
        ohl.close()


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
