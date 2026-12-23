\set ON_ERROR_STOP on
-- This is a rejection gate, not evidence of redaction by vendors, proxies or extensions.
\set sr_preconnect_only on
\ir connection-check.sql
\unset sr_preconnect_only
\if :sr_probe_core_log_safe
\else
  \echo 'Refusing subscription setup. Review statement logging before sending any connection secret.'
  SELECT 1/0;
\endif
