#!/bin/sh
# Regression guard for the v0.9.0 startup hang: snapshot() ran on the UI thread and
# waited 600 ms per sensor, freezing the app until Android killed it.
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
fail=0
DS="$ROOT/app/src/main/java/com/openhwlab/modules/DynamicSensors.kt"
UI="$ROOT/app/src/main/java/com/openhwlab/ui/MainActivity.kt"
REG="$ROOT/app/src/main/java/com/openhwlab/core/DontPanicAndRegistry.kt"

# The plain snapshot() must return immediately.
if grep -q "override fun snapshot(): FloatArray = last.get()" "$DS"; then
  echo "ok   sensor-snapshot-nonblocking"
else
  echo "FAIL sensor-snapshot-nonblocking (snapshot() may block again)"
  fail=1
fi

# Any wait must live only inside snapshotBlocking().
blocking=$(awk '/override fun snapshotBlocking/,/^    }/' "$DS")
if printf '%s' "$blocking" | grep -q "await"; then
  echo "ok   blocking-wait-isolated"
else
  echo "FAIL blocking-wait-isolated (snapshotBlocking should own the wait)"
  fail=1
fi

# Socket callers use snapshotBlocking; the interface must expose it.
if grep -q "fun snapshotBlocking" "$REG"; then
  echo "ok   snapshot-blocking-api"
else
  echo "FAIL snapshot-blocking-api"
  fail=1
fi

# The UI ticker must skip disabled modules before asking for data.
if grep -q "if (!m.isEnabled)" "$UI"; then
  echo "ok   ui-skips-disabled"
else
  echo "FAIL ui-skips-disabled"
  fail=1
fi

# The long module list must be built after the first frame.
if grep -q "b.root.post { runCatching { buildModuleList() } }" "$UI"; then
  echo "ok   module-list-deferred"
else
  echo "FAIL module-list-deferred"
  fail=1
fi

SVC="$ROOT/app/src/main/java/com/openhwlab/core/OpenHwLabService.kt"

# Every module group must be registered in both entry points.
if grep -q "RadioRegistrar.registerAll()" "$UI" && grep -q "HardwareIoRegistrar.registerAll()" "$UI"; then
  echo "ok   ui-registers-all-groups"
else
  echo "FAIL ui-registers-all-groups"
  fail=1
fi
if grep -q "if (ModuleRegistry.all().isNotEmpty()) return" "$SVC"; then
  echo "FAIL svc-no-early-registration-return"
  fail=1
else
  echo "ok   svc-no-early-registration-return"
fi
if grep -q "fun registerIfAbsent" "$REG"; then
  echo "ok   registry-idempotent"
else
  echo "FAIL registry-idempotent"
  fail=1
fi

MAN="$ROOT/app/src/main/AndroidManifest.xml"
AUD="$ROOT/app/src/main/java/com/openhwlab/modules/AudioDspModule.kt"

# Camera + microphone must be legal from the background service.
if grep -q 'FOREGROUND_SERVICE_CAMERA' "$MAN" && \
   grep -q 'FOREGROUND_SERVICE_MICROPHONE' "$MAN" && \
   grep -q 'foregroundServiceType="specialUse|camera|microphone"' "$MAN"; then
  echo "ok   manifest-fgs-camera-mic"
else
  echo "FAIL manifest-fgs-camera-mic (Android 14 blocks camera/mic in background)"
  fail=1
fi
if grep -q 'FOREGROUND_SERVICE_TYPE_CAMERA' "$SVC" && \
   grep -q 'FOREGROUND_SERVICE_TYPE_MICROPHONE' "$SVC"; then
  echo "ok   service-applies-media-types"
else
  echo "FAIL service-applies-media-types"
  fail=1
fi

# Safe defaults must not point at removed fixed sensor ids.
if grep -q 'setModuleState(0x04' "$SVC" || grep -q 'setModuleState(0x07' "$SVC"; then
  echo "FAIL defaults-no-stale-sensor-ids"
  fail=1
