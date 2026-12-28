"""Read-only daily snapshots. The backup host needs only the age recipient."""
import datetime as dt
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib
from contextlib import contextmanager, nullcontext

import archive
from archive import require
import cipher_sync as sync

# All interpolated identifiers are from the pinned table inventory.
DATED = ('write_requests', 'friend_chat_messages', 'team_chat_messages',
         'meeting_chat_messages', 'file_assets')
DAY = "(r.created_at AT TIME ZONE 'UTC')::date - date '1970-01-01'"
MAX_PARTS = 2048
MAX_PART = 32 * 1024 * 1024
MAX_TOTAL = 384 * 1024 * 1024
MAX_HEAD = 1024 * 1024
NAME = 'segments.zip'
HEAD = 'manifest.age'
PATTERN = r'segments-[0-9]{8}T[0-9]{6}Z-[a-f0-9]{24}'
EMPTY = sync.digest(b'')


def _dated(schema):
    columns = dict.fromkeys(DATED, DAY)
    if schema >= 51:
        columns[sync.STUDY] = sync.STUDY_DAY
    return columns


def _groups(columns):
    return ' UNION ALL '.join(
        f"""(SELECT '{name}', {day} AS bucket, sha256(string_agg(sha256(record_send(r)), ''::bytea
                       ORDER BY sha256(record_send(r))))
             FROM {sync.NS}{name} r GROUP BY bucket LIMIT {MAX_PARTS+1})"""
        for name, day in columns.items())


# record_out doubles backslashes. COPY text also escapes control codes and represents
# NULL with two bytes. Include CopyData framing and a margin per stream in preflight.
ESTIMATE = r"""SELECT coalesce(sum(2 * octet_length(r::text)
    - octet_length(translate(r::text, E'\t\n\r\b\f\013', ''))
    + 2 * (SELECT relnatts FROM pg_class WHERE oid = '{table}'::regclass)),0)::bigint,
    count(*) FROM {table} r {condition}"""


def check_sha(value):
    require(isinstance(value, str) and re.fullmatch('[0-9a-f]{64}', value), 'segment-pin')
    return value


def settings(cfg):
    require(isinstance(cfg, dict) and set(cfg) - {'schema'} == {'ddl_bundle', 'ddl_sha256', 'max_snapshot_bytes'}
            and type(cfg.get('schema', 48)) is int and cfg.get('schema', 48) in (48, 49, 50, 51, 52),
            'segments')
    require(isinstance(cfg['ddl_bundle'], str) and re.fullmatch(
        r'backup-[0-9]{8}T[0-9]{6}Z-[a-f0-9]{24}', cfg['ddl_bundle']), 'segment-seed')
    check_sha(cfg['ddl_sha256'])
    require(type(cfg['max_snapshot_bytes']) is int and 0 < cfg['max_snapshot_bytes'] <= MAX_TOTAL,
            'segment-size')


def _age(data, key, *, decrypt=False):
    args = ['-d', '-i'] if decrypt else ['-R']
    result = subprocess.run([archive.executable('age'), *args, str(key)], input=data,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            env=archive.clean_env(), timeout=60)
    require(result.returncode == 0 and result.stdout, 'age')
    return result.stdout


def encrypt(data, recipient):
    return _age(zlib.compress(data, 3), recipient)


def decrypt(blob, identity, limit):
    stream = zlib.decompressobj()
    data = stream.decompress(_age(blob, identity, decrypt=True), limit + 1)
    require(len(data) <= limit and stream.eof and not stream.unused_data, 'segment-size')
    return data


def _files(snapshot):
    items = snapshot.infolist()
    names = {entry.filename for entry in items}
    require(re.fullmatch(rb'[a-f0-9]{64}', snapshot.comment), 'segment-context')
    require(len(names) == len(items) <= MAX_PARTS + 1 and HEAD in names, 'segment-directory')
    for entry in items:
        require((entry.filename == HEAD or re.fullmatch('[a-f0-9]{64}', entry.filename))
                and entry.compress_type == zipfile.ZIP_STORED and 0 < entry.file_size <= MAX_PART+65536
                and entry.file_size == entry.compress_size, 'segment-directory')
        if entry.filename != HEAD:
            require(re.fullmatch(rb'[1-9][0-9]{0,8}', entry.comment)
                    and int(entry.comment) <= MAX_PART, 'segment-size')
    require(sum(int(i.comment) for i in items if i.filename != HEAD) <= MAX_TOTAL, 'segment-size')
    require(sum(entry.file_size for entry in items) <= MAX_TOTAL, 'segment-size')
    return names - {HEAD}


