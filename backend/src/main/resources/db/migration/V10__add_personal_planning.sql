ALTER TABLE personal_tasks
    ALTER COLUMN preparation_id DROP NOT NULL,
    ALTER COLUMN planned_date DROP NOT NULL,
    ADD COLUMN due_at TIMESTAMPTZ,
    ADD COLUMN deleted_at TIMESTAMPTZ,
    ADD CONSTRAINT personal_tasks_capture_fields_ck CHECK (
        preparation_id IS NULL OR (planned_date IS NOT NULL AND due_at IS NULL AND deleted_at IS NULL)
    );

CREATE INDEX personal_tasks_active_plan_idx ON personal_tasks (owner_id, planned_date) WHERE deleted_at IS NULL;
CREATE INDEX personal_tasks_active_due_idx ON personal_tasks (owner_id, due_at) WHERE deleted_at IS NULL;

CREATE TABLE personal_events (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES accounts (id),
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ CHECK (ends_at > starts_at),
    memo VARCHAR(1000),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1)
);

CREATE INDEX personal_events_owner_start_idx ON personal_events (owner_id, starts_at, id);
