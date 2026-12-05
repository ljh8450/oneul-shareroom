ALTER TABLE accounts ADD COLUMN deleted_at TIMESTAMPTZ;

CREATE TABLE data_requests (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES accounts (id),
    kind VARCHAR(6) NOT NULL CHECK (kind IN ('EXPORT', 'DELETE')),
    status VARCHAR(9) NOT NULL CHECK (status IN ('PENDING', 'READY', 'BLOCKED', 'COMPLETED')),
    requested_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ,
    CHECK ((kind = 'EXPORT' AND status = 'READY' AND expires_at IS NOT NULL)
        OR (kind = 'DELETE' AND status IN ('PENDING', 'BLOCKED', 'COMPLETED') AND expires_at IS NULL))
);
CREATE INDEX data_requests_account_idx ON data_requests (account_id, requested_at DESC, id DESC);

CREATE TABLE data_request_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    request_id UUID NOT NULL REFERENCES data_requests (id),
    state VARCHAR(9) NOT NULL CHECK (state IN ('PENDING', 'READY', 'BLOCKED', 'COMPLETED', 'REVOKED')),
    occurred_at TIMESTAMPTZ NOT NULL
);

-- These two ledgers must also be backed up separately from application snapshots.
CREATE TABLE account_deletion_ledger (
    account_id UUID PRIMARY KEY,
    identity_hash BYTEA NOT NULL UNIQUE CHECK (octet_length(identity_hash) = 32),
    request_id UUID NOT NULL,
    successor_memberships JSONB NOT NULL DEFAULT '{}',
    deleted_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE data_export_revocations (
    request_id UUID PRIMARY KEY,
    revoked_at TIMESTAMPTZ NOT NULL
);

CREATE FUNCTION account_identity_hash(issuer text, subject text) RETURNS bytea
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT sha256(convert_to(jsonb_build_array(issuer, subject)::text, 'UTF8'));
$$;

CREATE FUNCTION enforce_active_data_owner() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    owner uuid;
BEGIN
    IF TG_ARGV[0] = 'owner_id' THEN
        owner := NEW.owner_id;
    ELSE
        owner := NEW.account_id;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM accounts WHERE id = owner AND deleted_at IS NULL FOR SHARE)
        OR EXISTS (SELECT 1 FROM account_deletion_ledger WHERE account_id = owner) THEN
        RAISE EXCEPTION 'account is deleted' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER active_membership_owner BEFORE INSERT OR UPDATE OF role, revoked_at ON memberships
    FOR EACH ROW WHEN (NEW.revoked_at IS NULL) EXECUTE FUNCTION enforce_active_data_owner('account_id');
CREATE TRIGGER active_personal_task_owner BEFORE INSERT OR UPDATE ON personal_tasks
    FOR EACH ROW EXECUTE FUNCTION enforce_active_data_owner('owner_id');
CREATE TRIGGER active_personal_event_owner BEFORE INSERT OR UPDATE ON personal_events
    FOR EACH ROW EXECUTE FUNCTION enforce_active_data_owner('owner_id');
CREATE TRIGGER active_routine_owner BEFORE INSERT OR UPDATE ON routine_templates
    FOR EACH ROW EXECUTE FUNCTION enforce_active_data_owner('owner_id');
CREATE TRIGGER active_reflection_owner BEFORE INSERT OR UPDATE ON reflections
    FOR EACH ROW EXECUTE FUNCTION enforce_active_data_owner('owner_id');
CREATE TRIGGER active_file_owner BEFORE INSERT ON file_assets
    -- Team revisions keep the original owner's id, including after that owner leaves.
    FOR EACH ROW WHEN (NEW.team_id IS NULL OR NEW.source_file_id IS NULL)
    EXECUTE FUNCTION enforce_active_data_owner('owner_id');
CREATE TRIGGER active_push_owner BEFORE INSERT OR UPDATE ON push_subscriptions
    FOR EACH ROW WHEN (NEW.revoked_at IS NULL) EXECUTE FUNCTION enforce_active_data_owner('account_id');

