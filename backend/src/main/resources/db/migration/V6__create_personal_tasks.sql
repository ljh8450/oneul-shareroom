CREATE TABLE personal_tasks (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES accounts (id),
    preparation_id UUID NOT NULL REFERENCES preparations (id),
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    planned_date DATE NOT NULL,
    completed_at TIMESTAMPTZ,
    memo VARCHAR(1000),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (owner_id, preparation_id)
);

CREATE INDEX personal_tasks_owner_completed_idx ON personal_tasks (owner_id, completed_at);
