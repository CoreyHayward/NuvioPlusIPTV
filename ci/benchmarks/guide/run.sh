#!/usr/bin/env bash
# Disposable fixture guest only. Same app build and saved lineup for both storage paths.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
out=$(realpath "${1:?output}")
fixture="${GUIDE_FIXTURE_DIR:?fixture directory}"
read -r count mapped group_size < <(python3 - "$fixture/manifest.json" <<'PY'
import json,sys
m=json.load(open(sys.argv[1]));print(m['channels'],m['guideChannels'],m['groupSize'])
PY
)
adb() { timeout --kill-after=10s 300s "$ANDROID_HOME/platform-tools/adb" "$@"; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
trap 'timeout 20 "$ANDROID_HOME/platform-tools/adb" logcat -d -t 4000 > "$out/device-final-log.txt" || true' EXIT
pkg=com.nuvio.livetv
app=$(find "$root/app/build/outputs/apk/full/debug" -type f -name '*.apk' | head -1)
testapk=$(find "$root/app/build/outputs/apk/androidTest/full/debug" -type f -name '*.apk' | head -1)
test -f "$app" && test -f "$testapk"
git -C "$root" rev-parse HEAD > "$out/source-commit.txt"
sha256sum "$app" "$testapk" > "$out/apk-sha256.txt"
adb install -r -t "$app"
adb install -r -t "$testapk"
runner=$(adb shell pm list instrumentation | tr -d '\r' | sed -n "s/^instrumentation:\([^ ]*\) (target=$pkg)$/\1/p")
test -n "$runner"
adb shell pm clear "$pkg"
adb shell pm clear "${runner%%/*}"
adb shell input keyevent 82
adb shell svc power stayon true
run_test() {
  local class="$1" method="$2" label="$3" result="${4:-yes}"
  adb shell am force-stop "$pkg"
  timeout --kill-after=10s 1300s "$ANDROID_HOME/platform-tools/adb" shell am instrument -w -r -e class "com.nuvio.tv.livetv.perf.$class#$method" \
    -e guidePerfBase http://10.0.2.2:8765 -e guidePerfChannels "$count" -e guidePerfMapped "$mapped" \
    -e guidePerfGroupSize "$group_size" -e guidePerfLabel "$label" "$runner" | tee "$out/$label.log"
  grep -Eq '^OK \(1 test\)' "$out/$label.log"
  if [[ "$result" == yes ]]; then
    adb pull "/sdcard/Android/data/$pkg/files/guide-perf-$label.json" "$out/$label.json"
    python3 -m json.tool "$out/$label.json"
  fi
}
run_test DiskCataloguePerformanceTest parityAndInvalidation parity no
run_test LargeGuidePerformanceTest seedFixture seed
# Ensure the exact real cache remains byte-identical throughout. No private cache file uploaded.
adb exec-out run-as "$pkg" sha256sum files/livetv/channels_cache3.bin > "$out/seed-cache-sha256.txt"
run_test DiskCataloguePerformanceTest buildIndex build-index
for i in 1 2 3; do
  # Alternate ordering to reduce systematic warm-cache bias.
  if (( i % 2 == 1 )); then
    run_test DiskCataloguePerformanceTest baselineQueries "baseline-$i"
    run_test DiskCataloguePerformanceTest indexedQueries "indexed-$i"
  else
    run_test DiskCataloguePerformanceTest indexedQueries "indexed-$i"
    run_test DiskCataloguePerformanceTest baselineQueries "baseline-$i"
  fi
done
adb exec-out run-as "$pkg" sha256sum files/livetv/channels_cache3.bin > "$out/final-cache-sha256.txt"
cmp "$out/seed-cache-sha256.txt" "$out/final-cache-sha256.txt"
