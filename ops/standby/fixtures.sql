-- Load once on the freshly provisioned publisher only, before initial sync.
BEGIN;
SET LOCAL search_path = shareroom_pilot;
INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name)
VALUES ('00000000-0000-4000-8000-000000000001', 'https://issuer.invalid', 'standby-1', 'Synthetic');
-- The V21 active_personal_task_owner trigger checks this owner on every write.
INSERT INTO personal_tasks (id, owner_id, title)
VALUES ('00000000-0000-4000-8000-000000000002', '00000000-0000-4000-8000-000000000001', 'standby-v1');
COMMIT;
