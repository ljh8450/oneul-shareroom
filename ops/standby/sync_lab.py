"""One disposable loopback-only PostgreSQL 17 cluster per restore rehearsal.

Use from a dedicated single-threaded process. The caller supplies trusted
binaries and a private local parent directory (including inherited Windows ACLs).
"""
from contextlib import contextmanager
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import tempfile

import psycopg


@contextmanager
def _without_pg_env():
    # libpq reads PGSERVICE and other defaults even with an explicit host.
    saved = {k: v for k, v in os.environ.items() if k.upper().startswith('PG')}
    try:
        for key in saved:
            del os.environ[key]
        yield
    finally:
        os.environ.update(saved)


@contextmanager
def cluster(bin_dir, work_dir):
    """Yield connect(dbname='postgres', user='postgres') for this cluster only.

    Other test logins need the same temporary SCRAM verifier as postgres.
    No service registration, inherited PostgreSQL settings or shared log files.
    """
    binaries = Path(bin_dir).resolve(strict=True)
    parent = Path(work_dir).resolve(strict=True)
    if not binaries.is_dir() or not parent.is_dir():
        raise ValueError('lab-path')
    suffix = '.exe' if os.name == 'nt' else ''
    tools = {name: binaries / (name + suffix) for name in ('initdb', 'pg_ctl', 'postgres')}
    if not all(path.is_file() for path in tools.values()):
        raise ValueError('lab-binaries')
    nonce = 'sr_lab_' + secrets.token_hex(12)
    home = Path(tempfile.mkdtemp(prefix=nonce + '_', dir=parent))
    identity = home.stat()
    data, pwfile = home / 'data', home / 'initial'
    password = secrets.token_urlsafe(48)
    connections = []
    running = False
    system_path = str(Path(os.environ['SystemRoot']) / 'System32') if os.name == 'nt' else os.defpath
    env = dict(LC_ALL='C', PATH=str(binaries) + os.pathsep + system_path,
               HOME=str(home), TMPDIR=str(home), TMP=str(home), TEMP=str(home))
    if os.name == 'nt':
        env.update({name: os.environ[name] for name in ('SystemRoot', 'WINDIR', 'COMSPEC')
                    if name in os.environ})

    def invoke(tool, *args):
        return subprocess.run([tools[tool], *args], stdin=subprocess.DEVNULL,
                              # pg_ctl on Windows leaves inherited pipes open in the postmaster.
                              stdout=subprocess.PIPE if args == ('--version',) else subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL,
                              cwd=home, env=env, timeout=75, check=False,
                              creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))

    def connect(dbname='postgres', user='postgres'):
        if not running or not all(re.fullmatch('[a-z_][a-z_0-9]{0,62}', x)
                                  for x in (dbname, user)):
            raise ValueError('lab-login')
        with _without_pg_env():
            db = psycopg.connect(host='127.0.0.1', hostaddr='127.0.0.1', port=port,
                                 dbname=dbname, user=user, password=password,
                                 require_auth='scram-sha-256', sslmode='disable',
                                 gssencmode='disable', connect_timeout=5,
                                 autocommit=True)
        connections.append(db)
        check = db.execute("""
            SELECT current_database(), session_user, current_setting('cluster_name'),
                   inet_server_addr() = inet '127.0.0.1', inet_server_port()
        """).fetchone()
        if db.info.server_version // 10000 != 17 or check != (dbname, user, nonce, True, port):
            db.close()
            raise RuntimeError('lab-target')
        if user == 'postgres':
            actual = db.execute('SHOW data_directory').fetchone()[0]
            if not data.samefile(actual):
                db.close()
                raise RuntimeError('lab-directory')
        return db

    try:
        for name in tools:
            version = invoke(name, '--version')
            if version.returncode or not re.search(rb'\(PostgreSQL\) 17\.', version.stdout):
                raise RuntimeError('lab-version')
        with socket.socket() as reserved:
            reserved.bind(('127.0.0.1', 0))
            port = reserved.getsockname()[1]
        try:
            with os.fdopen(os.open(pwfile, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as f:
                f.write(password.encode('ascii') + b'\n')
            if invoke('initdb', '-D', data, '--no-locale', '--encoding=UTF8', '-U', 'postgres',
                      '--auth=scram-sha-256', '--pwfile=' + str(pwfile)).returncode:
                raise RuntimeError('lab-init')
        finally:
            pwfile.unlink(missing_ok=True)
        with (data / 'postgresql.conf').open('a', encoding='ascii') as f:
            f.write(f"""
listen_addresses = '127.0.0.1'
port = {port}
cluster_name = '{nonce}'
unix_socket_directories = ''
password_encryption = 'scram-sha-256'
log_statement = 'none'
log_min_error_statement = 'panic'
log_min_messages = 'panic'
log_parameter_max_length_on_error = 0
jit = off
""")
        if invoke('pg_ctl', '-D', data, '-l', os.devnull, '-w', '-t', '45', 'start').returncode:
            raise RuntimeError('lab-start')
        running = True
        with connect():
            pass
        yield connect
    finally:
        running = False
        password = None
        for db in connections:
            db.close()
        # A timed-out start may already have left a postmaster behind.
        pid = data / 'postmaster.pid'
        for mode in ('fast', 'immediate'):
            if not pid.exists():
                break
            invoke('pg_ctl', '-D', data, '-m', mode, '-w', '-t', '30', 'stop')
        if pid.exists():
            raise RuntimeError('lab-stop')
        if (home.resolve(strict=True) != home or home.parent != parent
                or not home.name.startswith(nonce + '_')
                or not os.path.samestat(identity, home.stat())):
            raise RuntimeError('lab-cleanup-path')
        shutil.rmtree(home)
