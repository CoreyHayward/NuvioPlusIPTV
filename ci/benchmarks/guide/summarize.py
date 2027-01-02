#!/usr/bin/env python3
"""Fail closed if a journey or sample is missing; report medians, not a CI speed gate."""
import argparse
import json
import statistics
from pathlib import Path

def read_case(path):
    seed = json.loads((path/"seed.json").read_text())
    runs = [json.loads((path/f"cached-{i}.json").read_text()) for i in range(1, 4)]
    identity = (seed["channels"], seed["guideChannels"], seed["groupSize"])
    assert seed["lowRamTier"] and seed["matched"] == seed["guideChannels"]
    for run in runs:
        assert identity == (run["channels"], run["guideChannels"], run["groupSize"])
        assert run["lowRamTier"] and run["scroll"]["frames"] >= 10
        assert run["furthestVisibleChannel"] >= 12
        assert len(run["groupSwitches"]) == 5
        assert run["sustainedMs"] > 0
        is_candidate=path.name=="candidate"
        assert (run["repoBackend"]=="IndexedCatalogueRows")==is_candidate
        assert (run["guideBackend"]=="IndexedCatalogueRows")==is_candidate
    median = statistics.median
    return identity, {
        "Import + EPG match (ms; one seed run)": seed["importAndMatchMs"],
        "First cached rows (ms)": median(r["firstRowsMs"] for r in runs),
        "First visible channel (ms)": median(r["firstVisibleMs"] for r in runs),
        "First visible programme (ms)": median(r["guideVisibleMs"] for r in runs),
        "Catalogue ready, observed (ms)": median(r["catalogueReadyObservedMs"] for r in runs),
        "Group state ready (ms)": median(g["stateMs"] for r in runs for g in r["groupSwitches"]),
        "Group visible (ms)": median(g["visibleMs"] for r in runs for g in r["groupSwitches"]),
        "D-pad burst duration (ms)": median(r["scroll"]["elapsedMs"] for r in runs),
        "Frame time p50 (ms)": median(r["scroll"]["p50Ms"] for r in runs),
        "Frame time p95 (ms)": median(r["scroll"]["p95Ms"] for r in runs),
        "Frame time p99 (ms)": median(r["scroll"]["p99Ms"] for r in runs),
        "Frames >16.67ms (%)": median(100*r["scroll"]["over16_67Ms"]/r["scroll"]["frames"] for r in runs),
        "Peak sampled Java heap (MiB)": max(r["peakMemory"]["peakSampledHeapKb"] for r in runs)/1024,
        "Peak sampled process PSS (MiB)": max(r["peakMemory"]["peakSampledPssKb"] for r in runs)/1024,
        "Sustained group/favorites/search journey (ms)": median(r["sustainedMs"] for r in runs),
        "PSS after sustained journey (MiB)": median(r["memoryAfterSustained"]["pssKb"] for r in runs)/1024,
        "Java heap after sustained journey (MiB)": median(r["memoryAfterSustained"]["heapUsedKb"] for r in runs)/1024,
        "Peak import PSS (MiB)": seed["peakMemory"]["peakSampledPssKb"]/1024,
    }

def main():
    p=argparse.ArgumentParser()
    p.add_argument("directory",type=Path)
    a=p.parse_args()
    identity, candidate=read_case(a.directory/"candidate")
    baseline=None
    if (a.directory/"baseline").exists():
        base_identity,baseline=read_case(a.directory/"baseline")
        assert identity==base_identity
        assert (a.directory/"baseline/instrumentation-sha256.txt").read_text()==(a.directory/"candidate/instrumentation-sha256.txt").read_text()
    lines=["# Large IPTV guide benchmark", "", f"Fixture: {identity[0]:,} channels, {identity[1]:,} EPG matches, {identity[2]} channels/group.", "",
           "Emulator/unminified instrumented build: relative engineering measurements, not Firestick FPS or a release performance claim.",
           "Three cached process restarts, median of measured results; peak memory is sampled, seed import is a single observation.", ""]
    if baseline:
        lines += ["| Metric | Baseline | Candidate | Baseline / candidate |","|---|---:|---:|---:|"]
        for k,value in candidate.items():
            previous=baseline[k]
            ratio=f"{previous/value:.2f}×" if value>0 else "n/a"
            lines.append(f"| {k} | {previous:.2f} | {value:.2f} | {ratio} |")
    else:
        lines += ["| Metric | Reference |","|---|---:|"]
        lines += [f"| {k} | {v:.2f} |" for k,v in candidate.items()]
    print("\n".join(lines))
if __name__=="__main__":
    main()
