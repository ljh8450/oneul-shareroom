"""Accelerate a day of successful commits, plus one lost dispatch and overload.

Use dispatch's actual SQL decision expression. Charge per snapshot, with
pending changes coalesced until the next success. This is a cost model,
not elapsed observation, a packet meter or an end-to-end RPO measurement.
"""
from pathlib import Path


CAP, BASE, HOLD, AI_HOLD = 33554432, 16384, 376832, 1163264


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
        if minute == lost:
            retry = True
            continue
        reservation = AI_HOLD if pending > HOLD else HOLD if pending else BASE
        if room < reservation:
            # One attempted reserve can spend the base fee. Subsequent
            # budget holds are not charged or credited as successes.
            used += min(BASE, room)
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
        # changes every 112 minutes. Repeated changes affect the same tables.
        return 448 * 1024 if t % 112 == 85 else 61440 if 86 <= t % 112 <= 105 else 0

    def hot(_):
        return 61440

    results = dict(
        previous=_day(lambda *args: 1, hot),
        quiet=_day(cadence, lambda _: 0),
        observedRate=_day(cadence, lambda _: 54294),
        hot=_day(cadence, hot),
        mixed=_day(cadence, mixed),
        retry=_day(cadence, hot, lost=3),
        overload=_day(cadence, lambda _: 100 * 1024),
    )
    for label, r in results.items():
        expected_hold = label in ('previous', 'overload')
        if r['used'] > CAP or bool(r['held']) != expected_hold:
            raise RuntimeError('day-budget-' + label)
        if not expected_hold and (r['maxSlotSeconds'] > (240 if label == 'retry' else 180)
                                  or r['commits'] + r['waits'] + int(label == 'retry') != 1440):
            raise RuntimeError('day-ticks-' + label)
    if (results['quiet']['commits'] != 1440 or results['retry']['maxSlotSeconds'] != 240
            or results['hot']['used'] > CAP - AI_HOLD or not results['hot']['waits']):
        raise RuntimeError('day-boundary')
    return results
