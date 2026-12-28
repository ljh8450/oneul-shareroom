-- A missing row means no device has imported a preference yet.
-- Only the latest Seoul day is needed, with opaque task IDs and total planned minutes.
CREATE TABLE study_goals (
    account_id UUID PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    version INTEGER NOT NULL CHECK (version > 0),
    daily INTEGER NOT NULL CHECK (daily BETWEEN 1 AND 1440),
    plan_date DATE NOT NULL,
    minutes JSONB NOT NULL CHECK (jsonb_typeof(minutes) = 'object')
);

CREATE FUNCTION erase_study_goal() RETURNS trigger LANGUAGE plpgsql SECURITY INVOKER AS $$
BEGIN
    DELETE FROM study_goals WHERE account_id = NEW.id;
    RETURN NEW;
END;
$$;
DO $$
BEGIN
    EXECUTE format('ALTER FUNCTION %I.erase_study_goal() SET search_path TO pg_catalog, %I, pg_temp',
        current_schema(), current_schema());
END;
$$;
CREATE TRIGGER erase_account_study_goal AFTER UPDATE OF deleted_at ON accounts
    FOR EACH ROW WHEN (OLD.deleted_at IS NULL AND NEW.deleted_at IS NOT NULL)
    EXECUTE FUNCTION erase_study_goal();
