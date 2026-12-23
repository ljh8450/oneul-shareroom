-- A. A slot may retain WAL generated outside the publication. Check bytes, not only heartbeat lag.
SELECT jsonb_build_object(
    'slots',count(*),
    'active',coalesce(bool_and(active),false),
    'lost',coalesce(bool_or(wal_status IN ('lost','unreserved') OR invalidation_reason IS NOT NULL),true),
    'retained_bytes',max(pg_wal_lsn_diff(pg_current_wal_lsn(),restart_lsn)),
    'unconfirmed_bytes',max(pg_wal_lsn_diff(pg_current_wal_lsn(),confirmed_flush_lsn)),
    'safe_bytes',min(safe_wal_size),
    'slot_cap_setting',current_setting('max_slot_wal_keep_size'),
    'publication_tables',(SELECT count(*) FROM pg_publication_tables WHERE pubname='sr_v48_pub'),
    'used_slots',(SELECT count(*) FROM pg_replication_slots),
    'database_bytes',pg_database_size(current_database()))
FROM pg_replication_slots
WHERE slot_name='sr_v48_slot' AND database=current_database() AND plugin='pgoutput';
