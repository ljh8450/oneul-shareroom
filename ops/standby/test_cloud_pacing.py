"""Run the real dispatch body on a virtual clock in the rollback-only PG17 cron lab."""
from datetime import timedelta
import hmac
from pathlib import Path

import psycopg


def _check(ok, step):
    if not ok:
        raise AssertionError('pace-' + step)


def check_pacing(db, fixture_state, tick):
    result = _check_policy(db, fixture_state, tick)
    with db.transaction(force_rollback=True):
        prior = Path(__file__).with_name('cloud-pacing.sql').read_text(encoding='utf8')
        optional = Path(__file__).with_name('cloud-segment-pacing.sql').read_text(encoding='utf8')
        # The optional patch must reject unpaced dispatch and an unexpected body.
        for stage in ('unpaced', 'modified'):
            try:
                with db.transaction(force_rollback=True):
                    if stage == 'modified':
                        db.execute(prior, prepare=False)
                        body, = db.execute("""
                            SELECT pg_get_functiondef('sr_cloud_clock.dispatch()'::regprocedure)
                        """).fetchone()
                        db.execute(body.replace('61440', '61441'), prepare=False)
                    db.execute(optional, prepare=False)
            except psycopg.errors.RaiseException:
                pass
            else:
                raise AssertionError('segment-pace-' + stage)
        db.execute(prior, prepare=False)
        result['segments'] = _check_policy(db, fixture_state, tick, segmented=True)
        from test_segment_day import exercise
        result['segmentDay'] = exercise(db)
    return result


