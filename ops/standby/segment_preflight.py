"""Offline change control for an already initialized, single-host archive schedule."""
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import sys
import tempfile
import time
from contextlib import ExitStack

import archive
import schedule
from archive import require

ACTIONS = ('check', 'activate', 'check-rollback', 'rollback')
FIELDS = {'month', 'allocated_bytes', 'config_sha256', 'recipient_sha256', 'segments',
          'full_max_bytes', 'first_copy_estimate_bytes', 'rollback_estimate_bytes', 'min_free_bytes'}


def _unique(items):
    result = {}
    for k, value in items:
        require(k not in result, 'duplicate-field')
        result[k] = value
    return result


def _decode(raw):
    value = json.loads(raw.decode('utf8'), object_pairs_hook=_unique)
    require(type(value) is dict, 'document')
    return value


def _private_bytes(path):
    checked = archive.external(path)
    archive.private(checked)
    info = checked.stat()
    require(checked.is_file() and info.st_nlink == 1 and 0 < info.st_size <= 65536, 'document')
    return checked.read_bytes()


def _sha(raw):
    return hashlib.sha256(raw).hexdigest()


def _settings(original, cfg, plan, rollback):
    require(set(plan) == FIELDS and 'segments' not in original, 'plan')
    for field in ('config_sha256', 'recipient_sha256'):
        require(re.fullmatch('[0-9a-f]{64}', plan[field]), 'plan')
    require(schedule.positive(cfg['allocated_bytes']) == schedule.positive(plan['allocated_bytes'])
            and cfg['month'] == plan['month'], 'allocation')
    # On a later rollback only carry over the separately reviewed month and allocation.
    baseline = dict(original, month=cfg['month'], allocated_bytes=cfg['allocated_bytes'])
    proposed = dict(baseline, full_max_bytes=plan['full_max_bytes'], segments=plan['segments'])
    require(json.dumps(cfg, sort_keys=True, allow_nan=False) ==
            json.dumps(proposed if rollback else baseline, sort_keys=True, allow_nan=False), 'config-changed')
    first = schedule.positive(plan['first_copy_estimate_bytes'])
    fallback = schedule.positive(plan['rollback_estimate_bytes'])
    require(fallback <= schedule.positive(baseline['full_max_bytes']), 'rollback-size')
    require(first <= schedule.positive(proposed['full_max_bytes'])
            <= schedule.positive(proposed['segments']['max_snapshot_bytes']), 'first-copy-size')
    return baseline, proposed


def _tools(rollback):
    archive.version('pg_dump')
    require(shutil.which(archive.executable('age')), 'tool')
    if not rollback:
        # Lazy imports: losing an optional driver must not prevent a return to pg_dump.
        try:
            import daily_segments
            import sync_lab
        except ImportError:
            raise archive.Refused('dependencies') from None
        require(sync_lab.psycopg and daily_segments.sync.TABLES, 'dependencies')


def _materials(root, full, ledger, cfg, plan, rollback):
    recipient = archive.keyfile(Path(cfg['recipient_file']), full)
    require(not recipient.is_relative_to(ledger) and not recipient.is_relative_to(root)
            and _sha(recipient.read_bytes()) == plan['recipient_sha256'], 'recipient-changed')
    _tools(rollback)
    if not rollback:
        import daily_segments
        daily_segments.seed_check(full, plan['segments'])
        require(1024 * 1024 <= plan['full_max_bytes'] <= daily_segments.MAX_TOTAL, 'limit')
        # The synthetic probe checks the pinned public recipient, not a private identity.
        daily_segments.encrypt(b'archive preflight', recipient)


