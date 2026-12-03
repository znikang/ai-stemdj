#!/usr/bin/env bash
# Installs the APK on the emulator, imports test.mp3 into Deck A via the
# debug-only intent hook, and waits for separation to finish or the app to die.
# Leaves logcat.txt / files.txt / screen.png behind for upload.
set -u
PKG=com.example.stemdj
OUT=emulator-out
mkdir -p "$OUT"

adb install -r -g app-debug.apk
adb push test.mp3 /data/local/tmp/test.mp3
adb shell chmod 644 /data/local/tmp/test.mp3
adb shell run-as $PKG mkdir -p files
adb shell run-as $PKG cp /data/local/tmp/test.mp3 files/test.mp3
adb logcat -c

adb shell am start -W -n $PKG/.MainActivity --es debug_import test.mp3 --es debug_engine "${ENGINE:-ONNX}"
sleep 5

result=TIMEOUT
for i in $(seq 1 100); do
  sleep 10
  if adb logcat -d | grep -E "FATAL EXCEPTION|Fatal signal|>>> $PKG <<<|Process $PKG .* has died" >/dev/null; then
    result=CRASHED; break
  fi
  if ! adb shell pidof $PKG >/dev/null; then
    result=PROCESS_GONE; break
  fi
  if adb logcat -d -s StemDJ | grep -qE "loadStems(Pcm)?: deck 0"; then
    result=OK; break
  fi
  echo "[$((i*10))s] $(adb logcat -d -s StemDJ | tail -1)"
done
sleep 3

echo "RESULT: $result"

# Isolated-process NPU probe plumbing (no NPU on the emulator: expect every
# config to report "NPU 沒啟用" and the app to stay alive).
if [ "$result" = OK ] && [ "${PROBE:-0}" = 1 ]; then
  adb shell am start -n $PKG/.MainActivity --ez debug_npu_test true
  probe=TIMEOUT
  for i in $(seq 1 90); do
    sleep 10
    if adb logcat -d -s StemDJ | grep -q "NPU test done"; then probe=DONE; break; fi
    adb shell pidof $PKG >/dev/null || { probe=APP_DIED; break; }
  done
  adb logcat -d -s StemDJ | grep -E "probeNpu|NPU test done"
  echo "PROBE: $probe"
  [ "$probe" = DONE ] || result=PROBE_$probe
fi
adb logcat -d > "$OUT/logcat.txt"
adb logcat -d -s StemDJ AndroidRuntime DEBUG libc > "$OUT/logcat-app.txt"
adb shell run-as $PKG ls -laR files > "$OUT/files.txt" 2>&1
adb exec-out screencap -p > "$OUT/screen.png"
echo "----- app log -----"
cat "$OUT/logcat-app.txt" | tail -120
[ "$result" = OK ]
