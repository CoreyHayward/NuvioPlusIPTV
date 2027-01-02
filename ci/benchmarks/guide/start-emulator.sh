#!/usr/bin/env bash
# Separate older Android TV API25 x86 image, same 1024 MiB and 384 MiB heap assertions.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
out=$(realpath "${1:?output directory}")
mkdir -p "$out"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
mkdir -p "$ANDROID_AVD_HOME"
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
image="system-images;android-25;android-tv;x86"
"$sdk/sdkmanager" --install "platform-tools" "emulator" "$image" --channel=0
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
timeout -k 3s 20s adb start-server
echo no | "$sdk/avdmanager" create avd --force -n guide_perf --package "$image" --device tv_1080p
# vm.heapSize (not hw.heapSize) is the emulator's integer-MiB property.
python3 - <<'PY'
import os
from pathlib import Path
p=Path(os.environ['ANDROID_AVD_HOME'])/'guide_perf.avd'/'config.ini'
values={'hw.cpu.ncore':'2','hw.ramSize':os.environ.get('GUIDE_RAM_MIB', '1536'),'vm.heapSize':'384','disk.dataPartition.size':'4096M'}
lines=[line for line in p.read_text().splitlines() if line.split('=',1)[0] not in values]
p.write_text('\n'.join(lines+[f'{k}={v}' for k,v in values.items()])+'\n')
PY
cp "$ANDROID_AVD_HOME/guide_perf.avd/config.ini" "$out/avd-config.txt"
"$ANDROID_HOME/emulator/emulator" -port 5554 -avd guide_perf -no-window -gpu swiftshader -no-snapshot -noaudio -no-boot-anim >"$out/emulator.log" 2>&1 &
emulator_pid=$!
# A boot_completed flag is not enough: the device can briefly drop off ADB
# during the launcher/package startup. Require consecutive usable shell reads
# before running any assertion or installing an APK. Bound diagnostics as well.
export ANDROID_SERIAL=emulator-5554
# Even with boot_completed, old TV guests can stop responding during startup.
# Bound every preflight shell/diagnostic; fail rather than hang for the job timeout.
adb() { timeout -k 3s 30s "$ANDROID_HOME/platform-tools/adb" "$@"; }
cleanup() {
  status=$?
  trap - EXIT
  if (( status != 0 )); then
    printf 'Exit %s; emulator PID %s\n' "$status" "$emulator_pid" >> "$out/emulator-diagnostics.txt"
    ps -o pid,stat,rss,etime,cmd -p "$emulator_pid" >> "$out/emulator-diagnostics.txt" 2>&1 || true
    timeout -k 5s 15s adb devices -l >> "$out/emulator-diagnostics.txt" 2>&1 || true
    timeout -k 5s 15s adb logcat -d -t 3000 > "$out/device-final-log.txt" 2>&1 || true
  fi
  timeout -k 5s 15s adb emu kill || true
  kill "$emulator_pid" 2>/dev/null || true
  exit "$status"
}
trap cleanup EXIT
ready=false
stable=0
for attempt in $(seq 1 100); do
  if ! kill -0 "$emulator_pid" 2>/dev/null; then
    echo "Emulator exited before becoming stable"; exit 1
  fi
  if [[ "$(timeout -k 2s 8s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" == 1 ]] &&
     timeout -k 2s 10s adb shell getprop > "$out/device-properties.tmp" 2>>"$out/adb-readiness.log" &&
     timeout -k 2s 10s adb shell cat /proc/meminfo > "$out/device-memory.tmp" 2>>"$out/adb-readiness.log" &&
     grep -q '^MemTotal:' "$out/device-memory.tmp"; then
    stable=$((stable+1))
    echo "Readiness attempt $attempt: $stable consecutive reads" >> "$out/adb-readiness.log"
    if (( stable >= 3 )); then
      mv "$out/device-properties.tmp" "$out/device-properties.txt"
      mv "$out/device-memory.tmp" "$out/device-memory.txt"
      ready=true
      break
    fi
  else
    stable=0
    echo "Readiness attempt $attempt: transient ADB unavailability" >> "$out/adb-readiness.log"
  fi
  sleep 3
done
[[ "$ready" == true ]] || { echo "TV emulator did not remain stable"; exit 1; }
[[ "$(timeout -k 2s 10s adb shell getprop ro.build.version.sdk | tr -d '\r')" == 25 ]] || { echo "Expected API25"; exit 1; }
echo "Guest heap: $(timeout -k 2s 10s adb shell getprop dalvik.vm.heapsize)"
grep MemTotal "$out/device-memory.txt"
python3 - "$out/device-memory.txt" "${GUIDE_RAM_MIB:-1536}" <<'PY'
import sys
mem = int(next(line.split()[1] for line in open(sys.argv[1]) if line.startswith('MemTotal:'))) / 1024
configured = int(sys.argv[2])
assert configured in (1024, 1536) and configured - 150 <= mem <= configured, (configured, mem)
print(f"Verified guest RAM: {mem:.1f} MiB (configured {configured})")
PY
[[ "$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')" == 384m ]] || { echo "Unexpected guest heap"; exit 1; }
# The default Google TV image repeatedly ran out of swap before seeding 60k
# fixtures at 1GB. A disposable lean image without unrelated Google background
# services is closer to Fire OS in that respect, but is explicitly labeled and
# cannot be compared across images. Both arms have identical disabled packages.
if [[ "${GUIDE_LEAN_EMULATOR:-false}" == true ]]; then
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
  adc=(com.google.android.gms com.android.vending com.google.android.play.games com.google.android.apps.mediashell com.google.android.federatedcompute com.google.android.ondevicepersonalization.services com.google.android.syncadapters.calendar)
  adb shell pm list packages --user 0 | tr -d '\r' > "$out/packages-before.txt"
  for pkg in "${adc[@]}"; do
    if grep -Fxq "package:$pkg" "$out/packages-before.txt"; then
      adb shell pm disable-user --user 0 "$pkg" | tee -a "$out/disabled-background-packages.txt"
      adb shell am force-stop "$pkg"
    fi
  done
  adb shell pm list packages -d --user 0 | tr -d '\r' > "$out/packages-disabled.txt"
  for pkg in com.google.android.gms com.android.vending com.google.android.apps.mediashell; do
    if grep -Fxq "package:$pkg" "$out/packages-before.txt"; then
      grep -Fxq "package:$pkg" "$out/packages-disabled.txt"
    fi
  done
  sleep 15
  ready=false
  for attempt in 1 2 3; do
    if adb shell cat /proc/meminfo > "$out/lean-idle-memory.txt" && grep -q '^MemTotal:' "$out/lean-idle-memory.txt"; then
      ready=true
      break
    fi
    echo "Lean guest read failed attempt $attempt" >> "$out/adb-readiness.log"
    sleep 3
  done
  [[ "$ready" == true ]] || { echo "Lean guest stopped responding before fixture"; exit 1; }
  # Optional diagnostic, not a measurement; a stalled global dumpsys must not
  # stop the actual sample once the verified guest is responsive.
  adb shell dumpsys meminfo > "$out/lean-idle-process-memory.txt" || echo "Global meminfo diagnostic timed out" >> "$out/adb-readiness.log"
fi
bash "$root/ci/benchmarks/guide/run.sh" "$out"
