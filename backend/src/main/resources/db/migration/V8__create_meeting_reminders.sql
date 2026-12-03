ALTER TABLE memberships ADD UNIQUE (team_id, id, account_id);
ALTER TABLE push_subscriptions ADD UNIQUE (id, account_id);

CREATE TABLE reminder_preferences (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    account_id UUID NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (meeting_id, membership_id),
    UNIQUE (id, meeting_id, account_id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, membership_id, account_id) REFERENCES memberships (team_id, id, account_id)
);

CREATE INDEX reminder_preferences_membership_idx ON reminder_preferences (membership_id);
CREATE INDEX reminder_preferences_enabled_account_idx ON reminder_preferences (account_id) WHERE enabled;

CREATE TABLE reminder_jobs (
    id UUID PRIMARY KEY,
    preference_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    account_id UUID NOT NULL,
    schedule_revision INTEGER NOT NULL CHECK (schedule_revision >= 1),
    subscription_id UUID NOT NULL,
    due_at TIMESTAMPTZ NOT NULL,
    retry_after TIMESTAMPTZ,
    ready_at TIMESTAMPTZ GENERATED ALWAYS AS (GREATEST(due_at, COALESCE(retry_after, due_at))) STORED,
    status VARCHAR(8) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'SENDING', 'ACCEPTED', 'CANCELED', 'EXPIRED', 'FAILED')),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    lease_until TIMESTAMPTZ,
    claim_token UUID,
    provider_accepted_at TIMESTAMPTZ,
    last_error_code VARCHAR(80),
    UNIQUE (meeting_id, schedule_revision, subscription_id),
    FOREIGN KEY (preference_id, meeting_id, account_id) REFERENCES reminder_preferences (id, meeting_id, account_id),
    FOREIGN KEY (subscription_id, account_id) REFERENCES push_subscriptions (id, account_id),
    CHECK ((status = 'SENDING') = (lease_until IS NOT NULL)),
    CHECK ((status = 'SENDING') = (claim_token IS NOT NULL)),
    CHECK ((status = 'ACCEPTED') = (provider_accepted_at IS NOT NULL))
);

CREATE INDEX reminder_jobs_pending_idx ON reminder_jobs (ready_at, id) WHERE status = 'PENDING';
CREATE INDEX reminder_jobs_sending_idx ON reminder_jobs (lease_until, id) WHERE status = 'SENDING';
CREATE INDEX reminder_jobs_active_preference_idx ON reminder_jobs (preference_id) WHERE status IN ('PENDING', 'SENDING');
CREATE INDEX reminder_jobs_active_subscription_idx ON reminder_jobs (subscription_id) WHERE status IN ('PENDING', 'SENDING');