def _checked(bundle, pin):
    check_sha(pin)
    require(re.fullmatch(PATTERN, bundle.name), 'segment-directory')
    path = archive.external(bundle / NAME)
    archive.private(bundle)
    if os.name == 'nt':
        archive.windows_private(path)
    require(path.is_file() and path.stat().st_size <= MAX_TOTAL, 'segment-size')
    with path.open('rb') as src:
        _, checksum = archive.digest(src, MAX_TOTAL)
    require(checksum[:64].decode('ascii') == pin, 'segment-pin')
    return path


def seed_check(store, cfg):
    """Match the previously approved full archive without loading a private key."""
    settings(cfg)
    seed = archive.external(store / cfg['ddl_bundle'])
    seed_file = archive.external(seed / archive.CIPHER)
    manifest = archive.external(seed / archive.CHECKSUM)
    archive.private(seed)
    if os.name == 'nt':
        archive.windows_private(seed_file, manifest)
    require(seed_file.is_file() and seed_file.stat().st_size <= MAX_TOTAL, 'segment-seed')
    with seed_file.open('rb') as src:
        _, checksum = archive.digest(src, MAX_TOTAL)
    require(checksum[:64].decode('ascii') == cfg['ddl_sha256'] and manifest.is_file()
            and manifest.stat().st_size == len(checksum) and manifest.read_bytes() == checksum,
            'segment-seed')


def _plan(src, state, prior, context, budget, size_limit, schema=48):
    columns = _dated(schema)
    dated = src.execute(_groups(columns), binary=True).fetchall()
    names = sync.table_names(schema)
    groups = [(name, None, state[name]) for name in names
              if name not in columns and state[name] != EMPTY]
    groups += [(name, day, fingerprint.hex()) for name, day, fingerprint in dated]
    require(len(groups) <= MAX_PARTS, 'segment-count')
    require({name for name, _, _ in groups} == {name for name in names if state[name] != EMPTY},
            'segment-tables')
    reserve = 0
    plan = []
    for table, day, fingerprint in groups:
        condition = ''
        if table in columns:
            require(type(day) is int, 'date')
            condition = f'WHERE {columns[table]} = {day}'
        locator = sync.digest(f'{context}/{table}/{day}/{fingerprint}'.encode())
        estimate = 0
        if locator not in prior:
            estimate, count = src.execute(ESTIMATE.format(
                table=sync.NS+table, condition=condition), binary=True).fetchone()
            require(0 < estimate <= MAX_PART and count > 0, 'segment-size')
            reserve += estimate + count * 5 + 4096
            require(reserve <= budget and reserve <= size_limit, 'transfer-limit')
        plan.append((table, condition, locator, estimate))
    return plan, reserve


