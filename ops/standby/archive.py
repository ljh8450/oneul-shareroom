"""Publish encrypted PostgreSQL archives. Verification has no target database."""
import argparse
import contextlib
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import stat
import subprocess as sp
import sys
import tempfile
import threading

SCHEMA = 'shareroom_pilot'
ROOT = Path(__file__).resolve().parents[2]
CIPHER = 'archive.age'
CHECKSUM = 'SHA256SUMS'
CHUNK = 64 * 1024
LEDGERS = ('account_deletion_ledger', 'data_export_revocations')
DUMP = ['pg_dump', '--no-password', '--format=custom', '--strict-names',
        '--no-unlogged-table-data', '-B', '--no-owner', '--no-privileges', '--no-tablespaces',
        '--no-publications', '--no-subscriptions', '--lock-wait-timeout=5s']


class Refused(Exception):
    pass


class Parser(argparse.ArgumentParser):
    def error(self, message):
        self.exit(2, 'Invalid archive arguments. Use --help.\n')


def require(ok, label):
    if not ok:
        raise Refused(label)


def windows_path(path):
    # Reject network/device paths before touching the filesystem, including ADS.
    require(re.fullmatch(r'[A-Za-z]:', path.drive) and path.is_absolute()
            and not any(':' in p or p.endswith((' ', '.')) or p.upper().split('.')[0] in
                        {'CON', 'PRN', 'AUX', 'NUL'} for p in path.parts[1:]), 'local-path')
    for item in (*reversed(path.parents), path):
        meta = item.lstat()
        require(not meta.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT, 'reparse')
        require(not stat.S_ISREG(meta.st_mode) or meta.st_nlink == 1, 'hardlink')


def windows_private(*paths):
    # Use SID values so localized group names and inherited grants are checked identically.
    script = r"""
$ErrorActionPreference = 'Stop'
$me = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$trusted = @($me, 'S-1-5-18', 'S-1-5-32-544')
foreach ($p in ($env:ARCHIVE_PATHS -split '\|')) {
    $acl = Get-Acl -LiteralPath $p
    if ($acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -notin $trusted) {exit 3}
    $allow = $false
    foreach ($rule in $acl.GetAccessRules($true,$true,[Security.Principal.SecurityIdentifier])) {
        if ($rule.AccessControlType -eq 'Allow') {
            if ($rule.IdentityReference.Value -notin $trusted) {exit 4}
            $allow = $true
        }
    }
    if (!$allow) {exit 5}
}
exit 0
"""
    env = clean_env()
    powershell = Path(env['SystemRoot']) / 'System32/WindowsPowerShell/v1.0/powershell.exe'
    result = sp.run([str(powershell), '-NoLogo', '-NoProfile', '-NonInteractive', '-Command', script],
                    env=dict(env, ARCHIVE_PATHS='|'.join(map(str, paths))),
                    stdin=sp.DEVNULL, stdout=sp.DEVNULL, stderr=sp.DEVNULL, timeout=20)
    require(result.returncode == 0, 'windows-acl')


def external(path):
    require(path.is_absolute(), 'path')
    if os.name == 'nt':
        windows_path(path)
    require(not path.is_symlink(), 'path')
    path = path.resolve(strict=True)
    require(not path.is_relative_to(ROOT) and not any((p / '.git').exists() for p in (path, *path.parents)),
            'repository')
    return path


def private(path):
    if os.name == 'nt':
        windows_private(path)
    elif os.name == 'posix':
        meta = path.stat()
        require(meta.st_uid == os.geteuid() and not meta.st_mode & 0o077, 'permissions')


def material(path, store, secret=False):
    path = external(path)
    require(path.is_file() and not path.is_relative_to(store), 'key-location')
    if os.name == 'nt':
        windows_private(path.parent, path)
    elif secret:
        private(path)
    return path


def keyfile(path, store, secret=False):
    path = material(path, store, secret)
    require(path.stat().st_size <= 4096, 'key')
    lines = [s.strip() for s in path.read_text(encoding='ascii').splitlines()
             if s.strip() and not s.startswith('#')]
    # Only native recipients. age 1.4 enables hybrid native keys by default.
    # age performs the final format, checksum and authentication checks.
    pattern = (r'AGE-SECRET-KEY-(?:PQ-)?1[A-Z0-9]{58}' if secret
               else r'age1(?:[a-z0-9]{58}|pq1[a-z0-9]{1952})')
    require(len(lines) == 1 and re.fullmatch(pattern, lines[0]), 'key')
    return path


