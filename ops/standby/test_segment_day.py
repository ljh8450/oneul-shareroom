"""Accelerated 32 MiB windows for the optional segment pacing policy.

A start minute is relative to the quota renewal, not local midnight. Charge the
actual pending batch, including newly appended history. Never coalesce distinct
messages by taking the largest single-minute payload. This is a ledger model,
not a wall-clock delay measurement or a prediction of external network costs.
"""
from pathlib import Path

from test_paced_day import BASE, CAP, EXTRA, HOLD, AI_HOLD


def measured(receipts):
    """Map batch sizes to successful pg_meter.measure receipts. Refuse undercharges.

    Use the next sampled size and a cumulative maximum for intermediate counts.
    This is a sensitivity scenario; compression and unrelated writes can vary.
    """
    if not receipts:
        raise ValueError('segment-meter-missing-batch')
    levels = []
    for count, sample in sorted(receipts.items()):
        source, dest, total, charged = (sample[k] for k in
                                       ('sourceBytes', 'destBytes', 'totalBytes', 'chargedBytes'))
        if not (all(type(i) is int and i > 0 for i in (count, source, dest, total, charged))
                and source + dest == total <= charged and BASE <= charged <= HOLD):
            raise ValueError('segment-meter')
        levels.append((count, max(charged, levels[-1][1] if levels else 0)))

    def charge(count, minute):
        for maximum, cost in levels:
            if count <= maximum:
                return cost
        raise ValueError('segment-meter-missing-batch')

    return charge


def _check_meter():
    # Synthetic counters exercise the adapter, not the transfer estimate.
    sample = dict(sourceBytes=10000, destBytes=6384, totalBytes=BASE, chargedBytes=BASE + 100)
    charge = measured({80: sample, 240: dict(sample, chargedBytes=BASE),
                       400: dict(sample, chargedBytes=HOLD)})
    if [charge(n, 0) for n in (80, 81, 240, 241, 400)] != [BASE + 100] * 3 + [HOLD, HOLD]:
        raise AssertionError('segment-meter-rounding')
    invalid = [
        lambda: measured({}),
        lambda: charge(401, 0),
        lambda: measured({80: dict(sample, sourceBytes=9999)}),
        lambda: measured({80: dict(sample, chargedBytes=HOLD + 1)}),
        lambda: measured({80: dict(sample, chargedBytes=BASE + 0.5)}),
        lambda: measured({80: dict(sample, sourceBytes=10001, totalBytes=BASE + 1,
                                  chargedBytes=BASE)}),
    ]
    for check in invalid:
        try:
            check()
        except ValueError:
            continue
        raise AssertionError('segment-meter-accepted')
    return len(invalid) + 1


