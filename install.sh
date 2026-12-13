#!/data/data/com.termux/files/usr/bin/sh
# Open Hardware Lab - one-line Termux setup.
# Usage:  sh install.sh            (auto-detects device ABI)
#         sh install.sh /path/apk
set -e

APK="${1:-}"
HOME_DIR="${HOME:-$PWD}"

echo "== Open Hardware Lab setup =="

# 1) locate SDK next to this script (or in Downloads)
SDK_SRC=""
for p in "$(dirname "$0")/ptilo.py" "$(dirname "$0")/termux_sdk/ptilo.py" \
         /sdcard/Download/ptilo.py /storage/emulated/0/Download/ptilo.py
do
  [ -f "$p" ] && SDK_SRC="$p" && break
done
if [ -n "$SDK_SRC" ]; then
  cp "$SDK_SRC" "$HOME_DIR/ptilo.py"
  chmod +x "$HOME_DIR/ptilo.py"
  echo "sdk  -> $HOME_DIR/ptilo.py"
else
  echo "sdk  !! ptilo.py not found next to install.sh"
fi

# 2) find the APK matching this device's ABI
if [ -z "$APK" ]; then
  ABI="$(getprop ro.product.cpu.abi 2>/dev/null || echo arm64-v8a)"
  case "$ABI" in
    arm64*) WANT="arm64" ;;
   armeabi*|armv7*) WANT="arm32" ;;
    *) WANT="arm64" ;;
  esac
  for p in "$(dirname "$0")/OpenHardwareLab-$WANT"*.apk /sdcard/Download/OpenHardwareLab-$WANT"*.apk \
           /storage/emulated/0/Download/OpenHardwareLab-$WANT"*.apk"
  do
    [ -f "$p" ] && APK="$p" && break
  done
  echo "abi  -> $ABI (looking for $WANT)"
fi

# 3) open the installer (Android requires a user tap for installs)
if [ -n "$APK" ] && [ -f "$APK" ]; then
  echo "apk  -> $APK"
  if command -v termux-open >/dev/null 2>&1; then
    termux-open "$APK" || true
    echo "     installer opened: tap Install"
  fi
else
  echo "apk  !! no APK found; pass its path: sh install.sh /path/to.apk"
fi

# 4) what to run after installing + opening the app once
cat <<TIP

Next:
  1. Install the APK, then OPEN the app once (it publishes the access token).
  2. Tap "START SERVICE".
  3. Run:  python3 ~/ptilo.py up
     then: python3 ~/ptilo.py list
TIP
