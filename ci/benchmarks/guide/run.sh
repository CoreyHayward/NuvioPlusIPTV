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
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == "1" || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == "1" ]] || { echo "Refusing to run on a physical device"; exit 1; }
# Some TV AVD profiles silently raise the configured large heap to 512 MiB.
# Keep the app's actual low-memory tier assertion intact; when the image ignores
# the emulator heap override, set the guest VM properties on the disposable
# userdebug emulator and restart its zygote before installing the app.
trap 'adb logcat -d -t 4000 > "$out/device-final-log.txt" || true' EXIT
adb shell getprop > "$out/device-properties-before.txt"
heap=$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')
echo "Initial guest heap: $heap"
if [[ "$heap" != 256m ]]; then
  adb root
  adb wait-for-device
  [[ "$(adb shell id -u | tr -d '\r')" == 0 ]] || { echo "TV emulator does not permit guest heap configuration"; exit 1; }
  adb shell stop
  adb shell setprop dalvik.vm.heapgrowthlimit 192m
  adb shell setprop dalvik.vm.heapsize 256m
  adb shell start
  ready=false
  for _ in $(seq 1 90); do
    if adb shell pm path android 2>/dev/null | grep -q '^package:'; then ready=true; break; fi
    sleep 2
  done
  [[ "$ready" == true ]] || { echo "Framework did not recover after guest heap change"; exit 1; }
  adb unroot
  adb wait-for-device
fi
[[ "$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')" == 256m ]] || { echo "Guest did not accept the 256 MiB heap"; exit 1; }
adb shell dumpsys activity settings > "$out/activity-settings.txt"
adb shell wm size > "$out/display.txt"
adb shell getprop > "$out/device-properties.txt"
adb shell cat /proc/meminfo > "$out/device-memory.txt"
adb shell input keyevent 82
adb shell svc power stayon true
pkg=com.nuvio.livetv
testclass=com.nuvio.tv.livetv.perf.LargeGuidePerformanceTest
run_one() {
  local checkout="$1" label="$2"
  mkdir -p "$out/$label"
  local app testapk runner path
  app=$(find "$checkout/app/build/outputs/apk/full/debug" -type f -name '*.apk' | head -1)
  testapk=$(find "$checkout/app/build/outputs/apk/androidTest/full/debug" -type f -name '*.apk' | head -1)
  test -f "$app" && test -f "$testapk"
  git -C "$checkout" rev-parse HEAD > "$out/$label/source-commit.txt"
  adb install -r -t "$app"
  adb install -r -t "$testapk"
  runner=$(adb shell pm list instrumentation | tr -d '\r' | sed -n "s/^instrumentation:\([^ ]*\) (target=$pkg)$/\1/p")
  test -n "$runner"
  adb shell pm clear "$pkg"
  adb shell pm clear "${runner%%/*}"
  run_test() {
    local method="$1" result="$2"
    adb shell am force-stop "$pkg"
    adb shell am instrument -w -r -e class "$testclass#$method" \
      -e guidePerfBase http://10.0.2.2:8765 -e guidePerfChannels "$count" \
      -e guidePerfMapped "$mapped" -e guidePerfGroupSize "$group_size" \
      -e guidePerfLabel "$result" "$runner" | tee "$out/$label/$result.log"
    grep -Eq '^OK \(1 test\)' "$out/$label/$result.log"
    path="/sdcard/Android/data/$pkg/files/guide-perf-$result.json"
    adb pull "$path" "$out/$label/$result.json"
    python3 -m json.tool "$out/$label/$result.json" >/dev/null
  }
  run_test seedFixture seed
  for i in 1 2 3; do
    run_test cachedGuideNavigation "cached-$i"
  done
  # Separate traced pass: never include its timings in the three measured iterations.
  if adb shell command -v perfetto >/dev/null 2>&1; then
    trace="/data/misc/perfetto-traces/guide-perf-$label.perfetto-trace"
    adb shell perfetto --txt -c - -o "$trace" < "$root/ci/benchmarks/guide/trace.pbtxt" > "$out/$label/perfetto.log" 2>&1 &
    trace_job=$!
    sleep 2
    run_test cachedGuideNavigation trace
    if wait "$trace_job" && adb pull "$trace" "$out/$label/guide.perfetto-trace"; then
      echo "Trace captured (separate run)." >> "$out/$label/perfetto.log"
    else
      echo "Trace unavailable; timed benchmark results remain valid." >> "$out/$label/perfetto.log"
    fi
  fi
  adb logcat -d -t 2500 > "$out/$label/device-log.txt"
}
# Baseline first, then candidate on the identical booted emulator and fixture.
if [[ -n "${GUIDE_BASE_WORKTREE:-}" ]]; then run_one "$GUIDE_BASE_WORKTREE" baseline; fi
run_one "$root" candidate
