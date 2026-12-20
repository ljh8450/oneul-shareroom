ALTER TABLE team_cheers ADD CONSTRAINT team_cheers_recipient_id_uk UNIQUE (recipient, id);

CREATE TABLE team_cheer_reactions (
    cheer_id UUID NOT NULL,
    recipient UUID NOT NULL,
    membership_id UUID NOT NULL,
    PRIMARY KEY (cheer_id, membership_id),
    FOREIGN KEY (recipient, cheer_id) REFERENCES team_cheers(recipient, id) ON DELETE CASCADE,
    FOREIGN KEY (recipient, membership_id) REFERENCES memberships(team_id, id) ON DELETE CASCADE
);

CREATE INDEX sent_partner_cheers ON team_cheers(author, sent_at DESC) WHERE sender <> recipient;
