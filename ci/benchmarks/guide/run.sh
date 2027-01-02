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
  sha256sum "$checkout/app/src/androidTest/java/com/nuvio/tv/livetv/perf/LargeGuidePerformanceTest.kt" | cut -d' ' -f1 > "$out/$label/instrumentation-sha256.txt"
  adb install -r -t "$app"
  adb install -r -t "$testapk"
  runner=$(adb shell pm list instrumentation | tr -d '\r' | sed -n "s/^instrumentation:\([^ ]*\) (target=$pkg)$/\1/p")
  test -n "$runner"
  adb shell pm clear "$pkg"
  adb shell pm clear "${runner%%/*}"
  run_test() {
    local method="$1" result="$2" test_rc=0
    adb shell am force-stop "$pkg"
    timeout --kill-after=10s 1300s "$ANDROID_HOME/platform-tools/adb" shell am instrument -w -r -e class "$testclass#$method" \
      -e guidePerfBase http://10.0.2.2:8765 -e guidePerfChannels "$count" \
      -e guidePerfMapped "$mapped" -e guidePerfGroupSize "$group_size" \
      -e guidePerfLabel "$result" "$runner" | tee "$out/$label/$result.log" || test_rc=$?
    if [[ "$method" == wholeAppNavigation ]]; then
      adb pull "/sdcard/Android/data/$pkg/files/guide-perf-$result-tree.txt" "$out/$label/$result-tree.txt" || true
      for phase in home-horizontal home-rapid home-vertical settings-rail settings-rapid guide-rapid; do
        adb pull "/sdcard/Android/data/$pkg/files/guide-perf-$result-$phase-gfxinfo.txt" "$out/$label/$result-$phase-gfxinfo.txt" || true
      done
    fi
    path="/sdcard/Android/data/$pkg/files/guide-perf-$result.json"
    adb pull "$path" "$out/$label/$result.json" || true
    [[ "$test_rc" == 0 ]]
    grep -Eq '^OK \(1 test\)' "$out/$label/$result.log"
    test -s "$out/$label/$result.json"
    python3 -m json.tool "$out/$label/$result.json"
    if [[ "$method" == wholeAppNavigation ]]; then
      python3 -c 'import json,sys; assert json.load(open(sys.argv[1]))["complete"]' "$out/$label/$result.json"
    fi
    if [[ "$method" == cachedGuideNavigation ]]; then
      adb pull "/sdcard/Android/data/$pkg/files/guide-perf-$result-gfxinfo.txt" "$out/$label/$result-gfxinfo.txt" || true
    fi
  }
  run_test seedFixture seed
  for i in 1 2 3; do
    run_test wholeAppNavigation "app-$i"
  done
  # Separate traced pass: never include its timings in the three measured iterations.
  if [[ "${GUIDE_CAPTURE_TRACE:-false}" == true ]] && adb shell command -v perfetto >/dev/null 2>&1; then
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
# Candidate first so a possible baseline LMK cannot block candidate measurements.
run_one "$root" candidate
if [[ -n "${GUIDE_BASE_WORKTREE:-}" ]]; then run_one "$GUIDE_BASE_WORKTREE" baseline; fi
