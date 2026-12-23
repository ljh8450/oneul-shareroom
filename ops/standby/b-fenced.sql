-- B only, installed by subscriber.sql. This is a point-in-time check. Keep
-- connections fenced outside PostgreSQL until the operator approves cutover.
CREATE FUNCTION sr_guard.b_fenced() RETURNS boolean
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
    SELECT NOT EXISTS (
        -- PUBLIC often has CONNECT. Require NOLOGIN and no usable write grants,
        -- including inherited privileges and grants on individual columns.
        SELECT FROM pg_roles r WHERE r.rolname='shareroom_runtime'
        AND (r.rolcanlogin OR EXISTS (
            SELECT FROM pg_class t
            WHERE t.relnamespace IN ('shareroom_pilot'::regnamespace,'sr_guard'::regnamespace)
              AND CASE WHEN t.relkind='S' THEN has_sequence_privilege(r.oid,t.oid,'USAGE,UPDATE')
                       WHEN t.relkind IN ('r','p','v','f') THEN
                            has_table_privilege(r.oid,t.oid,'INSERT,UPDATE,DELETE,TRUNCATE')
                            OR has_any_column_privilege(r.oid,t.oid,'INSERT,UPDATE')
                       ELSE false END
        ))
    )
    AND NOT EXISTS (
        SELECT FROM pg_stat_activity a
        WHERE a.datname=current_database() AND a.pid<>pg_backend_pid()
          AND (a.backend_type='client backend' OR a.backend_type IS NULL)
    )
    AND NOT EXISTS (SELECT FROM pg_prepared_xacts WHERE database=current_database())
    AND NOT EXISTS (SELECT FROM pg_subscription WHERE subname<>'sr_v48_sub'
                    AND subdbid=(SELECT oid FROM pg_database WHERE datname=current_database()))
    AND (SELECT count(*) FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
         AND relkind='r' AND relpersistence='u')=3
    AND NOT EXISTS (SELECT FROM shareroom_pilot.meeting_media_peers)
    AND NOT EXISTS (SELECT FROM shareroom_pilot.meeting_media_signals)
    AND NOT EXISTS (SELECT FROM shareroom_pilot.native_screen_grants);
$$;
REVOKE ALL ON FUNCTION sr_guard.b_fenced() FROM PUBLIC;
