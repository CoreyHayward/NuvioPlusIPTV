#!/usr/bin/env bash
# Verified configuration: API36 x86_64 TV, 1536 MiB configured RAM,
# 384 MiB real large heap; preflight run 53227027174.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
out=$(realpath "${1:?output directory}")
mkdir -p "$out"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
mkdir -p "$ANDROID_AVD_HOME"
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
image="system-images;android-36;android-tv;x86_64"
"$sdk/sdkmanager" --install "platform-tools" "$image" --channel=0
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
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
"$ANDROID_HOME/emulator/emulator" -port 5554 -avd guide_perf -no-window -gpu swiftshader_indirect -no-snapshot -noaudio -no-boot-anim >"$out/emulator.log" 2>&1 &
emulator_pid=$!
trap 'adb emu kill || true; kill "$emulator_pid" 2>/dev/null || true' EXIT
timeout 150 adb wait-for-device
ready=false
for _ in $(seq 1 90); do
  if [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then ready=true; break; fi
  sleep 2
done
[[ "$ready" == true ]] || { echo "TV emulator did not boot"; exit 1; }
adb shell getprop > "$out/device-properties.txt"
adb shell cat /proc/meminfo > "$out/device-memory.txt"
echo "Guest heap: $(adb shell getprop dalvik.vm.heapsize)"
grep MemTotal "$out/device-memory.txt"
python3 - "$out/device-memory.txt" "${GUIDE_RAM_MIB:-1536}" <<'PY'
import sys
mem = int(next(line.split()[1] for line in open(sys.argv[1]) if line.startswith('MemTotal:'))) / 1024
configured = int(sys.argv[2])
assert configured in (1024, 1536) and configured - 150 <= mem <= configured, (configured, mem)
print(f"Verified guest RAM: {mem:.1f} MiB (configured {configured})")
PY
[[ "$(adb shell getprop dalvik.vm.heapsize | tr -d '\r')" == 384m ]] || { echo "Unexpected guest heap"; exit 1; }
bash "$root/ci/benchmarks/guide/release-run.sh" "$out"
