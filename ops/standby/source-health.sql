-- A. A slot may retain WAL generated outside the publication. Check bytes, not only heartbeat lag.
-- A live heartbeat can continue after a table or DELETE was removed from the publication.
WITH expected AS (
    SELECT to_regclass(format('shareroom_pilot.%I',name))::oid AS id FROM sr_guard.layout
    UNION ALL SELECT 'sr_guard.pulse'::regclass::oid
), published AS (
    SELECT r.prrelid AS id, r.prattrs IS NULL AND r.prqual IS NULL AS complete
    FROM pg_publication_rel r JOIN pg_publication p ON p.oid=r.prpubid
    WHERE p.pubname='sr_v48_pub'
)
SELECT jsonb_build_object(
    'slots',count(*),
    'active',coalesce(bool_and(active),false),
    'lost',coalesce(bool_or(wal_status IN ('lost','unreserved') OR invalidation_reason IS NOT NULL),true),
    'retained_bytes',max(pg_wal_lsn_diff(pg_current_wal_lsn(),restart_lsn)),
    'unconfirmed_bytes',max(pg_wal_lsn_diff(pg_current_wal_lsn(),confirmed_flush_lsn)),
    'safe_bytes',min(safe_wal_size),
    'slot_cap_setting',current_setting('max_slot_wal_keep_size'),
    'publication_tables',(SELECT count(*) FROM pg_publication_tables WHERE pubname='sr_v48_pub'),
    'publication_exact',
        EXISTS (SELECT FROM pg_publication p WHERE p.pubname='sr_v48_pub'
                AND NOT p.puballtables AND p.pubinsert AND p.pubupdate AND p.pubdelete AND p.pubtruncate
                AND NOT EXISTS (SELECT FROM pg_publication_namespace n WHERE n.pnpubid=p.oid))
        AND (SELECT count(*) FROM expected)=117
        AND NOT EXISTS (SELECT FROM expected e FULL JOIN published p USING (id)
                        WHERE e.id IS NULL OR p.id IS NULL OR NOT p.complete)
        AND NOT EXISTS (SELECT FROM pg_class c WHERE c.relnamespace='shareroom_pilot'::regnamespace
                        AND c.relkind IN ('r','p') AND c.relpersistence='p' AND c.relname<>'flyway_schema_history'
                        AND NOT EXISTS (SELECT FROM expected e WHERE e.id=c.oid)),
    'used_slots',(SELECT count(*) FROM pg_replication_slots),
    'database_bytes',pg_database_size(current_database()))
FROM pg_replication_slots
WHERE slot_name='sr_v48_slot' AND database=current_database() AND plugin='pgoutput';
