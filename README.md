# Open Hardware Lab (OHWLab)

> **Live site:** https://immortalbeggar.github.io/open-hardware-lab/ — a shareable product page
> with features, demo and roadmap.

> **Vision: every phone is a lab.**
>
> Most people carry more sensors than a 2010 university lab had — accelerometers, gyroscopes,
> magnetometers, barometers, GNSS, cameras, microphones, radios — yet all of it is locked
> inside an opaque black box you cannot script. Open Hardware Lab tears that wall down: it
> turns any Android device into a scriptable, open hardware instrument you can drive from a
> single line in Termux or any shell.
>
> Why it was made:
> - **No root, no cloud, no accounts.** The hardware is already yours; you should be able to use it.
> - **From a 1 GB 32-bit tablet to a flagship.** It tiers itself down, so the oldest spare device
>   in a drawer becomes a useful node in an experiment.
> - **One line to connect.** The SDK is a single zero-dependency Python file.
> - **Grow without rebuilding.** New sensors register themselves; models, scripts and experiments
>   load at runtime.
> - **Open by default.** MIT software, CC BY-SA 4.0 datasets, reproducible experiment bundles with
>   citations.
>
> **Author:** Gorky Abrol (ImmortalBeggar) and friends · Telegram:
> [Fellow cultivators chat group](https://t.me/Fellow_cultivators_chat_group)

A lightweight Android foreground daemon that exposes the device's sensors and hardware to
**Termux / any shell** over a local socket, using a small binary protocol. Built to scale down
to 1 GB / 32-bit tablets and up to modern flagships, and to gain modules without rebuilding.

- **Two APKs**, one per ABI: `arm64-v8a` (modern phones) and `armeabi-v7a` (old 1 GB tablets).
- **No APK rebuild to reach new hardware**: every sensor Android reports is registered
  dynamically, and .tflite models can be dropped in from any shell.
- **Real compute**, not simulated: CPU, GPU (offscreen GLES shaders), and on-device inference
  through LiteRT with the NNAPI / GPU delegates. Audio DSP is a real mic/tone engine.

## What works

- **Elastic tiering** (Tier -1 Micro 1 GB … Tier 3 flagship) from RAM / `lowRam`.
- **DON'T PANIC** kill switch (UI + notification + socket). Panic halts everything and blocks
  re-enable until RESET; a fresh process start clears a stale panic automatically.
- **Foreground daemon** on loopback TCP `127.0.0.1:47820` with a shared token.
- **Full sensor exposure**: one module per physical sensor, IDs from `0x20`.
- **Compute modules**:
  - `0x01` CPU — topology, frequency, heap, integer/float benchmark, wave/hash workloads.
  - `0x02` GPU — real EGL/GLES offscreen fragment-shader work: `info`, `bench`, `heat`,
    `shader <w> <h> <glsl>`, `shadersave <w> <h> <out.png> <glsl>`.
  - `0x03` NPU probe — NNAPI presence + stencil shape (no arbitrary shell→NPU; see below).
  - `0x0A` Audio DSP — `info`, `rms`, `fft`, `tone <f>`, `chirp <f0> <f1>` (incl. ultrasonic), `record <ms>` to WAV.
  - `0x11` LiteRT inference — run/bench `.tflite` models with NNAPI or GPU delegate.
- **Hardware I/O modules**:
  - `0x0C` GNSS/location — real fixes, satellites, speed, bearing, plus raw NMEA
    capture (`nmea [n]`, `nmeasave`) for RTK / post-processing.
  - `0x0E` Camera — offscreen luminance/motion **and** still JPEG capture.
  - `0x0F` BLE scanner — nearby devices with RSSI and service UUIDs.
  - `0x10` Wi-Fi scanner — access points with SSID/BSSID/RSSI/security.
  - `0x12` USB host — enumerate OTG devices, then **real bulk IN/OUT and raw control
    transfers** (`permission`, `open`, `read`, `write`, `control`, `close`).
  - `0x13` NFC — adapter presence/state.
  - `0x14` Haptics — pulses and vibration patterns.
  - `0x15` TTS — speak text.
  - `0x16` Speech-to-text — system recognizer: `info`, `listen [ms] [lang]`, `stop`.
  - `0x17` Display matrix — resolution, density, refresh, supported modes, HDR types,
    current brightness (read-only).
- **Battery / power telemetry** `0x0D` and **torch** `0x0B`.
- **Scrollable, segmented logs**: in-app panels plus `ohl.py logs N`.

## Why TCP and not a Unix socket

Android SELinux denies one app (Termux) from connecting to another app's abstract Unix socket
(`Errno 13`). The daemon therefore listens on loopback TCP and requires a token, which it
publishes to `Downloads/ohl_token.txt` for shells to pick up automatically. The socket is
loopback-only and first-frame authenticated.

## Build

Requires Android SDK + JDK 21 and Gradle. In this environment:

```sh
proot-distro login ubuntu -- bash -lc '
  export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64
  export ANDROID_HOME=/root/android-sdk
  export PATH=$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH
  cd /root/open-hardware-lab
  ./gradlew :app:assembleArm64Debug :app:assembleArm32Debug
'
```

Outputs:
- `app/build/outputs/apk/arm64/debug/app-arm64-debug.apk`
- `app/build/outputs/apk/arm32/debug/app-arm32-debug.apk`

Each APK contains only its own ABI's native libraries (LiteRT's prebuilt `.so` files ignore
`ndk.abiFilters`, so the foreign ABI is stripped per variant via `androidComponents`).

