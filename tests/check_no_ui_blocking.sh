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
SDK="$ROOT/termux_sdk/ptilo.py"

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

# Hot-loadable .ptiloexp scripts (zero-rebuild extensibility).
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

# --- beta update channel -----------------------------------------------------
UPD="$ROOT/app/src/main/java/com/openhwlab/core/UpdateManager.kt"
MAN="$ROOT/app/src/main/AndroidManifest.xml"

# The updater must never install silently: install() only ever hands the APK to the
# system installer via an ACTION_VIEW intent.
if grep -q 'Intent(Intent.ACTION_VIEW)' "$UPD" && ! grep -q "PackageInstaller.Session" "$UPD"; then
  echo "ok   update-no-silent-install"
else
  echo "FAIL update-no-silent-install"
  fail=1
fi

# Only GitHub hosts may be downloaded from (no arbitrary URL).
if grep -q "ALLOWED_HOSTS" "$UPD" && grep -q "startsWith(\"https://\")" "$UPD"; then
  echo "ok   update-https-github-only"
else
  echo "FAIL update-https-github-only"
  fail=1
fi

# APK is validated before it is offered to the installer.
if grep -q "looksLikeApk" "$UPD"; then
  echo "ok   update-validates-apk"
else
  echo "FAIL update-validates-apk"
  fail=1
fi

# Install needs the user's "unknown apps" permission, requested explicitly.
if grep -q "canRequestPackageInstalls" "$UPD" && grep -q "ACTION_MANAGE_UNKNOWN_APP_SOURCES" "$UPD"; then
  echo "ok   update-asks-install-permission"
else
  echo "FAIL update-asks-install-permission"
  fail=1
fi

# The APK is shared through a scoped FileProvider, not a world-readable path.
if grep -q "com.openhwlab.fileprovider" "$MAN" && grep -q "grantUriPermissions" "$MAN"; then
  echo "ok   update-fileprovider-scoped"
else
  echo "FAIL update-fileprovider-scoped"
  fail=1
fi

# The daemon-side op reports status but cannot install.
if grep -q "OP_UPDATE" "$ROOT/app/src/main/java/com/openhwlab/core/Protocol.kt"    && grep -q "install requires the user in the app" "$ROOT/app/src/main/java/com/openhwlab/core/OpenHwLabService.kt"; then
  echo "ok   update-op-status-only"
else
  echo "FAIL update-op-status-only"
  fail=1
fi

# --- access / consent gate ---------------------------------------------------
ACCESS="$ROOT/app/src/main/java/com/openhwlab/core/AccessControl.kt"
RECV="$ROOT/app/src/main/java/com/openhwlab/core/AccessDecisionReceiver.kt"
SVC="$ROOT/app/src/main/java/com/openhwlab/core/OpenHwLabService.kt"

# Sensitive ops must go through guard() before dispatch.
if grep -q "AccessControl.guard(" "$SVC" && grep -q "needsConsent(" "$SVC"; then
  echo "ok   access-gate-before-dispatch"
else
  echo "FAIL access-gate-before-dispatch"
  fail=1
fi

# The prompt has Accept / Decline actions and is a real notification, not a silent allow.
if grep -q "ALLOW ONCE" "$ACCESS" && grep -q "DENY" "$ACCESS" \
   && grep -q "nm.notify" "$ACCESS"; then
  echo "ok   access-consent-notification"
else
  echo "FAIL access-consent-notification"
  fail=1
fi

# Decisions persist as allow/deny rules in SharedPreferences.
if grep -q "saveRules(ctx" "$ACCESS" && grep -q "putString(KEY_RULES" "$ACCESS"; then
  echo "ok   access-whitelist-persisted"
else
  echo "FAIL access-whitelist-persisted"
  fail=1
fi

# The decision receiver stays private to the app.
if grep -q "AccessDecisionReceiver" "$MAN" && grep -q "android:exported=\"false\"" "$MAN"; then
  echo "ok   access-receiver-not-exported"
else
  echo "FAIL access-receiver-not-exported"
  fail=1
fi

# Policy is manageable from a shell, and status is readable even after a denial.
if grep -q "OP_ACCESS" "$ROOT/app/src/main/java/com/openhwlab/core/Protocol.kt" \
   && grep -q "Protocol.OP_ACCESS" "$SVC"; then
  echo "ok   access-policy-from-shell"
else
  echo "FAIL access-policy-from-shell"
  fail=1
fi

# It must be honest that labels cannot be verified.
if grep -q "self-declared" "$ACCESS"; then
  echo "ok   access-honest-about-labels"
