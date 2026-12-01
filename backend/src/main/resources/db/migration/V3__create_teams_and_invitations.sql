CREATE TABLE teams (
    id UUID PRIMARY KEY,
    name VARCHAR(80) NOT NULL CHECK (btrim(name) <> ''),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE memberships (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL REFERENCES teams (id),
    account_id UUID NOT NULL REFERENCES accounts (id),
    role VARCHAR(10) NOT NULL CHECK (role IN ('LEADER', 'MEMBER')),
    joined_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    UNIQUE (team_id, account_id),
    UNIQUE (team_id, id)
);

CREATE UNIQUE INDEX memberships_active_leader_uk ON memberships (team_id)
    WHERE role = 'LEADER' AND revoked_at IS NULL;
CREATE INDEX memberships_active_account_idx ON memberships (account_id, team_id)
    WHERE revoked_at IS NULL;

CREATE TABLE invitations (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL REFERENCES teams (id),
    created_by UUID NOT NULL REFERENCES accounts (id),
    token_digest BYTEA NOT NULL UNIQUE CHECK (octet_length(token_digest) = 32),
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    accepted_at TIMESTAMPTZ,
    accepted_by UUID REFERENCES accounts (id),
    CHECK ((accepted_at IS NULL) = (accepted_by IS NULL)),
    CHECK (accepted_at IS NULL OR revoked_at IS NULL)
);

CREATE UNIQUE INDEX invitations_unused_team_uk ON invitations (team_id)
    WHERE accepted_at IS NULL AND revoked_at IS NULL;

CREATE TABLE write_requests (
    actor_id UUID NOT NULL REFERENCES accounts (id),
    operation VARCHAR(60) NOT NULL,
    request_key UUID NOT NULL,
    request_hash BYTEA NOT NULL CHECK (octet_length(request_hash) = 32),
    result_resource_ids JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (actor_id, operation, request_key)
);
