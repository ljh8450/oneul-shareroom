"""Reconstruct authenticated COPY blocks in a disposable offline PG17, never on A or B."""
from pathlib import Path
import re
import time

import archive
import cipher_sync as sync
import offline_snapshot
import sync_lab


def definition(bundle, identity, section):
    # Only the previously validated local archive can supply DDL, never the remote store.
    ddl = offline_snapshot.section(bundle, identity, section)
    sql = re.sub(rb'(?m)^\\(?:un)?restrict [A-Za-z0-9]+\r?$', b'', ddl)
    archive.require(not any(line.strip().startswith(b'\\') for line in sql.splitlines()), 'ddl')
    return sql.decode('utf8')


def restore(receipt, bundle, identity, binaries, folder, *, service=None):
    """Optionally rehearse the service on this disposable cluster after verification."""
    start = time.monotonic()
    meta, tables = receipt
    schema = meta.get('schema', 48)
    archive.verify(Path(bundle), identity, schema=schema)
    pre = definition(bundle, identity, 'pre-data')
    post = definition(bundle, identity, 'post-data')
    with sync_lab.cluster(binaries, folder) as connect:
        with connect() as admin:
            admin.execute('CREATE DATABASE sr_replay')
        with connect('sr_replay') as db:
            # pg_restore --schema selects schema contents and omits CREATE SCHEMA.
            db.execute("CREATE SCHEMA shareroom_pilot")
            db.execute(pre, prepare=False)
            sync.replay(db, meta, tables)
            with db.transaction():
                db.execute(post, prepare=False)
                db.execute('REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA shareroom_pilot FROM PUBLIC')
                db.execute(sync.SETTINGS, prepare=False)
                archive.require(sync.fingerprint(db, schema) == meta['data'] and sync.sequences(db) == meta['seq'],
                                'post-data')
                archive.require(db.execute("""
                    SELECT NOT EXISTS(SELECT FROM pg_constraint WHERE
                          connamespace='shareroom_pilot'::regnamespace AND NOT convalidated)
                     AND NOT EXISTS(SELECT FROM pg_index i JOIN pg_class c ON c.oid=i.indrelid
                         WHERE c.relnamespace='shareroom_pilot'::regnamespace
                         AND NOT(i.indisready AND i.indisvalid))
                     AND EXISTS(SELECT FROM pg_trigger WHERE tgrelid='shareroom_pilot.friendships'::regclass
                         AND tgname='notify_friendship' AND tgenabled='O')
                """).fetchone() == (True,), 'constraints')
                for table in sync.EXPECTED[b'TABLE'] - sync.EXPECTED[b'TABLE DATA']:
                    name = table.decode('ascii')
                    archive.require(db.execute(f'SELECT NOT EXISTS(TABLE {sync.NS}{name})').fetchone()[0],
                                    'volatile')
            if service is not None:
                verified_seconds = round(time.monotonic()-start, 3)
                service_result = service(db, folder)
    elapsed = round(time.monotonic()-start, 3)
    result = dict(matchedTables=len(tables), matchedSequences=len(meta['seq']), volatileEmpty=3,
                  cleanup=True)
    if service is None:
        result['restoredSeconds'] = elapsed
    else:
        result.update(verifiedSeconds=verified_seconds, serviceResult=service_result,
                      rehearsalSeconds=elapsed)
    return result
