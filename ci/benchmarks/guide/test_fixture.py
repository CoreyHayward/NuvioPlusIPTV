import datetime as dt
import gzip
import json
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from fixture import generate

class FixtureTest(unittest.TestCase):
    def test_counts_and_repeatability(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            now = dt.datetime(2027, 1, 1, 20, tzinfo=dt.timezone.utc)
            args = (out, 120, 20, 24, 48, "http://10.0.2.2:8765", now)
            generate(*args)
            playlist = (out / "playlist.m3u").read_text()
            self.assertEqual(playlist.count("#EXTINF:"), 120)
            self.assertEqual(len(set(line for line in playlist.splitlines() if line.startswith("http:"))), 120)
            self.assertEqual(playlist.count('group-title="Perf Group 0000"'), 20)
            source = (out / "guide.xml.gz").read_bytes()
            root = ET.fromstring(gzip.decompress(source))
            ids = {x.attrib["id"] for x in root.findall("channel")}
            self.assertEqual(len(ids), 24)
            self.assertEqual(len(root.findall("programme")), 24*48)
            self.assertTrue(all(x.attrib["channel"] in ids for x in root.findall("programme")))
            self.assertIn("perf.000001", ids)
            self.assertEqual(json.loads((out/"manifest.json").read_text())["programmes"],24*48)
            generate(*args)
            self.assertEqual(source, (out / "guide.xml.gz").read_bytes())

if __name__ == "__main__":
    unittest.main()
