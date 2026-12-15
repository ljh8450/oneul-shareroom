-- Browser hashes are not linked to accounts. Keep the source of a signup separately.
ALTER TABLE service_measurement ADD COLUMN channel_started_at timestamptz NOT NULL DEFAULT now();

CREATE TABLE service_channel_visitors (
    entry_day date NOT NULL,
    channel varchar(16) NOT NULL,
    visitor_hash bytea NOT NULL,
    PRIMARY KEY (entry_day, channel, visitor_hash)
);

CREATE TABLE service_channel_days (
    entry_day date NOT NULL,
    channel varchar(16) NOT NULL,
    sessions bigint NOT NULL CHECK (sessions >= 0),
    signups bigint NOT NULL DEFAULT 0 CHECK (signups BETWEEN 0 AND sessions),
    PRIMARY KEY (entry_day, channel)
);

CREATE TABLE service_signup_channels (
    account_id uuid PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    channel varchar(16) NOT NULL,
    signup_day date NOT NULL
);
CREATE INDEX service_signup_day ON service_signup_channels(signup_day);

CREATE FUNCTION purge_signup_channel() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM service_signup_channels WHERE account_id = NEW.id;
    RETURN NEW;
END $$;
CREATE TRIGGER signup_channel_erasure AFTER UPDATE OF deleted_at ON accounts
    FOR EACH ROW WHEN (NEW.deleted_at IS NOT NULL) EXECUTE FUNCTION purge_signup_channel();