def _check_policy(db, fixture_state, tick, segmented=False):
    _check(db.info.server_version // 10000 == 17 and db.execute("""
        SELECT current_database()='offline_trial' AND current_user='sr_trial_admin'
           AND current_user=session_user AND inet_server_addr()=inet '127.0.0.1'
           AND current_setting('cluster_name') LIKE 'sr_lab_%'
           AND NOT EXISTS (SELECT FROM pg_extension
                            WHERE extname IN ('pg_cron','pg_net','supabase_vault'))
    """).fetchone() == (True,), 'lab')
    name = 'cloud-segment-pacing.sql' if segmented else 'cloud-pacing.sql'
    patch = Path(__file__).with_name(name).read_text(encoding='utf8')

    def identity():
        return db.execute("""
            SELECT oid,proowner,proacl,proconfig,prosecdef,replace(prosrc,chr(13),'')
            FROM pg_proc WHERE oid='sr_cloud_clock.dispatch()'::regprocedure
        """).fetchone()

    def status():
        return db.execute("""
            SELECT queued,queued_at,request_id,(SELECT count(*) FROM net.queue)
            FROM sr_cloud_clock.status
        """).fetchone()

    def snapshot():
        return db.execute('SELECT * FROM sr_cloud.state').fetchone()

    original, previous, initial = identity(), status(), snapshot()
    with db.transaction(force_rollback=True):
        db.execute(patch, prepare=False)
        _check(identity()[:-1] == original[:-1] and identity() != original, 'identity')
        try:
            with db.transaction(force_rollback=True):
                db.execute(patch, prepare=False)
        except psycopg.errors.RaiseException:
            pass
        else:
            raise AssertionError('pace-reapply')
        db.execute("SET LOCAL sr.segment_pace_guard='restore'" if segmented else
                   "SET LOCAL sr.pace_guard='restore'")
        db.execute(patch, prepare=False)
        _check(identity() == original, 'restore')
    with db.transaction(force_rollback=True):
        db.execute(patch, prepare=False)
        _check(status() == previous and snapshot() == initial, 'upgrade-state')
        # Change the clock only after both production hash checks, never on a
        # persistent connection. The lab renewal deadline stays in the future.
        body, = db.execute("""
            SELECT pg_get_functiondef('sr_cloud_clock.dispatch()'::regprocedure)
        """).fetchone()
        clock = "current_setting('sr.test_clock')::timestamptz"
        _check('clock_timestamp()' in body, 'clock')
        db.execute(body.replace('clock_timestamp()', clock), prepare=False)
        db.execute("SET LOCAL TIME ZONE 'UTC'")
        start, = db.execute("SELECT date_trunc('minute',clock_timestamp())+interval '1 minute'").fetchone()
        db.execute("SELECT set_config('sr.test_clock',%s,true)", (start.isoformat(),))
        db.execute("TRUNCATE sr_cloud_clock.samples")
        db.execute("""
            UPDATE sr_cloud_clock.status SET outcome='queued',last_tick=%s,queued_at=%s,
                renew_at=%s,failures=0,last_failure=NULL
        """, (start-timedelta(seconds=60), start-timedelta(seconds=60), start+timedelta(minutes=12)))
        db.execute("""
            INSERT INTO net._http_response SELECT request_id,204,false FROM sr_cloud_clock.status
            ON CONFLICT (id) DO UPDATE SET status_code=204,timed_out=false
        """)
        fixture_state("""
            expires=(SELECT renew_at FROM sr_cloud_clock.status),
            snapshot=(SELECT queued_at+interval '1 second' FROM sr_cloud_clock.status),
            last_ok=(SELECT queued_at+interval '2 seconds' FROM sr_cloud_clock.status),
            last_nonce=(SELECT floor(extract(epoch FROM queued_at)) FROM sr_cloud_clock.status),
            runs=10,changed=2,reason='ok',failures=0,prior_age_ms=59000
        """)
        reserve, cost = 1163264, (16384 if segmented else 61440)

        def run(seconds, expected, level='ok'):
            at = start + timedelta(seconds=seconds)
            db.execute("SELECT set_config('sr.test_clock',%s,true)", (at.isoformat(),))
            # Windows bundles without pgcrypto use the cron lab's test vectors.
            mock, = db.execute("SELECT current_setting('sr.mock_tick_key',true)").fetchone()
            if mock:
                message = 'oneul-cloud-v1|' + str(int(at.timestamp()))
                db.execute('SET LOCAL SESSION AUTHORIZATION DEFAULT')
                db.execute("INSERT INTO extensions.vectors VALUES (%s,%s) ON CONFLICT DO NOTHING",
                           (message, hmac.digest(mock.encode(), message.encode(), 'sha256')))
                db.execute('SET LOCAL SESSION AUTHORIZATION sr_trial_admin')
            before, state = status(), snapshot()
            tick(expected)
            after = status()
            _check(state == snapshot(), 'worker-only-write')
            if expected == 'queued':
                _check(after[0] == before[0]+1 and after[1] == at and after[2] != before[2]
                       and after[3] == before[3]+1, 'dispatch')
            else:
                _check(after == before, 'retained-request')
            sample = db.execute("""
                SELECT outcome,level,request_id,runs,snapshot,last_http,timed_out
                FROM sr_cloud_clock.samples WHERE checked_at=%s
            """, (at,)).fetchone()
            _check(sample and sample[:3] == (expected,level,before[2]), 'sample')
            if expected == 'paced':
                _check(sample[3:] == (10,start-timedelta(seconds=59),204,False), 'paced-sample')

        thresholds = [
            (0,12,0,2), (0,6,0,2), (0,6,-1,3),
            (1,12,0,3), (2,6,0,3), (2,6,-1,3)
        ] if segmented else [
            (2,12,0,1), (2,12,-1,2), (2,6,0,2), (2,6,-1,3),
            (0,4,0,1), (0,4,-1,3)
        ]
        for changed, slots, delta, delay in thresholds:
            with db.transaction(force_rollback=True):
                fixture_state(f'changed={changed},budget=used+{reserve+slots*cost+delta}')
                for minute in range(delay):
                    run(60*minute, 'queued' if minute+1 == delay else 'paced',
                        'warning' if minute == 2 else 'ok')
                _check(db.execute("SELECT count(*) FROM sr_cloud_clock.samples").fetchone()
                       == (delay,), 'minute-coverage')

        fixture_state(f'budget=used+{reserve+4*cost}')
        gates = [
            ('state','active=false','inactive'), ('state','failures=5','paused'),
            ('state','budget=used+16383','budget'),
            ('state',"failures=1,reason='budget',budget=used+1163263",'budget'),
            ('state',"failures=1,reason='transport'",'queued'),
            ('state',"reason='transport'",'queued'),
            ('state','changed=NULL','queued'), ('state','changed=-1','queued'),
            ('state','last_ok=to_timestamp(last_nonce-1)','queued'),
            ('state','last_ok=to_timestamp(last_nonce+61)','queued'),
            ('state','snapshot=to_timestamp(last_nonce-6)','queued'),
            ('state','snapshot=to_timestamp(last_nonce+61)','queued'),
            ('state',"expires=expires-interval '1 second'",'queued'),
            ('state','expires=to_timestamp(last_nonce)','expired'),
            ('state','last_nonce=last_nonce-1','queued'),
            ('state','last_nonce=last_nonce+60','replay'),
            ('status','daily_bytes=0','queued'),
            ('status',"outcome='paced'",'queued'),
            ('status',"outcome='queue-error'",'queued'),
            ('status',"last_tick=last_tick-interval '1 minute'",'queued'),
            ('response','status_code=503','queued'), ('response','timed_out=true','queued'),
            ('response','timed_out=NULL','queued')
        ]
        for kind, setting, expected in gates:
            with db.transaction(force_rollback=True):
                if kind == 'state':
                    fixture_state(setting)
                else:
                    table = 'sr_cloud_clock.status' if kind == 'status' else 'net._http_response'
                    db.execute('UPDATE ' + table + ' SET ' + setting)
                run(0, expected)
        with db.transaction(force_rollback=True):
            db.execute("DELETE FROM net._http_response")
            run(0, 'queued')
        # A late second wait must become an actual request at 150 seconds.
        with db.transaction(force_rollback=True):
            run(0, 'paced')
            run(91, 'queued', 'warning')
        # The persisted level follows the existing 120s history convention.
        # External warning delivery uses its own threshold outside dispatch.
        levels = [(119,'ok'),(120,'warning'),(209,'warning'),(210,'warning'),
                  (240,'urgent'),(300,'urgent'),(301,'breach')]
        for seconds, level in levels:
            with db.transaction(force_rollback=True):
                fixture_state(f"snapshot=to_timestamp(last_nonce+60)-interval '{seconds} seconds'")
                run(0, 'queued', level)
        with db.transaction(force_rollback=True):
            db.execute("UPDATE sr_cloud_clock.status SET stopped=true,outcome='stopped'")
            frozen = status()
            tick('stopped')
            _check(db.execute('SELECT count(*) FROM sr_cloud_clock.samples').fetchone() == (0,)
                   and status() == frozen, 'stop')
    _check(identity() == original and status() == previous and snapshot() == initial, 'rollback')
    return dict(cadence=[2,3] if segmented else [1,2,3], thresholds=len(thresholds), gates=len(gates)+1, levels=len(levels), stale=True,
                retained=True, stopped=True, restored=True, reapplyRejected=True, rollback=True)
