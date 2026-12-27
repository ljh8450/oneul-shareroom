-- One current timer per owner. A null deadline is paused, an elapsed deadline is complete.
CREATE TABLE study_timers (
    account_id UUID PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    id UUID NOT NULL UNIQUE,
    minutes INTEGER NOT NULL CHECK (minutes BETWEEN 1 AND 180),
    remaining_ms INTEGER NOT NULL CHECK (remaining_ms BETWEEN 1 AND minutes * 60000),
    deadline TIMESTAMPTZ
);

-- Each uninterrupted run is bounded at its planned end even if the tab never comes back.
-- Pausing or finishing early shortens the last interval in the same transaction.
CREATE TABLE study_intervals (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    timer_id UUID NOT NULL,
    started_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    CHECK (ends_at >= started_at AND ends_at <= started_at + INTERVAL '180 minutes')
);
CREATE INDEX study_by_owner_and_end ON study_intervals (account_id, ends_at);

-- One directional grant per accepted relationship. Absence means private.
CREATE TABLE study_shares (
    friendship_id UUID NOT NULL REFERENCES friendships(id) ON DELETE CASCADE,
    account_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    mode TEXT NOT NULL CHECK (mode IN ('STATUS', 'TIME', 'BOTH')),
    granted_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (friendship_id, account_id)
);
CREATE INDEX study_outgoing_shares ON study_shares (account_id);

CREATE FUNCTION revoke_study_shares() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM study_shares WHERE friendship_id = NEW.id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER friendship_study_revoke AFTER UPDATE OF ended_at ON friendships
    FOR EACH ROW WHEN (NEW.ended_at IS NOT NULL AND OLD.ended_at IS NULL)
    EXECUTE FUNCTION revoke_study_shares();

CREATE FUNCTION clear_study_records() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM study_timers WHERE account_id = NEW.id;
    DELETE FROM study_intervals WHERE account_id = NEW.id;
    -- Deleting the account's friendships also cascades both directions of each grant.
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_study_records AFTER UPDATE OF deleted_at ON accounts
    FOR EACH ROW WHEN (NEW.deleted_at IS NOT NULL AND OLD.deleted_at IS NULL)
    EXECUTE FUNCTION clear_study_records();
