"""Exercise the real clock SQL inside a rollback-only loopback lab. No HTTP."""
import hmac
import json
import os
from pathlib import Path
import secrets

import psycopg


ROOT = Path(__file__).resolve().parent
PROJECT = 'a' * 20


def _check(ok, step):
    if not ok:
        raise RuntimeError('clock-lab-' + step)


def _mac(key, stamp):
    return hmac.digest(key.encode('ascii'), ('oneul-cloud-v1|' + stamp).encode('ascii'), 'sha256')


def _crypto(db, key):
    db.execute("CREATE SCHEMA extensions; GRANT USAGE ON SCHEMA extensions TO sr_trial_admin")
    try:
        with db.transaction():
            db.execute("CREATE EXTENSION pgcrypto WITH SCHEMA extensions")
        return True
    except (psycopg.errors.UndefinedFile, psycopg.errors.FeatureNotSupported):
        if os.name != 'nt':
            raise
    # Some Windows lab builds omit contrib. Match the exact input against
    # short-lived Python HMAC vectors there, and explicitly label this fallback.
    db.execute("""
        CREATE TABLE extensions.vectors(message text PRIMARY KEY, signature bytea);
        GRANT SELECT ON extensions.vectors TO sr_trial_admin;
        CREATE FUNCTION extensions.hmac(text,text,text) RETURNS bytea LANGUAGE sql AS $$
            SELECT signature FROM extensions.vectors WHERE message=$1 AND $3='sha256'
            AND $2=current_setting('sr.mock_tick_key')
        $$;
    """)
    db.execute("SELECT set_config('sr.mock_tick_key',%s,true)", (key,))
    now, = db.execute("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint").fetchone()
    with db.cursor() as cur:
        cur.executemany("INSERT INTO extensions.vectors VALUES (%s,%s)",
                        [('oneul-cloud-v1|' + str(t), _mac(key, str(t))) for t in range(now, now + 120)])
    return False


STUBS = """
CREATE SCHEMA vault;
CREATE TABLE vault.decrypted_secrets(name text PRIMARY KEY, decrypted_secret text NOT NULL);
CREATE SCHEMA cron;
CREATE TABLE cron.job(jobid bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    jobname text UNIQUE, schedule text, command text, database text DEFAULT current_database(),
    username text DEFAULT current_user, active boolean DEFAULT true);
CREATE FUNCTION cron.schedule(text,text,text) RETURNS bigint LANGUAGE sql AS $$
    INSERT INTO cron.job(jobname,schedule,command) VALUES ($1,$2,$3)
    ON CONFLICT (jobname) DO UPDATE SET schedule=$2,command=$3 RETURNING jobid
$$;
CREATE FUNCTION cron.alter_job(job_id bigint, schedule text DEFAULT NULL, command text DEFAULT NULL,
    database text DEFAULT NULL, username text DEFAULT NULL, active boolean DEFAULT NULL)
RETURNS void LANGUAGE sql AS $$
    UPDATE cron.job SET active=coalesce($6,cron.job.active) WHERE jobid=$1
$$;
CREATE SCHEMA net;
CREATE TABLE net._http_response(id bigint PRIMARY KEY, status_code integer, timed_out boolean);
CREATE TABLE net.queue(id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    url text, body jsonb, headers jsonb, timeout_milliseconds integer);
CREATE FUNCTION net.http_post(url text, body jsonb, headers jsonb, timeout_milliseconds integer)
RETURNS bigint LANGUAGE plpgsql AS $$
DECLARE receipt bigint;
BEGIN
    IF current_setting('sr.mock_failure',true)='on' THEN RAISE EXCEPTION 'synthetic failure'; END IF;
    INSERT INTO net.queue(url,body,headers,timeout_milliseconds) VALUES ($1,$2,$3,$4)
    RETURNING id INTO receipt;
    RETURN receipt;
END $$;
"""


