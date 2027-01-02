#!/usr/bin/env python3
"""Synthetic IPTV fixture. No user accounts, streams, or external URLs."""
import argparse
import datetime as dt
import gzip
import json
import os
from pathlib import Path
from urllib.parse import urlparse


def generate(out, channels, group_size, guide_channels, hours, base, now=None):
    assert 1 <= guide_channels <= channels <= 200_000
    assert 1 <= group_size <= channels and 12 <= hours <= 72
    assert urlparse(base).hostname in ('10.0.2.2', '127.0.0.1')
    out.mkdir(parents=True, exist_ok=True)
    start = (now or dt.datetime.now(dt.timezone.utc)).replace(minute=0, second=0, microsecond=0) - dt.timedelta(hours=6)
    stamps = [(start + dt.timedelta(hours=i)).strftime("%Y%m%d%H%M%S +0000") for i in range(hours+1)]
    name_prefix = os.environ.get("GUIDE_NAME_PREFIX", "")
    assert name_prefix in ("", "UK: ")
    # Spread the EPG-covered stations across the entire lineup (including channel 1).
    mapped = [1 + i * channels // guide_channels for i in range(guide_channels)]
    with (out / "playlist.m3u").open("w", encoding="utf-8") as f:
        f.write("#EXTM3U\n")
        for n in range(1, channels+1):
            f.write(f'#EXTINF:-1 tvg-id="perf.{n:06d}" tvg-name="{name_prefix}Perf Channel {n:06d}" tvg-chno="{n}" group-title="Perf Group {(n-1)//group_size:04d}",{name_prefix}Perf Channel {n:06d}\n{base}/never-play/{n}.ts\n')
    # Gzip is supported by the production guide downloader. Fixed mtime makes the
    # fixture byte-for-byte reproducible for a given clock and configuration.
    import io
    with (out / "guide.xml.gz").open("wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as gz, io.TextIOWrapper(gz, encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="UTF-8"?>\n<tv>\n')
        for n in mapped:
            f.write(f'<channel id="perf.{n:06d}"><display-name>{name_prefix}Perf Channel {n:06d}</display-name></channel>\n')
        for n in mapped:
            for i in range(hours):
                f.write(f'<programme channel="perf.{n:06d}" start="{stamps[i]}" stop="{stamps[i+1]}"><title lang="en">Perf Programme {n:06d} {i:02d}</title><desc lang="en">Synthetic programme description {n:06d} {i:02d}</desc></programme>\n')
        f.write("</tv>\n")
    (out / "manifest.json").write_text(json.dumps(dict(namePrefix=name_prefix, channels=channels, groupSize=group_size, guideChannels=guide_channels, programmes=guide_channels*hours, hours=hours, start=stamps[0], end=stamps[-1], base=base), indent=2)+"\n")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("out", type=Path)
    p.add_argument("--channels", type=int, default=60_000)
    p.add_argument("--group-size", type=int, default=500)
    p.add_argument("--guide-channels", type=int, default=10_000)
    p.add_argument("--hours", type=int, default=48)
    p.add_argument("--base", default="http://10.0.2.2:8765")
    a = p.parse_args()
    generate(a.out, a.channels, a.group_size, a.guide_channels, a.hours, a.base.rstrip("/"))