## Install & use (Termux)

One copy-paste to get the SDK:

```sh
curl -fsSL https://raw.githubusercontent.com/ImmortalBeggar/open-hardware-lab/main/termux_sdk/open_hw_lab.py -o ~/ohl.py && python3 ~/ohl.py up
```

Install the APK for your device, open it once (it writes the token and starts the service),
then:

```sh
python3 ~/ohl.py info
python3 ~/ohl.py list                 # 50+ modules on a typical phone
python3 ~/ohl.py defaults             # tier-aware safe loadout (power + accel/mag/baro)
python3 ~/ohl.py about                # version, transport, module count, license
python3 ~/ohl.py enable 0x20          # accelerometer (id from `list`)
python3 ~/ohl.py snapshot 0x20
python3 ~/ohl.py snapshot-all
python3 ~/ohl.py watch 0x20 0.5       # poll values every 0.5 s
python3 ~/ohl.py stream 0x20 100      # real push stream at 100 Hz (Ctrl-C to stop)
python3 ~/ohl.py logs 40
python3 ~/ohl.py panic
```

### Compute from the shell

```sh
python3 ~/ohl.py gpu 1024 256                     # GPU GFLOPS
python3 ~/ohl.py shader 512 512 "void main(){vec2 p=vUv;gl_FragColor=vec4(p,0.0,1.0);}"
python3 ~/ohl.py shadersave 1024 1024 /sdcard/Download/mandel.png \
  "void main(){vec2 c=mix(vec2(-2.0,-1.2),vec2(0.8,1.2),vUv);vec2 z=vec2(0.0);int i=0;for(int n=0;n<200;n++){z=vec2(z.x*z.x-z.y*z.y,2.0*z.x*z.y)+c;if(dot(z,z)>4.0)break;i++;}gl_FragColor=vec4(vec3(float(i)/200.0),1.0);}"
python3 ~/ohl.py audio rms 500
python3 ~/ohl.py audio fft 500
python3 ~/ohl.py audio chirp 18000 22000 700      # ultrasonic sweep
python3 ~/ohl.py delegate gpu                     # or nnapi / cpu / auto
python3 ~/ohl.py models
python3 ~/ohl.py infer add.tflite 1,2,3,4
python3 ~/ohl.py inferbench add.tflite 20
```

### Hardware from the shell

```sh
python3 ~/ohl.py hardware                          # probe every I/O module at once
python3 ~/ohl.py gnss                              # GPS fix + satellites
python3 ~/ohl.py nmea 40                           # last 40 raw NMEA sentences
python3 ~/ohl.py nmeasave                          # save NMEA buffer -> .nmea file
python3 ~/ohl.py cam luma 0 5                      # camera luminance + motion
python3 ~/ohl.py ble scan 2000                     # nearby BLE devices
python3 ~/ohl.py wifi scan 2000                    # nearby access points
python3 ~/ohl.py usb                               # OTG devices + endpoints
python3 ~/ohl.py usb permission 0                  # system USB access dialog
python3 ~/ohl.py usb open 0                        # claim interface, find bulk endpoints
python3 ~/ohl.py usb write text "AT+VERSION?\r"   # bulk OUT
python3 ~/ohl.py usb read 128 1000                 # bulk IN -> hex + ascii
python3 ~/ohl.py nfc
python3 ~/ohl.py vibrate 200 220
python3 ~/ohl.py vibrate pattern 0,120,80,120
python3 ~/ohl.py say hello from the lab
python3 ~/ohl.py stt listen 8000 en-US             # one utterance -> text + confidence
python3 ~/ohl.py stt info                          # engine, permission, last result
python3 ~/ohl.py display                           # panel matrix (refresh/modes/HDR)
python3 ~/ohl.py display modes                     # every Display.Mode
python3 ~/ohl.py display hdr                       # HDR types + luminance bounds
python3 ~/ohl.py rate 0x20 50                      # set a sensor to 50 Hz (0 = default)
```

