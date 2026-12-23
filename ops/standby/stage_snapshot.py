"""Interactive, single-use staging of a reviewed app snapshot. No subscription or cutover."""
import os
from pathlib import Path
import re
import shutil
import subprocess as sp
import sys
import threading

import archive
import connection_policy


def destination(source_project, target_project):
    service = os.environ['PGSERVICE']
    config = archive.external(Path(os.environ['PGSERVICEFILE']))
    password = archive.external(Path(os.environ['PGPASSFILE']))
    for file in (config, password):
        archive.require(file.is_file(), 'file')
        archive.private(file.parent)
        archive.private(file)
    archive.require(not config.samefile(password), 'files')
    connection_policy.validate_stage(config, service, source_project, target_project)
    return dict(archive.clean_env(), PGSERVICE=service, PGSERVICEFILE=str(config),
                PGPASSFILE=str(password), PGSSLMODE='verify-full',
                PGGSSENCMODE='disable', PGCONNECT_TIMEOUT='10')


def transfer(bundle, identity, env, database, *, apply=False):
    """One session. Never send the trailer after a producer error or short read."""
    archive.require(database in ('postgres', 'standby_trial'), 'database')
    root = Path(__file__).parent
    begin = (root / 'stage-start.sql').read_bytes()
    end = (root / 'stage-finish.sql').read_bytes()
    args = [archive.executable('psql'), '-X', '-w', '-qAt', '-v', 'ON_ERROR_STOP=1',
            '-v', 'sr_target_db=' + database, '-d', database, '-f', '-']
    if not apply:
        args[1:1] = ['-v', 'sr_rehearse=1']
    marker = b'STAGE_COMMITTED' if apply else b'STAGE_ROLLED_BACK'
    with (bundle / archive.CIPHER).open('rb') as cipher, sp.Popen(
            args, env=env, stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL) as session:
        watchdog = threading.Timer(600, session.kill)
        watchdog.daemon = True
        watchdog.start()
        try:
            session.stdin.write(begin + b'\n')
            session.stdin.flush()
            # Never send confidential data to a session that failed the initial checks.
            archive.require(session.stdout.readline().strip() == b'STAGE_READY', 'preflight')
            with archive.child(['age', '-d', '-i', str(identity)], stdin=cipher) as dump:
                restore = ['pg_restore', '--no-password', '--file=-', '--schema=shareroom_pilot',
                           '--no-owner', '--no-privileges', '--no-tablespaces', '--exit-on-error']
                with archive.child(restore, stdin=dump) as sql:
                    shutil.copyfileobj(sql, session.stdin, length=archive.CHUNK)
                while dump.read(archive.CHUNK):
                    pass
            # The only normal query output from a reviewed V48 dump is small (setval).
            session.stdin.write(b'\n' + end + b'\n')
            session.stdin.close()
            last = None
            for line in session.stdout:
                if line.strip():
                    last = line.strip()
            archive.require(session.wait(timeout=10) == 0 and last == marker, 'unconfirmed')
        finally:
            watchdog.cancel()
            if session.poll() is None:
                session.kill()


def main():
    try:
        archive.require(sys.stdin.isatty() and sys.stderr.isatty() and len(sys.argv) == 1, 'terminal')
        source = input('Reviewed source project reference: ').strip()
        target = input('Reviewed standby project reference: ').strip()
        bundle = archive.external(Path(input('Reviewed full bundle directory: ').strip()))
        identity = archive.keyfile(Path(input('Identity file path: ').strip()), bundle.parent, True)
        env = destination(source, target)
        version = sp.check_output([archive.executable('psql'), '--version'], env=archive.clean_env(),
                                  stderr=sp.DEVNULL, timeout=10)
        archive.require(re.match(rb'psql \(PostgreSQL\) 17[. ]', version), 'psql-version')
        archive.verify(bundle, identity)
        mode = input('Reviewed provenance, project, access, logs, budget and isolation [rehearse/stage]: ')
        if mode not in ('rehearse', 'stage'):
            return 2
        transfer(bundle, identity, env, 'postgres', apply=mode == 'stage')
    except (Exception, KeyboardInterrupt):
        print('Staging unconfirmed. Inspect the target before any retry.', file=sys.stderr)
        return 1
    print('Staged. Keep application access off.' if mode == 'stage' else 'Rolled back rehearsal.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