def _renew_guard(db, fixture_state):
    patch = (ROOT / 'cloud-renew-guard.sql').read_text(encoding='utf8')

    def identity():
        return db.execute("""
            SELECT oid,proowner,proacl,proconfig,prosecdef,replace(prosrc,chr(13),'')
            FROM pg_proc WHERE oid='sr_cloud_clock.renew()'::regprocedure
        """).fetchone()

    original = identity()
    with db.transaction(force_rollback=True):
        db.execute(patch, prepare=False)
        _check(identity()[:-1] == original[:-1] and identity() != original, 'guard-identity')
    _check(identity() == original, 'guard-rollback')
    with db.transaction(force_rollback=True):
        db.execute(patch, prepare=False)
        try:
            with db.transaction(force_rollback=True):
                db.execute(patch, prepare=False)
        except psycopg.errors.RaiseException:
            pass
        else:
            raise RuntimeError('clock-lab-guard-reapply')
        db.execute("SET LOCAL sr.renew_guard='restore'")
        db.execute(patch, prepare=False)
        _check(identity() == original, 'guard-restore')
    db.execute(patch, prepare=False)
    for setting in ('stopped=true', 'daily_bytes=0', 'windows=1'):
        with db.transaction(force_rollback=True):
            # Disabled and stopped clocks must not renew even when overdue.
            offset = "interval '6 seconds'" if setting == 'windows=1' else "interval '-1 second'"
            db.execute("UPDATE sr_cloud_clock.status SET " + setting +
                       ", renew_at=clock_timestamp()+" + offset)
            fixture_state('expires=(SELECT renew_at FROM sr_cloud_clock.status)')
            before = db.execute("SELECT windows,renew_at FROM sr_cloud_clock.status").fetchone()
            db.execute("SELECT sr_cloud_clock.renew()")
            _check(db.execute("SELECT windows,renew_at FROM sr_cloud_clock.status").fetchone()
                   == before, 'guard-policy')
    with db.transaction(force_rollback=True):
        db.execute("UPDATE sr_cloud_clock.status SET renew_at=clock_timestamp()+interval '600 ms'")
        fixture_state('expires=(SELECT renew_at FROM sr_cloud_clock.status)')
        db.execute("""
            DO $probe$
            DECLARE due timestamptz; first_end timestamptz;
            BEGIN
                SELECT renew_at INTO STRICT due FROM sr_cloud_clock.status;
                IF due<=clock_timestamp() THEN RAISE EXCEPTION 'missed test window'; END IF;
                PERFORM sr_cloud_clock.renew();
                SELECT renew_at INTO STRICT first_end FROM sr_cloud_clock.status
                    WHERE windows=2 AND renew_at>=due+interval '24 hours';
                PERFORM sr_cloud_clock.renew();
                IF NOT EXISTS (SELECT FROM sr_cloud_clock.status c JOIN sr_cloud.state s USING(id)
                           WHERE c.windows=2 AND c.renew_at=first_end AND s.expires=first_end
                           AND s.budget=s.used+33554432 AND s.failures=1 AND s.reason='budget')
                THEN RAISE EXCEPTION 'renewed more than once or changed policy'; END IF;
            END
            $probe$;
        """)
    return dict(waited=True, once=True, earlyDenied=True, policies=3, rollback=True,
                restored=True, reapplyRejected=True)


