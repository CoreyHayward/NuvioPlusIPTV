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
trap 'timeout 20 "$ANDROID_HOME/platform-tools/adb" logcat -d -t 4000 > "$out/device-final-log.txt" || true' EXIT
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
  (test -f "$app" && test -f "$testapk") || return 1
  git -C "$checkout" rev-parse HEAD > "$out/$label/source-commit.txt"
  sha256sum "$checkout/app/src/androidTest/java/com/nuvio/tv/livetv/perf/LargeGuidePerformanceTest.kt" | cut -d' ' -f1 > "$out/$label/instrumentation-sha256.txt"
  adb install -r -t "$app" || return 1
  adb install -r -t "$testapk" || return 1
  runner=$(adb shell pm list instrumentation | tr -d '\r' | sed -n "s/^instrumentation:\([^ ]*\) (target=$pkg)$/\1/p")
  test -n "$runner" || return 1
  adb shell pm clear "$pkg" || return 1
  adb shell pm clear "${runner%%/*}" || return 1
  local indexed=true
  if [[ "$label" == candidate ]]; then
    timeout --kill-after=10s 300s "$ANDROID_HOME/platform-tools/adb" shell am instrument -w -r -e class com.nuvio.tv.livetv.perf.DiskCataloguePerformanceTest#parityAndInvalidation "$runner" | tee "$out/$label/parity.log" || return 1
    grep -Eq '^OK \(1 test\)' "$out/$label/parity.log" || return 1
  fi
  run_test() {
    local method="$1" result="$2" status=0
    adb shell am force-stop "$pkg" || return 1
    timeout --kill-after=10s 1300s "$ANDROID_HOME/platform-tools/adb" shell am instrument -w -r -e class "$testclass#$method" \
      -e guidePerfBase http://10.0.2.2:8765 -e guidePerfChannels "$count" \
      -e guidePerfMapped "$mapped" -e guidePerfGroupSize "$group_size" \
      -e guidePerfRequireIndexed "$indexed" -e guidePerfCheckFallback true -e guidePerfLabel "$result" "$runner" | tee "$out/$label/$result.log" || status=$?
    # Preserve partial evidence even if the strict frame or sustained assertion fails.
    path="/sdcard/Android/data/$pkg/files/guide-perf-$result-partial.json"
    adb pull "$path" "$out/$label/$result-partial.json" 2>/dev/null || true
    adb pull "/sdcard/Android/data/$pkg/files/guide-perf-$result-gfxinfo.txt" "$out/$label/$result-gfxinfo.txt" 2>/dev/null || true
    adb logcat -d -t 2500 > "$out/$label/$result-device-log.txt" || true
    if [[ "$result" == cached-3 ]]; then adb pull "/sdcard/Android/data/$pkg/files/guide-perf-fallback.json" "$out/$label/fallback.json" || true; fi
    path="/sdcard/Android/data/$pkg/files/guide-perf-$result.json"
    adb pull "$path" "$out/$label/$result.json" || return 1
    python3 -m json.tool "$out/$label/$result.json" || return 1
    (( status == 0 )) && grep -Eq '^OK \(1 test\)' "$out/$label/$result.log"
  }
  run_test seedFixture seed || return 1
  for i in 1 2 3; do
    run_test cachedGuideNavigation "cached-$i" || return 1
  done
  adb logcat -d -t 2500 > "$out/$label/device-log.txt"
}
# Candidate first, then baseline on the identical booted emulator and fixture; record candidate before a possible baseline LMK.
status=0
run_one "$root" candidate || status=1
if [[ -n "${GUIDE_BASE_WORKTREE:-}" ]]; then
  adb shell getprop sys.boot_completed >/dev/null || exit 1
  run_one "$GUIDE_BASE_WORKTREE" baseline || status=1
fi
exit "$status"
