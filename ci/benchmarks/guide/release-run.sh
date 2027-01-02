#!/usr/bin/env bash
# Disposable emulator only. Seed with the original production repository in the
# debug test, then measure the minified nondebuggable APK without instrumentation.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
out=$(realpath "${1:?output directory}")
base="${GUIDE_BASE_WORKTREE:?exact baseline checkout}"
pkg=com.nuvio.livetv
# No ADB operation may hang forever on a disconnected guest, including cleanup.
adb() { timeout --kill-after=8s 120s "$ANDROID_HOME/platform-tools/adb" "$@"; }
long_adb() { timeout --kill-after=10s "$1" "$ANDROID_HOME/platform-tools/adb" "${@:2}"; }
second_pid=""
cleanup_release() {
  status=$?
  trap - EXIT
  timeout -k 5s 15s "$ANDROID_HOME/platform-tools/adb" logcat -d -t 4000 > "$out/device-final-log.txt" 2>&1 || true
  if (( status != 0 )); then
    echo "Release probe exit $status" >> "$out/release-failure.txt"
    timeout -k 5s 15s "$ANDROID_HOME/platform-tools/adb" devices -l >> "$out/release-failure.txt" 2>&1 || true
    for p in "${GUIDE_EMULATOR_PID:-}" "$second_pid"; do
      if [[ -n "$p" ]]; then ps -o pid,stat,rss,etime,cmd -p "$p" >> "$out/release-failure.txt" 2>&1 || true; fi
    done
  fi
  if [[ -n "$second_pid" ]]; then
    timeout -k 5s 15s "$ANDROID_HOME/platform-tools/adb" emu kill || true
    kill "$second_pid" 2>/dev/null || true
  fi
  exit "$status"
}
trap cleanup_release EXIT
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
read -r count mapped group_size < <(python3 - "${GUIDE_FIXTURE_DIR:?}/manifest.json" <<'PY'
import json,sys
m=json.load(open(sys.argv[1]));print(m["channels"],m["guideChannels"],m["groupSize"])
PY
)
debug=$(find "$base/app/build/outputs/apk/full/debug" -type f -name '*.apk' | head -1)
testapk=$(find "$base/app/build/outputs/apk/androidTest/full/debug" -type f -name '*.apk' | head -1)
test -f "$debug" && test -f "$testapk"
adb install -r -t "$debug"
adb install -r -t "$testapk"
runner=$(adb shell pm list instrumentation | tr -d '\r' | sed -n "s/^instrumentation:\([^ ]*\) (target=$pkg)$/\1/p")
test -n "$runner"
adb shell pm clear "$pkg"
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS || true
long_adb 1300s shell am instrument -w -r -e class com.nuvio.tv.livetv.perf.LargeGuidePerformanceTest#seedFixture \
  -e guidePerfBase http://10.0.2.2:8765 -e guidePerfChannels "$count" \
  -e guidePerfMapped "$mapped" -e guidePerfGroupSize "$group_size" -e guidePerfLabel seed "$runner" | tee "$out/seed.log"
grep -Eq '^OK \(1 test\)' "$out/seed.log"
adb pull "/sdcard/Android/data/$pkg/files/guide-perf-seed.json" "$out/seed.json"
python3 - "$out/seed.json" "$count" "$mapped" <<'PY'
import json,sys
m=json.load(open(sys.argv[1]))
assert m["channels"]==int(sys.argv[2]) and m["matched"]==int(sys.argv[3])
PY
adb shell am force-stop "$pkg"
archive="$RUNNER_TEMP/synthetic-guide-seed.tar"
# App private files contain the synthetic data only. Keep the archive on this
# runner (not in uploaded artifacts). Restore exactly the same bytes for each arm.
dirs=(files shared_prefs)
if adb shell run-as "$pkg" ls -d databases >/dev/null 2>&1; then dirs+=(databases); fi
adb exec-out run-as "$pkg" tar -cf - "${dirs[@]}" > "$archive"
test -s "$archive"
tar -tf "$archive" > "$RUNNER_TEMP/seed-file-list.txt"
sha256sum "$archive" | cut -d' ' -f1 > "$out/seed-sha256.txt"
# A real Fire TV app is not attached to the test instrumentation. Remove test APK.
adb uninstall "${runner%%/*}"
restore_install() {
  local checkout="$1" label="$2" tier="$3"
  local apk aapt
  echo "Starting release probe for $tier/$label"
  apk=$(find "$checkout/app/build/outputs/apk/full/release" -type f -name '*.apk' | head -1)
  test -f "$apk"
  mkdir -p "$tier/$label"
  git -C "$checkout" rev-parse HEAD > "$tier/$label/source-commit.txt"
  sha256sum "$apk" | cut -d' ' -f1 > "$tier/$label/apk-sha256.txt"
  aapt=$(find "$ANDROID_HOME/build-tools" -name aapt -type f | sort -V | tail -1)
  "$aapt" dump badging "$apk" > "$tier/$label/badging.txt"
  grep -q "package: name='$pkg'" "$tier/$label/badging.txt"
  if grep -q 'application-debuggable' "$tier/$label/badging.txt"; then echo "Refusing debuggable APK"; exit 1; fi
  adb install -r -t "$debug"
  adb shell pm clear "$pkg"
  adb shell -T run-as "$pkg" tar -xf - < "$archive"
  adb install -r -t "$apk"
  adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS || true
  # One identical warm profile-installation launch per arm, before cached timing.
  adb shell am start -W -n "$pkg/com.nuvio.tv.MainActivity" > "$tier/$label/profile-warm-launch.txt"
  sleep 20
  echo "Warm launch finished for $tier/$label"
  adb shell am force-stop "$pkg"
  long_adb 300s shell cmd package compile -m speed-profile -f "$pkg" | tee "$tier/$label/compile.txt"
  adb shell dumpsys package dexopt > "$tier/$label/dexopt.txt"
  python3 "$root/ci/benchmarks/guide/release-probe.py" "$tier/$label"
}
run_pair() {
  local tier="$out/$1"
  mkdir -p "$tier"
  adb shell cat /proc/meminfo > "$tier/guest-memory.txt"
  adb shell getprop > "$tier/guest-properties.txt"
  restore_install "$root" candidate "$tier"
  restore_install "$base" baseline "$tier"
  python3 "$root/ci/benchmarks/guide/release-probe.py" "$tier" --summary
}
adb shell input keyevent 82
adb shell svc power stayon true
# Fixture has already been imported. Disable network radios for both arms; all
# inputs are the saved synthetic data, no provider connection or account.
adb shell svc wifi disable || true
adb shell svc data disable || true
run_pair 1536
# Reboot the SAME disposable AVD at ~1GB to measure cached startup without
# requiring initial debug instrumentation to seed in a 1GB guest.
adb emu kill
stopped=false
for i in $(seq 1 60); do
  if ! kill -0 "${GUIDE_EMULATOR_PID:?initial emulator PID}" 2>/dev/null; then stopped=true; break; fi
  sleep 1