def clean_env():
    env = {'PATH': os.environ['PATH'], 'LC_ALL': 'C'}
    if os.name == 'nt':
        import ctypes
        directory = ctypes.create_unicode_buffer(32768)
        require(0 < ctypes.windll.kernel32.GetWindowsDirectoryW(directory, len(directory))
                < len(directory), 'system-root')
        root = directory.value
        require(re.fullmatch(r'[A-Za-z]:\\[^:]+', root), 'system-root')
        env.update(SystemRoot=root, WINDIR=root, COMSPEC=root + r'\System32\cmd.exe')
    return env


def executable(name):
    if os.name != 'nt':
        return name
    # Avoid CreateProcess searching the working directory before PATH.
    for directory in os.environ['PATH'].split(os.pathsep):
        parent = Path(directory.strip('"'))
        if parent.is_absolute() and re.fullmatch(r'[A-Za-z]:', parent.drive):
            tool = parent / (name + '.exe')
            try:
                windows_path(tool)
            except FileNotFoundError:
                continue
            if tool.is_file():
                return str(tool)
    raise Refused('tool')


def source_env(store):
    import connection_policy

    service = os.environ.get('PGSERVICE', '')
    require(re.fullmatch('[a-zA-Z0-9_.-]{1,80}', service), 'service')
    env = dict(clean_env(), PGSERVICE=service, PGCONNECT_TIMEOUT='10', PGGSSENCMODE='disable')
    for key in ('PGSERVICEFILE', 'PGPASSFILE'):
        env[key] = str(material(Path(os.environ.get(key, '')), store, key == 'PGPASSFILE'))
    profile = Path(env['PGSERVICEFILE'])
    require(not profile.samefile(env['PGPASSFILE']), 'connection-policy')
    if os.name == 'posix':
        private(profile)
        private(profile.parent)
    try:
        connection_policy.validate(profile, service)
    except ValueError:
        raise Refused('connection-policy') from None
    return env


def version(tool):
    binary = executable(tool)
    result = sp.run([binary, '--version'], env=clean_env(), stdin=sp.DEVNULL, stdout=sp.PIPE,
                    stderr=sp.DEVNULL, timeout=10, check=True)
    require(re.match(rb'pg_(dump|restore) \(PostgreSQL\) 17[. ]', result.stdout), 'postgres-version')
    if tool == 'pg_dump':
        help_output = sp.run([binary, '--help'], env=clean_env(), stdin=sp.DEVNULL, stdout=sp.PIPE,
                             stderr=sp.DEVNULL, timeout=10, check=True)
        require(b'--no-unlogged-table-data' in help_output.stdout, 'unlogged-option')


def dump_command(ledgers_only):
    if not ledgers_only:
        return [*DUMP, '--schema=' + SCHEMA]
    # With -t, pg_dump ignores -n. Each table pattern must be schema-qualified.
    tables = [part for table in LEDGERS for part in ('-t', SCHEMA + '.' + table)]
    return [*DUMP, '--data-only', *tables]


def prefix(ledgers_only):
    return 'ledgers-' if ledgers_only else 'backup-'


@contextlib.contextmanager
def child(args, *, stdin, env=None):
    # Suppress stderr even on a broken pipe. Database names and tool diagnostics stay private.
    proc = sp.Popen([executable(args[0]), *args[1:]], env=env or clean_env(),
                    stdin=stdin, stdout=sp.PIPE, stderr=sp.DEVNULL)
    watchdog = threading.Timer(600, proc.kill)
    watchdog.daemon = True
    watchdog.start()
    try:
        yield proc.stdout
        require(proc.wait(timeout=10) == 0, args[0])
    finally:
        watchdog.cancel()
        if proc.poll() is None:
            proc.kill()
        proc.stdout.close()
        proc.wait()


def digest(stream, limit, target=None):
    checksum = hashlib.sha256()
    size = 0
    while chunk := stream.read(min(CHUNK, limit - size + 1)):
        size += len(chunk)
        require(size <= limit, 'size')
        if target is not None:
            target.write(chunk)
        checksum.update(chunk)
    require(size > 0, 'empty')
    return size, (checksum.hexdigest() + '  ' + CIPHER + '\n').encode('ascii')