### Files: capture on the device, pull to the shell

The daemon writes outputs into its own app storage and hands them back over the same socket,
so no shared-storage permission is needed on any Android version.

```sh
python3 ~/ohl.py shot                     # camera JPEG -> prints device path
python3 ~/ohl.py record 3000              # 3 s microphone WAV -> prints device path
python3 ~/ohl.py outls                    # list produced files (name, size, path)
python3 ~/ohl.py pull /path/from/shot.jpg ~/shot.jpg
```

`pull` reads the file in chunks (256 KB max per frame) and is restricted to the app's own
output directory — it cannot be used to read other app data.

Shader source is a fragment shader body. The daemon prepends `precision`, `varying vec2 vUv`
and `uniform vec2 uRes` if you omit them. Output is read back as RGBA and can be saved to PNG.

### Early-warning alarm (no APK changes)

`alarm` watches any module stream and fires on a threshold edge:

```sh
python3 ~/ohl.py alarm 0x20 --above 4 --axis 0 --hz 20 --seconds 10 --vibrate
python3 ~/ohl.py alarm 0x0C --below 5 --say "GPS signal lost" --seconds 60
python3 ~/ohl.py alarm sensor_t1_icm456xy_acc_32 --above 30 --csv ~/impact.csv
```

- `--above X` / `--below Y`, `--axis N`, `--hz N`, `--seconds S` (0 = until Ctrl-C)
- `--vibrate` pulses the motor, `--say TEXT` speaks, `--csv FILE` logs every sample
- triggers on the rising edge with a 1 s cooldown, then prints a min/max/mean summary

This is the blueprint's early-warning node built entirely from the existing daemon:
no rebuild, no new permissions.

### Speech to text & display matrix

`0x16` wraps the system `SpeechRecognizer` (created on the main looper, session waited on
the socket thread). `listen` returns text, confidence, alternatives and partials:

```sh
python3 ~/ohl.py stt listen 8000 en-US
python3 ~/ohl.py stt stop
```

It needs `RECORD_AUDIO`, which the foreground service already declares as `microphone`.
If no recognizer engine is installed, `stt info` reports `available:false`.

`0x17` reports the panel matrix without changing it (mode changes need an activity window):

```sh
python3 ~/ohl.py display            # width/height/density/refresh/rotation/state + modes/HDR
python3 ~/ohl.py display modes      # modeId, resolution, refresh, alternative rates
python3 ~/ohl.py display hdr        # hdr10 / hlg / dolby_vision + luminance bounds
python3 ~/ohl.py display brightness # current 0-255 level + fraction
```

### LAB tab (in-app recorder)

The **LAB** tab records an experiment without a shell:

- set duration (seconds) and rate (Hz), tap **START RECORDING**
- a live sparkline plots the selected enabled module (◀ ▶ to change)
- the bundle lands in the daemon output dir as `lab-<stamp>/`
- list and pull it from Termux: `ohl.py outls` then `ohl.py pull <path>`

Same bundle format as the shell `experiment` command: `sensors.csv`,
`hardware_manifest.json`, `daemon.log`, `CITATION.bib`, `README.md`.

### Raw GNSS measurements

On API 24+ the GNSS module now subscribes to `GnssMeasurementsEvent`:

```sh
python3 ~/ohl.py gnss status     # includes clockBiasNanos / clockDriftNanosPerSecond
python3 ~/ohl.py gnss raw 3      # last 3 epochs: receiver clock + per-satellite data
python3 ~/ohl.py gnss rawsave    # write gnss-raw-<stamp>.json for offline work
```

Each satellite row carries `pseudorangeRateMps`, `receivedSvTimeNanos`,
`cn0DbHz`, `multipath`, and (API 26+) `carrierFrequencyHz`. Needs open sky and
GPS on; indoors you will see `rawSupported: true` with zero epochs.

### Hot-loadable `.ohlexp` scripts (no APK changes)

A `.ohlexp` file is plain JSON that orchestrates the running modules — no rebuild,
no reinstall. Scaffold one, edit it, run it:

```sh
python3 ~/ohl.py new drop-test            # -> ~/ohl-scripts/drop-test.ohlexp
python3 ~/ohl.py scripts                  # list your scripts
python3 ~/ohl.py run ~/ohl-scripts/drop-test.ohlexp
```

