-- Keep one row per account and Seoul day. Never store the URL, IP or activity contents.
CREATE TABLE service_active_days (
    activity_day date NOT NULL,
    account_id uuid NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    PRIMARY KEY (activity_day, account_id)
);
CREATE INDEX service_active_by_account ON service_active_days(account_id);

CREATE TABLE service_entries (
    entry_day date NOT NULL,
    channel varchar(16) NOT NULL,
    visits bigint NOT NULL CHECK (visits >= 0),
    PRIMARY KEY (entry_day, channel)
);

CREATE TABLE service_measurement (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    started_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO service_measurement DEFAULT VALUES;

CREATE FUNCTION purge_service_activity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM service_active_days WHERE account_id = NEW.id;
    RETURN NEW;
END $$;
CREATE TRIGGER account_activity_erasure AFTER UPDATE OF deleted_at ON accounts
    FOR EACH ROW WHEN (NEW.deleted_at IS NOT NULL) EXECUTE FUNCTION purge_service_activity();
