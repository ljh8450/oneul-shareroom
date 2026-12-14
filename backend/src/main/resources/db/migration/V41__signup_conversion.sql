-- No browser identifiers, account identifiers or URLs are stored in the funnel.
CREATE TABLE service_signup_days (
    entry_day date PRIMARY KEY,
    sessions bigint NOT NULL CHECK (sessions >= 0),
    signups bigint NOT NULL DEFAULT 0 CHECK (signups BETWEEN 0 AND sessions)
);
ALTER TABLE service_measurement ADD COLUMN signup_started_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX accounts_signup_time ON accounts(created_at) WHERE deleted_at IS NULL;
