"""Single-writer rehearsal on two caller-verified PG17 connections.

Only synthetic requests use this fence. It does not stop or switch the service.
"""
from contextlib import contextmanager
from secrets import token_hex
from time import monotonic_ns

from psycopg import sql
from psycopg.pq import TransactionStatus


def _check(ok, step):
    if not ok:
        raise RuntimeError('synthetic-switch-' + step)


@contextmanager
def _transaction(db):
    _check(db.autocommit and db.info.transaction_status == TransactionStatus.IDLE, 'session')
    with db.transaction():
        db.execute("SET LOCAL search_path=pg_catalog; SET LOCAL lock_timeout='3s'; "
                   "SET LOCAL statement_timeout='10s'", prepare=False)
        yield


def _identity(db):
    # Check actual ACLs, including defaults materialised on object creation.
    return db.execute("""
        SELECT n.oid, f.oid, t.oid FROM pg_namespace n
        JOIN pg_class f ON f.relnamespace=n.oid AND f.relname='fence'
        JOIN pg_class t ON t.relnamespace=n.oid AND t.relname='requests'
        WHERE n.nspname='sr_switch_trial' AND n.nspowner=current_user::regrole
          AND f.relowner=n.nspowner AND t.relowner=n.nspowner
          AND f.relkind='r' AND t.relkind='r'
          AND NOT EXISTS (SELECT FROM aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) a
                          WHERE a.grantee<>n.nspowner)
          AND NOT EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
                          aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) a
                          WHERE c.oid IN (f.oid,t.oid) AND a.grantee<>n.nspowner)
          AND NOT EXISTS (SELECT FROM pg_attribute c CROSS JOIN LATERAL aclexplode(c.attacl) a
                          WHERE c.attrelid IN (f.oid,t.oid) AND a.grantee<>n.nspowner)
    """).fetchone()


def _create(db, marker, active):
    with _transaction(db):
        # Never reuse an existing namespace, even one left by a previous trial.
        db.execute("CREATE SCHEMA sr_switch_trial")
        db.execute("CREATE TABLE sr_switch_trial.fence "
                   "(singleton boolean PRIMARY KEY CHECK(singleton), marker text NOT NULL, "
                   "epoch integer NOT NULL, active boolean NOT NULL)")
        db.execute("CREATE TABLE sr_switch_trial.requests (id integer PRIMARY KEY, payload text NOT NULL)")
        roles = db.execute("SELECT rolname FROM pg_roles WHERE rolname IN "
                           "('anon','authenticated','service_role')").fetchall()
        grantees = sql.SQL(', ').join([sql.SQL('PUBLIC')] + [sql.Identifier(r) for r, in roles])
        db.execute(sql.SQL("REVOKE ALL ON SCHEMA sr_switch_trial FROM {}").format(grantees))
        db.execute(sql.SQL("REVOKE ALL ON TABLE sr_switch_trial.fence, "
                           "sr_switch_trial.requests FROM {}").format(grantees))
        identity = _identity(db)
        _check(identity is not None, 'acl')
        db.execute("INSERT INTO sr_switch_trial.fence VALUES (true,%s,1,%s)", (marker, active))
    return identity


def _lock(db, marker):
    row = db.execute("SELECT epoch,active FROM sr_switch_trial.fence "
                     "WHERE singleton AND marker=%s FOR UPDATE", (marker,)).fetchone()
    _check(row is not None, 'marker')
    return row


def _transition(db, marker, epoch, active):
    with _transaction(db):
        current, enabled = _lock(db, marker)
        _check(enabled != active and (epoch > current if active else epoch == current), 'transition')
        db.execute("UPDATE sr_switch_trial.fence SET epoch=%s,active=%s WHERE singleton", (epoch, active))


def _write(db, marker, epoch, item):
    # Row lock lasts through commit. Fencing waits for any in-flight guarded write.
    with _transaction(db):
        if _lock(db, marker) != (epoch, True):
            return 'stale'
        inserted = db.execute("INSERT INTO sr_switch_trial.requests VALUES (%s,%s) "
                              "ON CONFLICT (id) DO NOTHING", item).rowcount
        return 'saved' if inserted else 'duplicate'