def sync_dir(path):
    if os.name == 'posix':
        fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


@contextlib.contextmanager
def publishing(store):
    lock = store / '.archive-running'
    try:
        lock.mkdir(mode=0o700)
    except FileExistsError:
        raise Refused('busy') from None
    try:
        yield
    finally:
        lock.rmdir()


def create(store, recipient, limit, ledgers_only=False):
    return publish(store, recipient, limit, ledgers_only)[0]


def publish(store, recipient, limit, ledgers_only=False):
    require(limit > 0, 'size')
    store = external(store)
    require(store.is_dir(), 'store')
    private(store)
    recipient = keyfile(recipient, store)
    env = source_env(store)
    with publishing(store):
        version('pg_dump')
        stamp = dt.datetime.now(dt.UTC).strftime('%Y%m%dT%H%M%SZ')
        target = store / (prefix(ledgers_only) + stamp + '-' + secrets.token_hex(12))
        stage = Path(tempfile.mkdtemp(prefix='.partial-', dir=store))
        try:
            if os.name == 'nt':
                windows_private(external(stage))
            with (stage / CIPHER).open('xb') as out:
                with child(dump_command(ledgers_only), stdin=sp.DEVNULL, env=env) as dump:
                    with child(['age', '-R', str(recipient)], stdin=dump) as encrypted:
                        # The child owns the reader. Close ours so pg_dump gets EPIPE on age failure.
                        dump.close()
                        size, manifest = digest(encrypted, limit, out)
                out.flush()
                os.fsync(out.fileno())
            with (stage / CHECKSUM).open('xb') as out:
                out.write(manifest)
                out.flush()
                os.fsync(out.fileno())
            sync_dir(stage)
            if os.name == 'nt':
                windows_private(external(stage / CIPHER), external(stage / CHECKSUM))
            require(not os.path.lexists(target), 'collision')
            stage.rename(target)
            sync_dir(store)
            return size, target
        finally:
            if stage.is_dir():
                for name in (CIPHER, CHECKSUM):
                    (stage / name).unlink(missing_ok=True)
                stage.rmdir()


def expected_records(ledgers_only, *, schema=48):
    require(type(schema) is int and schema in (48, 49, 50, 51, 52), 'schema')
    if ledgers_only:
        return {b'TABLE DATA': {table.encode('ascii') for table in LEDGERS}}
    # Reuse the pinned publication inventory. No database or source credentials during verification.
    layout = Path(__file__).with_name('layout.sql').read_bytes()
    block = re.findall(rb'INSERT INTO sr_guard.layout SELECT unnest\(ARRAY\[(.*?)\]::name\[\]\);',
                       layout, re.DOTALL)
    require(len(block) == 1, 'layout')
    names = re.findall(rb"'([a-z_0-9]+)'", block[0])
    require(len(names) == len(set(names)) == 116, 'layout')
    data = set(names) | {b'flyway_schema_history'}
    if schema >= 50:
        data |= {b'study_intervals', b'study_shares', b'study_timers'}
        require(len(data) == 120, 'layout')
    if schema >= 51:
        data |= {b'community_posts', b'community_applications', b'community_blocks', b'community_flags'}
        require(len(data) == 124, 'layout')
    if schema == 52:
        data.add(b'study_goals')
        require(len(data) == 125, 'layout')
    unlogged = {b'meeting_media_peers', b'meeting_media_signals', b'native_screen_grants'}
    sequences = {
        b'data_request_events_id_seq', b'delivery_status_events_id_seq',
        b'friend_chat_messages_sequence_seq', b'incident_actions_id_seq',
        b'meeting_chat_messages_sequence_seq', b'meeting_events_id_seq',
        b'meeting_feedback_sequence_seq', b'meeting_schedule_events_id_seq',
        b'notice_dispatches_sequence_seq', b'notice_recipients_sequence_seq',
        b'operator_audit_events_id_seq', b'team_chat_messages_sequence_seq',
        b'team_notice_generation',
    }
    return {b'SCHEMA': {SCHEMA.encode('ascii')}, b'TABLE': data | unlogged, b'TABLE DATA': data,
            b'SEQUENCE': sequences | {b'meeting_media_signals_sequence_seq'}, b'SEQUENCE SET': sequences}


