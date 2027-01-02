#!/usr/bin/env bash
# API31 x86 TV, 1536 MiB configured RAM and 384 MiB heap.
# API36 host emulator repeatedly segfaulted after release warm launch.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
out=$(realpath "${1:?output directory}")
mkdir -p "$out"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
mkdir -p "$ANDROID_AVD_HOME"
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
image="system-images;android-31;android-tv;x86"
"$sdk/sdkmanager" --install "platform-tools" "$image" --channel=0
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
adb start-server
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
"$ANDROID_HOME/emulator/emulator" -port 5554 -avd guide_perf -no-window -gpu swiftshader -feature -Vulkan -no-snapshot -noaudio -no-boot-anim >"$out/emulator.log" 2>&1 &
emulator_pid=$!
# A boot_completed flag is not enough: the device can briefly drop off ADB
# during the launcher/package startup. Require consecutive usable shell reads
# before running any assertion or installing an APK. Bound diagnostics as well.
export ANDROID_SERIAL=emulator-5554
# Periodic host-side state distinguishes a host OOM from a guest/app crash.
(while kill -0 "$emulator_pid" 2>/dev/null; do date -u +%FT%TZ; free -m; ps -o pid,stat,rss,etime,cmd -p "$emulator_pid"; sleep 20; done) > "$out/host-memory.txt" 2>&1 &
host_sampler=$!
cleanup() {
  status=$?
  trap - EXIT
  kill "$host_sampler" 2>/dev/null || true
  if (( status != 0 )); then
    printf 'Exit %s; emulator PID %s\n' "$status" "$emulator_pid" >> "$out/emulator-diagnostics.txt"
    ps -o pid,stat,rss,etime,cmd -p "$emulator_pid" >> "$out/emulator-diagnostics.txt" 2>&1 || true
    free -m >> "$out/emulator-diagnostics.txt" 2>&1 || true
    timeout -k 2s 8s sudo dmesg | grep -Ei 'oom-kill|out of memory|killed process|segfault' | tail -40 >> "$out/emulator-diagnostics.txt" || true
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
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 31 ]] || { echo "Unexpected guest API"; exit 1; }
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
export GUIDE_EMULATOR_PID="$emulator_pid"
bash "$root/ci/benchmarks/guide/release-run.sh" "$out"
