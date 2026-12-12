#!/usr/bin/env bash
# Verify the dashboard bridge end to end against the mock daemon (no phone needed).
set -u
cd "$(dirname "$0")/.." || exit 1

TMP="${TMPDIR:-/data/user/0/ai.antigem/files/usr/tmp}"
PORT=8131
MOCK_PORT=47820

cleanup() {
  [ -n "${BR:-}" ] && kill "$BR" 2>/dev/null
  [ -n "${MOCK:-}" ] && kill "$MOCK" 2>/dev/null
  wait 2>/dev/null
}
trap cleanup EXIT

OHL_TOKEN=testtoken123 python3 tests/mock_daemon.py "$MOCK_PORT" >/dev/null 2>&1 &
MOCK=$!
sleep 1.2

OHL_TOKEN=testtoken123 OHL_PORT=47820 python3 prototype/bridge.py --port "$PORT" --token testtoken123 >"$TMP/br.log" 2>&1 &
BR=$!
sleep 2

fail=0
check() { # name, url, jq-ish python expr
  local name="$1" url="$2" expr="$3"
  local body
  body=$(curl -s --max-time 10 "$url")
  if python3 -c "import json,sys;d=json.loads(sys.argv[1]);r=($expr);sys.exit(0 if r else 1)" "$body" 2>/dev/null; then
    echo "ok   $name"
  else
    echo "FAIL $name  ->  ${body:0:160}"
    fail=$((fail+1))
  fi
}

check status   "http://127.0.0.1:$PORT/api/status"       "d['connected'] is True"
check ping     "http://127.0.0.1:$PORT/api/status"       "d.get('ping')=='PONG'"
check modules  "http://127.0.0.1:$PORT/api/modules"      "len(d['modules'])>0"
check info     "http://127.0.0.1:$PORT/api/info"         "'version' in d"
check scan     "http://127.0.0.1:$PORT/api/scan"         "'tier' in d"
check snapshot "http://127.0.0.1:$PORT/api/snapshot_all" "'snapshots' in d"
# index.html is not json; check separately
code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "http://127.0.0.1:$PORT/")
[ "$code" = "200" ] && echo "ok   page (200)" || { echo "FAIL page ($code)"; fail=$((fail+1)); }

# websocket: two modules at once
echo "---- websocket ----"
python3 - "$PORT" <<'PY'
import base64, json, os, socket, struct, sys
port = int(sys.argv[1])
s = socket.create_connection(("127.0.0.1", port), timeout=10)
key = base64.b64encode(os.urandom(16)).decode()
s.sendall(("GET /ws?mods=0x05,0x06&hz=0 HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\n"
           "Connection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n"
           % key).encode())
buf = b""
while b"\r\n\r\n" not in buf:
    c = s.recv(1)
    if not c: break
    buf += c
assert b"101" in buf.split(b"\r\n")[0], buf[:80]

def recvn(n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c: raise EOFError
        b += c
    return b

msgs = []
for _ in range(8):
    h = recvn(2); ln = h[1] & 0x7f
    if ln == 126: ln = struct.unpack("!H", recvn(2))[0]
    msgs.append(json.loads(recvn(ln)))
mods = {m.get("module") for m in msgs if m.get("type") == "sample"}
ok = len(msgs) >= 4 and mods == {5, 6}
print(("ok   " if ok else "FAIL ") + f"stream frames={len(msgs)} modules={sorted(mods)}")
sys.exit(0 if ok else 1)
PY
ws_rc=$?
[ $ws_rc -ne 0 ] && fail=$((fail+1))

echo "--------------------"
if [ $fail -eq 0 ]; then echo "ALL CHECKS PASSED"; else echo "$fail CHECK(S) FAILED"; fi
[ -s "$TMP/br.log" ] && { echo "--- bridge log ---"; tail -5 "$TMP/br.log"; }
exit $fail
