"""Single-point budget measurements inside test_cloud_cron's rollback-only lab."""
from pathlib import Path

QUERY = Path(__file__).with_name('cloud-budget.sql').read_text(encoding='utf8')


def _check(ok, field):
    if not ok:
        raise AssertionError('cloud-budget-' + field)


def check_budget(db, fixture_state):
    _check(db.info.server_version // 10000 == 17 and db.execute("""
        SELECT current_database()='offline_trial' AND current_user='sr_trial_admin'
           AND current_user=session_user AND inet_server_addr()=inet '127.0.0.1'
           AND current_setting('cluster_name') LIKE 'sr_lab_%'
           AND NOT EXISTS (SELECT FROM pg_extension
                            WHERE extname IN ('pg_cron','pg_net','supabase_vault'))
    """).fetchone() == (True,), 'lab')
    _check(QUERY.count('statement_timestamp()') == 1, 'clock')
    query = QUERY.replace('statement_timestamp()', "timestamptz '2026-11-01 05:59:30+00'")

    def expect(verdict, **fields):
        (point,), = db.execute(query).fetchall()
        _check(point['verdict'] == verdict, 'verdict-' + verdict)
        for name, wanted in fields.items():
            _check(type(point[name]) is type(wanted) and point[name] == wanted, name)
        return point

    def expiry(end):
        db.execute('UPDATE sr_cloud_clock.status SET renew_at=%s', (end,))
        fixture_state('expires=(SELECT renew_at FROM sr_cloud_clock.status)')

    def wait(minutes):
        db.execute("""
            UPDATE sr_cloud_clock.status SET outcome='paced',
                queued_at=timestamptz '2026-11-01 05:59:00+00' - %s * interval '1 minute'
        """, (minutes,))
        fixture_state("""
            snapshot=(SELECT queued_at+interval '1 second' FROM sr_cloud_clock.status),
            last_ok=(SELECT queued_at+interval '2 seconds' FROM sr_cloud_clock.status),
            last_nonce=(SELECT floor(extract(epoch FROM queued_at)) FROM sr_cloud_clock.status)
        """)
        db.execute("""
            UPDATE sr_cloud_clock.samples m SET outcome='paced',request_id=c.request_id,
                runs=s.runs,snapshot=s.snapshot,age_ms=ceil(extract(epoch FROM m.checked_at-s.snapshot)*1000)
            FROM sr_cloud_clock.status c JOIN sr_cloud.state s USING(id)
        """)

    with db.transaction(force_rollback=True):
        _check(db.execute(QUERY).fetchone()[0]['complete'] is False, 'unsettled')
        db.execute("SET LOCAL TIME ZONE 'America/New_York'")
        db.execute("TRUNCATE sr_cloud_clock.samples")
        db.execute("""
            INSERT INTO sr_cloud_clock.samples
                (minute_slot,checked_at,runs,snapshot,prior_age_ms,age_ms,level,
                 last_http,timed_out,outcome,consecutive,request_id)
            SELECT floor(extract(epoch FROM t)/60)::bigint % 4320,t,200,
                   t-interval '59 seconds',61000,59000,'ok',204,false,'queued',0,7
            FROM (SELECT timestamptz '2026-11-01 05:59:00.5+00' AS t) a
        """)
        db.execute("""
            UPDATE sr_cloud_clock.status SET windows=1,failures=0,last_failure=NULL,
                queued_at='2026-11-01 05:59:00+00',last_tick='2026-11-01 05:59:00.6+00',
                request_id=8,renew_at='2026-11-01 06:03:00+00'
        """)
        fixture_state("""
            snapshot='2026-11-01 05:59:01+00',last_ok='2026-11-01 05:59:02+00',
            last_nonce=(SELECT floor(extract(epoch FROM queued_at)) FROM sr_cloud_clock.status),
            runs=201,failures=0,reason='ok',budget=41943040,used=8388608,
            expires=(SELECT renew_at FROM sr_cloud_clock.status)
        """)
        # Fall-back in New York repeats the 01:00 hour during this interval.
        point = expect('covered', observedUtc='2026-11-01T05:59:30.000000Z',
                       minuteUtc='2026-11-01T05:59:00.000000Z',
                       expiresUtc='2026-11-01T06:03:00.000000Z',
                       windows=1, dailyBytes=33554432, budget=41943040, used=8388608,
                       runs=201, bytesLeft=33554432, complete=True, renewalReady=True,
                       renewed=True, ticksLeft=3, baseBytes=49152, baseMargin=33505280,
                       oneNormalMargin=33144832, oneAiMargin=32358400, tailPaced=False,
                       pacedWrites=1, pacedBytes=61440, pacedAiMargin=32329728, pacedAiCovered=True)
        _check(len(point) == 23, 'fields')
        # The same successful response may witness either of two planned
        # waits. No new run, snapshot, nonce or debit is attributed to them.
        for minutes in (1, 2):
            with db.transaction(force_rollback=True):
                wait(minutes)
                expect('covered', tailPaced=True, complete=True, bytesLeft=33554432,
                       runs=201, ticksLeft=3, pacedWrites=1, pacedAiCovered=True)
        with db.transaction(force_rollback=True):
            wait(3)
            expect('unconfirmed', tailPaced=False, complete=False, pacedAiCovered=None)
        invalid = [
            ('samples', "outcome='queued'"), ('samples', 'last_http=NULL'),
            ('samples', 'last_http=503'), ('samples', 'timed_out=true'),
            ('samples', 'timed_out=NULL'), ('samples', 'request_id=request_id-1'),
            ('samples', 'consecutive=1'), ('samples', 'runs=runs-1'),
            ('samples', "snapshot=snapshot-interval '1 ms'"), ('samples', 'age_ms=age_ms+1'),
            ('status', "outcome='queued'"), ('state', 'last_nonce=last_nonce-1'),
            ('state', "last_ok='2026-11-01 05:59:05+00'"),
        ]
        with db.transaction(force_rollback=True):
            wait(2)
            for table, setting in invalid:
                with db.transaction(force_rollback=True):
                    if table == 'state':
                        fixture_state(setting)
                    else:
                        db.execute('UPDATE sr_cloud_clock.' + table + ' SET ' + setting)
                    expect('unconfirmed', tailPaced=False, complete=False,
                           pacedWrites=None, pacedBytes=None, pacedAiMargin=None, pacedAiCovered=None)
            # Delay at sample creation is distinct from the later query time.
            for delay, ok in [('35 seconds', True), ('36 seconds', False)]:
                with db.transaction(force_rollback=True):
                    db.execute("UPDATE sr_cloud_clock.samples SET checked_at=checked_at+%s::interval, "
                               "age_ms=age_ms+extract(epoch FROM %s::interval)*1000", (delay,delay))
                    db.execute("UPDATE sr_cloud_clock.status SET last_tick=last_tick+%s::interval", (delay,))
                    later = query.replace('05:59:30+00', '05:59:45+00')
                    (result,), = db.execute(later).fetchall()
                    _check(result['tailPaced'] is ok and result['complete'] is ok, 'pace-age')
        with db.transaction(force_rollback=True):
            db.execute("UPDATE sr_cloud_clock.status SET windows=0")
            fixture_state("budget=67108864")
            expect('covered', windows=0, dailyBytes=33554432, renewalReady=True,
                   renewed=False, bytesLeft=58720256)
        with db.transaction(force_rollback=True):
            expiry('2026-11-01 06:00:00+00')
            fixture_state('used=budget')
            expect('due', ticksLeft=0, baseBytes=0, baseMargin=0,
                   oneNormalMargin=None, oneAiMargin=None, pacedWrites=0, pacedBytes=0,
                   pacedAiMargin=None, pacedAiCovered=None)
        with db.transaction(force_rollback=True):
            expiry('2026-11-02 05:59:00.000001+00')
            expect('covered', ticksLeft=1440, baseBytes=23592960, baseMargin=9961472,
                   pacedWrites=480, pacedBytes=29491200, pacedAiMargin=2899968, pacedAiCovered=True)
        with db.transaction(force_rollback=True):
            expiry('2026-11-01 06:04:00+00')
            for diff in (-1,0,1):
                fixture_state('used=budget-' + str(2*61440+1163264+diff))
                expect('covered', ticksLeft=4, pacedWrites=2, pacedBytes=122880,
                       pacedAiMargin=diff, pacedAiCovered=diff >= 0)
        with db.transaction(force_rollback=True):
            expiry('2026-11-01 05:59:30+00')
            expect('expired', renewalReady=False, renewed=False, ticksLeft=None)
        with db.transaction(force_rollback=True):
            # One microsecond after the boundary means one more possible debit.
            expiry('2026-11-01 06:00:00.000001+00')
            for cost, below, met in [(16384, 'base-risk', 'normal-risk'),
                                     (376832, 'normal-risk', 'ai-risk'),
                                     (1163264, 'ai-risk', 'covered')]:
                for left in (cost - 1, cost, cost + 1):
                    fixture_state('used=budget-' + str(left))
                    expect(below if left < cost else met, ticksLeft=1, baseBytes=16384,
                           baseMargin=left-16384, oneNormalMargin=left-376832,
                           oneAiMargin=left-1163264)
        states = [
            ("reason='started',failures=1", 'unconfirmed'),
            ("reason='budget',failures=1", 'held'),
            ('failures=5', 'paused'),
            ('last_nonce=last_nonce-60', 'unconfirmed'),
            ('last_ok=NULL', 'unconfirmed'),
            ('runs=200', 'unconfirmed'),
            ('used=budget+1', 'policy'),
        ]
        for setting, verdict in states:
            with db.transaction(force_rollback=True):
                fixture_state(setting)
                expect(verdict, ticksLeft=None, baseMargin=None, oneAiMargin=None)
        for setting, verdict in [('stopped=true', 'paused'), ('daily_bytes=0', 'policy'),
                                 ('renew_at=NULL', 'policy')]:
            with db.transaction(force_rollback=True):
                db.execute('UPDATE sr_cloud_clock.status SET ' + setting)
                expect(verdict, renewalReady=False, renewed=False, ticksLeft=None)
        with db.transaction(force_rollback=True):
            db.execute("DELETE FROM sr_cloud_clock.samples")
            expect('unconfirmed', complete=False, ticksLeft=None)
        with db.transaction(force_rollback=True):
            db.execute("DELETE FROM sr_cloud_clock.status")
            expect('unconfirmed', complete=False, renewalReady=False, ticksLeft=None)
        _check(expect('covered') == point, 'restore')
    return dict(thresholds=9, ticks=[0, 1, 3, 4, 1440], renewal=True, dst=True,
                pacedWaits=2, invalidWaits=len(invalid)+2, aiBoundaries=3,
                incomplete=True, rollback=True)