def _rows(db):
    return db.execute("SELECT id,payload FROM sr_switch_trial.requests ORDER BY id").fetchall()


def _copy(source, target, marker, expected, forward):
    with _transaction(source), _transaction(target):
        _check(_lock(source, marker) == ((1, True) if forward else (2, False)), 'source')
        _check(_lock(target, marker) == (1, False), 'target')
        rows = _rows(source)
        _check(rows == expected and _rows(target) == ([] if forward else rows[:1]), 'divergence')
        for item in rows:
            target.execute("INSERT INTO sr_switch_trial.requests VALUES (%s,%s) "
                           "ON CONFLICT (id) DO NOTHING", item)
        _check(_rows(target) == rows, 'copy')
    return len(rows)


def _cleanup(db, identity, marker, items):
    with _transaction(db):
        db.execute("LOCK TABLE sr_switch_trial.fence, sr_switch_trial.requests IN ACCESS EXCLUSIVE MODE")
        _check(_identity(db) == identity, 'cleanup-identity')
        _lock(db, marker)
        _check(all(row in items for row in _rows(db)), 'cleanup-content')
        db.execute("DROP TABLE sr_switch_trial.requests, sr_switch_trial.fence RESTRICT")
        db.execute("DROP SCHEMA sr_switch_trial RESTRICT")
    _check(db.execute("SELECT pg_catalog.to_regnamespace('sr_switch_trial') IS NULL").fetchone()
           == (True,), 'cleanup')


def _ms(start):
    return (monotonic_ns() - start) / 1_000_000


def run(a, b):
    """Run once, returning aggregates only. No blind cleanup on uncertain CREATE."""
    _check(a is not b, 'same-session')
    for db in (a, b):
        with _transaction(db):
            _check(db.execute("""
                SELECT current_setting('server_version_num')::int / 10000=17
                    AND session_user=current_user AND has_database_privilege(current_database(),'CREATE')
                    AND to_regnamespace('sr_switch_trial') IS NULL
                    AND NOT EXISTS (SELECT FROM pg_publication WHERE puballtables)
            """).fetchone() == (True,), 'preflight')

    marker = token_hex(24)
    items = [(i, token_hex(16)) for i in (1, 2, 3)]
    first, second, third = items
    a_id = _create(a, marker, True)
    try:
        b_id = _create(b, marker, False)
        try:
            _check(_write(a, marker, 1, first) == 'saved', 'baseline')
            start = monotonic_ns()
            forward = _copy(a, b, marker, items[:1], True)
            copy_ms = _ms(start)

            start = monotonic_ns()
            _transition(a, marker, 1, False)
            _check(_write(a, marker, 1, second) == 'stale', 'old-primary')
            _transition(b, marker, 2, True)
            _check(_write(b, marker, 2, second) == 'saved' and _rows(b) == items[:2], 'promote')
            switch_ms = _ms(start)
            _check(_write(b, marker, 2, second) == 'duplicate', 'replay-b')

            start = monotonic_ns()
            _transition(b, marker, 2, False)
            _check(_write(b, marker, 2, third) == 'stale', 'old-standby')
            reverse = _copy(b, a, marker, items[:2], False)
            _transition(a, marker, 3, True)
            _check(_write(a, marker, 2, third) == 'stale', 'old-epoch')
            _check(_write(a, marker, 3, second) == 'duplicate', 'replay-a')
            _check(_write(a, marker, 3, third) == 'saved' and _rows(a) == items, 'resume')
            return_ms = _ms(start)
        finally:
            _cleanup(b, b_id, marker, items)
    finally:
        _cleanup(a, a_id, marker, items)
    return dict(synthetic=True, productionAcceptance='unassessed',
                forwardRows=forward, reverseRows=reverse, staleRejected=3,
                duplicateRejected=2, cleanup=True, baselineCopyMs=copy_ms,
                failoverMs=switch_ms, failbackMs=return_ms)
