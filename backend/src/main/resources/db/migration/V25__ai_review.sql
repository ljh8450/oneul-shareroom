CREATE TABLE ai_team_roster_epochs(team_id uuid PRIMARY KEY REFERENCES teams, epoch bigint NOT NULL);
CREATE TABLE recording_consents (
    meeting_id uuid NOT NULL REFERENCES meetings, membership_id uuid NOT NULL REFERENCES memberships,
    allowed boolean NOT NULL, policy_version text NOT NULL, updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(meeting_id,membership_id)
);
CREATE TABLE ai_jobs (
    id uuid PRIMARY KEY, owner_id uuid NOT NULL REFERENCES accounts, team_id uuid, meeting_id uuid,
    member_id uuid REFERENCES memberships, kind text NOT NULL, input jsonb, result jsonb, status text NOT NULL,
    minutes_head integer, error_code text, attempt uuid, leased_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY(team_id,meeting_id) REFERENCES meetings(team_id,id),
    CHECK ((team_id IS NULL)=(meeting_id IS NULL) AND (team_id IS NULL)=(member_id IS NULL))
);
CREATE INDEX ai_jobs_queue ON ai_jobs(created_at) WHERE status IN ('PENDING','RUNNING');
CREATE INDEX ai_jobs_owner ON ai_jobs(owner_id,created_at DESC);
CREATE TABLE ai_applications (
    id uuid PRIMARY KEY, job_id uuid NOT NULL REFERENCES ai_jobs ON DELETE CASCADE,
    applied_at timestamptz NOT NULL DEFAULT now(), undone_at timestamptz
);
CREATE TABLE ai_applied_changes (
    job_id uuid NOT NULL REFERENCES ai_jobs ON DELETE CASCADE, change_id uuid NOT NULL,
    application_id uuid NOT NULL REFERENCES ai_applications ON DELETE CASCADE,
    resource text NOT NULL, resource_id uuid NOT NULL, after_version integer NOT NULL, previous jsonb,
    PRIMARY KEY(job_id,change_id)
);
ALTER TABLE reflections ADD COLUMN version integer NOT NULL DEFAULT 1;
CREATE FUNCTION advance_reflection_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN NEW.version=OLD.version+1; RETURN NEW; END $$;
CREATE TRIGGER advance_reflection_version BEFORE UPDATE ON reflections FOR EACH ROW EXECUTE FUNCTION advance_reflection_version();

-- Revocation also fences a provider response already in flight.
CREATE FUNCTION invalidate_recordings() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME='memberships' THEN
        IF TG_OP='UPDATE' AND NEW.revoked_at IS NOT DISTINCT FROM OLD.revoked_at THEN RETURN NULL; END IF;
        INSERT INTO ai_team_roster_epochs VALUES(NEW.team_id,1)
            ON CONFLICT(team_id) DO UPDATE SET epoch=ai_team_roster_epochs.epoch+1;
        IF NEW.revoked_at IS NOT NULL THEN
            DELETE FROM recording_consents WHERE membership_id=NEW.id;
            DELETE FROM ai_jobs WHERE member_id=NEW.id;
        END IF;
        UPDATE ai_jobs SET input=NULL,result=NULL,status='CANCELED',attempt=NULL
            WHERE team_id=NEW.team_id AND kind='MEETING_TRANSCRIPT';
    ELSE
        UPDATE ai_jobs SET input=NULL,result=NULL,status='CANCELED',attempt=NULL
            WHERE meeting_id=NEW.meeting_id AND kind='MEETING_TRANSCRIPT';
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER ai_member_change AFTER INSERT OR UPDATE OF revoked_at ON memberships FOR EACH ROW EXECUTE FUNCTION invalidate_recordings();
CREATE TRIGGER ai_consent_withdrawn AFTER UPDATE ON recording_consents FOR EACH ROW WHEN (OLD.allowed AND NOT NEW.allowed) EXECUTE FUNCTION invalidate_recordings();
CREATE FUNCTION purge_account_ai() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN DELETE FROM ai_jobs WHERE owner_id=NEW.id; RETURN NULL; END $$;
CREATE TRIGGER purge_account_ai AFTER UPDATE OF deleted_at ON accounts FOR EACH ROW WHEN (NEW.deleted_at IS NOT NULL) EXECUTE FUNCTION purge_account_ai();
