-- Only anonymous counts outlive the existing identifier retention periods.
CREATE TABLE api_traffic_totals (
    instance UUID PRIMARY KEY,
    started_at TIMESTAMPTZ NOT NULL,
    requests BIGINT NOT NULL, client_errors BIGINT NOT NULL,
    server_errors BIGINT NOT NULL, total_millis BIGINT NOT NULL
);
CREATE TABLE service_active_totals (
    activity_day DATE PRIMARY KEY, amount BIGINT NOT NULL
);
CREATE TABLE service_retention_totals (
    return_day DATE NOT NULL, offset_days INTEGER NOT NULL,
    channel TEXT NOT NULL, eligible BIGINT NOT NULL, retained BIGINT NOT NULL,
    PRIMARY KEY(return_day,offset_days,channel)
);
