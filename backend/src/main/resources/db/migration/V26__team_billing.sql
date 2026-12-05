CREATE TABLE billing_environment (
    singleton boolean PRIMARY KEY CHECK (singleton),
    mode text NOT NULL CHECK (mode IN ('test','live'))
);

CREATE TABLE billing_orders (
    id uuid PRIMARY KEY,
    team_id uuid NOT NULL REFERENCES teams(id),
    request_key uuid NOT NULL,
    requested_by uuid NOT NULL REFERENCES accounts(id),
    plan_key text NOT NULL,
    price_id text NOT NULL,
    amount_minor integer NOT NULL CHECK (amount_minor > 0),
    currency text NOT NULL,
    session_id text UNIQUE NOT NULL,
    checkout_url text NOT NULL,
    expires_at timestamptz NOT NULL,
    customer_id text UNIQUE,
    subscription_id text UNIQUE,
    status text NOT NULL CHECK (status IN ('PENDING','ACTIVE','PAST_DUE','CANCELED','EXPIRED')),
    paid_until timestamptz,
    invoice_period_end bigint NOT NULL DEFAULT 0,
    cancel_at timestamptz,
    schedule_updated bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(team_id, request_key)
);
CREATE UNIQUE INDEX billing_one_open_order ON billing_orders(team_id)
    WHERE status IN ('PENDING','ACTIVE','PAST_DUE');
CREATE INDEX billing_order_history ON billing_orders(team_id, created_at DESC);

CREATE TABLE billing_events (
    event_id text PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES billing_orders(id),
    kind text NOT NULL,
    provider_object text NOT NULL,
    occurred_at timestamptz NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('APPLIED','IGNORED')),
    received_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX billing_event_history ON billing_events(order_id, occurred_at DESC);
ALTER TABLE team_entitlement_changes ALTER COLUMN actor_id DROP NOT NULL;
ALTER TABLE team_entitlement_changes ADD COLUMN billing_event_id text UNIQUE REFERENCES billing_events(event_id);
ALTER TABLE team_entitlement_changes ADD CHECK (num_nonnulls(actor_id, billing_event_id) = 1);
