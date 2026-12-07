CREATE TABLE meeting_failure_references (
    request_id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    incident_id UUID NOT NULL REFERENCES incidents(id),
    failed_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX meeting_failure_references_owner_idx ON meeting_failure_references(owner_id);