else
  echo "ok   defaults-no-stale-sensor-ids"
fi

# A silent recording must be reported, not hidden behind "bytes=...".
if grep -q '"silent":\$silent' "$AUD"; then
  echo "ok   audio-reports-silence"
else
  echo "FAIL audio-reports-silence"
  fail=1
fi

GNSS="$ROOT/app/src/main/java/com/openhwlab/modules/RadioModules.kt"
LAB="$ROOT/app/src/main/java/com/openhwlab/core/LabRecorder.kt"
SPARK="$ROOT/app/src/main/java/com/openhwlab/ui/SparklineView.kt"
LAYOUT="$ROOT/app/src/main/res/layout/activity_main.xml"
SDK="$ROOT/termux_sdk/open_hw_lab.py"

# Raw GNSS clock/pseudorange support must stay present.
if grep -q "GnssMeasurementsEvent" "$GNSS" && grep -q 'rawsave' "$GNSS"; then
  echo "ok   gnss-raw-measurements"
else
  echo "FAIL gnss-raw-measurements"
  fail=1
fi

# In-app experiment recorder + LAB tab.
if [ -f "$LAB" ] && grep -q "panelLab" "$UI" && grep -q "LabRecorder" "$UI"; then
  echo "ok   lab-recorder-ui"
else
  echo "FAIL lab-recorder-ui"
  fail=1
fi
if [ -f "$SPARK" ] && grep -q "SparklineView" "$LAYOUT"; then
  echo "ok   lab-sparkline"
else
  echo "FAIL lab-sparkline"
  fail=1
fi

# Hot-loadable .ohlexp scripts (zero-rebuild extensibility).
if grep -q "def cmd_run" "$SDK" && grep -q "OHLEXP_TEMPLATE" "$SDK" && grep -q 'cmd == "run"' "$SDK"; then
  echo "ok   sdk-ohlexp-runner"
else
  echo "FAIL sdk-ohlexp-runner"
  fail=1
fi

# v0.15.0 modules: speech-to-text + display matrix, with recognizer visibility.
STT="$ROOT/app/src/main/java/com/openhwlab/modules/SpeechToTextModule.kt"
DISP="$ROOT/app/src/main/java/com/openhwlab/modules/DisplayMatrixModule.kt"
REG="$ROOT/app/src/main/java/com/openhwlab/modules/HardwareIoModules.kt"
MANIFEST="$ROOT/app/src/main/AndroidManifest.xml"

if [ -f "$STT" ] && grep -q "SpeechRecognizer" "$STT" && grep -q "0x16" "$STT" \
   && grep -q "SpeechToTextModule()" "$REG"; then
  echo "ok   stt-module"
else
  echo "FAIL stt-module"
  fail=1
fi
if [ -f "$DISP" ] && grep -q "supportedModes" "$DISP" && grep -q "0x17" "$DISP" \
   && grep -q "DisplayMatrixModule()" "$REG"; then
  echo "ok   display-matrix-module"
else
  echo "FAIL display-matrix-module"
  fail=1
fi
if grep -q "<queries>" "$MANIFEST" && grep -q "RecognitionService" "$MANIFEST"; then
  echo "ok   manifest-recognition-queries"
else
  echo "FAIL manifest-recognition-queries"
  fail=1
fi

# Edge-triggered early-warning monitor.
if grep -q "def cmd_alarm" "$SDK" && grep -q 'cmd == "alarm"' "$SDK"; then
  echo "ok   sdk-alarm"
else
  echo "FAIL sdk-alarm"
  fail=1
fi

# Shell-side experiment bundles.
if grep -q "def cmd_experiment" "$SDK" && grep -q "hardware_manifest.json" "$SDK"; then
  echo "ok   sdk-experiment-bundle"
else
  echo "FAIL sdk-experiment-bundle"
  fail=1
fi

