CREATE TABLE routine_templates (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES accounts (id),
    title VARCHAR(120) NOT NULL,
    items JSONB NOT NULL,
    version INTEGER NOT NULL DEFAULT 1 CHECK (version > 0),
    UNIQUE (owner_id, id)
);

CREATE TABLE routine_defaults (
    owner_id UUID PRIMARY KEY,
    template_id UUID NOT NULL,
    FOREIGN KEY (owner_id, template_id) REFERENCES routine_templates (owner_id, id)
);

CREATE TABLE routine_days (
    owner_id UUID NOT NULL,
    routine_date DATE NOT NULL,
    template_id UUID NOT NULL,
    PRIMARY KEY (owner_id, routine_date),
    FOREIGN KEY (owner_id, template_id) REFERENCES routine_templates (owner_id, id)
);

CREATE TABLE routine_snapshots (
    owner_id UUID NOT NULL,
    routine_date DATE NOT NULL,
    template_id UUID NOT NULL,
    PRIMARY KEY (owner_id, routine_date, template_id),
    FOREIGN KEY (owner_id, template_id) REFERENCES routine_templates (owner_id, id)
);

CREATE TABLE routine_entries (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL,
    routine_date DATE NOT NULL,
    template_id UUID NOT NULL,
    routine_item_id UUID NOT NULL,
    title VARCHAR(120) NOT NULL,
    status VARCHAR(7) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'SKIPPED')),
    position INTEGER NOT NULL CHECK (position >= 0),
    quantity VARCHAR(160),
    progress_memo VARCHAR(1000),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version > 0),
    UNIQUE (owner_id, routine_date, template_id, routine_item_id),
    FOREIGN KEY (owner_id, routine_date, template_id) REFERENCES routine_snapshots (owner_id, routine_date, template_id)
);

CREATE INDEX routine_entry_history_idx ON routine_entries (owner_id, template_id, routine_item_id, routine_date DESC)
    WHERE progress_memo IS NOT NULL;

CREATE TABLE reflections (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES accounts (id),
    reflection_date DATE NOT NULL,
    target_date DATE NOT NULL CHECK (target_date > reflection_date),
    note VARCHAR(1000),
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (owner_id, reflection_date)
);

CREATE TABLE reflection_moves (
    reflection_id UUID NOT NULL REFERENCES reflections (id),
    task_id UUID NOT NULL REFERENCES personal_tasks (id),
    target_date DATE NOT NULL,
    PRIMARY KEY (reflection_id, task_id)
);
