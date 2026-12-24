"""Accelerate a day of successful commits, plus one lost dispatch and overload.

Use dispatch's actual SQL decision expression. Charge per snapshot, with
pending changes coalesced until the next success. This is a cost model,
not elapsed observation, a packet meter or an end-to-end RPO measurement.
"""
from pathlib import Path

from test_cloud_cost import AI, BASE, DAILY, EXTRA, NORMAL, simulate


CAP, HOLD, AI_HOLD = DAILY, BASE + EXTRA + NORMAL, BASE + EXTRA + AI
# Frozen local PG17 meter (V48) for stable comparisons across compressed runs.
SMALL_CHARGE, AI_CHARGE = 46962, 573604


def _day(every, load, lost=None):
    used = commits = paced = held = pending = gap = 0
    last, changed = -1, 0
    retry = False
    for minute in range(1440):
        pending = max(pending, load(minute))
        room = CAP - used
        age = minute - last
        if minute and not retry and age < 3 and age < every(room, 1440 - minute, changed):
            paced += 1
            continue
        if minute == lost or (isinstance(lost, tuple) and minute in lost):
            retry = True
            continue
        reservation = AI_HOLD if pending == AI_CHARGE else HOLD if pending else BASE
        if room < reservation:
            # The initial fee and then the header are separate debits.
            # A failed payload reservation refunds neither. Subsequent
            # budget holds are not charged or credited as successes.
            if room >= BASE:
                used += BASE
                if room >= BASE + EXTRA:
                    used += EXTRA
            held = 1440 - minute
            break
        used += pending or BASE
        commits += 1
        gap = max(gap, age)
        last, changed, pending, retry = minute, int(pending > 0), 0, False
    return dict(commits=commits, waits=paced, held=held, used=used,
                maxSlotSeconds=max(gap, 1440 - last) * 60)


def check_day(db):
    sql = Path(__file__).with_name('cloud-pacing.sql').read_text(encoding='utf8')
    case = 'CASE WHEN f.free' + sql.split('CASE WHEN f.free')[1].split('ELSE 3 END')[0] + 'ELSE 3 END'
    query = ('SELECT ' + case + ' FROM (SELECT %s::numeric free,%s::numeric n) f,'
             ' (SELECT %s::integer changed) s')

    def cadence(room, left, changed):
        return db.execute(query, (room, left, changed), prepare=True).fetchone()[0]

    def mixed(t):
        # One large AI rewrite plus 20 minutes of concentrated ordinary
        # changes every 112 minutes. The AI charge includes the overhead.
        return AI_CHARGE if t % 112 == 85 else 61440 if 86 <= t % 112 <= 105 else 0

    def hot(_):
        return 61440

    def concentrated(t):
        # Replay the prior 12 x 20 burst profile. Use a measured charge,
        # including overhead, rather than just the source payload size.
        if t >= 112 * 12:
            return 0
        return AI_CHARGE if t % 112 == 0 else SMALL_CHARGE if 85 <= t % 112 < 105 else 0

    def fixed(*_):
        return 1

    results = dict(
        burstBefore=_day(fixed, concentrated),
        burstAfter=_day(cadence, concentrated),
        mixedBefore=_day(fixed, mixed),
        typicalBefore=_day(fixed, lambda _: 57344),
        typicalAfter=_day(cadence, lambda _: 57344),
        previous=_day(fixed, hot),
        quiet=_day(cadence, lambda _: 0),
        observedRate=_day(cadence, lambda _: 54294),
        hot=_day(cadence, hot),
        mixed=_day(cadence, mixed),
        retry=_day(cadence, hot, lost=3),
        overload=_day(cadence, lambda _: 100 * 1024),
    )
    reference = simulate(SMALL_CHARGE, AI_CHARGE, groups=12, jobs=12, burst=20)
    burst = results['burstBefore']
    if (reference['left'] != CAP - burst['used'] or reference['committed'] != burst['commits']
            or reference['toNextWindowSeconds'] != burst['maxSlotSeconds']):
        raise RuntimeError('day-reference')
    for label, r in results.items():
        expected_hold = label.endswith('Before') or label in ('previous', 'overload')
        if r['used'] > CAP or bool(r['held']) != expected_hold:
            raise RuntimeError('day-budget-' + label)
        if not expected_hold and (r['maxSlotSeconds'] > (240 if label == 'retry' else 180)
                                  or r['commits'] + r['waits'] + int(label == 'retry') != 1440):
            raise RuntimeError('day-ticks-' + label)
    if (results['quiet']['commits'] != 1440 or results['retry']['maxSlotSeconds'] != 240
            or results['hot']['used'] > CAP - AI_HOLD or not results['hot']['waits']):
        raise RuntimeError('day-boundary')
    return results