def _interval(free, left, changed, legacy):
    if not legacy:
        return 2 if changed == 0 and free >= ((left + 1) // 2) * BASE + AI_HOLD else 3
    slots = (free - AI_HOLD) // 61440
    if slots >= left or (changed == 0 and 3 * slots >= left):
        return 1
    return 2 if 2 * slots >= left else 3


def simulate(start, charge, *, profile='smooth', legacy=False, lost=(), _probes=None):
    """Two repeated quota windows plus the next success to check end-of-day gaps.

    charge(pending_messages, minute_in_window) returns the FULL debited bytes
    for a successful ordinary change. A lost minute models missed dispatch, so
    the next minute bypasses intentional waits. No failed delivery is credited.
    """
    if type(start) is not int or not 0 <= start <= 1260 or profile not in ('smooth', 'burst', 'split'):
        raise ValueError('segment-profile')
    used = [0, 0, 0]
    commits = changed_calls = waits = pending = gap = peak = missed = applied = 0
    last = -1
    changed = 0
    for t in range(2884):
        window, minute = divmod(t, 1440)
        elapsed = minute - start
        if window < 2 and 0 <= elapsed < 180:
            if profile == 'smooth':
                pending += 80
            elif profile == 'burst':
                pending += 400 if elapsed % 5 == 0 else 0
            elif elapsed % 5 < 2:
                pending += 200
        free, left = CAP - used[window], 1440 - minute
        interval = _interval(free, left, changed, legacy)
        if _probes is not None:
            _probes.add((legacy, free, left, changed, interval))
        if t in lost:
            missed += 1
            continue
        if t and t - 1 not in lost and t - last < interval:
            waits += 1
            continue
        cost = charge(pending, minute) if pending else BASE
        if type(cost) is not int or not BASE <= cost <= HOLD:
            raise ValueError('segment-cost')
        reservation = HOLD if pending else BASE
        if free < reservation:
            # Fail the scenario at the first refused reservation. An actual attempt
            # retains each successful preliminary debit and cannot advance the image.
            used[window] += (BASE if free >= BASE else 0) + (EXTRA if free >= BASE + EXTRA else 0)
            return dict(held=True, heldAt=t, used=max(used), pending=pending)
        if window < 2:
            used[window] += cost
            commits += 1
            changed_calls += int(pending > 0)
        gap = max(gap, t - last)
        last, changed = t, int(pending > 0)
        peak = max(peak, pending)
        applied += pending
        pending = 0
        if window == 2:
            # Also bound the debit if a late burst is captured in the following window.
            used[window] = cost
            break
    if applied != 28800 or pending or last < 2880 or commits + waits + missed != last:
        raise AssertionError('segment-day-coverage')
    return dict(held=False, used=max(used), byDay=used[:2], left=CAP-max(used),
                maxSlotSeconds=60*gap, maxPending=peak, applied=applied, changedCalls=changed_calls,
                commits=commits, missed=missed, nextDebit=used[2])


def _compare_policy(db, probes):
    # Re-evaluate every simulated decision using both actual SQL expressions.
    for old, name, start in [(True, 'cloud-pacing.sql', 'CASE WHEN f.free'),
                             (False, 'cloud-segment-pacing.sql', 'CASE WHEN s.changed=0')]:
        sql = Path(__file__).with_name(name).read_text(encoding='utf8')
        first = sql.index(start)
        case = sql[first:sql.index('ELSE 3 END', first) + len('ELSE 3 END')]
        samples = [row[1:] for row in probes if row[0] == old]
        query = ('SELECT bool_and((' + case + ')=f.expected) FROM '
                 'unnest(%s::numeric[],%s::numeric[],%s::integer[],%s::integer[]) '
                 'f(free,n,c,expected) CROSS JOIN LATERAL (SELECT f.c AS changed) s')
        if db.execute(query, tuple(map(list, zip(*samples)))).fetchone() != (True,):
            raise AssertionError('segment-day-policy')


def exercise(db):
    # Scenario assumptions, not metered values. Each changed capture includes
    # one 26,000-byte inbox and the complete 96 KiB overhead allowance.
    def priced(count, minute):
        return BASE + EXTRA + 26000 + 430 * count
    probes, results = set(), {}
    for profile in ('smooth', 'burst', 'split'):
        for start in (0, 630, 1260):
            key = f'{profile}{start}'
            after = simulate(start, priced, profile=profile, _probes=probes)
            before = simulate(start, priced, profile=profile, legacy=True, _probes=probes)
            if (after['held'] or after['left'] < AI_HOLD or after['maxSlotSeconds'] > 180
                    or after['maxPending'] > 400 or before['used'] > CAP):
                raise AssertionError('segment-day-' + key)
            results[key] = dict(previousHeld=before['held'], used=after['used'],
                                maxSlotSeconds=after['maxSlotSeconds'])
    if not results['smooth1260']['previousHeld']:
        raise AssertionError('expected-late-burst-risk')
    missed = simulate(0, priced, lost=(3,), _probes=probes)
    if missed['held'] or missed['maxSlotSeconds'] != 240 or missed['maxPending'] != 320:
        raise AssertionError('segment-retry')
    # Repeatedly missed scheduler minutes force immediate retries instead of pacing.
    overload = simulate(1260, lambda count, minute: HOLD, lost=range(1261, 1440, 2), _probes=probes)
    if not overload['held'] or overload['used'] > CAP:
        raise AssertionError('segment-overload')
    _compare_policy(db, probes)
    return dict(scenarios=results, meterChecks=_check_meter(), missedSeconds=missed['maxSlotSeconds'],
                overloadHeld=overload['held'], decisions=len(probes))