def _remaining(root, name, job, state, now, end, rollback):
    store, period, _ = job
    record = state['jobs'][name]
    success, attempt = record['success'], record['attempt']
    require(type(success) is type(attempt) is int and 0 < success <= attempt <= state['seen'], 'state')
    if rollback and name == 'full' and record['result'] in ('failed', 'budget'):
        # A known failed first attempt still consumes this slot. Never undo an unknown outcome.
        require(success < attempt, 'state')
    else:
        require(record['result'] == 'ok' and success == attempt and now - success <= period, 'stale')
    bundle = record['bundle']
    pin = record.get('segment_sha256')
    require(schedule.integrity(store, bundle, name == 'ledger', pin) == 'ok', 'integrity')
    if bundle.startswith('segments-'):
        require(rollback and _private_bytes(root / (bundle + '.sha256')) == (pin + '\n').encode('ascii'),
                'segment-pin')
    else:
        require(pin is None and 'counts' not in record, 'state')
    first = max(now // period, attempt // period + 1)
    slots = end // period - first
    return slots, max(now, first * period) if slots else None


def _space(dirs, config, slots, ledger_max, snapshot, margin):
    root, full, ledger = dirs
    volumes = {}
    # Charge every retained bundle through UTC month end. Include directory, checksum
    # and receipt overhead and reserve headroom once per distinct local volume.
    for path, size in ((full, slots['full'] * (snapshot + 65536)),
                       (ledger, slots['ledger'] * (ledger_max + 65536)),
                       (root, slots['full'] * 65536 + 1048576), (config.parent, 1048576)):
        volume = path.stat().st_dev
        free, used = volumes.get(volume, (shutil.disk_usage(path).free, 0))
        volumes[volume] = free, used + size
    spare = min(free - used for free, used in volumes.values())
    require(spare >= schedule.positive(margin), 'disk-space')
    return spare


def _budget(dirs, config, state, baseline, proposed, plan, now, rollback):
    root, full, ledger = dirs
    require(plan['month'] == schedule.month(now) == state['month'], 'review-month')
    require(type(state['seen']) is int and 0 < state['seen'] <= now, 'clock-reversed')
    require(set(state['jobs']) == {'full', 'ledger'}, 'state')
    reserved = state['reserved']
    budget = plan['allocated_bytes']
    require(type(reserved) is int and 0 <= reserved <= budget, 'state')
    date = dt.datetime.fromtimestamp(now, dt.UTC)
    end = int((date.replace(day=1, hour=0, minute=0, second=0) + dt.timedelta(days=32))
              .replace(day=1).timestamp())
    jobs = schedule.jobs_for(proposed, full, ledger)
    floor = schedule.positive(proposed.get('ledger_reserve_bytes', 1))
    slots, starts = {}, {}
    for name, job in jobs.items():
        slots[name], starts[name] = _remaining(root, name, job, state, now, end, rollback)
    # Even the latest attempts place a lower bound on a valid monthly reservation.
    # A failed publish is charged, a known refusal for lack of budget is not.
    minimum = 0
    for name, record in state['jobs'].items():
        if record['result'] != 'budget' and schedule.month(record['attempt']) == plan['month']:
            used_segments = record['bundle'].startswith('segments-') or record['result'] == 'failed'
            cfg = proposed if used_segments else baseline
            minimum += schedule.reservation(name, cfg[name + '_max_bytes'], floor)
    require(minimum <= reserved, 'reservation')
    require(slots['full'] or rollback, 'no-full-slot')
    ledger_cost = slots['ledger'] * schedule.reservation('ledger', proposed['ledger_max_bytes'], floor)

    def total(cfg):
        return ledger_cost + slots['full'] * schedule.reservation('full', cfg['full_max_bytes'], floor)

    target, fallback = total(proposed), total(baseline)
    required = fallback if rollback else max(target, fallback)
    require(required <= budget - reserved, 'month-budget')
    snapshot = baseline['full_max_bytes']
    if not rollback:
        snapshot = max(snapshot, proposed['segments']['max_snapshot_bytes'])
    free = _space(dirs, config, slots, proposed['ledger_max_bytes'], snapshot, plan['min_free_bytes'])
    return dict(month=plan['month'], reservedBytes=reserved, remainingReservedBudgetBytes=budget-reserved,
                remainingSlots=slots, nextEligibleEpoch=starts,
                plannedReservationBytes=fallback if rollback else target, rollbackReservationBytes=fallback,
                marginBytes=budget - reserved - required, minimumProjectedFreeBytes=free,
                lastFullIsSegmented=state['jobs']['full']['bundle'].startswith('segments-'))


def _publish(config, original, raw, updated, recheck):
    if not os.path.lexists(original):
        # Exclusive, immutable baseline. Never overwrite a previous rollback receipt.
        fd = os.open(original, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, 'wb') as out:
            out.write(raw)
            out.flush()
            os.fsync(out.fileno())
        archive.sync_dir(config.parent)
    require(_private_bytes(original) == raw, 'baseline')
    fd, name = tempfile.mkstemp(dir=config.parent)
    temp = Path(name)
    try:
        with os.fdopen(fd, 'wb') as out:
            out.write(updated)
            out.flush()
            os.fsync(out.fileno())
        require(_private_bytes(temp) == updated, 'staging')
        recheck()
        os.replace(temp, config)
        archive.sync_dir(config.parent)
    finally:
        temp.unlink(missing_ok=True)


def change(action, config, plan_file):
    require(action in ACTIONS, 'action')
    rollback = action in ('check-rollback', 'rollback')
    commit = action in ('activate', 'rollback')
    config, current, cfg, dirs = schedule.load_config(config)
    root, full, ledger = dirs
    archive.private(config.parent)
    plan_file = archive.external(plan_file)
    require(plan_file.parent == config.parent and plan_file != config, 'plan-location')
    plan_bytes = _private_bytes(plan_file)
    plan = _decode(plan_bytes)
    require(_decode(current) == cfg and re.fullmatch('[0-9a-f]{64}', plan['config_sha256']), 'plan')
    original = config.with_name(config.name + '.before-segments-' + plan['config_sha256'])
    require(original != plan_file, 'plan-location')
    state_file = root / 'schedule-state.json'
    with ExitStack() as stack:
        if commit:
            for directory in dirs:
                stack.enter_context(archive.publishing(directory))
        else:
            require(all(not os.path.lexists(d / '.archive-running') for d in dirs), 'busy')
        now = int(time.time())
        state_raw = _private_bytes(state_file)
        raw = _private_bytes(original) if rollback else current
        require(_sha(raw) == plan['config_sha256'], 'baseline')
        if os.path.lexists(original):
            require(_private_bytes(original) == raw, 'baseline')
        base = _decode(raw)
        baseline, proposed = _settings(base, cfg, plan, rollback)
        report = _budget(dirs, config, _decode(state_raw), baseline, proposed, plan, now, rollback)
        _materials(root, full, ledger, cfg, plan, rollback)
        updated = baseline if rollback else proposed
        output = raw if updated == base else json.dumps(updated, ensure_ascii=False, allow_nan=False).encode()
        def recheck():
            # Re-read just before the atomic swap, including after Windows ACL checks.
            require(_private_bytes(config) == current and _private_bytes(plan_file) == plan_bytes
                    and _private_bytes(state_file) == state_raw, 'input-changed')
            finished = int(time.time())
            period = schedule.jobs_for(cfg, full, ledger)['ledger'][1]
            require(finished >= now and finished // period == now // period, 'time-changed')

        if commit:
            _publish(config, original, raw, output, recheck)
        else:
            recheck()
        return dict(status='ok', changed=commit, target='full' if rollback else 'segments',
                    productionAcceptance='unassessed', **report)


def main():
    parser = archive.Parser(description=__doc__, allow_abbrev=False)
    parser.add_argument('action', choices=ACTIONS)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--plan', type=Path, required=True)
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, archive.interrupt)
    try:
        require(sys.platform in ('linux', 'win32'), 'platform')
        report = change(args.action, args.config, args.plan)
    except (Exception, KeyboardInterrupt) as error:
        reason = str(error) if isinstance(error, archive.Refused) else 'configuration-or-storage'
        report = dict(status='failed', reason=reason)
    print(json.dumps(report))
    return 0 if report['status'] == 'ok' else 1


if __name__ == '__main__':
    sys.exit(main())
