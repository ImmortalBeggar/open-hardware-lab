# OHL Dashboard — rapid prototype

A browser dashboard for Open Hardware Lab. Live sensor graphs, module toggles, device
probe, and logs — served locally, no build step, no dependencies.

This is the prototype for the roadmap's **Web dashboard** item, built to iterate fast
before anything is finalized into an APK.

## Why there's a bridge

Browsers cannot open raw TCP sockets, so a web page can never speak the OHWL v2 binary
protocol directly. `bridge.py` sits in between:

```
Chrome ──HTTP + WebSocket──▶ bridge.py ──OHWL v2 / TCP──▶ daemon (127.0.0.1:47820)
```

It imports the official SDK (`termux_sdk/open_hw_lab.py`), so protocol details live in
exactly one place. Standard library only — nothing to install.

## Run it

```bash
bash prototype/run.sh          # -> http://127.0.0.1:8099
bash prototype/run.sh 9000     # custom port
```

The app must be running (tap **START SERVICE**). If it isn't, the page still loads and
shows a banner explaining exactly what to do.

## Verify without a phone

```bash
bash prototype/selftest.sh
```

Spins up the mock daemon plus the bridge and checks status, modules, info, scan,
snapshot, the page itself, and a two-module WebSocket stream.

## What works

| Tab | What it does |
|---|---|
| **Live** | Multi-module streaming chart over WebSocket. Presets: ACCEL, GYRO, MAG, ACCEL+GYRO. Rolling 600-sample window, per-axis stats. |
| **Sensors** | Filterable sensor list with individual toggles, plus ENABLE ALL / DISABLE ALL / MAX RATE / SNAPSHOT. |
| **Modules** | All 50+ modules, searchable, with live enable/disable switches. |
| **Device** | Model, SoC, ABI, tier, RAM, sensor count, capability matrix, runtime counters, live snapshot values. |
| **Logs** | Daemon log viewer with follow mode. |

## Verified

- `selftest.sh` — all checks pass against the mock daemon.
- `node --check` — page JavaScript parses clean.
- Field names cross-checked against `OpenHwLabService.kt` (`OP_LIST`, `OP_INFO`,
  `OP_SNAPSHOT_ALL`) and `ElasticHardwareProbe.kt` (`OP_SCAN`), so the real daemon's
  payloads render as-is.

## Known limits (prototype only)

- One WebSocket per stream request; the daemon streams one module per subscription, so
  multi-module view opens several daemon connections under the hood.
- No rate slider yet (sensors stream at the daemon's configured rate).
- Logs poll every 2s rather than push.
- The bridge is HTTP on loopback with no auth beyond the daemon token — fine for a local
  prototype, not for exposing beyond `127.0.0.1`.

## Files

| File | Role |
|---|---|
| `bridge.py` | HTTP + WebSocket → OHWL v2 bridge |
| `index.html` | The dashboard (single file, no external assets) |
| `selftest.sh` | End-to-end check against the mock daemon |
| `run.sh` | Starts the bridge and opens Chrome |
| `owl-128.png` | Logo mark |
