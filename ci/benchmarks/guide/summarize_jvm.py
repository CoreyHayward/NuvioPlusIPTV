#!/usr/bin/env python3
import re, statistics, sys, xml.etree.ElementTree as ET
from pathlib import Path
out=Path(sys.argv[1])
rows={}
for label in ("baseline","candidate"):
    xml=ET.parse(out/label/"TEST-com.nuvio.tv.livetv.ui.GuidePreparationBenchmarkTest.xml").getroot()
    assert int(xml.attrib["tests"])==2
    assert int(xml.attrib["failures"])==0 and int(xml.attrib["errors"])==0 and int(xml.attrib.get("skipped",0))==0
    body="\n".join(x.text or "" for x in xml.iter("system-out"))
    samples=[dict((k,int(v)) for k,v in re.findall(r"(\w+)=(-?\d+)",line)) for line in body.splitlines() if "GUIDE_MICROBENCH " in line]
    counts=[dict((k,int(v)) for k,v in re.findall(r"(\w+)=(\d+)",line)) for line in body.splitlines() if "GUIDE_MICROCOUNT " in line]
    assert len(samples)==9 and len(counts)==1
    rows[label]={k:statistics.median(s[k] for s in samples) for k in samples[0]}
    rows[label].update(counts[0])
print("# Host JVM guide preparation and 30 group switches")
print("Synthetic 60,000 channels; median of nine warm samples on same job runner. Not Android device frame timings.")
print("| Metric | Baseline | Candidate |")
print("|---|---:|---:|")
for k in rows["baseline"]:
    def shown(v):
        if k.endswith("_ns"): return f"{v/1e6:.3f} ms"
        if k=="allocated_bytes": return f"{v/1024/1024:.3f} MiB" if v>=0 else "unavailable"
        return f"{v:,}"
    print(f"| {k} | {shown(rows['baseline'][k])} | {shown(rows['candidate'][k])} |")
