"""Daily cost of editing a row in a 100 KiB table every minute.

Charges are scenarios, not wire measurements. A coalesced capture represents
the latest image, not an event log. Gaps omit processing and transport time.
"""
from pathlib import Path

from test_paced_day import AI_HOLD, BASE, CAP, EXTRA, HOLD, _day


def exercise(db):
    # Compare every simulated decision with dispatch's SQL CASE in one
    # batched query. All these profiles change the table at every tick.
    sql = Path(__file__).with_name('cloud-pacing.sql').read_text(encoding='utf8')
    start = sql.index('CASE WHEN f.free')
    case = sql[start:sql.index('ELSE 3 END', start) + len('ELSE 3 END')]
    probes = set()

    def cadence(room, left, changed):
        if changed != 1:
            raise RuntimeError('row-day-load')
        slots = (room - AI_HOLD) // 61440
        interval = 1 if slots >= left else 2 if 2 * slots >= left else 3
        probes.add((room, left, interval))
        return interval

    def run(charge, *, promote=False, missed=()):
        # Charge the entire regular reservation on the first successful
        # conversion, even though a smaller transfer can refund part of it.
        first = HOLD if promote else charge
        result = _day(cadence, lambda t: charge if t else first, lost=missed)
        balance = CAP - result['used']
        if (balance < 0 or not result['commits'] or
                result['commits'] + result['waits'] + result['held'] + len(missed) != 1440):
            raise RuntimeError('row-day-accounting')
        if not result['held'] and result['used'] != first + (result['commits'] - 1) * charge:
            raise RuntimeError('row-day-settlement')
        return dict(**result, firstBytes=first, nextBytes=charge, left=balance,
                    aiMargin=balance - AI_HOLD, missed=len(missed))

    # The old whole-table path retained the 96 KiB header when raw COPY
    # exceeded 16 KiB. Also keep the earlier optimistic 100 KiB *total*
    # stress case to show that arbitrary new data still exceeds the cap.
    size = 100 * 1024
    whole = run(BASE + EXTRA + size)
    excess = run(size)
    steady = run(60 * 1024)
    promoted = {str(k): run(k * 1024, promote=True) for k in range(60, 69)}
    retry = run(60 * 1024, promote=True, missed=(3,))
    twice = run(60 * 1024, promote=True, missed=(3, 4))
    query = ('SELECT count(*), count(*) FILTER (WHERE f.expected IS DISTINCT FROM ' + case + ')'
             ' FROM unnest(%s::numeric[],%s::numeric[],%s::int[]) AS f(free,n,expected)'
             ' CROSS JOIN (SELECT 1::integer changed) s')
    columns = tuple(map(list, zip(*probes)))
    if not probes or db.execute(query, columns).fetchone() != (len(probes), 0):
        raise RuntimeError('row-day-policy')
    # A second consecutive missed send leaves no headroom for even a
    # millisecond of network latency at the five-minute boundary.
    if (retry['held'] or twice['held'] or retry['maxSlotSeconds'] != 240
            or twice['maxSlotSeconds'] != 300):
        raise RuntimeError('row-day-missed')
    if any(r['held'] or r['maxSlotSeconds'] != 180
           for r in [steady, *(promoted[str(k)] for k in range(60, 68))]):
        raise RuntimeError('row-day-cadence')
    if (steady['aiMargin'] < 0 or promoted['60']['aiMargin'] < 0
            or promoted['65']['aiMargin'] >= 0 or not promoted['68']['held']
            or excess['held'] != 465 or whole['held'] <= excess['held']):
        raise RuntimeError('row-day-limit')
    return dict(minutes=1440, cap=CAP, sqlCases=len(probes), fullImage=whole, steady=steady,
                conversionKiB=promoted, missedOnce=retry, missedTwice=twice,
                sustained100KiB=excess)
