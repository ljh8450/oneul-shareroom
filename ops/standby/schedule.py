"""Run one local backup scheduling tick. No daemon or credential management."""
import datetime as dt
import json
import os
from pathlib import Path
import re
import signal
import sys
import tempfile
import time

import archive
from archive import require


def save(path, state):
    fd, name = tempfile.mkstemp(dir=path.parent)
    temp = Path(name)
    try:
        with os.fdopen(fd, 'w') as stream:
            json.dump(state, stream)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp, path)
        archive.sync_dir(path.parent)
    finally:
        temp.unlink(missing_ok=True)


def positive(value):
    require(type(value) is int and value > 0, 'limit')
    return value


def month(now):
    return dt.datetime.fromtimestamp(now, dt.UTC).strftime('%Y-%m')


def keep_daily_pin(root, bundle, pin):
    """Keep one private, write-once replay receipt per date, apart from the archive."""
    require(re.fullmatch(r'segments-[0-9]{8}T[0-9]{6}Z-[a-f0-9]{24}', bundle)
            and re.fullmatch('[a-f0-9]{64}', pin), 'segment-pin')
    path = root / (bundle + '.sha256')
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'wb') as out:
        out.write((pin + '\n').encode('ascii'))
        out.flush()
        os.fsync(out.fileno())
    archive.private(archive.external(path))
    archive.sync_dir(root)


def integrity(store, bundle, ledger, pin=None):
    """Check local ciphertext only. Never give the recurring job a decryption key."""
    segmented = not ledger and bundle.startswith('segments-')
    prefix = 'segments-' if segmented else archive.prefix(ledger)
    require(re.fullmatch(prefix + r'[0-9]{8}T[0-9]{6}Z-[a-f0-9]{24}', bundle), 'state')
    name = 'segments.zip' if segmented else archive.CIPHER
    try:
        path = archive.external(store / bundle)
        data = archive.external(path / name)
        manifest = archive.external(path / archive.CHECKSUM)
        if not data.is_file() or not manifest.is_file() or not data.stat().st_size:
            return 'invalid'
        if os.name == 'nt':
            archive.windows_private(path, data, manifest)
        else:
            archive.private(path)
        with data.open('rb') as source:
            _, expected = archive.digest(source, data.stat().st_size)
        if segmented:
            if expected[:64].decode('ascii') != pin:
                return 'invalid'
            expected = expected[:64] + b'  segments.zip\n'
        with manifest.open('rb') as source:
            if source.read(len(expected) + 1) != expected:
                return 'invalid'
    except FileNotFoundError:
        return 'missing'
    return 'ok'


def load_config(config):
    config = archive.external(config)
    if os.name == 'nt':
        archive.windows_private(config.parent, config)
    else:
        archive.private(config)
    raw = config.read_bytes()
    cfg = json.loads(raw.decode('utf8'))
    root, full, ledger = dirs = [archive.external(Path(cfg[key])) for key in
                                ('state_dir', 'full_store', 'ledger_store')]
    for path in dirs:
        archive.private(path)
        require(path.is_dir() and not config.is_relative_to(path), 'location')
        require(sum(path.is_relative_to(other) for other in dirs) == 1, 'nested')
    return config, raw, cfg, dirs


def jobs_for(cfg, full, ledger):
    minutes = positive(cfg.get('ledger_minutes', 5))
    require(minutes >= 5 and 1440 % minutes == 0, 'interval')
    return {'ledger': (ledger, minutes * 60, positive(cfg['ledger_max_bytes'])),
            'full': (full, 86400, positive(cfg['full_max_bytes']))}


def reservation(name, limit, ledger_floor):
    return max(2 * limit, ledger_floor) if name == 'ledger' else 2 * limit


