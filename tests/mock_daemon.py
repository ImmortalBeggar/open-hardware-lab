#!/usr/bin/env python3
"""Minimal OHWL v2 daemon stub so the Termux SDK can be exercised without a device.

Matches Protocol.kt exactly:
  req  <4sBBBBI  = magic, ver, op, mod, flags, len
  resp <4sBBBBQI = magic, ver, status, mod, flags, ts_ns, len
"""
import json, select, socket, struct, sys, threading, time

MAGIC, VERSION = b"OHWL", 2
TOKEN = "testtoken123"
OP_PING, OP_LIST, OP_TOGGLE, OP_EXEC, OP_INFO, OP_HELLO = 0x00, 0x02, 0x03, 0x04, 0x07, 0x08
OP_SCAN, OP_SNAPSHOT, OP_SNAPSHOT_ALL = 0x01, 0x05, 0x06
OP_LOGS = 0x09
OP_FILE, OP_FILES = 0x0A, 0x0B
OP_SUBSCRIBE, OP_UNSUBSCRIBE = 0x0C, 0x0D
OP_DEFAULTS = 0x0E
OP_UPDATE = 0x19
OP_ACCESS = 0x1A
FLAG_PUSH = 0x01

# A fake "file" the daemon produced, served through OP_FILE.
FAKE_FILE = b"RIFF" + bytes(range(64))
ST_OK = 0

MODULES = {0x01: "cpu_compute", 0x02: "gpu_compute", 0x03: "npu_compute",
           0x0A: "audio_dsp", 0x0B: "display_torch", 0x0C: "gnss_location",
           0x0D: "power_telemetry", 0x0E: "camera_luma", 0x0F: "ble_scan",
           0x10: "wifi_scan", 0x11: "litert_infer", 0x12: "usb_host",
           0x13: "nfc_probe", 0x14: "haptics", 0x15: "tts",
           0x16: "stt", 0x17: "display_matrix", 0x18: "touch",
           0x20: "sensor_t1_accelerometer_32", 0x21: "sensor_t4_gyro_33"}

