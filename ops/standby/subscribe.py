"""Interactive B-only psql launcher. No credentials in argv, shell history or console output."""
import getpass
import os
from pathlib import Path
import re
import subprocess
import sys

import archive
import connection_policy


def make_env(host, password, target):
    archive.require(re.fullmatch(r'db\.[a-z0-9]{20}\.supabase\.co', host), 'host')
    archive.require(re.fullmatch(r'[A-Za-z0-9_-]{32,128}', password), 'password')
    archive.require(re.fullmatch(r'[A-Za-z0-9_.-]{1,80}', target), 'service')
    env = archive.clean_env()
    for option in ('PGPASSFILE', 'PGSERVICEFILE'):
        file = archive.external(Path(os.environ.get(option, '')))
        archive.require(file.is_file(), 'file')
        archive.private(file)
        archive.private(file.parent)
        env[option] = str(file)
    profile = Path(env['PGSERVICEFILE'])
    archive.require(not profile.samefile(env['PGPASSFILE']), 'connection-files')
    connection_policy.validate(profile, target, subscriber_source=host)
    return dict(env, PGSERVICE=target, PGSSLMODE='verify-full', PGGSSENCMODE='disable', PGCONNECT_TIMEOUT='10',
                SR_SOURCE_HOST=host, SR_STREAM_PASSWORD=password)


def main():
    try:
        archive.require(sys.stdin.isatty() and sys.stderr.isatty() and len(sys.argv)==1, 'terminal')
        host = input('A direct DB host: ').strip()
        service = input('B private libpq service name: ').strip()
        if input('Confirm reviewed TLS, logs, budget, schema and B write fence [subscribe]: ') != 'subscribe':
            return 2
        env = make_env(host, getpass.getpass('A sr_stream password: '), service)
        result = subprocess.run([archive.executable('psql'), '-X', '-w', '-q', '-v', 'ON_ERROR_STOP=1',
                                 '-f', str(Path(__file__).with_name('connect.sql'))],
                                env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL, timeout=90)
        archive.require(result.returncode == 0, 'psql')
    except (Exception, KeyboardInterrupt):
        print('Subscription not confirmed. Check both sides before any retry.', file=sys.stderr)
        return 1
    print('Subscription request accepted. Check initial copy, slot retention and both health reports.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
