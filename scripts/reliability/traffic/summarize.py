"""Offline aggregation of the TRAFFIC rows only. Logs and response contents stay private."""
import hashlib
import json
from pathlib import Path
import statistics
import sys

FIELDS = ("requests", "body", "toDb", "fromDb", "gzip")
COUNTS = {"entry": (20,20), "friends": (150,50), "stages": (180,50), "badge": (30,20),
          "quiet": (720,120), "busy": (120,120), "longQuiet": (2400,300)}


def load(path, version):
    data = Path(path).read_bytes()
    raw = data.decode("utf-8")
    assert "BUILD SUCCESSFUL" in raw and "BUILD FAILED" not in raw
    rows = [json.loads(s.strip()[8:]) for s in raw.splitlines() if s.strip().startswith('TRAFFIC ')]
    assert len(rows) == len(COUNTS)*3
    median = {}
    for name, expected in COUNTS.items():
        group = [r for r in rows if r["profile"] == name]
        assert sorted(r["run"] for r in group) == [1,2,3]
        for r in group:
            assert set(r) == {"profile","run","seconds",*FIELDS}
            assert all(type(r[k]) == int and r[k] >= 0 for k in (*FIELDS,"seconds","run"))
            assert r["requests"] == expected[version] and min(r[k] for k in FIELDS[1:4]) > 0
            assert version or r["gzip"] == 0
        median[name] = {f: statistics.median(r[f] for r in group) for f in FIELDS}
    assert median["longQuiet"]["gzip"] == 90 * version
    return {"logSha256": hashlib.sha256(data).hexdigest(), "samples": rows, "median": median}


def compare(before, after):
    for name in COUNTS:
        assert before[name]["requests"] >= after[name]["requests"]
    for name in ("entry","quiet","longQuiet","busy"):
        assert before[name]["body"] > after[name]["body"]
    for name in ("friends","stages","badge","quiet","longQuiet"):
        for field in ("toDb","fromDb"):
            assert before[name][field] > after[name][field]


if __name__ == "__main__":
    a,b = sys.argv[1:]
    runs = {"before": load(a,0), "after": load(b,1)}
    compare(runs["before"]["median"], runs["after"]["median"])
    print(json.dumps(runs, indent=2, sort_keys=True))