def capture(src, previous, current, recipient, cfg, budget):
    """A full logical snapshot with changed COPY streams only. Never accesses the identity."""
    settings(cfg)
    require(type(budget) is int and 0 < budget <= MAX_TOTAL, 'transfer-limit')
    started = time.monotonic()
    prior = _files(previous) if previous else set()
    schema = cfg.get('schema', 48)
    parts = {name: [] for name in sync.table_names(schema)}
    copied = reused = transferred = daily = raw_total = 0
    with sync.transaction(src, read=True):
        stamp, valid = src.execute("""
            SELECT extract(epoch FROM transaction_timestamp())::float8,
                   current_user='sr_archive' AND session_user=current_user
                   AND current_setting('transaction_read_only')='on'
                   AND NOT has_schema_privilege('shareroom_pilot','CREATE')
                   AND NOT EXISTS(SELECT FROM pg_roles WHERE rolname=current_user AND
                       (rolsuper OR EXISTS(SELECT FROM pg_auth_members
                           WHERE member=current_user::regrole)
                        OR rolbypassrls OR rolreplication OR rolcreaterole OR rolcreatedb))
        """).fetchone()
        require(valid and abs(time.time()-stamp) <= 15, 'source')
        shape = sync.catalog(src, schema)
        state = sync.fingerprint(src, schema)
        # A changed seed/schema/key needs a separately reviewed new baseline.
        context = '/'.join((cfg['ddl_sha256'], shape, state['flyway_schema_history'],
                            sync.digest(recipient.read_bytes())))
        current.comment = sync.digest(context.encode()).encode()
        require(previous is None or current.comment == previous.comment, 'segment-context')
        plan, reserve = _plan(src, state, prior, context, budget, cfg['max_snapshot_bytes'], schema)
        for table, condition, locator, estimate in plan:
            if not estimate:
                blob = previous.read(locator)
                size = int(previous.getinfo(locator).comment)
                reused += 1
            else:
                target = sync.NS+table
                if condition:
                    target = f'(SELECT r.* FROM {target} r {condition})'
                data = bytearray()
                with src.cursor().copy(f'COPY {target} TO STDOUT') as rows:
                    for row in rows:
                        data.extend(row)
                        require(len(data) <= estimate, 'transfer-limit')
                size = len(data)
                transferred += size
                if condition:
                    daily += size
                blob = encrypt(data, recipient)
                copied += 1
            raw_total += size
            require(0 < size <= MAX_PART and raw_total <= MAX_TOTAL, 'segment-size')
            require(current.fp.tell() + len(blob) < cfg['max_snapshot_bytes'], 'segment-size')
            info = zipfile.ZipInfo(locator)
            info.comment = str(size).encode('ascii')
            current.writestr(info, blob)
            parts[table].append([locator, sync.digest(blob)])
            require(time.monotonic() - started < 420, 'deadline')
        meta = dict(version=1, at=stamp, shape=shape, data=state, seq=sync.sequences(src),
                    parts=parts, ddl=cfg['ddl_sha256'])
        if schema != 48:
            meta['schema'] = schema
    raw = json.dumps(meta, separators=(',', ':')).encode()
    require(len(raw) <= MAX_HEAD, 'segment-count')
    current.writestr(HEAD, encrypt(raw, recipient))
    return dict(copied=copied, reused=reused, copyBytes=transferred, plannedCopyBytes=reserve,
                dailyCopyBytes=daily, allCopyBytes=raw_total, snapshot=stamp)


@contextmanager
def source(env):
    import psycopg
    import connection_policy
    from sync_lab import _without_pg_env
    # Caller is a dedicated single-threaded scheduler. Do not inherit libpq defaults.
    profile = Path(env['PGSERVICEFILE'])
    connection_policy.validate(profile, env['PGSERVICE'])
    fields = connection_policy._read_profile(profile, env['PGSERVICE'])
    fields.update(passfile=env['PGPASSFILE'], connect_timeout=10, require_auth='scram-sha-256',
                  gssencmode='disable')
    with _without_pg_env():
        with psycopg.connect(**fields, autocommit=True, prepare_threshold=None) as db:
            yield db


