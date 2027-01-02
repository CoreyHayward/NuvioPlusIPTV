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
    assert seed["lowRamTier"] and seed["matched"] == seed["guideChannels"] and seed["seededFavorites"] == 37
    for run in runs:
        assert identity == (run["channels"], run["guideChannels"], run["groupSize"])
        assert run["lowRamTier"] and run["scroll"]["keys"] == 30
        assert run["scroll"]["frameStatus"] in ("measured", "insufficient")
        if run["scroll"]["frameStatus"] == "measured":
            assert run["scroll"]["frames"] >= 10
        assert run["furthestVisibleChannel"] >= 12
        assert len(run["groupSwitches"]) == 5
        assert len(run["logoUpdates"]) == 3
    median = statistics.median
    sources = {r["scroll"]["frameSource"] for r in runs}
    frame_source = next(iter(sources)) if len(sources) == 1 and all(r["scroll"]["frameStatus"] == "measured" for r in runs) else None
    metrics = {
        "Import + EPG match (ms; one seed run)": seed["importAndMatchMs"],
        "First cached rows (ms)": median(r["firstRowsMs"] for r in runs),
        "First visible channel (ms)": median(r["firstVisibleMs"] for r in runs),
        "First visible programme (ms)": median(r["guideVisibleMs"] for r in runs),
        "Catalogue ready, observed (ms)": median(r["catalogueReadyObservedMs"] for r in runs),
        "Group state ready (ms)": median(g["stateMs"] for r in runs for g in r["groupSwitches"]),
        "Group visible (ms)": median(g["visibleMs"] for r in runs for g in r["groupSwitches"]),
        "Paced D-pad journey duration (ms)": median(r["scroll"]["elapsedMs"] for r in runs),
        "Logo display propagation (ms)": median(u["displayMs"] for r in runs for u in r["logoUpdates"]),
        "Logo guide propagation (ms)": median(u["guideMs"] for r in runs for u in r["logoUpdates"]),
        "Peak navigation PSS (MiB)": max(r["navigationPeakMemory"]["peakSampledPssKb"] for r in runs)/1024,
        "Peak sampled Java heap (MiB)": max(r["peakMemory"]["peakSampledHeapKb"] for r in runs)/1024,
        "Peak sampled process PSS (MiB)": max(r["peakMemory"]["peakSampledPssKb"] for r in runs)/1024,
        "Peak import PSS (MiB)": seed["peakMemory"]["peakSampledPssKb"]/1024,
    }
    if frame_source:
        metrics.update({
            "Frame time p50 (ms)": median(r["scroll"]["p50Ms"] for r in runs),
            "Frame time p95 (ms)": median(r["scroll"]["p95Ms"] for r in runs),
            "Frame time p99 (ms)": median(r["scroll"]["p99Ms"] for r in runs),
            "Frames >16.67ms (%)": median(100*r["scroll"]["over16_67Ms"]/r["scroll"]["frames"] for r in runs),
        })
    return identity, metrics, frame_source, [r["scroll"]["frames"] for r in runs]

def main():
    p=argparse.ArgumentParser()
    p.add_argument("directory",type=Path)
    a=p.parse_args()
    identity, candidate, candidate_frames, candidate_counts=read_case(a.directory/"candidate")
    baseline=None
    if (a.directory/"baseline").exists():
        base_identity,baseline,base_frames,base_counts=read_case(a.directory/"baseline")
        assert identity==base_identity
    lines=["# Large IPTV guide benchmark", "", f"Fixture: {identity[0]:,} channels, {identity[1]:,} EPG matches, {identity[2]} channels/group.", "",
           "Emulator/unminified instrumented build: relative engineering measurements, not Firestick FPS or a release performance claim.",
           "Three cached process restarts, name sort + automatic cleanup, 37 seeded favorites, three validated logo edits per run after navigation. Medians for latency; maximum of sampled memory peaks; seed import is one observation.", ""]
    lines += [f"Candidate renderer samples per run: {candidate_counts}; metric source: {candidate_frames or 'unavailable/insufficient'}.", ""]
    if baseline:
        lines += [f"Baseline renderer samples per run: {base_counts}; metric source: {base_frames or 'unavailable/insufficient'}.", ""]
        if not candidate_frames or candidate_frames != base_frames:
            lines += ["Frame percentiles not compared: consistent and sufficient renderer samples were not available for both arms.", ""]
            for metrics in (candidate, baseline):
                for k in list(metrics):
                    if k.startswith("Frame"):
                        del metrics[k]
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
