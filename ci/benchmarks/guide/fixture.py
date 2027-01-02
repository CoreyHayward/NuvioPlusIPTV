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
    generate_home_addon(out / "addon", base)
    (out / "manifest.json").write_text(json.dumps(dict(namePrefix=name_prefix, channels=channels, groupSize=group_size, guideChannels=guide_channels, programmes=guide_channels*hours, hours=hours, start=stamps[0], end=stamps[-1], base=base), indent=2)+"\n")


def generate_home_addon(out, base):
    # Entirely local, synthetic movie catalogs plus distinct 320x480 PNGs.
    import struct
    import zlib
    out.mkdir(parents=True, exist_ok=True)
    catalogs = []
    for row in range(1, 9):
        ident = f"perf-row-{row:02d}"
        catalogs.append(dict(type="movie", id=ident, name=f"Perf Row {row:02d}"))
        metas = []
        for item in range(1, 41):
            key = f"perf:{row:02d}:{item:02d}"
            title = f"Perf Movie {row:02d}-{item:02d}"
            poster_rel = f"posters/{row:02d}-{item:02d}.png"
            target = out / poster_rel
            target.parent.mkdir(exist_ok=True)
            width, height = 320, 480
            color = bytes(((row*31+item*3)%256, (item*17)%256, (row*13+item*11)%256))
            def chunk(tag, data):
                return struct.pack(">I",len(data))+tag+data+struct.pack(">I",zlib.crc32(tag+data)&0xffffffff)
            raw = b"".join(b"\0" + (color if y%40<32 else bytes([18,24,37]))*width for y in range(height))
            target.write_bytes(b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",width,height,8,2,0,0,0))+chunk(b"IDAT",zlib.compress(raw))+chunk(b"IEND",b""))
            meta = dict(id=key, type="movie", name=title, poster=f"{base}/addon/{poster_rel}", description="Synthetic local benchmark item.", releaseInfo="2025")
            metas.append(meta)
            meta_path = out / "meta" / "movie" / f"{key}.json"
            meta_path.parent.mkdir(parents=True, exist_ok=True)
            meta_path.write_text(json.dumps(dict(meta=meta)))
        catalog_path = out / "catalog" / "movie" / f"{ident}.json"
        catalog_path.parent.mkdir(parents=True, exist_ok=True)
        catalog_path.write_text(json.dumps(dict(metas=metas)))
    (out / "manifest.json").write_text(json.dumps(dict(id="local.nuvio.performance.fixture",version="1.0.0",name="Perf Fixture",description="Local synthetic benchmark",resources=["catalog","meta"],types=["movie"],catalogs=catalogs)))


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