TOUCH="$ROOT/app/src/main/java/com/openhwlab/core/TouchBridge.kt"
ACC="$ROOT/app/src/main/java/com/openhwlab/core/TouchAccessibilityService.kt"
TMOD="$ROOT/app/src/main/java/com/openhwlab/modules/TouchInputModule.kt"
ACCSVC="$ROOT/app/src/main/AndroidManifest.xml"

# Key events must pass through to apps: onKeyEvent may never return true.
if grep -q "return false // never swallow" "$TOUCH"; then
  echo "ok   touch-keys-not-consumed"
else
  echo "FAIL touch-keys-not-consumed (returning true breaks volume/power)"
  fail=1
fi

# Raw motion capture must stay opt-in; the accessibility config must not request it.
if grep -q "FLAG_SEND_MOTION_EVENTS" "$ROOT/app/src/main/res/xml/touch_accessibility.xml"; then
  echo "FAIL touch-capture-not-default (config requests motion capture)"
  fail=1
else
  echo "ok   touch-capture-not-default"
fi

# The capture window must expire on its own.
if grep -q "fun expireCaptureIfDue" "$TOUCH" && grep -q "expireCaptureIfDue" "$ACC"; then
  echo "ok   touch-capture-expires"
else
  echo "FAIL touch-capture-expires"
  fail=1
fi

# The accessibility service must be declared with the binder permission + config.
if grep -q 'BIND_ACCESSIBILITY_SERVICE' "$ACCSVC" && \
   grep -q 'touch_accessibility' "$ACCSVC"; then
  echo "ok   touch-service-declared"
else
  echo "FAIL touch-service-declared"
  fail=1
fi

# Motion capture needs API 31+; the guard must survive on minSdk 21.
if grep -q "Build.VERSION.SDK_INT < 31" "$TOUCH"; then
  echo "ok   touch-api-guard"
else
  echo "FAIL touch-api-guard"
  fail=1
fi

# The module must be registered next to the other I/O modules.
if grep -q "TouchInputModule()" "$ROOT/app/src/main/java/com/openhwlab/modules/HardwareIoModules.kt"; then
  echo "ok   touch-registered"
else
  echo "FAIL touch-registered"
  fail=1
fi

# About/help content must stay in the app.
if grep -q "fun showHelp" "$UI" && grep -q "btnOpenHelp" "$UI"; then
  echo "ok   about-help-panel"
else
  echo "FAIL about-help-panel"
  fail=1
fi
DS="$ROOT/app/src/main/java/com/openhwlab/modules/DynamicSensors.kt"
UI="$ROOT/app/src/main/java/com/openhwlab/ui/MainActivity.kt"
REG="$ROOT/app/src/main/java/com/openhwlab/core/DontPanicAndRegistry.kt"

# Max-rate unlock must use SENSOR_DELAY_FASTEST (0 us), not a 200 ms floor.
if grep -q "return 0 // SENSOR_DELAY_FASTEST" "$DS" && grep -q "fun maxRateHz" "$DS"; then
  echo "ok   sensor-max-rate-unlock"
else
  echo "FAIL sensor-max-rate-unlock (sampleRateHz<=0 must map to FASTEST)"
  fail=1
fi

# The rate slider and presets must exist in the module list UI.
if grep -q "btnEnableAllSensors" "$UI" && grep -q "moduleSearch" "$UI" && grep -q "RATE_STEPS" "$UI"; then
  echo "ok   module-search-and-presets"
else
  echo "FAIL module-search-and-presets"
  fail=1
fi

# Module list must be grouped by category.
if grep -q "sortedWith(compareBy({ it.category" "$UI"; then
  echo "ok   module-list-grouped"
else
  echo "FAIL module-list-grouped"
  fail=1
fi

# maxRateHz belongs on the shared interface so the UI can drive any rate-adjustable module.
if grep -q "fun maxRateHz(): Int = 0" "$REG"; then
  echo "ok   max-rate-on-interface"
else
  echo "FAIL max-rate-on-interface"
  fail=1
fi


exit $fail
