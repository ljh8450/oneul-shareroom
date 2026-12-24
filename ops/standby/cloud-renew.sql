-- Same transaction as cloud-cron.sql. Continuous mode is OFF until an operator
-- confirms the first replay, the live budget and an active, healthy trial.
SET LOCAL search_path = pg_catalog, pg_temp;
ALTER TABLE sr_cloud_clock.status
    ADD COLUMN daily_bytes integer NOT NULL DEFAULT 0
        CHECK (daily_bytes=0 OR daily_bytes BETWEEN 25165824 AND 41943040),
    ADD COLUMN renew_at timestamptz,
    ADD COLUMN windows bigint NOT NULL DEFAULT 0;

CREATE FUNCTION sr_cloud_clock.renew() RETURNS void
LANGUAGE plpgsql SECURITY INVOKER SET search_path=pg_catalog AS $renew$
DECLARE
    policy sr_cloud_clock.status%ROWTYPE;
    operator_id oid := session_user::regrole;
    owner_id oid := 'sr_cloud_owner'::regrole;
    new_end timestamptz;
BEGIN
    SELECT * INTO STRICT policy FROM sr_cloud_clock.status WHERE id=1 FOR UPDATE;
    IF policy.daily_bytes=0 OR policy.stopped OR policy.renew_at IS NULL
       OR policy.renew_at>clock_timestamp() THEN RETURN; END IF;
    -- Never re-enable a manual stop, buy back missed days, or clear failure history.
    IF current_user<>session_user OR current_setting('server_version_num')::int/10000<>17
       OR NOT ((current_user='postgres' AND current_database()='postgres')
               OR (current_user='sr_trial_admin' AND current_database()='offline_trial'))
       OR NOT pg_try_advisory_xact_lock(226,248)
       OR pg_has_role(operator_id,owner_id,'SET') OR pg_has_role(operator_id,owner_id,'USAGE')
       OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=operator_id
                      AND admin_option AND NOT (set_option OR inherit_option))
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid='sr_cloud.state'::regclass
                  AND relkind='r' AND relowner=owner_id AND relpersistence='p'
                  AND NOT (relhasrules OR relhastriggers OR relrowsecurity OR relhassubclass))
       OR NOT EXISTS (SELECT FROM cron.job WHERE jobid=policy.job_id AND jobname='oneul-cloud-tick'
                      AND database=current_database() AND username=current_user AND active
                      AND schedule='* * * * *' AND command='SELECT sr_cloud_clock.dispatch()')
    THEN RAISE EXCEPTION 'unexpected renewal target'; END IF;
    IF NOT EXISTS (SELECT FROM sr_cloud.state WHERE id=1 AND active AND runs>0
                   AND failures<5 AND expires=policy.renew_at AND used BETWEEN 0 AND budget)
    THEN RETURN; END IF;
    GRANT sr_cloud_owner TO CURRENT_USER WITH SET TRUE, INHERIT FALSE;
    SET LOCAL ROLE sr_cloud_owner;
    new_end := clock_timestamp()+interval '24 hours';
    UPDATE ONLY sr_cloud.state SET expires=new_end, budget=used+policy.daily_bytes
      WHERE id=1 AND active AND runs>0 AND failures<5 AND expires=policy.renew_at
            AND used BETWEEN 0 AND budget;
    IF NOT FOUND THEN RAISE EXCEPTION 'concurrent gate change'; END IF;
    RESET ROLE;
    GRANT sr_cloud_owner TO CURRENT_USER WITH SET FALSE, INHERIT FALSE;
    IF EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=operator_id
               AND grantor=operator_id AND NOT admin_option)
    THEN REVOKE sr_cloud_owner FROM CURRENT_USER GRANTED BY CURRENT_USER; END IF;
    IF current_user<>session_user OR pg_has_role(operator_id,owner_id,'SET')
       OR pg_has_role(operator_id,owner_id,'USAGE')
       OR (SELECT count(*) FROM pg_auth_members WHERE roleid=owner_id)<>1
    THEN RAISE EXCEPTION 'unexpected renewal privileges'; END IF;
    UPDATE sr_cloud_clock.status SET windows=windows+1,renew_at=new_end WHERE id=1;
END
$renew$;
REVOKE ALL ON FUNCTION sr_cloud_clock.renew() FROM PUBLIC;
DO $acl$
DECLARE grantee_name name;
BEGIN
    FOR grantee_name IN SELECT rolname FROM pg_roles
                         WHERE rolname IN ('anon','authenticated','service_role')
    LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION sr_cloud_clock.renew() FROM %I',grantee_name);
    END LOOP;
    IF EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
                aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
               WHERE p.oid='sr_cloud_clock.renew()'::regprocedure AND a.grantee<>current_user::regrole)
    THEN RAISE EXCEPTION 'unsafe renewal ACL'; END IF;
END
$acl$;