Module refs accept `"0x20"`, `32`, or a module key such as
`"sensor_t1_icm456xy_acc_32"`. Step types:

| Step | Fields | Effect |
|---|---|---|
| `settle` | `seconds` | pause before sampling |
| `sample` | `seconds`, `hz`, `file`, optional `modules` | sample all (or listed) enabled modules to `ts_ns,id,key,values` CSV |
| `stream` | `module`, `hz`, `seconds`, `file` | high-rate push stream to `ts_ns,v0,v1,...` CSV |
| `command` | `module`, `command`, `file` | run any module command, save its response |

Each run writes `~/ohl-experiments/<name>-<stamp>/` with the data CSVs,
`hardware_manifest.json`, `summary.json` (per-axis count/min/max/mean/std),
`commands.json`, `daemon.log`, `CITATION.bib`, and `README.md`.

```json
{
  "$schema": "ohlexp/1",
  "name": "drop-test",
  "enable": ["sensor_t1_icm456xy_acc_32"],
  "steps": [
    {"type": "settle", "seconds": 1},
    {"type": "sample", "seconds": 10, "hz": 20, "file": "sensors.csv"},
    {"type": "stream", "module": "sensor_t1_icm456xy_acc_32", "hz": 100, "seconds": 5,
     "file": "accel-100hz.csv"}
  ]
}
```

### Experiment bundles (no APK changes)

The SDK can turn the running daemon into a reproducible experiment recorder:

```sh
python3 ~/ohl.py manifest ~/hardware_manifest.json   # device + modules snapshot
python3 ~/ohl.py logcsv 0x20 10 50 ~/accel.csv       # 10 s of accel at 50 Hz -> CSV
python3 ~/ohl.py experiment drop-test 20 25          # 20 s, 25 Hz, all enabled modules
```

`experiment` creates `~/ohl-experiments/<name>-<timestamp>/` containing:

- `hardware_manifest.json` — device, tier, every module and its state
- `sensors.csv` — `ts_ns,id,key,values` rows from all enabled modules
- `daemon.log` — the daemon's recent log lines
- `CITATION.bib` — ready-to-use citation (MIT software / CC BY-SA 4.0 datasets)

This is the first step of the "zero-rebuild extensibility" phase: scripts orchestrate the
existing hardware modules without touching the APK.

### Models

Drop `.tflite` files into the app's `models/` directory (the path is printed by
`ohl.py models`), then `infer` / `inferbench` them. A small `add.tflite` is bundled as a smoke
test. On Android, NNAPI and the GPU delegate are only usable for models **the app itself
loads** — that is why the model directory exists instead of accepting arbitrary code from the
shell.

## Protocol (OHWL v2, little-endian)

```
Request  (client -> daemon): OHWL | ver=2 | op | mod | flags | len(u32le) | payload
Response (daemon -> client): OHWL | ver=2 | status | mod | flags | ts_ns(u64le) | len(u32le) | payload
```

- Max payload 256 KB. Loopback peers only. First frame must be `HELLO` with the token.
- Ops: `PING SCAN LIST TOGGLE EXEC SNAPSHOT SNAPSHOT_ALL INFO HELLO LOGS FILE FILES
  SUBSCRIBE UNSUBSCRIBE DEFAULTS DONT_PANIC`.
- Push streaming: `SUBSCRIBE` (payload `rate_hz u32le`, 0 = module default) turns the
  connection into a stream. Each frame has `FLAG_PUSH` set, `ts_ns` = sample time and
  payload = the module's `f32` snapshot array (same layout as `SNAPSHOT`). `UNSUBSCRIBE`
  returns the socket to request/response mode; closing the socket also stops it.
- Status: `OK BAD_REQUEST NOT_FOUND DENIED NOT_ENABLED PANICKED INTERNAL TOO_LARGE`.

## About & license

The app shows an **ABOUT** card on the DEVICE tab with the running version, ABI, module count,
transport and license. The full MIT text is available in-app (`View MIT license` / `Copy
license`), in `LICENSE`, and from the shell:

```sh
python3 ~/ohl.py about
```

**Author:** Gorky Abrol (ImmortalBeggar) and friends — issues and pull requests welcome.
Telegram: [Fellow cultivators chat group](https://t.me/Fellow_cultivators_chat_group)

Software is **MIT** licensed. Public observatory datasets produced with OHWLab are intended to
be shared under **CC BY-SA 4.0**, per the blueprint.

## Tests

`tests/run_tests.sh` starts a mock daemon and exercises every SDK command (no device needed):

```sh
./tests/run_tests.sh
```