def _window(db, fixture_state, tick, policy, stop):
    """Upgrade a running mock job. Leave the existing cron regression untouched."""
    patch = (ROOT / 'cloud-window.sql').read_text(encoding='utf8')

    def original():
        return db.execute("""
            SELECT to_regclass('sr_cloud_clock.samples') IS NULL,
                   pg_get_functiondef('sr_cloud_clock.dispatch()'::regprocedure)
        """).fetchone()

    def queue_count():
        return db.execute("SELECT count(*) FROM net.queue").fetchone()[0]

    def latest():
        return db.execute("""
            SELECT level,last_http,timed_out,outcome,consecutive,request_id
            FROM sr_cloud_clock.samples ORDER BY checked_at DESC LIMIT 1
        """).fetchone()

    before = original()
    with db.transaction(force_rollback=True):
        db.execute(patch, prepare=False)
        _check(not original()[0], 'window-created')
    _check(before[0] and original() == before, 'window-rollback')
    db.execute(patch, prepare=False)
    try:
        with db.transaction(force_rollback=True):
            db.execute(patch, prepare=False)
    except psycopg.errors.RaiseException:
        pass
    else:
        raise RuntimeError('clock-lab-window-reapply')
    _check(db.execute("""
        SELECT NOT has_table_privilege('sr_cloud_writer','sr_cloud_clock.samples','SELECT')
           AND NOT has_function_privilege('sr_cloud_writer','sr_cloud_clock.dispatch()','EXECUTE')
    """).fetchone() == (True,), 'window-private')

    # A transport success must not imply that the snapshot is current.
    previous, = db.execute("SELECT request_id FROM sr_cloud_clock.status").fetchone()
    db.execute("INSERT INTO net._http_response VALUES (%s,204,false)", (previous,))
    fixture_state("""
        budget=used+307200, reason='budget', failures=1, last_nonce=last_nonce-60,
        snapshot=clock_timestamp()-interval '310 seconds', prior_age_ms=45000
    """)
    pending = db.execute("SELECT * FROM sr_cloud.state").fetchone()
    queued = queue_count()
    for _ in range(5):
        tick('budget')
        _check(latest() == ('breach', 204, False, 'budget', 1, previous), 'window-stale')
    _check(queue_count() == queued and db.execute("SELECT * FROM sr_cloud.state").fetchone()
           == pending, 'window-held')
    # The five fast ticks may straddle a minute boundary.
    _check(db.execute("""
        SELECT count(*)=count(DISTINCT date_trunc('minute',checked_at))
           AND bool_and(minute_slot BETWEEN 0 AND 4319 AND runs=2 AND age_ms>=310000
                        AND prior_age_ms=45000 AND snapshot IS NOT NULL)
        FROM sr_cloud_clock.samples
    """).fetchone() == (True,), 'window-rotation')

    for setting, expected in [
        ("reason='transport', failures=4, budget=used+1163263", 'budget'),
        ("reason='budget', failures=4, budget=used+1163264", 'queued'),
        ("reason='transport', failures=5, budget=used+1163264", 'paused'),
        ("reason='budget', failures=5", 'paused'),
    ]:
        with db.transaction(force_rollback=True):
            fixture_state(setting)
            tick(expected)
            _check(queue_count() == queued + int(expected == 'queued'), 'window-threshold')

    for snapshot, level, http, timeout in [
        ("clock_timestamp()", 'ok', 503, False),
        ("clock_timestamp()-interval '150 seconds'", 'warning', None, True),
        ("clock_timestamp()-interval '250 seconds'", 'urgent', 204, False),
        ("NULL", 'missing', None, True),
    ]:
        with db.transaction(force_rollback=True):
            db.execute("UPDATE net._http_response SET status_code=%s,timed_out=%s", (http, timeout))
            fixture_state("snapshot=" + snapshot)
            tick('budget')
            _check(latest() == (level, http, timeout, 'budget', 1, previous), 'window-observation')
    with db.transaction(force_rollback=True):
        db.execute("SET LOCAL sr.cloud_daily_bytes='0'")
        db.execute(policy, prepare=False)
        fixture_state('expires=now()')
        tick('expired')
        _check(queue_count() == queued, 'window-expired')

    # Let dispatch itself renew the expired allowance. No operator changes
    # the prior budget failure or clears the worker's consecutive counter.
    db.execute("UPDATE sr_cloud_clock.status SET renew_at=clock_timestamp()-interval '1 second'")
    fixture_state('expires=(SELECT renew_at FROM sr_cloud_clock.status)')
    tick('queued')
    _check(queue_count() == queued + 1 and db.execute("""
        SELECT c.windows=1 AND s.expires=c.renew_at AND s.expires>clock_timestamp()
           AND s.budget-s.used=33554432 AND s.used=8388608 AND s.failures=1 AND s.reason='budget'
           AND c.request_id<>%s AND NOT pg_has_role('sr_cloud_owner','SET')
           AND NOT pg_has_role('sr_cloud_owner','USAGE')
        FROM sr_cloud.state s JOIN sr_cloud_clock.status c USING(id)
    """, (previous,)).fetchone() == (True,), 'window-resume')
    _check(latest() == ('breach', 204, False, 'queued', 1, previous), 'window-previous-response')
    print('CLOUD_RENEW_GUARD_CHECK', json.dumps(_renew_guard(db, fixture_state)), flush=True)
    import test_cloud_audit
    print('CLOUD_AUDIT_CHECK', json.dumps(test_cloud_audit.audit(db, fixture_state)), flush=True)
    import test_cloud_budget
    print('CLOUD_BUDGET_CHECK', json.dumps(test_cloud_budget.check_budget(db, fixture_state)), flush=True)
    import test_cloud_pacing
    print('CLOUD_PACING_CHECK', json.dumps(test_cloud_pacing.check_pacing(db, fixture_state, tick)), flush=True)
    import test_paced_day
    print('CLOUD_PACED_DAY', json.dumps(test_paced_day.check_day(db)), flush=True)
    import test_cloud_rows_day
    print('CLOUD_ROWS_DAY', json.dumps(test_cloud_rows_day.exercise(db)), flush=True)
    db.execute(stop, prepare=False)
    frozen = db.execute("SELECT * FROM sr_cloud_clock.samples ORDER BY minute_slot").fetchall()
    tick('stopped')
    _check(queue_count() == queued + 1 and frozen ==
           db.execute("SELECT * FROM sr_cloud_clock.samples ORDER BY minute_slot").fetchall(), 'window-stop')
    return dict(rollback=True, reapplyRejected=True, private=True, heldTicks=5, thresholds=4,
                levels=5, priorHttp=True, rotation=True, expired=True, dailyRecovery=True, stopped=True)


