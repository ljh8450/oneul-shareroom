CREATE TABLE ai_call_attempts (
    id uuid PRIMARY KEY,
    usage_day date NOT NULL REFERENCES ai_api_days,
    attempted_at timestamptz NOT NULL,
    feature text NOT NULL,
    operation text NOT NULL CHECK (operation IN ('TRANSCRIPTION','GENERATION')),
    model text NOT NULL,
    succeeded boolean,
    input_tokens bigint CHECK (input_tokens >= 0),
    output_tokens bigint CHECK (output_tokens >= 0),
    audio_seconds double precision CHECK (audio_seconds >= 0)
);
CREATE INDEX ai_call_attempts_day ON ai_call_attempts (usage_day, attempted_at);
