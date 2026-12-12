#!/bin/sh
# Exercises the Termux SDK against a mock daemon (no device needed).
set -u
PORT=47999
export OHL_PORT=$PORT
export OHL_TOKEN=testtoken123
TMP=$(mktemp -d)
cd "$(dirname "$0")/.." || exit 1
python3 tests/mock_daemon.py $PORT >"$TMP/mock.log" 2>&1 &
MPID=$!
sleep 1
fail=0
sh tests/check_no_ui_blocking.sh || fail=1
run() {
  name=$1; shift
  out=$("$@" 2>&1)
  case "$out" in
    *'"error":'*|*"error: "*|*"cannot"*|*"Traceback"*|*"DENIED"*)
      echo "FAIL $name"; echo "$out" | head -6; fail=1 ;;
    *) echo "ok   $name" ;;
  esac
}
run info        python3 termux_sdk/open_hw_lab.py info
run about       python3 termux_sdk/open_hw_lab.py about
run defaults    python3 termux_sdk/open_hw_lab.py defaults
run access      python3 termux_sdk/open_hw_lab.py access status
run access-mode python3 termux_sdk/open_hw_lab.py access mode ask
run update      python3 termux_sdk/open_hw_lab.py update check beta
run update-ch   python3 termux_sdk/open_hw_lab.py update channel stable
run manifest    python3 termux_sdk/open_hw_lab.py manifest "$TMP/manifest.json"
run logcsv      python3 termux_sdk/open_hw_lab.py logcsv 0x20 0.3 10 "$TMP/accel.csv"
run ping        python3 termux_sdk/open_hw_lab.py ping
run list        python3 termux_sdk/open_hw_lab.py list
run gpu-bench   python3 termux_sdk/open_hw_lab.py gpu 512 64
run shader      python3 termux_sdk/open_hw_lab.py shader 64 64 "void main(){gl_FragColor=vec4(vUv,0.0,1.0);}"
run shadersave  python3 termux_sdk/open_hw_lab.py shadersave 8 8 /tmp/o.png "void main(){gl_FragColor=vec4(1.0);}"
run audio-rms   python3 termux_sdk/open_hw_lab.py audio rms 200
run audio-fft   python3 termux_sdk/open_hw_lab.py audio fft 200
run models      python3 termux_sdk/open_hw_lab.py models
run infer       python3 termux_sdk/open_hw_lab.py infer add.tflite 1,2,3,4
run inferbench  python3 termux_sdk/open_hw_lab.py inferbench add.tflite 20
run delegate    python3 termux_sdk/open_hw_lab.py delegate nnapi
run gnss        python3 termux_sdk/open_hw_lab.py gnss
run nmea        python3 termux_sdk/open_hw_lab.py nmea 5
run nmeasave    python3 termux_sdk/open_hw_lab.py nmeasave
run gnss-raw    python3 termux_sdk/open_hw_lab.py gnss raw 2
run gnss-rawsave python3 termux_sdk/open_hw_lab.py gnss rawsave
run rate        python3 termux_sdk/open_hw_lab.py rate 0x20 50
run rate-max    python3 termux_sdk/open_hw_lab.py rate 0x20 max
run sensors-on  python3 termux_sdk/open_hw_lab.py sensors on
run sensors-max python3 termux_sdk/open_hw_lab.py sensors max
run sensors-off python3 termux_sdk/open_hw_lab.py sensors off
run cam-info    python3 termux_sdk/open_hw_lab.py cam info
run cam-luma    python3 termux_sdk/open_hw_lab.py cam luma 0 5
run ble-info    python3 termux_sdk/open_hw_lab.py ble info
run ble-scan    python3 termux_sdk/open_hw_lab.py ble scan 300
run wifi-scan   python3 termux_sdk/open_hw_lab.py wifi scan 300
run usb         python3 termux_sdk/open_hw_lab.py usb
run usb-perm    python3 termux_sdk/open_hw_lab.py usb permission 0
run usb-open    python3 termux_sdk/open_hw_lab.py usb open 0
run usb-read    python3 termux_sdk/open_hw_lab.py usb read 64 100
run usb-write   python3 termux_sdk/open_hw_lab.py usb write text hello
run usb-control python3 termux_sdk/open_hw_lab.py usb control 0x21 0x20 0 0 00
run usb-close   python3 termux_sdk/open_hw_lab.py usb close
run nfc         python3 termux_sdk/open_hw_lab.py nfc
run vibrate     python3 termux_sdk/open_hw_lab.py vibrate 100 200
run tts         python3 termux_sdk/open_hw_lab.py say hello lab
run stt-info    python3 termux_sdk/open_hw_lab.py stt
run stt-listen  python3 termux_sdk/open_hw_lab.py stt listen 1000 en-US
run display     python3 termux_sdk/open_hw_lab.py display
run display-modes python3 termux_sdk/open_hw_lab.py display modes
run display-hdr python3 termux_sdk/open_hw_lab.py display hdr
run touch       python3 termux_sdk/open_hw_lab.py touch
run touch-setup python3 termux_sdk/open_hw_lab.py touch setup
run touch-on    python3 termux_sdk/open_hw_lab.py touch on 5
run touch-events python3 termux_sdk/open_hw_lab.py touch events 5
run touch-wait  python3 termux_sdk/open_hw_lab.py touch wait 100 120
run touch-keys  python3 termux_sdk/open_hw_lab.py touch keys 5
run touch-off   python3 termux_sdk/open_hw_lab.py touch off
run hardware    python3 termux_sdk/open_hw_lab.py hardware
run shot        python3 termux_sdk/open_hw_lab.py shot
run record      python3 termux_sdk/open_hw_lab.py record 500
run outls       python3 termux_sdk/open_hw_lab.py outls
run pull        python3 termux_sdk/open_hw_lab.py pull /x/out/sample.wav "$TMP/pulled.wav"
run stream      python3 termux_sdk/open_hw_lab.py stream 0x20 50 3
HOME="$TMP" python3 termux_sdk/open_hw_lab.py experiment regression 1 10 >/dev/null 2>&1 \
  && ls "$TMP"/ohl-experiments/regression-*/hardware_manifest.json >/dev/null 2>&1 \
  && echo "ok   experiment-bundle" || { echo "FAIL experiment-bundle"; fail=1; }
