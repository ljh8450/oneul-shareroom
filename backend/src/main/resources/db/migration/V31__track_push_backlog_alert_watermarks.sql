CREATE TABLE incident_delivery_alerts (
    environment VARCHAR(10) PRIMARY KEY CHECK (environment IN ('LOCAL', 'PILOT', 'PRODUCTION')),
    starts_at TIMESTAMPTZ NOT NULL,
    episode_id UUID REFERENCES incident_monitor_events(episode_id)
);