EXEC = {
    (0x01, "bench"): {"key": "cpu_compute", "mops": 470.4, "cores": 8},
    (0x02, "bench"): {"key": "gpu_compute", "gflops": 3937.37, "size": 1024, "iters": 256},
    (0x02, "shader"): {"key": "gpu_compute", "mode": "shader", "w": 64, "h": 64, "pixels": 4096,
                       "digest": 12345, "seconds": 0.004, "sampleRgb": "10,20,30;40,50,60", "saved": None},
    (0x02, "shadersave"): {"key": "gpu_compute", "mode": "shader", "w": 8, "h": 8, "pixels": 64,
                           "digest": 1, "seconds": 0.001, "sampleRgb": "1,2,3", "saved": "/tmp/out.png"},
    (0x0A, "rms"): {"key": "audio_dsp", "samples": 24000, "rms": 0.012, "dbfs": -38.4},
    (0x0A, "fft"): {"key": "audio_dsp", "bandsDb": [-70.0] * 4, "bandCount": 4},
    (0x11, "list"): {"key": "litert_infer", "modelsDir": "/x/models",
                     "models": [{"name": "add.tflite", "bytes": 544}]},
    (0x11, "run"): {"key": "litert_infer", "model": "add.tflite", "delegate": "gpu(auto)",
                    "runs": 1, "outputsTotal": 4, "outputs": [6.0, 6.0, 6.0, 6.0]},
    (0x11, "bench"): {"key": "litert_infer", "model": "add.tflite", "delegate": "gpu(auto)",
                      "meanMs": 0.9, "minMs": 0.8, "maxMs": 1.2, "runs": 20},
    (0x11, "delegate"): {"key": "litert_infer", "delegate": "nnapi"},
    (0x0C, "info"): {"key": "gnss_location", "fix": True, "lat": 52.5, "lon": 13.4, "satellites": 12},
    (0x0C, "nmea"): b"$GPGGA,120000.00,5230.000,N,01324.000,E,1,12,0.8,34.0,M,0.0,M,,*6A\r\n$GPRMC,120000.00,A,5230.000,N,01324.000,E,0.0,0.0,101226,,,A*7B",
    (0x0C, "nmeasave"): {"key": "gnss_location", "path": "/x/out/gnss-1.nmea", "sentences": 2, "bytes": 130},
    (0x20, "rate"): {"key": "sensor_t1_accelerometer_32", "rateHz": 0, "maxHz": 200, "enabled": True},
    (0x0E, "info"): {"key": "camera_luma", "cameras": [{"id": "0", "facing": "back"}]},
    (0x0E, "luma"): {"key": "camera_luma", "meanLuma": 88.5, "motionEnergy": 2.1, "frames": 5},
    (0x0F, "info"): {"key": "ble_scan", "available": True, "enabled": True},
    (0x0F, "scan"): {"key": "ble_scan", "count": 2, "devices": [{"address": "AA:BB", "rssi": -55}]},
    (0x10, "info"): {"key": "wifi_scan", "available": True, "enabled": True},
    (0x10, "scan"): {"key": "wifi_scan", "count": 3, "accessPoints": [{"ssid": "lab", "rssi": -40}]},
    (0x12, "list"): {"key": "usb_host", "count": 1, "devices": [{"index": 0, "vendorId": 1027, "productId": 24577}]},
    (0x12, "permission"): {"key": "usb_host", "device": "/dev/bus/usb/001/002", "permission": True},
    (0x12, "open"): {"key": "usb_host", "open": True, "interface": 0, "bulkIn": 129, "bulkOut": 2},
    (0x12, "read"): {"key": "usb_host", "bytes": 4, "hex": "48656c6c", "ascii": "Hell", "truncated": False},
    (0x12, "write"): {"key": "usb_host", "requested": 5, "sent": 5, "hex": "68656c6c6f"},
    (0x12, "control"): {"key": "usb_host", "transferred": 2, "hex": "0102"},
    (0x12, "close"): {"key": "usb_host", "open": False},
    (0x12, "status"): {"key": "usb_host", "open": True, "interface": 0},
    (0x13, "info"): {"key": "nfc_probe", "present": True, "enabled": False},
    (0x14, "info"): {"key": "haptics", "hasVibrator": True},
    (0x14, "pulse"): {"key": "haptics", "pulseMs": 200},
    (0x15, "info"): {"key": "tts", "ready": True},
    (0x15, "say"): {"key": "tts", "speaking": True, "chars": 11},
    (0x0C, "raw"): {"key": "gnss_location", "rawSupported": True, "events": 2, "epochs": [
        {"tsNs": 1, "clock": {"biasNanos": 123, "driftNanosPerSecond": 0.5},
         "satellites": [{"svid": 7, "cn0DbHz": 41.0}]}]},
    (0x0C, "rawsave"): {"key": "gnss_location", "path": "/x/out/gnss-raw-1.json", "epochs": 2, "bytes": 64},
    (0x16, "info"): {"key": "stt", "available": True, "ready": True, "busy": False,
                     "engines": 1, "language": "en-US", "permissionGranted": True,
                     "lastText": "", "lastConfidence": 0.0, "lastMs": 0, "lastError": None,
                     "partials": []},
    (0x16, "listen"): {"key": "stt", "ok": True, "text": "open hardware lab",
                       "confidence": 0.94, "language": "en-US", "ms": 1234,
                       "rms": -12.3, "alternatives": ["open hardware lab"],
                       "partials": ["open", "open hardware"]},
    (0x17, "info"): {"key": "display_matrix", "name": "Built-in Screen", "displayId": 0,
                     "widthPx": 1080, "heightPx": 2400, "densityDpi": 395,
                     "refreshHz": 120.0, "rotation": 0, "state": 2,
                     "modeId": 3, "modeWidth": 1080, "modeHeight": 2400,
                     "modeRefreshHz": 120.0, "isHdr": True, "wideColorGamut": True,
                     "modes": [{"modeId": 1, "width": 1080, "height": 2400,
                                "refreshHz": 60.0, "alternativeRefreshRates": []},
                               {"modeId": 3, "width": 1080, "height": 2400,
                                "refreshHz": 120.0, "alternativeRefreshRates": [60.0]}],
                     "hdr": {"supportedTypes": ["hdr10", "hlg"], "maxLuminance": 800.0,
                             "maxAverageLuminance": 500.0, "minLuminance": 0.0},
                     "brightness": 128, "brightnessMode": 1, "brightnessFraction": 0.502},
    (0x17, "modes"): {"key": "display_matrix", "modes": [
        {"modeId": 1, "width": 1080, "height": 2400, "refreshHz": 60.0,
         "alternativeRefreshRates": []},
        {"modeId": 3, "width": 1080, "height": 2400, "refreshHz": 120.0,
         "alternativeRefreshRates": [60.0]}]},
    (0x17, "hdr"): {"key": "display_matrix", "hdr": {"supportedTypes": ["hdr10", "hlg"],
        "maxLuminance": 800.0, "maxAverageLuminance": 500.0, "minLuminance": 0.0}},
    (0x18, "info"): {"key": "touch", "accessibilityEnabled": True, "connected": True,
                     "motionSupported": True, "sdkInt": 36, "capturing": False,
                     "captureLeftMs": 0, "maxPointers": 3, "events": 120, "keys": 8,
                     "downs": 40, "ups": 40, "cancels": 0, "buffered": 120,
                     "last": {"seq": 120, "t": 1234, "a": "MOVE", "p": 1, "x": 540.0,
                              "y": 1200.0, "pr": 0.6, "sz": 0.1, "src": "touchscreen",
                              "dev": 4, "pt": [{"id": 0, "x": 540.0, "y": 1200.0}]},
                     "lastKey": {"seq": 8, "t": 1234, "a": "down", "code": 24,
                                 "name": "VOLUME_UP", "repeat": 0, "dev": 1}},
    (0x18, "setup"): {"key": "touch", "steps": ["Open Settings > Accessibility"],
                      "settingsAction": "android.settings.ACCESSIBILITY_SETTINGS",
                      "enabled": True, "connected": True},
    (0x18, "on"): {"key": "touch", "ok": True, "capturing": True, "seconds": 15.0,
                   "note": "touches are observed, not delivered, until this expires"},
    (0x18, "off"): {"key": "touch", "capturing": False, "ok": True},
    (0x18, "events"): {"key": "touch", "count": 1, "total": 120, "capturing": False,
                       "events": [{"seq": 120, "a": "UP", "p": 1, "x": 10.0, "y": 20.0}]},
    (0x18, "wait"): {"key": "touch", "got": True, "waitedMs": 500,
                     "event": {"seq": 121, "a": "DOWN", "p": 1, "x": 30.0, "y": 40.0},
                     "lastSeq": 121},
    (0x18, "keys"): {"key": "touch", "count": 1,
                     "keys": [{"seq": 8, "a": "down", "code": 24, "name": "VOLUME_UP"}]},
    (0x18, "clear"): {"key": "touch", "cleared": True},
    (0x0E, "capture"): {"key": "camera_luma", "path": "/x/out/cam-1.jpg", "bytes": 68},
    (0x0A, "record"): {"key": "audio_dsp", "path": "/x/out/rec-1.wav", "bytes": 68, "seconds": 2.0},
}

