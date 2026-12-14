ALTER TABLE support_tickets
    ALTER COLUMN team_id DROP NOT NULL,
    ALTER COLUMN membership_id DROP NOT NULL,
    ADD FOREIGN KEY (requester_id) REFERENCES accounts(id),
    ADD CHECK ((team_id IS NULL AND membership_id IS NULL AND meeting_id IS NULL)
            OR (team_id IS NOT NULL AND membership_id IS NOT NULL));
ALTER TABLE operator_audit_events ALTER COLUMN team_id DROP NOT NULL,
    ADD CHECK (team_id IS NOT NULL OR ticket_id IS NOT NULL);