def publish(store, recipient, cfg, budget, previous=None):
    settings(cfg)
    store = archive.external(store)
    archive.private(store)
    recipient = archive.keyfile(recipient, store)
    env = archive.source_env(store)
    with archive.publishing(store):
        seed_check(store, cfg)
        if previous:
            prior, pin = previous
            require(re.fullmatch(PATTERN, prior), 'segment-directory')
            old = zipfile.ZipFile(_checked(archive.external(store / prior), pin))
        else:
            old = nullcontext(None)
        stamp = dt.datetime.now(dt.UTC).strftime('%Y%m%dT%H%M%SZ')
        target = store / ('segments-' + stamp + '-' + secrets.token_hex(12))
        stage = Path(tempfile.mkdtemp(prefix='.partial-', dir=store))
        try:
            if os.name == 'nt':
                archive.windows_private(archive.external(stage))
            data = stage / NAME
            with old, data.open('x+b') as stream:
                with source(env) as db, zipfile.ZipFile(stream, 'w') as current:
                    report = capture(db, old if previous else None, current, recipient, cfg, budget)
                stream.flush()
                os.fsync(stream.fileno())
                stream.seek(0)
                size, line = archive.digest(stream, cfg['max_snapshot_bytes'])
                pin = line[:64].decode('ascii')
                with zipfile.ZipFile(stream) as saved:
                    _files(saved)
                    require(saved.testzip() is None, 'segment-checksum')
            with (stage / archive.CHECKSUM).open('xb') as check:
                check.write((pin+'  '+NAME+'\n').encode('ascii'))
                check.flush()
                os.fsync(check.fileno())
            archive.sync_dir(stage)
            if os.name == 'nt':
                archive.windows_private(archive.external(data), archive.external(stage / archive.CHECKSUM))
            require(not os.path.lexists(target), 'collision')
            stage.rename(target)
            archive.sync_dir(store)
            return target, pin, dict(report, storedBytes=size)
        finally:
            if stage.is_dir():
                for filename in (NAME, archive.CHECKSUM):
                    (stage / filename).unlink(missing_ok=True)
                stage.rmdir()


def retrieve(snapshot, identity, ddl_pin):
    names = _files(snapshot)
    meta = json.loads(decrypt(snapshot.read(HEAD), identity, MAX_HEAD))
    require(meta['version'] == 1 and meta['ddl'] == check_sha(ddl_pin)
            and sorted(meta['parts']) == sorted(meta['data']) == sync.table_names(meta.get('schema', 48))
            and sorted(meta['seq']) == sync.SEQUENCES, 'manifest')
    tables, total = {}, 0
    for name, index in meta['parts'].items():
        rows = bytearray()
        for locator, digest in index:
            require(locator in names, 'inventory')
            names.remove(locator)
            blob = snapshot.read(locator)
            require(sync.digest(blob) == check_sha(digest), 'checksum')
            raw = decrypt(blob, identity, min(MAX_TOTAL-total, MAX_PART))
            require(len(raw) == int(snapshot.getinfo(locator).comment), 'segment-size')
            rows.extend(raw)
            total += len(raw)
        tables[name] = rows
    require(not names, 'inventory')
    return meta, tables


def restore(bundle, pin, seed, identity, binaries, folder):
    import restore_cipher
    bundle = archive.external(bundle)
    seed = archive.external(seed)
    identity = archive.keyfile(identity, bundle.parent, True)
    data = _checked(bundle, pin)
    with archive.external(seed / archive.CIPHER).open('rb') as src:
        _, checksum = archive.digest(src, MAX_TOTAL)
    with zipfile.ZipFile(data) as snapshot:
        receipt = retrieve(snapshot, identity, checksum[:64].decode('ascii'))
    return restore_cipher.restore(receipt, seed, identity, binaries, folder)


def main():
    parser = archive.Parser(description='Rehearse a sealed daily snapshot in a fresh local PG17 only.',
                            allow_abbrev=False)
    for option in ('bundle', 'pin-file', 'seed', 'identity', 'binaries', 'workdir'):
        parser.add_argument('--' + option, type=Path, required=True)
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, archive.interrupt)
    try:
        work = archive.external(args.workdir)
        archive.private(work)
        bundle = archive.external(args.bundle)
        pin_file = archive.material(args.pin_file, bundle.parent, True)
        require(pin_file.stat().st_size <= 128, 'segment-pin')
        pin = check_sha(pin_file.read_text(encoding='ascii').strip())
        result = restore(bundle, pin, args.seed, args.identity, args.binaries, work)
    except (KeyboardInterrupt, Exception):
        print(json.dumps(dict(status='failed', reason='offline-replay')), file=sys.stderr)
        return 1
    print(json.dumps(dict(status='ok', **result, productionAcceptance='unassessed')))
    return 0


if __name__ == '__main__':
    sys.exit(main())