else
  echo "FAIL access-honest-about-labels"
  fail=1
fi

# --- drawer + link handling --------------------------------------------------
LAY="$ROOT/app/src/main/res/layout/activity_main.xml"
UI="$ROOT/app/src/main/java/com/openhwlab/ui/MainActivity.kt"

if grep -q "btnDrawerMenu" "$LAY" && grep -q "drawerRoot" "$LAY" \
   && grep -q "toggleDrawer" "$UI"; then
  echo "ok   drawer-toggle"
else
  echo "FAIL drawer-toggle"
  fail=1
fi

# About links are clickable and open the browser.
if grep -q "aboutGithub" "$LAY" && grep -q "openUrl" "$UI" \
   && grep -q "textIsSelectable" "$LAY"; then
  echo "ok   about-links-clickable"
else
  echo "FAIL about-links-clickable"
  fail=1
fi

# --- next-phase features -----------------------------------------------------
# Optional day/night theme; dark stays the default and no mascot/images touched.
if grep -q "class PtiloApp" "$ROOT/app/src/main/java/com/openhwlab/PtiloApp.kt"    && grep -q "ThemeMode.apply" "$ROOT/app/src/main/java/com/openhwlab/PtiloApp.kt"    && [ -f "$ROOT/app/src/main/res/values-night/colors.xml" ]    && grep -q "Theme_OpenHardwareLab_Day" "$UI"; then
  echo "ok   theme-optional-daynight"
else
  echo "FAIL theme-optional-daynight"
  fail=1
fi

# Drive upload wizard can take an arbitrary file/script, not just the live logs.
if [ -f "$ROOT/app/src/main/java/com/openhwlab/core/CloudDrive.kt" ]    && grep -q "btnDriveUploadFile" "$LAY"    && grep -q "ActivityResultContracts.OpenDocument" "$UI"    && grep -q "queryDisplayName" "$UI"; then
  echo "ok   drive-upload-wizard"
else
  echo "FAIL drive-upload-wizard"
  fail=1
fi

# Cloud shell can hand the ssh command to Termux without bundling an SSH stack.
if grep -q "com.termux.permission.RUN_COMMAND" "$MAN"    && grep -q "com.termux.RUN_COMMAND" "$UI"    && grep -q "fun sshArgs" "$ROOT/app/src/main/java/com/openhwlab/core/CloudShell.kt"; then
  echo "ok   cloud-shell-termux"
else
  echo "FAIL cloud-shell-termux"
  fail=1
fi

# View profiles exist and hide panels rather than deleting features.
if [ -f "$ROOT/app/src/main/java/com/openhwlab/core/ViewProfile.kt" ]    && grep -q "btnProfileNext" "$LAY"    && grep -q "ViewProfile.showLogs" "$UI"; then
  echo "ok   view-profiles"
else
  echo "FAIL view-profiles"
  fail=1
fi

# SDK can push files to Drive from a shell.
if grep -q "elif cmd == \"push\"" "$ROOT/termux_sdk/ptilo.py"    && grep -q "PTILO_DRIVE_TOKEN" "$ROOT/termux_sdk/ptilo.py"; then
  echo "ok   sdk-drive-push"
else
  echo "FAIL sdk-drive-push"
  fail=1
fi

# Drawer must overlay the screen and scroll, so no menu item is unreachable.
if grep -q 'android:id="@+id/drawerPanel"' "$LAY"    && grep -q 'android:scrollbars="vertical"' "$LAY"    && grep -q 'android:fillViewport="true"' "$LAY"; then
  echo "ok   drawer-scrollable"
else
  echo "FAIL drawer-scrollable"
  fail=1
fi

# Guided Drive wizard (no terminal knowledge required).
if grep -q "OPEN GOOGLE CLOUD CONSOLE" "$UI"    && grep -q "showDriveTokenDialog" "$UI"    && grep -q "SIGN IN WITH BROWSER" "$UI"    && grep -q "SIGN OUT / UNLINK" "$UI"; then
  echo "ok   drive-login-wizard"
else
  echo "FAIL drive-login-wizard"
  fail=1
fi

# Drive uploads honour the configured folder (created on first use).
if grep -q "ensureFolder" "$ROOT/app/src/main/java/com/openhwlab/core/CloudDrive.kt"    && grep -q "application/vnd.google-apps.folder" "$ROOT/app/src/main/java/com/openhwlab/core/CloudDrive.kt"; then
  echo "ok   drive-folder-upload"
else
  echo "FAIL drive-folder-upload"
  fail=1
