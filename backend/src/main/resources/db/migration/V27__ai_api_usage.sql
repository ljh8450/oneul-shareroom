CREATE TABLE ai_api_days (
    usage_day date PRIMARY KEY,
    calls integer NOT NULL CHECK (calls > 0)
);
CREATE TABLE ai_api_features (
    usage_day date NOT NULL REFERENCES ai_api_days,
    feature text NOT NULL,
    operation text NOT NULL CHECK (operation IN ('TRANSCRIPTION', 'GENERATION')),
    calls integer NOT NULL CHECK (calls > 0),
    PRIMARY KEY (usage_day, feature, operation)
);

CREATE TABLE ai_usage_readers (
    account_id uuid PRIMARY KEY REFERENCES accounts
);
CREATE TABLE service_role_changes (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_id uuid NOT NULL REFERENCES accounts,
    target_id uuid NOT NULL REFERENCES accounts,
    role text NOT NULL,
    team_id uuid REFERENCES teams,
    enabled boolean NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT now()
);
