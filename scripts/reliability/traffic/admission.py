"""Compare two #283-protocol runs offline. Print only aggregate fields, never raw logs."""
import json
from pathlib import Path
from runpy import run_path
from statistics import median
import sys

live = run_path(str(Path(__file__).with_name("live.py")))
COUNTS = (10, 30, 50, 100)
TIMINGS = {"me95us", "today95us", "tasks95us", "history95us", "socket95us", "delta95us", "csrf95us", "whole95us"}
STATEMENTS = {"calls", "rows", "hits", "reads", "execus", "settings", "sessions",
              "sessionreads", "sessionwrites", "chathits", "taskhits", "sessionhits"}


def capture(path):
    parsed = live["parse"](path, True)
    lines = Path(path).read_text(encoding="utf8").splitlines()
    parsed["entries"] = [json.loads(line.strip()[10:]) for line in lines if line.strip().startswith("ADMISSION ")]
    return parsed


def assess(run, assets):
    rows = run["entries"]
    assert [r["count"] for r in rows] == list(COUNTS)
    for row in rows:
        assert row.keys() == TIMINGS | {"count", "active", "waiters", "db"}
        assert row["db"].keys() == STATEMENTS
        assert all(type(value) is int and value >= 0 for value in row["db"].values())
        assert all(type(row[key]) is int and row[key] >= 0 for key in row.keys() - {"db"})
        assert 0 < row["active"] <= 4 and row["db"]["calls"] >= row["db"]["sessions"] > 0
    summary = {str(n): live["summarize"](run["samples"], n) for n in COUNTS}
    size = sum(item["gzip"] for item in assets.values())
    scenarios = {"mixed": (7200, 1800, 3), "focus": (0, 10800, 36), "pushReads": (0, 10800, 36, True)}
    monthly = {name: live["month"](summary["100"], True, size, *args) for name, args in scenarios.items()}
    return dict(summary=summary, monthly=monthly, entryBelow300ms=summary["100"]["entry"]["api95us"] < 300_000)


def distribution(values):
    if isinstance(values[0], dict):
        keys = values[0].keys()
        assert all(v.keys() == keys for v in values)
        return {k: distribution([v[k] for v in values]) for k in keys}
    assert len(values) == 3 and all(type(v) in (int, float) for v in values)
    return dict(samples=values, min=min(values), median=median(values), max=max(values))


def series(runs, assets):
    assert len(runs) == 3
    checks = [assess(run, assets) for run in runs]
    # Use the median of three run-level p95s, never the fastest run or the p95 of averages.
    # Compute each monthly total before aggregating, so its component medians need not sum to it.
    return dict(
        entry=distribution([{n: m["entry"] for n, m in check["summary"].items()} for check in checks]),
        profile=distribution([{str(m["count"]): m for m in run["entries"]} for run in runs]),
        busy=distribution([check["summary"]["100"]["busy"] for check in checks]),
        monthly=distribution([{name: {k: m[k] for k in ("render", "supabase")} for name, m in
                               check["monthly"].items()} for check in checks]),
        below300ms=sum(check["entryBelow300ms"] for check in checks))


def result(data):
    runs = data["runs"]
    function = assess
    if isinstance(runs["before"], list):
        assert len({run["sha256"] for group in runs.values() for run in group}) == 6
        function = series
    return {variant: function(runs[variant], data["assets"]) for variant in ("before", "after")}


if __name__ == "__main__":
    if len(sys.argv) == 2:
        data = json.loads(Path(sys.argv[1]).read_text(encoding="utf8"))
        assert data["result"] == result(data)
        print("Verified both #283-protocol projections offline")
    else:
        if sys.argv[1] == "--series":
            before1, after1, before2, after2, before3, after3, assets = sys.argv[2:]
            runs = dict(before=[capture(p) for p in (before1, before2, before3)],
                        after=[capture(p) for p in (after1, after2, after3)])
        else:
            before, after, assets = sys.argv[1:]
            runs = dict(before=capture(before), after=capture(after))
        data = dict(runs=runs, assets=live["assets"](assets))
        data["result"] = result(data)
        print(json.dumps(data, ensure_ascii=True, indent=2))
