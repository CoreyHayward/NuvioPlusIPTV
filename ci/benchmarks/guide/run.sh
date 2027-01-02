#!/usr/bin/env bash
# Invoked only on the CI disposable emulator. Never clear a physical TV's app data.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
out="${1:?output directory}"
mkdir -p "$out"
out=$(realpath "$out")
fixture="${GUIDE_FIXTURE_DIR:?fixture directory}"
read -r count mapped group_size < <(python3 - "$fixture/manifest.json" <<'PY'
import json, sys
m=json.load(open(sys.argv[1]))
print(m['channels'],m['guideChannels'],m['groupSize'])
PY
)
adb() { timeout --kill-after=10s 300s "$ANDROID_HOME/platform-tools/adb" "$@"; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == "1" || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == "1" ]] || { echo "Refusing to run on a physical device"; exit 1; }
trap 'timeout -k 5s 20s "$ANDROID_HOME/platform-tools/adb" logcat -d -t 4000 > "$out/device-final-log.txt" || true' EXIT
[[ "$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')" == 384m ]] || { echo "Expected verified 384 MiB TV heap"; exit 1; }
adb shell wm size > "$out/display.txt"
adb shell getprop > "$out/device-properties.txt"
adb shell cat /proc/meminfo > "$out/device-memory.txt"
adb shell input keyevent 82
adb shell svc power stayon true
[[ "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" == x86 ]]
adb push "${GUIDE_PRESSURE_HELPER:?guest pressure executable}" /data/local/tmp/nuvio-guest-pressure
adb shell chmod 700 /data/local/tmp/nuvio-guest-pressure
# All allocations happen in this disposable verified emulator, never on the CI host.
pressure_target=/data/local/tmp/nuvio-guide-pressure-target
# Older UiAutomation.executeShellCommand uses Runtime.exec; shell redirects
# in the command string do not reliably run. Use a tiny actual shell script
# with a numeric argument and verified readback instead.
control=$(mktemp)
cat > "$control" <<'CONTROL'
#!/system/bin/sh
case "$1" in ''|*[!0-9]*) exit 2;; esac
[ "$1" -le 512 ] || exit 2
printf '%s\n' "$1" > /data/local/tmp/nuvio-guide-pressure-target || exit 3
cat /data/local/tmp/nuvio-guide-pressure-target
CONTROL
adb push "$control" /data/local/tmp/nuvio-guide-pressure-control.sh
rm -f "$control"
adb shell chmod 700 /data/local/tmp/nuvio-guide-pressure-control.sh
[[ "$(adb shell sh /data/local/tmp/nuvio-guide-pressure-control.sh 0 | tr -d '\r')" == 0 ]]

pkg=com.nuvio.livetv
testclass=com.nuvio.tv.livetv.perf.LargeGuidePerformanceTest
run_one() {
  local checkout="$1" label="$2"
  mkdir -p "$out/$label"
  local app testapk runner path
  app=$(find "$checkout/app/build/outputs/apk/full/debug" -type f -name '*.apk' | head -1)
  testapk=$(find "$checkout/app/build/outputs/apk/androidTest/full/debug" -type f -name '*.apk' | head -1)
  (test -f "$app" && test -f "$testapk") || return 1
  git -C "$checkout" rev-parse HEAD > "$out/$label/source-commit.txt"
  sha256sum "$checkout/app/src/androidTest/java/com/nuvio/tv/livetv/perf/LargeGuidePerformanceTest.kt" | cut -d' ' -f1 > "$out/$label/instrumentation-sha256.txt"
  adb install -r -t "$app" || return 1
  adb install -r -t "$testapk" || return 1
  runner=$(adb shell pm list instrumentation | tr -d '\r' | sed -n "s/^instrumentation:\([^ ]*\) (target=$pkg)$/\1/p")
  test -n "$runner" || return 1
  adb shell pm clear "$pkg" || return 1
  adb shell pm clear "${runner%%/*}" || return 1
  run_test() {
    local method="$1" result="$2" rc=0
    adb shell am force-stop "$pkg" || return 1
    timeout --kill-after=10s 1300s "$ANDROID_HOME/platform-tools/adb" shell am instrument -w -r -e class "$testclass#$method" \
      -e guidePerfBase http://10.0.2.2:8765 -e guidePerfChannels "$count" \
      -e guidePerfMapped "$mapped" -e guidePerfGroupSize "$group_size" \
      -e guidePerfLabel "$result" "$runner" | tee "$out/$label/$result.log" || rc=$?
    path="/sdcard/Android/data/$pkg/files/guide-perf-$result.json"
    # Preserve partial checkpoints even if Android killed the app.
    timeout -k 4s 25s "$ANDROID_HOME/platform-tools/adb" pull "$path" "$out/$label/$result.json" || true
    if [[ -f "$out/$label/$result.json" ]]; then python3 -m json.tool "$out/$label/$result.json"; fi
    if ((rc != 0)) || ! grep -Eq '^OK \(1 test\)' "$out/$label/$result.log"; then return 1; fi
    test -s "$out/$label/$result.json"
  }
  run_test seedFixture seed || return 1
  adb shell "printf '0\n' > $pressure_target" || return 1
  timeout -k 5s 310s "$ANDROID_HOME/platform-tools/adb" shell /data/local/tmp/nuvio-guest-pressure > "$out/$label/guest-pressure.log" 2>&1 &
  local helper_pid=$!
  local soak_rc=0
  run_test playbackGuideSoak soak || soak_rc=$?
  adb shell "printf '%s\n' -1 > $pressure_target" || true
  wait "$helper_pid" || true
  adb shell rm -f "$pressure_target" || true
  (( soak_rc == 0 )) || return 1
  python3 - "$out/$label/soak.json" <<'PYSOAK' || return 1
import sys,json
m=json.load(open(sys.argv[1]))
assert m["completedCycles"] == 3
assert m["samples"][-1]["stage"] == "stopped-recovered"
for stage in ["fullscreen-pressure","home-pressure"]:
    samples=[s for s in m["samples"] if s["stage"]==stage]
    assert len(samples)>=10, (stage,len(samples))
    assert any(s["systemAvailableKb"]<=s["systemThresholdKb"]+32*1024 for s in samples), stage
PYSOAK
  adb logcat -d -t 3000 > "$out/$label/device-log.txt" || true
}
status=0
run_one "$root" candidate || status=1
adb logcat -d -t 4000 > "$out/candidate-final-log.txt" || true
if [[ -n "${GUIDE_BASE_WORKTREE:-}" ]]; then
  timeout -k 2s 10s "$ANDROID_HOME/platform-tools/adb" shell getprop sys.boot_completed >/dev/null || exit 1
  run_one "$GUIDE_BASE_WORKTREE" baseline || status=1
  adb logcat -d -t 4000 > "$out/baseline-final-log.txt" || true
fi
exit "$status"
