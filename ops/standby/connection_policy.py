"""Validate a private libpq service before using it. Never read a passfile."""
import os
from pathlib import Path
import re
import stat


DIRECT = re.compile(r'db\.([a-z0-9]{20})\.supabase\.co')
PROJECT = re.compile(r'[a-z0-9]{20}')
POOLER = re.compile(r'aws-[0-9]+-[a-z]{2}(?:-[a-z]+){1,3}-[0-9]+\.pooler\.supabase\.com')
REQUIRED = {'host', 'port', 'user', 'dbname', 'sslmode', 'sslrootcert'}
OPTIONAL = {'connect_timeout', 'require_auth', 'gssencmode'}


def _require(ok):
    if not ok:
        raise ValueError('connection-policy')


def _local_file(path):
    _require(path.is_absolute() and '..' not in path.parts and not str(path).startswith('//'))
    if os.name == 'nt':
        import ctypes
        _require(re.fullmatch('[A-Za-z]:', path.drive)
                 and all(':' not in part and not part.endswith((' ', '.')) for part in path.parts[1:])
                 and ctypes.windll.kernel32.GetDriveTypeW(path.anchor) == 3)
    for component in (*reversed(path.parents), path):
        info = component.lstat()
        _require(not stat.S_ISLNK(info.st_mode))
        if os.name == 'nt':
            _require(not info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT)
    _require(stat.S_ISREG(info.st_mode) and info.st_size > 0)


def _read_profile(path, service):
    # Use a deliberately small subset of libpq syntax. INI parsers may merge
    # sections, interpolate values or accept continuations libpq treats differently.
    _require(re.fullmatch(r'[A-Za-z0-9_.-]{1,80}', service))
    _local_file(path)
    with path.open('rb') as source:
        data = source.read(8193)
    _require(len(data) <= 8192)
    lines = data.decode('ascii').replace('\r\n', '\n').split('\n')
    _require(lines[0] == f'[{service}]')
    fields = {}
    for line in lines[1:]:
        if not line:
            continue
        _require(re.fullmatch(r'[ -~]{1,512}', line))
        key, sep, value = line.partition('=')
        _require(sep and key in REQUIRED | OPTIONAL and key not in fields
                 and value and value == value.strip())
        fields[key] = value
    _require(REQUIRED <= fields.keys())
    return fields


def validate(path: Path, service: str, *, subscriber_source: str | None = None) -> None:
    """Call after checking private file and parent permissions. No database I/O."""
    _validate(path, service, subscriber_source=subscriber_source)


def validate_stage(path: Path, service: str, source_project: str, target_project: str) -> None:
    """Only allow the dedicated loader on the independently approved destination."""
    _validate(path, service, stage=(source_project, target_project))


def _validate(path, service, *, subscriber_source=None, stage=None):
    try:
        _require(isinstance(path, Path))
        fields = _read_profile(path, service)
        _require(fields['port'] == '5432' and fields['dbname'] == 'postgres'
                 and fields['sslmode'] == 'verify-full'
                 and fields.get('gssencmode', 'disable') == 'disable'
                 and fields.get('require_auth', 'scram-sha-256') == 'scram-sha-256'
                 and re.fullmatch(r'[1-9]|10', fields.get('connect_timeout', '10')))
        direct = DIRECT.fullmatch(fields['host'])
        if direct:
            project = direct[1]
            role = fields['user']
        else:
            _require(POOLER.fullmatch(fields['host']))
            role, _, project = fields['user'].partition('.')
            _require(PROJECT.fullmatch(project))
        if stage is not None:
            source_project, target_project = stage
            _require(PROJECT.fullmatch(source_project) and PROJECT.fullmatch(target_project)
                     and source_project != target_project and project == target_project
                     and role == 'sr_stage_load')
        elif subscriber_source is None:
            _require(role == 'sr_archive')
        else:
            source = DIRECT.fullmatch(subscriber_source)
            _require(source and project != source[1] and role in ('shareroom_migration', 'postgres'))
        if fields['sslrootcert'] != 'system':
            ca = Path(fields['sslrootcert'])
            _local_file(ca)
            _require(not ca.is_relative_to(Path(__file__).resolve().parents[2])
                     and not any((p / '.git').exists() for p in ca.parents))
    except (OSError, RuntimeError, TypeError, ValueError):
        # Keep malformed input, paths and decoder errors out of diagnostics.
        raise ValueError('connection-policy') from None