def check_list(output, ledgers_only, *, schema=48):
    remaining = expected_records(ledgers_only, schema=schema)
    for row in output:
        if row.startswith(b';') or not row.strip():
            continue
        entry = re.fullmatch(rb'\d+;\s+\d+\s+\d+\s+([A-Z ]+)\s+(\S+)\s+(.+)', row.rstrip())
        require(entry, 'table-list')
        kind, schema, description = entry.groups()
        require(schema == (b'-' if kind == b'SCHEMA' else SCHEMA.encode('ascii')), 'table-list')
        if not ledgers_only and kind in (b'CONSTRAINT', b'FK CONSTRAINT', b'FUNCTION', b'INDEX',
                                         b'TRIGGER', b'VIEW'):
            continue
        # All V48 table/sequence names and owner roles are simple identifiers.
        fields = description.split()
        require(kind in remaining and len(fields) == 2 and fields[0] in remaining[kind], 'table-list')
        remaining[kind].remove(fields[0])
    require(not any(remaining.values()), 'table-list')


def inspect(ciphertext, identity, listing, ledgers_only, *, schema=48):
    ciphertext.seek(0)
    args = ['pg_restore', '--no-password']
    args += ['--list'] if listing else ['--file=' + os.devnull, '--no-owner', '--no-privileges']
    with child(['age', '-d', '-i', str(identity)], stdin=ciphertext) as plaintext:
        with child(args, stdin=plaintext) as output:
            if listing:
                check_list(output, ledgers_only, schema=schema)
            else:
                require(not output.read(1), 'payload')
        # --list may stop after the TOC. Drain the stream so age authenticates the last block.
        while plaintext.read(CHUNK):
            pass


def verify(bundle, identity, ledgers_only=False, *, schema=48):
    bundle = external(bundle)
    require(bundle.is_dir() and bundle.name.startswith(prefix(ledgers_only)), 'bundle')
    identity = keyfile(identity, bundle.parent, True)
    version('pg_restore')
    data, manifest = bundle / CIPHER, bundle / CHECKSUM
    if os.name == 'nt':
        windows_private(bundle.parent, bundle, external(data), external(manifest))
    require(all(p.is_file() and not p.is_symlink() for p in (data, manifest)), 'files')
    with data.open('rb') as source:
        size, expected = digest(source, data.stat().st_size)
        require(manifest.stat().st_size == len(expected) and manifest.read_bytes() == expected, 'checksum')
        inspect(source, identity, True, ledgers_only, schema=schema)
        inspect(source, identity, False, ledgers_only, schema=schema)
    return size


def interrupt(*_):
    raise KeyboardInterrupt


def main():
    parser = Parser(description=__doc__, allow_abbrev=False)
    commands = parser.add_subparsers(dest='action', required=True)
    backup = commands.add_parser('create', allow_abbrev=False)
    backup.add_argument('--store', type=Path, required=True)
    backup.add_argument('--recipient-file', type=Path, required=True)
    backup.add_argument('--max-bytes', type=int, required=True)
    audit = commands.add_parser('verify', allow_abbrev=False)
    audit.add_argument('--bundle', type=Path, required=True)
    audit.add_argument('--identity', type=Path, required=True)
    audit.add_argument('--schema', type=int, choices=(48, 49, 50, 51, 52), default=48)
    for command in (backup, audit):
        command.add_argument('--ledgers-only', action='store_true', help='Only deletion and export revocation rows')
    options = parser.parse_args()
    signal.signal(signal.SIGTERM, interrupt)
    try:
        require(sys.platform in ('linux', 'win32'), 'platform')
        if options.action == 'create':
            size = create(options.store, options.recipient_file, options.max_bytes, options.ledgers_only)
        else:
            size = verify(options.bundle, options.identity, options.ledgers_only, schema=options.schema)
    except (Exception, KeyboardInterrupt) as error:
        reason = str(error) if isinstance(error, Refused) else 'interrupted-or-tool-failed'
        print(json.dumps(dict(action=options.action, status='failed', reason=reason)), file=sys.stderr)
        return 1
    print(json.dumps(dict(action=options.action, status='ok', bytes=size, productionAcceptance='unassessed')))
    return 0


if __name__ == '__main__':
    sys.exit(main())
