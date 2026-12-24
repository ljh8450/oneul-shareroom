"""Check and aggregate the twelve opt-in paired samples. Do not publish Gradle logs."""
import hashlib
import json
from pathlib import Path
from statistics import median
import sys

FIELDS = {"requests", "http95us", "journey95us", "toDb", "fromDb", "body"}
COUNTERS = {"calls", "reads", "writes"}
SPREAD = {"spreadMs", "startSpanUs", "late95us", "scheduledJourney95us"}


def compare(samples):
    expected = [(n, combined) for n in range(1, 7) for combined in (n % 2 == 0, n % 2 != 0)]
    assert [(row["round"], row["combined"]) for row in samples] == expected
    spread = "spreadMs" in samples[0]
    fields = FIELDS | SPREAD if spread else FIELDS
    groups = {"before": [], "after": []}
    for row in samples:
        assert set(row) == fields | {"round", "combined", "db"}
        assert type(row["combined"]) is bool and type(row["round"]) is int
        assert row["requests"] == (100 if row["combined"] else 200)
        assert set(row["db"]) == COUNTERS
        data = {**{k: row[k] for k in fields}, **row["db"]}
        assert all(type(v) is int and v >= (0 if k == "late95us" else 1) for k, v in data.items())
        if spread:
            assert row["spreadMs"] == 1000 and row["scheduledJourney95us"] >= row["journey95us"]
        groups["after" if row["combined"] else "before"].append(data)
    out = {}
    for group, rows in groups.items():
        result = {}
        for k in sorted(fields | COUNTERS):
            values = [r[k] for r in rows]
            result[k] = dict(min=min(values), median=median(values), max=max(values))
        result["journeysBelow300ms"] = sum(r["journey95us"] < 300_000 for r in rows)
        if spread:
            result["scheduledBelow300ms"] = sum(r["scheduledJourney95us"] < 300_000 for r in rows)
        out[group] = result
    return out


if __name__ == "__main__":
    if sys.flags.optimize:
        raise SystemExit("Use Python without -O")
    file = Path(sys.argv[1])
    if file.suffix == ".json":
        existing = json.loads(file.read_text(encoding="utf-8-sig"))
        assert compare(existing["samples"]) == existing["result"]
        print("Verified 6 paired samples offline")
    else:
        data = file.read_bytes()
        raw = data.decode("utf8")
        assert "BUILD SUCCESSFUL" in raw and "BUILD FAILED" not in raw
        samples = [json.loads(line.strip()[9:]) for line in raw.splitlines() if line.strip().startswith("DAYENTRY ")]
        print(json.dumps(dict(sha256=hashlib.sha256(data).hexdigest(), samples=samples,
                              result=compare(samples)), indent=2))
