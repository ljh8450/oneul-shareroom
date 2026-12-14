-- Existing members have already used the service. Only new OIDC registrations opt in.
ALTER TABLE accounts ADD COLUMN guide_pending BOOLEAN NOT NULL DEFAULT FALSE;
