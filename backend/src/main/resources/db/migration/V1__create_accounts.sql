CREATE TABLE accounts (
    id UUID PRIMARY KEY,
    oidc_issuer VARCHAR(512) NOT NULL,
    oidc_subject VARCHAR(255) NOT NULL,
    display_name VARCHAR(80) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT accounts_oidc_identity_uk UNIQUE (oidc_issuer, oidc_subject)
);
