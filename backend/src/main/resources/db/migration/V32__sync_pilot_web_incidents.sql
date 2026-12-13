CREATE FUNCTION sync_pilot_web_incident(
    p_episode uuid,
    p_detected timestamptz,
    p_recovered timestamptz,
    p_issue bigint,
    p_assigned boolean
) RETURNS uuid
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
DECLARE
    incident uuid;
    previous_issue bigint;
BEGIN
    IF p_episode IS NULL OR p_detected IS NULL OR NOT isfinite(p_detected)
        OR p_detected > CURRENT_TIMESTAMP + interval '5 minutes'
        OR (p_recovered IS NOT NULL AND (NOT isfinite(p_recovered)
            OR p_recovered < p_detected OR p_recovered > CURRENT_TIMESTAMP + interval '5 minutes'))
        OR ((p_issue IS NULL) <> (p_assigned IS NULL))
        OR (p_issue IS NOT NULL AND p_issue <= 0) THEN
        RAISE EXCEPTION 'Invalid pilot web incident receipt' USING ERRCODE = '22023';
    END IF;

    PERFORM pg_advisory_xact_lock(hashtextextended('incident/PILOT/UNAVAILABLE/WEB', 0));
    SELECT i.id, i.github_number INTO incident, previous_issue
    FROM incident_monitor_events e JOIN incidents i ON i.id = e.incident_id
    WHERE e.episode_id = p_episode AND i.environment = 'PILOT'
      AND i.kind = 'UNAVAILABLE' AND i.component = 'WEB'
    FOR UPDATE OF i;

    IF incident IS NULL THEN
        SELECT id, github_number INTO incident, previous_issue FROM incidents
        WHERE environment = 'PILOT' AND kind = 'UNAVAILABLE'
          AND component = 'WEB' AND recovered_at IS NULL
        FOR UPDATE;
        IF incident IS NULL THEN
            incident := gen_random_uuid();
            INSERT INTO incidents (id, environment, kind, component, impact, detected_at, ready_at)
            VALUES (incident, 'PILOT', 'UNAVAILABLE', 'WEB', 'SERVICE_WIDE', p_detected, CURRENT_TIMESTAMP);
        END IF;
        INSERT INTO incident_monitor_events (episode_id, incident_id) VALUES (p_episode, incident);
        INSERT INTO incident_actions (incident_id, action, occurred_at)
        VALUES (incident, 'MONITOR_DETECTED', p_detected);
    END IF;

    IF p_issue IS NOT NULL AND previous_issue IS DISTINCT FROM p_issue THEN
        IF previous_issue IS NOT NULL OR EXISTS (
            SELECT FROM incidents WHERE id = incident AND claim_token IS NOT NULL
        ) THEN
            RAISE EXCEPTION 'Pilot web incident already has a GitHub link or active delivery claim';
        END IF;
        UPDATE incidents SET github_state = 'LINKED', github_number = p_issue,
            github_url = 'https://github.com/ljh8450/oneul-shareroom/issues/' || p_issue,
            error_code = CASE WHEN p_assigned THEN NULL ELSE 'GITHUB_ASSIGNEE_NOT_APPLIED' END,
            attempt_count = greatest(attempt_count, 1)
        WHERE id = incident;
        INSERT INTO incident_actions (incident_id, action, occurred_at, error_code)
        VALUES (incident, 'LINKED', CURRENT_TIMESTAMP,
            CASE WHEN p_assigned THEN NULL ELSE 'GITHUB_ASSIGNEE_NOT_APPLIED' END);
    END IF;

    IF p_recovered IS NOT NULL THEN
        UPDATE incident_monitor_events SET recovered_at = p_recovered
        WHERE episode_id = p_episode AND recovered_at IS NULL;
        IF FOUND THEN
            INSERT INTO incident_actions (incident_id, action, occurred_at)
            VALUES (incident, 'MONITOR_RECOVERED', p_recovered);
            UPDATE incidents SET recovered_at = greatest(detected_at, p_recovered)
            WHERE id = incident AND recovered_at IS NULL AND NOT EXISTS (
                SELECT FROM incident_monitor_events WHERE incident_id = incident AND recovered_at IS NULL
            );
            IF FOUND THEN
                INSERT INTO incident_actions (incident_id, action, occurred_at)
                VALUES (incident, 'RECOVERY_CONFIRMED', p_recovered);
            END IF;
        END IF;
    END IF;
    RETURN incident;
END;
$$;

REVOKE ALL ON FUNCTION sync_pilot_web_incident(uuid, timestamptz, timestamptz, bigint, boolean) FROM PUBLIC;

DO $$
BEGIN
    EXECUTE format(
        'ALTER FUNCTION %I.sync_pilot_web_incident(uuid, timestamptz, timestamptz, bigint, boolean)
         SET search_path TO pg_catalog, %I, pg_temp', current_schema(), current_schema());
END;
$$;