done
[[ "$stopped" == true ]] || { echo "Initial emulator did not stop"; exit 1; }
sleep 3
sed -i 's/^hw.ramSize=.*/hw.ramSize=1024/' "$ANDROID_AVD_HOME/guide_perf.avd/config.ini"
cp "$ANDROID_AVD_HOME/guide_perf.avd/config.ini" "$out/avd-config-1024.txt"
"$ANDROID_HOME/emulator/emulator" -port 5554 -avd guide_perf -no-window -gpu swiftshader -feature -Vulkan -no-snapshot -noaudio -no-boot-anim > "$out/emulator-1024.log" 2>&1 &
second_pid=$!
ready=false
stable=0
for attempt in $(seq 1 100); do
  kill -0 "$second_pid" 2>/dev/null || { echo "Second emulator exited"; exit 1; }
  if [[ "$(timeout -k 2s 8s "$ANDROID_HOME/platform-tools/adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" == 1 ]] &&
     timeout -k 2s 10s "$ANDROID_HOME/platform-tools/adb" shell cat /proc/meminfo > "$out/actual-1024-memory.tmp" 2>>"$out/adb-readiness-1024.log" &&
     grep -q '^MemTotal:' "$out/actual-1024-memory.tmp"; then
    stable=$((stable+1))
    echo "Readiness $attempt: $stable consecutive reads" >> "$out/adb-readiness-1024.log"
    if (( stable >= 3 )); then
      mv "$out/actual-1024-memory.tmp" "$out/actual-1024-memory.txt"
      ready=true
      break
    fi
  else
    stable=0
    echo "Readiness $attempt: transient ADB unavailability" >> "$out/adb-readiness-1024.log"
  fi
  sleep 3
done
[[ "$ready" == true ]] || { echo "Second emulator did not remain stable"; exit 1; }
python3 - "$out/actual-1024-memory.txt" <<'PY'
import sys
m=int(next(x.split()[1] for x in open(sys.argv[1]) if x.startswith("MemTotal:")))/1024
assert 874<=m<=1024,m
print("Guest RAM",m,"MiB")
PY
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 31 ]]
[[ "$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')" == 384m ]]
# Remove the repeatedly restarting Google-specific background packages in
# the same controlled 1GB guest for both arms (not a stock Fire OS claim).
adb shell pm list packages --user 0 | tr -d '\r' > "$out/1024-packages-before.txt"
for p in com.google.android.gms com.android.vending com.google.android.play.games com.google.android.apps.mediashell com.google.android.federatedcompute com.google.android.ondevicepersonalization.services com.google.android.syncadapters.calendar; do
  if grep -Fxq "package:$p" "$out/1024-packages-before.txt"; then
    adb shell pm disable-user --user 0 "$p" | tee -a "$out/1024-disabled.txt"
    adb shell am force-stop "$p"
  fi
done
adb shell pm list packages -d --user 0 | tr -d '\r' > "$out/1024-packages-disabled.txt"
for p in com.google.android.gms com.android.vending com.google.android.apps.mediashell; do
  if grep -Fxq "package:$p" "$out/1024-packages-before.txt"; then grep -Fxq "package:$p" "$out/1024-packages-disabled.txt"; fi
done
adb shell svc wifi disable || true
adb shell svc data disable || true
adb shell input keyevent 82
adb shell svc power stayon true
sleep 15
run_pair 1024-lean
