"""Run under test_cloud_cron._window on a disposable loopback PG17 only."""
from pathlib import Path


QUERY = Path(__file__).with_name('cloud-audit.sql').read_text(encoding='utf8')


def _check(ok, name):
    if not ok:
        raise AssertionError('cloud-audit-' + name)


def audit(db, fixture_state):
    _check(db.info.server_version // 10000 == 17 and db.execute("""
        SELECT current_database()='offline_trial' AND current_user='sr_trial_admin'
           AND current_user=session_user AND inet_server_addr()=inet '127.0.0.1'
           AND current_setting('cluster_name') LIKE 'sr_lab_%'
           AND NOT EXISTS (SELECT FROM pg_extension
                            WHERE extname IN ('pg_cron','pg_net','supabase_vault'))
    """).fetchone() == (True,), 'lab')
    # Freeze only the statement clock, so crossing a minute during CI cannot
    # change a result. Deliberately include a repeated hour in local time.
    _check(QUERY.count('statement_timestamp()') == 1, 'time-source')
    query = QUERY.replace('statement_timestamp()', "timestamptz '2026-11-01 06:15:30+00'")

    def expect(verdict, **values):
        (result,), = db.execute(query).fetchall()
        _check(result['verdict'] == verdict, 'verdict-' + verdict)
        for field, value in values.items():
            _check(type(result[field]) is type(value) and result[field] == value, field)
        return result

    with db.transaction(force_rollback=True):
        # Exercise the actual query once too, before changing the fixture.
        _check(db.execute(QUERY).fetchone()[0]['verdict'] != 'ok', 'refuse-unhealthy-clock')
        db.execute("SET LOCAL TIME ZONE 'America/New_York'")
        db.execute("TRUNCATE sr_cloud_clock.samples")
        with db.transaction(force_rollback=True):
            fixture_state("snapshot=NULL,prior_age_ms=NULL")
            expect('unconfirmed', minutes=0, missing=1440, tailOk=False, maxMs=None)
        db.execute("""
            INSERT INTO sr_cloud_clock.samples
                (minute_slot,checked_at,runs,snapshot,prior_age_ms,age_ms,level,
                 last_http,timed_out,outcome,consecutive,request_id)
            SELECT floor(extract(epoch FROM t)/60)::bigint % 4320,t,n,
                   t-interval '59.5 seconds',61000,59500,'ok',204,false,'queued',0,n+100
            FROM generate_series(1,4320) n
            CROSS JOIN LATERAL (SELECT timestamptz '2026-11-01 06:15:00.5+00'
                                       - (4320-n)*interval '1 minute' AS t) a
        """)
        db.execute("""
            UPDATE sr_cloud_clock.status SET windows=1,failures=0,last_failure=NULL,
              queued_at='2026-11-01 06:15:00+00',last_tick='2026-11-01 06:15:00.6+00',
              request_id=4421,renew_at='2026-11-01 20:00:00+00'
        """)
        fixture_state("""
            snapshot='2026-11-01 06:15:01+00',last_ok='2026-11-01 06:15:02+00',
            prior_age_ms=61000,runs=4321,failures=0,reason='ok',
            expires=(SELECT renew_at FROM sr_cloud_clock.status)
        """)
        baseline = expect('ok', minutes=1440, missing=0, bad=0, unknown=0, jumps=0,
                          firstRun=2880, lastRun=4319, runs=4321, maxMs=61000,
                          pacedMinutes=0, tailPaced=False,
                          tailOk=True, ageMs=29000, tailMaxMs=61000, renewed=True,
                          active=True, endUtc='2026-11-01T06:15Z', bytesLeft=33554432)
        _check(set(baseline) == {
            'verdict', 'endUtc', 'minutes', 'missing', 'unknown', 'bad', 'jumps',
            'missingOrDuplicateRequests', 'maxMs', 'ge120s', 'ge240s', 'gt300s',
            'firstRun', 'lastRun', 'tailOk', 'tailMaxMs', 'ageMs', 'runs', 'failed',
            'dispatchErrors', 'active', 'renewals', 'renewed', 'bytesLeft',
            'pacedMinutes', 'tailPaced'
        }, 'public-fields')
        # Full ring contains 2879 earlier minutes, plus one open minute.
        with db.transaction(force_rollback=True):
            db.execute("UPDATE sr_cloud_clock.samples SET prior_age_ms=900000 WHERE runs<2880")
            _check(expect('ok') == baseline, 'outside-window')
            db.execute("DELETE FROM sr_cloud_clock.samples WHERE runs IN (2880,3010,4319)")
            expect('unconfirmed', minutes=1437, missing=3, jumps=2)
        with db.transaction(force_rollback=True):
            db.execute("DELETE FROM sr_cloud_clock.samples WHERE runs=4320")
            expect('unconfirmed', minutes=1440, missing=0, tailOk=False)
        with db.transaction(force_rollback=True):
            db.execute("UPDATE sr_cloud_clock.samples SET checked_at='2026-11-02 06:15:00+00' WHERE runs=1")
            expect('unconfirmed', minutes=1440, missing=0, tailOk=False)
        with db.transaction(force_rollback=True):
            db.execute("""
                UPDATE sr_cloud_clock.samples
                SET checked_at=checked_at-interval '1 minute',snapshot=snapshot-interval '1 minute'
                WHERE runs=3456
            """)
            expect('unconfirmed', minutes=1440, missing=1, unknown=1)

        for age in [119999, 120000, 239999, 240000, 300000, 300001]:
            with db.transaction(force_rollback=True):
                db.execute("UPDATE sr_cloud_clock.samples SET prior_age_ms=%s WHERE runs=4000", (age,))
                expect('breach' if age > 300000 else 'review' if age >= 120000 else 'ok',
                       maxMs=age, ge120s=int(age >= 120000), ge240s=int(age >= 240000),
                       gt300s=int(age > 300000))

        cases = [
            ("last_http=503", 'review', dict(bad=1)),
            ("timed_out=NULL", 'review', dict(bad=1)),
            ("last_http=NULL", 'review', dict(bad=1)),
            ("outcome='budget'", 'review', dict(bad=1)),
            ("consecutive=1", 'review', dict(bad=1)),
            ("runs=runs-1", 'review', dict(jumps=2)),
            ("request_id=request_id-1", 'unconfirmed', dict(missingOrDuplicateRequests=1)),
            ("request_id=NULL", 'unconfirmed', dict(unknown=1)),
            ("level='urgent'", 'unconfirmed', dict(unknown=1)),
            ("age_ms=1", 'unconfirmed', dict(unknown=1)),
            ("snapshot=NULL", 'unconfirmed', dict(unknown=1)),
            ("prior_age_ms=NULL", 'unconfirmed', dict(unknown=1)),
            ("snapshot=checked_at+interval '1 second',age_ms=-1000", 'unconfirmed', dict(unknown=1)),
        ]
        for setting, verdict, fields in cases:
            with db.transaction(force_rollback=True):
                db.execute('UPDATE sr_cloud_clock.samples SET ' + setting + ' WHERE runs=4000')
                expect(verdict, **fields)
        tail_cases = [
            ("runs=runs-1", 'unconfirmed', dict(tailOk=False)),
            ("snapshot='2026-11-01 06:10:29+00'", 'breach', dict(tailMaxMs=301000)),
            ("prior_age_ms=300001", 'breach', dict(tailMaxMs=300001)),
            ("reason='started',failures=1", 'review', dict(active=False)),
            ("expires='2026-11-01 06:15:30+00'", 'review', dict(active=False, renewed=False)),
            ("used=budget-16383", 'review', dict(active=False)),
            ("last_ok=NULL", 'unconfirmed', dict(tailOk=False, renewed=False)),
        ]
        for setting, verdict, fields in tail_cases:
            with db.transaction(force_rollback=True):
                fixture_state(setting)
                expect(verdict, **fields)
        with db.transaction(force_rollback=True):
            db.execute("UPDATE sr_cloud_clock.status SET windows=0")
            expect('review', renewed=False)
        with db.transaction(force_rollback=True):
            db.execute("UPDATE cron.job SET active=false WHERE jobname='oneul-cloud-tick'")
            expect('review', active=False)
        with db.transaction(force_rollback=True):
            db.execute("DELETE FROM sr_cloud_clock.status")
            expect('unconfirmed', active=False, renewed=False, tailOk=False)
        # One committed response is observed three times across two planned
        # holds. A new commit and request must follow the next queued tick.
        with db.transaction(force_rollback=True):
            db.execute("""
                UPDATE sr_cloud_clock.samples SET
                    outcome=CASE WHEN runs IN (4317,4318) THEN 'paced' ELSE 'queued' END,
                    request_id=4417,runs=4317,snapshot='2026-11-01 06:11:01+00',
                    age_ms=59500+(runs-4317)*60000,
                    level=CASE WHEN runs=4319 THEN 'warning' ELSE 'ok' END
                WHERE runs BETWEEN 4317 AND 4319
            """)
            db.execute("""
                UPDATE sr_cloud_clock.samples SET runs=4318,request_id=4418,prior_age_ms=181000
                WHERE runs=4320
            """)
            db.execute("UPDATE sr_cloud_clock.status SET request_id=4419")
            fixture_state('runs=4319')
            expect('review', minutes=1440, pacedMinutes=2, tailPaced=False, tailOk=True,
                   bad=0, jumps=0, unknown=0, missingOrDuplicateRequests=0,
                   ge120s=1, maxMs=179500, tailMaxMs=181000)
            hold_cases = [
                ('last_http=NULL', 'review', dict(bad=1)),
                ('timed_out=true', 'review', dict(bad=1)),
                ('request_id=4422', 'unconfirmed', dict(missingOrDuplicateRequests=2)),
                ('runs=runs+1', 'review', dict(jumps=2)),
                ("snapshot=snapshot+interval '1 second',age_ms=age_ms-1000",
                 'review', dict(jumps=2)),
                ('prior_age_ms=240000', 'review', dict(jumps=2, ge240s=1)),
                ('prior_age_ms=300001', 'breach', dict(jumps=2, gt300s=1)),
            ]
            for setting, verdict, fields in hold_cases:
                with db.transaction(force_rollback=True):
                    db.execute('UPDATE sr_cloud_clock.samples SET ' + setting +
                               " WHERE checked_at='2026-11-01 06:13:00.5+00'")
                    expect(verdict, **fields)
        # The first closed minute must not be allowed to hide a third hold.
        with db.transaction(force_rollback=True):
            db.execute("""
                UPDATE sr_cloud_clock.samples
                SET runs=2881,request_id=2981,snapshot=checked_at-
                        (15+(runs-2878)*60)*interval '1 second',
                    age_ms=15000+(runs-2878)*60000,
                    level=CASE WHEN runs>=2880 THEN 'warning' ELSE 'ok' END,
                    outcome=CASE WHEN runs<2881 THEN 'paced' ELSE 'queued' END
                WHERE runs BETWEEN 2878 AND 2881
            """)
            expect('unconfirmed', pacedMinutes=1, unknown=1, jumps=0,
                   missingOrDuplicateRequests=0)
        # A current hold leaves the previous committed state untouched.
        with db.transaction(force_rollback=True):
            db.execute("UPDATE sr_cloud_clock.samples SET outcome='paced' WHERE runs=4320")
            db.execute("""
                UPDATE sr_cloud_clock.status SET outcome='paced', request_id=4420,
                    queued_at='2026-11-01 06:14:00+00'
            """)
            fixture_state("""
                runs=4320,snapshot='2026-11-01 06:14:01+00',last_ok='2026-11-01 06:14:02+00',
                last_nonce=(SELECT floor(extract(epoch FROM queued_at)) FROM sr_cloud_clock.status)
            """)
            expect('ok', tailPaced=True, pacedMinutes=0, tailOk=True, ageMs=89000, active=True)
            for field in ('runs=runs+1', "snapshot=snapshot+interval '1 second'",
                          'prior_age_ms=1', 'last_nonce=last_nonce-1'):
                with db.transaction(force_rollback=True):
                    fixture_state(field)
                    expect('unconfirmed', tailOk=False)
            for field in ('request_id=4421', "queued_at='2026-11-01 06:13:00+00'", "outcome='queued'"):
                with db.transaction(force_rollback=True):
                    db.execute("UPDATE sr_cloud_clock.status SET " + field)
                    expect('unconfirmed', tailOk=False)
            with db.transaction(force_rollback=True):
                db.execute("UPDATE sr_cloud_clock.samples SET last_http=503 WHERE runs=4320")
                expect('unconfirmed', tailOk=False)
            db.execute("UPDATE sr_cloud_clock.samples SET outcome='paced' WHERE runs=4319")
            db.execute("""
                UPDATE sr_cloud_clock.samples SET runs=4319, request_id=4419,
                    snapshot='2026-11-01 06:13:01+00',age_ms=119500 WHERE runs=4320
            """)
            db.execute("""
                UPDATE sr_cloud_clock.status SET request_id=4419,queued_at='2026-11-01 06:13:00+00'
            """)
            fixture_state("""
                runs=4319,snapshot='2026-11-01 06:13:01+00',last_ok='2026-11-01 06:13:02+00',
                last_nonce=(SELECT floor(extract(epoch FROM queued_at)) FROM sr_cloud_clock.status)
            """)
            expect('review', tailPaced=True, pacedMinutes=1, tailOk=True, active=True,
                   jumps=0, missingOrDuplicateRequests=0, ageMs=149000)
            # The recorded age at the decision boundary may include up to
            # five seconds of sampling delay. Reading the result later is safe.
            later = query.replace('06:15:30+00', '06:15:45+00')
            for age, valid in [(155000, True), (155001, False)]:
                with db.transaction(force_rollback=True):
                    db.execute("""
                        UPDATE sr_cloud_clock.samples
                        SET checked_at=snapshot+%s*interval '1 ms',age_ms=%s,level='warning'
                        WHERE checked_at='2026-11-01 06:15:00.5+00'
                    """, (age, age))
                    db.execute("UPDATE sr_cloud_clock.status SET last_tick='2026-11-01 06:15:37+00'")
                    (result,), = db.execute(later).fetchall()
                    _check(result['tailOk'] is valid and result['tailPaced']
                           and result['verdict'] == ('review' if valid else 'unconfirmed'), 'paced-age')
            db.execute("UPDATE sr_cloud_clock.samples SET outcome='paced' WHERE runs=4318")
            expect('unconfirmed', tailPaced=True, tailOk=False)
        _check(expect('ok') == baseline, 'baseline-restored')
    return dict(minutes=1440, slots=4320, boundaries=6, sampleCases=len(cases),
                tailCases=len(tail_cases), renewal=True, dst=True, sparse=True, rollback=True,
                pacedCases=len(hold_cases), pacedTail=True, pacedBoundary=True)