def tick(config, action):
    require(action in ('init', 'run', 'status'), 'action')
    config, raw, cfg, (root, full, ledger) = load_config(config)
    recipient = Path(cfg['recipient_file'])
    if action == 'init':
        for store in (full, ledger):
            archive.keyfile(recipient, store)
            archive.source_env(store)
    budget = positive(cfg['allocated_bytes'])
    ledger_floor = positive(cfg.get('ledger_reserve_bytes', 1))
    segmented = 'segments' in cfg
    if segmented and action == 'init':
        import daily_segments
        daily_segments.seed_check(full, cfg['segments'])
        require(1024 * 1024 <= positive(cfg['full_max_bytes']) <= daily_segments.MAX_TOTAL, 'limit')
    jobs = jobs_for(cfg, full, ledger)
    with archive.publishing(root):
        # An activation may have won the lock after this process read the old settings.
        require(config.read_bytes() == raw, 'config-changed')
        path = root / 'schedule-state.json'
        require(not path.is_symlink(), 'state')
        if action == 'init':
            require(not path.exists(), 'already-initialized')
            state = dict(seen=0, month=cfg['month'], reserved=0,
                         jobs={name: dict(attempt=0, success=0, result='never') for name in jobs})
        else:
            require(path.is_file(), 'not-initialized')
            archive.private(archive.external(path))
            state = json.loads(path.read_text(encoding='utf8'))
        now = int(time.time())
        require(now >= state['seen'], 'clock-reversed')
        require(cfg['month'] == month(now) >= state['month'], 'review-month')
        if state['month'] != cfg['month']:
            state.update(month=cfg['month'], reserved=0)
        require(type(state['reserved']) is int and state['reserved'] >= 0, 'state')
        state['seen'] = now

        def health():
            report = {}
            for name, (store, period, _) in jobs.items():
                record = state['jobs'][name]
                at = record['success']
                require(0 <= at <= record['attempt'] <= state['seen'], 'state')
                freshness = (integrity(store, record['bundle'], name == 'ledger', record.get('segment_sha256'))
                             if at else 'missing')
                if freshness == 'ok':
                    freshness = 'stale' if now - at > period else 'recent'
                report[name] = dict(freshness=freshness, ageSeconds=now - at if at else None,
                                    lastAttempt=record['result'])
                if name == 'full' and segmented and 'counts' in record:
                    counts = record['counts']
                    report[name].update({k: counts[k] for k in
                                         ('plannedCopyBytes', 'copyBytes', 'allCopyBytes', 'storedBytes')})
            return report

        before = health()
        save(path, state)
        if action == 'run':
            for name, (store, period, limit) in jobs.items():
                record = state['jobs'][name]
                if record['attempt'] // period == now // period:
                    continue
                # Record intent and retain the entire reservation even after an ambiguous failure.
                record.update(attempt=now, result='budget')
                charge = reservation(name, limit, ledger_floor)
                if charge <= budget - state['reserved']:
                    state['reserved'] += charge
                    record['result'] = 'unknown'
                    save(path, state)
                    try:
                        pin = None
                        if name == 'full' and segmented:
                            import daily_segments
                            require(1024 * 1024 <= limit <= daily_segments.MAX_TOTAL, 'limit')
                            previous = None
                            if record.get('bundle', '').startswith('segments-'):
                                require(before[name]['freshness'] in ('recent', 'stale'), 'previous')
                                previous = record['bundle'], record['segment_sha256']
                            target, pin, stats = daily_segments.publish(
                                store, recipient, cfg['segments'], limit, previous)
                        else:
                            _, target = archive.publish(store, recipient, limit, name == 'ledger')
                        require(integrity(store, target.name, name == 'ledger', pin) == 'ok', 'checksum')
                        if pin:
                            keep_daily_pin(root, target.name, pin)
                    except Exception:
                        record['result'] = 'failed'
                    else:
                        record.update(success=now, result='ok', bundle=target.name)
                        if pin:
                            record.update(segment_sha256=pin, counts=stats)
                        else:
                            record.pop('segment_sha256', None)
                            record.pop('counts', None)
                    finished = int(time.time())
                    require(finished >= now, 'clock-reversed')
                    now = finished
                    state['seen'] = now
                save(path, state)
                require(month(now) == cfg['month'], 'review-month')
        after = health()
        left = budget - state['reserved']
        status = 'ok'
        if any(row['freshness'] != 'recent' for row in after.values()):
            status = 'attention'
        if segmented and 'counts' in state['jobs']['full']:
            counts = state['jobs']['full']['counts']
            if (5 * counts['plannedCopyBytes'] >= 4 * cfg['full_max_bytes']
                    or 5 * counts['storedBytes'] >= 4 * cfg['segments']['max_snapshot_bytes']):
                after['full']['capacityWarning'] = True
                status = 'attention'
        if left < 0 or any(row['lastAttempt'] not in ('ok', 'never') for row in after.values()):
            status = 'failed'
        return dict(status=status, before=before, after=after, remainingReservedBudgetBytes=left,
                    productionAcceptance='unassessed')


def main():
    parser = archive.Parser(description=__doc__, allow_abbrev=False)
    parser.add_argument('action', choices=('init', 'run', 'status'))
    parser.add_argument('--config', type=Path, required=True)
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, archive.interrupt)
    try:
        require(sys.platform in ('linux', 'win32'), 'platform')
        report = tick(args.config, args.action)
    except (KeyboardInterrupt, Exception) as error:
        reason = str(error) if isinstance(error, archive.Refused) else 'configuration-or-storage'
        report = dict(status='failed', reason=reason)
    print(json.dumps(report))
    return {'ok': 0, 'attention': 2, 'failed': 1}[report['status']]


if __name__ == '__main__':
    sys.exit(main())
