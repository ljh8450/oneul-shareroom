CREATE TABLE team_goals (
    id UUID PRIMARY KEY, team_id UUID NOT NULL REFERENCES teams(id),
    owner_id UUID NOT NULL, title VARCHAR(120) NOT NULL, notes VARCHAR(2000) NOT NULL,
    due_date DATE, state VARCHAR(8) NOT NULL CHECK(state IN ('TODO','DOING','DONE')),
    version INTEGER NOT NULL DEFAULT 1, updated_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY(team_id, owner_id) REFERENCES memberships(team_id,id)
);
CREATE INDEX team_goal_list ON team_goals(team_id,updated_at DESC);
CREATE TABLE cheer_links (
    sender UUID REFERENCES teams(id), recipient UUID REFERENCES teams(id),
    accepted BOOLEAN NOT NULL DEFAULT FALSE, CHECK(sender <> recipient),
    PRIMARY KEY(sender,recipient)
);
CREATE UNIQUE INDEX cheer_pair ON cheer_links(least(sender,recipient),greatest(sender,recipient));
CREATE TABLE team_cheers (
    id UUID PRIMARY KEY, sender UUID NOT NULL, author UUID NOT NULL,
    recipient UUID NOT NULL REFERENCES teams(id), target UUID,
    phrase VARCHAR(32) NOT NULL, sent_at TIMESTAMPTZ NOT NULL, sent_day DATE NOT NULL,
    FOREIGN KEY(sender,author) REFERENCES memberships(team_id,id),
    FOREIGN KEY(recipient,target) REFERENCES memberships(team_id,id),
    CHECK ((sender = recipient) = (target IS NOT NULL)),
    CHECK (author <> target)
);
CREATE UNIQUE INDEX daily_cheer ON team_cheers(author,recipient,coalesce(target,recipient),sent_day);
CREATE INDEX cheer_list ON team_cheers(recipient,sent_at DESC);
