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


def present(store, bundle, ledger):
    require(re.fullmatch(archive.prefix(ledger) + r'[0-9]{8}T[0-9]{6}Z-[a-f0-9]{24}', bundle), 'state')
    try:
        path = archive.external(store / bundle)
        for filename in (archive.CIPHER, archive.CHECKSUM):
            file = archive.external(path / filename)
            if not file.is_file() or not file.stat().st_size:
                return False
    except FileNotFoundError:
        return False
    return True


def tick(config, action):
    require(action in ('init', 'run', 'status'), 'action')
    config = archive.external(config)
    if os.name == 'nt':
        archive.windows_private(config.parent, config)
    else:
        archive.private(config)
    cfg = json.loads(config.read_text(encoding='utf8'))
    root, full, ledger = dirs = [archive.external(Path(cfg[key])) for key in
                                ('state_dir', 'full_store', 'ledger_store')]
    for path in dirs:
        archive.private(path)
        require(path.is_dir() and not config.is_relative_to(path), 'location')
        require(sum(path.is_relative_to(other) for other in dirs) == 1, 'nested')
    recipient = Path(cfg['recipient_file'])
    if action == 'init':
        for store in (full, ledger):
            archive.keyfile(recipient, store)
            archive.source_env(store)
    minutes = positive(cfg.get('ledger_minutes', 5))
    require(minutes >= 5 and 1440 % minutes == 0, 'interval')
    budget = positive(cfg['allocated_bytes'])
    jobs = {'ledger': (ledger, minutes * 60, positive(cfg['ledger_max_bytes'])),
            'full': (full, 86400, positive(cfg['full_max_bytes']))}
    with archive.publishing(root):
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
                if not at or not present(store, record['bundle'], name == 'ledger'):
                    freshness = 'missing'
                else:
                    freshness = 'stale' if now - at > period else 'recent'
                report[name] = dict(freshness=freshness, ageSeconds=now - at if at else None,
                                    lastAttempt=record['result'])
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
                charge = 2 * limit
                if charge <= budget - state['reserved']:
                    state['reserved'] += charge
                    record['result'] = 'unknown'
                    save(path, state)
                    try:
                        _, target = archive.publish(store, recipient, limit, name == 'ledger')
                    except Exception:
                        record['result'] = 'failed'
                    else:
                        record.update(success=now, result='ok', bundle=target.name)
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