def test(b_admin):
    db = b_admin
    _check(db.autocommit and db.info.server_version // 10000 == 17 and db.execute("""
        SELECT current_database()='offline_trial' AND current_user='postgres'
            AND session_user=current_user AND inet_server_addr()=inet '127.0.0.1'
            AND NOT EXISTS (SELECT FROM pg_extension WHERE extname IN ('pg_net','pg_cron','supabase_vault'))
            AND EXISTS (SELECT FROM pg_roles WHERE rolname='sr_trial_admin' AND NOT rolsuper)
            AND EXISTS (SELECT FROM sr_cloud.state WHERE id=1 AND active)
    """).fetchone() == (True,), 'target')
    template = (ROOT / 'cloud-cron.sql').read_text(encoding='utf8')
    install = template.replace('PROJECT_REF', PROJECT)
    renew = (ROOT / 'cloud-renew.sql').read_text(encoding='utf8')
    start = (ROOT / 'cloud-start.sql').read_text(encoding='utf8')
    stop = (ROOT / 'cloud-stop.sql').read_text(encoding='utf8')
    key = secrets.token_hex(32)
    refusals = 0

    def refused(script):
        nonlocal refusals
        try:
            with db.transaction(force_rollback=True):
                db.execute(script, prepare=False)
        except psycopg.errors.RaiseException:
            refusals += 1
            return
        raise RuntimeError('clock-lab-expected-refusal')

    def fixture_state(setting):
        # Only the synthetic lab's bootstrap user may inject the worker's
        # state. Every real clock statement runs as the non-superuser.
        db.execute("SET LOCAL SESSION AUTHORIZATION DEFAULT")
        db.execute("UPDATE sr_cloud.state SET " + setting)
        db.execute("SET LOCAL SESSION AUTHORIZATION sr_trial_admin")

    def tick(outcome):
        db.execute("SELECT sr_cloud_clock.dispatch()")
        _check(db.execute("SELECT outcome FROM sr_cloud_clock.status").fetchone() == (outcome,), outcome)

    with db.transaction(force_rollback=True):
        real = _crypto(db, key)
        db.execute("SET LOCAL SESSION AUTHORIZATION sr_trial_admin")
        db.execute(STUBS, prepare=False)
        db.execute("INSERT INTO vault.decrypted_secrets VALUES ('oneul_cloud_tick',%s)", (key,))
        before = db.execute("SELECT * FROM sr_cloud.state").fetchone()
        refused(template)
        refused(template.replace('PROJECT_REF', 'invalid.host/'))
        with db.transaction(force_rollback=True):
            db.execute("SELECT cron.schedule('oneul-cloud-tick','0 0 * * *','SELECT 42')")
            refused(install)
            _check(db.execute("SELECT command FROM cron.job").fetchone() == ('SELECT 42',), 'preserve')
        db.execute(install, prepare=False)
        db.execute(renew, prepare=False)
        refused(install)
        refused(start)
        _check(db.execute("""
            SELECT NOT active AND NOT EXISTS (SELECT FROM net.queue)
                AND NOT has_function_privilege('sr_cloud_writer','sr_cloud_clock.dispatch()','EXECUTE')
                AND NOT has_table_privilege('sr_cloud_writer','sr_cloud_clock.status','SELECT')
                AND NOT has_schema_privilege('sr_cloud_writer','sr_cloud_clock','USAGE')
            FROM cron.job
        """).fetchone() == (True,), 'private')

        gates = [('active=false', 'inactive'), ('expires=now()', 'expired'),
                 ('runs=0,budget=used+8388607', 'budget'), ('runs=1,budget=used+16383', 'budget'),
                 ('failures=5', 'paused'), ('failures=6', 'paused'),
                 ('last_nonce=floor(extract(epoch FROM clock_timestamp()))::bigint+60', 'replay')]
        for setting, outcome in gates:
            with db.transaction(force_rollback=True):
                fixture_state(setting)
                tick(outcome)
                _check(db.execute("SELECT count(*) FROM net.queue").fetchone() == (0,), 'gated')
        for runs, available in [(0, 8388608), (1, 16384)]:
            with db.transaction(force_rollback=True):
                fixture_state(f'runs={runs},budget=used+{available},failures=4')
                tick('queued')
        with db.transaction(force_rollback=True):
            db.execute("UPDATE vault.decrypted_secrets SET decrypted_secret='bad'")
            tick('signature-error')
        db.execute("SET LOCAL sr.mock_failure='on'")
        tick('queue-error')
        db.execute("SET LOCAL sr.mock_failure='off'")
        tick('queued')
        url, body, headers, timeout = db.execute("""
            SELECT url, body, headers, timeout_milliseconds FROM net.queue q
            JOIN sr_cloud_clock.status s ON s.request_id=q.id
            WHERE s.queued=1 AND s.failures=1 AND s.last_failure IS NOT NULL
        """).fetchone()
        _check(url == 'https://' + PROJECT + '.supabase.co/functions/v1/oneul-cloud-sync'
               and body == {} and timeout == 50000, 'request')
        stamp = headers['x-oneul-time']
        _check(set(headers) == {'x-oneul-time', 'x-oneul-mac'} and stamp.isdecimal()
               and hmac.compare_digest(headers['x-oneul-mac'], _mac(key, stamp).hex()), 'signature')
        refused(start)  # A queue receipt alone cannot authorize the schedule.
        _check(db.execute("SELECT * FROM sr_cloud.state").fetchone() == before, 'heartbeat')
        db.execute("SELECT cron.schedule('unrelated','* * * * *','SELECT 1')")
        fixture_state("""
            runs=1,used=8388608,failures=0,reason='ok',root=repeat('a',64),pin=repeat('b',64),
            last_nonce=(SELECT floor(extract(epoch FROM queued_at)) FROM sr_cloud_clock.status),
            snapshot=clock_timestamp(),last_ok=clock_timestamp()
        """)
        for setting in ('last_nonce=last_nonce-1', "snapshot=now()-interval '121 seconds'",
                        "expires=now()+interval '100 seconds'", 'active=false', 'failures=1',
                        'budget=used+16383', 'pin=null'):
            with db.transaction(force_rollback=True):
                fixture_state(setting)
                refused(start)
        with db.transaction(force_rollback=True):
            db.execute("UPDATE cron.job SET command='SELECT 42' WHERE jobname='oneul-cloud-tick'")
            refused(start)
        db.execute(start, prepare=False)
        _check(db.execute("SELECT active FROM cron.job WHERE jobname='oneul-cloud-tick'").fetchone()
               == (True,), 'activate')
        refused(start)
        policy = (ROOT / 'cloud-continuous.sql').read_text(encoding='utf8')
        with db.transaction(force_rollback=True):
            db.execute("SET LOCAL sr.cloud_daily_bytes='33554432'")
            refused(policy)
            fixture_state('runs=2')
            db.execute(policy, prepare=False)
            with db.transaction(force_rollback=True):
                window = _window(db, fixture_state, tick, policy, stop)
            db.execute("UPDATE sr_cloud_clock.status SET renew_at=clock_timestamp()-interval '1 second'")
            fixture_state('expires=(SELECT renew_at FROM sr_cloud_clock.status),budget=used,last_nonce=last_nonce-60')
            db.execute("SELECT sr_cloud_clock.renew()")
            tick('queued')
            _check(db.execute("""SELECT s.used=8388608 AND s.budget-s.used=33554432
                     AND c.windows=1 AND s.expires=c.renew_at AND s.expires>now()
                     AND NOT pg_has_role('sr_cloud_owner','SET')
                     AND NOT pg_has_role('sr_cloud_owner','USAGE')
                     FROM sr_cloud.state s, sr_cloud_clock.status c""").fetchone()==(True,), 'renew')
            db.execute("SET LOCAL sr.cloud_daily_bytes='0'")
            db.execute(policy, prepare=False)
            fixture_state('expires=now()')
            tick('expired')
        with db.transaction(force_rollback=True):
            db.execute("UPDATE cron.job SET command='SELECT 42' WHERE jobname='oneul-cloud-tick'")
            refused(stop)
        db.execute(stop, prepare=False)
        refused(start)
        tick('stopped')
        _check(db.execute("SELECT jobname,active FROM cron.job ORDER BY jobid").fetchall()
               == [('oneul-cloud-tick', False), ('unrelated', True)], 'stop')
        _check(db.execute("SELECT count(*) FROM net.queue").fetchone() == (1,), 'stopped-queue')
    _check(db.execute("SELECT current_user='postgres' AND to_regnamespace('sr_cloud_clock') IS NULL")
           .fetchone() == (True,), 'rollback')
    print('CLOUD_WINDOW_CHECK', json.dumps(window), flush=True)
    return dict(realPgcrypto=real, signedRequest=True, refusals=refusals, gates=len(gates), private=True,
                chargeBoundaries=2, queueFailure=True, heartbeatUnchanged=True,
                gatedStart=True, dailyRenewal=True, scopedStop=True, rollback=True)
