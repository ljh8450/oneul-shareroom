CREATE TABLE team_entitlements (
    team_id UUID PRIMARY KEY REFERENCES teams (id),
    plan VARCHAR(5) NOT NULL CHECK (plan IN ('FREE', 'PAID', 'PILOT')),
    valid_until TIMESTAMPTZ,
    history_depth INTEGER CHECK (history_depth >= 0),
    search_enabled BOOLEAN NOT NULL,
    version_history_enabled BOOLEAN NOT NULL,
    audit_history_enabled BOOLEAN NOT NULL,
    metrics_enabled BOOLEAN NOT NULL
);

CREATE TABLE team_entitlement_changes (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL REFERENCES teams (id),
    actor_id UUID NOT NULL REFERENCES accounts (id),
    before_state JSONB NOT NULL,
    after_state JSONB NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX team_entitlement_changes_team_idx ON team_entitlement_changes (team_id, changed_at DESC, id DESC);

CREATE VIEW effective_team_entitlements AS
    SELECT t.id AS team_id, COALESCE(e.plan, 'PILOT') AS configured_plan, e.valid_until,
        COALESCE(e.valid_until <= CURRENT_TIMESTAMP, FALSE) AS expired,
        CASE WHEN e.valid_until <= CURRENT_TIMESTAMP THEN 'FREE' ELSE COALESCE(e.plan, 'PILOT') END AS plan,
        CASE WHEN e.valid_until <= CURRENT_TIMESTAMP THEN 3 ELSE e.history_depth END AS history_depth,
        CASE WHEN e.valid_until <= CURRENT_TIMESTAMP THEN FALSE ELSE COALESCE(e.search_enabled, TRUE) END AS search_enabled,
        CASE WHEN e.valid_until <= CURRENT_TIMESTAMP THEN FALSE ELSE COALESCE(e.version_history_enabled, TRUE) END AS version_history_enabled,
        CASE WHEN e.valid_until <= CURRENT_TIMESTAMP THEN FALSE ELSE COALESCE(e.audit_history_enabled, TRUE) END AS audit_history_enabled,
        CASE WHEN e.valid_until <= CURRENT_TIMESTAMP THEN FALSE ELSE COALESCE(e.metrics_enabled, FALSE) END AS metrics_enabled
    FROM teams t LEFT JOIN team_entitlements e ON e.team_id = t.id;

CREATE VIEW visible_team_meetings AS
    SELECT m.* FROM meetings m JOIN effective_team_entitlements e ON e.team_id = m.team_id
    WHERE m.status IN ('UNSCHEDULED', 'SCHEDULED') OR e.history_depth IS NULL
        OR m.id IN (SELECT recent.id FROM meetings recent WHERE recent.team_id = m.team_id
            AND recent.status IN ('COMPLETED', 'CANCELED') ORDER BY recent.updated_at DESC, recent.id LIMIT e.history_depth);

CREATE VIEW visible_team_materials AS
    SELECT m.* FROM materials m WHERE m.revoked_at IS NULL AND
    (EXISTS (SELECT 1 FROM visible_team_meetings source WHERE source.team_id = m.team_id AND source.id = m.source_meeting_id)
    OR EXISTS (
        SELECT 1 FROM meeting_materials link JOIN visible_team_meetings allowed ON allowed.team_id = link.team_id
            AND allowed.id = link.meeting_id WHERE link.team_id = m.team_id AND link.material_id = m.id
    ));

CREATE VIEW visible_template_versions AS
    SELECT v.* FROM template_versions v JOIN effective_team_entitlements e ON e.team_id = v.team_id
    WHERE e.version_history_enabled OR NOT EXISTS (
        SELECT 1 FROM template_versions newer WHERE newer.team_id = v.team_id AND newer.template_id = v.template_id
            AND newer.number > v.number);

CREATE VIEW visible_team_files AS
    SELECT f.* FROM file_assets f JOIN effective_team_entitlements e ON e.team_id = f.team_id
    WHERE f.revoked_at IS NULL AND (e.version_history_enabled OR NOT EXISTS (
        SELECT 1 FROM file_assets newer WHERE newer.root_id = f.root_id AND newer.version > f.version))
    AND (EXISTS (SELECT 1 FROM visible_team_meetings m WHERE m.team_id = f.team_id AND m.id = f.meeting_id)
        OR EXISTS (SELECT 1 FROM meeting_file_versions link JOIN visible_team_meetings m ON m.team_id = link.team_id
            AND m.id = link.meeting_id WHERE link.team_id = f.team_id AND link.file_id = f.id));

ALTER TABLE notice_dispatches ADD COLUMN created_at TIMESTAMPTZ, ADD COLUMN canceled_at TIMESTAMPTZ;

CREATE VIEW visible_team_audit_events AS
    SELECT e.team_id, e.id, 'ENTITLEMENT_CHANGED' AS kind, e.changed_at AS occurred_at, e.actor_id,
        NULL::uuid AS meeting_id, e.before_state, e.after_state, NULL::varchar AS previous_name, NULL::varchar AS new_name
    FROM team_entitlement_changes e
    UNION ALL
    SELECT e.team_id, e.id, e.kind, e.occurred_at, e.actor_id, NULL, NULL, NULL, e.previous_name, e.new_name
    FROM team_audit_events e
    UNION ALL
    SELECT e.team_id, md5('meeting_schedule_event:' || e.id)::uuid,
        CASE WHEN e.status = 'COMPLETED' THEN 'MEETING_FINALIZED' WHEN e.status = 'CANCELED' THEN 'MEETING_CANCELED'
            WHEN EXISTS (SELECT 1 FROM meeting_schedule_events earlier WHERE earlier.meeting_id = e.meeting_id
                AND earlier.status = 'SCHEDULED' AND earlier.id < e.id) THEN 'SCHEDULE_CHANGED'
            ELSE 'SCHEDULE_CONFIRMED' END,
        e.occurred_at, CASE WHEN e.status = 'COMPLETED' THEN m.completed_by END, e.meeting_id, NULL, NULL, NULL, NULL
    FROM meeting_schedule_events e JOIN visible_team_meetings m ON m.team_id = e.team_id AND m.id = e.meeting_id
    WHERE NOT e.imported AND e.status IN ('SCHEDULED', 'COMPLETED', 'CANCELED')
    UNION ALL
    SELECT p.team_id, p.id, 'MINUTES_PUBLISHED', p.published_at, NULL, p.meeting_id, NULL, NULL, NULL, NULL
    FROM minutes_publications p JOIN visible_team_meetings m ON m.team_id = p.team_id AND m.id = p.meeting_id
    UNION ALL
    SELECT d.team_id, md5(event.kind || ':' || d.id)::uuid, event.kind, event.occurred_at, NULL,
        d.meeting_id, NULL, NULL, NULL, NULL
    FROM notice_dispatches d
    CROSS JOIN LATERAL (VALUES ('NOTICE_CREATED', d.created_at), ('NOTICE_CANCELED', d.canceled_at)) event(kind, occurred_at)
    WHERE event.occurred_at IS NOT NULL AND (d.meeting_id IS NULL OR EXISTS (
        SELECT 1 FROM visible_team_meetings m WHERE m.team_id = d.team_id AND m.id = d.meeting_id));

CREATE TABLE team_usage_events (
    team_id UUID NOT NULL REFERENCES teams (id),
    kind VARCHAR(20) NOT NULL CHECK (kind IN ('TODAY_OPENED', 'SOURCE_OPENED', 'PREPARATION_STARTED',
        'MEETING_FINALIZED', 'PREPARATION_CAPTURED', 'MATERIAL_REUSED')),
    event_id UUID NOT NULL,
    event_date DATE NOT NULL,
    PRIMARY KEY (team_id, kind, event_id)
);
CREATE INDEX team_usage_events_report_idx ON team_usage_events (team_id, event_date, kind);
