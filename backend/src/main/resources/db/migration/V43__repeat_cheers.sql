DROP INDEX daily_cheer;
CREATE INDEX recent_cheers ON team_cheers(author,recipient,target,sent_at DESC);
