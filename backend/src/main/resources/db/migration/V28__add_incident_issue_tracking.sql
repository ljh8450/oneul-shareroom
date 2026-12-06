CREATE TABLE incident_operators (
    account_id UUID PRIMARY KEY REFERENCES accounts (id),
    granted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at TIMESTAMPTZ
);

CREATE TABLE incidents (
    id UUID PRIMARY KEY,
    environment VARCHAR(10) NOT NULL CHECK (environment IN ('LOCAL', 'PILOT', 'PRODUCTION')),
    kind VARCHAR(18) NOT NULL CHECK (kind IN ('UNAVAILABLE', 'REQUEST_FAILURE', 'DELIVERY_DELAY', 'WORKFLOW_FAILURE')),
    component VARCHAR(12) NOT NULL CHECK (component IN ('WEB', 'ACCOUNT', 'MEETING', 'PUSH')),
    impact VARCHAR(12) NOT NULL CHECK (impact IN ('SINGLE_CASE', 'PARTIAL', 'SERVICE_WIDE')),
    detected_at TIMESTAMPTZ NOT NULL,
    recovered_at TIMESTAMPTZ,
    github_state VARCHAR(10) NOT NULL DEFAULT 'READY'
        CHECK (github_state IN ('READY', 'CREATING', 'CHECK', 'CHECKING', 'LINKED', 'BLOCKED', 'MANUAL')),
    ready_at TIMESTAMPTZ NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    check_count INTEGER NOT NULL DEFAULT 0 CHECK (check_count >= 0),
    first_attempt_at TIMESTAMPTZ,
    lease_until TIMESTAMPTZ,
    claim_token UUID,
    github_number BIGINT CHECK (github_number > 0),
    github_url VARCHAR(500),
    error_code VARCHAR(64),
    CHECK ((github_state IN ('CREATING', 'CHECKING')) = (claim_token IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK ((github_state = 'LINKED') = (github_number IS NOT NULL AND github_url IS NOT NULL))
);
CREATE UNIQUE INDEX incidents_open_fingerprint_idx ON incidents (environment, kind, component) WHERE recovered_at IS NULL;
CREATE INDEX incidents_relay_idx ON incidents (environment, ready_at, id) WHERE github_state IN ('READY', 'CHECK');
CREATE INDEX incidents_list_idx ON incidents (environment, detected_at DESC, id DESC);

CREATE TABLE incident_ticket_links (
    ticket_id UUID PRIMARY KEY REFERENCES support_tickets (id),
    incident_id UUID NOT NULL REFERENCES incidents (id)
);

CREATE TABLE incident_monitor_events (
    episode_id UUID PRIMARY KEY,
    incident_id UUID NOT NULL REFERENCES incidents (id),
    recovered_at TIMESTAMPTZ
);
CREATE INDEX incident_monitor_open_idx ON incident_monitor_events (incident_id) WHERE recovered_at IS NULL;

CREATE TABLE incident_actions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    incident_id UUID NOT NULL REFERENCES incidents (id),
    actor_id UUID REFERENCES accounts (id),
    action VARCHAR(32) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    error_code VARCHAR(64)
);
CREATE INDEX incident_actions_history_idx ON incident_actions (incident_id, id DESC);

CREATE TABLE incident_relay_gate (
    environment VARCHAR(10) PRIMARY KEY,
    not_before TIMESTAMPTZ NOT NULL
);
