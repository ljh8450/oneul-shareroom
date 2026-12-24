"""Evaluate one provider's displayed total. Offline. Python 3.11+."""
import argparse
import json
import re
import sqlite3
from datetime import UTC, datetime
from decimal import Decimal
from pathlib import Path

GB = 1_000_000_000
CAP = 5 * GB
REVIEW = 145_000_000
DAY = 86_400
PROVIDERS = ("render", "supabase")
LEVELS = ("normal", "watch", "urgent", "exhausted")


def gb(text):
    if not re.fullmatch(r"[0-9]{1,3}(?:\.[0-9]{1,9})?", text):
        raise ValueError("expected decimal GB")
    return int(Decimal(text) * GB)


def boundary(day):
    return int(datetime.strptime(day, "%Y-%m-%d").replace(tzinfo=UTC).timestamp())


def iso(seconds):
    return datetime.fromtimestamp(seconds, UTC).isoformat(timespec="seconds")


def assess(db, provider, start, end, amount, observed, now):
    """Commit the measurement and notification state in a single transaction.

    Day boundaries approximate the provider's displayed calendar in UTC.
    A missing reading is never a zero, even after a cycle change.
    """
    if provider not in PROVIDERS or (amount is not None and
                                    (type(amount) is not int or not 0 <= amount < 1000 * GB)):
        raise ValueError("invalid provider or bytes")
    if not all(type(t) is int for t in (now, observed)):
        raise ValueError("expected integer UTC seconds")
    if amount is not None:
        if not (28 * DAY <= end - start <= 31 * DAY and start <= observed < end):
            raise ValueError("check billing dates")
    with db:
        db.execute("BEGIN IMMEDIATE")
        db.execute("""CREATE TABLE IF NOT EXISTS readings (
            provider TEXT NOT NULL, at INTEGER NOT NULL, start INTEGER NOT NULL,
            end INTEGER NOT NULL, amount INTEGER NOT NULL, PRIMARY KEY(provider, at))""")
        db.execute("""CREATE TABLE IF NOT EXISTS alerts (
            provider TEXT PRIMARY KEY, level TEXT NOT NULL, issue TEXT, reasons TEXT NOT NULL)""")
        previous = db.execute("SELECT level, issue, reasons FROM alerts WHERE provider=?",
                              (provider,)).fetchone()
        level, issue, reasons = previous or ("normal", None, "[]")
        last = db.execute("""SELECT at,start,end,amount FROM readings
            WHERE provider=? ORDER BY at DESC LIMIT 1""", (provider,)).fetchone()
        out = dict(provider=provider, capBytes=CAP, checkedUtc=iso(now),
                   lastGoodUtc=iso(last[0]) if last else None)

        def save(severity, fault, flags, notice):
            db.execute("INSERT OR REPLACE INTO alerts VALUES (?,?,?,?)",
                       (provider, severity, fault, flags))
            return dict(out, level=severity, fault=fault, reasons=json.loads(flags),
                        notify=notice)

        def unknown(fault):
            return save(level, fault, reasons, "check-data" if fault != issue else None)

        if amount is None:
            return unknown("unavailable")
        if observed > now or now - observed > 2 * 3600 or now >= end:
            return unknown("stale-or-future")
        if last and observed < last[0]:
            return unknown("out-of-order")
        rollover = bool(last and start >= last[2])
        if last and not rollover:
            if (start, end) != last[1:3]:
                return unknown("inconsistent-cycle")
            if amount < last[3] or (observed == last[0] and amount != last[3]):
                return unknown("counter-conflict")
            if observed == last[0]:
                return dict(out, level=level, fault=issue, reasons=json.loads(reasons),
                            notify=None, duplicate=True)

        left = max(0, CAP - amount)
        seconds = end - observed
        out.update(usedBytes=amount, remainingBytes=left, observedUtc=iso(observed),
                   cycleStartUtc=iso(start), cycleEndUtc=iso(end), rollover=rollover,
                   percent=round(amount * 100 / CAP, 3),
                   allowedBytesPerDay=left * DAY // seconds,
                   dailyBytes=None, projectedBytes=None, exhaustUtc=None)
        flags = []
        rank = 3 if amount >= CAP else 2 if amount * 100 >= CAP * 85 else (
            1 if amount * 100 >= CAP * 70 else 0)
        if rank:
            flags.append(("","used-70","used-85","used-100")[rank])
        # Prefer a full day. Short windows (e.g. first check after installation)
        # are not multiplied over an entire cycle.
        sample = db.execute("""SELECT at,amount FROM readings
            WHERE provider=? AND start=? AND end=? AND at BETWEEN ? AND ?
            ORDER BY abs(at-?),at DESC LIMIT 1""",
            (provider, start, end, observed - 36*3600, observed - 18*3600,
             observed - DAY)).fetchone()
        gap = bool(last and observed - last[0] > 36*3600)
        if sample:
            span, delta = observed - sample[0], amount - sample[1]
            out.update(spanSeconds=span, deltaBytes=delta, dailyBytes=delta*DAY//span,
                       projectedBytes=amount + delta*seconds//span)
            if delta * DAY > REVIEW * span:
                flags.append("rate-over-145MB")
                rank = max(1, rank)
            if left and delta * seconds >= left * span:
                flags.append("forecast-limit")
                out["exhaustUtc"] = iso(observed + left*span//delta)
                rank = max(rank, 2 if left*span <= delta*2*DAY else 1)
        elif not rollover:
            # Keep earlier rate alarms until there is a comparable reading.
            carried = [x for x in json.loads(reasons) if x in
                       ("rate-over-145MB", "forecast-limit")]
            flags.extend(carried)
            if carried:
                rank = max(rank, LEVELS.index(level))
        # Detect bursts even before there is a full day to compare. Project
        # short rates only to the earlier of the cycle end and 48 hours.
        recent = db.execute("""SELECT at,amount FROM readings
            WHERE provider=? AND start=? AND end=? AND at BETWEEN ? AND ?
            ORDER BY at DESC LIMIT 1""",
            (provider, start, end, observed - 18*3600, observed - 3600)).fetchone()
        if recent and left:
            span, delta = observed - recent[0], amount - recent[1]
            if delta * min(seconds, 2*DAY) >= left * span:
                flags.append("near-term-limit")
                eta = iso(observed + left*span//delta)
                out["exhaustUtc"] = min(out["exhaustUtc"] or eta, eta)
                out["shortSpanSeconds"] = span
                rank = max(rank, 2)
        elif not sample and not rollover and left and "near-term-limit" in json.loads(reasons):
            flags.append("near-term-limit")
            rank = max(rank, 2)
        severity = LEVELS[rank]
        fault = "observation-gap" if gap else None
        notice = None
        if rank and (rollover or severity != level or set(flags) - set(json.loads(reasons))):
            notice = severity
        elif severity == "normal" and level != "normal":
            notice = "new-cycle" if rollover else "recovered"
        elif fault and fault != issue:
            notice = "check-data"
        elif issue and not fault:
            notice = "data-restored"
        db.execute("INSERT INTO readings VALUES(?,?,?,?,?)",
                   (provider, observed, start, end, amount))
        out["lastGoodUtc"] = iso(observed)
        return save(severity, fault, json.dumps(flags), notice)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("provider", choices=PROVIDERS)
    p.add_argument("--state", type=Path, required=True, help="local SQLite path outside source tree")
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument("--gb", type=gb, help="displayed total GB for one whole workspace or organization")
    mode.add_argument("--missing", action="store_true")
    p.add_argument("--start", type=boundary)
    p.add_argument("--end", type=boundary, help="exclusive cycle boundary")
    p.add_argument("--observed", help="ISO 8601 observation with timezone, default now")
    args = p.parse_args()
    if not args.missing and (args.start is None or args.end is None):
        p.error("supply start and end for a total")
    try:
        now = datetime.now(UTC)
        observed = datetime.fromisoformat(args.observed) if args.observed else now
        if observed.utcoffset() is None:
            raise ValueError("timezone required")
        db = sqlite3.connect(args.state, timeout=5)
        try:
            decision = assess(db, args.provider, args.start, args.end, args.gb,
                              int(observed.timestamp()), int(now.timestamp()))
        finally:
            db.close()
    except (ValueError, OverflowError, sqlite3.Error, OSError):
        p.exit(2, "Check reading, time, billing period and local state. Status unknown.\n")
    print(json.dumps(decision, sort_keys=True))
    if decision["fault"]:
        raise SystemExit(2)


if __name__ == "__main__":
    main()