CREATE FUNCTION erase_account_data(target uuid, erased_at timestamptz, confirmation uuid)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    account_row accounts%ROWTYPE;
BEGIN
    SELECT * INTO account_row FROM accounts WHERE id = target FOR UPDATE;
    IF NOT FOUND THEN
        RETURN;
    END IF;
    IF EXISTS (SELECT 1 FROM memberships WHERE account_id = target AND revoked_at IS NULL AND role = 'LEADER') THEN
        RAISE EXCEPTION 'team leadership must be resolved before erasure' USING ERRCODE = '23514';
    END IF;

    IF account_row.deleted_at IS NULL THEN
        INSERT INTO account_deletion_ledger (account_id, identity_hash, request_id, successor_memberships, deleted_at)
        SELECT target, account_identity_hash(account_row.oidc_issuer, account_row.oidc_subject), confirmation,
            COALESCE(jsonb_object_agg(leader.team_id, leader.id), '{}'), erased_at
        FROM memberships leader
        WHERE leader.role = 'LEADER' AND leader.revoked_at IS NULL AND EXISTS (
            SELECT 1 FROM team_audit_events handoff WHERE handoff.team_id = leader.team_id
                AND handoff.actor_id = target AND handoff.kind = 'LEADER_TRANSFERRED'
        )
        ON CONFLICT (account_id) DO NOTHING;
    END IF;
    INSERT INTO data_export_revocations (request_id, revoked_at)
    SELECT id, erased_at FROM data_requests WHERE account_id = target AND kind = 'EXPORT'
    ON CONFLICT (request_id) DO NOTHING;

    DELETE FROM reflection_moves WHERE reflection_id IN (SELECT id FROM reflections WHERE owner_id = target)
        OR task_id IN (SELECT id FROM personal_tasks WHERE owner_id = target);
    DELETE FROM reflections WHERE owner_id = target;
    DELETE FROM routine_entries WHERE owner_id = target;
    DELETE FROM routine_snapshots WHERE owner_id = target;
    DELETE FROM routine_days WHERE owner_id = target;
    DELETE FROM routine_defaults WHERE owner_id = target;
    DELETE FROM routine_templates WHERE owner_id = target;
    DELETE FROM personal_task_shares WHERE source_task_id IN (SELECT id FROM personal_tasks WHERE owner_id = target);
    DELETE FROM feedback_transfer_sources WHERE target_ref = erase_account_data.target AND feedback_transfer_sources.target = 'MY_TASK';
    DELETE FROM feedback_transfers WHERE target_ref = erase_account_data.target AND feedback_transfers.target = 'MY_TASK';
    DELETE FROM personal_tasks WHERE owner_id = target;
    DELETE FROM personal_events WHERE owner_id = target;
    DELETE FROM file_assets WHERE owner_id = target AND team_id IS NULL;

    DELETE FROM support_replies WHERE ticket_id IN (SELECT id FROM support_tickets WHERE requester_id = target);
    UPDATE support_tickets SET title = '삭제된 계정의 문의', body = '', status = 'CLOSED' WHERE requester_id = target;
    UPDATE invitations SET revoked_at = erased_at WHERE created_by = target AND revoked_at IS NULL AND accepted_at IS NULL;
    UPDATE operator_roles SET revoked_at = erased_at WHERE account_id = target AND revoked_at IS NULL;
    UPDATE memberships SET revoked_at = erased_at WHERE account_id = target AND revoked_at IS NULL;
    UPDATE reminder_preferences SET enabled = FALSE, updated_at = erased_at WHERE account_id = target AND enabled;
    UPDATE reminder_jobs SET status = 'CANCELED', lease_until = NULL, claim_token = NULL
        WHERE account_id = target AND status IN ('PENDING', 'SENDING');
    UPDATE notice_delivery_attempts SET status = 'CANCELED', finished_at = erased_at
        WHERE status IN ('PENDING', 'SENDING')
          AND subscription_id IN (SELECT id FROM push_subscriptions WHERE account_id = target);
    UPDATE push_subscriptions SET endpoint = '', endpoint_digest = sha256(convert_to(id::text, 'UTF8')),
        p256dh = '', auth = '', revoked_at = COALESCE(revoked_at, erased_at), updated_at = erased_at WHERE account_id = target;
    DELETE FROM spring_session WHERE principal_name = target::text;
    DELETE FROM write_requests WHERE actor_id = target;

    UPDATE accounts SET display_name = '삭제된 멤버', oidc_issuer = 'deleted', oidc_subject = target::text,
        deleted_at = COALESCE(account_row.deleted_at, erased_at) WHERE id = target;
    WITH completed AS (
        UPDATE data_requests SET status = 'COMPLETED', updated_at = erased_at
        WHERE id = confirmation AND account_id = target AND kind = 'DELETE' AND status <> 'COMPLETED'
        RETURNING id
    )
    INSERT INTO data_request_events (request_id, state, occurred_at)
    SELECT id, 'COMPLETED', erased_at FROM completed;
END;
$$;

CREATE FUNCTION replay_account_deletions() RETURNS TABLE (unassigned_team_id uuid) LANGUAGE plpgsql AS $$
DECLARE
    entry record;
    affected_teams uuid[];
BEGIN
    -- A snapshot can still show a deleted member as team leader. Apply all revocations before reassigning leadership.
    UPDATE memberships stale SET revoked_at = ledger.deleted_at
    FROM account_deletion_ledger ledger
    WHERE stale.account_id = ledger.account_id AND stale.role = 'LEADER' AND stale.revoked_at IS NULL;

    SELECT COALESCE(array_agg(DISTINCT former.team_id), ARRAY[]::uuid[]) INTO affected_teams
    FROM memberships former JOIN account_deletion_ledger ledger
        ON ledger.account_id = former.account_id AND ledger.deleted_at = former.revoked_at
    WHERE former.role = 'LEADER';

    FOR entry IN SELECT account_id, deleted_at, request_id FROM account_deletion_ledger ORDER BY deleted_at, account_id LOOP
        PERFORM erase_account_data(entry.account_id, entry.deleted_at, entry.request_id);
    END LOOP;

    WITH successors AS (
        SELECT DISTINCT ON (handoff.key) handoff.key::uuid AS team_id, handoff.value::uuid AS membership_id
        FROM account_deletion_ledger ledger CROSS JOIN LATERAL jsonb_each_text(ledger.successor_memberships) handoff
        ORDER BY handoff.key, ledger.deleted_at DESC, ledger.account_id DESC
    )
    UPDATE memberships candidate SET role = 'LEADER'
    FROM successors
    WHERE candidate.team_id = successors.team_id AND candidate.id = successors.membership_id
        AND candidate.team_id = ANY(affected_teams)
        AND candidate.revoked_at IS NULL
        AND EXISTS (SELECT 1 FROM accounts a WHERE a.id = candidate.account_id AND a.deleted_at IS NULL)
        AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = candidate.account_id)
        AND NOT EXISTS (SELECT 1 FROM memberships leader WHERE leader.team_id = candidate.team_id
            AND leader.role = 'LEADER' AND leader.revoked_at IS NULL);

    RETURN QUERY SELECT t.id FROM teams t WHERE t.id = ANY(affected_teams) AND NOT EXISTS (SELECT 1 FROM memberships leader
        WHERE leader.team_id = t.id AND leader.role = 'LEADER' AND leader.revoked_at IS NULL) ORDER BY t.id;
END;
$$;