cat > "$TMP/fast.ohlexp" <<'JSON'
{
  "$schema": "ohlexp/1",
  "name": "fast",
  "enable": ["0x20"],
  "steps": [
    {"type": "settle", "seconds": 0.1},
    {"type": "sample", "seconds": 0.4, "hz": 10, "file": "sensors.csv"},
    {"type": "stream", "module": "0x20", "hz": 20, "seconds": 0.2, "file": "accel.csv"},
    {"type": "command", "module": "0x01", "command": "info", "file": "cpu.json"}
  ]
}
JSON
HOME="$TMP" python3 termux_sdk/open_hw_lab.py new smoke "$TMP/smoke.ohlexp" >/dev/null 2>&1 \
  && [ -s "$TMP/smoke.ohlexp" ] && echo "ok   ohlexp-new" || { echo "FAIL ohlexp-new"; fail=1; }
HOME="$TMP" python3 termux_sdk/open_hw_lab.py scripts "$TMP" 2>/dev/null | grep -q "smoke.ohlexp" \
  && echo "ok   ohlexp-scripts" || { echo "FAIL ohlexp-scripts"; fail=1; }
HOME="$TMP" timeout 30 python3 termux_sdk/open_hw_lab.py run "$TMP/fast.ohlexp" >/dev/null 2>&1 \
  && ls "$TMP"/ohl-experiments/fast-*/summary.json >/dev/null 2>&1 \
  && echo "ok   ohlexp-run" || { echo "FAIL ohlexp-run"; fail=1; }
alarmout=$(python3 termux_sdk/open_hw_lab.py alarm 0x20 --above 1.5 --hz 20 --seconds 0.5 \
  --csv "$TMP/alarm.csv" 2>&1)
case "$alarmout" in
  *'"events": 1'*) echo "ok   alarm" ;;
  *) echo "FAIL alarm"; echo "$alarmout" | head -4; fail=1 ;;
esac
frames=$(python3 termux_sdk/open_hw_lab.py stream 0x20 50 3 2>/dev/null | grep -c '"tsNs"')
if [ "$frames" = "3" ]; then echo "ok   stream-frames ($frames)"; else echo "FAIL stream-frames ($frames)"; fail=1; fi
if [ -f "$TMP/pulled.wav" ]; then
  sz=$(wc -c <"$TMP/pulled.wav")
  if [ "$sz" = "68" ]; then echo "ok   pull-bytes ($sz)"; else echo "FAIL pull-bytes ($sz)"; fail=1; fi
else
  echo "FAIL pull-file missing"; fail=1
fi
kill $MPID 2>/dev/null
rm -rf "$TMP"
exit $fail
