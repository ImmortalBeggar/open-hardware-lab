#!/usr/bin/env bash
# Run the OHL dashboard prototype: bridge + page, opened in Chrome on this device.
#
#   bash prototype/run.sh          # start on :8099 and open Chrome
#   bash prototype/run.sh 9000     # custom port
#
# The Open Hardware Lab app must be running (START SERVICE) for live data;
# the page still loads and explains what's missing if it isn't.
set -u
cd "$(dirname "$0")/.." || exit 1

PORT="${1:-8099}"

if ! command -v python3 >/dev/null; then
  echo "python3 not found"; exit 1
fi

# A stale bridge on the port would silently serve an old page.
if python3 - "$PORT" <<'PY'
import socket, sys
s = socket.socket(); s.settimeout(0.6)
try:
    s.connect(("127.0.0.1", int(sys.argv[1]))); sys.exit(0)
except OSError:
    sys.exit(1)
finally:
    s.close()
PY
then
  echo "Port $PORT already in use. Stop the old bridge first, or pass another port."
  exit 1
fi

URL="http://127.0.0.1:$PORT/"
echo "OHL dashboard -> $URL"
echo "(Ctrl+C to stop)"

python3 prototype/bridge.py --port "$PORT" &
BR=$!
trap 'kill $BR 2>/dev/null' EXIT INT TERM
sleep 1.5

# open Chrome on the phone if a browser intent is available; otherwise just print
if command -v am >/dev/null 2>&1; then
  am start -a android.intent.action.VIEW -d "$URL" -p com.android.chrome >/dev/null 2>&1 \
    || am start -a android.intent.action.VIEW -d "$URL" >/dev/null 2>&1 \
    || echo "Open $URL manually in Chrome."
else
  echo "Open $URL in Chrome."
fi

wait "$BR"