def recvn(c, n):
    b = b""
    while len(b) < n:
        d = c.recv(n - len(b))
        if not d:
            raise EOFError
        b += d
    return b

def send(c, status, mod, payload):
    body = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
    c.sendall(struct.pack("<4sBBBBQI", MAGIC, VERSION, status, mod, 0, 0, len(body)) + body)

def handle(c):
    try:
        magic, ver, op, mod, flags, plen = struct.unpack("<4sBBBBI", recvn(c, 12))
        payload = recvn(c, plen) if plen else b""
        if op != OP_HELLO:
            send(c, 1, 0, b"hello required"); return
        hello = payload.decode("utf-8", "replace").strip()
        tok = hello.split("\n", 1)[0].strip()
        label = hello.split("\n", 1)[1].strip() if "\n" in hello else "unknown client"
        if tok != TOKEN:
            send(c, 3, 0, b"DENIED"); return
        send(c, ST_OK, 0, b"OK")
        while True:
            magic, ver, op, mod, flags, plen = struct.unpack("<4sBBBBI", recvn(c, 12))
            payload = recvn(c, plen) if plen else b""
            if op == OP_PING:
                send(c, 0, 0, b"PONG")
            elif op == OP_INFO:
                send(c, 0, 0, {"version": "0.4.0-arm64", "protocol": 2, "port": 47820,
                               "running": True, "enabledCount": 5, "moduleCount": 40})
            elif op == OP_SCAN:
                send(c, 0, 0, {"model": "Mock Phone", "device": "mock", "soc": "MT0000",
                               "tier": "Tier 0", "totalRamMb": 2048, "sensors": []})
            elif op == OP_LIST:
                def _cat(i, k):
                    if i >= 0x20:
                        return "Sensor"
                    if k in ("cpu_compute", "gpu_compute", "npu_compute", "audio_dsp", "litert_infer"):
                        return "Compute"
                    return "Radio"
                send(c, 0, 0, {"modules": [{"id": i, "key": k, "enabled": True, "supported": True,
                                            "category": _cat(i, k)} for i, k in MODULES.items()],
                               "enabledCount": len(MODULES), "panicked": False})
            elif op == OP_TOGGLE:
                send(c, 0, mod, b"OK")
            elif op == OP_SNAPSHOT_ALL:
                send(c, 0, 0, {"tsNs": time.monotonic_ns(), "panicked": False, "snapshots": [
                    {"id": 32, "key": "sensor_t1_acc", "name": "Accelerometer",
                     "values": [1.0, 2.0, 3.0]},
                    {"id": 33, "key": "sensor_t2_mag", "name": "Magnetometer",
                     "values": [4.0, 5.0, 6.0]},
                ]})
            elif op == OP_LOGS:
                send(c, 0, 0, "00:00:00 [mock] log line")
            elif op == OP_ACCESS:
                cmd = payload.decode("utf-8", "replace").strip().lower()
                base = {"mode": "ask", "pending": 0, "rules": {}, "sessions": [],
                        "label": label,
                        "note": "labels are self-declared; the notification names the requested action"}
                if cmd.startswith("mode "):
                    base["mode"] = cmd.split(" ", 1)[1].strip()
                elif cmd.startswith("allow ") or cmd.startswith("deny "):
                    verb, who = cmd.split(" ", 1)
                    base["rules"] = {who.strip(): "allow" if verb == "allow" else "deny"}
                send(c, 0, 0, base)
            elif op == OP_UPDATE:
                cmd = payload.decode("utf-8", "replace").strip().lower()
                if cmd.startswith("channel beta"):
                    send(c, 0, 0, {"channel": "beta", "version": "0.17.0-mock",
                                   "note": "install requires the user in the app"})
                elif cmd.startswith("channel stable"):
                    send(c, 0, 0, {"channel": "stable", "version": "0.17.0-mock",
                                   "note": "install requires the user in the app"})
                elif cmd.startswith("check"):
                    send(c, 0, 0, {"channel": "beta", "installed": "0.16.0-mock",
                                   "reachable": True, "tag": "v0.17.0", "version": "0.17.0",
                                   "prerelease": True, "asset": "OpenHardwareLab-arm64-v0.17.0.apk",
                                   "size": 12345678, "newer": True})
                else:
                    send(c, 0, 0, {"channel": "beta", "version": "0.17.0-mock",
                                   "note": "install requires the user in the app"})
            elif op == OP_DEFAULTS:
                send(c, 0, 0, {"applied": True, "enabledCount": 3,
                               "enabled": ["power_telemetry", "sensor_t1_acc", "sensor_t2_mag"]})
            elif op == OP_FILE:
                offset = struct.unpack("<I", payload[:4])[0]
                body = struct.pack("<I", len(FAKE_FILE)) + FAKE_FILE[offset:]
                send(c, 0, 0, body)
            elif op == OP_FILES:
                send(c, 0, 0, "sample.wav\t68\t/x/out/sample.wav")
            elif op == OP_SUBSCRIBE:
                rate = struct.unpack("<I", payload[:4])[0] if len(payload) >= 4 else 0
                hz = rate if rate > 0 else 5
                delay = 1.0 / max(1, min(hz, 500))
                send(c, 0, mod, {"key": MODULES.get(mod, "module"), "rateHz": hz, "stream": True})
                n = 0
                c.setblocking(False)
                try:
                    while n < 5000:
                        time.sleep(delay)
                        r, _, _ = select.select([c], [], [], 0)
                        if r:
                            try:
                                data = c.recv(4096)
                            except (BlockingIOError, OSError):
                                data = b""
                            if not data:
                                return
                            # Any control frame (UNSUBSCRIBE / close) ends the stream.
                            return
                        frame = struct.pack("<3f", 1.0 + n, 2.0 + n, 3.0 + n)
                        c.sendall(struct.pack("<4sBBBBQI", MAGIC, VERSION, 0, mod,
                                              FLAG_PUSH, time.monotonic_ns(), len(frame)) + frame)
                        n += 1
                finally:
                    c.setblocking(True)
            elif op == OP_UNSUBSCRIBE:
                send(c, 0, mod, b"no active stream")
            elif op == OP_EXEC:
                cmd = payload.decode("utf-8", "replace")
                head = cmd.split(" ")[0]
                res = EXEC.get((mod, head), {"error": "unknown", "mod": hex(mod), "cmd": cmd})
                send(c, 0, mod, res)
            else:
                send(c, 1, mod, {"error": "unhandled op", "op": op})
    except Exception:
        pass
    finally:
        try: c.close()
        except Exception: pass

def serve(port):
    s = socket.socket()
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("127.0.0.1", port)); s.listen(8)
    print("mock listening", port, flush=True)
    while True:
        c, _ = s.accept()
        threading.Thread(target=handle, args=(c,), daemon=True).start()

if __name__ == "__main__":
    serve(int(sys.argv[1]) if len(sys.argv) > 1 else 47999)
