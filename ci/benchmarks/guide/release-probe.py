#!/usr/bin/env python3
"""External accessibility/renderer probe of the nondebuggable app; no in-app test clock."""
import argparse
import json
import re
import statistics
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "com.nuvio.livetv"
ACTIVITY = PKG + "/com.nuvio.tv.MainActivity"
CHANNEL = re.compile(r"Perf Channel (\d{6})")
PROGRAM = "Perf Programme 000001"

def adb(*args, timeout=60):
    p = subprocess.run(["adb", *args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout, check=True)
    return p.stdout.decode("utf-8", errors="replace")

def snapshot(path):
    adb("shell", "rm", "-f", "/sdcard/guide-release-window.xml")
    adb("shell", "uiautomator", "dump", "/sdcard/guide-release-window.xml", timeout=25)
    data = adb("exec-out", "cat", "/sdcard/guide-release-window.xml")
    path.write_text(data)
    root = ET.fromstring(data)
    def labels(node):
        return " ".join(v for n in node.iter("node") for v in (n.get("text", ""), n.get("content-desc", "")))
    visible = labels(root)
    def bounds(n):
        a=[int(x) for x in re.findall(r"-?\d+", n.get("bounds",""))]
        return a if len(a)==4 else None
    focused = []
    for n in root.iter("node"):
        if n.get("focused") != "true":
            continue
        numbers=set(CHANNEL.findall(labels(n)))
        if len(numbers)==1:
            focused.extend(int(x) for x in numbers)
        elif not numbers:
            # Compose can place the text on a sibling of the focused button.
            b=bounds(n)
            nearby=set()
            if b:
                for child in root.iter("node"):
                    child_numbers=CHANNEL.findall(child.get("text","")+" "+child.get("content-desc",""))
                    cb=bounds(child)
                    if cb and child_numbers and b[0] <= (cb[0]+cb[2])/2 <= b[2] and b[1] <= (cb[1]+cb[3])/2 <= b[3]:
                        nearby.update(child_numbers)
            if len(nearby)==1:
                focused.extend(int(x) for x in nearby)
    return visible, focused

def wait_ui(path, predicate, timeout=120):
    end = time.monotonic() + timeout
    last = ""
    while time.monotonic() < end:
        try:
            visible, focused = snapshot(path)
            if predicate(visible, focused):
                return visible, focused
        except (subprocess.SubprocessError, ET.ParseError) as e:
            last = str(e)
        time.sleep(.2)
    raise RuntimeError(f"UI assertion failed ({last}); see {path.name}")

def launch():
    adb("shell", "am", "force-stop", PKG)
    start = time.monotonic()
    result = adb("shell", "am", "start", "-W", "-n", ACTIVITY, timeout=90)
    if "Status: ok" not in result:
        raise RuntimeError(result)
    return start, result

def pss(raw):
    m = re.search(r"TOTAL PSS:\s*(\d+)", raw)
    if not m:
        m = re.search(r"(?m)^\s*TOTAL\s+(\d+)", raw)
    if not m:
        raise RuntimeError("No TOTAL PSS in meminfo")
    return int(m.group(1))

def frames(raw):
    hdr = []
    durations = []
    for line in raw.splitlines():
        a = line.strip().split(",")
        if a[0] == "Flags":
            hdr = a
            continue
        if "---PROFILEDATA---" in line:
            hdr = []
            continue
        if hdr and a[0] == "0" and len(a) >= len(hdr)-1:
            try:
                n = int(a[hdr.index("FrameCompleted")])-int(a[hdr.index("IntendedVsync")])
                if 0 < n < 10_000_000_000:
                    durations.append(n/1e6)
            except (ValueError, IndexError):
                pass
    durations.sort()
    def pct(frac):
        import math
        return durations[math.ceil(len(durations)*frac)-1] if len(durations) >= 10 else None
    jank = re.search(r"Janky frames: (\d+) \(([\d.]+)%\)",raw)
    return dict(frames=len(durations),p50Ms=pct(.50),p95Ms=pct(.95),p99Ms=pct(.99),
                jankPct=float(jank[2]) if jank else None)

def journey(out, i):
    prefix = out / f"cached-{i}"
    t, am = launch()
    prefix.with_suffix(".am-start.txt").write_text(am)
    first_channel = None
    deadline = time.monotonic() + 150
    while True:
        visible, focus = wait_ui(prefix.with_suffix(".xml"), lambda v, f: "Perf Channel 000001" in v, timeout=max(1, deadline-time.monotonic()))
        if first_channel is None:
            first_channel = (time.monotonic()-t)*1000
        if PROGRAM in visible and 1 in focus:
            break
        if time.monotonic() >= deadline:
            raise RuntimeError("Expected current programme and focus on first channel")
        time.sleep(.15)
    usable = (time.monotonic()-t)*1000
    adb("shell", "dumpsys", "gfxinfo", PKG, "reset")
    scroll_start = time.monotonic()
    adb("shell", "for i in $(seq 1 30); do input keyevent 20; sleep 0.075; done", timeout=90)
    elapsed = (time.monotonic()-scroll_start)*1000
    time.sleep(.3)
    g = adb("shell", "dumpsys", "gfxinfo", PKG, "framestats")
    visible, focus = wait_ui(prefix.with_suffix(".after.xml"), lambda v,f: any(n >= 12 for n in f), timeout=40)
    prefix.with_suffix(".gfxinfo.txt").write_text(g)
    mem = adb("shell", "dumpsys", "meminfo", PKG)
    prefix.with_suffix(".meminfo.txt").write_text(mem)
    data = dict(firstChannelObservedMs=first_channel, usableAndFocusedObservedMs=usable,
                pacedInputMs=elapsed, furthestFocusedChannel=max(focus), pssAfterScrollKiB=pss(mem), **frames(g))
    prefix.with_suffix(".json").write_text(json.dumps(data,indent=2))
    print(json.dumps(data),flush=True)

def memory_launch(out):
    t, am = launch()
    # No accessibility probe or injected input in this separate memory launch.
    time.sleep(max(0,30-(time.monotonic()-t)))
    raw = adb("shell","dumpsys","meminfo",PKG)
    (out/"memory30s.txt").write_text(raw)
    pid = adb("shell","ps").strip()
    pid = next((line for line in pid.splitlines() if line.split()[-1:] == [PKG]), "")
    assert pid, "App died before memory sample"
    (out/"memory30s.json").write_text(json.dumps(dict(pssKiB=pss(raw),elapsedMs=(time.monotonic()-t)*1000)))
    adb("shell","am","force-stop",PKG)

def summarize(tier):
    cases={}
    for label in ("baseline","candidate"):
        p=tier/label
        data=[json.loads((p/f"cached-{i}.json").read_text()) for i in range(1,4)]
        assert all(x["furthestFocusedChannel"] >= 12 for x in data)
        m={k:statistics.median(x[k] for x in data) for k in ("firstChannelObservedMs","usableAndFocusedObservedMs","pacedInputMs","pssAfterScrollKiB")}
        m["PSS 30s separate launch KiB"]=json.loads((p/"memory30s.json").read_text())["pssKiB"]
        if all(x["frames"]>=10 for x in data):
            for k in ("p50Ms","p95Ms","p99Ms","jankPct"):
                if all(x[k] is not None for x in data): m[k]=statistics.median(x[k] for x in data)
        cases[label]=m
    lines=["# Nondebuggable minified release probe",
        "Same synthetic 60k-channel persisted seed archive. Three cached launches per arm; latency uses host monotonic time and coarse accessibility polling, not exact first-render time. Separate 30s PSS sample; no in-app test clock. Emulator only.",
        "| Metric | Baseline | Candidate |","|---|---:|---:|"]
    for k,v in cases["baseline"].items():
        if k in cases["candidate"]:lines.append(f"| {k} | {v:.2f} | {cases['candidate'][k]:.2f} |")
    (tier/"summary.md").write_text("\n".join(lines)+"\n")
    print("\n".join(lines))

if __name__ == "__main__":
    a=argparse.ArgumentParser()
    a.add_argument("out",type=Path)
    a.add_argument("--summary",action="store_true")
    p=a.parse_args()
    p.out.mkdir(parents=True,exist_ok=True)
    if p.summary:summarize(p.out)
    else:
        for i in range(1,4):journey(p.out,i)
        memory_launch(p.out)