fi

# Scientific browser is built in and scoped to http(s).
SCI="$ROOT/app/src/main/java/com/openhwlab/ui/SciBrowserActivity.kt"
if [ -f "$SCI" ] && grep -q "SciBrowserActivity" "$MAN"    && grep -q "btnSciBrowser" "$LAY"    && grep -q "arxiv.org" "$SCI"; then
  echo "ok   scientific-browser"
else
  echo "FAIL scientific-browser"
  fail=1
fi

# Advanced controls expose rates, delays and diagnostics from the menu.
if grep -q "btnAdvanced" "$LAY"    && grep -q "showAllSensorRatesDialog" "$UI"    && grep -q "showAllSensorDelaysDialog" "$UI"    && grep -q "showDiagnosticsDialog" "$UI"; then
  echo "ok   advanced-controls"
else
  echo "FAIL advanced-controls"
  fail=1
fi

# --- vendor NPU delegates ----------------------------------------------------
CAT="$ROOT/app/src/main/assets/delegate_catalog.json"
PACKS="$ROOT/app/src/main/java/com/openhwlab/core/NpuPacks.kt"
COMPILED="$ROOT/app/src/main/java/com/openhwlab/modules/LiteRtCompiled.kt"
ACC="$ROOT/app/src/main/java/com/openhwlab/ui/AcceleratorsActivity.kt"

# The catalog is shipped as an asset and lists only official hosts.
if [ -f "$CAT" ] && grep -q "dl.google.com" "$CAT" \
   && grep -q "repo1.maven.org" "$CAT" && grep -q "litert_npu_runtime_libraries_jit" "$CAT"; then
  echo "ok   delegate-catalog-official-hosts"
else
  echo "FAIL delegate-catalog-official-hosts"
  fail=1
fi

# Every pack artifact must be pinned by SHA-256.
if grep -q '"sha256"' "$CAT" && ! grep -q '"sha256": ""' "$CAT"; then
  echo "ok   delegate-catalog-pinned"
else
  echo "FAIL delegate-catalog-pinned"
  fail=1
fi

# Downloads are restricted to an allowlist and verified before extraction.
if grep -q "ALLOWED_HOSTS" "$PACKS" && grep -q "sha256(part) != a.sha256" "$PACKS" \
   && grep -q "isAllowed(a.url)" "$PACKS"; then
  echo "ok   delegate-download-verified"
else
  echo "FAIL delegate-download-verified"
  fail=1
fi

# Automatic install may only touch open/Apache packs, never proprietary runtimes.
if grep -q "filter { it.open && it.auto && !isInstalled" "$PACKS" \
   && grep -q "no vendor NPU runtime is published" "$PACKS"; then
  echo "ok   delegate-auto-open-only"
else
  echo "FAIL delegate-auto-open-only"
  fail=1
fi

# CompiledModel gets the downloaded directory through Environment.Option.
if grep -q "DispatchLibraryDir" "$COMPILED" && grep -q "CompilerPluginLibraryDir" "$COMPILED"; then
  echo "ok   delegate-compiled-dirs"
else
  echo "FAIL delegate-compiled-dirs"
  fail=1
fi

# Legacy devices can exchange packs offline.
if grep -q "fun exportZip" "$PACKS" && grep -q "fun importZip" "$PACKS" \
   && grep -q "exports" "$ROOT/app/src/main/res/xml/file_paths.xml"; then
  echo "ok   delegate-export-import"
else
  echo "FAIL delegate-export-import"
  fail=1
fi

# The screen is reachable from the drawer and the advanced menu.
if grep -q "AcceleratorsActivity" "$MAN" && grep -q "btnAccelerators" "$LAY" \
   && grep -q "btnAccelerators.setOnClickListener" "$UI"; then
  echo "ok   delegate-screen-reachable"
else
  echo "FAIL delegate-screen-reachable"
  fail=1
fi

# Open packs are self-loaded at startup on a worker thread (no UI blocking).
if grep -q "NpuPacks.autoInstallOpen" "$UI" && grep -q "Thread {" "$UI"; then
  echo "ok   delegate-self-load"
else
  echo "FAIL delegate-self-load"
  fail=1
fi

# Honest reporting: NPU is only claimed when a pack is installed.
if grep -q "installedPackForDevice" "$PACKS" \
   && grep -q "no delegate pack" "$PACKS" \
   && grep -q "falls back to GPU" "$ACC"; then
  echo "ok   delegate-honest-status"
else
  echo "FAIL delegate-honest-status"
  fail=1
fi


exit $fail
